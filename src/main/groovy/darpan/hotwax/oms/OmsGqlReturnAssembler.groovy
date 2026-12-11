package darpan.hotwax.oms

import darpan.common.BoundedDecimal

import java.time.Instant

/**
 * GraphQL return nodes -> the record /rest/s1/oms/reconciliationReturns emits (DAR-BE-040 fix 3).
 *
 * Every rule here is MEASURED, not chosen. On gorjana prod 2026-10-03, 110 settled returns built this way
 * matched REST on every field, items included, with zero mismatches
 * (tools/live-probes/OmsReturnsGqlParityProbe). The point of the GraphQL path is the returns REST no
 * longer serves — every return without a refund, RETURN_REQUESTED above all — so for those, this is the
 * record REST would have produced.
 *
 * Pure: no I/O. OmsGqlReturnsPageSource fetches the nodes and the lookup maps.
 */
class OmsGqlReturnAssembler {

    static final String KEEP = "KEEP"
    /** Neither a refund id nor a Shopify return identification: Shopify never emits these. */
    static final String NO_SHOPIFY_REF = "NO_SHOPIFY_REF"
    static final String CANCELLED = "CANCELLED"

    /** REST prefers the older enum when a return carries both (67/67 on the live sample). */
    static final List<String> SHOPIFY_TYPE_PREFERENCE = ["SHOPIFY_RTN_ID", "SHOPIFY_RETURN_ID"]

    /**
     * Which returns REST would serve, and which it excluded server-side. RETURN_CANCELLED is excluded by
     * default: REST never served one, and the Shopify side suppresses closed unrefunded returns
     * (DAR-BE-027), so emitting them would turn every cancelled return into a missing-in-Shopify row.
     */
    static String classify(Map node) {
        if (normalize(node?.statusId) == "RETURN_CANCELLED") return CANCELLED
        if (!normalize(node?.externalId) && !shopifyReturnId(node)) return NO_SHOPIFY_REF
        return KEEP
    }

    /** The value of `node`'s identification of `type` that has not ended (and matches `pattern`), else null. */
    private static String activeIdentification(Map node, String type, String pattern = /.+/) {
        long now = System.currentTimeMillis()
        Map ident = ((node?.identifications instanceof List) ? (List<Map>) node.identifications : []).find { Object raw ->
            raw instanceof Map && normalize(raw.returnIdentificationTypeId) == type && normalize(raw.idValue) ==~ pattern &&
                    !(normalize(raw.thruDate) && Instant.parse(normalize(raw.thruDate)).toEpochMilli() <= now)
        } as Map
        return ident ? normalize(ident.idValue) : null
    }

    /**
     * The Shopify return reference REST exposes: an active identification of a Shopify type, the older
     * type first. A Shopify id is numeric — SHOPIFY_RETURN_ID also holds "WARRANTY-<hex>" values on gorjana,
     * which name no Shopify object.
     */
    static String shopifyReturnId(Map node) {
        return SHOPIFY_TYPE_PREFERENCE.findResult { String type -> activeIdentification(node, type, /\d+/) }
    }

