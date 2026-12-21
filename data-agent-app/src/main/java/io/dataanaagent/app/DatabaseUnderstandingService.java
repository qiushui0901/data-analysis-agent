package io.dataanaagent.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.model.BudgetLedger;
import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.*;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Automatic database metadata extraction, safe small-sample profiling, relationship/entity/metric inference,
 * and confirmed Business Semantic Layer builder.
 * Only user-confirmed semantic items (status=CONFIRMED) are materialized into formal DomainContext.
 */
@Service
class DatabaseUnderstandingService {
    private static final Logger log = LoggerFactory.getLogger(DatabaseUnderstandingService.class);

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Clock clock;
    private final ModelCenterService modelCenter;

    DatabaseUnderstandingService(JdbcTemplate db, ObjectMapper json, Clock clock, ModelCenterService modelCenter) {
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.modelCenter = modelCenter;
    }

    record ColumnMeta(
            String name,
            String dataType,
            boolean nullable,
            boolean primaryKey,
            String comment,
            String minDate,
            String maxDate,
            List<String> sampleValues
    ) {}

    record ForeignKeyMeta(String fromTable, String fromColumn, String toTable, String toColumn) {}

    record TableMeta(
            String tableName,
            String comment,
            long rowCount,
            List<ColumnMeta> columns,
            List<String> primaryKeys,
            List<ForeignKeyMeta> foreignKeys,
            List<List<Object>> sampleRows
    ) {}

    record SchemaSnapshot(
            List<TableMeta> tables,
            int tableCount,
            int columnCount,
            long totalRowCount
    ) {}

    record SemanticItemView(
            String itemId,
            String datasourceId,
            String itemType,
            String name,
            String status,
            double confidence,
            String sourceOrigin,
            Map<String, Object> payload,
            Instant createdAt,
            Instant updatedAt
    ) {}

    record SemanticUpsertRequest(
            String itemType,
            String name,
            String status,
            Map<String, Object> payload
    ) {}

    /**
     * Step 1 of Auto DB Understanding: read schema, PK/FK, comments, row counts, and safe small sample rows.
     */
    SchemaSnapshot inspectSchema(DataSource ds, String sourceType) throws SQLException {
        List<TableMeta> tables = new ArrayList<>();
        int totalCols = 0;
        long totalRows = 0;

        try (Connection conn = ds.getConnection()) {
            boolean prevRo = conn.isReadOnly();
            try { conn.setReadOnly(true); } catch (SQLException ignored) {}
            try {
                DatabaseMetaData meta = conn.getMetaData();
                String catalog = conn.getCatalog();
                String schemaPattern = "POSTGRESQL".equalsIgnoreCase(sourceType) ? "public"
                        : ("CSV".equalsIgnoreCase(sourceType) ? "PUBLIC" : null);

                List<String[]> tableNames = new ArrayList<>();
                try (ResultSet rs = meta.getTables(catalog, schemaPattern, "%", new String[]{"TABLE"})) {
                    while (rs.next()) {
                        String tSchema = rs.getString("TABLE_SCHEM");
                        String tName = rs.getString("TABLE_NAME");
                        String tRemarks = rs.getString("REMARKS");
                        if (tName == null) continue;
                        if ("CSV".equalsIgnoreCase(sourceType) && tSchema != null && !"PUBLIC".equalsIgnoreCase(tSchema)) {
                            continue;
                        }
                        if (tName.toLowerCase(Locale.ROOT).startsWith("flyway_")
                                || tName.toLowerCase(Locale.ROOT).startsWith("information_schema")) {
                            continue;
                        }
                        tableNames.add(new String[]{tSchema, tName, tRemarks == null ? "" : tRemarks});
                    }
                }

                for (String[] tInfo : tableNames) {
                    String tSchema = tInfo[0];
                    String rawTableName = tInfo[1];
                    String lowerTable = rawTableName.toLowerCase(Locale.ROOT);
                    String tComment = tInfo[2];

                    Set<String> pkSet = new LinkedHashSet<>();
                    try (ResultSet pks = meta.getPrimaryKeys(catalog, tSchema, rawTableName)) {
                        while (pks.next()) {
                            String col = pks.getString("COLUMN_NAME");
                            if (col != null) pkSet.add(col.toLowerCase(Locale.ROOT));
                        }
                    } catch (SQLException ignored) {}

                    List<ForeignKeyMeta> fks = new ArrayList<>();
                    try (ResultSet fkRs = meta.getImportedKeys(catalog, tSchema, rawTableName)) {
                        while (fkRs.next()) {
                            String fkCol = fkRs.getString("FKCOLUMN_NAME");
                            String pkTbl = fkRs.getString("PKTABLE_NAME");
                            String pkCol = fkRs.getString("PKCOLUMN_NAME");
                            if (fkCol != null && pkTbl != null && pkCol != null) {
                                fks.add(new ForeignKeyMeta(lowerTable, fkCol.toLowerCase(Locale.ROOT),
                                        pkTbl.toLowerCase(Locale.ROOT), pkCol.toLowerCase(Locale.ROOT)));
                            }
                        }
                    } catch (SQLException ignored) {}

                    List<ColumnMeta> cols = new ArrayList<>();
                    List<String> colNames = new ArrayList<>();
                    try (ResultSet crs = meta.getColumns(catalog, tSchema, rawTableName, "%")) {
                        while (crs.next()) {
                            String cName = crs.getString("COLUMN_NAME");
                            if (cName == null) continue;
                            String cLower = cName.toLowerCase(Locale.ROOT);
                            String typeName = crs.getString("TYPE_NAME");
                            boolean nullable = crs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls;
                            String remarks = crs.getString("REMARKS");
                            colNames.add(cLower);
                            cols.add(new ColumnMeta(cLower, typeName == null ? "VARCHAR" : typeName,
                                    nullable, pkSet.contains(cLower), remarks == null ? "" : remarks,
                                    null, null, List.of()));
                        }
                    }

                    long rowCount = safeCountRows(conn, lowerTable);
                    List<List<Object>> samples = colNames.isEmpty() ? List.of() : safeSampleRows(conn, lowerTable, colNames);
                    List<ColumnMeta> enrichedCols = new ArrayList<>(cols.size());
                    for (ColumnMeta c : cols) {
                        String minD = null, maxD = null;
                        List<String> distinctSamples = List.of();
                        if (isDateColumnName(c.name()) || isDateType(c.dataType())) {
                            String[] bounds = safeDateBounds(conn, lowerTable, c.name());
                            minD = bounds[0];
                            maxD = bounds[1];
                        } else if (isCategoricalCandidate(c.name(), c.dataType())) {
                            distinctSamples = safeDistinctValues(conn, lowerTable, c.name());
                        }
                        enrichedCols.add(new ColumnMeta(c.name(), c.dataType(), c.nullable(), c.primaryKey(),
                                c.comment(), minD, maxD, distinctSamples));
                    }

                    totalCols += enrichedCols.size();
                    totalRows += rowCount;
                    tables.add(new TableMeta(lowerTable, tComment, rowCount, enrichedCols,
                            List.copyOf(pkSet), fks, samples));
                }
            } finally {
                try { conn.setReadOnly(prevRo); } catch (SQLException ignored) {}
            }
        }
        return new SchemaSnapshot(tables, tables.size(), totalCols, totalRows);
    }

