package darpan.hotwax.oms

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-040 fix 3. GraphQL nodes -> the record reconciliationReturns emits. Every rule below was measured
 * on gorjana prod 2026-10-03 (tools/live-probes/OmsReturnsGqlParityProbe): 110 settled returns built this
 * way matched REST on every field, items included, with zero mismatches.
 */
class OmsGqlReturnAssemblerTests {

    private static Map node(Map overrides = [:]) {
        return [returnId: "M247650", statusId: "RETURN_COMPLETED", entryDate: "2026-10-02T14:04:00.688Z",
                externalId: "1111455105155", currencyUomId: "USD", returnChannelEnumId: "ADMIN_RTN_CHANNEL",
                identifications: [[returnIdentificationTypeId: "SHOPIFY_RTN_ID", idValue: "1111455105155", thruDate: null]]] + overrides
    }

    private static Map item(Map overrides = [:]) {
        return [returnId: "M247650", returnItemSeqId: "01", orderId: "GR1", orderItemSeqId: "00101", productId: "10203",
                returnQuantity: 1, receivedQuantity: 0, returnPrice: 140.000, returnReasonId: "UNKNOWN",
                statusId: "RETURN_COMPLETED", returnTypeId: "RTN_REFUND"] + overrides
    }

    private static Map lookups() {
        return [orderExternalIds: [GR1: "7186636636291"], orderItemExternalIds: ["GR1|00101": "16501091238019"],
                productNames: ["10203": "219-001-G"], orderProductStoreIds: [GR1: "STORE"], orderNetsuiteIds: [GR1: "NS9"]]
    }

    @Test
    void aSettledReturnBuildsTheRestRecordExactly() {
        // The REST record for M247650, as reconciliationReturns returned it.
        Map expected = [returnId: "M247650", shopifyReturnId: "1111455105155", externalId: "1111455105155",
                        orderExternalId: "7186636636291", statusId: "RETURN_COMPLETED", entryDate: 1790949840688L,
                        returnTotal: 140, currencyUomId: "USD", returnChannelEnumId: "ADMIN_RTN_CHANNEL",
                        items: [[returnItemSeqId: "01", orderItemExternalId: "16501091238019", productId: "10203",
                                 sku: "219-001-G", returnQuantity: 1, receivedQuantity: 0, returnPrice: 140, lineAmount: 140,
                                 returnReasonId: "UNKNOWN", returnTypeId: "RTN_REFUND", returnItemStatusId: "RETURN_COMPLETED"]]]

        Map built = OmsGqlReturnAssembler.build(node(), [item()], lookups())

        // orderProductStoreId (DAR-BE-068) is the one GraphQL-only key: filterable, never in keepFieldsBase, so
        // projection strips it and the compared record stays identical to REST's. DAR-BE-481: destinationFacilityId is
        // GraphQL-only too (REST never read it), kept so a finding names the facility.
        List<String> gqlOnly = ["orderProductStoreId", "orderNetsuiteId", "orderGrandTotal", "fromPartyId", "returnDate", "daysBeforeEntry", "orderId",
                                "destinationFacilityId"]
        assertEquals(expected.keySet().toList(), built.keySet().toList() - gqlOnly, "same keys, same order as REST")
        assertEquals(expected.toString(), normalized(built.findAll { !(it.key in gqlOnly) }).toString())
    }

    @Test
    void theOldEnumWinsWhenBothShopifyTypesArePresent() {
        // 67/67 on the live sample: REST exposes SHOPIFY_RTN_ID over SHOPIFY_RETURN_ID.
        Map n = node(identifications: [[returnIdentificationTypeId: "SHOPIFY_RETURN_ID", idValue: "37501665411"],
                                       [returnIdentificationTypeId: "SHOPIFY_RTN_ID", idValue: "1111457071235"]])
        assertEquals("1111457071235", OmsGqlReturnAssembler.shopifyReturnId(n))
    }

    @Test
    void aPendingReturnCarriesItsShopifyReturnIdAndABlankExternalId() {
        Map n = node(statusId: "RETURN_REQUESTED", externalId: null,
                identifications: [[returnIdentificationTypeId: "SHOPIFY_RETURN_ID", idValue: "37447008387"],
                                  [returnIdentificationTypeId: "NETSUITE_RMA_ID", idValue: "80249409"]])
        Map built = OmsGqlReturnAssembler.build(n, [item()], lookups())
        assertEquals("37447008387", built.shopifyReturnId)
        assertTrue(built.containsKey("externalId"), "externalId stays a key so the join-key fallback can see it blank")
        assertNull(built.externalId)
        assertEquals(OmsGqlReturnAssembler.KEEP, OmsGqlReturnAssembler.classify(n))
    }

