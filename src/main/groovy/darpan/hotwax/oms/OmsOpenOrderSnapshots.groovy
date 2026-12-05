package darpan.hotwax.oms

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

import java.time.Instant

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-455. What an audit's HotWax read by change rests on: the open sales orders of one connection placed in a window,
 * each with its orderDate and its lines' statuses, as a snapshot (`{orderId: [orderDate: "2026-12-02T10:00:00Z", lines:
 * "01:ITEM_APPROVED,02:ITEM_COMPLETED"]}`, lines seq ascending). The orders changed since an older snapshot are the ones
 * that left it (completed or cancelled since), the ones whose lines moved (an item cancelled inside an open order), and
 * the ones imported late: in today's snapshot, in no basis, placed before the recent read's start (lateImports). Every HotWax build answers the two reads it takes (orders by
 * status and date, order items by orderId); a status-history root is not on every build (NEC has none), so none is used.
 *
 * Pure logic through a client seam: persistence and reuse are OmsOpenOrderSnapshotStore's. Every page is echo-checked
 * and any failed call throws: a snapshot is whole or there is none.
 */
class OmsOpenOrderSnapshots {

    private static final Closure DEFAULT_CLIENT_FACTORY = { Map config -> new OmsGqlClient(config) }
    private static Closure clientFactory = DEFAULT_CLIENT_FACTORY

    /** Test seam: config -> OmsGqlClient. */
    static void setClientFactory(Closure factory) {
        clientFactory = factory ?: DEFAULT_CLIENT_FACTORY
    }

    static void resetClientFactory() {
        clientFactory = DEFAULT_CLIENT_FACTORY
    }

    static void resetForTests() {
        resetClientFactory()
    }

    /** take(client, ...) with a client for the config; pagination.lookupCalls counts the calls made. */
    static Map<String, Map<String, String>> take(Object rawConfig, long fromMillis, long nowMillis, Map pagination = [lookupCalls: 0]) {
        Map<String, Object> config = OmsExtractSupport.toPlainMap(rawConfig)
        if (!config) throw new IllegalArgumentException("OMS source config could not be read.")
        return take((OmsGqlClient) clientFactory.call(config), fromMillis, nowMillis, pagination)
    }

    /**
     * The window's open orders, orderId -> [orderDate (as HotWax answered it), lines ("seq:statusId,..."; empty when HotWax
     * answered no line)], sorted by orderId: the orders placed in [fromMillis, nowMillis) in one of OPEN_STATUS_IDS, in pages of 100, then their items by
     * orderId in chunks. Throws on any failed call, a page that did not honour its filter, or a malformed answer.
     */
    static Map<String, Map<String, String>> take(OmsGqlClient client, long fromMillis, long nowMillis, Map pagination) {
        if (pagination.lookupCalls == null) pagination.lookupCalls = 0
        if (fromMillis >= nowMillis) return new TreeMap<String, Map<String, String>>()
        Map<String, String> orderDates = openOrders(client, fromMillis, nowMillis, pagination)
        List<String> orderIds = orderDates.keySet() as List<String>
        Map<String, List<List<String>>> lines = [:]
        orderIds.each { lines.put(it, []) }
        if (orderIds) {
            Set<String> requested = new HashSet<String>(orderIds)
            OmsIdLookup.requireEcho(OmsGqlReturnsPageSource.fetchByIds(client, OmsGqlQueries.orderItemStatusesDocument(), "orderItems",
                    "orderId", orderIds, OmsGqlQueries.ORDER_ITEMS_ID_CHUNK, OmsGqlQueries.ORDER_ITEMS_PAGE_SIZE,
                    OmsGqlQueries.ORDER_ITEMS_RESERVATION, pagination), requested, "orderId", "order items")
                    .each { Map n ->
                        String orderId = normalize(n.orderId)
                        String seq = normalize(n.orderItemSeqId)
                        if (!orderId || !seq || !requested.contains(orderId)) return
                        lines.get(orderId).add([seq, normalize(n.statusId) ?: ""])
                    }
        }
        Map<String, Map<String, String>> snapshot = new TreeMap<String, Map<String, String>>()
        lines.each { String orderId, List<List<String>> orderLines ->
            snapshot.put(orderId, [orderDate: orderDates.get(orderId),
                                   lines: orderLines.sort { a, b -> a[0] <=> b[0] }.collect { "${it[0]}:${it[1]}" }.join(",")])
        }
        return snapshot
    }

    /**
     * The open orders, orderId -> orderDate, each once, in the order HotWax answered them. The cursor is followed exactly
     * as HotWax gives it (endCursor -> after), never computed: HotWax pages orders keyset by orderId (a live NEC cursor
     * decodes to "S:" + base64(the page's last orderId)), so an order that completes while the pages are read drops out
     * of a later page without moving any other order past the cursor; no open order is skipped.
     */
    private static Map<String, String> openOrders(OmsGqlClient client, long fromMillis, long nowMillis, Map pagination) {
        String filter = OmsGqlQueries.openOrdersFilter(iso(fromMillis), iso(nowMillis))
        Map<String, String> ids = new LinkedHashMap<String, String>()
        String cursor = null
        Set<String> seenCursors = [] as Set
        int size = OmsGqlQueries.OPEN_ORDERS_PAGE_SIZE
        int pages = 0
        while (true) {
            if (pages >= OmsExtractSupport.MAX_ORDERS_PAGE_COUNT) {
                throw new OmsGqlException("MALFORMED", "the open orders hit the page ceiling of ${OmsExtractSupport.MAX_ORDERS_PAGE_COUNT} " +
                        "with more pages still reported; refusing a partial snapshot")
            }
            Map answer
            try {
                answer = client.execute(OmsGqlQueries.openOrdersDocument(), OmsGqlQueries.pageVariables(filter, size, cursor),
                        OmsGqlQueries.OPEN_ORDERS_RESERVATION)
            } catch (OmsGqlException e) {
                // a lower per-query cap than the page was priced for: the cursor pages the rest
                if (e.code != "COST_EXCEEDED" || size <= 1) throw e
                size = Math.max(1, size.intdiv(2))
                continue
            }
            Map connection = OmsGqlOrderPageSource.requireConnection(answer, "orders")
            pages++
            synchronized (pagination) { pagination.lookupCalls = ((pagination.lookupCalls ?: 0) as int) + 1 }
            OmsGqlOrderGrainAssembler.edgeNodes(connection).each { Map n -> ids.put(requireOpen(n, fromMillis, nowMillis), normalize(n.orderDate)) }
            cursor = OmsGqlOrderPageSource.nextCursor(connection, seenCursors, "orders")
            if (cursor == null) break
        }
        return ids
    }

    /** The node's orderId, once its status and date show HotWax honoured the filter. */
    private static String requireOpen(Map node, long fromMillis, long nowMillis) {
        String orderId = normalize(node.orderId)
        if (!orderId || !OmsIdLookup.ASKABLE_ID.matcher(orderId).matches()) {
            throw new OmsGqlException("MALFORMED", "an open order came back with no plain orderId: ${String.valueOf(orderId).take(60)}")
        }
        String statusId = normalize(node.statusId)
        if (!(statusId in OmsGqlQueries.OPEN_STATUS_IDS)) {
            throw new OmsGqlException("FILTER_IGNORED", "the open orders search did not honour its status filter (order ${orderId} is ${statusId})")
        }
        Long placed = instantMillis(node.orderDate)
        if (placed != null && (placed < fromMillis || placed >= nowMillis)) {
            throw new OmsGqlException("FILTER_IGNORED", "the open orders search did not honour its date filter (order ${orderId} placed ${node.orderDate})")
        }
        return orderId
    }

    /**
     * The orders of `basis` that changed by `today`: gone from it (completed or cancelled since) or with lines that differ
     * (a line's status moved). An order placed since the basis is not here (lateImports, or the read by orderDate, holds
     * it). In basis order. An entry is [orderDate, lines] or, as stored before orderDates were kept, the lines alone.
     */
    static List<String> changedOrderIds(Map basis, Map today) {
        Map todayOrders = today ?: [:]
        List<String> changed = []
        (basis ?: [:]).each { Object orderId, Object entry ->
            String id = orderId as String
            if (!todayOrders.containsKey(id) || linesOf(todayOrders.get(id)) != linesOf(entry)) changed.add(id)
        }
        return changed
    }

    /** changedOrderIds against several bases (one per basis read), each order once. */
    static List<String> changedOrderIds(List<Map> bases, Map today) {
        LinkedHashSet<String> changed = new LinkedHashSet<String>()
        (bases ?: []).each { Map basis -> changed.addAll(changedOrderIds(basis, today)) }
        return changed as List<String>
    }

    /**
     * The orders imported late: open in `today`, in no basis, and placed before `beforeMillis` (the read's changedSince,
     * its recent start). Created in HotWax after the basis was taken with an older orderDate, such an order is in no basis
     * and outside every recent read by orderDate. Orders placed on or after beforeMillis are left out: the recent read holds
     * them, and naming them would only crowd a caller's id cap (NetSuite's 1000). Null beforeMillis names none; so does an
     * order whose orderDate is not known (a snapshot stored before orderDates were kept).
     */
    static List<String> lateImports(List<Map> bases, Map today, Long beforeMillis) {
        if (beforeMillis == null) return []
        List<String> late = []
        (today ?: [:]).each { Object orderId, Object entry ->
            String id = orderId as String
            if ((bases ?: []).any { Map basis -> basis?.containsKey(id) }) return
            Long placed = instantMillis(orderDateOf(entry))
            if (placed != null && placed < beforeMillis) late.add(id)
        }
        return late
    }

    /** What changed since the bases by today: changedOrderIds, then lateImports, each order once. */
    static List<String> changedSince(List<Map> bases, Map today, Long changedSinceMillis) {
        LinkedHashSet<String> changed = new LinkedHashSet<String>(changedOrderIds(bases, today))
        changed.addAll(lateImports(bases, today, changedSinceMillis))
        return changed as List<String>
    }

    static String toJson(Map snapshot) {
        return JsonOutput.toJson(snapshot ?: [:])
    }

    /** The stored snapshot: each entry [orderDate, lines]; a lines-only entry (stored before orderDates) has no orderDate. */
    static Map<String, Map<String, String>> fromJson(String json) {
        Object parsed = json?.trim() ? new JsonSlurper().parseText(json) : [:]
        if (!(parsed instanceof Map)) throw new IllegalStateException("An open-order snapshot is not a JSON object.")
        Map<String, Map<String, String>> snapshot = new TreeMap<String, Map<String, String>>()
        ((Map) parsed).each { k, v -> snapshot.put(k as String, [orderDate: orderDateOf(v), lines: linesOf(v)]) }
        return snapshot
    }

    private static String linesOf(Object entry) {
        Object lines = entry instanceof Map ? ((Map) entry).get("lines") : entry
        return lines == null ? "" : lines as String
    }

    private static String orderDateOf(Object entry) {
        return entry instanceof Map ? normalize(((Map) entry).get("orderDate")) : null
    }

    private static Long instantMillis(Object value) {
        String text = value?.toString()?.trim()
        if (!text) return null
        try {
            return Instant.parse(text).toEpochMilli()
        } catch (Exception ignored) {
            return null
        }
    }

    private static String iso(long millis) {
        return Instant.ofEpochMilli(millis).toString()
    }
}
