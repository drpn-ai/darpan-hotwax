package darpan.hotwax.oms

import darpan.audit.AuditRecentReadSupport
import darpan.datasource.ChangeReader
import darpan.datasource.ChangeReaders
import darpan.datasource.DataDefinedExtract
import darpan.datasource.GraphQlTransport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-176. The real extract#DataDefinedSource service, through Moqui, reading HotWax order items with the data
 * definition (loaded from darpan-hotwax's own seed file) on a HotWax config: the config gate, the window and key
 * reads, the filters, the file it writes, its metadata and warnings. The scripted server is the equivalence test's,
 * reached through DataDefinedExtract's transport seam; the endpoint is a test copy of the order-items row, so the real
 * OMS_ORDER_ITEMS_GQL row is untouched.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataDefinedOrderItemsServiceSmokeTests {
    private static final String SERVICE = "reconciliation.DataDefinedExtractionServices.extract#DataDefinedSource"
    private static final String ENDPOINT = "TEST_ITEMS_DATA_DEFINED"
    private static final String CONFIG_ID = "DATA_DEFINED_OMS"
    private static final String TENANT = "DATA_DEFINED_TENANT"
    private static final Timestamp CREATED = Timestamp.valueOf("2026-10-01 00:00:00")

    private ExecutionContext ec
    private Closure originalFactory
    /** DAR-BE-308 T4: the open-order change reader the component lent at boot (if it did), put back after each test. */
    private ChangeReader originalReader

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "data-defined-order-items")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SourceSystemConnectorSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan-hotwax/data/HotWaxDataSourceDefinitionsSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        upsert("moqui.basic.Enumeration", [enumId: ENDPOINT], [enumId: ENDPOINT, enumTypeId: "DarpanSystemSource",
                enumCode: ENDPOINT, description: "Order items, data-defined (test)", parentEnumId: "OMS"])
        upsert("darpan.reconciliation.SourceSystemConnector", [systemEnumId: ENDPOINT], [
                systemEnumId: ENDPOINT, extractServiceName: SERVICE, dateFromParameterName: "windowStart",
                dateToParameterName: "windowEnd", expectedSourceConfigType: "TEST_DATA_DEFINED_ITEMS",
                configParameterName: "omsRestSourceConfigId", configEntityName: "darpan.hotwax.HotWaxOmsRestSourceConfig",
                filterParameterName: "sourceFilters", dataSourceDefinitionId: "OMS_ORDER_ITEMS_GQL_V1", enabled: "Y"])
        upsert("moqui.security.UserGroup", [userGroupId: TENANT], [userGroupId: TENANT,
                description: "Data-defined tenant", groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
        upsert("moqui.basic.EnumerationType", [enumTypeId: "DarpanSharedConfigType"],
                [enumTypeId: "DarpanSharedConfigType", description: "Darpan API source config types"])
        upsert("moqui.basic.Enumeration", [enumId: "SCFG_HOTWAX_OMS"],
                [enumId: "SCFG_HOTWAX_OMS", enumTypeId: "DarpanSharedConfigType", description: "HotWax OMS"])
        upsert("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: CONFIG_ID], [
                omsRestSourceConfigId: CONFIG_ID, description: "Data-defined items", companyUserGroupId: TENANT,
                baseUrl: "https://oms.test/", authType: "API_KEY", apiToken: "k",
                connectTimeoutSeconds: 5, readTimeoutSeconds: 10, isActive: "Y", canReadOrders: "Y",
                createdDate: CREATED, lastUpdatedDate: CREATED])
        originalFactory = DataDefinedExtract.transportFactory
        originalReader = ChangeReaders.forKey(OmsOpenOrderChangeReader.KEY)
    }

    @AfterAll
    void cleanup() {
        DataDefinedExtract.transportFactory = originalFactory
        restoreReader()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @AfterEach
    void reset() {
        ec.message.clearErrors()
        DataDefinedExtract.transportFactory = originalFactory
        restoreReader()
    }

    private void restoreReader() {
        if (originalReader != null) ChangeReaders.register(OmsOpenOrderChangeReader.KEY, originalReader)
        else ChangeReaders.unregister(OmsOpenOrderChangeReader.KEY)
    }

    private OmsGqlOrderItemsDataDefinitionTests.Server serve() {
        OmsGqlOrderItemsDataDefinitionTests.Server server = new OmsGqlOrderItemsDataDefinitionTests.Server()
        DataDefinedExtract.transportFactory = { Map definition, Map record -> new GraphQlTransport(definition, record, server.sender()) }
        return server
    }

    private Map call(Map params) {
        return (Map) ec.service.sync().name(SERVICE).parameters([systemEnumId: ENDPOINT, omsRestSourceConfigId: CONFIG_ID,
                companyUserGroupId: TENANT, outputLocation: "runtime://tmp/data-defined-items-test"] + params).disableAuthz().call()
    }

    private List<Map> fileRecords(Map result) {
        return (List<Map>) ((Map) new JsonSlurper().parseText(ec.resource.getLocationReference((String) result.fileLocation).getText())).records
    }

    @Test
    void theServiceWritesTheCodedExtractsRecordsWithItsMetadataAndWarning() {
        OmsGqlOrderItemsDataDefinitionTests.Server server = serve()
        Map result = call([windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-03T00:00:00Z", fileName: "items-oct.json",
                           reconciliationRunResultId: null])
        assertTrue(((List) (result.errors ?: [])).isEmpty(), result.errors?.toString())
        assertEquals(true, result.dataAvailable)
        assertEquals("items-oct.json", result.fileName)
        Map coded = OmsGqlOrderItemsDataDefinitionTests.coded(new OmsGqlOrderItemsDataDefinitionTests.Server())
        assertEquals(OmsGqlOrderItemsDataDefinitionTests.canonical((List) coded.records),
                OmsGqlOrderItemsDataDefinitionTests.canonical(fileRecords(result)))
        assertEquals(((List) coded.records).size(), result.recordCount)
        Map meta = (Map) result.requestMetadata
        assertEquals("DATA_DEFINED", meta.sourceType)
        assertEquals("OMS_ORDER_ITEMS_GQL_V1", meta.dataSourceDefinitionId)
        ["keptNullShopifyIdCount", "nonUnitQuantityCount", "droppedNullLineIdCount"].each { String k ->
            assertEquals(((Map) coded.metadata).get(k), meta.get(k), k)
        }
        assertTrue(((List) result.warnings).any { it.toString().contains("had no Shopify order or line id") }, result.warnings?.toString())
        assertTrue(server.calls.every { it.url == "https://oms.test/rest/s1/graphql" && it.apiKey == "k" })
    }

    /**
     * DAR-BE-308 T4. Through the service: a read by change asks the change reader (with the run's context and the config),
     * reads only the orders it names within the window, and answers its change mark; takeChangeMark alone takes the mark and
     * reads the window as before.
     */
    @Test
    void aReadByChangeReadsWhatTheReaderNamesAndAnswersItsMark() {
        OmsGqlOrderItemsDataDefinitionTests.Server server = serve()
        List<Map> asked = []
        ChangeReaders.register(OmsOpenOrderChangeReader.KEY, { def ecx, Map c, Map record, String configId ->
            asked << [changedSince: c.changedSince, changeMarkSince: c.changeMarkSince, configId: configId, tenant: record.companyUserGroupId]
            return [errors: [], warnings: ["basis snapshot reused"], changedKeys: c.changedSince ? ["O1"] : null, changeMark: "SNAP_2"]
        } as ChangeReader)
        Map window = [windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-03T00:00:00Z"]
        Map changed = call(window + [changedSince: "2026-10-02T00:00:00Z", changeMarkSince: "SNAP_1", fileName: "items-changed.json"])
        assertTrue(((List) (changed.errors ?: [])).isEmpty(), changed.errors?.toString())
        assertEquals("SNAP_2", changed.changeMark)
        assertEquals(["O1"], fileRecords(changed)*.omsOrderId.unique())
        assertEquals(1, ((Map) changed.requestMetadata).changedKeyCount)
        assertTrue(((List) changed.warnings).contains("basis snapshot reused"), changed.warnings?.toString())
        assertEquals("SNAP_1", asked[0].changeMarkSince)
        assertEquals(CONFIG_ID, asked[0].configId)
        assertEquals(TENANT, asked[0].tenant)
        assertTrue(server.calls.findAll { it.op == "OmsOrderGrain" }.every { (it.q as String).startsWith("orderId:O1 ") })

        Map marked = call(window + [takeChangeMark: true])
        assertTrue(((List) (marked.errors ?: [])).isEmpty(), marked.errors?.toString())
        assertEquals("SNAP_2", marked.changeMark)
        assertTrue(fileRecords(marked)*.omsOrderId.unique().size() > 1, "taking a mark still reads the whole window")
    }

    /** DAR-BE-308 T4. With no change reader loaded, a read by change is refused before any call: the audit reads whole. */
    @Test
    void aReadByChangeWithNoReaderIsRefusedBeforeAnyCall() {
        OmsGqlOrderItemsDataDefinitionTests.Server server = serve()
        ChangeReaders.unregister(OmsOpenOrderChangeReader.KEY)
        Map refused = call([windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-03T00:00:00Z", changedSince: "2026-10-02T00:00:00Z"])
        assertTrue(((List) refused.errors).any { it.toString().startsWith(AuditRecentReadSupport.CHANGED_READ_REFUSED) }, refused.errors?.toString())
        assertEquals([], server.calls)
        ec.message.clearErrors()
        // A window read that only asks for a mark is not refused: it reads, with no mark.
        Map plain = call([windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-03T00:00:00Z", takeChangeMark: true])
        assertTrue(((List) (plain.errors ?: [])).isEmpty(), plain.errors?.toString())
        assertEquals(null, plain.changeMark)
    }

    /** DAR-BE-318 (3b1-8): a dataset refresh names its window field; a data-defined read honours only its definition's own. */
    @Test
    void aDataDefinedReadAcceptsOnlyItsDefinitionsWindowField() {
        OmsGqlOrderItemsDataDefinitionTests.Server server = serve()
        Map window = [windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-03T00:00:00Z"]
        assertTrue(((List) ((Map) ec.service.sync().name(SERVICE).parameters([systemEnumId: ENDPOINT, omsRestSourceConfigId: CONFIG_ID,
                companyUserGroupId: TENANT, outputLocation: "runtime://tmp/data-defined-items-test"] + window).disableAuthz().call())
                .errors ?: []).isEmpty())
        int callsToday = server.calls.size()
        assertTrue(callsToday > 0)
        for (Object field in ["orderDate", " orderDate ", "", null]) {
            Map ok = this.call(window + [windowFieldName: field])
            assertTrue(((List) (ok.errors ?: [])).isEmpty(), "${field}: ${ok.errors}")
        }
        int callsBefore = server.calls.size()
        for (String field in ["createdAt", "entryDate", "lastUpdatedTxStamp"]) {
            Map refused = this.call(window + [windowFieldName: field])
            assertTrue(((List) refused.errors).any { it.toString().contains("orderDate") && it.toString().contains(field) }, "${field}: ${refused.errors}")
            assertEquals(false, refused.dataAvailable ?: false)
            ec.message.clearErrors()
        }
        assertEquals(callsBefore, server.calls.size(), "a refused field is refused before any call")
        // the helper, for a definition with no window
        assertEquals(null, darpan.datasource.DataDefinedExtract.windowFieldProblem("X", [steps: [[bind: [all: [:]]]]], null))
        assertTrue(darpan.datasource.DataDefinedExtract.windowFieldProblem("X", [steps: [[bind: [all: [:]]]]], "createdAt").contains("no window"))
    }

    @Test
    void byKeysWithFiltersAndTheSidecar() {
        serve()
        Map result = call([lookupKeys: ["O1"], lookupKeyField: "omsOrderId",
                           sourceFilters: [[sequenceNum: 1, fieldExpression: "unitState", operator: "EXCLUDE_IN", filterValues: "CANCELLED"]]])
        assertTrue(((List) (result.errors ?: [])).isEmpty(), result.errors?.toString())
        List<Map> records = fileRecords(result)
        assertTrue(records && records.every { it.omsOrderId == "O1" && it.unitState != "CANCELLED" })
        List configured = (List) ((Map) ((Map) result.requestMetadata).filters).configuredExclusions
        assertEquals(1, configured[0].excludedCount)
        assertEquals(1, ((Map) result.requestMetadata).lookupKeyCount)
    }

    @Test
    void theGateRefusesInWordsBeforeAnyCall() {
        OmsGqlOrderItemsDataDefinitionTests.Server server = serve()
        Map otherTenant = call([windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-02T00:00:00Z", companyUserGroupId: "SOMEONE_ELSE"])
        assertTrue(((List) otherTenant.errors).any { it.toString().contains("${CONFIG_ID} not found") }, otherTenant.errors?.toString())
        ec.message.clearErrors()
        Map coded = call([systemEnumId: "OMS_ORDER_ITEMS_GQL", windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-02T00:00:00Z"])
        assertTrue(((List) coded.errors).any { it.toString().contains("is not a data-defined endpoint") }, coded.errors?.toString())
        ec.message.clearErrors()
        Map badFilter = call([windowStart: "2026-10-01T00:00:00Z", windowEnd: "2026-10-02T00:00:00Z",
                              sourceFilters: [[sequenceNum: 1, fieldExpression: "netsuiteOrderId", operator: "EXCLUDE_IN", filterValues: "NONE"]]])
        // DAR-BE-453: a unit carries its order's salesChannelEnumId now, so the refused field is netsuiteOrderId.
        assertTrue(((List) badFilter.errors).any { it.toString().contains("cannot filter on [netsuiteOrderId]") }, badFilter.errors?.toString())
        assertFalse(badFilter.dataAvailable as boolean)
        assertTrue(server.calls.isEmpty(), "nothing is asked of HotWax: ${server.calls}")
    }

    private void upsert(String entityName, Map<String, Object> pkFields, Map<String, Object> fields) {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push("seedDataDefinedItems",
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
