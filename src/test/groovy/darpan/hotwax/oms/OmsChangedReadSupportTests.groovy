package darpan.hotwax.oms

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-455. New Era Caps' HotWax has no orderStatusTimeline root, so DAR-BE-356's changed read failed and every check of
 * the morning went PARTIAL. Before its read an audit asks the connection whether it can say what changed: only GraphQL's
 * "FieldUndefined orderStatusTimeline" means no, only an answer means yes, and every other failure stays a failure.
 * GraphQL is injected; nothing here opens a socket.
 */
class OmsChangedReadSupportTests {

    private static final Map CONFIG = [omsRestSourceConfigId: "TEST_CFG", baseUrl: "https://oms.example.com", isActive: "Y"]
    private static final long NOW = Instant.parse("2026-12-04T13:00:00Z").toEpochMilli()
    /** New Era Caps' answer, word for word (2026-12-04). */
    private static final String NEC_ERROR = "Validation error (FieldUndefined@[orderStatusTimeline]) : Field 'orderStatusTimeline' in type 'Query' is undefined"

    private List<Map> requests = []

    @AfterEach
    void reset() { OmsChangedReadSupport.resetForTests() }

    private OmsGqlClient client(Closure<Map> answer) {
        OmsGqlClient c = new OmsGqlClient(CONFIG + [maxPageAttempts: 1], { String url, Map headers, String body ->
            requests.add((Map) new JsonSlurper().parseText(body))
            return answer.call()
        })
        c.sleeper = { long ms -> }
        return c
    }

    private static Map body(Object payload, int status = 200) { [statusCode: status, body: JsonOutput.toJson(payload)] }

    private static Map timeline(List edges = []) {
        body([data: [orderStatusTimeline: [edges: edges, pageInfo: [hasNextPage: false, endCursor: null]]], errors: []])
    }

    @Test
    void anOlderHotWaxWithNoTimelineRootCannotSayWhatChanged() {
        Map answer = OmsChangedReadSupport.askTimeline(client { body([errors: [[message: NEC_ERROR,
                extensions: [classification: "ValidationError"]]]]) }, NOW)
        assertFalse(answer.canReadChanged as boolean)
        assertTrue((answer.reason as String).contains("cannot say what changed"), answer.reason as String)
    }

    @Test
    void anAnswerEvenAnEmptyOneMeansItCan() {
        assertTrue(OmsChangedReadSupport.askTimeline(client { timeline() }, NOW).canReadChanged as boolean)
        assertTrue(OmsChangedReadSupport.askTimeline(client { timeline([[node: [orderId: "M1", order: [orderDate: "2026-12-01T00:00:00Z"]]]]) },
                NOW).canReadChanged as boolean)
    }

    @Test
    void theQuestionIsOneRowFromTheLastMinute() {
        OmsChangedReadSupport.askTimeline(client { timeline() }, NOW)
        assertEquals(1, requests.size())
        Map vars = (Map) requests[0].variables
        assertEquals(1, vars.first)
        assertEquals("statusId:ITEM_COMPLETED lastUpdatedTxStamp:>=2026-12-04T12:59:00Z lastUpdatedTxStamp:<2026-12-04T13:00:00Z", vars.q)
        assertTrue((requests[0].query as String).contains("orderStatusTimeline("))
    }

    @Test
    void anyOtherFailureIsThrownNeverReadAsCanOrCannot() {
        // another validation error, a different undefined field, an auth refusal, cost, a server fault, a non-JSON answer,
        // and an answer with no connection: none is the root being undefined
        List<Closure<Map>> failures = [
                { body([errors: [[message: "Validation error (FieldUndefined@[orderStatusTimeline/order/shipGroups]) : Field 'shipGroups' in type 'OrderStatus' is undefined"]]]) },
                { body([errors: [[message: "Validation error (WrongType@[orderStatusTimeline]) : argument 'first' is wrong"]]]) },
                { body([errors: [[message: "Not authorized", extensions: [code: "UNAUTHENTICATED"]]]], 401) },
                { body([errors: [[message: "Query cost 1200 exceeds 1000", extensions: [code: "COST_EXCEEDED"]]]]) },
                { [statusCode: 500, body: "<html>oops</html>"] },
                { [statusCode: 504, body: "gateway timeout"] },
                { body([data: [orders: [edges: []]], errors: []]) },
        ]
        failures.eachWithIndex { Closure<Map> failure, int i ->
            assertThrows(OmsGqlException, { OmsChangedReadSupport.askTimeline(client(failure), NOW) } as org.junit.jupiter.api.function.Executable,
                    "failure ${i} must be thrown")
        }
    }