    /**
     * Step 2-4: Auto-understand entities, relationships, and candidate business metrics.
     * Preserves any existing USER-created or CONFIRMED/REJECTED items when refreshing.
     */
    List<SemanticItemView> runAutoUnderstanding(String datasourceId,
                                                String tenantId,
                                                String ownerId,
                                                SchemaSnapshot snapshot) {
        // Delete unconfirmed auto-generated candidates before regenerating; keep CONFIRMED/REJECTED/USER items
        db.update("""
                DELETE FROM agent_semantic_item
                WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ?
                  AND status = 'CANDIDATE' AND source_origin <> 'USER'
                """, datasourceId, tenantId, ownerId);

        Set<String> existingKeys = new HashSet<>();
        for (SemanticItemView existing : listSemanticItems(datasourceId, tenantId, ownerId)) {
            existingKeys.add(existing.itemType() + "::" + existing.name().toLowerCase(Locale.ROOT));
        }

        List<SemanticItemView> generated = new ArrayList<>();
        // 1) Core Business Entities
        for (TableMeta t : snapshot.tables()) {
            String role = inferEntityRole(t);
            String entityLabel = inferEntityLabel(t, role);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tableName", t.tableName());
            payload.put("entityRole", role);
            payload.put("rowCount", t.rowCount());
            payload.put("keyColumns", inferKeyColumns(t));
            payload.put("dateColumns", t.columns().stream().filter(c -> isDateColumnName(c.name())).map(ColumnMeta::name).toList());
            payload.put("description", "表 " + t.tableName() + " 识别为核心实体「" + entityLabel + "」（" + t.rowCount() + " 行，" + t.columns().size() + " 字段）");
            insertCandidateIfAbsent(generated, existingKeys, datasourceId, tenantId, ownerId,
                    "ENTITY", entityLabel + " (" + t.tableName() + ")", 0.88, "HEURISTIC", payload);
        }

        // 2) Relationships: Real FKs first, then naming/ID heuristics
        Set<String> seenRelPairs = new HashSet<>();
        for (TableMeta t : snapshot.tables()) {
            for (ForeignKeyMeta fk : t.foreignKeys()) {
                String pairKey = fk.fromTable() + "." + fk.fromColumn() + "->" + fk.toTable() + "." + fk.toColumn();
                if (!seenRelPairs.add(pairKey)) continue;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("sourceTable", fk.fromTable());
                payload.put("sourceColumn", fk.fromColumn());
                payload.put("targetTable", fk.toTable());
                payload.put("targetColumn", fk.toColumn());
                payload.put("joinCondition", fk.fromTable() + "." + fk.fromColumn() + " = " + fk.toTable() + "." + fk.toColumn());
                payload.put("cardinality", "N:1");
                payload.put("description", "物理外键约束：" + fk.fromTable() + "." + fk.fromColumn() + " 关联 " + fk.toTable() + "." + fk.toColumn());
                insertCandidateIfAbsent(generated, existingKeys, datasourceId, tenantId, ownerId,
                        "RELATION", pairKey, 0.98, "FK", payload);
            }
        }
        inferHeuristicRelations(snapshot, seenRelPairs, generated, existingKeys, datasourceId, tenantId, ownerId);

        // 3) Candidate Business Metrics
        inferCandidateMetrics(snapshot, generated, existingKeys, datasourceId, tenantId, ownerId);

        // 4) Optional LLM-assisted enrichment when user has an enabled OpenAI-compatible model
        tryLlmEnrichment(datasourceId, tenantId, ownerId, snapshot, generated, existingKeys);

        return listSemanticItems(datasourceId, tenantId, ownerId);
    }

