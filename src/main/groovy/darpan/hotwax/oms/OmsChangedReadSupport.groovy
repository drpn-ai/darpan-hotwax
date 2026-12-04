package darpan.hotwax.oms

import java.time.Instant

/**
 * DAR-BE-455. Whether a HotWax connection can say which orders changed (DAR-BE-356 reads them from the GraphQL root
 * orderStatusTimeline). Older HotWax GraphQL builds (New Era Caps, 2026-12-04) have no such root: the call fails with
 * "Validation error (FieldUndefined@[orderStatusTimeline])", and an audit morning that asked it went PARTIAL on every
 * check. Asked once with the smallest query the root takes; only that validation error means "cannot", only an answer
 * means "can", and any other failure is thrown (an outage is never read as either).
 */
class OmsChangedReadSupport {

    /** How many days before its usual start a window is read when the connection cannot say what changed. */
    static final int DEFAULT_LOOKBACK_DAYS = 7
    /** The one status the question asks (statusId is required on the root); any status would do. */
    static final String PROBE_STATUS_ID = "ITEM_COMPLETED"
    static final long PROBE_WINDOW_MILLIS = 60_000L
    /** first: 1, one row of two fields: well under any bucket. */
    static final int PROBE_RESERVATION = 110

    private static final Closure DEFAULT_CLIENT_FACTORY = { Map config -> new OmsGqlClient(config) }
    private static Closure clientFactory = DEFAULT_CLIENT_FACTORY

    /** Test seam: config -> OmsGqlClient. */
    static void setClientFactory(Closure factory) { clientFactory = factory ?: DEFAULT_CLIENT_FACTORY }

    static void resetForTests() { clientFactory = DEFAULT_CLIENT_FACTORY }

    /**
     * The connection's look-back in days: its changedReadLookbackDays, or DEFAULT_LOOKBACK_DAYS when that is blank, not a
     * number, zero or negative. Rows saved before the field existed read null, so null must answer the default here, not
     * rely on the column default reaching them.
     */
    static int lookbackDays(Object configured) {
        if (configured == null) return DEFAULT_LOOKBACK_DAYS
        try {
            int days = new BigDecimal(configured.toString().trim()).intValue()
            return days > 0 ? days : DEFAULT_LOOKBACK_DAYS
        } catch (Exception ignored) {
            return DEFAULT_LOOKBACK_DAYS
        }
    }

    /** True only for GraphQL's own answer that the Query type has no orderStatusTimeline field. */
    static boolean timelineUndefined(Throwable e) {
        String message = e?.message
        if (!message) return false
        return message.contains("FieldUndefined@[orderStatusTimeline]") ||
                message.contains("Field 'orderStatusTimeline' in type 'Query' is undefined")
    }

    /**
     * Asks the connection one status-timeline row from the last minute. [canReadChanged: true] on any answer carrying the
     * connection; [canReadChanged: false, reason] when GraphQL says the root is undefined. Anything else (timeout, auth,
     * HTTP error, cost exceeded, an unparseable or malformed answer) is thrown.
     */
    static Map<String, Object> askTimeline(OmsGqlClient client, long nowMillis) {
        String filter = OmsGqlQueries.statusTimelineFilter(PROBE_STATUS_ID,
                Instant.ofEpochMilli(nowMillis - PROBE_WINDOW_MILLIS).toString(), Instant.ofEpochMilli(nowMillis).toString())
        try {
            Map answer = client.execute(OmsGqlQueries.statusTimelineDocument(), OmsGqlQueries.pageVariables(filter, 1, null),
                    PROBE_RESERVATION)
            OmsGqlOrderPageSource.requireConnection(answer, "orderStatusTimeline")
            return [canReadChanged: true, reason: "HotWax answers its order status timeline"]
        } catch (OmsGqlException e) {
            if (timelineUndefined(e)) {
                return [canReadChanged: false, reason: "This HotWax has no order status timeline, so it cannot say what changed"]
            }
            throw e
        }
    }

    /**
     * The service's answer for one connection: [ok, canReadChanged, lookbackDays, reason, errors]. A failed question is
     * ok=false with no canReadChanged, so the caller fails its read instead of guessing.
     */
    static Map<String, Object> check(Object rawConfig, long nowMillis) {
        Map<String, Object> config = OmsExtractSupport.toPlainMap(rawConfig)
        int days = lookbackDays(config?.changedReadLookbackDays)
        if (!config) return [ok: false, canReadChanged: null, lookbackDays: days, reason: null, errors: ["OMS source config could not be read."]]
        try {
            Map asked = askTimeline((OmsGqlClient) clientFactory.call(config), nowMillis)
            return [ok: true, canReadChanged: asked.canReadChanged, lookbackDays: days, reason: asked.reason, errors: []]
        } catch (Exception e) {
            String code = e instanceof OmsGqlException ? " [${((OmsGqlException) e).code}]" : ""
            return [ok: false, canReadChanged: null, lookbackDays: days, reason: null,
                    errors: ["HotWax could not be asked whether it can say what changed${code}: ${e.message}".toString()]]
        }
    }
}
