package darpan.hotwax.oms

import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-064 Task 6. Driven end to end through OmsExtractSupport.extractOrdersToFile with a scripted client. */
class OmsGqlOrderPageSourceTests {

    private static final Map CONFIG = [baseUrl: "https://x.test", authType: "NONE", omsRestSourceConfigId: "T1"]
    private static final String FROM = "2026-09-24T16:00:00Z"
    private static final String THRU = "2026-09-24T20:00:00Z"
    private static final List KEEP = ["orderId", "orderName", "externalId", "grandTotal", "orderDate", "statusId", "hasPaymentPreference"]

    private static class ScriptedClient extends OmsGqlClient {
        List<Map> queued
        List<Map> calls = []
        ScriptedClient(List<Map> queued) {
            super(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] })
            this.queued = queued
        }
        @Override
        Map execute(String document, Map variables, int reservation) {
            calls.add([document: document, variables: variables, reservation: reservation])
            if (!queued) throw new IllegalStateException("unexpected extra call: ${variables}")
            Map next = queued.remove(0)
            if (next.thrown) throw (RuntimeException) next.thrown
            return [data: next.data, errors: [], extensions: [:]]
        }
    }

    private static Map order(String id, List opps = [[paymentMethodTypeId: "CREDIT_CARD", statusId: "PAYMENT_SETTLED"]]) {
        return [orderId: id, orderName: "#" + id, externalId: "SH" + id, statusId: "ORDER_COMPLETED",
                orderTypeId: "SALES_ORDER", orderDate: "2026-09-24T17:00:00Z", grandTotal: 10, paymentPreferences: opps]
    }

    private static Map ordersPage(List nodes, boolean hasNext, String endCursor = null) {
        return [data: [orders: [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: hasNext, endCursor: endCursor]]]]
    }

    private static Map assocsPage(List nodes, boolean hasNext = false, String endCursor = null) {
        return [data: [orderItemAssocs: [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: hasNext, endCursor: endCursor]]]]
    }

    /** keepRuleFields: the fields the side's Spark Keep reads (DAR-BE-318), where its source filters went before. */
    private static Map run(ScriptedClient client, File out, List keep = KEEP, List keepRuleFields = null, Map options = null) {
        return OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, keep, null, keepRuleFields, options,
                OmsGqlOrderPageSource.fetcher(client))
    }

    @Test
    void onePageProducesPresenceRecordsWithThePaymentField() {
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1"), order("M2", [])], false), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out)
            assertEquals(2, result.recordCount)
            List<Map> recs = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals(["Y", "N"], recs*.hasPaymentPreference)
            assertFalse(recs[0].containsKey("paymentPreferences"), "the raw list is projected away")
        } finally { out.delete() }
    }

    /** DAR-BE-116: one exchange pass covers every buffered orders page, not one pass per page. */
    @Test
    void cursorsAdvanceAndOneExchangePassCoversTheBufferedPages() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], true, "C1"),
                ordersPage([order("M2")], false), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            assertEquals(2, run(client, out).recordCount)
            assertEquals("C1", ((Map) client.calls[1].variables).after)
            assertEquals("orderId:M1,M2 orderItemAssocTypeId:EXCHANGE", ((Map) client.calls[2].variables).q)
            assertEquals(3, client.calls.size())
        } finally { out.delete() }
    }

    @Test
    void theExchangePassRunsWhenTheBufferFillsNotOnlyAtTheEnd() {
        List<Map> big = (1..OmsGqlOrderPageSource.ASSOC_BATCH_ORDER_IDS).collect { order("B${it}") }
        ScriptedClient client = new ScriptedClient([
                ordersPage(big, true, "C1"), assocsPage([]),
                ordersPage([order("M2")], false), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            assertEquals(big.size() + 1, run(client, out).recordCount)
            assertTrue(((Map) client.calls[1].variables).q.toString().startsWith("orderId:B1,"))
            assertEquals("orderId:M2 orderItemAssocTypeId:EXCHANGE", ((Map) client.calls[3].variables).q)
        } finally { out.delete() }
    }

    /** DAR-BE-116: the page is sized for a raised budget; a server that caps one query lower gets a smaller page, once. */
    @Test
    void costExceededHalvesThePageAndRetriesTheSameCursor() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], true, "C1"),
                [thrown: new OmsGqlException("COST_EXCEEDED", "query cost 1700 exceeds 1000")],
                ordersPage([order("M2")], false), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            assertEquals(2, run(client, out).recordCount)
            int first = ((Map) client.calls[0].variables).first as int
            assertEquals("C1", ((Map) client.calls[2].variables).after, "the rejected page is asked again")
            assertEquals(first.intdiv(2), ((Map) client.calls[2].variables).first)
        } finally { out.delete() }
    }

    /** DAR-BE-116: a multi-day window is fetched as day slices in parallel; every slice's orders arrive once. */
    @Test
    void aMultiDayWindowIsFetchedAsContiguousDaySlices() {
        List<String> filters = Collections.synchronizedList([])
        OmsGqlClient client = new OmsGqlClient(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] }) {
            @Override
            Map execute(String document, Map variables, int reservation) {
                String q = variables.q as String
                if (document.contains("orderItemAssocs")) return [data: assocsPage([]).data]
                filters.add(q)
                String day = (q =~ /orderDate:>=(\S+)/)[0][1]
                return [data: ordersPage([order("O" + day.take(10))], false).data]
            }
        }
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, "2026-09-21T07:00:00Z", "2026-09-24T07:00:00Z",
                    out, KEEP, null, null, null, OmsGqlOrderPageSource.fetcher(client))
            assertEquals([], result.errors)
            List<Map> recs = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals(["O2026-09-21", "O2026-09-22", "O2026-09-23"], recs*.orderId.sort())
            List<String> bounds = filters.collect { (it =~ /orderDate:>=(\S+) orderDate:<(\S+)/)[0] }
                    .collect { it[1] + ".." + it[2] }.sort()
            assertEquals(["2026-09-21T07:00:00Z..2026-09-22T07:00:00Z", "2026-09-22T07:00:00Z..2026-09-23T07:00:00Z",
                          "2026-09-23T07:00:00Z..2026-09-24T07:00:00Z"], bounds)
        } finally { out.delete() }
    }

    // ---- DRP-181: a parallel read's pages reach the extract's consumer, and its progress listener, on the calling thread ----

    /** Answers each day slice (or each chunk of keys) with one order, on whatever pool thread asks. */
    private static OmsGqlClient perSliceClient() {
        return new OmsGqlClient(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] }) {
            @Override
            Map execute(String document, Map variables, int reservation) {
                if (document.contains("orderItemAssocs")) return [data: assocsPage([]).data]
                String q = variables.q as String
                def day = q =~ /orderDate:>=(\S+)/
                String id = day.find() ? "O" + day[0][1].take(10) : "K" + (q =~ /orderId:K(\d+)/)[0][1]
                return [data: ordersPage([order(id)], false).data]
            }
        }
    }

    /**
     * The calling thread carries the run's user and tenant; a pool thread carries neither, so a heartbeat or cancel check
     * from one failed authz (prod run 103760 was called stuck while it read).
     */
    @Test
    void aParallelWindowReadReportsProgressOnTheCallingThread() {
        List<Thread> listened = Collections.synchronizedList([])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, "2026-09-17T07:00:00Z", "2026-09-24T07:00:00Z",
                    out, KEEP, { Object n -> listened.add(Thread.currentThread()) }, null, null, OmsGqlOrderPageSource.fetcher(perSliceClient()))
            assertEquals([], result.errors)
            assertEquals(7, result.recordCount)
            assertEquals(7, listened.size())
            assertEquals([Thread.currentThread()] as Set, listened as Set)
        } finally { out.delete() }
    }

    @Test
    void aParallelKeyReadReportsProgressOnTheCallingThread() {
        List<String> keys = (1..(OmsGqlQueries.LOOKUP_KEYS_CHUNK * 2 + 1)).collect { "K${it}".toString() }
        List<Thread> listened = Collections.synchronizedList([])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, KEEP, { Object n -> listened.add(Thread.currentThread()) },
                    null, [applyExchangeExclusion: false], OmsGqlOrderPageSource.fetcher(perSliceClient(), [lookupKeys: keys]))
            assertEquals([], result.errors)
            assertEquals(3, result.recordCount, "one order per chunk of keys")
            assertEquals([Thread.currentThread()] as Set, listened as Set)
        } finally { out.delete() }
    }

    /** A cancel the listener sees stops the read: it is not progress to swallow, and the other slices are stopped. */
    @Test
    void aCancelSeenByTheProgressListenerStopsAParallelRead() {
        File out = File.createTempFile("gql-", ".json")
        try {
            def thrown = assertThrows(darpan.facade.reconciliation.RunObservability.RunCancelledException) {
                OmsExtractSupport.extractOrdersToFile(CONFIG, "2026-09-10T07:00:00Z", "2026-09-24T07:00:00Z", out, KEEP,
                        { Object n -> throw new darpan.facade.reconciliation.RunObservability.RunCancelledException("R1") },
                        null, null, OmsGqlOrderPageSource.fetcher(perSliceClient()))
            }
            assertEquals("R1", thrown.reconciliationRunResultId)
        } finally { out.delete() }
    }

    /** Any other listener failure is still advisory: the read finishes. */
    @Test
    void aFailingProgressListenerNeverFailsAParallelRead() {
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, "2026-09-21T07:00:00Z", "2026-09-24T07:00:00Z", out, KEEP,
                    { Object n -> throw new IllegalStateException("heartbeat down") }, null, null, OmsGqlOrderPageSource.fetcher(perSliceClient()))
            assertEquals([], result.errors)
            assertEquals(3, result.recordCount)
        } finally { out.delete() }
    }

    // ---- DAR-BE-116: ORDER_LINE_UNIT grain over GraphQL (the OMS order-items extract, off REST) ----

    private static final Map UNIT_OPTIONS = [emitGrain: "ORDER_LINE_UNIT", applyExchangeExclusion: false, requireShopifyLineId: false]

    /**
     * DAR-BE-119: an older open finding's order is read by key, whatever its date (the audit reads OMS for its recent days
     * only), through the same cursor loop and flattener; a key that could change the search string is refused.
     */
    @Test
    void unitsAreReadByOrderIdWhenAskedByKey() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([unitOrder("M1")], false),
                itemsPage([item("M1", "00101", "00001", "ITEM_COMPLETED")]),
                productsPage(["P00101"]),
                facilitiesPage(["STORE_1", "WH"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, null, null, null, UNIT_OPTIONS,
                    OmsGqlOrderPageSource.fetcher(client, [lookupKeys: ["M1"]]))
            assertEquals([], result.errors)
            assertEquals(["M1"], ((List<Map>) (new JsonSlurper().parse(out) as Map).records)*.omsOrderId)
            assertEquals("orderId:M1 orderTypeId:SALES_ORDER", ((Map) client.calls[0].variables).q, "by key, not by window")
        } finally { out.delete() }
        assertThrows(IllegalArgumentException) { OmsGqlQueries.keysFilter("orderId", ["M1 orderDate:>2020"]) }
    }

    /**
     * DAR-BE-156: gorjana's "Shopify orders against HotWax orders" keys HotWax by the Shopify order id (externalId), so its
     * older findings are read by externalId, sales orders only, as the window read is; refused before, the re-check failed.
     */
    @Test
    void ordersAreReadByShopifyOrderIdWhenTheKeyIsExternalId() {
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1088731") + [externalId: "6678597828739"]], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, ["orderId", "externalId"], null, null,
                    [applyExchangeExclusion: false],
                    OmsGqlOrderPageSource.fetcher(client, [lookupKeys: ["6678597828739"], lookupKeyField: "externalId"]))
            assertEquals([], result.errors)
            assertEquals(["6678597828739"], ((List<Map>) (new JsonSlurper().parse(out) as Map).records)*.externalId)
            assertEquals("externalId:6678597828739 orderTypeId:SALES_ORDER", ((Map) client.calls[0].variables).q)
        } finally { out.delete() }
    }

    /** DAR-BE-151: a lookup that keeps raw payments keeps the flag that says whether the read could have cut them short. */
    @Test
    void aLookupKeepingPaymentPreferencesKeepsTheCompletenessFlag() {
        List opps = [[paymentMethodTypeId: "EXT_SHOP_GFT_CARD", statusId: "PAYMENT_SETTLED", maxAmount: "181"],
                     [paymentMethodTypeId: "EXT_SHOP_GFT_CARD", statusId: "PAYMENT_REFUNDED", maxAmount: "181"]]
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1088731", opps) + [grandTotal: "371.54"]], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, ["orderId", "grandTotal", "paymentPreferences"],
                    null, null, [applyExchangeExclusion: false], OmsGqlOrderPageSource.fetcher(client, [lookupKeys: ["M1088731"]]))
            assertEquals([], result.errors)
            Map record = ((List<Map>) (new JsonSlurper().parse(out) as Map).records)[0]
            assertEquals(2, ((List) record.paymentPreferences).size())
            assertEquals(false, record.paymentPreferenceSlotsFull)
        } finally { out.delete() }
    }

    private static Map unitOrder(String id) {
        return order(id) + [identifications: [[orderIdentificationTypeId: "NETSUITE_ORDER_ID", idValue: "NS" + id]],
                            shipGroups: [edges: [[node: [shipGroupSeqId: "00001", facilityId: "STORE_1"]],
                                                 [node: [shipGroupSeqId: "00002", facilityId: "WH"]]]]]
    }

    private static Map itemsPage(List nodes, boolean hasNext = false, String endCursor = null) {
        return [data: [orderItems: [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: hasNext, endCursor: endCursor]]]]
    }

    private static Map facilitiesPage(List<String> facilityIds) {
        return [data: [facilities: [edges: facilityIds.collect { [node: [facilityId: it, facilityName: "Store " + it]] }, pageInfo: [hasNextPage: false, endCursor: null]]]]
    }

    private static Map productsPage(List<String> productIds, Map<String, String> types = [:]) {
        return [data: [products: [edges: productIds.collect { [node: [productId: it, internalName: "SKU-" + it, productTypeId: types[it]]] },
                                  pageInfo: [hasNextPage: false, endCursor: null]]]]
    }

    private static Map item(String orderId, String seq, String group, String status = "ITEM_COMPLETED", int quantity = 1) {
        return [orderId: orderId, orderItemSeqId: seq, externalId: "L" + seq, productId: "P" + seq, quantity: quantity,
                statusId: status, shipGroupSeqId: group]
    }

    @Test
    void unitGrainWritesTheRestUnitRecordWithEachItemUnderItsShipGroup() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([unitOrder("M1")], false),
                itemsPage([item("M1", "00101", "00001", "ITEM_COMPLETED", 2), item("M1", "00102", "00002", "ITEM_CANCELLED")]),
                productsPage(["P00101", "P00102"]),
                facilitiesPage(["STORE_1", "WH"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, null, null, UNIT_OPTIONS)
            assertEquals([], result.errors)
            List<Map> recs = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals(3, recs.size(), "quantity 2 is two units, plus one")
            Map first = recs.find { it.orderItemSeqId == "00101" }
            assertEquals("SHM1", first.shopifyOrderId)
            assertEquals("M1", first.omsOrderId)
            assertEquals("STORE_1", first.facilityId)
            assertEquals("WH", recs.find { it.orderItemSeqId == "00102" }.facilityId)
            // DAR-UI-081: each unit names its SKU, read once for the page's products.
            assertEquals(["SKU-P00101", "SKU-P00101", "SKU-P00102"], recs.sort { it.orderItemSeqId }*.sku)
            assertEquals(4, client.calls.size(), "orders, one orderItems pass, one products pass, one facilities pass; no exchange pass when exclusion is off")
            assertEquals("productId:P00101,P00102", ((Map) client.calls[2].variables).q)
            assertEquals("facilityId:STORE_1,WH", ((Map) client.calls[3].variables).q)
            assertEquals(["Store STORE_1", "Store STORE_1", "Store WH"], recs.sort { it.orderItemSeqId }*.facilityName)
            // DAR-BE-129: a unit reads its orders in the shared orders document, so an order read of the window can share it.
            String doc = client.calls[0].document as String
            assertEquals(OmsGqlQueries.sharedOrdersPlan().document, doc)
            assertTrue(doc.contains("shipGroups(first: 3)"))
            assertFalse(doc.contains("identifications"))
            assertTrue(doc.contains("grandTotal"), "DAR-BE-118: 0 names a partial payment, which never reaches NetSuite")
            assertEquals("orderId:M1", ((Map) client.calls[1].variables).q)
        } finally { out.delete() }
    }

    @Test
    void anItemOutsideTheReadShipGroupsOrWithNoProductStillWritesItsUnit() {
        // DAR-BE-129: the order read takes two ship groups, so a third group's item arrives with no facility; on
        // 2026-10-26 that null key failed a 20-minute Oct 1-25 extract.
        OmsGqlLookupCache.reset()
        Map noProduct = item("M1", "00102", "00001") + [productId: null]
        ScriptedClient client = new ScriptedClient([
                ordersPage([unitOrder("M1")], false),
                itemsPage([item("M1", "00101", "00003"), noProduct]),
                productsPage(["P00101"]),
                facilitiesPage(["STORE_1", "WH"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, null, null, UNIT_OPTIONS)
            assertEquals([], result.errors)
            List<Map> recs = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals(["00101", "00102"], recs*.orderItemSeqId.sort())
            assertNull(recs.find { it.orderItemSeqId == "00101" }.facilityName)
            assertNull(recs.find { it.orderItemSeqId == "00102" }.sku)
        } finally { out.delete() }
    }

    /** OC165: a page with no pageInfo could be any page, so it fails MALFORMED; it is never read as the last one. */
    @Test
    void aPageWithNoPageInfoFailsInsteadOfReadingAsTheLastPage() {
        ScriptedClient client = new ScriptedClient([[data: [orders: [edges: [[node: order("M1")]]]]]])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, KEEP, null, [applyExchangeExclusion: false])
            assertTrue(((List) result.errors).join(" ").contains("MALFORMED"), "${result.errors}")
            assertFalse(out.exists() && out.length() > 0, "no file for a read that could be cut short")
        } finally { out.delete() }
    }

    /** OC166: a key repeated across lookup chunks is asked (and written) once, never twice (a false duplicate key downstream). */
    @Test
    void aRepeatedLookupKeyIsReadOnce() {
        List<String> keys = (1..OmsGqlQueries.LOOKUP_KEYS_CHUNK).collect { "K${it}".toString() } + ["K1"]
        ScriptedClient client = new ScriptedClient([ordersPage([order("K1")], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, KEEP, null, null, [applyExchangeExclusion: false],
                    OmsGqlOrderPageSource.fetcher(client, [lookupKeys: keys]))
            assertEquals([], result.errors)
            assertEquals(1, client.calls.size(), "one chunk: the repeat of K1 is not a second chunk")
            assertEquals(["K1"], ((List<Map>) (new JsonSlurper().parse(out) as Map).records)*.orderId)
        } finally { out.delete() }
    }

    /** OC146 (S40b's flattener) reaches the extract's metadata: an item of quantity 0 makes no unit and is counted, never lost. */
    @Test
    void aZeroQuantityItemIsCountedInTheUnitExtractsMetadata() {
        OmsGqlLookupCache.reset()
        ScriptedClient client = new ScriptedClient([
                ordersPage([unitOrder("M1")], false),
                itemsPage([item("M1", "00101", "00001"), item("M1", "00102", "00002", "ITEM_COMPLETED", 0)]),
                productsPage(["P00101", "P00102"]),
                facilitiesPage(["STORE_1", "WH"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, null, null, UNIT_OPTIONS)
            assertEquals([], result.errors)
            assertEquals(1, ((Map) result.requestMetadata).droppedNonPositiveQuantity)
            assertEquals(["00101"], ((List<Map>) (new JsonSlurper().parse(out) as Map).records)*.orderItemSeqId)
        } finally { out.delete() }
    }

    /** DAR-BE-318: a Keep field on a unit field is asked, not refused as an order field, and every unit is written for Spark. */
    @Test
    void aUnitLevelKeepFieldIsAcceptedAndEveryUnitWritten() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([unitOrder("M1")], false),
                itemsPage([item("M1", "00101", "00001"), item("M1", "00102", "00002", "ITEM_CANCELLED")]),
                productsPage(["P00101", "P00102"]),
                facilitiesPage(["STORE_1", "WH"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, null, ["unitState"], UNIT_OPTIONS)
            assertEquals([], result.errors)
            List<Map> recs = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals(["00101", "00102"], recs*.orderItemSeqId)
        } finally { out.delete() }
    }

    @Test
    void aFilterOnAFieldTheGraphqlUnitDoesNotCarryFailsTheExtract() {
        // DAR-BE-453: salesChannelEnumId is now read on every order, so a unit carries it; netsuiteOrderId still is not.
        ["netsuiteOrderId"].each { String field ->
            ScriptedClient client = new ScriptedClient([])
            File out = File.createTempFile("gql-", ".json"); out.delete()
            Map result = run(client, out, null, [field], UNIT_OPTIONS)
            assertTrue(((List) result.errors)[0].toString().contains(field), "${result.errors}")
            assertEquals(0, client.calls.size())
        }
    }

    /** DAR-BE-116: R1/R3 and R15 read the same order items for the same days; with sharing on, OMS is asked once. */
    @Test
    void twoUnitExtractsOfOneWindowShareOneReadAndEachWritesEveryUnit() {
        OmsGqlSharedRead.reset()
        OmsGqlLookupCache.reset()
        List<String> asked = Collections.synchronizedList([])
        java.util.concurrent.CountDownLatch both = new java.util.concurrent.CountDownLatch(2)
        OmsGqlClient client = new OmsGqlClient(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] }) {
            @Override
            Map execute(String document, Map variables, int reservation) {
                asked.add(document.contains("orderItems(") ? "items" : document.contains("products(") ? "products" :
                        document.contains("facilities(") ? "facilities" : document.contains("orderItemAssocs(") ? "exchange" : "orders")
                both.await(5, java.util.concurrent.TimeUnit.SECONDS)
                if (document.contains("orderItemAssocs(")) return [data: [orderItemAssocs: [edges: [], pageInfo: [hasNextPage: false]]]]
                if (document.contains("products(")) return [data: productsPage(["P00101", "P00102"]).data]
                if (document.contains("facilities(")) return [data: facilitiesPage(["STORE_1", "WH"]).data]
                if (document.contains("orderItems(")) {
                    return [data: itemsPage([item("M1", "00101", "00001"), item("M1", "00102", "00002", "ITEM_CANCELLED")]).data]
                }
                return [data: ordersPage([unitOrder("M1")], false).data]
            }
        }
        client.realEndpoint = true
        Map config = CONFIG
        def pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            // DAR-BE-318: each side's Keep fields (its filters run in Spark now), so both write every unit
            List<List> filters = [["unitState"], ["facilityId", "orderName"]]
            List<File> outs = filters.collect { File.createTempFile("gql-", ".json") }
            List futures = (0..1).collect { int i ->
                pool.submit({ ->
                    both.countDown()
                    OmsExtractSupport.extractOrdersToFile(config, FROM, THRU, outs[i], null, null, filters[i], UNIT_OPTIONS,
                            OmsGqlOrderPageSource.fetcher(client))
                } as java.util.concurrent.Callable)
            }
            futures.each { assertEquals([], ((Map) it.get(10, java.util.concurrent.TimeUnit.SECONDS)).errors) }
            // DAR-BE-181: the shared read's second exchange call is its completion fold's one reverse pass, still once for both.
            assertEquals(["exchange", "exchange", "facilities", "items", "orders", "products"], asked.sort(),
                    "one orders page, its exchange pass and fold and one items, products and facilities pass, for both extracts")
            assertEquals(["00101", "00102"], ((List<Map>) (new JsonSlurper().parse(outs[0]) as Map).records)*.orderItemSeqId)
            List<Map> second = (List<Map>) (new JsonSlurper().parse(outs[1]) as Map).records
            assertEquals(["00101", "00102"], second*.orderItemSeqId)
            assertEquals(["#M1", "#M1"], second*.orderName, "each extract carries only its own Keep fields")
            assertTrue(((List<Map>) (new JsonSlurper().parse(outs[0]) as Map).records).every { !it.containsKey("orderName") })
            outs*.delete()
        } finally {
            pool.shutdownNow()
            OmsGqlSharedRead.reset()
            OmsGqlLookupCache.reset()
        }
    }

    /** DAR-BE-129: the Oct 1-25 audit read the month's orders twice, once per shape; now one read serves both. */
    @Test
    void anOrderExtractAndAUnitExtractOfOneWindowShareOneOrdersRead() {
        OmsGqlSharedRead.reset()
        OmsGqlLookupCache.reset()
        List<String> asked = Collections.synchronizedList([])
        java.util.concurrent.CountDownLatch both = new java.util.concurrent.CountDownLatch(2)
        OmsGqlClient client = new OmsGqlClient(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] }) {
            @Override
            Map execute(String document, Map variables, int reservation) {
                asked.add(document.contains("orderItems(") ? "items" : document.contains("products(") ? "products" :
                        document.contains("facilities(") ? "facilities" : document.contains("orderItemAssocs(") ? "exchange" : "orders")
                both.await(5, java.util.concurrent.TimeUnit.SECONDS)
                if (document.contains("orderItemAssocs(")) return [data: [orderItemAssocs: [edges: [], pageInfo: [hasNextPage: false]]]]
                if (document.contains("products(")) return [data: productsPage(["P00101"]).data]
                if (document.contains("facilities(")) return [data: facilitiesPage(["STORE_1", "WH"]).data]
                if (document.contains("orderItems(")) return [data: itemsPage([item("M1", "00101", "00001")]).data]
                return [data: ordersPage([unitOrder("M1")], false).data]
            }
        }
        client.realEndpoint = true
        def pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            List<File> outs = [File.createTempFile("gql-", ".json"), File.createTempFile("gql-", ".json")]
            // KEEP asks only for the always-read fields and a derived one: covered by the shared read, so it joins it.
            List<String> keep = KEEP
            List futures = [
                    pool.submit({ -> both.countDown()
                        OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, outs[0], keep, null, null, null, OmsGqlOrderPageSource.fetcher(client))
                    } as java.util.concurrent.Callable),
                    pool.submit({ -> both.countDown()
                        OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, outs[1], null, null, null, UNIT_OPTIONS, OmsGqlOrderPageSource.fetcher(client))
                    } as java.util.concurrent.Callable)]
            futures.each { assertEquals([], ((Map) it.get(10, java.util.concurrent.TimeUnit.SECONDS)).errors) }
            // DAR-BE-181: the second exchange call is the shared read's completion fold (one reverse pass), still once for both.
            assertEquals(["exchange", "exchange", "facilities", "items", "orders", "products"], asked.sort(), "the orders page is asked once for both")
            assertEquals(["M1"], ((List<Map>) (new JsonSlurper().parse(outs[0]) as Map).records)*.orderId)
            assertEquals(["00101"], ((List<Map>) (new JsonSlurper().parse(outs[1]) as Map).records)*.orderItemSeqId)
            outs*.delete()
        } finally {
            pool.shutdownNow()
            OmsGqlSharedRead.reset()
            OmsGqlLookupCache.reset()
        }
    }

    @Test
    void orderItemsFollowTheirOwnCursor() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([unitOrder("M1")], false),
                itemsPage([item("M1", "00101", "00001")], true, "I1"),
                itemsPage([item("M1", "00102", "00001")], false),
                productsPage(["P00101", "P00102"]),
                facilitiesPage(["STORE_1", "WH"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            assertEquals(2, run(client, out, null, null, UNIT_OPTIONS).recordCount)
            assertEquals("I1", ((Map) client.calls[2].variables).after)
        } finally { out.delete() }
    }

    @Test
    void exchangeOrdersAreCountedAndManifestedLikeRest() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1"), order("M2")], false),
                assocsPage([[orderId: "M2", orderItemSeqId: "00101", toOrderId: "M0", orderItemAssocTypeId: "EXCHANGE"]])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out)
            assertEquals(2, result.recordCount, "DAR-BE-318: the exchange order is written, flagged, for Keep to set aside")
            assertEquals(["N", "Y"], ((List<Map>) (new JsonSlurper().parse(out) as Map).records)*.isExchangeOrder)
            assertEquals("M0", ((Map) ((List) result.exchangeManifest)[0]).toOrderId)
            assertEquals(1, ((Map) ((Map) (new JsonSlurper().parse(out) as Map).metadata).filters).excludedExchangeOrderCount)
        } finally { out.delete() }
    }

    @Test
    void theExchangePassPagesToExhaustion() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1"), order("M2")], false),
                assocsPage([[orderId: "M1", toOrderId: "M0", orderItemAssocTypeId: "EXCHANGE"]], true, "A1"),
                assocsPage([[orderId: "M2", toOrderId: "M0", orderItemAssocTypeId: "EXCHANGE"]], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            assertEquals(2, run(client, out).recordCount)
            assertEquals(["Y", "Y"], ((List<Map>) (new JsonSlurper().parse(out) as Map).records)*.isExchangeOrder, "both pages' exchanges found")
            assertEquals("A1", ((Map) client.calls[2].variables).after)
        } finally { out.delete() }
    }

    @Test
    void aThrottledPageMidWindowFailsTheExtractAndWritesNoFile() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], true, "C1"),
                [thrown: new OmsGqlException("THROTTLED", "throttled")]])
        File out = File.createTempFile("gql-", ".json")
        out.delete()
        Map result = run(client, out)
        assertTrue(((List) result.errors)[0].toString().contains("THROTTLED"))
        assertEquals(false, result.dataAvailable)
        assertFalse(out.exists())
    }

    @Test
    void anUnsupportedFilterFieldFailsBeforeAnyCall() {
        ScriptedClient client = new ScriptedClient([])
        File out = File.createTempFile("gql-", ".json")
        out.delete()
        Map result = run(client, out, KEEP, ["netsuiteOrderId"])
        assertTrue(((List) result.errors)[0].toString().contains("netsuiteOrderId"))
        assertEquals(0, client.calls.size())
    }

    @Test
    void unsupportedOptionsAreRefusedNotIgnored() {
        [[orderStatusIds: ["ORDER_APPROVED"]], [windowFieldName: "entryDate"]].each { Map options ->
            ScriptedClient client = new ScriptedClient([])
            File out = File.createTempFile("gql-", ".json")
            out.delete()
            Map result = run(client, out, KEEP, null, options)
            assertTrue(((List) result.errors).size() > 0, "options ${options} must be refused")
            assertEquals(0, client.calls.size())
        }
    }

    @Test
    void anEmptyWindowIsAnEmptyExtractWithNoErrorAndNoExchangeCall() {
        ScriptedClient client = new ScriptedClient([ordersPage([], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out)
            assertEquals(0, result.recordCount)
            assertEquals([], result.errors)
            assertEquals(1, client.calls.size())
        } finally { out.delete() }
    }

    @Test
    void theWindowTravelsAsAVariableAndPaginationRecordsTheSlotCap() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1", (1..OmsGqlQueries.PAYMENT_PREF_SLOTS).collect { [paymentMethodTypeId: "GIFT_CARD"] })], false),
                assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out)
            Map first = (Map) client.calls[0]
            assertTrue(((Map) first.variables).q.toString().contains("orderDate:<2026-09-24T20:00:00Z"))
            assertFalse((first.document as String).contains("<"))
            Map pagination = (Map) ((Map) (new JsonSlurper().parse(out) as Map).metadata).pagination
            assertEquals(1, pagination.paymentPreferenceSlotsFullCount)
            assertEquals(true, pagination.orderTypeFilteredServerSide)
        } finally { out.delete() }
    }

    /** DAR-BE-153: a rule on paymentRefNums asks six slots with manualRefNum and gets the ids on each record. */
    @Test
    void aRuleOnPaymentRefNumsReadsTheOppsShopifyTransactionIds() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1", [[manualRefNum: "20766330257539"], [manualRefNum: null]])], false),
                assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, ["orderId", "externalId", "paymentRefNums"])
            assertTrue(((Map) client.calls[0]).document.toString().contains(
                    "paymentPreferences(first: ${OmsGqlQueries.REFNUM_PAYMENT_PREF_SLOTS}) { manualRefNum }".toString()))
            List records = (List) (new JsonSlurper().parse(out) as Map).records
            assertEquals("20766330257539", ((Map) records[0]).paymentRefNums)
        } finally { out.delete() }
    }

    /**
     * DAR-BE-300: Shopify keeps an exchange line on the original order; HotWax puts it on an EXC- order. itemQuantity is
     * the original's units plus its EXC- orders' (the EXCHANGE assocs pointing at it), read in the same items call.
     */
    @Test
    void itemQuantityAddsTheUnitsOfTheOrdersExchangeOrders() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1"), order("M2")], false),
                assocsPage([]),
                assocsPage([[orderId: "E1", orderItemSeqId: "00101", toOrderId: "M1", orderItemAssocTypeId: "EXCHANGE"],
                            [orderId: "E1", orderItemSeqId: "00102", toOrderId: "M1", orderItemAssocTypeId: "EXCHANGE"]]),
                itemsPage([item("M1", "00101", "00001"), item("M1", "00102", "00001"), item("M2", "00101", "00001"),
                           item("E1", "00101", "00001"), item("E1", "00102", "00001")])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, ["orderId", "externalId", "itemQuantity"])
            assertEquals("toOrderId:M1,M2 orderItemAssocTypeId:EXCHANGE", ((Map) client.calls[2].variables).q)
            assertEquals("orderId:M1,M2,E1", ((Map) client.calls[3].variables).q)
            List records = (List) (new JsonSlurper().parse(out) as Map).records
            assertEquals(["4", "1"], records.collect { (it as Map).itemQuantity })
        } finally { out.delete() }
    }

    /**
     * DAR-BE-368: asked for orderItems, each order carries its items in item order with the Shopify line id, SKU, quantity
     * and status; an order HotWax returned no item for carries none. Not asked, no item is read.
     * DAR-BE-454: and each item's product type (DIGITAL_GOOD for an eGC or warranty), from the same one products read
     * that gives the SKU.
     */
    @Test
    void orderItemsCarriesEachItemWithItsShopifyLineSkuQuantityStatusAndType() {
        OmsGqlLookupCache.reset()
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1"), order("M2")], false),
                assocsPage([]),
                itemsPage([item("M1", "00102", "00001", "ITEM_CANCELLED", 2), item("M1", "00101", "00001")]),
                productsPage(["P00101", "P00102"], [P00101: "FINISHED_GOOD", P00102: "DIGITAL_GOOD"])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, ["orderId", "externalId", "orderItems"])
            assertEquals([], result.errors)
            assertEquals("orderId:M1,M2", ((Map) client.calls[2].variables).q)
            assertEquals(4, client.calls.size(), "orders, assocs, one items read, one products read: the type rides the SKU's read")
            assertTrue(client.calls[3].document.contains("productTypeId"), "the products read asks the type")
            assertEquals(OmsGqlQueries.PRODUCT_NAMES_RESERVATION, client.calls[3].reservation, "sized for its three scalars")
            List<Map> records = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals([[orderItemSeqId: "00101", externalId: "L00101", productId: "P00101", sku: "SKU-P00101", productTypeId: "FINISHED_GOOD",
                           quantity: 1, statusId: "ITEM_COMPLETED"],
                          [orderItemSeqId: "00102", externalId: "L00102", productId: "P00102", sku: "SKU-P00102", productTypeId: "DIGITAL_GOOD",
                           quantity: 2, statusId: "ITEM_CANCELLED"]],
                    records[0].orderItems)
            assertEquals([], records[1].orderItems)
        } finally {
            out.delete()
            OmsGqlLookupCache.reset()
        }

        ScriptedClient lean = new ScriptedClient([ordersPage([order("M1")], false), assocsPage([])])
        File leanOut = File.createTempFile("gql-", ".json")
        try {
            run(lean, leanOut, ["orderId", "externalId"])
            assertEquals(2, lean.calls.size(), "no item read when orderItems is not asked")
            assertFalse(((List<Map>) (new JsonSlurper().parse(leanOut) as Map).records)[0].containsKey("orderItems"))
        } finally { leanOut.delete() }
    }

    /** DAR-BE-300: an assoc to an order not asked for means HotWax ignored the toOrderId filter; never count on it. */
    @Test
    void anExchangeAssocToAnOrderNotAskedForFailsTheExtract() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], false),
                assocsPage([]),
                assocsPage([[orderId: "E7", toOrderId: "M7", orderItemAssocTypeId: "EXCHANGE"]])])
        File out = File.createTempFile("gql-", ".json"); out.delete()
        Map result = run(client, out, ["orderId", "externalId", "itemQuantity"])
        assertTrue(((List) result.errors)[0].toString().contains("MALFORMED"), String.valueOf(result.errors))
        assertEquals(false, result.dataAvailable)
        assertFalse(out.exists())
    }

    // ---- review fix pass ----

    @Test
    void anUnsupportedFilterFieldFailsEvenWithNoProjection() {
        ScriptedClient client = new ScriptedClient([])
        File out = File.createTempFile("gql-", ".json"); out.delete()
        Map result = run(client, out, null, ["netsuiteOrderId"])
        assertTrue(((List) result.errors)[0].toString().contains("netsuiteOrderId"))
        assertEquals(0, client.calls.size())
    }

    @Test
    void aFilterFieldIsSelectedEvenWithNoProjection() {
        ScriptedClient client = new ScriptedClient([ordersPage([], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, null, ["productStoreId", "isExchangeOrder"])
            assertTrue((client.calls[0].document as String).contains("productStoreId"))
            assertFalse((client.calls[0].document as String).contains("isExchangeOrder"), "the extract writes the flag; it never asks for it")
        } finally { out.delete() }
    }

    /**
     * DAR-BE-153: Steve Madden's run drops POS orders on the HotWax side; its Shopify store holds none to drop. DAR-BE-318: the
     * channel is asked and written, and Spark Keep sets the POS orders aside.
     */
    @Test
    void aSalesChannelKeepFieldIsSelectedAndEveryOrderWritten() {
        Map pos = order("M2") + [salesChannelEnumId: "POS_SALES_CHANNEL"]
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1") + [salesChannelEnumId: "WEB_SALES_CHANNEL"], pos], false),
                                                    assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            Map result = run(client, out, KEEP, ["salesChannelEnumId"])
            assertEquals([], result.errors ?: [])
            assertTrue((client.calls[0].document as String).contains("salesChannelEnumId"))
            List<Map> recs = (List<Map>) (new JsonSlurper().parse(out) as Map).records
            assertEquals(["#M1", "#M2"], recs*.orderName)
        } finally { out.delete() }
    }

    private static void assertFailsClosed(List<Map> queued, String expected, Map config = CONFIG) {
        ScriptedClient client = new ScriptedClient(queued)
        File out = File.createTempFile("gql-", ".json"); out.delete()
        Map result = OmsExtractSupport.extractOrdersToFile(config, FROM, THRU, out, KEEP, null, null, null,
                OmsGqlOrderPageSource.fetcher(client))
        assertTrue(((List) result.errors).size() > 0, "expected an error, got a clean extract")
        assertTrue(((List) result.errors)[0].toString().contains(expected), ((List) result.errors)[0].toString())
        assertEquals(false, result.dataAvailable)
        assertFalse(out.exists())
    }

    @Test
    void aResponseWithNoOrdersConnectionIsAnErrorNotAnEmptyExtract() {
        assertFailsClosed([[data: [:]]], "MALFORMED")
        assertFailsClosed([[data: null]], "MALFORMED")
        assertFailsClosed([[data: [orders: [pageInfo: [hasNextPage: false]]]]], "MALFORMED")
    }

    @Test
    void hasNextPageWithoutACursorIsAnErrorNotATruncatedExtract() {
        assertFailsClosed([ordersPage([order("M1")], true, null), assocsPage([])], "MALFORMED")
    }

    @Test
    void aRepeatedCursorIsAnErrorNotAnEndlessLoop() {
        assertFailsClosed([ordersPage([order("M1")], true, "C1"),
                           ordersPage([order("M2")], true, "C1")], "MALFORMED")
    }

    @Test
    void anAssocsResponseWithNoConnectionIsAnError() {
        // A missing exchange pass would let exchange orders re-enter as "in OMS, missing from Shopify".
        assertFailsClosed([ordersPage([order("M1")], false), [data: [:]]], "MALFORMED")
    }

    // ---- DAR-BE-181: an exchange line counts as completed only when its EXC- order has shipped ----

    private static final List KEEP_COMPLETED = KEEP + ["isCompleted"]

    private static List<Map> records(File out) { return (List<Map>) (new JsonSlurper().parse(out) as Map).records }

    private static Map exchangeAssoc(String exchange, String original) {
        return [orderId: exchange, orderItemSeqId: "00101", toOrderId: original, orderItemAssocTypeId: "EXCHANGE"]
    }

    /** A plain order no EXC- order points at is unchanged; the batch pays one reverse pass and no status read. */
    @Test
    void aCompletedOrderWithNoExchangeStaysCompletedAfterOneReversePass() {
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1")], false), assocsPage([]), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            assertEquals(["Y"], records(out)*.isCompleted)
            assertEquals(3, client.calls.size())
            assertEquals("toOrderId:M1 orderItemAssocTypeId:EXCHANGE", ((Map) client.calls[2].variables).q)
        } finally { out.delete() }
    }

    /** A batch with no completed order has nothing to fold: no reverse pass at all. */
    @Test
    void aBatchWithNoCompletedOrderMakesNoReversePass() {
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1") + [statusId: "ORDER_APPROVED"]], false), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            assertEquals(["N"], records(out)*.isCompleted)
            assertEquals(2, client.calls.size())
        } finally { out.delete() }
    }

    /** A read that keeps no isCompleted (a presence-only run) pays nothing for the fold. */
    @Test
    void aReadThatKeepsNoIsCompletedMakesNoReversePass() {
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1")], false), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out)
            assertEquals(2, client.calls.size())
        } finally { out.delete() }
    }

    /**
     * Gorjana #GOR197425473 (2026-11-01): the AfterShip exchange line sits unfulfilled on the SAME Shopify order, while
     * HotWax put it on EXC-#GOR197425473-1 and completed the original alone. The EXC- order is on a later page of the same
     * read, still approved: the original is not completed, and its status is taken from the read (no status call).
     */
    @Test
    void anOpenExchangeOrderOnALaterPageMakesItsOriginalNotCompleted() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], true, "C1"),
                ordersPage([order("E1") + [statusId: "ORDER_APPROVED"]], false),
                assocsPage([exchangeAssoc("E1", "M1")]),
                assocsPage([exchangeAssoc("E1", "M1")])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            Map byId = records(out).collectEntries { [(it.orderId): it] }
            assertEquals("N", byId.M1.isCompleted, "the exchange line has not shipped")
            assertEquals("Y", byId.E1.isExchangeOrder)
            assertEquals(4, client.calls.size(), "no status read: E1 was in the read")
        } finally { out.delete() }
    }

    /** The EXC- order was made after the read's window: its status is read by id, once, for the batch. */
    @Test
    void anExchangeOrderOutsideTheReadIsReadByIdForItsStatus() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1"), order("M2")], false), assocsPage([]),
                assocsPage([exchangeAssoc("E9", "M1"), exchangeAssoc("E8", "M2")]),
                ordersPage([[orderId: "E9", statusId: "ORDER_APPROVED"], [orderId: "E8", statusId: "ORDER_COMPLETED"]], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            assertEquals(["N", "Y"], records(out)*.isCompleted, "E9 still open; E8 shipped")
            assertEquals("orderId:E9,E8", ((Map) client.calls[3].variables).q)
            assertEquals(4, client.calls.size())
        } finally { out.delete() }
    }

    /** A cancelled EXC- order leaves nothing to ship, so the original stays completed. */
    @Test
    void aCancelledExchangeOrderLeavesItsOriginalCompleted() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], false), assocsPage([]), assocsPage([exchangeAssoc("E9", "M1")]),
                ordersPage([[orderId: "E9", statusId: "ORDER_CANCELLED"]], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            assertEquals(["Y"], records(out)*.isCompleted)
        } finally { out.delete() }
    }

    /**
     * Gorjana #GOR197391849: exchanged for an e-gift card, which ships nothing, so HotWax makes no EXC- order and no assoc
     * points at the original: it stays completed.
     */
    @Test
    void aGiftCardExchangeHasNoExchangeOrderSoTheOriginalStaysCompleted() {
        ScriptedClient client = new ScriptedClient([ordersPage([order("M1")], false), assocsPage([]), assocsPage([])])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            assertEquals(["Y"], records(out)*.isCompleted)
        } finally { out.delete() }
    }

    /** HotWax answering no status for an assoc'd EXC- order: unknown, so the original keeps its own status and it is counted. */
    @Test
    void anExchangeOrderHotWaxDoesNotReturnLeavesTheOriginalAsItIsAndIsCounted() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], false), assocsPage([]), assocsPage([exchangeAssoc("E9", "M1")]), ordersPage([], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, KEEP_COMPLETED)
            assertEquals(["Y"], records(out)*.isCompleted)
            Map pagination = (Map) ((Map) (new JsonSlurper().parse(out) as Map).metadata).pagination
            assertEquals(1, pagination.exchangeStatusUnknownCount)
        } finally { out.delete() }
    }

    /** A stray assoc in the fold's reverse pass means HotWax ignored the filter: the extract fails, never a guessed status. */
    @Test
    void aStrayAssocInTheFoldsReversePassFailsTheExtract() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], false), assocsPage([]), assocsPage([exchangeAssoc("E7", "M7")])])
        File out = File.createTempFile("gql-", ".json"); out.delete()
        Map result = run(client, out, KEEP_COMPLETED)
        assertTrue(((List) result.errors)[0].toString().contains("MALFORMED"), String.valueOf(result.errors))
        assertFalse(out.exists())
    }

    /** A read keeping itemQuantity and isCompleted makes ONE reverse pass for both (DAR-BE-300's map is reused). */
    @Test
    void itemQuantityAndIsCompletedShareOneReversePass() {
        ScriptedClient client = new ScriptedClient([
                ordersPage([order("M1")], false), assocsPage([]), assocsPage([exchangeAssoc("E9", "M1")]),
                itemsPage([item("M1", "00101", "00001"), item("E9", "00101", "00001")]),
                ordersPage([[orderId: "E9", statusId: "ORDER_APPROVED"]], false)])
        File out = File.createTempFile("gql-", ".json")
        try {
            run(client, out, ["orderId", "externalId", "itemQuantity", "isCompleted"])
            assertEquals(5, client.calls.size())
            assertEquals([["2", "N"]], records(out).collect { [it.itemQuantity, it.isCompleted] })
        } finally { out.delete() }
    }
}
