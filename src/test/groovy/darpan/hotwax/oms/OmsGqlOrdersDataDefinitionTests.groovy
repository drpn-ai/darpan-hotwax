package darpan.hotwax.oms

import darpan.datasource.DataSourceDefinitionSupport
import darpan.datasource.DataSourceRunner
import darpan.datasource.GraphQlTransport
import darpan.datasource.RecordConditions
import darpan.reconciliation.source.SourceFilterSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-176. The OMS sales-orders read as data (data/HotWaxDataSourceDefinitionsSeedData.xml, OMS_ORDERS_GQL_V1) writes
 * the same records, counts and exchange manifest as the coded extract#HotWaxOmsGqlOrders path, and asks HotWax for the
 * same fields at the same page size for every set of fields a run keeps or filters on.
 *
 * One scripted HotWax server answers both paths, and answers like the real one where it matters: only the fields the
 * document selects come back, payment rows stop at the `first:` asked, and (optionally) the exchange type term is
 * ignored, so a wrong selection shows up as a different record, not as a pass.
 *
 * Records are compared as multisets after the extract file's JSON round trip, with null and absent taken as the same
 * (the coded read writes a selected field HotWax left null; the data read leaves an optional field out): every reader
 * looks a field up by path, where both give null.
 */
class OmsGqlOrdersDataDefinitionTests {

    /**
     * Fields the coded read derives that the definition does not offer yet, each with why. The DAR-BE-308 cutover adds
     * them (and this map empties); DataDefinitionDriftGuardTests allows the same differences by these reasons.
     */
    static final Map<String, String> CODED_ONLY_FIELDS = [
            completedLineIds: "DAR-BE-457: the lines whose items are all completed or cancelled with one completed, a grouping over orderItems the derive rows cannot express yet; the cutover needs that derive.",
    ].asImmutable()

    static final Map CONFIG = OmsGqlOrderItemsDataDefinitionTests.CONFIG
    static final List<String> CONNECTION_FIELDS = OmsGqlOrderItemsDataDefinitionTests.CONNECTION_FIELDS
    static final String FROM = "2026-10-01T00:00:00Z"
    static final String THRU = "2026-10-03T00:00:00Z"
    /** The OMS_GQL connector's keepFieldsBase (darpan/data/SourceSystemConnectorSeedData.xml). */
    static final List<String> BASE = ["orderId", "orderName", "externalId", "grandTotal", "orderDate", "statusId", "currencyUomId",
                                      "billToCustomer", "shipGroups"]

    private static Map opp(String method, String status, Object amount, String ref) {
        return [paymentMethodTypeId: method, statusId: status, maxAmount: amount, manualRefNum: ref]
    }

    private static Map order(Map m) {
        return [orderTypeId: "SALES_ORDER", currencyUomId: "USD", statusFlowId: "STANDARD", productStoreId: "STORE_A",
                salesChannelEnumId: "WEB_SALES_CHANNEL", orderItemCount: 1, lastUpdatedTxStamp: "2026-10-02T00:00:00Z",
                identifications: [], notes: [], statuses: [], billToCustomer: null,
                shipGroups: [edges: [[node: [shipGroupSeqId: "00001", facilityId: "F1", shipmentMethodTypeId: "STANDARD"]]]]] + m
    }

