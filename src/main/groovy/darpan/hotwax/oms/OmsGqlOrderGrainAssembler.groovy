package darpan.hotwax.oms

import darpan.common.BoundedDecimal

/**
 * GraphQL order nodes (+ the page's EXCHANGE assocs) -> documents the REST shaper accepts unchanged.
 *
 * THE EXCHANGE GRAFT IS THE POINT. OmsExtractSupport.containsExchangeOrderAssociation scans the
 * whole document for orderItemAssocTypeId == EXCHANGE, and a GraphQL order node carries no
 * association data, so without the graft every exchange order would re-enter the presence compare
 * as "in OMS, missing from Shopify". Grafting puts the rows where the existing scan finds them, so
 * the exclusion and its manifest stay ONE copy.
 *
 * The payment fields are derived here, before filtering and projection, so a tenant filter and the
 * presence rule can both read them. Pure: no Moqui, no socket.
 */
class OmsGqlOrderGrainAssembler {

    static final String EXCHANGE = "EXCHANGE"

    static List<Map> edgeNodes(Object connection) {
        List edges = (((connection ?: [:]) as Map).edges ?: []) as List
        return edges.collect { ((it as Map)?.node) as Map }.findAll { it != null }
    }

    /**
     * DAR-BE-251: itemQuantity on each order, the sum of its item rows' quantities, as a plain number ("8", never "8.0",
     * so it equals Shopify's subtotalLineItemsQuantity); "0" for an order with no item row. Rows of orders not on the page
     * are ignored, and a row is counted once however many times a page repeats it.
     * DAR-BE-300: `originalOfExchange` (EXC- order id -> the original it exchanges) adds each exchange order's rows to its
     * original's count: Shopify puts the exchange line on the original order, HotWax on a separate EXC- order.
     */
    static void putItemQuantities(List<Map> orders, List<Map> itemRows, Map<String, String> originalOfExchange = [:]) {
        Map<String, BigDecimal> sums = [:]
        Set<String> seen = new HashSet<String>()
        for (Map row : (itemRows ?: [])) {
            String orderId = row?.get("orderId") as String
            if (!orderId || !seen.add("${orderId}|${row.get('orderItemSeqId')}".toString())) continue
            // HotWax answers quantity as a JSON number (1), sometimes as text ("1.000000"); either counts. NaN or a quantity
            // BoundedDecimal cannot bound counts nothing (OC242: 1E999999999 is never summed or written out).
            BigDecimal q = BoundedDecimal.of(row.get("quantity"))
            sums.put(orderId, (sums.get(orderId) ?: BigDecimal.ZERO) + (q != null ? q : BigDecimal.ZERO))
        }
        Map<String, BigDecimal> exchanged = [:]
        (originalOfExchange ?: [:]).each { String exchangeId, String originalId ->
            BigDecimal units = sums.get(exchangeId)
            if (units != null && originalId) exchanged.put(originalId, (exchanged.get(originalId) ?: BigDecimal.ZERO) + units)
        }
        for (Map order : (orders ?: [])) {
            String orderId = order.get("orderId") as String
            BigDecimal sum = (sums.get(orderId) ?: BigDecimal.ZERO) + (exchanged.get(orderId) ?: BigDecimal.ZERO)
            order.put(OmsGqlQueries.ITEM_QUANTITY_FIELD, sum.signum() == 0 ? "0" : sum.stripTrailingZeros().toPlainString())
        }
    }

    /**
     * DAR-BE-457: the Shopify line ids (items' externalId) HotWax has finished shipping, comma-joined and sorted. A line
     * is completed when at least one of its items is ITEM_COMPLETED and every other is ITEM_COMPLETED or ITEM_CANCELLED,
     * so a line HotWax split and is still shipping (one item completed, one approved) is not claimed. An item with no
     * Shopify line is left out. No completed line is ""; items not read (null) claim nothing.
     */
    static String completedLineIds(List<Map> items) {
        if (items == null) return null
        Map<String, List<String>> statusesByLine = [:]
        for (Map item : items) {
            String line = item?.get("externalId")?.toString()?.trim()
            if (!line) continue
            statusesByLine.computeIfAbsent(line) { [] }.add(item.get("statusId") as String)
        }
        return statusesByLine.findAll { String line, List<String> statuses ->
            statuses.contains("ITEM_COMPLETED") && statuses.every { it == "ITEM_COMPLETED" || it == "ITEM_CANCELLED" }
        }.keySet().sort().join(",")
    }

