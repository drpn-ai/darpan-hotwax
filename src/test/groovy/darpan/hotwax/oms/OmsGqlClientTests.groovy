package darpan.hotwax.oms

import darpan.peak.PeakReadPolicy
import darpan.peak.ReadLimits
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-064 / DAR-BE-052. The sender is injected, so every case runs without a socket. */
class OmsGqlClientTests {

    @AfterEach
    void resetPeakPolicy() { PeakReadPolicy.resetForTests() }

    private static final Map CONFIG = [baseUrl: "https://gorjana-maarg.hotwax.io",
                                       authType: "BEARER", apiToken: "tok-123"]

    private static Map okBody(Map data, int available = 1000) {
        return [data: data,
                extensions: [cost: [actualQueryCost: 100,
                                    throttleStatus: [maximumAvailable: 1000, currentlyAvailable: available,
                                                     restoreRate: 50]]]]
    }

    private static final Map THROTTLED_BODY = [data: null,
            errors: [[message: "throttled", extensions: [code: "THROTTLED"]]],
            extensions: [cost: [throttleStatus: [currentlyAvailable: 0, restoreRate: 50, maximumAvailable: 1000]]]]

    /** Replays the queued bodies in order, recording every request. */
    private static Closure sender(List<Map> responses, List captured = null) {
        List<Map> queue = new ArrayList<>(responses)
        return { String url, Map headers, String body ->
            captured?.add([url: url, headers: headers, body: body])
            Map next = queue.size() > 1 ? queue.remove(0) : queue[0]
            return [statusCode: (next.statusCode ?: 200) as int, body: JsonOutput.toJson(next.body)]
        }
    }

    private static OmsGqlClient client(List<Map> responses, List captured = null, Map config = CONFIG) {
        OmsGqlClient c = new OmsGqlClient(config, sender(responses, captured))
        c.sleeper = { long ms -> }          // never really sleep in a test
        return c
    }

    @Test
    void aSuccessfulCallReturnsDataAndRecordsTheBucket() {
        OmsGqlClient c = client([[body: okBody([orders: [edges: []]], 880)]])
        Map result = c.execute("query { orders { edges { node { orderId } } } }", null, 400)
        assertEquals([edges: []], ((Map) result.data).orders)
        assertEquals(880, c.governor.getAvailable())
    }

    @Test
    void headersComeFromTheRestHeaderBuilderSoEveryAuthTypeWorks() {
        List captured = []
        client([[body: okBody([:])]], captured).execute("query { __typename }", null, 100)
        assertEquals("https://gorjana-maarg.hotwax.io/rest/s1/graphql", (captured[0] as Map).url)
        assertEquals("Bearer tok-123", ((Map) (captured[0] as Map).headers).get("Authorization"))

        List basic = []
        client([[body: okBody([:])]], basic, [baseUrl: "https://x.test", authType: "BASIC",
                                              username: "u", password: "p"]).execute("query { __typename }", null, 100)
        assertTrue(((Map) (basic[0] as Map).headers).get("Authorization").toString().startsWith("Basic "))
    }

    @Test
    void variablesTravelInTheBodyBesideTheQueryAndNotInsideIt() {
        List captured = []
        client([[body: okBody([:])]], captured)
                .execute('query Q($q: String) { orders(query: $q) { edges { node { orderId } } } }',
                         [q: "orderDate:<2026-09-01T00:00:00Z"], 100)
        Map sent = new JsonSlurper().parseText(((Map) captured[0]).body as String) as Map
        assertEquals("orderDate:<2026-09-01T00:00:00Z", ((Map) sent.variables).q)
        assertTrue(!((String) sent.query).contains("<"))
    }