    static final List<Map> ORDERS = [
            order(orderId: "O1", orderName: "#1", externalId: "SH1", statusId: "ORDER_APPROVED", orderDate: "2026-10-01T05:00:00Z",
                    grandTotal: "120.50", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_SETTLED", 120.5, " t1 ")],
                    billToCustomer: [firstName: "Ada", lastName: null],
                    identifications: [[orderIdentificationTypeId: "SHOPIFY_ORD_ID", idValue: "111"]],
                    notes: [[note: [noteInfo: "duplicate order"]]],
                    statuses: [[statusId: "ORDER_APPROVED", statusDatetime: "2026-10-01T05:01:00Z", orderItemSeqId: null]]),
            order(orderId: "O2", orderName: "#2", externalId: null, statusId: "ORDER_COMPLETED", orderDate: "2026-10-01T09:30:00Z",
                    grandTotal: 10, paymentPreferences: [], productStoreId: "STORE_B"),
            // An exchange's original: left out, listed in the manifest.
            order(orderId: "O3", orderName: "#3", externalId: " SH3 ", statusId: "ORDER_COMPLETED", orderDate: "2026-10-01T11:00:00Z",
                    grandTotal: "40.00", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_SETTLED", 40, "t9")]),
            // Five payment rows: two slots are full, so are five; refs repeat and one is blank. S99-025: every nested list
            // fills its first: N (5 identifications, 3 ship groups, 5 notes, 12 statuses).
            order(orderId: "O4", orderName: "#4", externalId: "SH4", statusId: "ORDER_APPROVED", orderDate: "2026-10-01T20:00:00Z",
                    identifications: (1..5).collect { [orderIdentificationTypeId: "SHOPIFY_ORD_ID", idValue: "4${it}"] },
                    notes: (1..5).collect { [note: [noteInfo: "note ${it}"]] },
                    statuses: (1..12).collect { [statusId: "ORDER_APPROVED", statusDatetime: "2026-10-01T20:00:00Z", orderItemSeqId: "0000${it}"] },
                    shipGroups: [edges: (1..3).collect { [node: [shipGroupSeqId: "0000${it}", facilityId: "F1", shipmentMethodTypeId: "STANDARD"]] }],
                    grandTotal: "0.000", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_SETTLED", 1, "t2"), opp("CASH", "PAYMENT_RECEIVED", 2, "t3"),
                    opp("CREDIT_CARD", "PAYMENT_SETTLED", 3, "t2"), opp("GIFT_CARD", "PAYMENT_SETTLED", 4, "t4"), opp("CREDIT_CARD", "PAYMENT_SETTLED", 5, "t5")]),
            // Two rows: full at two slots, not at five.
            order(orderId: "O5", orderName: "#5", externalId: "SH5", statusId: "ORDER_CREATED", orderDate: "2026-10-02T02:00:00Z",
                    grandTotal: "15", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_AUTHORIZED", 7, "t6"), opp(null, "PAYMENT_NOT_RECEIVED", 8, "")]),
            // A non-exchange association (when the server ignores the type term): kept on both paths.
            order(orderId: "O6", orderName: "#6", externalId: "SH6", statusId: "ORDER_APPROVED", orderDate: "2026-10-02T09:00:00Z",
                    grandTotal: "9.99", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_SETTLED", 9.99, "t7")], productStoreId: null),
            order(orderId: "O7", orderName: "#7", externalId: "SH7", statusId: "ORDER_COMPLETED", orderDate: "2026-10-02T23:59:59Z",
                    grandTotal: "1", paymentPreferences: [opp("CASH", "PAYMENT_RECEIVED", 1, null)]),
            order(orderId: "R1", orderName: "#R1", externalId: "SHR1", orderTypeId: "RETURN_ORDER", statusId: "ORDER_APPROVED",
                    orderDate: "2026-10-01T06:00:00Z", grandTotal: "5", paymentPreferences: []),
    ]
    static final List<Map> ASSOCS = [
            [orderId: "O3", orderItemSeqId: "00001", toOrderId: "O9", toOrderItemSeqId: "00001", orderItemAssocTypeId: "EXCHANGE"],
            [orderId: "O3", orderItemSeqId: "00002", toOrderId: "O10", toOrderItemSeqId: "00001", orderItemAssocTypeId: "EXCHANGE"],
            [orderId: "O6", orderItemSeqId: "00001", toOrderId: "O11", toOrderItemSeqId: "00001", orderItemAssocTypeId: "REPLACEMENT"],
            // DAR-BE-300: an EXC- order outside the window exchanging two of O1's lines (one assoc row a line).
            [orderId: "EXC9", orderItemSeqId: "00001", toOrderId: "O1", toOrderItemSeqId: "00001", orderItemAssocTypeId: "EXCHANGE"],
            [orderId: "EXC9", orderItemSeqId: "00002", toOrderId: "O1", toOrderItemSeqId: "00002", orderItemAssocTypeId: "EXCHANGE"],
    ]
    /** DAR-BE-368: item rows, out of item order on purpose; P_NONAME has no internalName (its SKU is null). */
    static final List<Map> ITEMS = [
            [orderId: "O1", orderItemSeqId: "00002", externalId: "L12", productId: "P_SKU_B", quantity: 2, statusId: "ITEM_APPROVED", shipGroupSeqId: "00001"],
            [orderId: "O1", orderItemSeqId: "00001", externalId: "L11", productId: "P_SKU_A", quantity: 1, statusId: "ITEM_COMPLETED", shipGroupSeqId: "00001"],
            [orderId: "O5", orderItemSeqId: "00001", externalId: null, productId: "P_NONAME", quantity: 3, statusId: "ITEM_CREATED", shipGroupSeqId: "00001"],
            [orderId: "O3", orderItemSeqId: "00001", externalId: "L31", productId: "P_SKU_A", quantity: 1, statusId: "ITEM_COMPLETED", shipGroupSeqId: "00001"],
            [orderId: "EXC9", orderItemSeqId: "00001", externalId: "LX1", productId: "P_SKU_A", quantity: 1, statusId: "ITEM_APPROVED", shipGroupSeqId: "00001"],
            [orderId: "EXC9", orderItemSeqId: "00002", externalId: "LX2", productId: "P_SKU_B", quantity: "2.000000", statusId: "ITEM_APPROVED", shipGroupSeqId: "00001"],
    ]
    /** DAR-BE-454: P_NONAME is a digital good with no name: its type is still read, its SKU stays null. */
    static final List<Map> PRODUCTS = [[productId: "P_SKU_A", internalName: "SKU-A", productTypeId: "FINISHED_GOOD"],
                                       [productId: "P_SKU_B", internalName: "SKU-B", productTypeId: null],
                                       [productId: "P_NONAME", internalName: null, productTypeId: "DIGITAL_GOOD"]]

    /**
     * DAR-BE-308 T1, the value-parity fixture (DataDefinitionDriftGuardTests): the class's fixture plus two completed
     * originals with an EXC- order each, outside the window (DAR-BE-181). EXC8 has not shipped, so the coded read says O8 is
     * not completed; EXC12 has, so O12 stays completed. Each EXC- order's units count on its original (DAR-BE-300). O7 has
 * an item whose quantity no bounded decimal holds (OC242). O4 fills every nested list (S99-025) and O5's item is a digital
 * good (DAR-BE-454), from the class's fixture.
     */
    static final List<Map> PARITY_ORDERS = ORDERS + [
            order(orderId: "O8", orderName: "#8", externalId: "SH8", statusId: "ORDER_COMPLETED", orderDate: "2026-10-01T12:00:00Z",
                    grandTotal: "30", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_SETTLED", 30, "t8")]),
            order(orderId: "O12", orderName: "#12", externalId: "SH12", statusId: "ORDER_COMPLETED", orderDate: "2026-10-02T12:00:00Z",
                    grandTotal: "20", paymentPreferences: [opp("CREDIT_CARD", "PAYMENT_SETTLED", 20, "t12")]),
            order(orderId: "EXC8", orderName: "#EXC8", externalId: null, statusId: "ORDER_APPROVED", orderDate: "2026-09-20T12:00:00Z",
                    grandTotal: "0", paymentPreferences: []),
            order(orderId: "EXC12", orderName: "#EXC12", externalId: null, statusId: "ORDER_COMPLETED", orderDate: "2026-09-21T12:00:00Z",
                    grandTotal: "0", paymentPreferences: []),
    ]
    static final List<Map> PARITY_ASSOCS = ASSOCS + [
            [orderId: "EXC8", orderItemSeqId: "00001", toOrderId: "O8", toOrderItemSeqId: "00001", orderItemAssocTypeId: "EXCHANGE"],
            [orderId: "EXC12", orderItemSeqId: "00001", toOrderId: "O12", toOrderItemSeqId: "00001", orderItemAssocTypeId: "EXCHANGE"],
    ]
    static final List<Map> PARITY_ITEMS = ITEMS + [
            [orderId: "O8", orderItemSeqId: "00001", externalId: "L81", productId: "P_SKU_A", quantity: 1, statusId: "ITEM_COMPLETED", shipGroupSeqId: "00001"],
            [orderId: "EXC8", orderItemSeqId: "00001", externalId: "LX8", productId: "P_SKU_B", quantity: 1, statusId: "ITEM_APPROVED", shipGroupSeqId: "00001"],
            [orderId: "O12", orderItemSeqId: "00001", externalId: "L121", productId: "P_SKU_A", quantity: 2, statusId: "ITEM_COMPLETED", shipGroupSeqId: "00001"],
            [orderId: "EXC12", orderItemSeqId: "00001", externalId: "LX12", productId: "P_SKU_A", quantity: 1, statusId: "ITEM_COMPLETED", shipGroupSeqId: "00001"],
            // OC242: a quantity no bounded decimal holds is never summed or written out
            [orderId: "O7", orderItemSeqId: "00001", externalId: "L71", productId: "P_SKU_A", quantity: "1E999999999", statusId: "ITEM_COMPLETED", shipGroupSeqId: "00001"],
    ]

    static Server parityServer() {
        Server s = new Server()
        s.orders = PARITY_ORDERS
        s.assocs = PARITY_ASSOCS
        s.items = PARITY_ITEMS
        return s
    }

    /** A HotWax moqui-gql stand-in that returns only what the document selects. */
    static class Server {
        final List<Map> calls = Collections.synchronizedList(new ArrayList<Map>())
        Integer refuseCostAbove = null
        boolean ignoreAssocType = false
        /** DAR-BE-308 T1: a parity case answers from its own fixture; every other test from the class's. */
        List<Map> orders = ORDERS
        List<Map> assocs = ASSOCS
        List<Map> items = ITEMS

        Closure sender() {
            return { String url, Map headers, String body ->
                Map req = (Map) new JsonSlurper().parseText(body)
                Map vars = (Map) (req.variables ?: [:])
                String query = req.query as String
                String op = (query =~ /query\s+(\w+)/).with { it.find() ? it.group(1) : "?" }
                calls << [op: op, q: vars.q, first: vars.first, query: query]
                int first = (vars.first as Number).intValue()
                if (refuseCostAbove != null && op == "OmsOrderGrain" && first > refuseCostAbove) {
                    return [statusCode: 200, body: JsonOutput.toJson([data: null, errors: [[message: "cost", extensions: [code: "COST_EXCEEDED"]]]])]
                }
                String root
                List<Map> rows
                if (op == "OmsOrderGrain") {
                    root = "orders"
                    rows = orders.findAll { matches(it, (String) vars.q) }.collect { selected(it, query) }
                } else if (op == "OmsExchangeOrderStatuses") {
                    // DAR-BE-181: the coded read's status read by id for EXC- orders outside the window
                    root = "orders"
                    rows = orders.findAll { matches(it, (String) vars.q) }.collect { [orderId: it.orderId, statusId: it.statusId] }
                } else if (op == "OmsExchangeAssocs") {
                    root = "orderItemAssocs"
                    rows = assocs.findAll { matches(it, (String) vars.q) }
                } else if (op == "OmsUnitOrderItems" || op == "OmsOrderItemQuantities") {
                    root = "orderItems"
                    rows = items.findAll { matches(it, (String) vars.q) }
                } else if (op == "OmsProductNames") {
                    root = "products"
                    rows = PRODUCTS.findAll { matches(it, (String) vars.q) }
                } else {
                    throw new IllegalStateException("unexpected query ${op}")
                }
                int after = vars.after ? (vars.after as String).substring(1) as int : 0
                List<Map> page = rows.drop(after).take(first)
                boolean more = after + first < rows.size()
                return [statusCode: 200, body: JsonOutput.toJson([data: [(root): [edges: page.collect { [node: it] },
                        pageInfo: [hasNextPage: more, endCursor: more ? "c${after + first}".toString() : null]]], errors: []])]
            }
        }

        /** The order as HotWax answers this document: selected top-level fields, payment rows cut at first: and their selected fields. */
        private static Map selected(Map order, String query) {
            Set<String> words = (query =~ /[A-Za-z_]+/).collect { it } as Set<String>
            Map out = new LinkedHashMap()
            order.each { k, v -> if (words.contains(k)) out.put(k, v) }
            def slots = query =~ /paymentPreferences\(first: (\d+)\) \{([^}]*)\}/
            if (slots.find() && out.containsKey("paymentPreferences")) {
                Set<String> rowFields = slots.group(2).trim().split(/\s+/) as Set<String>
                out.paymentPreferences = ((List<Map>) order.paymentPreferences).take(slots.group(1) as int)
                        .collect { Map row -> row.findAll { k, v -> rowFields.contains(k) } }
            }
            return out
        }

        private boolean matches(Map row, String q) {
            for (String term : q.split(" ")) {
                if (term == "orderTypeId:SALES_ORDER") { if (row.orderTypeId != "SALES_ORDER") return false; continue }
                if (term.startsWith("orderItemAssocTypeId:")) { if (!ignoreAssocType && row.orderItemAssocTypeId != term.substring(21)) return false; continue }
                def range = term =~ /^orderDate:(>=|<)(.+)$/
                if (range.find()) {
                    String d = row.orderDate as String
                    if (range.group(1) == ">=" ? d < range.group(2) : d >= range.group(2)) return false
                    continue
                }
                int colon = term.indexOf(':')
                List<String> ids = term.substring(colon + 1).split(",") as List<String>
                if (!ids.contains(row.get(term.substring(0, colon))?.toString()?.trim())) return false
            }
            return true
        }
    }

    static Map definitionRow() {
        File seed = ["data/HotWaxDataSourceDefinitionsSeedData.xml", "runtime/component/darpan-hotwax/data/HotWaxDataSourceDefinitionsSeedData.xml"]
                .collect { new File(it) }.find { it.exists() }
        def doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(seed)
        def rows = doc.getElementsByTagName("darpan.datasource.DataSourceDefinition")
        def row = (0..<rows.length).collect { rows.item(it) as org.w3c.dom.Element }.find { it.getAttribute("dataSourceDefinitionId") == "OMS_ORDERS_GQL_V1" }
        return [protocol: row.getAttribute("protocol"), statusId: row.getAttribute("statusId"),
                json: row.getElementsByTagName("definitionJson").item(0).textContent]
    }

    static Map definition() {
        Map row = definitionRow()
        return DataSourceDefinitionSupport.parse(row.protocol as String, row.json as String, CONNECTION_FIELDS)
    }

    /**
     * The coded path: extract#HotWaxOmsGqlOrders's own call (extractOmsGqlOrders.groovy), on the scripted server, then the
     * Keep a run puts on its file. DAR-BE-318 (plan 3b-2b): the coded read takes no filters; it is sent the fields its Keep
     * reads (keepRuleFields, joined to a projection as a run joins them) and writes exchange orders flagged, and Spark Keep
     * then sets aside the flagged exchanges (the OMS_GQL row's built-in line) and what the tenant's rules drop. That Keep is
     * stated here as front-end A states it (SourceFilterSupport, whose parity with Spark darpan's KeepColumnParityTests pins;
     * OmsOrdersKeepParityTests runs it in Spark), so the data-defined read, which still filters at its read (Ruling 3b2b-16),
     * is compared with what a coded run keeps.
     */
    static Map coded(Server server, List keep = null, Map fetchOptions = [:], List rawFilters = null) {
        File out = File.createTempFile("coded-orders-", ".json")
        try {
            List<Map<String, Object>> rules = SourceFilterSupport.parseRules(rawFilters)
            List<String> keepRuleFields = (rules.collect { it.fieldExpression as String } + [OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD]).unique()
            List sent = keep == null ? null : (keep + keepRuleFields).unique()
            Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, out, sent, null, keepRuleFields,
                    OmsExtractSupport.lookupExtractOptions(fetchOptions?.lookupKeys, null),
                    OmsGqlOrderPageSource.fetcher(new OmsGqlClient(CONFIG, server.sender()), fetchOptions))
            assertEquals([], result.errors, "coded extract errors")
            Map file = (Map) new JsonSlurper().parse(out)
            List<Map> records = ((List<Map>) file.records).findAll { it.get(OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD) != "Y" }
                    .collect { Map r -> r.findAll { k, v -> k != OmsExtractSupport.IS_EXCHANGE_ORDER_FIELD } }
            Map applied = SourceFilterSupport.applyToRecords(records, rules)
            darpan.reconciliation.conclusion.ExcludedRecordsSidecar.discard((Map) applied.excludedCollector)
            Set<String> dropped = keep == null ? [] as Set<String> : (keepRuleFields - keep) as Set<String>
            Map metadata = (Map) file.metadata
            if (applied.configuredExclusions != null) ((Map) metadata.filters).configuredExclusions = applied.configuredExclusions
            return [records : ((List<Map>) applied.records).collect { Map r -> r.findAll { k, v -> !dropped.contains(k) } },
                    metadata: metadata,
                    manifest: new JsonSlurper().parseText(JsonOutput.toJson(result.exchangeManifest ?: [])),
                    truncated: result.exchangeManifestTruncated == true]
        } finally {
            out.delete()
        }
    }

    /** The data path: the definition through the generic transport and runner. */
    static Map data(Server server, Map request, List rawFilters = null) {
        List<Map> records = []
        Map d = definition()
        Map r = new DataSourceRunner(d, new GraphQlTransport(d, CONFIG, server.sender()))
                .run(request + [filters: SourceFilterSupport.parseRules(rawFilters)]) { List<Map> batch -> records.addAll(batch) }
        Map manifest = ((List<Map>) r.sidecars).find { it.suffix == "exchange-manifest" } ?: [entries: [], truncated: false]
        return r + [records: new JsonSlurper().parseText(JsonOutput.toJson(records)),
                    manifest: new JsonSlurper().parseText(JsonOutput.toJson(manifest.entries)), truncated: manifest.truncated]
    }

    static Map window(List keep = null) {
        return [mode: "window", from: millis(FROM), thru: millis(THRU), keep: keep]
    }

    static long millis(String iso) { return java.time.Instant.parse(iso).toEpochMilli() }

    /** Null and absent are one: see the class note. */
    static List<String> canonical(List records) {
        return records.collect { Map r -> JsonOutput.toJson(new TreeMap(r.findAll { k, v -> v != null })) }.sort()
    }

    private static void assertSame(Map c, Map d, String label) {
        assertEquals(canonical((List) c.records), canonical((List) d.records), "${label}: records")
        assertEquals(((Map) ((Map) c.metadata).filters).excludedExchangeOrderCount, d.counts.excludedExchangeOrderCount as int, "${label}: exchange count")
        assertEquals(canonical((List) c.manifest), canonical((List) d.manifest), "${label}: manifest")
        assertEquals(c.truncated, d.truncated, "${label}: manifest truncated")
    }

    // ---------------------------------------------------------------- the plan

    private static List<String> tokens(String document) {
        return document.split(/[\s{}]+/).findAll { it }.sort()
    }

    @Test
    void forEveryFieldSetTheDefinitionAsksTheCodedFieldsAtTheCodedPageSize() {
        Map row = definitionRow()
        assertEquals("GRAPHQL", row.protocol)
        assertEquals("DRAFT", row.statusId)
        Map d = definition()
        Map orders = ((List<Map>) d.steps)[0]
        Map pageSize = (Map) ((Map) orders.paging).pageSize
        List<List<String>> fieldSets = [
                [], ["orderId"], BASE, BASE + ["paymentRefNums"], BASE + ["paymentRefNums", "paymentMethodTypeIds"],
                BASE + ["paymentPreferences"], BASE + ["paymentPreferences", "paymentRefNums"], ["paymentRefNums"],
                BASE + ["notes", "statuses", "identifications", "productStoreId", "salesChannelEnumId", "statusFlowId",
                        "orderItemCount", "lastUpdatedTxStamp", "isCompleted", "hasPaymentPreference"],
                BASE + ["orderItems"], ["itemQuantity"], BASE + ["orderItems", "itemQuantity"],
        ]
        fieldSets.each { List<String> wanted ->
            Map plan = OmsGqlQueries.orderGrainPagePlan(wanted as Set<String>)
            List<Map> on = ((List<Map>) orders.selections).findAll { RecordConditions.matches([wanted: wanted], it.when) }
            String document = DataSourceDefinitionSupport.fillSlots((String) orders.document, on)
            // .unique(): a by-id read's flag selection (itemQuantity, orderItems) asks orderId again, which GraphQL merges.
            assertEquals(tokens((String) plan.document).unique(), tokens(document).unique(), "fields asked for ${wanted}")
            double cost = (pageSize.costPerRecord as double) + ((on.collect { (it.cost ?: 0) as double }.sum() ?: 0d) as double)
            int size = Math.min(pageSize.max as int, Math.max(1, (int) Math.floor((pageSize.budget as double) / cost)))
            assertEquals(plan.pageSize, size, "page size for ${wanted}")
        }
        Map assocs = ((List<Map>) d.steps).find { it.id == "assocs" }
        assertEquals(OmsGqlQueries.exchangeAssocsDocument(), assocs.document)
        assertEquals(OmsGqlQueries.ASSOC_PAGE_SIZE, ((Map) assocs.paging).pageSize)
        assertEquals(OmsGqlQueries.ASSOC_RESERVATION, assocs.reservation)
        // A rule may read exactly the fields the coded read lets one read, less those only the code derives so far.
        Set<String> offered = (OmsGqlQueries.HEADER_FIELDS + OmsGqlQueries.DERIVED_FIELDS + OmsGqlQueries.NESTED_FIELDS.keySet() +
                [OmsGqlQueries.RAW_PAYMENTS_FIELD]) as Set<String>
        offered.removeAll(CODED_ONLY_FIELDS.keySet())
        assertEquals(offered, (((List<Map>) d.steps).find { it.kind == "filter" }.fields as Set))
    }

    // ---------------------------------------------------------------- the records

    @Test
    void aTwoDayWindowWritesTheSameOrdersCountsAndManifest() {
        Map c = coded(new Server())
        Map d = data(new Server(), window())
        assertSame(c, d, "no projection")
        assertEquals(["O1", "O2", "O4", "O5", "O6", "O7"], ((List<Map>) d.records)*.orderId.sort())
        assertEquals(1, d.counts.excludedExchangeOrderCount)
        assertEquals([[omsOrderId: "O3", externalId: "SH3", orderName: "#3", toOrderId: "O9", grandTotal: 40.00,
                       orderDate: millis("2026-10-01T11:00:00Z"), statusId: "ORDER_COMPLETED"]], d.manifest)
    }

    @Test
    void theConnectorsKeepFieldsAndEachPaymentReadWriteTheSameOrders() {
        [BASE, BASE + ["paymentRefNums"], BASE + ["paymentRefNums", "paymentMethodTypeIds"], BASE + ["paymentPreferences"],
         BASE + ["paymentPreferences", "paymentRefNums"], ["orderId", "paymentRefNums"],
         BASE + ["notes", "statuses", "identifications", "productStoreId", "isCompleted", "hasPaymentPreference", "paymentPreferenceSlotsFull"]]
                .each { List<String> keep -> assertSame(coded(new Server(), keep), data(new Server(), window(keep)), "keep ${keep}") }

        Map refs = data(new Server(), window(BASE + ["paymentRefNums"]))
        Map<String, Map> byId = ((List<Map>) refs.records).collectEntries { [(it.orderId): it] }
        assertEquals("t1", byId.O1.paymentRefNums)
        assertEquals(null, byId.O4.paymentRefNums, "five rows fill five slots: no list is claimed")
        assertEquals("t6", byId.O5.paymentRefNums, "two rows do not fill five slots")
        // S99-025: keeping shipGroups keeps shipGroupsFull (O1 has one ship group: false). DAR-BE-453: and the sales channel.
        assertEquals((BASE + ["paymentRefNums", "shipGroupsFull", "salesChannelEnumId"]) as Set, byId.O1.keySet())
        assertTrue(!byId.O4.containsKey("paymentRefNums"), "a list the slots cut short is not written")
        Map raw = data(new Server(), window(["orderId", "paymentPreferences"]))
        assertFalse(((List<Map>) raw.records).isEmpty(), "the raw-rows read wrote orders")
        assertTrue(((List<Map>) raw.records).every { it.containsKey("paymentPreferenceSlotsFull") }, "kept with the raw rows")
    }

    /**
     * S99-025 (OC224): a nested list that fills its first: N carries <list>Full true on both paths, a shorter one false, an
     * empty one no flag; asking for a flag alone reads its list, and keeping a list keeps its flag.
     */
    @Test
    void aNestedListThatFillsItsFirstNIsFlaggedTheSameOnBothPaths() {
        List<String> flags = ["identificationsFull", "shipGroupsFull", "notesFull", "statusesFull"]
        [BASE + ["notes", "statuses", "identifications"], ["orderId"] + flags, ["orderId", "notesFull"]].each { List<String> keep ->
            assertSame(coded(new Server(), keep), data(new Server(), window(keep)), "keep ${keep}")
        }
        Map<String, Map> byId = ((List<Map>) data(new Server(), window(BASE + ["notes", "statuses", "identifications"])).records)
                .collectEntries { [(it.orderId): it] }
        assertEquals([true, true, true, true], flags.collect { byId.O4.get(it) }, "O4 fills every list")
        assertEquals([false, false, false, false], flags.collect { byId.O1.get(it) }, "O1's lists hold one row each")
        assertEquals(["shipGroupsFull"], flags.findAll { byId.O2.containsKey(it) }, "O2's empty lists carry no flag")
    }

    /**
     * DAR-BE-368 (S40d): withOrderItems, an audit finding's order lines. Each order's items in item order with their
     * Shopify line id, SKU, quantity and status, an order with none has an empty list, and a read that does not ask for
     * them reads no item.
     */
    @Test
    void orderItemsWriteTheSameLinesWithTheirSkus() {
        List<String> keep = BASE + ["orderItems"]
        Server dataServer = new Server()
        Map d = data(dataServer, window(keep))
        assertSame(coded(new Server(), keep), d, "keep orderItems")
        assertTrue(dataServer.calls.findAll { it.op == "OmsProductNames" }.every { (it.query as String).contains("productTypeId") },
                "DAR-BE-454: the one products read asks the type")
        Map<String, Map> byId = ((List<Map>) d.records).collectEntries { [(it.orderId): it] }
        assertEquals([[orderItemSeqId: "00001", externalId: "L11", productId: "P_SKU_A", sku: "SKU-A", productTypeId: "FINISHED_GOOD", quantity: 1, statusId: "ITEM_COMPLETED"],
                      [orderItemSeqId: "00002", externalId: "L12", productId: "P_SKU_B", sku: "SKU-B", productTypeId: null, quantity: 2, statusId: "ITEM_APPROVED"]],
                byId.O1.orderItems)
        assertEquals([[orderItemSeqId: "00001", externalId: null, productId: "P_NONAME", sku: null, productTypeId: "DIGITAL_GOOD", quantity: 3, statusId: "ITEM_CREATED"]],
                byId.O5.orderItems, "DAR-BE-454: a nameless product's type still reaches its line")
        assertEquals([], byId.O2.orderItems, "an order with no item has an empty list")
        Server lean = new Server()
        Map without = data(lean, window(BASE))
        assertTrue(((List<Map>) without.records).every { !it.containsKey("orderItems") }, "not asked, not written")
        assertTrue(lean.calls.every { it.op != "OmsUnitOrderItems" && it.op != "OmsProductNames" }, "not asked, not read")
    }

    /**
     * DAR-BE-251 + DAR-BE-300 (S40d): itemQuantity, the order's units, plus those of the EXC- orders exchanging its lines
     * (Shopify keeps an exchange line on the original order). HotWax writes one EXCHANGE assoc a line, so an EXC- order
     * counts once, not once a line; quantity may come as text. No item read when nothing asks for it.
     */
    @Test
    void itemQuantityCountsTheOrdersUnitsAndItsExchangeOrdersOnce() {
        List<String> keep = BASE + ["itemQuantity"]
        Map d = data(new Server(), window(keep))
        assertSame(coded(new Server(), keep), d, "keep itemQuantity")
        Map<String, Map> byId = ((List<Map>) d.records).collectEntries { [(it.orderId): it] }
        assertEquals("6", byId.O1.itemQuantity, "O1's 3 units and EXC9's 3, once")
        assertEquals("3", byId.O5.itemQuantity)
        assertEquals("0", byId.O2.itemQuantity, "no item is 0")
        Server lean = new Server()
        data(lean, window(BASE))
        assertTrue(lean.calls.every { it.op != "OmsOrderItemQuantities" && !(it.q as String)?.startsWith("toOrderId:") }, "not asked, not read")
    }

    @Test
    void readByOrderIdOrShopifyIdWritesTheSameOrders() {
        Map c = coded(new Server(), BASE, [lookupKeys: ["O1", "O3", "O5"], lookupKeyField: "orderId"])
        Map d = data(new Server(), [mode: "ids", keys: ["O1", "O3", "O5"], keyField: "orderId", keep: BASE])
        assertFalse(((List) d.records).isEmpty(), "the read by orderId wrote orders (two empty reads would compare equal)")
        assertSame(c, d, "by orderId")
        Map c2 = coded(new Server(), BASE, [lookupKeys: ["SH4", "SHR1"], lookupKeyField: "externalId"])
        Map d2 = data(new Server(), [mode: "ids", keys: ["SH4", "SHR1"], keyField: "externalId", keep: BASE])
        assertSame(c2, d2, "by externalId")
        assertEquals(["O4"], ((List<Map>) d2.records)*.orderId, "a return order is not a sales order")
    }

    /** DAR-BE-308 T4. A read by change asks the coded read's search word for word and writes the same orders. */
    @Test
    void aReadByChangeAsksTheCodedSearchAndWritesTheSameOrders() {
        List<String> changed = ["O1", "O3", "O7", "O404"]
        Server codedServer = new Server()
        Map c = coded(codedServer, BASE, [changedOrderIds: changed])
        Server s = new Server()
        Map d = data(s, [mode: "changed", keys: changed, from: millis(FROM), thru: millis(THRU), keep: BASE])
        // O3 is an exchange's original: left out on both paths and listed in the manifest (assertSame compares it)
        assertEquals(["O1", "O7"], ((List<Map>) d.records)*.orderId.sort())
        assertEquals(["O3"], ((List<Map>) d.manifest)*.omsOrderId)
        assertSame(c, d, "by change")
        String expected = "${OmsGqlQueries.keysFilter("orderId", changed)} ${OmsGqlQueries.placedInFilter(FROM, THRU)}".toString()
        assertEquals([expected], s.calls.findAll { it.op == "OmsOrderGrain" }*.q)
        assertEquals(codedServer.calls.findAll { it.op == "OmsOrderGrain" }*.q, s.calls.findAll { it.op == "OmsOrderGrain" }*.q)
    }

    @Test
    void exclusionRulesAskTheirFieldsAndKeepAndCountTheSameOrders() {
        List raw = [[fieldExpression: "productStoreId", operator: "EXCLUDE_IN", filterValues: "STORE_B", sequenceNum: 1],
                    [fieldExpression: "isCompleted", operator: "EXCLUDE_IN", filterValues: "Y", sequenceNum: 2],
                    [fieldExpression: "paymentMethodTypeIds", operator: "EXCLUDE_IN", filterValues: "CREDIT_CARD", sequenceNum: 3]]
        Map c = coded(new Server(), BASE, [:], raw)
        Map d = data(new Server(), window(BASE), raw)
        assertSame(c, d, "rules")
        List<Map> configured = (List<Map>) ((Map) ((Map) c.metadata).filters).configuredExclusions
        configured.each { Map rule ->
            // darpan 29b8dda3 (S99-062): the runner's result carries one rejection tally, keyed by the rule's sequenceNum as text
            String seq = String.valueOf(rule.sequenceNum)
            assertEquals(rule.excludedCount, (d.rejections.excludedCounts().get(seq) ?: 0), "excluded by rule ${seq}")
            assertEquals(rule.fieldAbsentCount, (d.rejections.fieldAbsentCounts().get(seq) ?: 0), "field absent for rule ${seq}")
        }
        assertTrue(configured.sum { it.excludedCount } >= 3, "the rules must exclude something: ${configured}")
    }

    @Test
    void aNonExchangeAssociationNeverLeavesAnOrderOutEvenWhenTheServerIgnoresTheType() {
        Map c = coded(new Server(ignoreAssocType: true))
        Map d = data(new Server(ignoreAssocType: true), window())
        assertSame(c, d, "server ignores the type term")
        assertTrue(((List<Map>) d.records).any { it.orderId == "O6" })
        assertEquals(1, d.counts.ignoredNonExchangeAssocCount)
    }

    @Test
    void aFieldTheReadCannotCarryIsRefusedOnBothPaths() {
        // The coded read answers the refusal as an extract error; the data read throws, and the edge turns that into one.
        Map result = OmsExtractSupport.extractOrdersToFile(CONFIG, FROM, THRU, File.createTempFile("coded-refused-", ".json"),
                ["orderId", "colour"], null, null, null, OmsGqlOrderPageSource.fetcher(new OmsGqlClient(CONFIG, new Server().sender()), [:]))
        assertTrue(((List) result.errors).toString().contains("colour"), result.errors.toString())
        IllegalArgumentException e = assertThrows(IllegalArgumentException) { data(new Server(), window(["orderId", "colour"])) }
        assertTrue(e.message.contains("cannot keep [colour]"), e.message)
    }

    @Test
    void aCostRefusalHalvesThePageOnBothPathsAndTheOrdersStayTheSame() {
        Server ds = new Server(refuseCostAbove: 2)
        assertSame(coded(new Server(refuseCostAbove: 2), BASE), data(ds, window(BASE)), "cost refused")
        assertTrue(ds.calls.any { it.op == "OmsOrderGrain" && (it.first as int) <= 2 })
    }
}
