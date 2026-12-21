package io.dataanaagent.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.dataanaagent.spi.domain.AnalysisStrategy;
import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DimensionDefinition;
import io.dataanaagent.spi.domain.KnowledgeDocument;
import io.dataanaagent.spi.domain.MetricDefinition;
import io.dataanaagent.spi.domain.MetricRelationship;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Loads declarative {@code domain.yaml}, {@code semantic.yaml} (or JSON), and {@code prompts/*.md}
 * into a validated {@link SemanticModel}.
 */
public final class YamlSemanticLoader {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();

    private YamlSemanticLoader() {}

    public static SemanticModel loadFromDirectory(Path domainDir) throws IOException {
        Path domainYaml = domainDir.resolve("domain.yaml");
        Path semanticYaml = domainDir.resolve("semantic.yaml");
        if (!Files.isRegularFile(domainYaml)) {
            throw new IOException("Missing domain.yaml in " + domainDir);
        }
        if (!Files.isRegularFile(semanticYaml)) {
            throw new IOException("Missing semantic.yaml in " + domainDir);
        }

        JsonNode domainNode = YAML.readTree(Files.readString(domainYaml, StandardCharsets.UTF_8));
        JsonNode semNode = YAML.readTree(Files.readString(semanticYaml, StandardCharsets.UTF_8));

        Map<String, String> prompts = new LinkedHashMap<>();
        Path promptsDir = domainDir.resolve("prompts");
        if (Files.isDirectory(promptsDir)) {
            try (Stream<Path> walk = Files.list(promptsDir)) {
                walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".md"))
                        .sorted()
                        .forEach(p -> {
                            try {
                                prompts.put(p.getFileName().toString(), Files.readString(p, StandardCharsets.UTF_8).trim());
                            } catch (IOException ignored) {
                                // skip unreadable file
                            }
                        });
            }
        }
        return parseModel(domainNode, semNode, prompts);
    }

    public static SemanticModel loadFromStrings(String domainContent, String semanticContent,
                                                boolean isJson, Map<String, String> domainPrompts) throws IOException {
        ObjectMapper mapper = isJson ? JSON : YAML;
        JsonNode domainNode = mapper.readTree(domainContent);
        JsonNode semNode = mapper.readTree(semanticContent);
        return parseModel(domainNode, semNode, domainPrompts == null ? Map.of() : domainPrompts);
    }

    private static SemanticModel parseModel(JsonNode domainNode, JsonNode semNode, Map<String, String> prompts) {
        String domainId = domainNode.path("id").asText("");
        String displayName = domainNode.path("displayName").asText(domainId);
        String description = domainNode.path("description").asText("");
        String timezone = domainNode.path("timezone").asText("UTC");

        List<DatasetDefinition> datasets = new ArrayList<>();
        for (JsonNode ds : semNode.path("datasets")) {
            List<DatasetDefinition.ColumnDefinition> cols = new ArrayList<>();
            for (JsonNode c : ds.path("columns")) {
                cols.add(new DatasetDefinition.ColumnDefinition(
                        c.path("name").asText(""),
                        c.path("type").asText("VARCHAR"),
                        c.path("description").asText(""),
                        c.path("filterable").asBoolean(true),
                        c.path("groupable").asBoolean(true),
                        readStringList(c.path("allowedValues"))
                ));
            }
            datasets.add(new DatasetDefinition(
                    ds.path("id").asText(ds.path("tableName").asText("")),
                    ds.path("tableName").asText(""),
                    ds.path("engine").asText("jdbc"),
                    ds.path("description").asText(""),
                    blankToNull(ds.path("dateColumn").asText(null)),
                    ds.path("dateFormat").asText("yyyy-MM-dd"),
                    blankToNull(ds.path("tenantColumn").asText(null)),
                    ds.path("maxScanDays").asInt(62),
                    ds.path("requireDateFilter").asBoolean(false),
                    ds.path("readOnly").asBoolean(true),
                    cols
            ));
        }

        List<MetricDefinition> metrics = new ArrayList<>();
        for (JsonNode m : semNode.path("metrics")) {
            metrics.add(new MetricDefinition(
                    m.path("id").asText(""),
                    m.path("name").asText(""),
                    m.path("description").asText(""),
                    m.path("datasetId").asText(""),
                    m.path("expression").asText(""),
                    m.path("unit").asText(""),
                    m.path("aggregationType").asText("SUM"),
                    m.path("additive").asBoolean(true),
                    readStringList(m.path("aliases"))
            ));
        }

        List<DimensionDefinition> dimensions = new ArrayList<>();
        for (JsonNode d : semNode.path("dimensions")) {
            dimensions.add(new DimensionDefinition(
                    d.path("id").asText(""),
                    d.path("name").asText(""),
                    d.path("datasetId").asText(""),
                    d.path("columnName").asText(""),
                    d.path("description").asText(""),
                    readStringList(d.path("aliases"))
            ));
        }

        List<MetricRelationship> rels = new ArrayList<>();
        for (JsonNode r : semNode.path("metric_relationships")) {
            MetricRelationship.RelationType type = MetricRelationship.RelationType.valueOf(
                    r.path("type").asText("DRILLDOWN").trim().toUpperCase());
            rels.add(new MetricRelationship(
                    r.path("parentMetricId").asText(""),
                    type,
                    readStringList(r.path("childMetricIds")),
                    readStringList(r.path("drilldownDimensions")),
                    r.path("formulaNote").asText("")
            ));
        }

        List<AnalysisStrategy> strategies = new ArrayList<>();
        for (JsonNode s : semNode.path("strategies")) {
            strategies.add(new AnalysisStrategy(
                    s.path("id").asText(""),
                    s.path("name").asText(""),
                    s.path("description").asText(""),
                    readStringList(s.path("triggerKeywords")),
                    readStringList(s.path("recommendedSteps")),
                    readStringList(s.path("requiredMetrics"))
            ));
        }

        List<KnowledgeDocument> docs = new ArrayList<>();
        for (JsonNode k : domainNode.path("knowledge")) {
            docs.add(new KnowledgeDocument(
                    k.path("id").asText(""),
                    domainId,
                    k.path("title").asText(""),
                    k.path("category").asText("general"),
                    k.path("content").asText(""),
                    readStringList(k.path("tags"))
            ));
        }

        SemanticModel model = new SemanticModel(
                domainId, displayName, description, timezone,
                datasets, metrics, rels, dimensions, strategies, docs, prompts
        );
        List<String> errors = SemanticValidator.validate(model);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid semantic model for domain '" + domainId + "': " + errors);
        }
        return model;
    }

    private static List<String> readStringList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                if (!n.asText("").isBlank()) out.add(n.asText());
            }
        }
        return out;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
