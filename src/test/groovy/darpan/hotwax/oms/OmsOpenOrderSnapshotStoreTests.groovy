package darpan.hotwax.oms

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext

import java.sql.Timestamp
import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-455. The kept open-order snapshots (HotWaxOmsOpenOrderSnapshot) behind the change marks: one reused for six hours,
 * old ones pruned per tenant and connection, a basis read only as its own tenant's and connection's, and the extracts'
 * half (forExtract). Boots Moqui for the entity; HotWax is scripted through OmsOpenOrderSnapshots' client seam.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OmsOpenOrderSnapshotStoreTests {

    private static final String TENANT = "SNAP_TENANT"
    private static final String OTHER = "SNAP_OTHER"
    private static final String CFG = "SNAP_CFG"
    private static final Map CONFIG = [omsRestSourceConfigId: CFG, baseUrl: "https://snap.hotwax.io", authType: "NONE"]
    private static final long DEC_1 = Instant.parse("2026-12-01T05:00:00Z").toEpochMilli()
    private static final long DEC_4_9AM = Instant.parse("2026-12-04T14:00:00Z").toEpochMilli()
    private static final long HOUR = 3_600_000L

    private ExecutionContext ec
    /** What the scripted HotWax holds now: orderId -> [seq: statusId]; null fails every call. */
    private Map<String, Map<String, String>> hotwax = [:]
    private int calls = 0
    /** orderId -> orderDate where it is not Dec 2. */
    private Map<String, String> placed = [:]

    @BeforeAll
    void setup() {
        ec = ReconciliationSmokeTestSupport.initMoqui(ReconciliationSmokeTestSupport.resolveBackendRoot(), "hotwax-open-order-snapshots")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        [TENANT, OTHER].each { String id ->
            ReconciliationSmokeTestSupport.upsertEntity(ec, "moqui.security.UserGroup", [userGroupId: id], [userGroupId: id,
                    description: id, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
        }
    }

    @AfterAll
    void cleanup() {
        OmsOpenOrderSnapshots.resetForTests()
        OmsOpenOrderSnapshotStore.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void scriptHotWax() {
        hotwax = [M1: ["00001": "ITEM_APPROVED", "00002": "ITEM_APPROVED"], M2: ["00001": "ITEM_APPROVED"], M3: ["00001": "ITEM_APPROVED"]]
        calls = 0
        placed = [:]
        OmsOpenOrderSnapshots.setClientFactory { Map config -> new HotWax(this) }
        // as in production: the extracts and read#HotWaxOmsChangedOrderIds run under the run's disabled authz
        ec.artifactExecution.disableAuthz()
        asSystem { ec.entity.find(OmsOpenOrderSnapshotStore.ENTITY).disableAuthz().deleteAll() }
    }

    @AfterEach
    void resetSeams() {
        ec.artifactExecution.enableAuthz()
        OmsOpenOrderSnapshots.resetForTests()
        OmsOpenOrderSnapshotStore.resetForTests()
    }

    /** Answers the open orders and their lines from the test's `hotwax`, one page each. */
    private static class HotWax extends OmsGqlClient {
        OmsOpenOrderSnapshotStoreTests t
        HotWax(OmsOpenOrderSnapshotStoreTests t) {
            super(CONFIG, { String u, Map h, String b -> [statusCode: 200, body: "{}"] })
            this.t = t
        }
        @Override
        Map execute(String document, Map variables, int reservation) {
            t.calls++
            if (t.hotwax == null) throw new OmsGqlException("TRANSIENT", "HTTP 503")
            List<Map> nodes
            String root
            if (document.contains("orderItems(")) {
                root = "orderItems"
                List<String> asked = ((variables.q as String) - "orderId:").tokenize(",")
                nodes = asked.collectMany { String id -> (t.hotwax[id] ?: [:]).collect { seq, status -> [orderId: id, orderItemSeqId: seq, statusId: status] } }
            } else {
                root = "orders"
                nodes = t.hotwax.keySet().collect { [orderId: it, statusId: "ORDER_APPROVED", orderDate: t.placed[it] ?: "2026-12-02T10:00:00Z"] }
            }
            return [data: [(root): [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: false, endCursor: null]]], errors: [], extensions: [:]]
        }
    }

    @Test
    void aSnapshotIsKeptAndReusedForSixHoursThenTakenAgain() {
        Map first = OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM)
        assertTrue(first.ok, "${first.errors}")
        assertFalse(first.reused)
        assertEquals(2, first.calls, "one orders page, one lines page")
        def row = row((String) first.snapshotId)
        assertEquals(TENANT, row.companyUserGroupId)
        assertEquals(CFG, row.omsRestSourceConfigId)
        assertEquals(new Timestamp(DEC_1), row.fromDate)
        assertEquals(3, row.orderCount)
        assertEquals([M1: "00001:ITEM_APPROVED,00002:ITEM_APPROVED", M2: "00001:ITEM_APPROVED", M3: "00001:ITEM_APPROVED"],
                OmsOpenOrderSnapshots.fromJson((String) row.openOrdersJson).collectEntries { k, v -> [(k): v.lines] })
        assertEquals("2026-12-02T10:00:00Z", OmsOpenOrderSnapshots.fromJson((String) row.openOrdersJson).M1.orderDate, "each order's orderDate is kept")

        calls = 0
        Map later = OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM + 5 * HOUR)
        assertEquals(first.snapshotId, later.snapshotId, "a morning's checks share one")
        assertTrue(later.reused)
        assertEquals(0, calls, "HotWax is not asked again")

        Map otherWindow = OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1 - 30 * 24 * HOUR, DEC_4_9AM + HOUR)
        assertNotEquals(first.snapshotId, otherWindow.snapshotId, "another window start is another snapshot")
        Map otherTenant = OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, OTHER, DEC_1, DEC_4_9AM + HOUR)
        assertNotEquals(first.snapshotId, otherTenant.snapshotId, "never another tenant's")

        Map nextMorning = OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM + 24 * HOUR)
        assertFalse(nextMorning.reused)
        assertNotEquals(first.snapshotId, nextMorning.snapshotId)
    }

    @Test
    void writingOnePrunesThatTenantAndConnectionsSnapshotsOlderThan45Days() {
        long old = DEC_4_9AM - 46L * 24 * HOUR
        String mine = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1 - 40L * 24 * HOUR, old).snapshotId
        String theirs = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, OTHER, DEC_1 - 40L * 24 * HOUR, old).snapshotId
        String recent = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM - 24 * HOUR).snapshotId

        OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM + 24 * HOUR)

        assertNull(row(mine), "46 days old: pruned")
        assertNotNull(row(theirs), "another tenant's is not this write's to prune")
        assertNotNull(row(recent))
    }

    @Test
    void aSnapshotHotWaxCannotAnswerWholeIsNeverKept() {
        hotwax = null
        Map failed = OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM)
        assertFalse(failed.ok)
        assertNull(failed.snapshotId)
        assertTrue(failed.errors[0].toString().contains("[TRANSIENT]"), "${failed.errors}")
        assertEquals(0, asSystem { ec.entity.find(OmsOpenOrderSnapshotStore.ENTITY).disableAuthz().count() })
    }

    @Test
    void whatChangedSinceABasisIsReadAgainstTodaysSnapshot() {
        String basis = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM).snapshotId
        hotwax.remove("M1")                                  // completed since
        hotwax.M2 = ["00001": "ITEM_CANCELLED"]              // a line moved
        hotwax.M9 = ["00001": "ITEM_APPROVED"]               // placed since: read by orderDate, not here

        Map changed = OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [basis], null, null, DEC_4_9AM + 24 * HOUR)

        assertTrue(changed.ok, "${changed.errors}")
        assertEquals(["M1", "M2"], changed.orderIds)
        assertNotEquals(basis, changed.changeMark, "today's snapshot is answered as the next basis")
        assertEquals(new Timestamp(DEC_1), row((String) changed.changeMark).fromDate, "today's window is the basis's when none is named")
    }

    @Test
    void aBasisThatIsGoneOrAnotherTenantsOrConnectionsFailsTheReadNeverNarrowsIt() {
        String theirs = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, OTHER, DEC_1, DEC_4_9AM).snapshotId
        String otherConnection = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG + [omsRestSourceConfigId: "SNAP_CFG_2"],
                "SNAP_CFG_2", TENANT, DEC_1, DEC_4_9AM).snapshotId
        [theirs, otherConnection, "NO_SUCH_SNAPSHOT"].each { String mark ->
            Map changed = OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [mark], DEC_1, null, DEC_4_9AM + 24 * HOUR)
            assertFalse(changed.ok, mark)
            assertEquals(true, changed.basisUnusable, mark)
            assertEquals([], changed.orderIds)
            assertTrue(changed.errors[0].toString().contains("is gone or another's"), "${changed.errors}")
        }
        assertEquals([OmsOpenOrderSnapshotStore.CHANGED_READ_NEEDS_MARK],
                OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [], DEC_1, null, DEC_4_9AM).errors)
    }

    @Test
    void aBasisOfANarrowerWindowIsUnusableAndNothingIsAsked() {
        hotwax.keySet().each { placed[it] = "2026-12-03T12:00:00Z" }   // inside the narrow play's window
        String narrow = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1 + 48 * HOUR, DEC_4_9AM).snapshotId
        assertNotNull(narrow)
        calls = 0
        Map changed = OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [narrow], DEC_1, null, DEC_4_9AM + 24 * HOUR)
        assertFalse(changed.ok)
        assertEquals(true, changed.basisUnusable)
        assertTrue(changed.errors[0].toString().contains("later than this read's window start"), "${changed.errors}")
        assertEquals(0, calls, "no snapshot is taken against a basis that cannot be compared")
    }

    @Test
    void aHotWaxFailureIsNotAnUnusableBasis() {
        String basis = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM).snapshotId
        hotwax = null
        Map changed = OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [basis], DEC_1, null, DEC_4_9AM + 24 * HOUR)
        assertFalse(changed.ok)
        assertEquals(false, changed.basisUnusable)
        assertTrue(changed.errors[0].toString().contains("[TRANSIENT]"), "${changed.errors}")
    }

    @Test
    void anOrderImportedLateWithAnOldDateIsAnsweredANewOneIsNot() {
        String basis = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM).snapshotId
        hotwax.L1 = ["00001": "ITEM_APPROVED"]
        placed.L1 = "2026-12-02T08:00:00Z"                   // created in HotWax after the basis, dated Dec 2
        hotwax.N1 = ["00001": "ITEM_APPROVED"]
        placed.N1 = "2026-12-05T08:00:00Z"                   // placed after the recent start: the recent read holds it
        long recentStart = DEC_4_9AM

        Map changed = OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [basis], DEC_1, recentStart, DEC_4_9AM + 24 * HOUR)
        assertTrue(changed.ok, "${changed.errors}")
        assertEquals(["L1"], changed.orderIds)

        Map noSince = OmsOpenOrderSnapshotStore.changedSince(ec, CONFIG, CFG, TENANT, [basis], DEC_1, null, DEC_4_9AM + 25 * HOUR)
        assertEquals([], noSince.orderIds, "without changedSince no late import is answered")
    }

    // ---- the extracts' half ------------------------------------------------------------------------------------------

    @Test
    void aReadByChangeWithoutABasisMarkIsRefused() {
        Map out = OmsOpenOrderSnapshotStore.forExtract(ec, [companyUserGroupId: TENANT, windowStart: new Timestamp(DEC_1),
                                                            changedSince: new Timestamp(DEC_4_9AM - 24 * HOUR)], CONFIG, CFG, DEC_4_9AM)
        assertEquals(["a HotWax read by change needs the last complete read's open-order snapshot"], out.errors)
        assertEquals(0, calls, "refused before HotWax is asked")
    }

    @Test
    void takeChangeMarkAnswersTodaysSnapshotOfTheAuditWindowNotTheRecentStart() {
        Map out = OmsOpenOrderSnapshotStore.forExtract(ec, [companyUserGroupId: TENANT, takeChangeMark: true,
                windowStart: new Timestamp(DEC_4_9AM - 24 * HOUR), changeMarkFromDate: new Timestamp(DEC_1)], CONFIG, CFG, DEC_4_9AM)
        assertEquals([], out.errors)
        assertNull(out.changedOrderIds, "not a read by change")
        assertEquals(new Timestamp(DEC_1), row((String) out.changeMark).fromDate)

        Map noMark = OmsOpenOrderSnapshotStore.forExtract(ec, [companyUserGroupId: TENANT, windowStart: new Timestamp(DEC_1)], CONFIG, CFG, DEC_4_9AM)
        assertNull(noMark.changeMark, "no takeChangeMark, no snapshot")
    }

    @Test
    void aSnapshotThatFailsLeavesAWholeReadUnmarkedButFailsAReadByChange() {
        String basis = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM - 24 * HOUR).snapshotId
        hotwax = null
        Map whole = OmsOpenOrderSnapshotStore.forExtract(ec, [companyUserGroupId: TENANT, takeChangeMark: true,
                windowStart: new Timestamp(DEC_1)], CONFIG, CFG, DEC_4_9AM)
        assertEquals([], whole.errors, "the read goes on")
        assertNull(whole.changeMark)
        assertTrue(whole.warnings[0].toString().startsWith("No HotWax open-order snapshot was taken"), "${whole.warnings}")

        Map byChange = OmsOpenOrderSnapshotStore.forExtract(ec, [companyUserGroupId: TENANT, windowStart: new Timestamp(DEC_1),
                changedSince: new Timestamp(DEC_4_9AM - 24 * HOUR), changeMarkSince: basis], CONFIG, CFG, DEC_4_9AM)
        assertTrue(byChange.errors[0].toString().contains("[TRANSIENT]"), "${byChange.errors}")
        assertNull(byChange.changedOrderIds)
    }

    @Test
    void aReadByChangeNamesTheChangedOrdersAndTodaysMark() {
        String basis = (String) OmsOpenOrderSnapshotStore.takeOrReuse(ec, CONFIG, CFG, TENANT, DEC_1, DEC_4_9AM - 24 * HOUR).snapshotId
        hotwax.M3 = ["00001": "ITEM_COMPLETED"]
        Map out = OmsOpenOrderSnapshotStore.forExtract(ec, [companyUserGroupId: TENANT, windowStart: new Timestamp(DEC_1),
                changedSince: new Timestamp(DEC_4_9AM - 24 * HOUR), changeMarkSince: " ${basis} , ${basis}"], CONFIG, CFG, DEC_4_9AM)
        assertEquals([], out.errors)
        assertEquals(["M3"], out.changedOrderIds)
        assertNotNull(out.changeMark)
        assertNotEquals(basis, out.changeMark)
    }

    private def row(String snapshotId) {
        return asSystem { ec.entity.find(OmsOpenOrderSnapshotStore.ENTITY).condition("snapshotId", snapshotId).disableAuthz().useCache(false).one() }
    }

    private Object asSystem(Closure body) {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push("seedOpenOrderSnapshots", ArtifactExecutionInfo.AT_OTHER,
                ArtifactExecutionInfo.AUTHZA_ALL, false)
        ec.artifactExecution.setAnonymousAuthorizedAll()
        try {
            return body.call()
        } finally {
            ec.artifactExecution.pop(aei)
            if (!alreadyDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
