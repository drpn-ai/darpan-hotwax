package darpan.hotwax.oms

import darpan.datasource.PacedTurn
import darpan.datasource.SharedPacing
import darpan.peak.PeakReadPolicy
import darpan.peak.ReadLimits
import groovy.json.JsonSlurper
import groovy.xml.XmlSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertSame
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-308 T3 (ex DAR-BE-331). Data-defined HotWax reads take the tenant's peak share from the very pacer the coded
 * OmsGqlClient spends, and every HotWax GraphQL definition asks for it.
 */
class OmsGqlSharedPacerTests {
    private static final String URL = "https://oms.example/rest/s1/graphql"

    @AfterEach
    void reset() {
        PeakReadPolicy.resetForTests()
        OmsGqlTenantPacer.resetShared()
        SharedPacing.resetForTests()
    }

    @Test
    @DisplayName("no peak period, a full share, or no owner tenant: no turn, so the read is unpaced")
    void noShareNoTurn() {
        PeakReadPolicy.limitsLoader = { def ec, String t -> t == "FULL" ? new ReadLimits(100, false) : ReadLimits.NONE }
        OmsGqlSharedPacer pacer = new OmsGqlSharedPacer()
        assertNull(pacer.turnFor([companyUserGroupId: "QUIET"], URL))
        assertNull(pacer.turnFor([companyUserGroupId: "FULL"], URL))
        assertNull(pacer.turnFor([:], URL))
    }

    @Test
    @DisplayName("in a peak period the turn spends the same (URL, tenant) pacer as the coded client, and settles with the actual cost")
    void theTurnSpendsTheCodedReadsShare() {
        PeakReadPolicy.limitsLoader = { def ec, String t -> t == "TENANT_A" ? new ReadLimits(25, false) : ReadLimits.NONE }
        PacedTurn turn = new OmsGqlSharedPacer().turnFor([companyUserGroupId: "TENANT_A"], URL)
        assertNotNull(turn)
        // A bucket of 1000 refilling 100/s: a 25% share holds 250 and refills 25/s.
        assertEquals(0L, turn.waitMillis(250, 100d, 1000d), "the share starts full")
        long wait = turn.waitMillis(250, 100d, 1000d)
        assertTrue(wait >= 9_000L && wait <= 10_000L, "the second waits for the share to refill: ${wait}")

        // The coded client for the same tenant and URL finds the share already spent.
        OmsGqlTenantPacer coded = OmsGqlTenantPacer.forKey(URL, "TENANT_A")
        assertTrue(coded.sleepMillisFor(250, 100d, 1000d, 25) > wait, "one share for both reads")

        // An answer that cost 50 of the 250 reserved gives 200 back.
        turn.settle(250, [extensions: [cost: [actualQueryCost: 50]]])
        assertSame(coded, OmsGqlTenantPacer.forKey(URL, "TENANT_A"))
    }

    @Test
    @DisplayName("the tool factory lends HOTWAX while the component is loaded and takes it back at destroy")
    void theToolFactoryRegistersAndUnregisters() {
        PeakReadPolicy.limitsLoader = { def ec, String t -> new ReadLimits(50, false) }
        OmsDataDefinitionToolFactory factory = new OmsDataDefinitionToolFactory()
        factory.init(null)
        assertNotNull(SharedPacing.turnFor("HOTWAX", [companyUserGroupId: "TENANT_A"], URL))
        factory.destroy()
        assertNull(SharedPacing.turnFor("HOTWAX", [companyUserGroupId: "TENANT_A"], URL))
    }

    @Test
    @DisplayName("every HotWax GraphQL definition asks for the HotWax share; the REST report post does not")
    void everyGraphQlDefinitionIsPaced() {
        File seed = new File("runtime/component/darpan-hotwax/data/HotWaxDataSourceDefinitionsSeedData.xml")
        if (!seed.exists()) seed = new File("data/HotWaxDataSourceDefinitionsSeedData.xml")
        Map<String, Object> pacing = [:]
        new XmlSlurper().parse(seed).'**'.findAll { it.name() == "darpan.datasource.DataSourceDefinition" }.each { def row ->
            String json = row.@definitionJson.text() ?: row.definitionJson.text()
            pacing[row.@dataSourceDefinitionId.text()] = ((Map) new JsonSlurper().parseText(json)).limits?.sharedPacing
        }
        assertEquals([OMS_ORDER_ITEMS_GQL_V1: "HOTWAX", OMS_ORDERS_GQL_V1: "HOTWAX", OMS_PRODUCTS_GQL_V1: "HOTWAX",
                      OMS_RETURNS_GQL_V1: "HOTWAX", OMS_NETSUITE_RECON_REPORT_POST_V1: null, OMS_PACKED_SHIPMENTS_GQL_V1: "HOTWAX"], pacing)
    }
}
