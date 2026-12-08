package darpan.hotwax.oms

import darpan.datasource.DataSourceDefinitionSupport
import darpan.datasource.GraphQlTransport
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

import javax.xml.parsers.DocumentBuilderFactory

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-458. The seeded destination a query's webhook posts the NetSuite reconciliation report to is a valid destination
 * over the HotWax OMS connection's own fields, posts to that connection's host, and signs in with its api_key.
 */
class HotWaxReportDestinationTests {
    private static final String ID = "OMS_NETSUITE_RECON_REPORT_POST_V1"

    private static List<Element> elements(File file, String tag) {
        def nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName(tag)
        return (0..<nodes.length).collect { nodes.item(it) as Element }
    }

    private static List<String> connectionFields() {
        Element entity = elements(DataDefinitionDriftGuardTests.hotwaxFile("entity/HotWaxOmsConfigEntities.xml"), "entity")
                .find { it.getAttribute("entity-name") == "HotWaxOmsRestSourceConfig" }
        return elements(entity, "field")*.getAttribute("name")
    }

    private static List<Element> elements(Element parent, String tag) {
        def nodes = parent.getElementsByTagName(tag)
        return (0..<nodes.length).collect { nodes.item(it) as Element }
    }

    @Test
    void theReportDestinationPostsToTheOmsWithItsKey() {
        Element row = elements(DataDefinitionDriftGuardTests.hotwaxFile("data/HotWaxDataSourceDefinitionsSeedData.xml"), "darpan.datasource.DataSourceDefinition")
                .find { it.getAttribute("dataSourceDefinitionId") == ID }
        assertEquals("HTTP_POST", row.getAttribute("protocol"))
        String json = row.getElementsByTagName("definitionJson").item(0).textContent
        List<String> fields = connectionFields()
        assertTrue(fields.containsAll(["baseUrl", "authType", "apiToken", "headersJson"]), fields.toString())
        assertEquals([], DataSourceDefinitionSupport.problems(DataSourceDefinitionSupport.DESTINATION, json, fields))

        Map connection = (Map) DataSourceDefinitionSupport.parse(DataSourceDefinitionSupport.DESTINATION, json, fields).connection
        Map record = [baseUrl: "https://gorjana-uat.example.test/", authType: "API_KEY", apiToken: "k-1", headersJson: null]
        assertEquals("https://gorjana-uat.example.test/rest/s1/netsuite/reconciliationReports", GraphQlTransport.buildUrl(connection.urlTemplate as String, record))
        assertEquals("k-1", GraphQlTransport.buildHeaders(connection, record).api_key)
    }
}
