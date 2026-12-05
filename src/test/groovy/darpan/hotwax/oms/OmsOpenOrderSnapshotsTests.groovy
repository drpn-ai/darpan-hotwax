package darpan.hotwax.oms

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-455. The open-order snapshot an audit's HotWax read by change rests on: the window's open orders by status and
 * date in pages of 100, then their lines by orderId in chunks, every answer echo-checked, any failed call fatal. And what
 * changed between two snapshots. GraphQL is scripted; nothing here opens a socket.
 */
class OmsOpenOrderSnapshotsTests {

    private static final Map CONFIG = [omsRestSourceConfigId: "TEST_CFG", baseUrl: "https://oms.example.com", authType: "NONE"]
    private static final long DEC_1 = Instant.parse("2026-12-01T05:00:00Z").toEpochMilli()
    private static final long DEC_5 = Instant.parse("2026-12-05T12:00:00Z").toEpochMilli()

    /**
     * Answers orders(query:) from `orderPages` (each a list of order nodes, cursor = page index) and orderItems(query:
     * "orderId:a,b") from `itemsByOrder`, paged by the asked `first`. `fail` (root -> exception) throws on that root.
     */
    private static class SnapshotClient extends OmsGqlClient {
        List<List<Map>> orderPages
        Map<String, List<Map>> itemsByOrder
        Map<String, RuntimeException> fail = [:]
        Closure<Map> itemsAnswer
        List<Map> calls = []