    @Test
    void theServiceAnswerCarriesTheLookbackAndFailsClosed() {
        OmsChangedReadSupport.setClientFactory { Map cfg -> client { body([errors: [[message: NEC_ERROR]]]) } }
        Map cannot = OmsChangedReadSupport.check(CONFIG + [changedReadLookbackDays: 10], NOW)
        assertEquals([true, false, 10], [cannot.ok, cannot.canReadChanged, cannot.lookbackDays])

        OmsChangedReadSupport.setClientFactory { Map cfg -> client { timeline() } }
        Map can = OmsChangedReadSupport.check(CONFIG, NOW)
        assertEquals([true, true, 7], [can.ok, can.canReadChanged, can.lookbackDays], "no look-back stored reads as 7")

        OmsChangedReadSupport.setClientFactory { Map cfg -> client { [statusCode: 504, body: "gateway timeout"] } }
        Map failed = OmsChangedReadSupport.check(CONFIG, NOW)
        assertFalse(failed.ok as boolean)
        assertNull(failed.canReadChanged, "an outage answers neither can nor cannot")
        assertTrue((failed.errors[0] as String).contains("[TRANSIENT]"), failed.errors[0] as String)

        OmsChangedReadSupport.setClientFactory { Map cfg -> throw new IllegalStateException("no socket") }
        assertFalse(OmsChangedReadSupport.check(CONFIG, NOW).ok as boolean)
        assertFalse(OmsChangedReadSupport.check(null, NOW).ok as boolean)
    }

    @Test
    void aBlankZeroNegativeOrUnreadableLookbackIsSevenDays() {
        // prod's New Era Caps row predates the field: it reads null, never the column default
        assertEquals(7, OmsChangedReadSupport.lookbackDays(null))
        assertEquals(7, OmsChangedReadSupport.lookbackDays(""))
        assertEquals(7, OmsChangedReadSupport.lookbackDays(0))
        assertEquals(7, OmsChangedReadSupport.lookbackDays(-3))
        assertEquals(7, OmsChangedReadSupport.lookbackDays("a week"))
        assertEquals(1, OmsChangedReadSupport.lookbackDays(1))
        assertEquals(14, OmsChangedReadSupport.lookbackDays("14"))
        assertEquals(10, OmsChangedReadSupport.lookbackDays(10L))
    }

    @Test
    void aSafeConfigMapShowsTheEffectiveLookback() {
        assertEquals(7, OmsExtractSupport.safeConfigMap(CONFIG).changedReadLookbackDays)
        assertEquals(12, OmsExtractSupport.safeConfigMap(CONFIG + [changedReadLookbackDays: 12]).changedReadLookbackDays)
    }

    /**
     * Product owner: with no changed read, a window's read is ~8 days of orders WITH their lines (New Era Caps' sources
     * read orderItems), and every HotWax page of it must stay under the 1000 one-query cap from the first page.
     */
    @Test
    void anOrdersReadWithItsLinesStaysUnderTheOneQueryCapOnEveryPage() {
        Set<String> withLines = ["orderId", "orderName", "externalId", "grandTotal", "orderDate", "statusId", "currencyUomId",
                                 "productStoreId", "hasPaymentPreference", "paymentMethodTypeIds", "isCompleted", "isCancelled",
                                 OmsGqlQueries.ORDER_ITEMS_FIELD, OmsGqlQueries.ITEM_QUANTITY_FIELD] as Set
        Set<String> everything = withLines + (OmsGqlQueries.NESTED_FIELDS.keySet() + ["paymentRefNums", "paymentPreferences"] +
                OmsGqlQueries.HEADER_FIELDS)
        [withLines, everything].each { Set<String> asked ->
            Map plan = OmsGqlQueries.orderGrainPagePlan(asked)
            assertTrue(plan.orderItems as boolean && plan.itemQuantity as boolean)
            assertTrue((plan.estimatedCost as int) <= 1000, "orders page ${plan.pageSize} costs ${plan.estimatedCost}")
            assertTrue((plan.reservation as int) <= 1000 && (plan.reservation as int) >= (plan.estimatedCost as int),
                    "reservation ${plan.reservation} covers ${plan.estimatedCost}")
        }
        // The per-page reads by order id that orderItems and itemQuantity add: items (7 scalars), their products (SKU and
        // type), item quantities and exchange assocs, each a full page at the cap or under it.
        assertTrue(100 + OmsGqlQueries.ORDER_ITEMS_PAGE_SIZE * 7 <= OmsGqlQueries.UNIT_ITEMS_RESERVATION)
        [OmsGqlQueries.UNIT_ITEMS_RESERVATION, OmsGqlQueries.PRODUCT_NAMES_RESERVATION, OmsGqlQueries.ORDER_ITEMS_RESERVATION,
         OmsGqlQueries.ASSOC_RESERVATION].each { assertTrue(it <= 1000, "${it}") }
    }
}