    /**
     * One REST-shaped record. `lookups` carries orderExternalIds (orderId -> Shopify order id),
     * orderProductStoreIds (orderId -> the origin order's productStoreId), orderItemExternalIds
     * ("orderId|orderItemSeqId" -> Shopify line id) and productNames (productId -> internalName, which is
     * REST's sku). A lookup miss leaves the field null — never a guess.
     */
    static Map<String, Object> build(Map node, List<Map> items, Map lookups) {
        Map orderExternalIds = (Map) (lookups?.orderExternalIds ?: [:])
        Map orderNames = (Map) (lookups?.orderNames ?: [:])
        Map orderDates = (Map) (lookups?.orderDates ?: [:])
        Map orderCustomers = (Map) (lookups?.orderCustomers ?: [:])
        Map orderSalesChannels = (Map) (lookups?.orderSalesChannels ?: [:])
        Map partyNames = (Map) (lookups?.partyNames ?: [:])
        Map orderProductStoreIds = (Map) (lookups?.orderProductStoreIds ?: [:])
        Map orderNetsuiteIds = (Map) (lookups?.orderNetsuiteIds ?: [:])
        Map orderGrandTotals = (Map) (lookups?.orderGrandTotals ?: [:])
        Map orderItemExternalIds = (Map) (lookups?.orderItemExternalIds ?: [:])
        Map productNames = (Map) (lookups?.productNames ?: [:])
        Map productNetsuiteIds = (Map) (lookups?.productNetsuiteIds ?: [:])
        List<Map> sorted = (items ?: []).findAll { it != null }.sort(false) { normalize(it.returnItemSeqId) ?: "" }

        BigDecimal total = BigDecimal.ZERO
        List<Map> builtItems = sorted.collect { Map i ->
            BigDecimal line = decimal(i.returnPrice) * decimal(i.returnQuantity)
            total = total + line
            Map<String, Object> out = new LinkedHashMap<>()
            out.returnItemSeqId = i.returnItemSeqId
            out.orderItemExternalId = orderItemExternalIds.get("${i.orderId}|${i.orderItemSeqId}".toString())
            out.productId = i.productId
            out.sku = productNames.get(i.productId as String)
            out.returnQuantity = number(i.returnQuantity)
            out.receivedQuantity = number(i.receivedQuantity)
            out.returnPrice = number(i.returnPrice)
            out.lineAmount = number(line)
            out.returnReasonId = i.returnReasonId
            out.returnTypeId = i.returnTypeId
            out.returnItemStatusId = i.statusId
            // DAR-BE-116 R8 (F-104602): set only when the product has one, so the REST-parity item shape is unchanged.
            String productNetsuiteId = productNetsuiteIds.get(i.productId as String)
            if (productNetsuiteId) out.productNetsuiteId = productNetsuiteId
            return out
        }

        Map<String, Object> record = new LinkedHashMap<>()
        record.returnId = node.returnId
        record.shopifyReturnId = shopifyReturnId(node)
        record.externalId = normalize(node.externalId)
        // REST omits the key for a return with no items rather than sending null.
        if (sorted) record.orderExternalId = orderExternalIds.get(sorted.first().orderId as String)
        // DAR-UI-080 / DAR-UI-081: the origin order's name (#GOR...), date and customer, for the audit finding. Set only when known.
        String orderName = sorted ? orderNames.get(sorted.first().orderId as String) : null
        if (orderName) record.orderName = orderName
        String orderDate = sorted ? orderDates.get(sorted.first().orderId as String) : null
        if (orderDate) record.orderDate = orderDate
        // DAR-BE-446: else, with no origin order, the customer the return is from (customerPartyOf).
        String customerName = (sorted ? orderCustomers.get(sorted.first().orderId as String) : null) ?:
                partyNames.get(customerPartyOf(node, items))
        if (customerName) record.customerName = customerName
        // DAR-BE-446: the origin order's sales channel (POS_SALES_CHANNEL), for the finding's Sales channel. Set only when known.
        String salesChannel = sorted ? orderSalesChannels.get(sorted.first().orderId as String) : null
        if (salesChannel) record.orderSalesChannelEnumId = salesChannel
        // DAR-BE-068: the ONE key REST lacks. Return.productStoreId is null on gorjana, so a return's store is
        // its origin order's (the order orderExternalId names). Filterable only: not in keepFieldsBase, so
        // projection strips it before the compare and the compared record stays identical to REST's.
        if (sorted) record.orderProductStoreId = orderProductStoreIds.get(sorted.first().orderId as String)
        // DAR-BE-116 R8: the origin order's NETSUITE_ORDER_ID, i.e. whether that order reached NetSuite at all; a return
        // whose order never did cannot either. Filterable only, like orderProductStoreId.
        if (sorted) record.orderNetsuiteId = orderNetsuiteIds.get(sorted.first().orderId as String)
        // DAR-BE-151: and its OMS id, which the conclusion brain asks the order's payments by. Filterable only.
        if (sorted) record.orderId = normalize(sorted.first().orderId)
        // DAR-BE-118: and its total, 0 when its payment was taken back (gorjana "partial payment"), which is why it never did.
        if (sorted) record.orderGrandTotal = number(orderGrandTotals.get(sorted.first().orderId as String))
        record.statusId = node.statusId
        String entry = normalize(node.entryDate)
        record.entryDate = entry ? Instant.parse(entry).toEpochMilli() : null
        // DAR-BE-116 R8: the return's own date and how many whole days before its OMS entry it was made. A 2022 return
        // OMS records today (gorjana M263611) is old, not new, and was never meant to reach NetSuite. GraphQL only.
        String made = normalize(node.returnDate)
        record.returnDate = made ? Instant.parse(made).toEpochMilli() : null
        record.daysBeforeEntry = record.entryDate != null && record.returnDate != null ?
                Math.floorDiv(((long) record.entryDate) - ((long) record.returnDate), 86_400_000L) : null
        // Aditi 2026-10-24 (R8 F-100860): an exchange's order, and an open return holding it; set only when present.
        ((Map) ((Map) (lookups?.exchangeChains ?: [:])).get(node.returnId as String) ?: [:]).each { k, v -> if (v != null) record.put(k as String, v) }
        // DAR-BE-116 R8: the credit memo HotWax wrote to NetSuite. A lost-warranty return reaches NetSuite as only that,
        // never an RMA. Set only when present, so the REST-parity record shape is unchanged.
        String creditMemoId = activeIdentification(node, "NETSUITE_CM_ID")
        if (creditMemoId) record.netsuiteCreditMemoId = creditMemoId
        // DAR-UI-080: the AfterShip warranty the return was made under, for the audit finding. Set only when present.
        String warrantyId = activeIdentification(node, "AFTSHIP_WTY_RMA_ID")
        if (warrantyId) record.warrantyId = warrantyId
        record.returnTotal = number(total)
        // DAR-BE-192: the credit HotWax gave the return, which its NetSuite credit memo must carry (Aditi 2026-11-04: "HotWax
        // credit is the truth"); 0 when nothing was refunded. Only when the run asked for credits (withReturnCredit).
        if (lookups?.containsKey("returnCredits")) {
            record.returnCredit = number(((Map) lookups.returnCredits).get(node.returnId as String) ?: BigDecimal.ZERO)
        }
        // DAR-BE-445: the return's HotWax total (Aditi 2026-12-02: "the return total is correct in OMS"; an exchange's credit is
        // not it): its items not cancelled plus their adjustments, Shopify's refund bookkeeping left out (adjustmentTotalOf);
        // that bookkeeping's net apart, as returnRefundDiscrepancy. Only when adjustments were read.
        boolean differs = false
        if (lookups?.containsKey("returnAdjustments")) {
            List<Map> adjustments = (List<Map>) (((Map) lookups.returnAdjustments).get(node.returnId as String) ?: [])
            Set<String> cancelled = sorted.findAll { it.statusId == CANCELLED_ITEM }.collect { normalize(it.returnItemSeqId) } as Set<String>
            BigDecimal credited = sorted.findAll { it.statusId != CANCELLED_ITEM }
                    .inject(BigDecimal.ZERO) { BigDecimal sum, Map i -> sum + decimal(i.returnPrice) * decimal(i.returnQuantity) }
            record.returnGrandTotal = number(credited + adjustmentTotalOf(adjustments, cancelled))
            record.returnRefundDiscrepancy = number(refundDiscrepancyOf(adjustments))
            differs = refundDiffers(adjustments)
        }
        // DAR-BE-445: the part of the credit paid back to a Shopify gift card, which a memo can net out (0 when none).
        if (lookups?.containsKey("returnGiftCardRefunds")) {
            record.returnGiftCardRefund = number(((Map) lookups.returnGiftCardRefunds).get(node.returnId as String) ?: BigDecimal.ZERO)
        }
        // DAR-BE-445: what the credit memo carries (a rule compares one field, so it is worked out here), less the gift-card
        // part (Aditi 2026-12-02: the gift-card payment line "is intended for order and returns"): the total; or, where Shopify
        // refunded other than the total (refundDiffers), what was refunded, on any channel (Aditi 2026-12-02; gorjana POS memos
        // show the difference as a POS Tax Variance line, "fine"). Never the credit otherwise: an exchange's follows its
        // replacement order (M278161).
        if (record.containsKey("returnGrandTotal") && record.containsKey("returnGiftCardRefund")) {
            boolean followsRefund = record.containsKey("returnCredit") && differs
            BigDecimal carried = (followsRefund ? record.returnCredit : record.returnGrandTotal) as BigDecimal
            record.returnMemoTotal = number(carried - (record.returnGiftCardRefund as BigDecimal))
        }
        record.currencyUomId = node.currencyUomId
        record.returnChannelEnumId = node.returnChannelEnumId
        // DAR-BE-481: the facility the return comes back to (HotWax Return.destinationFacilityId), kept on the connector's
        // base so a finding about a return names it (Malbon's outstanding list, DAR-CLIENT-017). Blank is none.
        record.destinationFacilityId = normalize(node.destinationFacilityId)
        // DAR-BE-094 R8: who the return is from (DISCONTINUED on gorjana's discontinued-stock returns). Filterable only,
        // like orderProductStoreId: not in keepFieldsBase, so the compared record stays REST's.
        record.fromPartyId = normalize(node.fromPartyId)
        // DAR-BE-446: and, when that is one of HotWax's placeholder accounts (HAPPINESS_GUARANTEE), the account, which the
        // finding shows as the channel where the return has none (gorjana 633014).
        if (isPlaceholderParty(record.fromPartyId as String)) record.returnFromAccount = record.fromPartyId
        record.items = builtItems
        return record
    }