    @Test
    void aReturnWithNoItemsHasNoOrderExternalIdKeyAndAZeroTotal() {
        // REST omits the key (it does not send null) — and filters treat absent and null differently.
        Map built = OmsGqlReturnAssembler.build(node(), [], lookups())
        assertFalse(built.containsKey("orderExternalId"))
        assertEquals("0", built.returnTotal.toString())
        assertEquals([], built.items)
    }

    /** DAR-BE-151: the brain asks an order's payments by its OMS id, which the return's Shopify id is not. */
    @Test
    void aReturnCarriesItsOmsOrderId() {
        assertEquals("GR1", OmsGqlReturnAssembler.build(node(), [item()], lookups()).orderId)
        assertFalse(OmsGqlReturnAssembler.build(node(), [], lookups()).containsKey("orderId"))
    }

    @Test
    void aReturnCarriesItsOriginOrdersProductStore() {
        // DAR-BE-068. Return.productStoreId was null on all 400 gorjana returns sampled 2026-10-16, so the
        // store a return belongs to is its ORIGIN ORDER's — the same order orderExternalId names.
        Map built = OmsGqlReturnAssembler.build(node(), [item()], lookups())
        assertEquals("STORE", built.orderProductStoreId)
    }

    /**
     * DAR-BE-116 R8, Aditi 2026-10-23: "this is an old return that is not expected to be synced to NS.. from 2022". OMS entered
     * gorjana's M263611 on 2026-10-21 for a return dated 2022-06-06; how long before its entry a return was made is what
     * tells an old return recorded late from a new one.
     */
    /**
     * DAR-BE-116 R8 (F-104607, gorjana M262072 on 2026-10-23): a lost-warranty return reaches NetSuite as a credit memo
     * only, never an RMA, so the record carries the NETSUITE_CM_ID HotWax wrote; absent when it has none, keeping REST's shape.
     */
    @Test
    void aReturnCarriesTheCreditMemoItReachedNetsuiteAs() {
        List idents = [[returnIdentificationTypeId: "AFTSHIP_WTY_RMA_ID", idValue: "4JF7BF7F", thruDate: null],
                       [returnIdentificationTypeId: "NETSUITE_CM_ID", idValue: "80963979", thruDate: null]]
        assertEquals("80963979", OmsGqlReturnAssembler.build(node(identifications: idents), [item()], lookups()).netsuiteCreditMemoId)
        List ended = [[returnIdentificationTypeId: "NETSUITE_CM_ID", idValue: "80963979", thruDate: "2026-10-19T17:05:10.315Z"]]
        assertFalse(OmsGqlReturnAssembler.build(node(identifications: ended), [item()], lookups()).containsKey("netsuiteCreditMemoId"))
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("netsuiteCreditMemoId"))
    }

    /**
     * DAR-BE-192 (probed gorjana returns, 2026-11-04): the credit is each refunded payment once. M246344 names its 60.00
     * credit twice; M249948's second response is the replacement's SETTLED credit, the same money spent; M250443's
     * credit carries its 5.37 tax.
     */
    @Test
    void theCreditIsEachRefundedPaymentOnceSummed() {
        Closure resp = { String id, String status, Object amount -> [orderPaymentPreferenceId: id, paymentPreference: [statusId: status, maxAmount: amount]] }
        Closure same = { String expected, BigDecimal actual -> assertEquals(0, new BigDecimal(expected).compareTo(actual), "${expected} vs ${actual}") }
        same("60", OmsGqlReturnAssembler.creditOf([resp("P1", "PAYMENT_REFUNDED", "60.000"), resp("P1", "PAYMENT_REFUNDED", "60.000")]))
        same("85.1", OmsGqlReturnAssembler.creditOf([resp("P1", "PAYMENT_REFUNDED", 85.1), resp("P9", "PAYMENT_SETTLED", 85.1)]))
        same("65.37", OmsGqlReturnAssembler.creditOf([resp("P1", "PAYMENT_REFUNDED", "60.00"), resp("P2", "PAYMENT_REFUNDED", "5.37")]))
        same("0", OmsGqlReturnAssembler.creditOf([[orderPaymentPreferenceId: null, paymentPreference: null]]))
        same("0", OmsGqlReturnAssembler.creditOf(null))
    }

    /** DAR-BE-192: returnCredit is written only when credits were read; a return with none read carries 0. */
    @Test
    void aReturnCarriesItsCreditOnlyWhenCreditsWereRead() {
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("returnCredit"))
        assertEquals(0, OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnCredits: [:]]).returnCredit as int)
        assertEquals(new BigDecimal("60.37"), OmsGqlReturnAssembler.build(node(), [item()],
                lookups() + [returnCredits: [M247650: new BigDecimal("60.370")]]).returnCredit)
    }

    /**
     * DAR-BE-445. A return's HotWax total: its items not cancelled, plus every adjustment except Shopify's refund
     * bookkeeping (refund discrepancy, its pending twin, balancing) and those on a cancelled item. Each shape from gorjana,
     * checked against its NetSuite memo (UAT play 2, 2026-12-02):
     * M278161 220.00 - 55.00 promotion + 15.67 tax = 180.67; M148534 a discrepancy pair (-113.95 / +113.95) nets out, memo
     * 113.95 = 143.00 - 35.75 + 6.70; M252129 the pair plus a balancing line, memo 499.43; 636212 item 00002 (38.00) cancelled,
     * memo 209.05 = 194.00 + 15.05. The discrepancy is written apart (returnRefundDiscrepancy): POS memos carry it as a
     * "POS Tax Variance" line (M272605: 75.00 + 6.19 - 26.61 = 54.58), AfterShip memos do not.
     */
    @Test
    void aReturnsTotalLeavesOutCancelledItemsAndShopifysRefundBookkeeping() {
        Closure same = { String expected, Object actual -> assertEquals(0, new BigDecimal(expected).compareTo(actual as BigDecimal), "${expected} vs ${actual}") }
        Closure built = { List<Map> items, List<Map> adjustments ->
            OmsGqlReturnAssembler.build(node(), items, lookups() + [returnAdjustments: [M247650: adjustments]]) }

        Map m278161 = built([item(returnPrice: 220)], [adj("RET_EXT_PRM_ADJ", -55, "01"), adj("RET_SALES_TAX_ADJ", 9.9, "01"),
                adj("RET_SALES_TAX_ADJ", "0.41", "01"), adj("RET_SALES_TAX_ADJ", 3.71, "01"), adj("RET_SALES_TAX_ADJ", 1.65, "01")])
        same("180.67", m278161.returnGrandTotal)
        same("0", m278161.returnRefundDiscrepancy)
        assertEquals(220, m278161.returnTotal as int, "returnTotal stays the items alone")

        Map m148534 = built([item(returnItemSeqId: "01", returnPrice: 38), item(returnItemSeqId: "02", returnPrice: 55), item(returnItemSeqId: "03", returnPrice: 50)],
                [adj("SHPFI_REFUND_DISCREP", "-113.95"), adj("SHPFI_PEND_REF_DISC", "113.95"), adj("RET_EXT_PRM_ADJ", "-9.5", "01"),
                 adj("RET_SALES_TAX_ADJ", "1.78", "01"), adj("RET_EXT_PRM_ADJ", "-13.75", "02"), adj("RET_SALES_TAX_ADJ", "2.58", "02"),
                 adj("RET_EXT_PRM_ADJ", "-12.5", "03"), adj("RET_SALES_TAX_ADJ", "2.34", "03")])
        same("113.95", m148534.returnGrandTotal)
        same("0", m148534.returnRefundDiscrepancy)

        Map m252129 = built([item(returnPrice: "499.43")], [adj("SHPFI_REFUND_DISCREP", "-499.43"), adj("SHPFI_PEND_REF_DISC", "499.43"),
                adj("SHPFI_BALANCING_ADJ", "499.43")])
        same("499.43", m252129.returnGrandTotal)
        same("0", m252129.returnRefundDiscrepancy)

        Map m272605 = built([item(returnPrice: 75)], [adj("SHPFI_REFUND_DISCREP", "-26.61"), adj("RET_SALES_TAX_ADJ", "4.69", "01"),
                adj("RET_SALES_TAX_ADJ", "0.75", "01"), adj("RET_SALES_TAX_ADJ", "0.75", "01")])
        same("81.19", m272605.returnGrandTotal)
        same("-26.61", m272605.returnRefundDiscrepancy)

        Map r636212 = built([item(returnItemSeqId: "00001", returnPrice: 72), item(returnItemSeqId: "00002", returnPrice: 38, statusId: "RETURN_CANCELLED"),
                             item(returnItemSeqId: "00003", returnPrice: 42), item(returnItemSeqId: "00004", returnPrice: 42), item(returnItemSeqId: "00005", returnPrice: 38)],
                [adj("RET_SALES_TAX_ADJ", "5.58", "00001"), adj("RET_SALES_TAX_ADJ", "3.26", "00003"), adj("RET_SALES_TAX_ADJ", "3.26", "00004"),
                 adj("RET_SALES_TAX_ADJ", "2.95", "00005"), adj("RET_SALES_TAX_ADJ", "2.95", "00002")])
        same("209.05", r636212.returnGrandTotal)
        assertEquals(232, r636212.returnTotal as int, "returnTotal stays every item, as REST gave it")

        same("140", built([item()], [adj("RET_SALES_TAX_ADJ", null), adj("RET_SALES_TAX_ADJ", "")]).returnGrandTotal)
    }

    /** DAR-BE-445: returnGrandTotal is written only when adjustments were read; a return with none read is its items. */
    @Test
    void aReturnCarriesItsGrandTotalOnlyWhenAdjustmentsWereRead() {
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("returnGrandTotal"))
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnCredits: [:]]).containsKey("returnGrandTotal"))
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("returnRefundDiscrepancy"))
        assertEquals(new BigDecimal("140"), OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnAdjustments: [:]]).returnGrandTotal)
    }

    /**
     * DAR-BE-445: the part of the credit refunded to a Shopify gift card, which gorjana's NetSuite memos net out with a
     * redemption line (105 open R9 findings, 0 of 321 passing returns). M272934: 942.83 to gift cards over four payments, 450
     * store credit and 248.89 card; its memo is 698.89. Each payment once, refunded only, as the credit counts them.
     */
    @Test
    void theGiftCardRefundIsTheCreditPaidBackToGiftCards() {
        Closure resp = { String id, String method, String status, Object amount ->
            [orderPaymentPreferenceId: id, paymentPreference: [paymentMethodTypeId: method, statusId: status, maxAmount: amount]] }
        Closure same = { String expected, BigDecimal actual -> assertEquals(0, new BigDecimal(expected).compareTo(actual), "${expected} vs ${actual}") }
        String gc = OmsGqlReturnAssembler.GIFT_CARD
        List<Map> m272934 = [resp("P1", gc, "PAYMENT_REFUNDED", "482.16"), resp("P2", gc, "PAYMENT_REFUNDED", "160.67"),
                             resp("P3", gc, "PAYMENT_REFUNDED", "200.00"), resp("P4", gc, "PAYMENT_REFUNDED", "100.00"),
                             resp("P5", "SHOP_STORE_CREDIT", "PAYMENT_REFUNDED", "450"), resp("P6", "EXT_SHOP_PAYMENTS", "PAYMENT_REFUNDED", "248.89"),
                             resp("P1", gc, "PAYMENT_REFUNDED", "482.16"), resp("P9", gc, "PAYMENT_SETTLED", "75")]
        same("942.83", OmsGqlReturnAssembler.creditOf(m272934, gc))
        same("1641.72", OmsGqlReturnAssembler.creditOf(m272934))
        same("0", OmsGqlReturnAssembler.creditOf([resp("P6", "EXT_SHOP_PAYMENTS", "PAYMENT_REFUNDED", "60")], gc))
        same("0", OmsGqlReturnAssembler.creditOf(null, gc))

        Map lk = lookups() + [returnGiftCardRefunds: [M247650: new BigDecimal("942.83")]]
        assertEquals(new BigDecimal("942.83"), OmsGqlReturnAssembler.build(node(), [item()], lk).returnGiftCardRefund)
        assertEquals(0, OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnGiftCardRefunds: [:]]).returnGiftCardRefund as int)
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnCredits: [:]]).containsKey("returnGiftCardRefund"))
    }

    /**
     * DAR-BE-445: what a credit memo carries. Aditi 2026-12-02: the gift-card payment line "is intended for order and
     * returns", so a memo is the return's total less the part refunded to a gift card. M276260: 368.00 + 28.52 tax, 16.17
     * to a gift card, memo 380.35; M271268: 255.28 all to a gift card, memo 0.00. Written only when both were read.
     */
    @Test
    void aMemoCarriesTheReturnTotalLessItsGiftCardRefund() {
        Closure same = { String expected, Object actual -> assertEquals(0, new BigDecimal(expected).compareTo(actual as BigDecimal), "${expected} vs ${actual}") }
        Closure both = { String adjustments, String giftCard ->
            lookups() + [returnAdjustments: [M247650: [adj("RET_SALES_TAX_ADJ", adjustments)]], returnGiftCardRefunds: [M247650: new BigDecimal(giftCard)]] }

        Map m276260 = OmsGqlReturnAssembler.build(node(), [item(returnPrice: 368)], both("28.52", "16.17"))
        same("396.52", m276260.returnGrandTotal)
        same("380.35", m276260.returnMemoTotal)
        same("0", OmsGqlReturnAssembler.build(node(), [item(returnPrice: new BigDecimal("255.28"))], both("0", "255.28")).returnMemoTotal)
        same("180.67", OmsGqlReturnAssembler.build(node(), [item(returnPrice: 220)], both("-39.33", "0")).returnMemoTotal)
        same("140", OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnAdjustments: [:], returnGiftCardRefunds: [:]]).returnMemoTotal)

        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnAdjustments: [:]]).containsKey("returnMemoTotal"))
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups() + [returnGiftCardRefunds: [:]]).containsKey("returnMemoTotal"))
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("returnMemoTotal"))
    }

    /**
     * DAR-BE-445: where Shopify refunded other than the HotWax total (a refund discrepancy), a memo carries what was refunded,
     * on any channel (Aditi 2026-12-02: "POS tax variance is fine, close those"; then every channel). Gorjana: POS M272605
     * 81.19 total, -26.61, 54.58 refunded, memo 54.58 (the difference a POS Tax Variance line); POS M289635 100.00 refunded
     * to a gift card, memo 0.00; POS M291077 1147.25, -1068.84, 100.00 refunded, memo 100.00 (total plus discrepancy would be
     * 78.41); AfterShip M271480 419.04, -179.04, 240.00 store credit, memo 240.00. With no discrepancy the memo is the total:
     * an exchange's credit follows its replacement order (M278161 235.67 credit, 180.67 memo), and a pair nets to none.
     * A balancing line that does not net out is the same refund difference (UAT play 3): POS M293159 325.00 + 28.85 tax,
     * -50.00 balancing, 303.85 refunded, memo 303.85; admin M252000's mirrors its whole total, 292.19 refunded and memo.
     */
    @Test
    void aMemoWithARefundDiscrepancyCarriesWhatWasRefunded() {
        Closure same = { String expected, Object actual -> assertEquals(0, new BigDecimal(expected).compareTo(actual as BigDecimal), "${expected} vs ${actual}") }
        Closure memo = { String channel, Object price, List<Map> adjustments, String credit, String giftCard ->
            Map lk = lookups() + [returnAdjustments: [M247650: adjustments], returnCredits: [M247650: new BigDecimal(credit)],
                                  returnGiftCardRefunds: [M247650: new BigDecimal(giftCard)]]
            OmsGqlReturnAssembler.build(node(returnChannelEnumId: channel), [item(returnPrice: price)], lk).returnMemoTotal }
        List<Map> m272605 = [adj("SHPFI_REFUND_DISCREP", "-26.61"), adj("RET_SALES_TAX_ADJ", "6.19", "01")]

        same("54.58", memo("POS_RTN_CHANNEL", 75, m272605, "54.58", "0"))
        same("54.58", memo("AFTSHIP_RTN_CHANNEL", 75, m272605, "54.58", "0"))
        same("240", memo("AFTSHIP_RTN_CHANNEL", 419.04, [adj("SHPFI_REFUND_DISCREP", "-179.04")], "240", "0"))
        same("0", memo("POS_RTN_CHANNEL", 305, [adj("SHPFI_REFUND_DISCREP", "-223.3"), adj("RET_SALES_TAX_ADJ", "18.3", "01")], "100", "100"))
        same("100", memo("POS_RTN_CHANNEL", 1147.25, [adj("SHPFI_REFUND_DISCREP", "-1068.84")], "100", "0"))
        same("180.67", memo("AFTSHIP_RTN_CHANNEL", 220, [adj("EXT_PROMO_ADJUSTMENT", "-55"), adj("RET_SALES_TAX_ADJ", "15.67", "01")], "235.67", "0"))
        same("113.95", memo("POS_RTN_CHANNEL", 113.95, [adj("SHPFI_REFUND_DISCREP", "-113.95"), adj("SHPFI_PEND_REF_DISC", "113.95")], "0", "0"))
        same("303.85", memo("POS_RTN_CHANNEL", 325, [adj("SHPFI_BALANCING_ADJ", "-50"), adj("RET_SALES_TAX_ADJ", "28.85", "01")], "303.85", "0"))
        same("292.19", memo("ADMIN_RTN_CHANNEL", 292.19, [adj("SHPFI_BALANCING_ADJ", "292.19")], "292.19", "0"))
        same("499.43", memo("ADMIN_RTN_CHANNEL", 499.43, [adj("SHPFI_REFUND_DISCREP", "-499.43"), adj("SHPFI_PEND_REF_DISC", "499.43"),
                adj("SHPFI_BALANCING_ADJ", "499.43")], "499.43", "0"))
        same("353.85", memo("POS_RTN_CHANNEL", 325, [adj("SHPFI_BALANCING_ADJ", "-50"), adj("SHPFI_BALANCING_ADJ", "50"),
                adj("RET_SALES_TAX_ADJ", "28.85", "01")], "303.85", "0"))
        Map built = OmsGqlReturnAssembler.build(node(returnChannelEnumId: "POS_RTN_CHANNEL"), [item(returnPrice: 75)],
                lookups() + [returnAdjustments: [M247650: m272605], returnCredits: [M247650: new BigDecimal("54.58")],
                             returnGiftCardRefunds: [M247650: BigDecimal.ZERO]])
        same("81.19", built.returnGrandTotal)
        same("-26.61", built.returnRefundDiscrepancy)
        assertFalse(built.containsKey("returnTotalLessGiftCard"), "one memo field")
    }

    private static Map adj(String type, Object amount, String returnItemSeqId = "_NA_") {
        return [returnId: "M247650", returnAdjustmentTypeId: type, amount: amount, returnItemSeqId: returnItemSeqId]
    }

    /** DAR-UI-080 (gorjana M263376 -> 6URJ7WK3): a warranty return carries its AfterShip warranty id; others have no key. */
    @Test
    void aWarrantyReturnCarriesItsWarrantyId() {
        List idents = [[returnIdentificationTypeId: "AFTSHIP_WTY_RMA_ID", idValue: "6URJ7WK3", thruDate: null],
                       [returnIdentificationTypeId: "SHOPIFY_RETURN_ID", idValue: "38318243971", thruDate: null]]
        assertEquals("6URJ7WK3", OmsGqlReturnAssembler.build(node(identifications: idents), [item()], lookups()).warrantyId)
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("warrantyId"))
    }

    /** DAR-UI-080: a return names its origin order by name and date; no key when the lookup did not answer. */
    @Test
    void aReturnCarriesItsOriginOrdersName() {
        Map built = OmsGqlReturnAssembler.build(node(), [item()], lookups() + [orderNames: [GR1: "#GOR195470263"], orderDates: [GR1: "2026-09-02T17:11:40Z"], orderCustomers: [GR1: "Ada Lovelace"]])
        assertEquals(["#GOR195470263", "2026-09-02T17:11:40Z", "Ada Lovelace"], [built.orderName, built.orderDate, built.customerName])
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("orderName"))
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("orderDate"))
    }

    /** DAR-BE-446 (Aditi 2026-12-02 on R2 633014: "why the blanks for channel and customer"): the origin order's channel. */
    @Test
    void aReturnCarriesItsOriginOrdersSalesChannel() {
        Map built = OmsGqlReturnAssembler.build(node(), [item()], lookups() + [orderSalesChannels: [GR1: "POS_SALES_CHANNEL"]])
        assertEquals("POS_SALES_CHANNEL", built.orderSalesChannelEnumId)
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("orderSalesChannelEnumId"))
    }

    /**
     * DAR-BE-446. A return with no origin order (gorjana's Happiness Guarantee returns) names the customer it is from;
     * one from HotWax's placeholder account (HAPPINESS_GUARANTEE, kept as a PERSON "gorjana Bethesda") names that account
     * instead, never as a customer. HotWax mints party ids with digits; its placeholders have none (17 of 17 probed).
     */
    @Test
    void anOrderlessReturnNamesTheCustomerOrAccountItIsFrom() {
        Map names = [partyNames: [M505684: "Cristina Mieth", HAPPINESS_GUARANTEE: "gorjana Bethesda"]]
        Map orderless = [orderId: null, orderItemSeqId: null]
        Map fromCustomer = OmsGqlReturnAssembler.build(node(returnId: "633819", fromPartyId: "M505684"), [item(orderless)], lookups() + names)
        assertEquals("Cristina Mieth", fromCustomer.customerName)
        assertFalse(fromCustomer.containsKey("returnFromAccount"))
        Map withOrder = OmsGqlReturnAssembler.build(node(fromPartyId: "M505684"), [item()], lookups() + names + [orderCustomers: [GR1: "Ada Lovelace"]])
        assertEquals("Ada Lovelace", withOrder.customerName, "an origin order's customer stays the return's")
        Map fromAccount = OmsGqlReturnAssembler.build(node(returnId: "633014", fromPartyId: "HAPPINESS_GUARANTEE", returnChannelEnumId: null),
                [item(orderless)], lookups() + names)
        assertFalse(fromAccount.containsKey("customerName"))
        assertEquals("HAPPINESS_GUARANTEE", fromAccount.returnFromAccount)
        assertEquals(["BLIND_RETURN_CUST", "DISCONTINUED"], ["BLIND_RETURN_CUST", "DISCONTINUED", "1133911", "M505684", null, ""]
                .findAll { OmsGqlReturnAssembler.isPlaceholderParty(it as String) })
        assertFalse(OmsGqlReturnAssembler.build(node(), [item()], lookups()).containsKey("returnFromAccount"))
    }

    @Test
    void aReturnCarriesTheFacilityItComesBackTo() {
        // DAR-BE-481 (Malbon DAR-CLIENT-017): a return's HotWax facility, which a finding about a return missing from
        // NetSuite names beside the location.
        assertEquals("100009", OmsGqlReturnAssembler.build(node(destinationFacilityId: " 100009 "), [item()], lookups()).destinationFacilityId)
        Map none = OmsGqlReturnAssembler.build(node(destinationFacilityId: " "), [item()], lookups())
        assertTrue(none.containsKey("destinationFacilityId"))
        assertNull(none.destinationFacilityId, "a blank facility is none, never invented")
        assertNull(OmsGqlReturnAssembler.build(node(), [item()], lookups()).destinationFacilityId)
    }

    @Test
    void aReturnCarriesItsOwnDateAndHowLongBeforeItsEntryItWasMade() {
        Map old = OmsGqlReturnAssembler.build(node(entryDate: "2026-10-21T21:31:59.301Z", returnDate: "2022-06-06T20:37:51Z"), [item()], lookups())
        assertEquals(java.time.Instant.parse("2022-06-06T20:37:51Z").toEpochMilli(), old.returnDate)
        assertEquals(1598L, old.daysBeforeEntry)
        Map fresh = OmsGqlReturnAssembler.build(node(entryDate: "2026-10-21T16:48:40.064Z", returnDate: "2026-10-21T16:32:59Z"), [item()], lookups())
        assertEquals(0L, fresh.daysBeforeEntry)
        assertNull(OmsGqlReturnAssembler.build(node(), [item()], lookups()).daysBeforeEntry, "no return date: unknown, not zero")
    }

    /** DAR-BE-116 R8, Aditi 2026-10-23: "the source order is not in NS... that is why this also is not in NS". */
    @Test
    void aReturnCarriesWhetherItsOriginOrderReachedNetSuite() {
        assertEquals("NS9", OmsGqlReturnAssembler.build(node(), [item()], lookups()).orderNetsuiteId)
        assertNull(OmsGqlReturnAssembler.build(node(), [item()], lookups() + [orderNetsuiteIds: [:]]).orderNetsuiteId,
                "an order HotWax holds no NetSuite id for")
    }

    /** DAR-BE-094 R8, Aditi 2026-10-23: "exclude returns with fromPartyId: DISCONTINUED". Filterable like the store. */
    @Test
    void aReturnCarriesWhoItIsFromSoAnExclusionCanDropIt() {
        assertTrue(OmsGqlQueries.returnsDocument().contains("fromPartyId"), "the returns query asks for it")
        Map discontinued = OmsGqlReturnAssembler.build(node(fromPartyId: "DISCONTINUED"), [item()], lookups())
        Map customer = OmsGqlReturnAssembler.build(node(fromPartyId: "10456"), [item()], lookups())
        assertEquals("DISCONTINUED", discontinued.fromPartyId)
        List rules = darpan.reconciliation.source.SourceFilterSupport.parseRules([[sequenceNum: 1, fieldExpression: "fromPartyId",
                operator: "EXCLUDE_IN", filterValues: "DISCONTINUED"]])
        assertNotNull(darpan.reconciliation.source.SourceFilterSupport.evaluate(discontinued, rules), "DISCONTINUED is excluded")
        assertNull(darpan.reconciliation.source.SourceFilterSupport.evaluate(customer, rules), "a customer's return is kept")
        assertNull(darpan.reconciliation.source.SourceFilterSupport.evaluate(OmsGqlReturnAssembler.build(node(), [item()], lookups()), rules),
                "no party: kept")
    }

    @Test
    void aReturnWithNoItemsHasNoOriginOrderProductStoreKey() {
        // No item, no origin order: absent, so an INCLUDE_IN store rule drops it as FIELD_ABSENT and an
        // EXCLUDE_IN rule keeps it — the filter's own semantics, not a guessed store.
        Map built = OmsGqlReturnAssembler.build(node(), [], lookups())
        assertFalse(built.containsKey("orderProductStoreId"))
    }

    @Test
    void returnTotalIsPriceTimesQuantityOverTheItems() {
        Map built = OmsGqlReturnAssembler.build(node(), [item(returnQuantity: 2, returnPrice: 32.5),
                item(returnItemSeqId: "02", returnQuantity: 1, returnPrice: 10)], lookups())
        assertEquals("75", built.returnTotal.toString())
        assertEquals(["01", "02"], (built.items as List)*.returnItemSeqId)
        assertEquals("65", (built.items as List)[0].lineAmount.toString())
    }

    @Test
    void entryDateIsEpochMillisLikeRest() {
        assertEquals(1790949840688L, OmsGqlReturnAssembler.build(node(), [], lookups()).entryDate)
    }

    @Test
    void numbersNeverSerializeInScientificNotation() {
        // BigDecimal("140").stripTrailingZeros() prints 1.4E+2; the record must print 140.
        Map built = OmsGqlReturnAssembler.build(node(), [item(returnPrice: "140.0000")], lookups())
        assertEquals("140", built.returnTotal.toString())
        assertEquals("140", (built.items as List)[0].returnPrice.toString())
    }

    @Test
    void aReturnWithNoShopifyReferenceIsExcludedLikeRest() {
        // AfterShip warranty / NetSuite-only returns: Shopify never emits them, REST excluded them server-side.
        Map n = node(externalId: null, identifications: [[returnIdentificationTypeId: "AFTSHIP_WTY_RMA_ID", idValue: "W1"],
                                                         [returnIdentificationTypeId: "NETSUITE_RMA_ID", idValue: "80249409"]])
        assertEquals(OmsGqlReturnAssembler.NO_SHOPIFY_REF, OmsGqlReturnAssembler.classify(n))
    }

    @Test
    void aNonNumericShopifyTypedValueIsNotAShopifyReference() {
        // SHOPIFY_RETURN_ID also holds "WARRANTY-<hex>" on gorjana; a Shopify id is numeric.
        Map n = node(externalId: null, identifications: [[returnIdentificationTypeId: "SHOPIFY_RETURN_ID",
                                                          idValue: "WARRANTY-432e3062a53a4c599400760f57578ee9"]])
        assertNull(OmsGqlReturnAssembler.shopifyReturnId(n))
        assertEquals(OmsGqlReturnAssembler.NO_SHOPIFY_REF, OmsGqlReturnAssembler.classify(n))
    }

    @Test
    void anExpiredIdentificationIsIgnored() {
        Map n = node(identifications: [[returnIdentificationTypeId: "SHOPIFY_RTN_ID", idValue: "111", thruDate: "2020-01-01T00:00:00Z"],
                                       [returnIdentificationTypeId: "SHOPIFY_RETURN_ID", idValue: "222", thruDate: null]])
        assertEquals("222", OmsGqlReturnAssembler.shopifyReturnId(n))
    }

    @Test
    void aCancelledReturnIsExcludedByDefault() {
        // REST never served them, and the Shopify side suppresses closed unrefunded returns (DAR-BE-027).
        assertEquals(OmsGqlReturnAssembler.CANCELLED, OmsGqlReturnAssembler.classify(node(statusId: "RETURN_CANCELLED")))
    }

    @Test
    void aMissingLookupLeavesTheFieldNullRatherThanInventingIt() {
        Map built = OmsGqlReturnAssembler.build(node(), [item(productId: "999", orderItemSeqId: "00999")], lookups())
        Map i = (built.items as List)[0] as Map
        assertTrue(i.containsKey("sku")); assertNull(i.sku)
        assertTrue(i.containsKey("orderItemExternalId")); assertNull(i.orderItemExternalId)
    }

    /** Compare as REST does: numbers by value, not by BigDecimal scale or Integer-vs-Long type. */
    private static Object normalized(Object v) {
        if (v instanceof Map) return ((Map) v).collectEntries { k, x -> [(k): normalized(x)] }
        if (v instanceof List) return ((List) v).collect { normalized(it) }
        if (v instanceof Number && !(v instanceof Long && ((Long) v) > Integer.MAX_VALUE)) {
            BigDecimal d = new BigDecimal(v.toString())
            return d.stripTrailingZeros().scale() <= 0 ? d.toBigInteger() : d
        }
        return v
    }
}
