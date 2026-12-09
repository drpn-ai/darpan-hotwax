package darpan.hotwax.oms

import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.reconciliation.RunObservability
import darpan.reconciliation.automation.SourceEndpointAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * Characterization of the eight OMS extract scripts and the two OMS lookup scripts, dispatched as the
 * REAL Moqui services (a unit test of the support classes cannot reach a script: it has no package, so
 * a wrong import or a dropped binding only fails when the script runs).
 *
 * Pins what each service hands back and leaves on disk: the config gate (missing id, unknown id,
 * inactive config, the endpoint each script names), the outputs each failure path sets and the ones it
 * leaves alone (an input fileName passes straight through a gate failure), the success outputs and the
 * written document, the work file's name prefix while the extract runs and its removal afterwards
 * (success and failure alike), the sidecars, and the throttled progress heartbeat.
 *
 * The scripts build their own OmsGqlClient with the default socket sender, so these cases swap the
 * client's constructor for one that injects a scripted sender — no socket is ever opened.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OmsExtractScriptCharacterizationTests {
    private static final String SVC = "reconciliation.HotWaxOmsExtractionServices."
    private static final String CONFIG_ID = "CHAR_OMS"
    private static final String INACTIVE_ID = "CHAR_OMS_OFF"
    private static final String GATED_ID = "CHAR_OMS_GATED"
    private static final String TENANT = "CHAR_TENANT"
    private static final Timestamp FROM = Timestamp.valueOf("2026-05-01 00:00:00")
    private static final Timestamp THRU = Timestamp.valueOf("2026-05-02 00:00:00")
    private static final String OUT_BASE = "runtime://tmp/oms-extract-script-char"
    private static final JsonSlurper JSON = new JsonSlurper()

    /** Extract service noun -> the endpoint its gate must name. */
    private static final Map<String, String> EXTRACT_ENDPOINTS = [
            HotWaxOmsGqlOrders    : "OMS_GQL",
            HotWaxOmsGqlReturns   : "OMS_RETURNS_GQL",
            HotWaxOmsGqlOrderItems: "OMS_ORDER_ITEMS_GQL",
    ]

    private ExecutionContext ec
    /** Every GraphQL request body serveGql's sender saw, in order. */
    private final List<String> sentBodies = Collections.synchronizedList([])
    private int outSeq = 0

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "hotwax-oms-extract-script-char")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SourceSystemConnectorSeedData.xml")
        // RunObservability.STATUS_* are FK-checked enumerations; without them no run or step row is minted.
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        upsert("moqui.security.UserGroup", [userGroupId: TENANT], [userGroupId: TENANT,
                description: "Extract script tenant", groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
        upsert("moqui.basic.EnumerationType", [enumTypeId: "DarpanSharedConfigType"],
                [enumTypeId: "DarpanSharedConfigType", description: "Darpan API source config types"])
        upsert("moqui.basic.Enumeration", [enumId: SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS],
                [enumId: SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS, enumTypeId: "DarpanSharedConfigType", description: "HotWax OMS"])
        [(CONFIG_ID): "Y", (INACTIVE_ID): "N", (GATED_ID): "Y"].each { String id, String active ->
            upsert("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: id], [
                    omsRestSourceConfigId: id, description: id, companyUserGroupId: TENANT,
                    baseUrl: "https://char.hotwax.io", authType: "NONE",
                    connectTimeoutSeconds: 5, readTimeoutSeconds: 10, isActive: active, canReadOrders: "Y",
                    createdDate: FROM, lastUpdatedDate: FROM])
        }
        EXTRACT_ENDPOINTS.values().each { String endpoint ->
            upsert(SourceEndpointAccessSupport.ENTITY_NAME, [configTypeEnumId: SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS,
                    configId: GATED_ID, systemEnumId: endpoint], [
                    configTypeEnumId: SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS, configId: GATED_ID,
                    systemEnumId: endpoint, companyUserGroupId: TENANT, isEnabled: "N"])
        }
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    @AfterEach
    void resetSeams() {
        ec.message.clearErrors()
        OmsReturnsSourceSupport.resetGqlClientFactory()
        OmsOpenOrderSnapshotStore.resetForTests()
        GroovySystem.metaClassRegistry.removeMetaClass(OmsGqlClient)
    }

    // ---- the effective contracts ----------------------------------------------------------------

    /**
     * The extracts take their parameters through <implements> of an interface contract, and a script service DROPS any
     * result key it does not declare. Pin each service's effective in/out names, in order, as Moqui merges them.
     */
    @Test
    void everyServiceKeepsItsEffectiveParameterNamesInOrder() {
        List<String> windowedIn = ["omsRestSourceConfigId", "automationExecutionId", "companyUserGroupId", "windowStart",
                                   "windowEnd", "outputLocation", "fileName", "keepRecordFields", "sourceFilters",
                                   "reconciliationRunResultId", "progressStageCode", "expectedRecordCount"]
        // DAR-BE-318: the returns contract declares windowFieldName (entryDate only) right after the window. Plan 3b-2b,
        // Task 18: and no source filters, so Spark keeps the returns side.
        List<String> returnsIn = windowedIn.take(5) + ["windowFieldName"] + windowedIn.drop(5) - ["sourceFilters"]
        // DAR-BE-318 (plan 3b-2b, Task 17): the orders reads take no source filters; they are sent the fields Spark Keep reads.
        List<String> ordersIn = windowedIn - ["sourceFilters"]
        List<String> unitIn = ["omsRestSourceConfigId", "automationExecutionId", "companyUserGroupId", "windowStart",
                               "windowEnd", "windowFieldName", "orderStatusIds", "outputLocation", "fileName", "keepRuleFields",
                               "reconciliationRunResultId", "progressStageCode", "expectedRecordCount"]
        // S99-057: the seven every extract returns come from darpan's define#SourceExtractOutputs; the orders contract's own follows.
        List<String> ordersOut = ["dataAvailable", "fileLocation", "fileName", "recordCount", "requestMetadata", "warnings", "errors",
                                  "exchangeManifestFileLocation"]
        List<String> plainOut = ["dataAvailable", "fileLocation", "fileName", "recordCount", "requestMetadata", "warnings", "errors"]
        Map<String, List<List<String>>> expected = [
                // DAR-BE-120: read by key, for a conclusion lookup (an order's notes behind R1's "never reached NetSuite").
                // DAR-BE-318: windowFieldName (orderDate only) and the dataset read's exchange-manifest cap, its own (not the contract's).
                // DAR-BE-345: keepExchangeOrders, a side's choice to compare exchange orders (re-read by key flagged).
                // DAR-BE-356: changedSince, an audit's read of the window's orders that changed since its recent read.
                // DAR-BE-368: withOrderItems, a side's choice to read each order's items (orderItems) for a finding's lines.
                // DAR-BE-455: takeChangeMark / changeMarkFromDate / changeMarkSince in, changeMark out: the open-order snapshots.
                "extract#HotWaxOmsGqlOrders"           : [ordersIn + ["keepRuleFields", "lookupKeys", "lookupKeyField", "changedSince",
                                                                      "takeChangeMark", "changeMarkFromDate", "changeMarkSince", "readFields",
                                                                      "conclusionLookup", "withOrderItems", "keepExchangeOrders", "windowFieldName",
                                                                      "exchangeManifestMaxEntries"], ordersOut + ["changeMark"]],
                // DAR-BE-094 R8 / R16 added the two returns-scope switches.
                // DAR-BE-119: lookupKeys / lookupKeyField, an audit's re-check of its older open findings by key.
                "extract#HotWaxOmsGqlReturns"          : [returnsIn + ["lookupKeys", "lookupKeyField", "includeReturnsWithoutShopifyRef", "withReturnCredit", "onlyCancelledReturns"], plainOut],
                "extract#HotWaxOmsGqlOrderItems"       : [unitIn + ["lookupKeys", "lookupKeyField", "changedSince", "takeChangeMark",
                                                                    "changeMarkFromDate", "changeMarkSince"], plainOut + ["changeMark"]],
                // DAR-BE-157 / DAR-BE-186: the orders contract plus a read by productId. Plan 3b-2b, Task 19: no source filters.
                "extract#HotWaxOmsGqlProducts"         : [ordersIn + ["lookupKeys", "lookupKeyField"], ordersOut],
                // DAR-BE-129: over GraphQL, any date, so no window.
                "lookup#HotWaxOmsOrdersByExternalId"   : [["omsRestSourceConfigId", "externalIds", "companyUserGroupId"],
                                                          ["ok", "ordersByExternalId", "errors"]],
                "lookup#HotWaxOmsReturnsByExternalId"  : [["omsRestSourceConfigId", "externalIds", "companyUserGroupId"],
                                                          ["ok", "foundIds", "missingIds", "unresolvedIds", "errors"]],
                // DAR-BE-455: what changed since the basis read's open-order snapshots (netsuite-darpan asks it), and a take alone.
                // DAR-BE-455 review: changedSince (late imports) in, basisUnusable (a basis that cannot be compared) out.
                "read#HotWaxOmsChangedOrderIds"        : [["omsRestSourceConfigId", "changeMarkSince", "changeMarkFromDate", "takeChangeMark",
                                                           "changedSince", "companyUserGroupId"],
                                                          ["ok", "basisUnusable", "orderIds", "changeMark", "calls", "errors"]],
                "take#HotWaxOmsOpenOrderSnapshot"      : [["omsRestSourceConfigId", "fromDate", "companyUserGroupId"],
                                                          ["ok", "changeMark", "errors"]],
        ]
        expected.each { String name, List<List<String>> inOut ->
            def sd = ec.factory.serviceFacade.getServiceDefinition(SVC + name)
            assertNotNull(sd, name)
            assertEquals(inOut[0], sd.getInParameterNames() as List, "${name} in-parameters")
            assertEquals(inOut[1], sd.getOutParameterNames() as List, "${name} out-parameters")
        }
        // Required-ness survives the merge: every extract requires a config and a window.
        ["extract#HotWaxOmsGqlOrders", "extract#HotWaxOmsGqlReturns", "extract#HotWaxOmsGqlOrderItems"].each { String name ->
            def sd = ec.factory.serviceFacade.getServiceDefinition(SVC + name)
            ["omsRestSourceConfigId", "windowStart", "windowEnd"].each { String p ->
                assertEquals("true", sd.getInParameter(p).attribute("required"), "${name}.${p}")
            }
        }
    }

    // ---- the config gate, every extract -------------------------------------------------------

    @Test
    void aBlankConfigIdFailsBeforeTheConfigIsReadAndLeavesNoOutputDirectory() {
        EXTRACT_ENDPOINTS.keySet().each { String noun ->
            String out = freshOut()
            Map result = extract(noun, baseParams(out) + [omsRestSourceConfigId: "   ", fileName: "keep-me.json"])
            assertEquals(["OMS source config ID is required."], result.errors, noun)
            assertGateFailureShape(noun, result, out)
        }
    }

    @Test
    void anUnknownConfigIsNotFound() {
        EXTRACT_ENDPOINTS.keySet().each { String noun ->
            String out = freshOut()
            Map result = extract(noun, baseParams(out) + [omsRestSourceConfigId: "NO_SUCH_CONFIG", fileName: "keep-me.json"])
            assertEquals(["OMS source config NO_SUCH_CONFIG not found."], result.errors, noun)
            assertGateFailureShape(noun, result, out)
        }
    }

    @Test
    void anInactiveConfigIsRefused() {
        EXTRACT_ENDPOINTS.keySet().each { String noun ->
            String out = freshOut()
            Map result = extract(noun, baseParams(out) + [omsRestSourceConfigId: INACTIVE_ID, fileName: "keep-me.json"])
            assertEquals(["OMS source config ${INACTIVE_ID} is inactive.".toString()], result.errors, noun)
            assertGateFailureShape(noun, result, out)
        }
    }

    @Test
    void withNoTrustedTenantTheSessionTenantGateRunsBeforeTheInactiveCheck() {
        EXTRACT_ENDPOINTS.keySet().each { String noun ->
            String out = freshOut()
            Map params = baseParams(out) + [omsRestSourceConfigId: INACTIVE_ID, fileName: "keep-me.json"]
            params.remove("companyUserGroupId")
            Map result = extract(noun, params)
            assertEquals(["OMS source config ${INACTIVE_ID} not found.".toString(),
                          "OMS source config ${INACTIVE_ID} is inactive.".toString()], result.errors, noun)
            assertGateFailureShape(noun, result, out)
        }
        ["lookup#HotWaxOmsOrdersByExternalId", "lookup#HotWaxOmsReturnsByExternalId"].each { String lookup ->
            Map result = callService(lookup, [omsRestSourceConfigId: INACTIVE_ID, externalIds: ["E1"]])
            assertEquals(["OMS source config ${INACTIVE_ID} not found.".toString(),
                          "OMS source config ${INACTIVE_ID} is inactive.".toString()], result.errors, lookup)
            assertEquals(false, result.ok, lookup)
        }
    }

    @Test
    void eachExtractGatesOnItsOwnEndpoint() {
        EXTRACT_ENDPOINTS.each { String noun, String endpoint ->
            String out = freshOut()
            Map result = extract(noun, baseParams(out) + [omsRestSourceConfigId: GATED_ID, fileName: "keep-me.json"])
            assertEquals(["OMS source config ${GATED_ID} is not enabled for ${endpoint}.".toString()], result.errors, noun)
            assertGateFailureShape(noun, result, out)
        }
    }

    /** A gate failure sets exactly errors/warnings/dataAvailable/recordCount; an input fileName passes through. */
    private void assertGateFailureShape(String noun, Map result, String out) {
        assertEquals([], result.warnings, noun)
        assertEquals(false, result.dataAvailable, noun)
        assertEquals(0, result.recordCount, noun)
        assertEquals("keep-me.json", result.fileName, "${noun}: the input fileName is not cleared by a gate failure")
        // Moqui drops null outputs, so "unset" and "set to null" read the same here; requestMetadata is
        // the one non-null output a gate failure never sets.
        assertFalse(result.containsKey("fileLocation"), "${noun}: ${result}")
        assertFalse(result.containsKey("requestMetadata"), "${noun}: ${result}")
        assertFalse(result.containsKey("exchangeManifestFileLocation"), "${noun}: ${result}")
        assertFalse(outDir(out).exists(), "${noun}: the gate runs before the output directory is created")
    }

// ---- GraphQL extracts ----------------------------------------------------------------------

    @Test
    void gqlOrdersWritesTheDocumentAndTheExchangeManifest() {
        String out = freshOut()
        List<String> partialsSeen = []
        serveGql(out, partialsSeen, [
                orders         : { Map v -> conn([gqlOrder("G1"), gqlOrder("G2")]) },
                orderItemAssocs: assocsAnswer([[orderId: "G2", orderItemSeqId: "01", toOrderId: "G9", toOrderItemSeqId: "01",
                                                   orderItemAssocTypeId: "EXCHANGE"]]),
        ])

        // DAR-BE-318 (Task 17): the side's Keep fields, never its filters; the exchange order is written, flagged, for Keep.
        Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [keepRuleFields: ["statusId", "isExchangeOrder"]])

        assertEquals([], result.errors, result.toString())
        assertEquals([], result.warnings)
        assertEquals(2, result.recordCount, "the exchange order is written for Keep to set aside, and listed in the manifest")
        assertEquals([["G1", "N"], ["G2", "Y"]], records(result).collect { [it.orderId, it.isExchangeOrder] })
        assertEquals(expectedOrdersFileName(), result.fileName)
        assertEquals("${out}/${result.fileName}".toString(), result.fileLocation)
        assertTrue(partialsSeen.every { it.startsWith("oms-gql-orders-extract-") }, partialsSeen.toString())
        assertFalse(partialsSeen.isEmpty())
        String manifestName = OmsExtractSupport.exchangeManifestFileName(result.fileName)
        assertEquals("${out}/${manifestName}".toString(), result.exchangeManifestFileLocation)
        // No excluded-records side file: the read sets nothing aside.
        assertEquals([result.fileName, manifestName].sort(), listing(out))
        assertEquals(["G2"], ((List<Map>) JSON.parseText(fileAt(result.exchangeManifestFileLocation as String)).manifest)*.omsOrderId)
    }

    /**
     * DAR-BE-454 (DK run 104233, 2026-12-04): a run sends its projection (keepRecordFields). A side that turns on
     * withOrderItems keeps each order's items through it, so a run record lists HotWax's lines; they were read, then trimmed.
     */
    @Test
    void gqlOrdersKeepsTheItemsThroughARunsProjectionWhenTheSideReadsThem() {
        String out = freshOut()
        serveGql(out, [], [
                orders         : { Map v -> conn([gqlOrder("G1")]) },
                orderItemAssocs: { Map v -> conn([]) },
                orderItems     : { Map v -> conn([[orderId: "G1", orderItemSeqId: "00101", externalId: "L1", productId: "P1", quantity: 1,
                                                   statusId: "ITEM_COMPLETED"]]) },
                products       : { Map v -> conn([[productId: "P1", internalName: "EGC-25", productTypeId: "DIGITAL_GOOD"]]) },
        ])

        Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [keepRecordFields: ["isCompleted"], readFields: ["isCompleted"],
                                                                      withOrderItems  : true])

        assertEquals([], result.errors, result.toString())
        Map order = records(result)[0]
        assertEquals([["EGC-25", "DIGITAL_GOOD", "ITEM_COMPLETED"]],
                ((List<Map>) order.orderItems).collect { [it.sku, it.productTypeId, it.statusId] }, order.toString())
        assertFalse(order.containsKey("grandTotal"), "the projection still trims what no one asked for")
    }

    /**
     * DAR-BE-457 (Aditi: "you should check item fulfilments too"): a rule reading completedLineIds turns on the items read by
     * itself (no withOrderItems) and keeps the field through the run's projection; the items it came from are trimmed. Line
     * L1 is shipped, L2 split with one item still approved, L3 only cancelled: only L1 is completed.
     */
    @Test
    void gqlOrdersDerivesCompletedLineIdsFromTheItemsWhenARuleReadsThem() {
        String out = freshOut()
        serveGql(out, [], [
                orders         : { Map v -> conn([gqlOrder("G1")]) },
                orderItemAssocs: { Map v -> conn([]) },
                orderItems     : { Map v -> conn([
                        [orderId: "G1", orderItemSeqId: "00101", externalId: "L1", productId: "P1", quantity: 1, statusId: "ITEM_COMPLETED"],
                        [orderId: "G1", orderItemSeqId: "00102", externalId: "L2", productId: "P1", quantity: 1, statusId: "ITEM_COMPLETED"],
                        [orderId: "G1", orderItemSeqId: "00103", externalId: "L2", productId: "P1", quantity: 1, statusId: "ITEM_APPROVED"],
                        [orderId: "G1", orderItemSeqId: "00104", externalId: "L3", productId: "P1", quantity: 1, statusId: "ITEM_CANCELLED"]]) },
                products       : { Map v -> conn([[productId: "P1", internalName: "CAP-1", productTypeId: "FINISHED_GOOD"]]) },
        ])

        Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [keepRecordFields: ["completedLineIds"], readFields: ["completedLineIds"]])

        assertEquals([], result.errors, result.toString())
        Map order = records(result)[0]
        assertEquals("L1", order.completedLineIds, order.toString())
        assertFalse(order.containsKey("orderItems"), "the items are read for the field, not kept: no side asked for them")
    }

    /** DAR-BE-318 (Task 17, Ruling 3b2b-10): a unit carries the order fields its Keep reads; the read writes no side file. */
    @Test
    void gqlOrderItemsCarriesTheOrdersKeepFieldsAndWritesNoSideFile() {
        String out = freshOut()
        serveGql(out, [], [
                orders    : { Map v -> conn([gqlOrder("U1") + [identifications: [],
                                                               shipGroups: [edges: [[node: [shipGroupSeqId: "00001", facilityId: "F1"]]]]]]) },
                orderItems: { Map v -> conn([[orderId: "U1", orderItemSeqId: "00101", externalId: "L1", productId: "P1", quantity: 1,
                                              statusId: "ITEM_CANCELLED", shipGroupSeqId: "00001"]]) },
                products  : { Map v -> conn([[productId: "P1", internalName: "SKU-1"]]) },
                facilities: { Map v -> conn([[facilityId: "F1", facilityName: "Store F1"]]) },
        ])

        Map result = extract("HotWaxOmsGqlOrderItems", baseParams(out) + [keepRuleFields: ["unitState", "orderName"]])

        assertEquals([], result.errors, result.toString())
        assertEquals(1, result.recordCount, "the cancelled unit is written: Spark Keep sets it aside")
        Map unit = records(result)[0]
        assertEquals("CANCELLED", unit.unitState)
        assertEquals("#U1", unit.orderName, "the order's name, which a unit lacks, rides on it for Keep")
        assertFalse(unit.containsKey("grandTotal"), "an order field no Keep reads is not carried")
        assertEquals([result.fileName], listing(out), "no excluded-records side file from the read")
    }

    @Test
    void gqlReturnsWritesTheReturnsDocument() {
        String out = freshOut()
        List<String> partialsSeen = []
        serveGql(out, partialsSeen, [
                // DAR-BE-318 (Task 18): the cancelled and no-reference returns are written too, each with its class
                returns    : { Map v -> conn([gqlReturn("M0001"), gqlReturn("M0002") + [statusId: "RETURN_CANCELLED"],
                                              gqlReturn("M0003") + [identifications: []]]) },
                returnItems: { Map v -> conn([[returnId: "M0001", returnItemSeqId: "01", orderId: "GR1", orderItemSeqId: "00101",
                                               productId: "P1", returnQuantity: 1, receivedQuantity: 0, returnPrice: 65,
                                               returnReasonId: "UNKNOWN", statusId: "RETURN_REQUESTED", returnTypeId: "RTN_REFUND"]]) },
                orders     : { Map v -> conn([[orderId: "GR1", externalId: "7186636636291", productStoreId: "STORE"]]) },
                orderItems : { Map v -> conn([[orderId: "GR1", orderItemSeqId: "00101", externalId: "16501091238019"]]) },
                products   : { Map v -> conn([[productId: "P1", internalName: "219-001-G"]]) },
                goodIdentifications: { Map v -> conn([]) },
        ])

        Map result = extract("HotWaxOmsGqlReturns", baseParams(out))

        assertEquals([], result.errors, result.toString())
        assertEquals(3, result.recordCount)
        assertEquals(true, result.dataAvailable)
        assertTrue(((String) result.fileName).startsWith("oms-returns-"), result.fileName as String)
        assertEquals([["M0001", "KEEP"], ["M0002", "CANCELLED"], ["M0003", "NO_SHOPIFY_REF"]],
                records(result).collect { [it.returnId, it.omsReturnClass] })
        assertEquals([excludedNoShopifyRefCount: 1, serverReportedReturnsCount: 3, excludedCancelledCount: 1],
                ((Map) result.requestMetadata).filters, "the read's counts as before, and no configuredExclusions")
        assertTrue(partialsSeen.every { it.startsWith("oms-gql-returns-extract-") }, partialsSeen.toString())
        assertFalse(partialsSeen.isEmpty())
        assertFalse(result.containsKey("exchangeManifestFileLocation"))
        assertEquals([result.fileName], listing(out), "no excluded-records side file from the read")
    }

    /**
     * DAR-BE-318 (plan 3b-2b, Task 18, Ruling 3b2b-23): on the definition Moqui merges from the contract, the returns read
     * declares no sourceFilters (the OMS_RETURNS_GQL row's filterParameterName), so darpan's gate keeps its side in Spark.
     * A caller that still sends the rules has them dropped by Moqui: every return is written.
     */
    @Test
    void theReturnsReadTakesNoSourceFiltersAndDropsNothingForThem() {
        def sd = ec.factory.serviceFacade.getServiceDefinition(SVC + "extract#HotWaxOmsGqlReturns")
        assertFalse(sd.getInParameterNames().contains("sourceFilters"))
        assertFalse(sd.getInParameterNames().contains(darpan.reconciliation.source.KeepPlanSupport.KEEP_FIELDS_PARAMETER),
                "the returns record is built whole, so the read takes no Keep fields of its own: keepRecordFields carries them")
        def connector = ec.entity.find("darpan.reconciliation.SourceSystemConnector").condition("systemEnumId", "OMS_RETURNS_GQL")
                .disableAuthz().useCache(false).one()
        assertEquals("sourceFilters", connector.filterParameterName)
        assertTrue(darpan.reconciliation.source.KeepPlanSupport.sparkKeepsSide(connector.getMap() as Map, sd))

        String out = freshOut()
        serveGql(out, [], returnsHandlers())
        Map result = extract("HotWaxOmsGqlReturns", baseParams(out) + [sourceFilters: [[sequenceNum: 1,
                fieldExpression: "returnChannelEnumId", operator: "EXCLUDE_IN", filterValues: "ADMIN_RTN_CHANNEL"]]])
        assertEquals([], result.errors, result.toString())
        assertEquals(["M0001"], records(result)*.returnId, "the rule is not the read's: Spark Keep applies it")
        assertEquals([result.fileName], listing(out))
    }

    /**
     * DAR-BE-318 (plan 3b-2b, Task 19, Ruling 3b2b-23): on the definition Moqui merges from the contract, the products read
     * declares no sourceFilters (the OMS_PRODUCTS_GQL row's filterParameterName), so darpan's gate keeps its side in Spark.
     * A caller that still sends the rules has them dropped by Moqui: every product is written, and the read writes no side
     * file (Spark Keep writes it, the row saying Y).
     */
    @Test
    void theProductsReadTakesNoSourceFiltersAndDropsNothingForThem() {
        def sd = ec.factory.serviceFacade.getServiceDefinition(SVC + "extract#HotWaxOmsGqlProducts")
        assertFalse(sd.getInParameterNames().contains("sourceFilters"))
        def connector = ec.entity.find("darpan.reconciliation.SourceSystemConnector").condition("systemEnumId", "OMS_PRODUCTS_GQL")
                .disableAuthz().useCache(false).one()
        assertEquals("sourceFilters", connector.filterParameterName)
        assertTrue(darpan.reconciliation.source.KeepPlanSupport.sparkKeepsSide(connector.getMap() as Map, sd))

        String out = freshOut()
        serveGql(out, [], [
                products           : { Map v -> conn([[productId: "10001", productTypeId: "FINISHED_GOOD", isVirtual: "N"],
                                                      [productId: "GIFT_CARD", productTypeId: "DIGITAL_GOOD", isVirtual: "N"]]) },
                goodIdentifications: { Map v -> conn([[productId: "10001", idValue: "26161"], [productId: "GIFT_CARD", idValue: "22677"]]) },
        ])
        Map result = extract("HotWaxOmsGqlProducts", baseParams(out) + [sourceFilters: [[sequenceNum: 1,
                fieldExpression: "sellable", operator: "EXCLUDE_IN", filterValues: "N"]]])
        assertEquals([], result.errors, result.toString())
        assertEquals([["10001", "Y"], ["GIFT_CARD", "N"]], records(result).collect { [it.productId, it.sellable] },
                "the rule is not the read's: Spark Keep applies it")
        assertFalse(((Map) result.requestMetadata).containsKey("filters"))
        assertEquals([result.fileName], listing(out), "no excluded-records side file from the read")
    }

    private static Map<String, Closure> returnsHandlers() {
        return [
                returns    : { Map v -> conn([gqlReturn("M0001")]) },
                returnItems: { Map v -> conn([[returnId: "M0001", returnItemSeqId: "01", orderId: "GR1", orderItemSeqId: "00101",
                                               productId: "P1", returnQuantity: 1, receivedQuantity: 0, returnPrice: 65,
                                               returnReasonId: "UNKNOWN", statusId: "RETURN_REQUESTED", returnTypeId: "RTN_REFUND"]]) },
                orders     : { Map v -> conn([[orderId: "GR1", externalId: "7186636636291", productStoreId: "STORE"]]) },
                orderItems : { Map v -> conn([[orderId: "GR1", orderItemSeqId: "00101", externalId: "16501091238019"]]) },
                products   : { Map v -> conn([[productId: "P1", internalName: "219-001-G"]]) },
                goodIdentifications: { Map v -> conn([]) },
        ]
    }

    /** DAR-BE-318 (3b1-4): the orders window is orderDate and nothing else; any other field is refused before a call. */
    @Test
    void theOrdersWindowFieldIsOrderDateOnly() {
        assertEquals("orderDate", ec.factory.serviceFacade.getServiceDefinition(SVC + "extract#HotWaxOmsGqlOrders")
                .getInParameter("windowFieldName").attribute("default-value"), "a slice reads the read's own field off its default")
        assertNull(ec.factory.serviceFacade.getServiceDefinition(SVC + "extract#HotWaxOmsGqlProducts").getInParameter("windowFieldName"),
                "the products read windows on nothing, so it declares no window field a dataset could keep it by")
        ["entryDate", "createdAt", "lastUpdatedTxStamp"].each { String field ->
            String out = freshOut()
            sentBodies.clear()
            serveGql(out, [], [orders: { Map v -> conn([gqlOrder("G1")]) }, orderItemAssocs: { Map v -> conn([]) }])

            Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [windowFieldName: field])

            assertTrue(((List) result.errors).any { it.toString().contains("orderDate") && it.toString().contains(field) }, result.errors.toString())
            assertEquals(0, result.recordCount, field)
            assertNull(result.fileLocation, field)
            assertTrue(sentBodies.isEmpty(), "${field}: refused before any OMS call")
            assertEquals([], listing(out), "${field}: no file, no work file")
        }
    }

    /** DAR-BE-318: with windowFieldName absent, blank or orderDate, the orders read asks the same bytes and writes the same file. */
    @Test
    void anAbsentOrdersWindowFieldIsToday() {
        Map<String, Map> runs = [:]
        [absent: null, blank: "  ", orderDate: "orderDate"].each { String label, String field ->
            String out = freshOut()
            sentBodies.clear()
            serveGql(out, [], [orders: { Map v -> conn([gqlOrder("G1"), gqlOrder("G2")]) },
                               orderItemAssocs: assocsAnswer([[orderId: "G2", orderItemSeqId: "01", toOrderId: "G9",
                                                                  toOrderItemSeqId: "01", orderItemAssocTypeId: "EXCHANGE"]])])
            Map params = baseParams(out)
            if (field != null) params.windowFieldName = field
            Map result = extract("HotWaxOmsGqlOrders", params)
            assertEquals([], result.errors, "${label}: ${result}")
            runs[label] = [bodies: new ArrayList<String>(sentBodies), records: records(result), count: result.recordCount,
                           manifest: fileAt(result.exchangeManifestFileLocation as String)]
        }
        assertFalse(runs.absent.bodies.isEmpty())
        [runs.blank, runs.orderDate].each { Map run ->
            assertEquals(runs.absent.bodies, run.bodies)
            assertEquals(runs.absent.records, run.records)
            assertEquals(runs.absent.count, run.count)
            assertEquals(runs.absent.manifest, run.manifest)
        }
    }

    /**
     * DAR-BE-345: an audit re-reads a side's open findings by key. A side that keeps exchange orders (keepExchangeOrders) gets
     * them back flagged, as its window read wrote them; any other side's re-read leaves them out, as before.
     */
    @Test
    void aReReadByKeyKeepsExchangeOrdersOnlyForASideThatKeepsThem() {
        Closure<Map> read = { Map extra ->
            String out = freshOut()
            serveGql(out, [], [orders         : { Map v -> conn([gqlOrder("G1"), gqlOrder("G2")]) },
                               orderItemAssocs: assocsAnswer([[orderId: "G2", orderItemSeqId: "01", toOrderId: "G9",
                                                                  toOrderItemSeqId: "01", orderItemAssocTypeId: "EXCHANGE"]])])
            Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [lookupKeys: ["G1", "G2"]] + extra)
            assertEquals([], result.errors, result.toString())
            return result
        }
        assertEquals([["G1", "N"], ["G2", "Y"]], records(read([keepExchangeOrders: true])).collect { [it.orderId, it.isExchangeOrder] })
        assertEquals([["G1", "N"]], records(read([:])).collect { [it.orderId, it.isExchangeOrder] })
    }

    /** DAR-BE-318: a dataset read asks for a longer exchange manifest; a run keeps the 500 it always listed. */
    @Test
    void theExchangeManifestCapIsTheReadsOwnWhenGiven() {
        Closure<Map> read = { Integer cap ->
            String out = freshOut()
            serveGql(out, [], [orders: { Map v -> conn([gqlOrder("G1"), gqlOrder("G2"), gqlOrder("G3")]) },
                               orderItemAssocs: assocsAnswer(["G2", "G3"].collect { [orderId: it, orderItemSeqId: "01", toOrderId: "X${it}",
                                                                                         toOrderItemSeqId: "01", orderItemAssocTypeId: "EXCHANGE"] })])
            Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + (cap == null ? [:] : [exchangeManifestMaxEntries: cap]))
            assertEquals([], result.errors, result.toString())
            return [meta: result.requestMetadata, manifest: JSON.parseText(fileAt(result.exchangeManifestFileLocation as String))]
        }
        Map capped = read(1)
        assertEquals(1, capped.manifest.manifest.size())
        assertEquals(true, capped.manifest.truncated)
        assertEquals(true, capped.meta.filters.exchangeManifestTruncated)
        Map whole = read(null)
        assertEquals(2, whole.manifest.manifest.size())
        assertEquals(false, whole.manifest.truncated)
    }

    /** DAR-BE-318 (3b1-4): the returns window is entryDate and nothing else; any other field is refused before a call. */
    @Test
    void theReturnsWindowFieldIsEntryDateOnly() {
        ["orderDate", "createdAt", "lastUpdatedTxStamp", "returnDate"].each { String field ->
            String out = freshOut()
            sentBodies.clear()
            serveGql(out, [], returnsHandlers())

            Map result = extract("HotWaxOmsGqlReturns", baseParams(out) + [windowFieldName: field])

            assertFalse(((List) result.errors).isEmpty(), "${field}: ${result}")
            assertTrue(((List) result.errors).any { it.toString().contains("entryDate") && it.toString().contains(field) }, result.errors.toString())
            assertEquals(0, result.recordCount, field)
            assertNull(result.fileLocation, field)
            assertTrue(sentBodies.isEmpty(), "${field}: refused before any OMS call")
            assertEquals([], listing(out), "${field}: no file, no work file")
        }
        String out = freshOut()
        serveGql(out, [], returnsHandlers())
        Map ok = extract("HotWaxOmsGqlReturns", baseParams(out) + [windowFieldName: "entryDate"])
        assertEquals([], ok.errors, ok.toString())
        assertEquals(["M0001"], records(ok)*.returnId)
    }

    /** DAR-BE-318: with windowFieldName absent, blank or entryDate the OMS is asked the same questions and the file is the same. */
    @Test
    void anAbsentWindowFieldIsToday() {
        Map<String, Map> runs = [:]
        [absent: null, blank: "  ", entryDate: "entryDate"].each { String label, String field ->
            String out = freshOut()
            sentBodies.clear()
            serveGql(out, [], returnsHandlers())
            Map params = baseParams(out)
            if (field != null) params.windowFieldName = field
            Map result = extract("HotWaxOmsGqlReturns", params)
            assertEquals([], result.errors, "${label}: ${result}")
            runs[label] = [bodies: new ArrayList<String>(sentBodies), records: records(result), count: result.recordCount,
                           meta: result.requestMetadata]
        }
        assertFalse(runs.absent.bodies.isEmpty())
        assertEquals(runs.absent.bodies, runs.blank.bodies, "blank asks the same bytes")
        assertEquals(runs.absent.bodies, runs.entryDate.bodies, "entryDate asks the same bytes")
        assertEquals(runs.absent.records, runs.entryDate.records)
        assertEquals(runs.absent.records, runs.blank.records)
        assertEquals(runs.absent.count, runs.entryDate.count)
        assertEquals(runs.absent.meta.keySet(), runs.entryDate.meta.keySet())
    }

    @Test
    void aGqlErrorClearsTheFileOutputsAndDeletesTheWorkFile() {
        ["HotWaxOmsGqlOrders", "HotWaxOmsGqlReturns"].each { String noun ->
            String out = freshOut()
            List<String> partialsSeen = []
            serveGql(out, partialsSeen, [:], true)

            Map result = extract(noun, baseParams(out) + [fileName: "keep-me.json"])

            assertFalse(((List) result.errors).isEmpty(), "${noun}: ${result}")
            assertNull(result.fileName, noun)
            assertNull(result.fileLocation, noun)
            assertEquals(0, result.recordCount, noun)
            assertEquals(false, result.dataAvailable, noun)
            assertFalse(partialsSeen.isEmpty(), noun)
            assertEquals([], listing(out), noun)
        }
    }

    // ---- progress heartbeat --------------------------------------------------------------------

    @Test
    void theHeartbeatDefaultsToFile2AndOmitsThePercentWithoutAnExpectedTotal() {
        String out = freshOut()
        String runId = RunObservability.beginRun(ec, [companyUserGroupId: TENANT])
        RunObservability.beginStep(ec, runId, [companyUserGroupId: TENANT], RunObservability.STAGE_EXTRACT_FILE2)
        serveGql(out, [], [orders: { Map v -> conn([gqlOrder("G1")]) }, orderItemAssocs: { Map v -> conn([]) }])

        Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [reconciliationRunResultId: runId])

        assertEquals([], result.errors)
        assertTrue(((stepRow(runId, RunObservability.STAGE_EXTRACT_FILE2).recordCount ?: 0) as Long) > 0L,
                "the heartbeat targets EXTRACT_FILE2 when no stage code is passed")
        assertNull(runRow(runId).progressPercent, "no expected total, no percent")
    }

    @Test
    void noRunIdMeansNoHeartbeat() {
        String out = freshOut()
        String runId = RunObservability.beginRun(ec, [companyUserGroupId: TENANT])
        RunObservability.beginStep(ec, runId, [companyUserGroupId: TENANT], RunObservability.STAGE_EXTRACT_FILE2)
        serveGql(out, [], [orders: { Map v -> conn([gqlOrder("G1")]) }, orderItemAssocs: { Map v -> conn([]) }])

        Map result = extract("HotWaxOmsGqlOrders", baseParams(out) + [reconciliationRunResultId: "  ", expectedRecordCount: 4])

        assertEquals([], result.errors)
        assertNull(stepRow(runId, RunObservability.STAGE_EXTRACT_FILE2).recordCount)
    }

    // ---- lookups --------------------------------------------------------------------------------

    @Test
    void lookupOrdersGateFailuresReturnOnlyErrorsBesideTheEmptyDefaults() {
        ["   ": "OMS source config ID is required.",
         NO_SUCH_CONFIG: "OMS source config NO_SUCH_CONFIG not found.",
         (INACTIVE_ID): "OMS source config ${INACTIVE_ID} is inactive.".toString(),
         (GATED_ID): "OMS source config ${GATED_ID} is not enabled for OMS_GQL.".toString()].each { String id, String error ->
            ec.message.clearErrors()
            Map result = callService("lookup#HotWaxOmsOrdersByExternalId", [omsRestSourceConfigId: id, externalIds: ["E1"],
                    companyUserGroupId: TENANT])
            assertEquals([error], result.errors, id)
            assertEquals(false, result.ok, id)
            assertEquals([:], result.ordersByExternalId, id)
        }
    }

    /** DAR-BE-129: the pair lookup asks GraphQL by externalId alone, any date: there is no window to send. */
    @Test
    void lookupOrdersAsksGraphqlByExternalIdWithNoWindow() {
        List<Map> asked = []
        OmsPairLookupSupport.setClientFactory { Map config ->
            new OmsGqlClient(config, { String u, Map h, String body ->
                Map sent = (Map) new groovy.json.JsonSlurper().parseText(body)
                asked.add((Map) sent.variables)
                Map data = sent.query.toString().contains("orderItemAssocs") ? [orderItemAssocs: [edges: [], pageInfo: [hasNextPage: false]]] :
                        [orders: [edges: [[node: [orderId: "O1", externalId: "E1"]]], pageInfo: [hasNextPage: false]]]
                [statusCode: 200, body: JsonOutput.toJson([data: data, errors: []])]
            })
        }
        try {
            Map result = callService("lookup#HotWaxOmsOrdersByExternalId", [omsRestSourceConfigId: CONFIG_ID, externalIds: ["E1"],
                    companyUserGroupId: TENANT])
            assertEquals(true, result.ok, result.toString())
            assertEquals(["O1"], ((List) ((Map) result.ordersByExternalId).E1)*.omsOrderId)
            assertEquals("externalId:E1", asked.first().q)
        } finally {
            OmsPairLookupSupport.setClientFactory(null)
        }
    }

    // ---- DAR-BE-455: the open-order snapshots behind a read by change -------------------------------------------------

    @Test
    void aHotWaxReadByChangeWithoutTheBasisMarkIsRefusedOnBothOrderExtracts() {
        ["HotWaxOmsGqlOrders", "HotWaxOmsGqlOrderItems"].each { String noun ->
            String out = freshOut()
            serveGql(out, [], [:])
            sentBodies.clear()
            Map result = extract(noun, baseParams(out) + [changedSince: THRU])
            assertEquals([OmsOpenOrderSnapshotStore.CHANGED_READ_NEEDS_MARK], result.errors, noun)
            assertNull(result.fileLocation, noun)
            assertEquals([], sentBodies, "${noun}: refused before HotWax is asked")
        }
    }

    @Test
    void aReadByChangeReadsTheOrdersThatLeftTheBasisSnapshotByOrderIdAndAnswersTodaysMark() {
        clearSnapshots()
        String basis = basisSnapshot([G1: "00101:ITEM_APPROVED", G2: "00101:ITEM_APPROVED"])
        List<String> byIdQueries = []
        String out = freshOut()
        serveGql(out, [], snapshotHandlers(byIdQueries))

        Map changed = extract("HotWaxOmsGqlOrders", baseParams(out) + [changedSince: THRU, changeMarkSince: basis])

        assertEquals([], changed.errors, changed.toString())
        assertEquals(["G1"], records(changed)*.orderId, "G1 completed since the basis: read again")
        assertEquals(["orderId:G1 orderTypeId:SALES_ORDER orderDate:>=${iso(FROM)} orderDate:<${iso(THRU)}".toString()], byIdQueries,
                "by orderId, only where placed in the window")
        assertNotNull(changed.changeMark)
        assertTrue(changed.changeMark != basis, "today's snapshot is the next basis")
        def today = snapshotRow((String) changed.changeMark)
        assertEquals(FROM, today.fromDate, "the window's start, absent changeMarkFromDate")
        assertEquals([G2: [orderDate: "2026-05-01T10:00:00Z", lines: "00101:ITEM_APPROVED"]], OmsOpenOrderSnapshots.fromJson((String) today.openOrdersJson))

        // the morning's next check (a whole read asking for a mark) reuses today's snapshot, its window start named
        sentBodies.clear()
        Map whole = extract("HotWaxOmsGqlOrders", baseParams(freshOut()) + [takeChangeMark: true, changeMarkFromDate: FROM])
        assertEquals([], whole.errors, whole.toString())
        assertEquals(changed.changeMark, whole.changeMark)
        assertTrue(sentBodies.every { !it.contains("OmsOpenOrders") }, "the snapshot is not taken twice in a morning")
    }

    @Test
    void readChangedOrderIdsAnswersWhatChangedSinceTheBasisAndTodaysMark() {
        clearSnapshots()
        String basis = basisSnapshot([G1: "00101:ITEM_APPROVED", G2: "00101:ITEM_CREATED"])
        serveGql(freshOut(), [], snapshotHandlers([]))

        Map result = callService("read#HotWaxOmsChangedOrderIds", [omsRestSourceConfigId: CONFIG_ID, changeMarkSince: basis,
                changeMarkFromDate: FROM, takeChangeMark: true, companyUserGroupId: TENANT])

        assertEquals(true, result.ok, result.toString())
        assertEquals(false, result.basisUnusable)
        assertEquals(["G1", "G2"], result.orderIds, "G1 left the open orders; G2's line moved")
        assertNotNull(result.changeMark)
        assertEquals(2, result.calls, "one open-orders page, one lines page")

        Map gone = callService("read#HotWaxOmsChangedOrderIds", [omsRestSourceConfigId: CONFIG_ID, changeMarkSince: "NO_SUCH_MARK",
                companyUserGroupId: TENANT])
        assertEquals(false, gone.ok)
        assertEquals(true, gone.basisUnusable, "a pruned basis: the NetSuite read falls back to its whole window")
        assertEquals([], gone.orderIds)
        assertTrue(gone.errors[0].toString().contains("is gone or another's"), "${gone.errors}")

        Map gated = callService("read#HotWaxOmsChangedOrderIds", [omsRestSourceConfigId: GATED_ID, changeMarkSince: basis,
                companyUserGroupId: TENANT])
        assertEquals(["OMS source config ${GATED_ID} is not enabled for OMS_GQL.".toString()], gated.errors)
        assertEquals(false, gated.ok)
        assertEquals(false, gated.basisUnusable)
    }

    @Test
    void readChangedOrderIdsAnswersALateImportPlacedBeforeChangedSince() {
        clearSnapshots()
        String basis = basisSnapshot([G1: "00101:ITEM_APPROVED"])
        serveGql(freshOut(), [], snapshotHandlers([]))
        Map late = callService("read#HotWaxOmsChangedOrderIds", [omsRestSourceConfigId: CONFIG_ID, changeMarkSince: basis,
                changeMarkFromDate: FROM, changedSince: THRU, companyUserGroupId: TENANT])
        assertEquals(true, late.ok, late.toString())
        assertEquals(["G1", "G2"], late.orderIds, "G2 is in no basis and placed before changedSince: imported late")
        Map noSince = callService("read#HotWaxOmsChangedOrderIds", [omsRestSourceConfigId: CONFIG_ID, changeMarkSince: basis,
                changeMarkFromDate: FROM, companyUserGroupId: TENANT])
        assertEquals(["G1"], noSince.orderIds, "without changedSince no late import is answered")
    }

    @Test
    void takeOpenOrderSnapshotKeepsOneForTheWindowAndAnswersItsMark() {
        clearSnapshots()
        serveGql(freshOut(), [], snapshotHandlers([]))
        Map result = callService("take#HotWaxOmsOpenOrderSnapshot", [omsRestSourceConfigId: CONFIG_ID, fromDate: FROM,
                companyUserGroupId: TENANT])
        assertEquals(true, result.ok, result.toString())
        def row = snapshotRow((String) result.changeMark)
        assertEquals(TENANT, row.companyUserGroupId)
        assertEquals(CONFIG_ID, row.omsRestSourceConfigId)
        assertEquals(FROM, row.fromDate)
        assertEquals(1, row.orderCount)
    }

    /** Today's HotWax: G2 open with one approved line; a read by orderId answers G1 (recorded in byIdQueries). */
    private Map<String, Closure> snapshotHandlers(List<String> byIdQueries) {
        return [
                orders         : { Map v ->
                    if ((v.q as String).contains("statusId:")) return conn([[orderId: "G2", statusId: "ORDER_APPROVED", orderDate: "2026-05-01T10:00:00Z"]])
                    byIdQueries.add(v.q as String)
                    return conn([gqlOrder("G1")])
                },
                orderItems     : { Map v -> conn([[orderId: "G2", orderItemSeqId: "00101", statusId: "ITEM_APPROVED", shipGroupSeqId: "00001"]]) },
                orderItemAssocs: { Map v -> conn([]) },
        ]
    }

    /** A basis snapshot of CONFIG_ID taken yesterday (past the six-hour reuse), for FROM's window. */
    private String basisSnapshot(Map<String, String> openOrders) {
        String id = "BASIS_${System.nanoTime()}".toString()
        upsert(OmsOpenOrderSnapshotStore.ENTITY, [snapshotId: id], [snapshotId: id, companyUserGroupId: TENANT,
                omsRestSourceConfigId: CONFIG_ID, fromDate: FROM, takenStamp: new Timestamp(System.currentTimeMillis() - 86_400_000L),
                orderCount: openOrders.size(), openOrdersJson: OmsOpenOrderSnapshots.toJson(openOrders)])
        return id
    }

    private def snapshotRow(String snapshotId) {
        return ec.entity.find(OmsOpenOrderSnapshotStore.ENTITY).condition("snapshotId", snapshotId).disableAuthz().useCache(false).one()
    }

    private void clearSnapshots() {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find(OmsOpenOrderSnapshotStore.ENTITY).disableAuthz().deleteAll()
        } finally {
            if (!alreadyDisabled) ec.artifactExecution.enableAuthz()
        }
        sentBodies.clear()
    }

    private static String iso(Timestamp t) {
        return java.time.Instant.ofEpochMilli(t.time).toString()
    }

    @Test
    void lookupReturnsGateFailuresReturnOnlyErrorsBesideTheEmptyDefaults() {
        ["   ": "OMS source config ID is required.",
         NO_SUCH_CONFIG: "OMS source config NO_SUCH_CONFIG not found.",
         (INACTIVE_ID): "OMS source config ${INACTIVE_ID} is inactive.".toString(),
         (GATED_ID): "OMS source config ${GATED_ID} is not enabled for OMS_RETURNS_GQL.".toString()].each { String id, String error ->
            ec.message.clearErrors()
            Map result = callService("lookup#HotWaxOmsReturnsByExternalId", [omsRestSourceConfigId: id, externalIds: ["E1"],
                    companyUserGroupId: TENANT])
            assertEquals([error], result.errors, id)
            assertEquals(false, result.ok, id)
            assertEquals([], result.foundIds, id)
            assertEquals([], result.missingIds, id)
            assertEquals([], result.unresolvedIds, id)
        }
    }

    @Test
    void lookupReturnsSplitsFoundFromMissingAndReportsUnresolved() {
        OmsReturnsSourceSupport.setGqlClientFactory { Map config ->
            // DAR-BE-116: GraphQL only. "aaa" is a Shopify refund id the externalId pass finds; "bbb" is nowhere.
            OmsGqlClient c = new OmsGqlClient(config, { String url, Map headers, String body ->
                Map payload = (Map) new groovy.json.JsonSlurper().parseText(body)
                String q = ((Map) payload.variables).q as String
                if ((payload.query as String).contains("returns(")) {
                    List rows = q.startsWith("externalId:") && q.contains("aaa") ? [[node: [returnId: "M1", externalId: "aaa"]]] : []
                    return [statusCode: 200, body: JsonOutput.toJson([data: [returns: [edges: rows,
                            pageInfo: [hasNextPage: false]]], errors: []])]
                }
                [statusCode: 200, body: JsonOutput.toJson([data: [returnIdentifications: [edges: [],
                        pageInfo: [hasNextPage: false]]], errors: []])]
            })
            c.sleeper = { long ms -> }
            return c
        }

        Map result = callService("lookup#HotWaxOmsReturnsByExternalId", [omsRestSourceConfigId: CONFIG_ID,
                externalIds: ["aaa", "bbb"], companyUserGroupId: TENANT])

        assertEquals(true, result.ok, result.toString())
        assertEquals(["aaa"], result.foundIds)
        assertEquals(["bbb"], result.missingIds)
        assertEquals([], result.unresolvedIds)
        assertEquals([], result.errors)
    }

    // ---- fixtures -------------------------------------------------------------------------------

    private Map baseParams(String out) {
        return [omsRestSourceConfigId: CONFIG_ID, companyUserGroupId: TENANT, windowStart: FROM, windowEnd: THRU,
                outputLocation: out]
    }

    private static String expectedOrdersFileName() {
        return "oms-orders-${FROM.time}-${THRU.time}.json".toString()
    }

    private Map extract(String noun, Map params) {
        return callService("extract#${noun}", params)
    }

    private Map callService(String verbNoun, Map params) {
        ec.message.clearErrors()
        Map result = (Map) ec.service.sync().name(SVC + verbNoun).parameters(params).disableAuthz().call()
        // A gate failure hands back ec.message's LIVE error list, so copy before clearing the messages.
        Map copy = [:]
        (result ?: [:]).each { k, v -> copy.put(k, v instanceof List ? new ArrayList((List) v) : v) }
        ec.message.clearErrors()
        return copy
    }

    private String freshOut() {
        String loc = "${OUT_BASE}/${System.nanoTime()}-${outSeq++}".toString()
        File dir = outDir(loc)
        if (dir.exists()) dir.deleteDir()
        return loc
    }

    private File outDir(String loc) {
        return new File(ec.factory.runtimePath, loc.replace("runtime://", ""))
    }

    private List<String> listing(String loc) {
        File dir = outDir(loc)
        return dir.exists() ? (dir.list() as List<String>).sort() : []
    }

    private String fileAt(String loc) {
        return ec.resource.getLocationReference(loc).getText()
    }

    private List<Map> records(Map result) {
        return (List<Map>) ((Map) JSON.parseText(fileAt((String) result.fileLocation))).records
    }

    private List<String> partials(String loc) {
        return listing(loc).findAll { it.endsWith(".partial") }
    }

    /**
     * DAR-BE-181: answers the orderItemAssocs root as HotWax does: the forward exchange pass (orderId:...) gets the rows, the
     * reverse pass (toOrderId:..., the completion fold and itemQuantity) only the rows pointing at the orders it named.
     */
    private static Closure<Map> assocsAnswer(List rows) {
        return { Map v ->
            java.util.regex.Matcher m = (v.q as String) =~ /^toOrderId:([^ ]+)/
            if (!m.find()) return conn(rows)
            Set<String> asked = m.group(1).split(",") as Set<String>
            return conn(rows.findAll { asked.contains(it.toOrderId as String) })
        }
    }

    /** Swaps OmsGqlClient's one-arg constructor (the one the scripts call) for a scripted sender. */
    private void serveGql(String out, List<String> partialsSeen, Map<String, Closure> handlers, boolean fail = false) {
        Closure sender = { String url, Map headers, String body ->
            sentBodies.add(body)
            partialsSeen.addAll(partials(out))
            if (fail) return [statusCode: 200, body: JsonOutput.toJson([data: null, errors: [[message: "boom",
                    extensions: [code: "INTERNAL"]]]])]
            Map payload = (Map) JSON.parseText(body)
            String root = (payload.query =~ /\{\s*(\w+)\(/)[0][1]
            Closure h = handlers[root]
            if (h == null) throw new AssertionError("unexpected GraphQL root ${root}")
            return [statusCode: 200, body: JsonOutput.toJson([data: [(root): h.call(payload.variables)], errors: []])]
        }
        java.lang.reflect.Constructor ctor = OmsGqlClient.getConstructor(Map, Closure)
        OmsGqlClient.metaClass.constructor = { Map config ->
            OmsGqlClient c = (OmsGqlClient) ctor.newInstance(config, sender)
            c.sleeper = { long ms -> }
            return c
        }
    }

    private static Map conn(List nodes, String endCursor = null) {
        return [edges: nodes.collect { [node: it] }, pageInfo: [hasNextPage: endCursor != null, endCursor: endCursor]]
    }

    private static Map gqlOrder(String id) {
        return [orderId: id, orderName: "#" + id, externalId: "SH" + id, statusId: "ORDER_COMPLETED",
                orderTypeId: "SALES_ORDER", orderDate: "2026-05-01T10:00:00Z", grandTotal: 10,
                paymentPreferences: [[paymentMethodTypeId: "CREDIT_CARD", statusId: "PAYMENT_SETTLED"]]]
    }

    private static Map gqlReturn(String id) {
        return [returnId: id, statusId: "RETURN_REQUESTED", entryDate: "2026-05-01T10:00:00Z", externalId: null,
                currencyUomId: "USD", returnChannelEnumId: "ADMIN_RTN_CHANNEL",
                identifications: [[returnIdentificationTypeId: "SHOPIFY_RETURN_ID", idValue: "3744700${id.takeRight(4)}", thruDate: null]]]
    }

    private Map stepRow(String runId, String stage) {
        def row = ec.entity.find(RunObservability.RUN_STEP_ENTITY).condition("reconciliationRunResultId", runId)
                .condition("stageCode", stage).disableAuthz().useCache(false).one()
        return row == null ? [:] : row.getMap()
    }

    private Map runRow(String runId) {
        def row = ec.entity.find(RunObservability.RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId)
                .disableAuthz().useCache(false).one()
        return row == null ? [:] : row.getMap()
    }

    private void upsert(String entityName, Map<String, Object> pkFields, Map<String, Object> fields) {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push("seedOmsExtractScriptChar",
                ArtifactExecutionInfo.AT_OTHER, ArtifactExecutionInfo.AUTHZA_ALL, false)
        ec.artifactExecution.setAnonymousAuthorizedAll()
        try {
            if (ec.entity.find(entityName).condition(pkFields).disableAuthz().useCache(false).one() != null) return
            ec.service.sync().name("store#${entityName}").parameters(fields).disableAuthz().call()
        } finally {
            ec.artifactExecution.pop(aei)
            if (!alreadyDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
