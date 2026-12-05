package darpan.hotwax.oms

import org.junit.jupiter.api.Test

import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-356 / DAR-BE-455. An audit's recent HotWax read windows on orderDate, so an order placed Nov 3 and completed Nov 8
 * was never read completed (gorjana M1214814). The read of what changed reads the orders the open-order snapshots say
 * changed (OmsOpenOrderSnapshots.changedOrderIds) by orderId, and only those placed in the check's window. GraphQL is
 * scripted; nothing here opens a socket.
 */
class OmsChangedOrdersTests {

    private static final Map CONFIG = [omsRestSourceConfigId: "TEST_CFG", baseUrl: "https://oms.example.com", authType: "NONE"]
    private static final long NOV_1 = Instant.parse("2026-11-01T07:00:00Z").toEpochMilli()
    private static final long NOV_10 = Instant.parse("2026-11-10T00:00:00Z").toEpochMilli()

    private static class ScriptedClient extends OmsGqlClient {
        List<Map> calls = []
        List<Map> orders
        ScriptedClient(List<Map> orders = []) {
            super(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] })
            this.orders = orders
        }
        @Override
        Map execute(String document, Map variables, int reservation) {
            calls.add([document: document, variables: variables])
            String root = document.contains("orderItemAssocs(") ? "orderItemAssocs" : "orders"
            List nodes = root == "orders" ? orders : []
            return [data: [(root): [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: false, endCursor: null]]],
                    errors: [], extensions: [:]]
        }
    }

    private static Map order(String id) {
        return [orderId: id, orderName: "#" + id, externalId: "SH" + id, statusId: "ORDER_COMPLETED", orderTypeId: "SALES_ORDER",
                orderDate: "2026-11-03T16:27:24Z", grandTotal: 10]
    }

    private static Map read(ScriptedClient client, Map options, List<Map> pages = []) {
        return OmsGqlOrderPageSource.fetchAll(client, [fromMillis: NOV_1, thruMillis: NOV_10, pageConsumer: { Map b -> pages.add(b) }] + options)
    }

    @Test
    void theChangedOrdersAreReadByOrderIdOnlyWherePlacedInTheWindow() {
        ScriptedClient c = new ScriptedClient([order("M1214814")])
        List<Map> pages = []
        Map out = read(c, [changedOrderIds: ["M1214814", "M1220751", "M1214814"]], pages)

        assertEquals([], out.errors)
        assertEquals(2, out.pagination.changedOrderCount, "an order named twice is read once")
        String q = c.calls.find { !it.document.contains("orderItemAssocs(") }.variables.q
        assertEquals("orderId:M1214814,M1220751 orderTypeId:SALES_ORDER orderDate:>=2026-11-01T07:00:00Z orderDate:<2026-11-10T00:00:00Z", q,
                "by orderId, and only orders placed in the window: never wider than a whole-window read")
        assertEquals(1, pages.sum { it.rawCount as int }, "the order HotWax answered reaches the file")
        assertEquals(1, out.pagination.totalFetched)
    }

    @Test
    void noChangedOrderMeansNoRecordsAndNoCall() {
        ScriptedClient c = new ScriptedClient()
        List<Map> pages = []
        Map out = read(c, [changedOrderIds: []], pages)
        assertEquals([], out.errors)
        assertEquals(0, out.pagination.changedOrderCount)
        assertEquals([], pages)
        assertEquals([], c.calls, "nothing changed: HotWax is not asked")
    }

    @Test
    void aReadByChangeAndByKeyAtOnceIsRefused() {
        Map out = read(new ScriptedClient(), [changedOrderIds: ["M1"], lookupKeys: ["M2"]])
        assertEquals(["The OMS order extract reads by key or by change, not both."], out.errors)
    }

    @Test
    void aReadByChangeIsByOrderIdOnly() {
        Map out = read(new ScriptedClient(), [changedOrderIds: ["M1"], lookupKeyField: "externalId"])
        assertEquals(["The OMS order extract reads changed orders by orderId only, not 'externalId'."], out.errors)
    }

    @Test
    void aReadByChangeNeedsTheWindowItIsRestrictedTo() {
        Map out = OmsGqlOrderPageSource.fetchAll(new ScriptedClient(), [changedOrderIds: ["M1"], pageConsumer: { Map b -> }])
        assertEquals(["The OMS order extract requires a date window."], out.errors)
    }

    @Test
    void aChangedIdThatCannotTravelInASearchIsRefusedNotAsked() {
        ScriptedClient c = new ScriptedClient()
        Map out = read(c, [changedOrderIds: ["M1 statusId:X"]])
        assertTrue(out.errors[0].toString().contains("letters, digits"), "${out.errors}")
        assertEquals([], c.calls)
    }

    @Test
    void theChangedReadsSnapshotsAreNeverAsked() {
        ScriptedClient c = new ScriptedClient([order("M1")])
        read(c, [changedOrderIds: ["M1"]])
        assertTrue(c.calls.every { !it.document.contains("OmsOpenOrders") }, "the page source reads orders by id; snapshots are taken before it")
    }
}