    @Test
    void aThrottledResponseIsRetriedAfterARefillWaitAndThenSucceeds() {
        List captured = []
        List<Long> slept = []
        OmsGqlClient c = new OmsGqlClient(CONFIG, sender([[body: THROTTLED_BODY], [body: okBody([ok: true])]], captured))
        c.sleeper = { long ms -> slept << ms }
        Map result = c.execute("query { orders { edges { node { orderId } } } }", null, 400)
        assertEquals(true, ((Map) result.data).ok)
        assertEquals(2, captured.size())
        // DAR-OPS-029 S40b: the retry floor (1-2 s with jitter), then the governor's wait for the reported deficit:
        // 400 at 50/s from an empty bucket, plus the 500 ms margin.
        assertEquals(2, slept.size(), "${slept}")
        assertTrue(slept[0] >= OmsGqlClient.MIN_THROTTLE_BACKOFF_MILLIS && slept[0] < OmsGqlClient.MIN_THROTTLE_BACKOFF_MILLIS + 1000L, "${slept}")
        // The governor reads the real clock, so the ms between the answer and the retry refill a little (8,498 seen).
        assertTrue(slept[1] > 8_400L && slept[1] <= 8_500L, "${slept}")
    }

    @Test
    void aPersistentlyThrottledCallIsAHardErrorNeverAnEmptyResult() {
        List captured = []
        List<Long> slept = []
        OmsGqlClient c = client([[body: THROTTLED_BODY]], captured)
        c.sleeper = { long ms -> slept << ms }
        OmsGqlException thrown = assertThrows(OmsGqlException) {
            c.execute("query { orders { edges { node { orderId } } } }", null, 400)
        }
        assertEquals("THROTTLED", thrown.code)
        // DAR-BE-116: bounded by time waited, not by a count a busy shared bucket can exhaust in seconds.
        assertTrue(slept.sum() >= OmsGqlClient.MAX_THROTTLE_WAIT_MILLIS, "gave up after ${slept.sum()} ms")
        // DAR-BE-129: each wait is the reported deficit (400 at 50/s, plus the margin) or the short retry floor, never 1-2-4-8 s.
        assertTrue(slept.every { it <= 8_500L }, "${slept}")
    }

    /** DAR-BE-116 live: a 975-cost page lost to cheaper calls ten times running and failed its extract. */
    @Test
    void aCallThrottledManyTimesOnABusyBucketStillGetsThrough() {
        List captured = []
        List<Map> answers = (1..15).collect { [body: THROTTLED_BODY] } + [[body: okBody([ok: true])]]
        OmsGqlClient c = client(answers, captured)
        // A small reservation, so the governor's own refill wait (THROTTLED_BODY reports 50/s) stays small and
        // this pins the retry count, not the time budget.
        Map result = c.execute("query { orders { edges { node { orderId } } } }", null, 50)
        assertEquals(true, ((Map) result.data).ok)
        assertEquals(16, captured.size())
    }

    @Test
    void aGraphqlErrorListIsRaisedWithItsCode() {
        Map failed = [data: null, errors: [[message: "query cost 1075 exceeds max 1000",
                                            extensions: [code: "COST_EXCEEDED"]]]]
        OmsGqlException thrown = assertThrows(OmsGqlException) {
            client([[body: failed]]).execute("query { orders }", null, 400)
        }
        assertEquals("COST_EXCEEDED", thrown.code)
    }

    @Test
    void aMoquiRestErrorIsAStringNotAListAndMustNotBecomeOneErrorPerCharacter() {
        Map restRejection = [errorCode: 400, errors: "HTML not allowed including less-than (<), greater-than (>)"]
        OmsGqlException thrown = assertThrows(OmsGqlException) {
            client([[statusCode: 400, body: restRejection]]).execute("query { orders }", null, 400)
        }
        assertTrue(thrown.message.contains("HTML not allowed"))
        assertEquals("REST_REJECTED", thrown.code)
    }