    /**
     * DAR-BE-192. The credit HotWax gives a return: the payments its responses refund (PAYMENT_REFUNDED), each payment
     * once however many responses name it (gorjana M246344: two responses, one 60.00 credit), summed. A response that
     * points at the replacement's SETTLED credit (M249948) is the same credit spent, not more of it.
     */
    static BigDecimal creditOf(List<Map> responses, String paymentMethodTypeId = null) {
        Map<String, BigDecimal> byPayment = [:]
        (responses ?: []).findAll { it != null }.eachWithIndex { Map r, int i ->
            Map p = (Map) r.paymentPreference
            if (p?.statusId != "PAYMENT_REFUNDED") return
            // DAR-BE-445: the part paid back by one method (GIFT_CARD); each payment still once.
            if (paymentMethodTypeId != null && p.paymentMethodTypeId != paymentMethodTypeId) return
            String id = normalize(r.orderPaymentPreferenceId) ?: "#${i}".toString()
            byPayment.putIfAbsent(id, decimal(p.maxAmount))
        }
        return byPayment.values().inject(BigDecimal.ZERO) { BigDecimal a, BigDecimal b -> a + b }
    }

    /**
     * DAR-BE-445: Shopify's refund bookkeeping on a return, never part of what it is worth: the line squaring HotWax's total
     * with what Shopify refunded, its pending twin (a pair nets out, M148534 -113.95 / +113.95) and the balancing line
     * (M252129). Gorjana's NetSuite memos carry none of them as such.
     */
    static final Set<String> REFUND_BOOKKEEPING = ["SHPFI_REFUND_DISCREP", "SHPFI_PEND_REF_DISC", "SHPFI_BALANCING_ADJ"] as Set<String>

