package darpan.hotwax.oms

import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder

import java.sql.Timestamp
import java.util.concurrent.ConcurrentHashMap

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-455. The open-order snapshots (OmsOpenOrderSnapshots) kept as HotWaxOmsOpenOrderSnapshot rows, and the change
 * marks the extracts and read#HotWaxOmsChangedOrderIds answer and take back. One snapshot per tenant, connection and
 * window start is reused by any read within REUSE_MILLIS of when it was taken (a morning's checks share it); writing one
 * deletes that tenant and connection's snapshots older than KEEP_MILLIS.
 *
 * Rows are read with explicit tenant and connection conditions through TenantScopedFinder.findGlobalUnscoped: a scheduled
 * run has no active tenant, so the active-tenant filter cannot scope them.
 */
class OmsOpenOrderSnapshotStore {

    static final String ENTITY = "darpan.hotwax.HotWaxOmsOpenOrderSnapshot"
    static final long REUSE_MILLIS = 6L * 3_600_000L
    static final long KEEP_MILLIS = 45L * 86_400_000L
    static final String CHANGED_READ_NEEDS_MARK = "a HotWax read by change needs the last complete read's open-order snapshot"

    private static final String UNSCOPED_REASON = "DAR-BE-455 open-order snapshots, read by the run's own tenant and " +
            "connection (explicit conditions); a scheduled run has no active tenant"

    /** One take at a time per tenant, connection and window start, so a morning's checks wait for one read, not make several. */
    private static final ConcurrentHashMap<String, Object> TAKE_LOCKS = new ConcurrentHashMap<String, Object>()

    static void resetForTests() {
        TAKE_LOCKS.clear()
    }

    /** The tenant a snapshot belongs to: the run's (trusted) tenant, else the session's active one. */
    static String tenantOf(def ec, Object companyUserGroupId) {
        return normalize(companyUserGroupId) ?: normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec))
    }

    /** Comma-separated marks, trimmed, each once. */
    static List<String> marks(Object raw) {
        List parts = raw instanceof Collection ? ((Collection) raw).toList() : (normalize(raw) ?: "").tokenize(",")
        return parts.collect { normalize(it) }.findAll { it }.unique() as List<String>
    }

    /**
     * The tenant's snapshot of the connection's open orders since fromMillis: one taken within REUSE_MILLIS of nowMillis,
     * or a new one. [ok, snapshotId, fromMillis, openOrders, calls, reused, errors]; ok=false (no id) when HotWax could not
     * be read whole.
     */
    static Map<String, Object> takeOrReuse(def ec, Object sourceConfig, String configId, String tenantId, long fromMillis, long nowMillis) {
        if (!tenantId) return failure("An open-order snapshot needs the tenant it is taken for.", 0)
        Object lock = TAKE_LOCKS.computeIfAbsent("${tenantId}|${configId}|${fromMillis}".toString()) { new Object() }
        synchronized (lock) {
            def reused = findGlobal(ec).condition("companyUserGroupId", tenantId).condition("omsRestSourceConfigId", configId)
                    .condition("fromDate", new Timestamp(fromMillis))
                    .condition("takenStamp", ">=", new Timestamp(nowMillis - REUSE_MILLIS))
                    .orderBy("-takenStamp").useCache(false).list()
            if (reused) {
                def row = reused.first()
                return [ok: true, snapshotId: row.snapshotId, fromMillis: fromMillis, reused: true, calls: 0,
                        openOrders: OmsOpenOrderSnapshots.fromJson((String) row.openOrdersJson), errors: []] as Map<String, Object>
            }
            Map pagination = [lookupCalls: 0]
            Map<String, Map<String, String>> openOrders
            try {
                openOrders = OmsOpenOrderSnapshots.take(sourceConfig, fromMillis, nowMillis, pagination)
            } catch (OmsGqlException e) {
                return failure("The HotWax open-order snapshot failed [${e.code}]: ${e.message}".toString(), (int) pagination.lookupCalls)
            } catch (Exception e) {
                return failure("The HotWax open-order snapshot failed: ${e.message ?: e.class.simpleName}".toString(), (int) pagination.lookupCalls)
            }
            String snapshotId = (String) ec.transaction.runRequireNew(null, "The HotWax open-order snapshot could not be kept") {
                String id = TenantScopedFinder.mintId(ec, ENTITY, "snapshotId")
                ec.entity.makeValue(ENTITY).setAll([snapshotId: id, companyUserGroupId: tenantId, omsRestSourceConfigId: configId,
                        fromDate: new Timestamp(fromMillis), takenStamp: new Timestamp(nowMillis), orderCount: openOrders.size(),
                        openOrdersJson: OmsOpenOrderSnapshots.toJson(openOrders)]).create()
                findGlobal(ec).condition("companyUserGroupId", tenantId).condition("omsRestSourceConfigId", configId)
                        .condition("takenStamp", "<", new Timestamp(nowMillis - KEEP_MILLIS)).deleteAll()
                return id
            }
            return [ok: true, snapshotId: snapshotId, fromMillis: fromMillis, reused: false, calls: pagination.lookupCalls,
                    openOrders: openOrders, errors: []] as Map<String, Object>
        }
    }

    /**
     * The snapshots named by `snapshotIds`, each the tenant's and the connection's: [ok, basisUnusable, snapshots:
     * [[snapshotId, fromMillis, openOrders]], errors]. ok=false and basisUnusable when any is gone (pruned) or another
     * tenant's or connection's: never a read of what changed that left a basis out.
     */
    static Map<String, Object> load(def ec, String tenantId, String configId, List<String> snapshotIds) {
        if (!tenantId) return [ok: false, basisUnusable: false, snapshots: [], errors: ["An open-order snapshot is read for a tenant; none was given."]] as Map<String, Object>
        List rows = snapshotIds ? findGlobal(ec).condition("snapshotId", "in", snapshotIds)
                .condition("companyUserGroupId", tenantId).condition("omsRestSourceConfigId", configId).useCache(false).list() : []
        Map<String, Object> byId = rows.collectEntries { [(it.snapshotId as String): it] }
        List<String> missing = snapshotIds.findAll { !byId.containsKey(it) }
        if (missing) {
            return [ok: false, basisUnusable: true, snapshots: [], errors: ["The open-order snapshot ${missing.join(', ')} of HotWax connection ${configId} is gone or another's, so what changed since cannot be said.".toString()]] as Map<String, Object>
        }
        List<Map> snapshots = snapshotIds.collect { String id ->
            def row = byId[id]
            [snapshotId: id, fromMillis: ((Timestamp) row.fromDate).time, openOrders: OmsOpenOrderSnapshots.fromJson((String) row.openOrdersJson)]
        }
        return [ok: true, basisUnusable: false, snapshots: snapshots, errors: []] as Map<String, Object>
    }

    /**
     * What changed since the basis marks, against today's snapshot (taken or reused): the orders that left a basis or whose
     * lines moved, and those imported late (in today's, in no basis, placed before changedSinceMillis; none when it is
     * null). [ok, basisUnusable, orderIds, changeMark (today's snapshot), calls, errors]. fromMillis is today's snapshot's
     * window start; null takes the first basis's.
     *
     * basisUnusable (with ok=false, no HotWax call) when no mark is given, a basis is gone or another's (load), or a basis
     * covers a narrower window than today's (its fromDate is later: the orders between were never in it, so their changes
     * cannot be told). A caller can then read its whole window instead. A HotWax failure is ok=false, basisUnusable=false.
     */
    static Map<String, Object> changedSince(def ec, Object sourceConfig, String configId, String tenantId, List<String> basisMarks,
                                            Long fromMillis, Long changedSinceMillis, long nowMillis) {
        Map<String, Object> failed = [ok: false, basisUnusable: false, orderIds: [], changeMark: null, calls: 0] as Map<String, Object>
        if (!basisMarks) return failed + [basisUnusable: true, errors: [CHANGED_READ_NEEDS_MARK]]
        Map basis = load(ec, tenantId, configId, basisMarks)
        if (!basis.ok) return failed + [basisUnusable: basis.basisUnusable == true, errors: basis.errors]
        List<Map> snapshots = (List<Map>) basis.snapshots
        long from = fromMillis != null ? fromMillis : (long) snapshots.first().fromMillis
        Map narrow = snapshots.find { (long) it.fromMillis > from }
        if (narrow) {
            return failed + [basisUnusable: true, errors: [("The open-order snapshot ${narrow.snapshotId} holds orders placed from " +
                    "${java.time.Instant.ofEpochMilli((long) narrow.fromMillis)}, later than this read's window start " +
                    "${java.time.Instant.ofEpochMilli(from)}, so what changed since cannot be said.").toString()]]
        }
        Map today = takeOrReuse(ec, sourceConfig, configId, tenantId, from, nowMillis)
        if (!today.ok) return failed + [calls: today.calls ?: 0, errors: today.errors]
        List<String> orderIds = OmsOpenOrderSnapshots.changedSince(snapshots.collect { (Map) it.openOrders }, (Map) today.openOrders,
                changedSinceMillis)
        return [ok: true, basisUnusable: false, orderIds: orderIds, changeMark: today.snapshotId, calls: today.calls ?: 0,
                errors: []] as Map<String, Object>
    }

    /**
     * The order extracts' half (extract#HotWaxOmsGqlOrders, extract#HotWaxOmsGqlOrderItems): [errors, warnings,
     * changedOrderIds (null unless a read by change), changeMark]. A read by change (changedSince) takes its basis from
     * changeMarkSince, and is refused without one; takeChangeMark takes (or reuses) today's snapshot of the window from
     * changeMarkFromDate (else windowStart) before the read, so nothing that moves during the read is missed tomorrow. A
     * snapshot that cannot be taken fails a read by change; any other read goes on without a mark, and the next read of
     * the window reads it whole.
     */
    static Map<String, Object> forExtract(def ec, Map context, Object sourceConfig, String configId, long nowMillis = System.currentTimeMillis()) {
        Long changedSinceMillis = OmsExtractSupport.changedSinceMillis(context.get("changedSince"))
        boolean byChange = changedSinceMillis != null
        boolean take = context.get("takeChangeMark") == true || normalize(context.get("takeChangeMark"))?.toLowerCase() in ["true", "y"]
        Map<String, Object> none = [errors: [], warnings: [], changedOrderIds: null, changeMark: null] as Map<String, Object>
        if (!byChange && !take) return none
        List<String> basisMarks = marks(context.get("changeMarkSince"))
        if (byChange && !basisMarks) return none + [errors: [CHANGED_READ_NEEDS_MARK]]
        String tenantId = tenantOf(ec, context.get("companyUserGroupId"))
        List<String> errors = []
        Long fromMillis = context.get("changeMarkFromDate") != null ? OmsExtractSupport.parseWindowMillis(context.get("changeMarkFromDate"), "changeMarkFromDate", errors)
                : OmsExtractSupport.parseWindowMillis(context.get("windowStart"), "windowStart", errors)
        if (errors) return none + [errors: errors]
        if (byChange) {
            // a basis unusable here is still a failure: core sends only marks of reads over this window
            Map changed = changedSince(ec, sourceConfig, configId, tenantId, basisMarks, fromMillis, changedSinceMillis, nowMillis)
            if (!changed.ok) return none + [errors: changed.errors]
            return none + [changedOrderIds: changed.orderIds, changeMark: changed.changeMark]
        }
        Map today = takeOrReuse(ec, sourceConfig, configId, tenantId, fromMillis, nowMillis)
        if (!today.ok) {
            return none + [warnings: ["No HotWax open-order snapshot was taken (${((List) today.errors).join('; ')}); the next read of this window reads it whole.".toString()]]
        }
        return none + [changeMark: today.snapshotId]
    }

    private static def findGlobal(def ec) {
        return TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, UNSCOPED_REASON)
    }

    private static Map<String, Object> failure(String message, int calls) {
        return [ok: false, snapshotId: null, openOrders: [:], calls: calls, reused: false, errors: [message]] as Map<String, Object>
    }
}