    /** DAR-OPS-029 S40b F9: an errors entry that is a bare string is still a GraphQL error with its text, not a cast error. */
    @Test
    void aGraphqlErrorThatIsABareStringIsStillAGraphqlError() {
        OmsGqlException thrown = assertThrows(OmsGqlException) {
            client([[body: [data: null, errors: ["Query cost too high"]]]]).execute("query { orders }", null, 400)
        }
        assertEquals("GRAPHQL_ERROR", thrown.code)
        assertEquals("Query cost too high", thrown.message)
    }

    /**
     * DAR-OPS-029 S40b: a non-JSON body on a status that is not retried is UNPARSEABLE, asked once. (This test answered 502,
     * which is retried, with no sleeper: it slept ~50 s for real and only passed through the TRANSIENT wrapper.)
     */
    @Test
    void aNonJsonBodyIsReportedRatherThanSwallowed() {
        List<Long> slept = []
        OmsGqlClient c = scripted([[statusCode: 200, raw: "<html>login</html>"]], slept)
        OmsGqlException thrown = assertThrows(OmsGqlException) { c.execute("query { orders }", null, 400) }
        assertEquals("UNPARSEABLE", thrown.code)
        assertTrue(thrown.message.contains("<html>login</html>"), thrown.message)
        assertEquals(1, c.callCount)
        assertEquals([], slept)
    }

    /** DAR-OPS-029 S40b: a 500 is a server fault, deliberately not retried (RETRYABLE_STATUS_CODES leaves it out). */
    @Test
    void aServerErrorIsNotRetried() {
        List<Long> slept = []
        OmsGqlClient json = scripted([[statusCode: 500, body: [data: null]]], slept)
        assertEquals("HTTP_500", assertThrows(OmsGqlException) { json.execute("query { orders }", null, 400) }.code)
        assertEquals(1, json.callCount)
        OmsGqlClient html = scripted([[statusCode: 500, raw: "<html>error</html>"]], slept)
        assertEquals("UNPARSEABLE", assertThrows(OmsGqlException) { html.execute("query { orders }", null, 400) }.code)
        assertEquals(1, html.callCount)
        assertEquals([], slept)
    }

    @Test
    void aSuccessfulResponseCarryingAnEmptyErrorsListIsNotAnError() {
        // Found by the live diff gate (2026-10-01): gorjana answers every successful query with
        // "errors": []. Reading any non-null `errors` as a REST rejection failed every page.
        Map body = okBody([orders: [edges: []]]) + [errors: []]
        Map result = client([[body: body]]).execute("query { orders { edges { node { orderId } } } }", null, 400)
        assertEquals([edges: []], ((Map) result.data).orders)
    }

    // ---- DAR-BE-142, GraphQL path (2026-10-28): the REST read's transient retry never reached this client, so one slow
    // HotWax page (live: HttpTimeoutException after 12,500 rows of R1's October) failed a whole month's read.

    /** A sender that answers each call from `steps`: a Map is a response, a Throwable is thrown. */
    private static OmsGqlClient scripted(List steps, List<Long> slept, Map config = CONFIG) {
        List queue = new ArrayList(steps)
        OmsGqlClient c = new OmsGqlClient(config, { String url, Map headers, String body ->
            Object next = queue.size() > 1 ? queue.remove(0) : queue[0]
            if (next instanceof Throwable) throw (Throwable) next
            Map r = (Map) next
            return [statusCode: (r.statusCode ?: 200) as int, body: r.raw != null ? r.raw : JsonOutput.toJson(r.body)]
        })
        c.sleeper = { long ms -> slept.add(ms) }
        return c
    }

    @Test
    void aTimedOutPageIsAskedAgainAndTheReadGoesOn() {
        List<Long> slept = []
        OmsGqlClient c = scripted([new java.net.http.HttpTimeoutException("request timed out"), [body: okBody([orders: [edges: []]])]], slept)
        Map result = c.execute("query { orders { edges { node { orderId } } } }", null, 400)
        assertEquals([edges: []], ((Map) result.data).orders)
        assertEquals(2, c.callCount)
        assertTrue(slept.contains((long) OmsGqlClient.DEFAULT_PAGE_RETRY_BACKOFF_MILLIS), "backs off like the REST read: ${slept}")
    }

