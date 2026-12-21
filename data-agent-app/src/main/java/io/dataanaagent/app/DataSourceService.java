package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.dataanaagent.examples.DomainRoutedSqlTool;
import io.dataanaagent.plugins.tool.csv.CsvH2TableLoader;
import io.dataanaagent.runtime.coordinator.AgentRuntime;
import io.dataanaagent.spi.domain.AnalysisStrategy;
import io.dataanaagent.spi.domain.DomainContext;
import io.dataanaagent.spi.domain.DomainProvider;
import io.dataanaagent.spi.tool.AgentTool;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Data Source Management Center:
 * - P0 support for MySQL, PostgreSQL, and single/multi-file CSV (imported into isolated read-only H2 databases);
 * - Strict read-only connection settings, connection timeouts, credential encryption/masking, and JDBC URL safety checks;
 * - Dynamic registration into AgentRuntime & DomainRoutedSqlTool with strict tenant/owner isolation.
 */
@Service
class DataSourceService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(DataSourceService.class);
    private static final Set<String> BUILTIN_DOMAINS = Set.of("ecommerce", "saas");

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final SecretCipher cipher;
    private final AgentSettings settings;
    private final Clock clock;
    private final DatabaseUnderstandingService understanding;
    private final AgentRuntime runtime;
    private final DomainRoutedSqlTool sqlTool;

    private final Map<String, DataSource> livePools = new ConcurrentHashMap<>();
    private final Map<String, String> ownerIndex = new ConcurrentHashMap<>(); // datasourceId -> "tenant::owner"

    DataSourceService(JdbcTemplate db, ObjectMapper json, SecretCipher cipher, AgentSettings settings,
                      Clock clock, DatabaseUnderstandingService understanding,
                      AgentRuntime runtime, AgentTool sql) {
        this.db = db;
        this.json = json;
        this.cipher = cipher;
        this.settings = settings;
        this.clock = clock;
        this.understanding = understanding;
        this.runtime = runtime;
        this.sqlTool = (DomainRoutedSqlTool) sql;
    }

    record DataSourceView(
            String datasourceId,
            String name,
            String sourceType,
            String host,
            Integer port,
            String databaseName,
            String username,
            String passwordMasked,
            String status,
            String lastError,
            int tableCount,
            int columnCount,
            long rowCount,
            int fileCount,
            boolean builtin,
            Instant createdAt,
            Instant updatedAt
    ) {}

    private record StoredDataSource(
            DataSourceView view,
            String tenantId,
            String ownerId,
            String jdbcUrl,
            String passwordEncrypted,
            String storagePath,
            String metadataJson
    ) {}

    record CreateJdbcRequest(
            String name,
            String sourceType,
            String host,
            Integer port,
            String databaseName,
            String username,
            String password,
            String jdbcUrl
    ) {}

    record CsvFilePayload(String fileName, String content) {}

    record CreateCsvJsonRequest(String name, List<CsvFilePayload> files) {}

    record ConnectionTestView(boolean ok, long latencyMs, String message) {}

    record SemanticCenterView(
            DataSourceView datasource,
            DatabaseUnderstandingService.SchemaSnapshot schema,
            List<DatabaseUnderstandingService.SemanticItemView> items
    ) {}

    @EventListener(ApplicationReadyEvent.class)
    void restorePersistedDataSources() {
        List<StoredDataSource> all = db.query("""
                SELECT datasource_id, tenant_id, owner_id, name, source_type, host, port,
                       database_name, jdbc_url, username, password_encrypted, password_masked,
                       storage_path, status, last_error, table_count, column_count, row_count,
                       file_count, metadata_json, created_at, updated_at
                FROM agent_datasource ORDER BY created_at ASC
                """, (rs, i) -> mapStored(rs));
        for (StoredDataSource s : all) {
            ownerIndex.put(s.view().datasourceId(), s.tenantId() + "::" + s.ownerId());
            try {
                if ("CSV".equalsIgnoreCase(s.view().sourceType()) && s.storagePath() != null && !s.storagePath().isBlank()) {
                    Path dir = Path.of(s.storagePath());
                    if (Files.isDirectory(dir)) {
                        DataSource ds = CsvH2TableLoader.loadDirectory(dir);
                        registerLive(s, ds);
                    }
                } else if ("CONNECTED".equalsIgnoreCase(s.view().status())) {
                    DataSource ds = createJdbcPool(s);
                    registerLive(s, ds);
                }
            } catch (Exception ex) {
                log.warn("Failed restoring datasource {}: {}", s.view().datasourceId(), ex.getMessage());
            }
        }
    }

    /**
     * Checks whether (tenant, owner) is permitted to access the given domainId/datasourceId.
     * Built-in example domains are accessible to all authenticated accounts; user datasources are strictly owner-isolated.
     */
    boolean canAccessDomain(String tenantId, String ownerId, String domainId) {
        if (domainId == null || BUILTIN_DOMAINS.contains(domainId)) return true;
        String ownerKey = ownerIndex.get(domainId);
        if (ownerKey == null) {
            // Double-check DB in case not cached
            List<String> rows = db.query(
                    "SELECT tenant_id || '::' || owner_id FROM agent_datasource WHERE datasource_id = ?",
                    (rs, i) -> rs.getString(1), domainId);
            if (rows.isEmpty()) return false;
            ownerKey = rows.get(0);
            ownerIndex.put(domainId, ownerKey);
        }
        return ownerKey.equals(tenantId + "::" + ownerId);
    }

    List<DataSourceView> listForUser(AgentSettings.Account account) {
        List<DataSourceView> out = new ArrayList<>();
        out.add(new DataSourceView("ecommerce", "电商交易（示例）", "BUILTIN", null, null, "ecommerce",
                null, "", "CONNECTED", null, 4, 20, 0, 4, true, null, null));
        out.add(new DataSourceView("saas", "SaaS 订阅（示例）", "BUILTIN", null, null, "saas",
                null, "", "CONNECTED", null, 2, 12, 0, 2, true, null, null));
        db.query("""
                SELECT datasource_id, tenant_id, owner_id, name, source_type, host, port,
                       database_name, jdbc_url, username, password_encrypted, password_masked,
                       storage_path, status, last_error, table_count, column_count, row_count,
                       file_count, metadata_json, created_at, updated_at
                FROM agent_datasource
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC
                """, rs -> { out.add(mapStored(rs).view()); }, account.tenant(), account.name());
        return out;
    }

    ConnectionTestView testJdbcConnection(CreateJdbcRequest req) {
        String sourceType = normalizeJdbcType(req.sourceType());
        String jdbcUrl = buildSafeJdbcUrl(sourceType, req.host(), req.port(), req.databaseName(), req.jdbcUrl());
        return probeJdbc(jdbcUrl, req.username(), req.password());
    }

    ConnectionTestView testExisting(AgentSettings.Account account, String datasourceId) {
        StoredDataSource stored = loadOwned(account, datasourceId);
        if ("CSV".equalsIgnoreCase(stored.view().sourceType())) {
            boolean live = livePools.containsKey(datasourceId);
            return new ConnectionTestView(live, 1L, live ? "CSV 隔离查询引擎就绪" : "CSV 数据源未加载");
        }
        String password = stored.passwordEncrypted() == null || stored.passwordEncrypted().isEmpty()
                ? "" : cipher.decrypt(stored.passwordEncrypted());
        ConnectionTestView res = probeJdbc(stored.jdbcUrl(), stored.view().username(), password);
        db.update("UPDATE agent_datasource SET status = ?, last_error = ?, updated_at = ? WHERE datasource_id = ?",
                res.ok() ? "CONNECTED" : "ERROR",
                res.ok() ? null : truncate(SecretCipher.redactText(res.message()), 500),
                Timestamp.from(clock.instant()), datasourceId);
        return res;
    }

    SemanticCenterView createJdbcDataSource(AgentSettings.Account account, CreateJdbcRequest req) {
        if (req == null || req.name() == null || req.name().isBlank())
            throw new IllegalArgumentException("数据源名称不能为空");
        String sourceType = normalizeJdbcType(req.sourceType());
        String jdbcUrl = buildSafeJdbcUrl(sourceType, req.host(), req.port(), req.databaseName(), req.jdbcUrl());
        String id = "ds_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String rawPass = req.password() == null ? "" : req.password();
        String encPass = rawPass.isEmpty() ? "" : cipher.encrypt(rawPass);
        String maskedPass = rawPass.isEmpty() ? "" : SecretCipher.mask(rawPass);
        int port = req.port() != null ? req.port() : ("MYSQL".equals(sourceType) ? 3306 : 5432);
        Instant now = clock.instant();

        ConnectionTestView test = probeJdbc(jdbcUrl, req.username(), rawPass);
        String status = test.ok() ? "CONNECTED" : "ERROR";
        String lastError = test.ok() ? null : truncate(SecretCipher.redactText(test.message()), 500);

        db.update("""
                INSERT INTO agent_datasource (
                    datasource_id, tenant_id, owner_id, name, source_type, host, port,
                    database_name, jdbc_url, username, password_encrypted, password_masked,
                    status, last_error, table_count, column_count, row_count, file_count,
                    created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,0,0,?,?)
                """,
                id, account.tenant(), account.name(), req.name().trim(), sourceType,
                req.host() == null ? "" : req.host().trim(), port,
                req.databaseName() == null ? "" : req.databaseName().trim(),
                jdbcUrl, req.username() == null ? "" : req.username().trim(),
                encPass, maskedPass, status, lastError, Timestamp.from(now), Timestamp.from(now));

        ownerIndex.put(id, account.tenant() + "::" + account.name());
        StoredDataSource stored = loadOwned(account, id);
        if (test.ok()) {
            return inspectAndRegister(account, stored, createJdbcPool(stored));
        }
        return new SemanticCenterView(stored.view(), new DatabaseUnderstandingService.SchemaSnapshot(List.of(), 0, 0, 0), List.of());
    }

    SemanticCenterView createCsvDataSource(AgentSettings.Account account, String name, Map<String, String> files) throws IOException {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("CSV 数据源名称不能为空");
        if (files == null || files.isEmpty()) throw new IllegalArgumentException("至少需要上传一个 CSV 文件");

        String id = "ds_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path dir = settings.directory().resolve("var").resolve("datasources").resolve(id);
        Files.createDirectories(dir);

        int fileCount = 0;
        for (var entry : files.entrySet()) {
            String rawName = entry.getKey() == null ? "table_" + (++fileCount) + ".csv" : entry.getKey();
            String base = Path.of(rawName).getFileName().toString();
            if (!base.toLowerCase(Locale.ROOT).endsWith(".csv")) base = base + ".csv";
            String safeBase = CsvH2TableLoader.sanitizeIdentifier(base.substring(0, base.length() - 4)) + ".csv";
            Files.writeString(dir.resolve(safeBase), entry.getValue() == null ? "" : entry.getValue(), StandardCharsets.UTF_8);
            fileCount++;
        }

        DataSource ds = CsvH2TableLoader.loadDirectory(dir);
        Instant now = clock.instant();
        db.update("""
                INSERT INTO agent_datasource (
                    datasource_id, tenant_id, owner_id, name, source_type, storage_path,
                    status, table_count, column_count, row_count, file_count, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,'CONNECTED',0,0,0,?,?,?)
                """,
                id, account.tenant(), account.name(), name.trim(), "CSV", dir.toAbsolutePath().toString(),
                fileCount, Timestamp.from(now), Timestamp.from(now));

        ownerIndex.put(id, account.tenant() + "::" + account.name());
        StoredDataSource stored = loadOwned(account, id);
        return inspectAndRegister(account, stored, ds);
    }

    SemanticCenterView refreshMetadata(AgentSettings.Account account, String datasourceId) throws IOException {
        StoredDataSource stored = loadOwned(account, datasourceId);
        DataSource ds = livePools.get(datasourceId);
        if (ds == null) {
            if ("CSV".equalsIgnoreCase(stored.view().sourceType())) {
                ds = CsvH2TableLoader.loadDirectory(Path.of(stored.storagePath()));
            } else {
                ConnectionTestView probe = testExisting(account, datasourceId);
                if (!probe.ok()) {
                    throw new IllegalStateException("数据源连接失败：" + probe.message());
                }
                ds = createJdbcPool(stored);
            }
        }
        return inspectAndRegister(account, stored, ds);
    }

    SemanticCenterView getSemanticCenter(AgentSettings.Account account, String datasourceId) {
        StoredDataSource stored = loadOwned(account, datasourceId);
        DatabaseUnderstandingService.SchemaSnapshot schema = readSchemaSnapshot(stored.metadataJson());
        List<DatabaseUnderstandingService.SemanticItemView> items =
                understanding.listSemanticItems(datasourceId, account.tenant(), account.name());
        return new SemanticCenterView(stored.view(), schema, items);
    }

    DatabaseUnderstandingService.SemanticItemView addSemanticItem(AgentSettings.Account account, String datasourceId,
                                                                  DatabaseUnderstandingService.SemanticUpsertRequest req) {
        loadOwned(account, datasourceId);
        return understanding.createUserSemanticItem(datasourceId, account.tenant(), account.name(), req);
    }

    DatabaseUnderstandingService.SemanticItemView updateSemanticItem(AgentSettings.Account account, String datasourceId,
                                                                     String itemId,
                                                                     DatabaseUnderstandingService.SemanticUpsertRequest req) {
        loadOwned(account, datasourceId);
        return understanding.updateSemanticItem(datasourceId, account.tenant(), account.name(), itemId, req);
    }

    int confirmSemanticItems(AgentSettings.Account account, String datasourceId, List<String> itemIds) {
        loadOwned(account, datasourceId);
        return understanding.confirmCandidates(datasourceId, account.tenant(), account.name(), itemIds);
    }

    void deleteDataSource(AgentSettings.Account account, String datasourceId) {
        StoredDataSource stored = loadOwned(account, datasourceId);
        understanding.deleteByDatasource(datasourceId, account.tenant(), account.name());
        db.update("DELETE FROM agent_datasource WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ?",
                datasourceId, account.tenant(), account.name());
        ownerIndex.remove(datasourceId);
        runtime.unregisterDomain(datasourceId);
        sqlTool.unregisterDomainDataSource(datasourceId);
        DataSource pool = livePools.remove(datasourceId);
        if (pool instanceof AutoCloseable closeable) {
            try { closeable.close(); } catch (Exception ignored) {}
        }
        if ("CSV".equalsIgnoreCase(stored.view().sourceType()) && stored.storagePath() != null) {
            try {
                Path dir = Path.of(stored.storagePath());
                if (Files.isDirectory(dir)) {
                    try (var s = Files.walk(dir)) {
                        s.sorted(Comparator.reverseOrder()).forEach(p -> {
                            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                        });
                    }
                }
            } catch (IOException ignored) {}
        }
    }

    private SemanticCenterView inspectAndRegister(AgentSettings.Account account, StoredDataSource stored, DataSource ds) {
        String id = stored.view().datasourceId();
        try {
            DatabaseUnderstandingService.SchemaSnapshot snap = understanding.inspectSchema(ds, stored.view().sourceType());
            db.update("""
                    UPDATE agent_datasource
                    SET status = 'CONNECTED', last_error = NULL, table_count = ?, column_count = ?,
                        row_count = ?, metadata_json = ?, updated_at = ?
                    WHERE datasource_id = ?
                    """,
                    snap.tableCount(), snap.columnCount(), snap.totalRowCount(),
                    writeJson(snap), Timestamp.from(clock.instant()), id);

            StoredDataSource refreshed = loadOwned(account, id);
            registerLive(refreshed, ds);
            List<DatabaseUnderstandingService.SemanticItemView> items =
                    understanding.runAutoUnderstanding(id, account.tenant(), account.name(), snap);
            return new SemanticCenterView(refreshed.view(), snap, items);
        } catch (SQLException ex) {
            String err = truncate(SecretCipher.redactText(ex.getMessage()), 500);
            db.update("UPDATE agent_datasource SET status = 'ERROR', last_error = ?, updated_at = ? WHERE datasource_id = ?",
                    err, Timestamp.from(clock.instant()), id);
            throw new IllegalStateException("读取数据源元数据失败：" + err, ex);
        }
    }

    private void registerLive(StoredDataSource stored, DataSource ds) {
        String id = stored.view().datasourceId();
        DataSource prev = livePools.put(id, ds);
        if (prev != null && prev != ds && prev instanceof AutoCloseable c) {
            try { c.close(); } catch (Exception ignored) {}
        }
        String engine = "CSV".equalsIgnoreCase(stored.view().sourceType()) ? "h2" : stored.view().sourceType().toLowerCase(Locale.ROOT);
        sqlTool.registerDomainDataSource(id, engine, ds, 500, 15);
        runtime.registerDomain(new DynamicDataSourceDomainProvider(id, stored.tenantId(), stored.ownerId()));
    }

    private final class DynamicDataSourceDomainProvider implements DomainProvider {
        private final String datasourceId;
        private final String tenantId;
        private final String ownerId;

        DynamicDataSourceDomainProvider(String datasourceId, String tenantId, String ownerId) {
            this.datasourceId = datasourceId;
            this.tenantId = tenantId;
            this.ownerId = ownerId;
        }

        @Override public String domainId() { return datasourceId; }

        @Override
        public DomainContext loadContext(String tenant, String projectId) {
            List<StoredDataSource> rows = db.query("""
                    SELECT datasource_id, tenant_id, owner_id, name, source_type, host, port,
                           database_name, jdbc_url, username, password_encrypted, password_masked,
                           storage_path, status, last_error, table_count, column_count, row_count,
                           file_count, metadata_json, created_at, updated_at
                    FROM agent_datasource WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ?
                    """, (rs, i) -> mapStored(rs), datasourceId, tenantId, ownerId);
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("Datasource not found: " + datasourceId);
            }
            StoredDataSource s = rows.get(0);
            DatabaseUnderstandingService.SchemaSnapshot snap = readSchemaSnapshot(s.metadataJson());
            return understanding.buildFormalDomainContext(
                    datasourceId, s.view().name(), s.view().sourceType(), tenantId, ownerId, snap);
        }

        @Override public List<AnalysisStrategy> strategies() { return List.of(); }
    }

    Optional<DomainContext> buildFormalContextIfPresent(String datasourceId) {
        List<StoredDataSource> rows = db.query("""
                SELECT datasource_id, tenant_id, owner_id, name, source_type, host, port,
                       database_name, jdbc_url, username, password_encrypted, password_masked,
                       storage_path, status, last_error, table_count, column_count, row_count,
                       file_count, metadata_json, created_at, updated_at
                FROM agent_datasource WHERE datasource_id = ?
                """, (rs, i) -> mapStored(rs), datasourceId);
        if (rows.isEmpty()) return Optional.empty();
        StoredDataSource s = rows.get(0);
        DatabaseUnderstandingService.SchemaSnapshot snap = readSchemaSnapshot(s.metadataJson());
        return Optional.of(understanding.buildFormalDomainContext(
                datasourceId, s.view().name(), s.view().sourceType(), s.tenantId(), s.ownerId(), snap));
    }

    private DataSource createJdbcPool(StoredDataSource s) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(s.jdbcUrl());
        if (s.view().username() != null) cfg.setUsername(s.view().username());
        String pass = s.passwordEncrypted() == null || s.passwordEncrypted().isEmpty()
                ? "" : cipher.decrypt(s.passwordEncrypted());
        cfg.setPassword(pass);
        cfg.setReadOnly(true);
        cfg.setMaximumPoolSize(4);
        cfg.setMinimumIdle(0);
        cfg.setConnectionTimeout(5000);
        cfg.setIdleTimeout(60_000);
        cfg.setPoolName("ds-" + s.view().datasourceId());
        return new HikariDataSource(cfg);
    }

    private ConnectionTestView probeJdbc(String jdbcUrl, String username, String password) {
        long start = System.currentTimeMillis();
        Properties props = new Properties();
        if (username != null) props.setProperty("user", username);
        if (password != null) props.setProperty("password", password);
        DriverManager.setLoginTimeout(5);
        try (Connection conn = DriverManager.getConnection(jdbcUrl, props)) {
            try { conn.setReadOnly(true); } catch (SQLException ignored) {}
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(5);
                try (ResultSet rs = st.executeQuery("SELECT 1")) {
                    rs.next();
                }
            }
            return new ConnectionTestView(true, System.currentTimeMillis() - start, "数据库连接成功（只读模式已验证）");
        } catch (SQLException ex) {
            return new ConnectionTestView(false, System.currentTimeMillis() - start,
                    "连接失败：" + SecretCipher.redactText(ex.getMessage()));
        }
    }

    static String buildSafeJdbcUrl(String sourceType, String host, Integer port, String databaseName, String rawJdbcUrl) {
        String forbidden = "(?i).*(autoDeserialize|allowLoadLocalInfile|allowUrlInLocalInfile|queryInterceptors|socketFactory|sslfactory|init=|RUNSCRIPT).*";
        if (rawJdbcUrl != null && !rawJdbcUrl.isBlank()) {
            String trimmed = rawJdbcUrl.trim();
            if (trimmed.matches(forbidden)) {
                throw new IllegalArgumentException("JDBC URL 包含被安全策略拦截的高危参数");
            }
            if ("MYSQL".equals(sourceType) && !trimmed.startsWith("jdbc:mysql://"))
                throw new IllegalArgumentException("MySQL JDBC URL 必须以 jdbc:mysql:// 开头");
            if ("POSTGRESQL".equals(sourceType) && !trimmed.startsWith("jdbc:postgresql://"))
                throw new IllegalArgumentException("PostgreSQL JDBC URL 必须以 jdbc:postgresql:// 开头");
            return trimmed;
        }
        if (host == null || host.isBlank()) throw new IllegalArgumentException("主机地址（host）不能为空");
        if (databaseName == null || databaseName.isBlank()) throw new IllegalArgumentException("数据库名称不能为空");
        String h = host.trim();
        String dbName = databaseName.trim();
        if (!h.matches("[A-Za-z0-9._\\-:\\[\\]]+") || !dbName.matches("[A-Za-z0-9_\\-]+")) {
            throw new IllegalArgumentException("主机地址或数据库名称包含非法字符");
        }
        int p = port != null ? port : ("MYSQL".equals(sourceType) ? 3306 : 5432);
        if (p <= 0 || p > 65535) throw new IllegalArgumentException("端口号超出范围 (1-65535)");
        if ("MYSQL".equals(sourceType)) {
            return "jdbc:mysql://" + h + ":" + p + "/" + dbName
                    + "?connectTimeout=5000&socketTimeout=15000&useSSL=false&allowPublicKeyRetrieval=true&allowLoadLocalInfile=false";
        }
        return "jdbc:postgresql://" + h + ":" + p + "/" + dbName
                + "?connectTimeout=5&socketTimeout=15&readOnly=true";
    }

    private StoredDataSource loadOwned(AgentSettings.Account account, String datasourceId) {
        return db.query("""
                SELECT datasource_id, tenant_id, owner_id, name, source_type, host, port,
                       database_name, jdbc_url, username, password_encrypted, password_masked,
                       storage_path, status, last_error, table_count, column_count, row_count,
                       file_count, metadata_json, created_at, updated_at
                FROM agent_datasource WHERE datasource_id = ? AND tenant_id = ? AND owner_id = ?
                """, (rs, i) -> mapStored(rs), datasourceId, account.tenant(), account.name())
                .stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Datasource not found: " + datasourceId));
    }

    private static StoredDataSource mapStored(ResultSet rs) throws SQLException {
        Integer port = rs.getObject(7) == null ? null : rs.getInt(7);
        DataSourceView view = new DataSourceView(
                rs.getString(1), rs.getString(4), rs.getString(5), rs.getString(6), port,
                rs.getString(8), rs.getString(10), rs.getString(12) == null ? "" : rs.getString(12),
                rs.getString(14), rs.getString(15), rs.getInt(16), rs.getInt(17),
                rs.getLong(18), rs.getInt(19), false,
                rs.getTimestamp(21).toInstant(), rs.getTimestamp(22).toInstant()
        );
        return new StoredDataSource(view, rs.getString(2), rs.getString(3), rs.getString(9),
                rs.getString(11), rs.getString(13), rs.getString(20));
    }

    private static String normalizeJdbcType(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("数据源类型不能为空");
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("MYSQL".equals(u) || "POSTGRESQL".equals(u)) return u;
        if ("POSTGRES".equals(u) || "PG".equals(u)) return "POSTGRESQL";
        throw new IllegalArgumentException("仅支持 MYSQL、POSTGRESQL 或 CSV 数据源类型");
    }

    private DatabaseUnderstandingService.SchemaSnapshot readSchemaSnapshot(String raw) {
        if (raw == null || raw.isBlank()) {
            return new DatabaseUnderstandingService.SchemaSnapshot(List.of(), 0, 0, 0);
        }
        try {
            return json.readValue(raw, DatabaseUnderstandingService.SchemaSnapshot.class);
        } catch (Exception ex) {
            return new DatabaseUnderstandingService.SchemaSnapshot(List.of(), 0, 0, 0);
        }
    }

    private String writeJson(Object obj) {
        try { return json.writeValueAsString(obj); }
        catch (Exception ex) { throw new IllegalStateException("JSON serialization failed", ex); }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    @Override
    public void close() {
        for (DataSource ds : livePools.values()) {
            if (ds instanceof AutoCloseable c) {
                try { c.close(); } catch (Exception ignored) {}
            }
        }
        livePools.clear();
    }
}
