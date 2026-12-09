package darpan.hotwax.oms

import darpan.datasource.DataSourceDefinitionSupport
import darpan.datasource.DataSourceRunner
import darpan.datasource.DataDefinedExtract
import darpan.datasource.GraphQlTransport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.xml.XmlSlurper
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-154. Every HotWax sales shipment still SHIPMENT_PACKED, read as data (OMS_PACKED_SHIPMENTS_GQL_V1) with NO
 * window: a one-sided check must read them all, or a shipment packed in August and never shipped is never seen (Gorjana,
 * 2026-10-28: 17 shipments, retried daily since Oct 17, none in the audit). Each shipment carries its order (name, date,
 * status: GraphQL gives a shipment no status history, so the order's date is its age) and three flags read from its
 * order's items, one per named cause on the web: a completed digital line (the FLAT DONATION that cannot ship), a completed
 * physical line, a cancelled line. A re-check by shipment id reads the shipment whatever its status and drops one that
 * shipped since, so its finding closes on a key that was examined.
 */
class OmsGqlPackedShipmentsDataDefinitionTests {

    static final Map CONFIG = OmsGqlOrderItemsDataDefinitionTests.CONFIG
    static final List<String> CONNECTION_FIELDS = OmsGqlOrderItemsDataDefinitionTests.CONNECTION_FIELDS
    static final String ID = "OMS_PACKED_SHIPMENTS_GQL_V1"

    private static Map shipment(String id, String order, String status = "SHIPMENT_PACKED", String type = "SALES_SHIPMENT") {
        return [shipmentId: id, statusId: status, primaryOrderId: order, originFacilityId: "WH1",
                shipmentMethodTypeId: "STANDARD", shipmentTypeId: type]
    }

    private static Map order(String id, String status = "ORDER_APPROVED") {
        return [orderId: id, orderName: "#" + id, externalId: "SH" + id, statusId: status, orderDate: "2026-08-20T10:00:00Z"]
    }

    private static Map item(String order, String seq, String product, String status) {
        return [orderId: order, orderItemSeqId: seq, productId: product, statusId: status]
    }

    // S1: donation completed beside an approved physical line (Gorjana M296269). S2: a physical line already completed
    // (Gorjana 23379). S3: a cancelled line beside an approved one (M304655). S4: nothing named. S5: its order not returned.
    static final List<Map> PACKED = [shipment("S1", "O1"), shipment("S2", "O2"), shipment("S3", "O3"), shipment("S4", "O4"),
                                     shipment("S5", "O5")]
    static final Map<String, Map> BY_ID = PACKED.collectEntries { [(it.shipmentId): it] } + [
            S6: shipment("S6", "O4", "SHIPMENT_SHIPPED"), S7: shipment("S7", "O4", "SHIPMENT_PACKED", "TRANSFER")]
    static final List<Map> ORDERS = [order("O1"), order("O2", "ORDER_COMPLETED"), order("O3"), order("O4")]
    static final List<Map> ITEMS = [
            item("O1", "00101", "DONATION", "ITEM_COMPLETED"), item("O1", "00102", "RING", "ITEM_APPROVED"),
            item("O2", "00101", "RING", "ITEM_COMPLETED"),
            item("O3", "00101", "RING", "ITEM_APPROVED"), item("O3", "00102", "NECKLACE", "ITEM_CANCELLED"),
            item("O4", "00101", "NECKLACE", "ITEM_APPROVED")]
    static final List<Map> PRODUCTS = [[productId: "DONATION", productTypeId: "DIGITAL_GOOD"],
                                       [productId: "RING", productTypeId: "FINISHED_GOOD"],
                                       [productId: "NECKLACE", productTypeId: "FINISHED_GOOD"]]

    static class Server {
        final List<Map> calls = Collections.synchronizedList(new ArrayList<Map>())

        Closure sender() {
            return { String url, Map headers, String body ->
                Map req = (Map) new JsonSlurper().parseText(body)
                Map vars = (Map) (req.variables ?: [:])
                String op = ((req.query as String) =~ /query\s+(\w+)/).with { it.find() ? it.group(1) : "?" }
                String q = vars.q as String
                calls << [op: op, q: q]
                String root
                List<Map> rows
                Closure<Set<String>> ids = { String key ->
                    java.util.regex.Matcher m = q =~ /${key}:([^ ]+)/
                    assertTrue(m.find(), "${op} asks by ${key}: ${q}")
                    return m.group(1).split(",") as Set<String>
                }
                switch (op) {
                    case "OmsPackedShipments":
                        root = "shipments"
                        if (q.startsWith("shipmentId:")) { Set<String> s = ids("shipmentId"); rows = s.collect { BY_ID[it] }.findAll { it } }
                        else {
                            // Live gorjana 2026-12-09: shipments(query:) refuses shipmentTypeId (FIELD_NOT_FILTERABLE; filterable:
                            // shipmentId, statusId, primaryOrderId, originFacilityId, shipmentMethodTypeId, estimatedShipDate), and
                            // statusId:SHIPMENT_PACKED also answers packed transfers (8 of 364), which the definition drops itself.
                            assertEquals("statusId:SHIPMENT_PACKED", q)
                            rows = PACKED + [shipment("S8", "O4", "SHIPMENT_PACKED", "OUT_TRANSFER")]
                        }
                        break
                    case "OmsPackedShipmentOrders": root = "orders"; Set<String> o = ids("orderId"); rows = ORDERS.findAll { o.contains(it.orderId) }; break
                    case "OmsPackedShipmentItems": root = "orderItems"; Set<String> i = ids("orderId"); rows = ITEMS.findAll { i.contains(it.orderId) }; break
                    case "OmsPackedShipmentProducts": root = "products"; Set<String> p = ids("productId"); rows = PRODUCTS.findAll { p.contains(it.productId) }; break
                    default: throw new IllegalStateException("unexpected query ${op}")
                }
                int first = (vars.first as Number).intValue()
                int after = vars.after ? (vars.after as String).substring(1) as int : 0
                List<Map> page = rows.drop(after).take(first)
                boolean more = after + first < rows.size()
                return [statusCode: 200, body: JsonOutput.toJson([data: [(root): [edges: page.collect { [node: it] },
                        pageInfo: [hasNextPage: more, endCursor: more ? "c${after + first}".toString() : null]]], errors: []])]
            }
        }
    }

    static File seed(String name) {
        return [new File("data/" + name), new File("runtime/component/darpan-hotwax/data/" + name)].find { it.exists() }
    }

    static Map definitionRow() {
        def row = new XmlSlurper().parse(seed("HotWaxDataSourceDefinitionsSeedData.xml")).'**'.find {
            it.name() == "darpan.datasource.DataSourceDefinition" && it.@dataSourceDefinitionId == ID
        }
        assertTrue(row != null && row.size() == 1, "${ID} is seeded")
        return [protocol: row.@protocol.toString(), statusId: row.@statusId.toString(), json: row.definitionJson.text()]
    }

    static Map definition() {
        Map row = definitionRow()
        return DataSourceDefinitionSupport.parse(row.protocol as String, row.json as String, CONNECTION_FIELDS)
    }

    static Map read(Server server, Map request) {
        List<Map> records = []
        Map d = definition()
        Map r = new DataSourceRunner(d, new GraphQlTransport(d, CONFIG, server.sender())).run(request) { List<Map> b -> records.addAll(b) }
        return r + [records: new JsonSlurper().parseText(JsonOutput.toJson(records))]
    }

    @Test
    void theDefinitionIsActiveAndReadsEveryPackedShipmentWithNoWindow() {
        assertEquals("ACTIVE", definitionRow().statusId)
        Map d = definition()
        Map bind = (Map) ((Map) ((List) d.steps)[0]).bind
        assertNull(bind.window, "a one-sided check reads every packed shipment, never a window")
        assertEquals("all", DataDefinedExtract.modeFor(d, false, true), "a window run still reads them all")
        assertEquals("ids", DataDefinedExtract.modeFor(d, true, true), "a re-check reads its open findings by shipment id")
        assertEquals(true, ((Map) d.metadata).windowIgnored)
    }

    @Test
    void everyPackedSalesShipmentCarriesItsOrderAndItsNamedCauses() {
        Server server = new Server()
        Map r = read(server, [mode: "all"])
        assertEquals([], r.errors ?: [])
        Map<String, Map> by = ((List<Map>) r.records).collectEntries { [(it.shipmentId): it] }
        assertEquals(["S1", "S2", "S3", "S4", "S5"], by.keySet().sort())
        assertEquals(["#O1", "SHO1", "ORDER_APPROVED", "2026-08-20T10:00:00Z"],
                [by.S1.orderName, by.S1.orderExternalId, by.S1.orderStatusId, by.S1.orderDate])
        assertEquals("ORDER_COMPLETED", by.S2.orderStatusId)
        // One flag per named cause, Y/N, so a conclusion condition reads it with IN.
        Closure flags = { Map s -> [s.digitalLineCompleted, s.physicalLineCompleted, s.cancelledLine] }
        assertEquals(["Y", "N", "N"], flags(by.S1), "the completed donation; its approved ring is not a cause")
        assertEquals(["N", "Y", "N"], flags(by.S2))
        assertEquals(["N", "N", "Y"], flags(by.S3))
        assertEquals(["N", "N", "N"], flags(by.S4), "packed with nothing named: the fallback cause")
        assertEquals(["N", "N", "N"], flags(by.S5), "an order HotWax did not return names nothing")
        assertNull(by.S5.orderName)
        assertEquals("ITEM_APPROVED,ITEM_COMPLETED", by.S1.itemStatuses)
        // Each step asks once: the packed shipments, then their orders, items and products by id.
        assertEquals(["OmsPackedShipments", "OmsPackedShipmentOrders", "OmsPackedShipmentItems", "OmsPackedShipmentProducts"],
                server.calls*.op.unique())
    }

    @Test
    void aReCheckByIdDropsAShipmentThatShippedOrIsNotASale() {
        Server server = new Server()
        Map r = read(server, [mode: "ids", keys: ["S1", "S6", "S7"], keyField: "shipmentId"])
        assertEquals([], r.errors ?: [])
        assertEquals(["S1"], ((List<Map>) r.records)*.shipmentId, "S6 shipped since; S7 is a transfer")
        assertEquals("shipmentId:S1,S6,S7", server.calls.find { it.op == "OmsPackedShipments" }.q)
        assertEquals(1, ((Map) r.counts).shippedOrNotPackedCount as int)
        assertEquals(1, ((Map) r.counts).notSalesShipmentCount as int)
    }

    @Test
    void theEndpointIsHotWaxsOwnAndReadsWithTheDefinition() {
        def doc = new XmlSlurper().parse(seed("HotWaxPackedShipmentsSeedData.xml"))
        def connector = doc.'**'.find { it.name() == "darpan.reconciliation.SourceSystemConnector" && it.@systemEnumId == "OMS_PACKED_SHIPMENTS_GQL" }
        assertEquals(DataDefinedExtract.SERVICE_NAME, connector.@extractServiceName.toString())
        assertEquals(ID, connector.@dataSourceDefinitionId.toString())
        assertEquals("N", connector.@windowed.toString(), "an audit must never read it as recent-only")
        assertEquals("HOTWAX_OMS_GQL_PACKED_SHIPMENTS", connector.@expectedSourceConfigType.toString(), "its own type: never shadows OMS_GQL")
        assertEquals("darpan.hotwax.HotWaxOmsRestSourceConfig", connector.@configEntityName.toString())
        def enumRow = doc.'**'.find { it.name() == "moqui.basic.Enumeration" && it.@enumId == "OMS_PACKED_SHIPMENTS_GQL" }
        assertEquals("DarpanSystemSource", enumRow.@enumTypeId.toString())
        List<String> fields = doc.'**'.findAll { it.name() == "darpan.reconciliation.SourceSystemConnectorField" && it.@systemEnumId == "OMS_PACKED_SHIPMENTS_GQL" }
                .collect { it.@fieldPath.toString() }
        Map record = (Map) definition().record
        List<String> recordFields = (List<String>) (((List) record.fields) + ((List) (record.optionalFields ?: [])))
        assertEquals(recordFields.collect { "\$.records[*].${it}".toString() }.sort(), fields.sort(), "every record field is offered, nothing else")
        def primary = doc.'**'.findAll { it.name() == "darpan.reconciliation.SourceSystemConnectorField" && it.@isPrimaryIdCandidate == "Y" }
        assertEquals(['$.records[*].shipmentId'], primary.collect { it.@fieldPath.toString() })
    }
}