    @Test
    void aGatewayErrorWithNoJsonBodyIsTransientToo() {
        List<Long> slept = []
        OmsGqlClient c = scripted([[statusCode: 502, raw: "<html>Bad Gateway</html>"], [statusCode: 504, raw: ""],
                                   [body: okBody([orders: [edges: []]])]], slept)
        assertEquals([edges: []], ((Map) c.execute("query { orders { edges { node { orderId } } } }", null, 400).data).orders)
        assertEquals(3, c.callCount)
    }

    // DRP-199: HotWax now and then answers an unchanged query with this 400 and the same query asked again succeeds
    // (prod, 9 in 20 days: Malbon RS_100714 2026-12-04 call #1; one read's call #144 after 143 good ones).
    private static final Map MISSING_ENTITY_DEFINITION = [statusCode: 400,
            body: [errorCode: 400, errors: "No definition found for entity-name [co.hotwax.shipment.OrderPicklist]\n"]]

    @Test
    void aMissingEntityDefinitionAnswerIsAskedAgainAndTheReadGoesOn() {
        List<Long> slept = []
        OmsGqlClient c = scripted([MISSING_ENTITY_DEFINITION, [body: okBody([orders: [edges: []]])]], slept)
        assertEquals([edges: []], ((Map) c.execute("query { orders { edges { node { orderId } } } }", null, 400).data).orders)
        assertEquals(2, c.callCount)
        assertTrue(slept.contains((long) OmsGqlClient.DEFAULT_PAGE_RETRY_BACKOFF_MILLIS), "backs off before asking again: ${slept}")
    }

    @Test
    void aMissingEntityDefinitionAnswerThatKeepsComingFailsClosedAfterItsAttempts() {
        List<Long> slept = []
        OmsGqlClient c = scripted([MISSING_ENTITY_DEFINITION], slept, CONFIG + [maxPageAttempts: 3, retryBackoffMillis: 10])
        OmsGqlException e = assertThrows(OmsGqlException) { c.execute("query { orders { edges { node { orderId } } } }", null, 400) }
        assertEquals("TRANSIENT", e.code)
        assertTrue(e.message.contains("No definition found for entity-name"), e.message)
        assertEquals(3, c.callCount)
    }

    @Test
    void aPageThatKeepsFailingFailsClosedAfterItsAttempts() {
        List<Long> slept = []
        OmsGqlClient c = scripted([new java.net.http.HttpTimeoutException("request timed out")], slept, CONFIG + [maxPageAttempts: 3, retryBackoffMillis: 10])
        OmsGqlException e = assertThrows(OmsGqlException) { c.execute("query { orders { edges { node { orderId } } } }", null, 400) }
        assertEquals("TRANSIENT", e.code)
        assertTrue(e.message.contains("3 attempts"), e.message)
        assertEquals(3, c.callCount)
        assertEquals([10L, 20L], slept.findAll { it > 0 })
    }

    @Test
    void aGraphqlErrorIsNotRetried() {
        List<Long> slept = []
        OmsGqlClient c = scripted([[body: [data: null, errors: [[message: "bad field", extensions: [code: "FIELD_UNDEFINED"]]]]]], slept)
        OmsGqlException e = assertThrows(OmsGqlException) { c.execute("query { orders { edges { node { nope } } } }", null, 400) }
        assertEquals("FIELD_UNDEFINED", e.code)
        assertEquals(1, c.callCount)
    }

    /** Final review B3: an endless body, counting what was read from it. */
    private static class EndlessStream extends InputStream {
        long served = 0
        boolean closed = false
        @Override int read() { served++; return 'x' as char }
        @Override int read(byte[] b, int off, int len) { Arrays.fill(b, off, off + len, (byte) 120); served += len; return len }
        @Override void close() { closed = true }
    }