    private void inferHeuristicRelations(SchemaSnapshot snapshot,
                                         Set<String> seenRelPairs,
                                         List<SemanticItemView> generated,
                                         Set<String> existingKeys,
                                         String datasourceId,
                                         String tenantId,
                                         String ownerId) {
        Map<String, TableMeta> byName = new LinkedHashMap<>();
        for (TableMeta t : snapshot.tables()) byName.put(t.tableName(), t);

        // Build lookup of table PK / primary ID columns
        Map<String, String> tableIdCol = new LinkedHashMap<>();
        for (TableMeta t : snapshot.tables()) {
            if (!t.primaryKeys().isEmpty()) {
                tableIdCol.put(t.tableName(), t.primaryKeys().get(0));
            } else {
                String singular = singularize(t.tableName());
                for (ColumnMeta c : t.columns()) {
                    if (c.name().equals("id") || c.name().equals(singular + "_id") || c.name().equals(t.tableName() + "_id")) {
                        tableIdCol.put(t.tableName(), c.name());
                        break;
                    }
                }
            }
        }

        // Match *_id columns across tables
        for (TableMeta src : snapshot.tables()) {
            for (ColumnMeta col : src.columns()) {
                String colName = col.name();
                if (!colName.endsWith("_id")) continue;
                String stem = colName.substring(0, colName.length() - 3);
                for (TableMeta dst : snapshot.tables()) {
                    if (dst.tableName().equals(src.tableName())) continue;
                    String dstSingular = singularize(dst.tableName());
                    boolean nameMatches = dst.tableName().equals(stem) || dstSingular.equals(stem)
                            || dst.tableName().endsWith("_" + stem) || dstSingular.endsWith("_" + stem);
                    String dstId = tableIdCol.get(dst.tableName());
                    boolean colExistsInDst = dst.columns().stream().anyMatch(c -> c.name().equals(colName));
                    if (nameMatches && (colExistsInDst || dstId != null)) {
                        String targetCol = colExistsInDst ? colName : dstId;
                        if (src.tableName().equals(dst.tableName())) continue;
                        // Avoid reverse edge if src is the dimension table itself
                        if (colName.equals(tableIdCol.get(src.tableName())) && src.rowCount() < dst.rowCount()) continue;
                        String pairKey = src.tableName() + "." + colName + "->" + dst.tableName() + "." + targetCol;
                        String revKey = dst.tableName() + "." + targetCol + "->" + src.tableName() + "." + colName;
                        if (seenRelPairs.contains(pairKey) || seenRelPairs.contains(revKey)) continue;
                        seenRelPairs.add(pairKey);
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("sourceTable", src.tableName());
                        payload.put("sourceColumn", colName);
                        payload.put("targetTable", dst.tableName());
                        payload.put("targetColumn", targetCol);
                        payload.put("joinCondition", src.tableName() + "." + colName + " = " + dst.tableName() + "." + targetCol);
                        payload.put("cardinality", "N:1");
                        payload.put("description", "命名启发式推断：" + src.tableName() + "." + colName + " 关联 " + dst.tableName() + "." + targetCol);
                        insertCandidateIfAbsent(generated, existingKeys, datasourceId, tenantId, ownerId,
                                "RELATION", pairKey, 0.85, "HEURISTIC", payload);
                    }
                }
            }
        }

        // Match shared business dimension columns (e.g., channel / category / sku / region) between distinct fact tables
        Set<String> sharedDims = Set.of("channel", "channel_code", "category", "region", "store_id", "campaign_id");
        List<TableMeta> tables = snapshot.tables();
        for (int i = 0; i < tables.size(); i++) {
            for (int j = i + 1; j < tables.size(); j++) {
                TableMeta a = tables.get(i);
                TableMeta b = tables.get(j);
                for (ColumnMeta ca : a.columns()) {
                    if (!sharedDims.contains(ca.name())) continue;
                    boolean inB = b.columns().stream().anyMatch(cb -> cb.name().equals(ca.name()));
                    if (!inB) continue;
                    String pairKey = a.tableName() + "." + ca.name() + "->" + b.tableName() + "." + ca.name();
                    if (!seenRelPairs.add(pairKey)) continue;
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("sourceTable", a.tableName());
                    payload.put("sourceColumn", ca.name());
                    payload.put("targetTable", b.tableName());
                    payload.put("targetColumn", ca.name());
                    payload.put("joinCondition", a.tableName() + "." + ca.name() + " = " + b.tableName() + "." + ca.name());
                    payload.put("cardinality", "N:N");
                    payload.put("description", "共享分析维度关联：" + a.tableName() + " 与 " + b.tableName() + " 可通过 " + ca.name() + " 联合分析");
                    insertCandidateIfAbsent(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "RELATION", pairKey, 0.78, "HEURISTIC", payload);
                }
            }
        }
    }

