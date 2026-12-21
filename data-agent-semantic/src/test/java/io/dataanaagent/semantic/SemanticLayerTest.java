package io.dataanaagent.semantic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SemanticLayerTest {

    @Test
    void loadsValidYamlSemanticModelAndRejectsBrokenReferences() throws Exception {
        String domainYaml = """
                id: retail
                displayName: Retail Analytics
                description: Retail test domain
                timezone: UTC
                knowledge:
                  - id: k1
                    title: Sales Metric Rule
                    category: metrics
                    content: Exclude cancelled transactions.
                    tags: [sales]
                """;
        String semanticYaml = """
                datasets:
                  - id: sales
                    tableName: sales
                    engine: h2
                    dateColumn: sale_date
                    maxScanDays: 31
                    requireDateFilter: true
                metrics:
                  - id: revenue
                    name: Revenue
                    datasetId: sales
                    expression: SUM(amount)
                    unit: USD
                    aliases: [sales_usd]
                  - id: orders
                    name: Orders
                    datasetId: sales
                    expression: COUNT(*)
                    unit: count
                dimensions:
                  - id: store
                    name: Store
                    datasetId: sales
                    columnName: store_id
                metric_relationships:
                  - parentMetricId: revenue
                    type: DRILLDOWN
                    childMetricIds: [orders]
                    drilldownDimensions: [store]
                    formulaNote: Revenue drills down by store
                """;

        SemanticModel model = YamlSemanticLoader.loadFromStrings(domainYaml, semanticYaml, false, Map.of());
        DeclarativeDomainProvider provider = new DeclarativeDomainProvider(model);

        assertEquals("retail", provider.domainId());
        assertTrue(provider.resolveMetric("sales_usd").isPresent());
        assertEquals(1, provider.decompositionFor("revenue").size());
        assertEquals(1, provider.search("retail", "cancelled", 5).size());
        assertTrue(provider.buildSqlHintForMetric("revenue").contains("SUM(amount)"));

        // Broken metric reference must fail validation
        String brokenSemantic = """
                datasets: []
                metrics:
                  - id: bad_metric
                    name: Bad
                    datasetId: missing_table
                    expression: SUM(x)
                """;
        assertThrows(IllegalArgumentException.class,
                () -> YamlSemanticLoader.loadFromStrings(domainYaml, brokenSemantic, false, Map.of()));
    }
}