    private static Object toEpochMillis(Object value) {
        if (!(value instanceof CharSequence)) return value
        try { return java.time.Instant.parse(value.toString()).toEpochMilli() } catch (Exception ignored) { return value }
    }

    /** Text as its number, scale kept; text BoundedDecimal cannot bound (NaN, 1E999999999) stays as it came (OC242). */
    private static Object toDecimal(Object value) {
        if (!(value instanceof CharSequence)) return value
        BigDecimal number = BoundedDecimal.exact(value)
        return number != null ? number : value
    }

    /**
     * `slots` is how many paymentPreferences the page asked for (the plan's paymentSlots); `refNums` whether it asked
     * for their manualRefNum (the plan's paymentRefNums).
     */
    static List<Map> assemble(List<Map> orderNodes, List<Map> assocNodes, int slots = OmsGqlQueries.PAYMENT_PREF_SLOTS,
                              boolean refNums = false) {
        Map<String, List<Map>> exchangeByOrder = [:]
        for (Map row : (assocNodes ?: [])) {
            // Enforced client-side too: if the server ignored the type term, a non-exchange assoc must
            // not exclude an order.
            if (!EXCHANGE.equalsIgnoreCase(row?.get("orderItemAssocTypeId") as String)) continue
            String orderId = row.get("orderId") as String
            if (orderId) exchangeByOrder.computeIfAbsent(orderId, { [] }).add(new LinkedHashMap(row))
        }

        List<Map> assembled = []
        for (Map node : (orderNodes ?: [])) {
            Map order = new LinkedHashMap(node)
            String orderId = order.get("orderId") as String

            List<Map> opps = ((order.get("paymentPreferences") ?: []) as List<Map>)
            order.put("hasPaymentPreference", opps ? "Y" : "N")
            // A read of the ids alone asks no method (DAR-BE-153), so it claims no methods rather than none.
            if (!opps || opps.any { it?.containsKey("paymentMethodTypeId") }) {
                order.put("paymentMethodTypeIds", opps.collect { it?.get("paymentMethodTypeId") as String }
                        .findAll { it }.unique().sort().join(","))
            }
            boolean slotsFull = opps.size() >= slots
            order.put("paymentPreferenceSlotsFull", slotsFull)
            // DAR-BE-153: the Shopify transaction ids the OPPs name. A read that filled every slot may have left one out,
            // so it claims no list (null) rather than a short one.
            if (refNums) order.put("paymentRefNums", slotsFull ? null : opps.collect { (it?.get("manualRefNum") as String)?.trim() }
                    .findAll { it }.unique().sort().join(","))
            // DAR-BE-125 (R20): compared against Shopify isFulfilled.
            order.put("isCompleted", order.get("statusId") == "ORDER_COMPLETED" ? "Y" : "N")
            // DAR-BE-434 (RAILS R13): compared against Shopify isCancelled ("isCancelled requires isCancelled").
            order.put("isCancelled", order.get("statusId") == "ORDER_CANCELLED" ? "Y" : "N")

            if (order.containsKey("shipGroups")) order.put("shipGroups", edgeNodes(order.get("shipGroups")))
            // S99-025 (OC224): a list holding its first: N rows may be cut short; an empty or unread one claims nothing.
            OmsGqlQueries.NESTED_FULL_FLAGS.each { String list, String flag ->
                Object rows = order.get(list)
                if (rows instanceof Collection && rows) order.put(flag, rows.size() >= (OmsGqlQueries.NESTED_FIELDS[list].limit as int))
            }

            // REST's value types (review I5): orderDate as epoch millis, grandTotal as a number. A value
            // that does not parse is kept as it came rather than dropped.
            order.put("orderDate", toEpochMillis(order.get("orderDate")))
            order.put("grandTotal", toDecimal(order.get("grandTotal")))

            List<Map> grafts = exchangeByOrder.get(orderId)
            if (grafts) order.put("orderItemAssocs", grafts)
            assembled.add(order)
        }
        return assembled
    }
}