    private void inferCandidateMetrics(SchemaSnapshot snapshot,
                                       List<SemanticItemView> generated,
                                       Set<String> existingKeys,
                                       String datasourceId,
                                       String tenantId,
                                       String ownerId) {
        int addedMetrics = 0;
        for (TableMeta t : snapshot.tables()) {
            String tName = t.tableName();
            String role = inferEntityRole(t);
            List<String> dims = t.columns().stream()
                    .filter(c -> !isNumericType(c.dataType()) && !c.name().endsWith("_id") && !c.name().equals("id"))
                    .map(ColumnMeta::name).limit(6).toList();

            Optional<ColumnMeta> amountCol = findFirstColumn(t, "order_amount", "gmv", "revenue", "sales_amount",
                    "total_amount", "line_amount", "paid_amount", "net_amount", "subtotal", "monthly_usd", "amount", "sales");
            Optional<ColumnMeta> orderIdCol = findFirstColumn(t, "order_id", "transaction_id", "sale_id");
            Optional<ColumnMeta> userIdCol = findFirstColumn(t, "user_id", "customer_id", "member_id", "account_id");
            Optional<ColumnMeta> statusCol = findFirstColumn(t, "status", "order_status", "payment_status");
            Optional<ColumnMeta> visitsCol = findFirstColumn(t, "visits", "sessions", "uv", "pv", "clicks", "visitors");
            Optional<ColumnMeta> convCol = findFirstColumn(t, "conversions", "converted_sessions", "paid_orders", "orders_count");
            Optional<ColumnMeta> qtyCol = findFirstColumn(t, "quantity", "qty", "units", "item_count");

            if (("ORDER".equals(role) || "ORDER_ITEM".equals(role) || "PAYMENT".equals(role)) && amountCol.isPresent()) {
                String amt = amountCol.get().name();
                String paidFilter = statusCol.map(sc -> detectPaidFilter(sc)).orElse("");
                String gmvExpr = paidFilter.isEmpty()
                        ? "SUM(" + tName + "." + amt + ")"
                        : "SUM(CASE WHEN " + tName + "." + paidFilter + " THEN " + tName + "." + amt + " ELSE 0 END)";
                addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                        "ORDER_ITEM".equals(role) ? "明细销售额 (" + tName + ")" : "销售额 / GMV",
                        gmvExpr, tName, "CURRENCY", dims,
                        "基于 " + tName + "." + amt + " 汇总的成交总额" + (paidFilter.isEmpty() ? "" : "（口径过滤：" + paidFilter + "）"),
                        0.92);
                addedMetrics++;

                if (orderIdCol.isPresent() && "ORDER".equals(role)) {
                    String oid = orderIdCol.get().name();
                    addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "订单数",
                            "COUNT(DISTINCT " + tName + "." + oid + ")",
                            tName, "COUNT", dims, "有效订单去重总数", 0.90);
                    addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "客单价 (AOV)",
                            gmvExpr + " / NULLIF(COUNT(DISTINCT " + tName + "." + oid + "), 0)",
                            tName, "CURRENCY", dims, "平均每笔订单成交金额", 0.88);
                    addedMetrics += 2;
                }
                if (userIdCol.isPresent() && "ORDER".equals(role)) {
                    String uid = userIdCol.get().name();
                    addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "付费用户数",
                            "COUNT(DISTINCT " + tName + "." + uid + ")",
                            tName, "COUNT", dims, "产生订单的去重用户数", 0.89);
                    addedMetrics++;
                    if (orderIdCol.isPresent()) {
                        addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                                "复购率",
                                "COUNT(DISTINCT CASE WHEN user_orders > 1 THEN " + uid + " END) * 1.0 / NULLIF(COUNT(DISTINCT " + uid + "), 0)",
                                tName, "PERCENT", dims, "下单次数大于 1 次的用户占下单总用户比例", 0.82);
                        addedMetrics++;
                    }
                }
                if (statusCol.isPresent() && hasRefundValue(statusCol.get())) {
                    String sc = statusCol.get().name();
                    addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "退款率",
                            "SUM(CASE WHEN UPPER(" + tName + "." + sc + ") LIKE '%REFUND%' THEN 1 ELSE 0 END) * 1.0 / NULLIF(COUNT(*), 0)",
                            tName, "PERCENT", dims, "退款订单占总订单的比例", 0.86);
                    addedMetrics++;
                }
            }

            if (visitsCol.isPresent()) {
                String vc = visitsCol.get().name();
                addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                        "渠道访问量",
                        "SUM(" + tName + "." + vc + ")",
                        tName, "COUNT", dims, "按渠道或日期汇总的总访问/会话数", 0.90);
                addedMetrics++;
                if (convCol.isPresent()) {
                    String cc = convCol.get().name();
                    addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "渠道转化率",
                            "SUM(" + tName + "." + cc + ") * 1.0 / NULLIF(SUM(" + tName + "." + vc + "), 0)",
                            tName, "PERCENT", dims, "转化数除以访问量，衡量渠道流量质量", 0.91);
                    addedMetrics++;
                }
            }

            if (qtyCol.isPresent()) {
                String qc = qtyCol.get().name();
                addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                        "商品销量 (" + tName + ")",
                        "SUM(" + tName + "." + qc + ")",
                        tName, "COUNT", dims, "售出商品总件数", 0.86);
                addedMetrics++;
            }
        }

        // Generic numeric metric fallback for completely unknown schemas
        if (addedMetrics == 0) {
            for (TableMeta t : snapshot.tables()) {
                List<String> dims = t.columns().stream()
                        .filter(c -> !isNumericType(c.dataType()) && !c.name().endsWith("_id"))
                        .map(ColumnMeta::name).limit(5).toList();
                for (ColumnMeta c : t.columns()) {
                    if (isNumericType(c.dataType()) && !c.name().endsWith("_id") && !c.name().equals("id")) {
                        addMetricCandidate(generated, existingKeys, datasourceId, tenantId, ownerId,
                                t.tableName() + "." + c.name() + " 汇总",
                                "SUM(" + t.tableName() + "." + c.name() + ")",
                                t.tableName(), "NUMBER", dims,
                                "自动生成的数值汇总指标", 0.75);
                    }
                }
            }
        }
    }

    private void tryLlmEnrichment(String datasourceId, String tenantId, String ownerId,
                                  SchemaSnapshot snapshot, List<SemanticItemView> generated, Set<String> existingKeys) {
        try {
            Optional<ModelRegistry> regOpt = modelCenter.findCustomRegistryForOwner(tenantId, ownerId);
            if (regOpt.isEmpty()) return;
            // Only invoke LLM enrichment if a real (non-mock) provider is configured
            ModelRegistry reg = regOpt.get();
            ModelRouter tempRouter = new ModelRouter(reg, null, clock);
            BudgetLedger ledger = new BudgetLedger(2, 8000, 10_000);
            StringBuilder schemaPrompt = new StringBuilder("Tables:\n");
            for (TableMeta t : snapshot.tables()) {
                schemaPrompt.append("- ").append(t.tableName()).append(" (rows=").append(t.rowCount()).append("): ");
                schemaPrompt.append(t.columns().stream().map(c -> c.name() + ":" + c.dataType()).toList()).append('\n');
            }
            ModelRequest req = new ModelRequest(
                    ModelTaskType.DATA_SUMMARY,
                    "You are a database semantic analyst. Return JSON: {\"metrics\":[{\"name\":\"\",\"expression\":\"\",\"table\":\"\",\"unit\":\"\",\"description\":\"\"}],\"relations\":[{\"sourceTable\":\"\",\"sourceColumn\":\"\",\"targetTable\":\"\",\"targetColumn\":\"\",\"description\":\"\"}]}. Return empty arrays if heuristic metrics suffice.",
                    schemaPrompt.toString(),
                    1024, DataClass.AGGREGATE, "low", 8_000
            );
            ModelCallContext ctx = new ModelCallContext(
                    "understand_" + datasourceId, 1, 1, reg.policyVersion(), "understand-v1",
                    ledger, null, CancellationToken.none(), null);
            ModelResponse resp = tempRouter.complete(ModelTaskType.DATA_SUMMARY, ctx, req);
            String jsonText = io.dataanaagent.core.evidence.ResultReviewer.extractJsonObject(resp.text());
            if (jsonText == null) return;
            JsonNode root = json.readTree(jsonText);
            if (root.path("metrics").isArray()) {
                for (JsonNode m : root.path("metrics")) {
                    String name = m.path("name").asText("").trim();
                    String expr = m.path("expression").asText("").trim();
                    if (name.isEmpty() || expr.isEmpty()) continue;
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("expression", expr);
                    payload.put("tableName", m.path("table").asText(""));
                    payload.put("unit", m.path("unit").asText("NUMBER"));
                    payload.put("description", m.path("description").asText("模型辅助推断的候选业务指标"));
                    payload.put("drilldownDimensions", List.of());
                    insertCandidateIfAbsent(generated, existingKeys, datasourceId, tenantId, ownerId,
                            "METRIC", name, 0.82, "LLM", payload);
                }
            }
        } catch (Exception ex) {
            log.debug("LLM schema enrichment skipped for {}: {}", datasourceId, ex.getMessage());
        }
    }

    private void addMetricCandidate(List<SemanticItemView> generated, Set<String> existingKeys,
                                    String datasourceId, String tenantId, String ownerId,
                                    String name, String expression, String tableName, String unit,
                                    List<String> drilldowns, String description, double confidence) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("expression", expression);
        payload.put("tableName", tableName);
        payload.put("unit", unit);
        payload.put("drilldownDimensions", drilldowns);
        payload.put("description", description);
        insertCandidateIfAbsent(generated, existingKeys, datasourceId, tenantId, ownerId,
                "METRIC", name, confidence, "HEURISTIC", payload);
    }

    private void insertCandidateIfAbsent(List<SemanticItemView> generated, Set<String> existingKeys,
                                         String datasourceId, String tenantId, String ownerId,
                                         String itemType, String name, double confidence,
                                         String origin, Map<String, Object> payload) {
        String key = itemType + "::" + name.toLowerCase(Locale.ROOT);
        if (!existingKeys.add(key)) return;
        String id = "sem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Instant now = clock.instant();
        db.update("""
                INSERT INTO agent_semantic_item (
                    item_id, datasource_id, tenant_id, owner_id, item_type, name, status,
                    confidence, source_origin, payload_json, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id, datasourceId, tenantId, ownerId, itemType, name, "CANDIDATE",
                confidence, origin, writeJson(payload), Timestamp.from(now), Timestamp.from(now));
        generated.add(new SemanticItemView(id, datasourceId, itemType, name, "CANDIDATE",
                confidence, origin, payload, now, now));
    }

    List<SemanticItemView> listSemanticItems(String datasourceId, String tenantId, String ownerId) {
        return db.query("""
                SELECT item_id, datasource_id, item_type, name, status, confidence,
                       source_origin, payload_json, created_at, updated_at
                FROM agent_semantic_item
                WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ?
                ORDER BY CASE item_type WHEN 'ENTITY' THEN 1 WHEN 'RELATION' THEN 2 WHEN 'METRIC' THEN 3 ELSE 4 END,
                         confidence DESC, created_at ASC
                """, (rs, i) -> mapSemanticItem(rs), datasourceId, tenantId, ownerId);
    }

    SemanticItemView createUserSemanticItem(String datasourceId, String tenantId, String ownerId, SemanticUpsertRequest req) {
        if (req == null || req.name() == null || req.name().isBlank())
            throw new IllegalArgumentException("语义项名称不能为空");
        String type = normalizeItemType(req.itemType());
        String status = normalizeStatus(req.status() == null ? "CONFIRMED" : req.status());
        String id = "sem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Instant now = clock.instant();
        Map<String, Object> payload = req.payload() == null ? Map.of() : req.payload();
        db.update("""
                INSERT INTO agent_semantic_item (
                    item_id, datasource_id, tenant_id, owner_id, item_type, name, status,
                    confidence, source_origin, payload_json, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id, datasourceId, tenantId, ownerId, type, req.name().trim(), status,
                1.0, "USER", writeJson(payload), Timestamp.from(now), Timestamp.from(now));
        return findSemanticItem(datasourceId, tenantId, ownerId, id);
    }

    SemanticItemView updateSemanticItem(String datasourceId, String tenantId, String ownerId,
                                        String itemId, SemanticUpsertRequest req) {
        SemanticItemView existing = findSemanticItem(datasourceId, tenantId, ownerId, itemId);
        String nextName = (req.name() == null || req.name().isBlank()) ? existing.name() : req.name().trim();
        String nextStatus = req.status() == null ? existing.status() : normalizeStatus(req.status());
        Map<String, Object> nextPayload = req.payload() == null ? existing.payload() : req.payload();
        Instant now = clock.instant();
        db.update("""
                UPDATE agent_semantic_item SET name = ?, status = ?, payload_json = ?, updated_at = ?
                WHERE item_id = ? AND datasource_id = ? AND tenant_id = ? AND owner_id = ?
                """,
                nextName, nextStatus, writeJson(nextPayload), Timestamp.from(now),
                itemId, datasourceId, tenantId, ownerId);
        return findSemanticItem(datasourceId, tenantId, ownerId, itemId);
    }

    int confirmCandidates(String datasourceId, String tenantId, String ownerId, List<String> itemIds) {
        Instant now = clock.instant();
        if (itemIds == null || itemIds.isEmpty()) {
            return db.update("""
                    UPDATE agent_semantic_item SET status = 'CONFIRMED', updated_at = ?
                    WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ? AND status = 'CANDIDATE'
                    """, Timestamp.from(now), datasourceId, tenantId, ownerId);
        }
        int updated = 0;
        for (String id : itemIds) {
            updated += db.update("""
                    UPDATE agent_semantic_item SET status = 'CONFIRMED', updated_at = ?
                    WHERE item_id = ? AND datasource_id = ? AND tenant_id = ? AND owner_id = ?
                    """, Timestamp.from(now), id, datasourceId, tenantId, ownerId);
        }
        return updated;
    }

    void deleteByDatasource(String datasourceId, String tenantId, String ownerId) {
        db.update("DELETE FROM agent_semantic_item WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ?",
                datasourceId, tenantId, ownerId);
    }

    /**
     * Materializes a formal DomainContext for AgentRuntime.
     * STRICT RULE: Only CONFIRMED semantic items (metrics, relations, entities, rules) are injected!
     */
    DomainContext buildFormalDomainContext(String datasourceId, String displayName, String sourceType,
                                           String tenantId, String ownerId, SchemaSnapshot snapshot) {
        List<DatasetDefinition> datasets = new ArrayList<>();
        if (snapshot != null && snapshot.tables() != null) {
            for (TableMeta t : snapshot.tables()) {
                String dateCol = t.columns().stream()
                        .filter(c -> isDateColumnName(c.name()) || isDateType(c.dataType()))
                        .map(ColumnMeta::name).findFirst().orElse(null);
                List<DatasetDefinition.ColumnDefinition> cols = t.columns().stream()
                        .map(c -> {
                            StringBuilder desc = new StringBuilder();
                            if (c.comment() != null && !c.comment().isBlank()) desc.append(c.comment());
                            if (c.minDate() != null && c.maxDate() != null) {
                                if (!desc.isEmpty()) desc.append(" | ");
                                desc.append("dateRange=").append(c.minDate()).append("..").append(c.maxDate());
                            }
                            if (!c.sampleValues().isEmpty()) {
                                if (!desc.isEmpty()) desc.append(" | ");
                                desc.append("values=").append(c.sampleValues());
                            }
                            return new DatasetDefinition.ColumnDefinition(
                                    c.name(), c.dataType(), desc.toString(), true,
                                    !isNumericType(c.dataType()), c.sampleValues());
                        }).toList();
                String tDesc = (t.comment() == null || t.comment().isBlank() ? "Table " + t.tableName() : t.comment())
                        + " (rows=" + t.rowCount() + ")";
                datasets.add(new DatasetDefinition(
                        t.tableName(), t.tableName(), sourceType.toLowerCase(Locale.ROOT), tDesc,
                        dateCol, "yyyy-MM-dd", null, 3650, false, true, cols));
            }
        }

        List<SemanticItemView> confirmed = listSemanticItems(datasourceId, tenantId, ownerId).stream()
                .filter(i -> "CONFIRMED".equals(i.status()))
                .toList();

        List<MetricDefinition> metrics = new ArrayList<>();
        List<KnowledgeDocument> docs = new ArrayList<>();
        List<String> relationLines = new ArrayList<>();
        List<String> ruleLines = new ArrayList<>();
        List<DimensionDefinition> dimensions = new ArrayList<>();

        for (SemanticItemView item : confirmed) {
            Map<String, Object> p = item.payload();
            switch (item.itemType()) {
                case "METRIC" -> {
                    String expr = String.valueOf(p.getOrDefault("expression", ""));
                    String unit = String.valueOf(p.getOrDefault("unit", "NUMBER"));
                    String desc = String.valueOf(p.getOrDefault("description", ""));
                    String tbl = String.valueOf(p.getOrDefault("tableName", ""));
                    metrics.add(new MetricDefinition(
                            item.itemId(), item.name(), desc, tbl, expr, unit,
                            expr.toUpperCase(Locale.ROOT).contains("/") ? "RATIO" : "SUM",
                            !expr.toUpperCase(Locale.ROOT).contains("/"),
                            List.of(item.name())));
                }
                case "RELATION" -> {
                    String join = String.valueOf(p.getOrDefault("joinCondition", item.name()));
                    String desc = String.valueOf(p.getOrDefault("description", ""));
                    relationLines.add("- " + join + (desc.isBlank() ? "" : " (" + desc + ")"));
                }
                case "ENTITY" -> {
                    String desc = String.valueOf(p.getOrDefault("description", item.name()));
                    docs.add(new KnowledgeDocument(item.itemId(), datasourceId, "业务实体: " + item.name(),
                            "entity", desc, List.of("entity")));
                }
                case "RULE" -> {
                    String desc = String.valueOf(p.getOrDefault("description", p.getOrDefault("expression", item.name())));
                    ruleLines.add("- " + item.name() + ": " + desc);
                }
            }
        }

        Map<String, String> domainPrompts = new LinkedHashMap<>();
        if (!relationLines.isEmpty()) {
            domainPrompts.put("confirmed_table_relationships",
                    "Use these confirmed table join relationships:\n" + String.join("\n", relationLines));
        }
        if (!ruleLines.isEmpty()) {
            domainPrompts.put("confirmed_business_rules",
                    "Follow these confirmed business metric rules:\n" + String.join("\n", ruleLines));
        }
        domainPrompts.put("sql_dialect_rules",
                "Target engine=" + sourceType + ". Always write read-only SELECT/WITH with explicit column names (never SELECT *) and LIMIT.");

        return new DomainContext(
                datasourceId,
                displayName,
                "用户接入数据源（" + sourceType + "），已确认 " + confirmed.size() + " 条业务语义定义。",
                "UTC",
                datasets,
                metrics,
                List.of(),
                dimensions,
                List.of(),
                docs,
                domainPrompts
        );
    }

    private SemanticItemView findSemanticItem(String datasourceId, String tenantId, String ownerId, String itemId) {
        return db.query("""
                SELECT item_id, datasource_id, item_type, name, status, confidence,
                       source_origin, payload_json, created_at, updated_at
                FROM agent_semantic_item
                WHERE item_id = ? AND datasource_id = ? AND tenant_id = ? AND owner_id = ?
                """, (rs, i) -> mapSemanticItem(rs), itemId, datasourceId, tenantId, ownerId)
                .stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Semantic item not found: " + itemId));
    }

    private SemanticItemView mapSemanticItem(ResultSet rs) throws SQLException {
        return new SemanticItemView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getDouble(6), rs.getString(7),
                readMap(rs.getString(8)),
                rs.getTimestamp(9).toInstant(), rs.getTimestamp(10).toInstant()
        );
    }

    private static long safeCountRows(Connection conn, String tableName) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException ex) {
            return 0L;
        }
    }

    private static List<List<Object>> safeSampleRows(Connection conn, String tableName, List<String> cols) {
        List<List<Object>> rows = new ArrayList<>();
        String colList = String.join(", ", cols);
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            st.setMaxRows(5);
            try (ResultSet rs = st.executeQuery("SELECT " + colList + " FROM " + tableName + " LIMIT 5")) {
                while (rs.next()) {
                    List<Object> row = new ArrayList<>(cols.size());
                    for (int i = 1; i <= cols.size(); i++) {
                        Object v = rs.getObject(i);
                        row.add(v == null ? null : String.valueOf(v));
                    }
                    rows.add(row);
                }
            }
        } catch (SQLException ignored) {}
        return rows;
    }

    private static String[] safeDateBounds(Connection conn, String tableName, String col) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery("SELECT MIN(" + col + "), MAX(" + col + ") FROM " + tableName)) {
                if (rs.next()) {
                    Object a = rs.getObject(1), b = rs.getObject(2);
                    return new String[]{a == null ? null : String.valueOf(a), b == null ? null : String.valueOf(b)};
                }
            }
        } catch (SQLException ignored) {}
        return new String[]{null, null};
    }

    private static List<String> safeDistinctValues(Connection conn, String tableName, String col) {
        List<String> out = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            st.setMaxRows(12);
            try (ResultSet rs = st.executeQuery("SELECT DISTINCT " + col + " FROM " + tableName + " WHERE " + col + " IS NOT NULL LIMIT 12")) {
                while (rs.next()) {
                    String s = rs.getString(1);
                    if (s != null && !s.isBlank()) out.add(s);
                }
            }
        } catch (SQLException ignored) {}
        return out.size() <= 12 ? out : List.of();
    }

    private static String inferEntityRole(TableMeta t) {
        String n = t.tableName().toLowerCase(Locale.ROOT);
        if (n.contains("order_item") || n.contains("line_item") || n.contains("order_detail")) return "ORDER_ITEM";
        if (n.contains("order") || n.contains("sale") || n.contains("transaction")) return "ORDER";
        if (n.contains("user") || n.contains("customer") || n.contains("member") || n.contains("account")) return "USER";
        if (n.contains("product") || n.contains("sku") || n.contains("item") || n.contains("catalog") || n.contains("goods")) return "PRODUCT";
        if (n.contains("payment") || n.contains("settlement") || n.contains("billing")) return "PAYMENT";
        if (n.contains("traffic") || n.contains("channel") || n.contains("visit") || n.contains("session") || n.contains("campaign")) return "TRAFFIC";
        if (n.contains("refund") || n.contains("return")) return "REFUND";
        if (n.contains("subscrip")) return "SUBSCRIPTION";
        boolean hasDate = t.columns().stream().anyMatch(c -> isDateColumnName(c.name()));
        boolean hasNumeric = t.columns().stream().anyMatch(c -> isNumericType(c.dataType()) && !c.name().endsWith("_id"));
        return (hasDate && hasNumeric) ? "FACT" : "DIMENSION";
    }

    private static String inferEntityLabel(TableMeta t, String role) {
        return switch (role) {
            case "USER" -> "用户实体";
            case "ORDER" -> "订单实体";
            case "ORDER_ITEM" -> "订单明细实体";
            case "PRODUCT" -> "商品实体";
            case "PAYMENT" -> "支付实体";
            case "TRAFFIC" -> "流量/渠道实体";
            case "REFUND" -> "退款实体";
            case "SUBSCRIPTION" -> "订阅实体";
            case "FACT" -> "业务事实表";
            default -> "业务维度表";
        };
    }

    private static List<String> inferKeyColumns(TableMeta t) {
        if (!t.primaryKeys().isEmpty()) return t.primaryKeys();
        return t.columns().stream()
                .map(ColumnMeta::name)
                .filter(c -> c.equals("id") || c.endsWith("_id"))
                .limit(4).toList();
    }

    private static Optional<ColumnMeta> findFirstColumn(TableMeta t, String... candidates) {
        for (String cand : candidates) {
            for (ColumnMeta c : t.columns()) {
                if (c.name().equalsIgnoreCase(cand)) return Optional.of(c);
            }
        }
        for (String cand : candidates) {
            for (ColumnMeta c : t.columns()) {
                if (c.name().toLowerCase(Locale.ROOT).contains(cand)) return Optional.of(c);
            }
        }
        return Optional.empty();
    }

    private static String detectPaidFilter(ColumnMeta statusCol) {
        for (String v : statusCol.sampleValues()) {
            String u = v.toUpperCase(Locale.ROOT);
            if ("PAID".equals(u) || "COMPLETED".equals(u) || "SUCCESS".equals(u) || "ACTIVE".equals(u)) {
                return statusCol.name() + " = '" + v.replace("'", "''") + "'";
            }
        }
        return "";
    }

    private static boolean hasRefundValue(ColumnMeta statusCol) {
        return statusCol.sampleValues().stream()
                .anyMatch(v -> v.toUpperCase(Locale.ROOT).contains("REFUND") || v.toUpperCase(Locale.ROOT).contains("RETURN"));
    }

    private static boolean isDateColumnName(String col) {
        String l = col.toLowerCase(Locale.ROOT);
        return l.contains("date") || l.equals("day") || l.endsWith("_day") || l.endsWith("_at") || l.contains("time");
    }

    private static boolean isDateType(String type) {
        String u = type == null ? "" : type.toUpperCase(Locale.ROOT);
        return u.contains("DATE") || u.contains("TIME");
    }

    private static boolean isNumericType(String type) {
        String u = type == null ? "" : type.toUpperCase(Locale.ROOT);
        return u.contains("INT") || u.contains("DOUBLE") || u.contains("FLOAT")
                || u.contains("DEC") || u.contains("NUM") || u.contains("REAL");
    }

    private static boolean isCategoricalCandidate(String name, String type) {
        if (isNumericType(type)) return false;
        String l = name.toLowerCase(Locale.ROOT);
        if (l.endsWith("_id") || l.equals("id") || l.contains("email") || l.contains("name") && l.contains("user")) return false;
        return l.contains("status") || l.contains("channel") || l.contains("category") || l.contains("region")
                || l.contains("tier") || l.contains("type") || l.contains("country") || l.contains("source")
                || l.contains("plan") || l.contains("segment") || l.contains("brand") || l.contains("city");
    }

    private static String singularize(String name) {
        if (name.endsWith("ies") && name.length() > 4) return name.substring(0, name.length() - 3) + "y";
        if (name.endsWith("s") && name.length() > 2) return name.substring(0, name.length() - 1);
        return name;
    }

    private static String normalizeItemType(String raw) {
        if (raw == null || raw.isBlank()) return "METRIC";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ENTITY", "RELATION", "METRIC", "RULE").contains(u))
            throw new IllegalArgumentException("Unsupported semantic itemType: " + raw);
        return u;
    }

    private static String normalizeStatus(String raw) {
        String u = raw == null ? "CANDIDATE" : raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("CANDIDATE", "CONFIRMED", "REJECTED").contains(u))
            throw new IllegalArgumentException("Unsupported semantic status: " + raw);
        return u;
    }

    private Map<String, Object> readMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try { return json.readValue(raw, new TypeReference<Map<String, Object>>() {}); }
        catch (Exception ex) { return Map.of(); }
    }

    private String writeJson(Object obj) {
        try { return json.writeValueAsString(obj); }
        catch (Exception ex) { throw new IllegalStateException("JSON serialization failed", ex); }
    }
}