    /**
     * DAR-BE-445: the refund discrepancy and its pending twin, netted (returnRefundDiscrepancy): what Shopify refunded short
     * of HotWax's total. Gorjana's POS memos carry it as a "POS Tax Variance" line (M272605 -26.61, M225011 -150.00).
     */
    static final Set<String> REFUND_DISCREPANCY = ["SHPFI_REFUND_DISCREP", "SHPFI_PEND_REF_DISC"] as Set<String>

    /** DAR-BE-445: Shopify's balancing line (refundDiffers): -50.00 on POS M293159, the whole total mirrored on admin M252000. */
    static final String BALANCING = "SHPFI_BALANCING_ADJ"

    /**
     * DAR-BE-446. A party HotWax did not mint: its placeholder accounts (HAPPINESS_GUARANTEE, BLIND_RETURN_CUST,
     * DISCONTINUED) are named codes, while every party it mints has digits (1133911, M505684; 17 of 17 probed on gorjana
     * 2026-12-02). HotWax keeps the placeholders as PERSON parties ("gorjana Bethesda"), so the party's type cannot tell.
     */
    static boolean isPlaceholderParty(String partyId) {
        return partyId != null && !partyId.isBlank() && !(partyId =~ /\d/)
    }

    /**
     * DAR-BE-446. The party whose name is an orderless return's customer: the one it is from, when it has no origin order
     * (its first item names none, as every origin-order field reads it) and that party is not a placeholder; else null.
     */
    static String customerPartyOf(Map node, List<Map> items) {
        List<Map> sorted = (items ?: []).findAll { it != null }.sort(false) { normalize(it.returnItemSeqId) ?: "" }
        if (sorted && normalize(sorted.first().orderId)) return null
        String party = normalize(node?.fromPartyId)
        return isPlaceholderParty(party) ? null : party
    }