        SnapshotClient(List<List<Map>> orderPages, Map<String, List<Map>> itemsByOrder) {
            super(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] })
            this.orderPages = orderPages
            this.itemsByOrder = itemsByOrder
        }

        @Override
        Map execute(String document, Map variables, int reservation) {
            String root = document.contains("orderItems(") ? "orderItems" : "orders"
            calls.add([root: root, variables: variables, reservation: reservation])
            if (fail[root]) throw fail[root]
            int page = variables.after ? (variables.after as String).toInteger() : 0
            if (root == "orders") {
                boolean more = page + 1 < orderPages.size()
                return connection(root, orderPages ? orderPages[page] : [], more, more ? String.valueOf(page + 1) : null)
            }
            List<String> asked = ((variables.q as String) - "orderId:").tokenize(",")
            List<Map> rows = itemsAnswer ? (List<Map>) itemsAnswer.call(asked) : asked.collectMany { itemsByOrder[it] ?: [] }
            int first = variables.first as int
            List<Map> slice = rows.drop(page * first).take(first)
            boolean more = (page + 1) * first < rows.size()
            return connection(root, slice, more, more ? String.valueOf(page + 1) : null)
        }

        private static Map connection(String root, List<Map> nodes, boolean more, String cursor) {
            return [data: [(root): [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: more, endCursor: cursor]]],
                    errors: [], extensions: [:]]
        }
    }

    private static Map open(String id, String status = "ORDER_APPROVED", String placed = "2026-12-02T10:00:00Z") {
        return [orderId: id, statusId: status, orderDate: placed]
    }

    private static Map item(String orderId, String seq, String status) {
        return [orderId: orderId, orderItemSeqId: seq, statusId: status, shipGroupSeqId: "00001"]
    }

    private static Map<String, String> lines(Map<String, Map<String, String>> snapshot) {
        return snapshot.collectEntries { k, v -> [(k): v.lines] } as Map<String, String>
    }

    @AfterEach
    void resetSeams() {
        OmsOpenOrderSnapshots.resetForTests()
    }

    @Test
    void theWindowsOpenOrdersArePagedAndTheirLinesReadByIdInChunksSeqAscending() {
        List<String> ids = (1..150).collect { "M${1000 + it}".toString() }
        Map<String, List<Map>> items = ids.collectEntries { [(it): [item(it, "00002", "ITEM_COMPLETED"), item(it, "00001", "ITEM_APPROVED")]] }
        SnapshotClient c = new SnapshotClient([ids.take(100).collect { open(it) }, ids.drop(100).collect { open(it, "ORDER_HOLD") }], items)
        Map pagination = [lookupCalls: 0]

        Map<String, Map<String, String>> snapshot = OmsOpenOrderSnapshots.take(c, DEC_1, DEC_5, pagination)

        assertEquals(150, snapshot.size())
        assertEquals([orderDate: "2026-12-02T10:00:00Z", lines: "00001:ITEM_APPROVED,00002:ITEM_COMPLETED"], snapshot["M1001"],
                "each order keeps its orderDate, and its lines seq ascending whatever order HotWax answered")
        List<Map> orderCalls = c.calls.findAll { it.root == "orders" }
        assertEquals(2, orderCalls.size(), "every orders page is followed")
        assertEquals("1", orderCalls[1].variables.after)
        assertTrue(orderCalls.every { it.variables.first == 100 && it.reservation == OmsGqlQueries.OPEN_ORDERS_RESERVATION })
        assertEquals("orderTypeId:SALES_ORDER statusId:ORDER_CREATED,ORDER_PROCESSING,ORDER_APPROVED,ORDER_SENT,ORDER_HOLD " +
                "orderDate:>=2026-12-01T05:00:00Z orderDate:<2026-12-05T12:00:00Z", orderCalls[0].variables.q)
        List<Map> itemCalls = c.calls.findAll { it.root == "orderItems" }
        List<List<String>> chunks = itemCalls.findAll { !it.variables.after }.collect { ((it.variables.q as String) - "orderId:").tokenize(",") }
        assertEquals([100, 50], chunks*.size(), "lines are asked 100 orders at a time")
        assertEquals(ids as Set, chunks.flatten() as Set)
        assertEquals(3, itemCalls.size(), "the first chunk's 200 lines take two pages, the second chunk's 100 one")
        assertEquals(c.calls.size(), pagination.lookupCalls, "every call counted")
    }

    @Test
    void anOpenOrderWithNoLineAnsweredIsKeptWithNone() {
        SnapshotClient c = new SnapshotClient([[open("M1"), open("M2")]], [M1: [item("M1", "00001", "ITEM_APPROVED")]])
        assertEquals([M1: "00001:ITEM_APPROVED", M2: ""], lines(OmsOpenOrderSnapshots.take(c, DEC_1, DEC_5, [:])))
    }

    @Test
    void noOpenOrderAsksNoLinesAndAnEmptyWindowAsksNothing() {
        SnapshotClient c = new SnapshotClient([[]], [:])
        assertEquals([:], OmsOpenOrderSnapshots.take(c, DEC_1, DEC_5, [:]))
        assertEquals(["orders"], c.calls*.root)

        SnapshotClient none = new SnapshotClient([[open("M1")]], [:])
        assertEquals([:], OmsOpenOrderSnapshots.take(none, DEC_5, DEC_5, [:]))
        assertEquals([], none.calls)
    }

    @Test
    void anOrdersPageThatIgnoredItsStatusOrDateFilterFailsTheSnapshot() {
        OmsGqlException status = assertThrows(OmsGqlException) {
            OmsOpenOrderSnapshots.take(new SnapshotClient([[open("M1"), open("M2", "ORDER_COMPLETED")]], [:]), DEC_1, DEC_5, [:])
        }
        assertEquals("FILTER_IGNORED", status.code)
        OmsGqlException date = assertThrows(OmsGqlException) {
            OmsOpenOrderSnapshots.take(new SnapshotClient([[open("M1", "ORDER_APPROVED", "2026-11-03T16:27:24Z")]], [:]), DEC_1, DEC_5, [:])
        }
        assertEquals("FILTER_IGNORED", date.code, "placed before the window: the date filter was not honoured")
        OmsGqlException noId = assertThrows(OmsGqlException) {
            OmsOpenOrderSnapshots.take(new SnapshotClient([[[orderId: "M 1", statusId: "ORDER_APPROVED"]]], [:]), DEC_1, DEC_5, [:])
        }
        assertEquals("MALFORMED", noId.code)
    }

    @Test
    void aLinesAnswerNamingNoAskedOrderFailsTheSnapshot() {
        SnapshotClient c = new SnapshotClient([[open("M1")]], [:])
        c.itemsAnswer = { List<String> asked -> [item("SOMEONE_ELSE", "00001", "ITEM_APPROVED")] }
        OmsGqlException e = assertThrows(OmsGqlException) { OmsOpenOrderSnapshots.take(c, DEC_1, DEC_5, [:]) }
        assertEquals("FILTER_IGNORED", e.code)
    }

    @Test
    void anyFailedCallFailsTheSnapshotWholeNeverAPartOfIt() {
        SnapshotClient lines = new SnapshotClient([[open("M1")]], [:])
        lines.fail.orderItems = new OmsGqlException("TRANSIENT", "HTTP 503")
        assertEquals("TRANSIENT", assertThrows(OmsGqlException) { OmsOpenOrderSnapshots.take(lines, DEC_1, DEC_5, [:]) }.code)

        SnapshotClient orders = new SnapshotClient([[open("M1")], [open("M2")]], [:]) {
            @Override
            Map execute(String document, Map variables, int reservation) {
                if (variables.after) return [data: [orders: null], errors: [], extensions: [:]]
                return super.execute(document, variables, reservation)
            }
        }
        assertEquals("MALFORMED", assertThrows(OmsGqlException) { OmsOpenOrderSnapshots.take(orders, DEC_1, DEC_5, [:]) }.code,
                "a second page with no orders connection is never read as the last")
    }

    @Test
    void aPagePricedOverTheCapIsHalvedAndAskedAgain() {
        SnapshotClient c = new SnapshotClient([[open("M1")]], [M1: [item("M1", "00001", "ITEM_APPROVED")]]) {
            boolean refused = false
            @Override
            Map execute(String document, Map variables, int reservation) {
                if (!refused && !document.contains("orderItems(")) { refused = true; throw new OmsGqlException("COST_EXCEEDED", "1010 > 1000") }
                return super.execute(document, variables, reservation)
            }
        }
        assertEquals([M1: "00001:ITEM_APPROVED"], lines(OmsOpenOrderSnapshots.take(c, DEC_1, DEC_5, [:])))
        assertEquals(50, c.calls.find { it.root == "orders" }.variables.first)
    }

    @Test
    void theConfigTakeGoesThroughTheClientSeam() {
        List<Map> seen = []
        OmsOpenOrderSnapshots.setClientFactory { Map config -> seen.add(config); new SnapshotClient([[open("M9")]], [M9: [item("M9", "00001", "ITEM_APPROVED")]]) }
        Map pagination = [lookupCalls: 0]
        assertEquals([M9: "00001:ITEM_APPROVED"], lines(OmsOpenOrderSnapshots.take(CONFIG, DEC_1, DEC_5, pagination)))
        assertEquals("TEST_CFG", seen[0].omsRestSourceConfigId)
        assertEquals(2, pagination.lookupCalls)
    }

    // ---- what changed between a basis snapshot and today's ----------------------------------------------------------

    private static final Map BASIS = [
            M1: "00001:ITEM_APPROVED,00002:ITEM_APPROVED",   // completed since
            M2: "00001:ITEM_APPROVED",                       // cancelled since
            M3: "00001:ITEM_APPROVED,00002:ITEM_APPROVED",   // one line cancelled, the order still open
            M4: "00001:ITEM_APPROVED",                       // unchanged
    ]

    @Test
    void anOrderCompletedOrCancelledSinceHasLeftTheOpenOrders() {
        Map today = [M3: BASIS.M3, M4: BASIS.M4]
        assertEquals(["M1", "M2"], OmsOpenOrderSnapshots.changedOrderIds(BASIS, today))
    }

    @Test
    void aLineThatMovedInsideAnOpenOrderChangesIt() {
        Map today = [M1: BASIS.M1, M2: BASIS.M2, M3: "00001:ITEM_APPROVED,00002:ITEM_CANCELLED", M4: BASIS.M4]
        assertEquals(["M3"], OmsOpenOrderSnapshots.changedOrderIds(BASIS, today))
    }

    @Test
    void unchangedOrdersAndNewOrdersAreNotChanged() {
        Map today = new LinkedHashMap(BASIS) + [M9: "00001:ITEM_APPROVED"]
        assertEquals([], OmsOpenOrderSnapshots.changedOrderIds(BASIS, today), "M9 was placed since: the read by orderDate holds it")
        assertEquals([], OmsOpenOrderSnapshots.changedOrderIds([:], today))
    }

    @Test
    void severalBasesNameEachChangedOrderOnce() {
        Map today = [M3: "00001:ITEM_CANCELLED,00002:ITEM_APPROVED", M4: BASIS.M4]
        Map older = [M2: "00001:ITEM_APPROVED", M7: "00001:ITEM_APPROVED"]
        assertEquals(["M1", "M2", "M3", "M7"], OmsOpenOrderSnapshots.changedOrderIds([BASIS, older], today))
    }

    @Test
    void aSnapshotRoundTripsThroughItsStoredJson() {
        Map snapshot = [M1: [orderDate: "2026-12-02T10:00:00Z", lines: "00001:ITEM_APPROVED"], M2: [orderDate: null, lines: ""]]
        assertEquals(snapshot, OmsOpenOrderSnapshots.fromJson(OmsOpenOrderSnapshots.toJson(snapshot)))
        assertEquals([M1: [orderDate: null, lines: "00001:ITEM_APPROVED"]], OmsOpenOrderSnapshots.fromJson('{"M1":"00001:ITEM_APPROVED"}'),
                "a lines-only entry (stored before orderDates were kept) reads with no orderDate")
        assertThrows(IllegalStateException) { OmsOpenOrderSnapshots.fromJson("[1,2]") }
    }

    /**
     * HotWax pages orders keyset by orderId: a live NEC endCursor decodes to "S:" + base64(the page's last orderId). The
     * snapshot sends each endCursor back verbatim as `after` and never counts an offset, so an order completing between two
     * pages (gone from the second) moves no open order past the cursor.
     */
    @Test
    void theOpenOrdersArePagedByTheCursorHotWaxGivesKeysetByOrderId() {
        String afterM2 = "S:" + "M2".bytes.encodeBase64().toString()
        List<Map> asked = []
        OmsGqlClient c = new OmsGqlClient(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] }) {
            @Override
            Map execute(String document, Map variables, int reservation) {
                asked.add(variables)
                if (document.contains("orderItems(")) {
                    return [data: [orderItems: [edges: [], pageInfo: [hasNextPage: false]]], errors: [], extensions: [:]]
                }
                // M1 and M2 on the first page; M3 completed meanwhile, so the page after M2 starts at M4
                List<Map> nodes = variables.after == afterM2 ? [open("M4")] : [open("M1"), open("M2")]
                boolean more = variables.after != afterM2
                return [data: [orders: [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: more, endCursor: more ? afterM2 : null]]],
                        errors: [], extensions: [:]]
            }
        }
        assertEquals(["M1", "M2", "M4"], OmsOpenOrderSnapshots.take(c, DEC_1, DEC_5, [:]).keySet() as List)
        assertEquals([null, afterM2], asked.findAll { (it.q as String).startsWith("orderTypeId:") }*.after, "the cursor is HotWax's, sent back as given")
    }

    // ---- orders imported late: in today's snapshot, in no basis, placed before the read's recent start ------------------

    private static final long DEC_4 = Instant.parse("2026-12-04T05:00:00Z").toEpochMilli()

    @Test
    void aLateImportWithAnOldOrderDateIsAnswered() {
        Map basis = [M1: [orderDate: "2026-12-02T10:00:00Z", lines: "00001:ITEM_APPROVED"]]
        Map today = basis + [L1: [orderDate: "2026-12-02T09:00:00Z", lines: "00001:ITEM_APPROVED"]]
        assertEquals(["L1"], OmsOpenOrderSnapshots.lateImports([basis], today, DEC_4),
                "created after the basis with a Dec 2 orderDate: in no basis and before the recent read")
        assertEquals(["L1"], OmsOpenOrderSnapshots.changedSince([basis], today, DEC_4))
    }

    @Test
    void aNewOrderWithARecentOrderDateIsNotAnswered() {
        Map basis = [M1: [orderDate: "2026-12-02T10:00:00Z", lines: "00001:ITEM_APPROVED"]]
        Map today = basis + [N1: [orderDate: "2026-12-04T05:00:00Z", lines: "00001:ITEM_APPROVED"],
                             N2: [orderDate: "2026-12-05T08:00:00Z", lines: "00001:ITEM_APPROVED"]]
        assertEquals([], OmsOpenOrderSnapshots.lateImports([basis], today, DEC_4), "placed on or after the recent start: the recent read holds it")
    }

    @Test
    void noChangedSinceOrNoKnownOrderDateNamesNoLateImport() {
        Map today = [L1: [orderDate: "2026-12-02T09:00:00Z", lines: ""], L2: "00001:ITEM_APPROVED", L3: [orderDate: null, lines: ""]]
        assertEquals([], OmsOpenOrderSnapshots.lateImports([[:]], today, null))
        assertEquals(["L1"], OmsOpenOrderSnapshots.lateImports([[:]], today, DEC_4), "an order with no known orderDate is not named")
    }

    @Test
    void anOrderInAnyBasisIsNotALateImportAndChangesAreNamedOnce() {
        Map older = [L1: [orderDate: "2026-12-02T09:00:00Z", lines: "00001:ITEM_CREATED"]]
        Map basis = [M1: [orderDate: "2026-12-02T10:00:00Z", lines: "00001:ITEM_APPROVED"]]
        Map today = [L1: [orderDate: "2026-12-02T09:00:00Z", lines: "00001:ITEM_APPROVED"],
                     L2: [orderDate: "2026-12-03T09:00:00Z", lines: "00001:ITEM_APPROVED"]]
        assertEquals(["L2"], OmsOpenOrderSnapshots.lateImports([basis, older], today, DEC_4))
        assertEquals(["M1", "L1", "L2"], OmsOpenOrderSnapshots.changedSince([basis, older], today, DEC_4),
                "M1 left, L1's line moved, L2 imported late")
    }
}