    @Test
    void "final review B3: a bounded read stops just past the cap instead of holding the whole answer"() {
        EndlessStream body = new EndlessStream()
        long cap = 5L * 1024 * 1024
        def e = assertThrows(OmsGqlClient.BodyTooLargeException) { OmsGqlClient.readBounded(body, cap) }
        assertTrue(body.served <= cap + 64 * 1024, "read ${body.served} bytes for a ${cap}-byte cap")
        assertTrue(body.closed, "the stream is closed so the connection stops")
        assertEquals(cap, e.maxBytes)
    }

    @Test
    void "final review B3: a bounded read under the cap returns the text"() {
        String text = '{"data":{"orders":{"edges":[]}},"errors":[]}'
        assertEquals(text, OmsGqlClient.readBounded(new ByteArrayInputStream(text.getBytes("UTF-8")), 1024))
        assertThrows(OmsGqlClient.BodyTooLargeException) {
            OmsGqlClient.readBounded(new ByteArrayInputStream(new byte[1025]), 1024)
        }
    }

    // ---- DAR-BE-262 follow-up: the real sender goes through darpan's guarded OutboundHttpClient ----

    @Test
    void "DAR-BE-262: an OMS host that resolves to an internal address at the connect gets no socket and fails as transient"() {
        ServerSocket server = new ServerSocket(0, 5, InetAddress.getByAddress([127, 0, 0, 1] as byte[]))
        server.setSoTimeout(200)
        java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger()
        boolean stop = false
        Thread acceptor = Thread.start {
            while (!stop) {
                try { Socket sock = server.accept(); accepted.incrementAndGet(); sock.close() } catch (SocketTimeoutException ignored) { } catch (IOException ignored) { break }
            }
        }
        // Public when OutboundHttpPolicy.validate looks (here: no DNS answer, which validate allows), loopback at the connect.
        def rebinding = { String host -> [InetAddress.getByAddress(host, [127, 0, 0, 1] as byte[])] as InetAddress[] } as java.util.function.Function<String, InetAddress[]>
        org.eclipse.jetty.client.HttpClient guarded = darpan.facade.common.OutboundHttpClient.newClient(
                new darpan.facade.common.OutboundHttpClient.VettedAddressResolver(rebinding))
        try {
            Map config = CONFIG + [baseUrl: "https://self-hosted-oms.invalid:${server.localPort}".toString(), maxPageAttempts: 2, retryBackoffMillis: 0]
            OmsGqlClient c = new OmsGqlClient(config, OmsGqlClient.httpSender(config, 0L, guarded))
            c.sleeper = { long ms -> }
            OmsGqlException e = assertThrows(OmsGqlException) { c.execute("query Probe { orders { edges { node { orderId } } } }", null, 10) }
            assertEquals("TRANSIENT", e.code)
            assertEquals(2, c.callCount)

            Closure bounded = OmsGqlClient.httpSender(config, 1024L, guarded)
            assertThrows(IOException) { bounded.call(c.url, [:], "{}") }
            Thread.sleep(300)
            assertEquals(0, accepted.get(), "no connection reached the loopback server")
        } finally {
            stop = true
            guarded.stop()
            server.close()
            acceptor.join(2000)
        }
    }

    @Test
    void "DAR-BE-262: a URL the policy refuses outright still fails before any request"() {
        Closure sender = OmsGqlClient.httpSender([baseUrl: "http://oms.example.com"], 0L)
        def e = assertThrows(IllegalStateException) { sender.call("http://oms.example.com/rest/s1/graphql", [:], "{}") }
        assertTrue(e.message.contains("https"), e.message)
        def metadata = assertThrows(IllegalStateException) { sender.call("https://169.254.169.254/rest/s1/graphql", [:], "{}") }
        assertTrue(metadata.message.contains("blocked by outbound policy"), metadata.message)
    }

    // ---- DAR-BE-328: a tenant in a peak period with a HotWax share spends at most that share of the bucket's refill.