    /** DAR-BE-445: a return item that was cancelled is not credited (636212 item 00002), so it is not in the total. */
    static final String CANCELLED_ITEM = "RETURN_CANCELLED"

    /** DAR-BE-445: a Shopify gift card, the payment method of a refund paid back to one (returnGiftCardRefund). */
    static final String GIFT_CARD = "EXT_SHOP_GFT_CARD"

    /**
     * DAR-BE-445. What a return's adjustments add to its items: promotion, tax and shipping, summed; Shopify's refund
     * bookkeeping (REFUND_BOOKKEEPING) and the lines on a cancelled item left out. Gorjana M278161: -55.00 promotion +
     * 15.67 tax = -39.33, so 220.00 of items is a 180.67 return.
     */
    static BigDecimal adjustmentTotalOf(List<Map> adjustments, Set<String> cancelledItemSeqIds = [] as Set<String>) {
        return (adjustments ?: []).findAll { it != null && !(it.returnAdjustmentTypeId in REFUND_BOOKKEEPING) &&
                !(normalize(it.returnItemSeqId) in cancelledItemSeqIds) }
                .inject(BigDecimal.ZERO) { BigDecimal sum, Map a -> sum + decimal(a.amount) }
    }

    /** DAR-BE-445: the refund discrepancy and its pending twin, summed (0 when none, or when a pair nets out). */
    static BigDecimal refundDiscrepancyOf(List<Map> adjustments) {
        return (adjustments ?: []).findAll { it != null && it.returnAdjustmentTypeId in REFUND_DISCREPANCY }
                .inject(BigDecimal.ZERO) { BigDecimal sum, Map a -> sum + decimal(a.amount) }
    }

    /**
     * DAR-BE-445: whether Shopify refunded other than the HotWax total, so the memo carries what was refunded: the refund
     * discrepancy and its pending twin, or the balancing lines, do not net to zero (a pair alone that nets out, M148534, is
     * no difference). UAT play 3: POS M293159's -50.00 balancing line, memo 303.85 = the refund.
     */
    static boolean refundDiffers(List<Map> adjustments) {
        BigDecimal balancing = (adjustments ?: []).findAll { it != null && it.returnAdjustmentTypeId == BALANCING }
                .inject(BigDecimal.ZERO) { BigDecimal sum, Map a -> sum + decimal(a.amount) }
        return refundDiscrepancyOf(adjustments).signum() != 0 || balancing.signum() != 0
    }

    /** A response's number to add or multiply, its scale kept; blank, NaN or one BoundedDecimal cannot bound adds nothing (OC242). */
    private static BigDecimal decimal(Object v) {
        BigDecimal number = BoundedDecimal.exact(v)
        return number != null ? number : BigDecimal.ZERO
    }

    /**
     * Value-equal to REST and printable: BigDecimal("140").stripTrailingZeros() alone prints 1.4E+2. Blank is 0; NaN or a
     * number BoundedDecimal cannot bound is no number (OC242: 1E999999999 is never written out).
     */
    private static BigDecimal number(Object v) {
        if (v == null) return null
        if (!v.toString().trim()) return BigDecimal.ZERO
        BigDecimal number = BoundedDecimal.of(v)
        return number != null ? new BigDecimal(number.toPlainString()) : null
    }

    private static String normalize(Object v) {
        String s = v?.toString()?.trim()
        return s ?: null
    }
}