    /** Three reads of 250 on a bucket that always reports 1000 of 1000 at 50/s; returns what happened, in order. */
    private static List<String> threeReadsFor(String tenant, List<String> askedFor) {
        PeakReadPolicy.limitsLoader = { def ec, String t ->
            askedFor << t
            return t == "TENANT_A" ? new ReadLimits(25, false) : ReadLimits.NONE
        }
        List<String> events = []
        Closure answer = sender([[body: okBody([ok: true], 1000)]])
        OmsGqlClient c = new OmsGqlClient(CONFIG + [companyUserGroupId: tenant], { String url, Map headers, String body ->
            events << "send"
            return answer.call(url, headers, body)
        })
        c.pacer = new OmsGqlTenantPacer({ -> 0L })
        c.sleeper = { long ms -> events << "sleep ${ms}".toString() }
        3.times { c.execute("query Q { orders { edges { node { orderId } } } }", null, 250) }
        return events
    }

    @Test
    void aTenantWithAShareWaitsForItsPacer() {
        List<String> askedFor = []
        // The 1st read is free: before any answer the bucket's maximum is unknown (unbounded). Its answer reports max 1000,
        // so 25% = 250 is held; the 2nd read spends the 250 and its answer (actual cost 100 of 250 reserved) refunds 150.
        // The 3rd needs 100 more at 12.5 per s = 8 s before it is sent, while the governor (1000 reported) would let it
        // straight through.
        assertEquals(["send", "send", "sleep 8000", "send"], threeReadsFor("TENANT_A", askedFor))
        assertEquals(["TENANT_A"], askedFor, "the connection's tenant is asked, once per read through the policy cache")
    }

    @Test
    void noShareMeansNoPacerWait() {
        assertEquals(["send", "send", "send"], threeReadsFor("TENANT_B", []))
    }

    @Test
    void aConnectionWithNoTenantIsNeverPaced() {
        List<String> askedFor = []
        List<String> events = []
        PeakReadPolicy.limitsLoader = { def ec, String t -> askedFor << t; return new ReadLimits(1, false) }
        OmsGqlClient c = new OmsGqlClient(CONFIG, { String url, Map headers, String body ->
            events << "send"
            return [statusCode: 200, body: JsonOutput.toJson(okBody([ok: true], 1000))]
        })
        c.pacer = new OmsGqlTenantPacer({ -> 0L })
        c.sleeper = { long ms -> events << "sleep ${ms}".toString() }
        3.times { c.execute("query Q { orders { edges { node { orderId } } } }", null, 250) }
        assertEquals(["send", "send", "send"], events)
        assertEquals([], askedFor)
    }

    @Test
    void thePacerWaitComesBeforeTheGovernorWaitAndBothAreSlept() {
        PeakReadPolicy.limitsLoader = { def ec, String t -> new ReadLimits(25, false) }
        List events = []
        // Every answer: 100 of 1000 left at 50/s, actual cost 100. The governor then wants (250 - 100) / 50 per s = 3 s
        // (plus its margin) before each later read; the pacer, as above, 8 s before the 3rd.
        OmsGqlClient c = new OmsGqlClient(CONFIG + [companyUserGroupId: "TENANT_A"], { String url, Map headers, String body ->
            events << "send"
            return [statusCode: 200, body: JsonOutput.toJson(okBody([ok: true], 100))]
        })
        c.pacer = new OmsGqlTenantPacer({ -> 0L })
        c.sleeper = { long ms -> events << ms }
        3.times { c.execute("query Q { orders { edges { node { orderId } } } }", null, 250) }

        assertEquals(["send", Long, "send", 8000L, Long, "send"], events.collect { it instanceof Long && it != 8000L ? Long : it })
        // The governor's own waits ride a real clock, so they are a few ms under 3.5 s, never skipped.
        [events[1], events[4]].each { long ms -> assertTrue(ms > 3000L && ms <= 3500L, "governor wait ${ms}") }
    }
}
