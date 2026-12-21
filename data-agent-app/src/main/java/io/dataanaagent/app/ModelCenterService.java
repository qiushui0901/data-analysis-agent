package io.dataanaagent.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.model.ModelRegistry;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.model.RoutingPolicy;
import io.dataanaagent.examples.DemoModels;
import io.dataanaagent.plugins.model.OpenAiCompatibleModelProvider;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelCapabilities;
import io.dataanaagent.spi.model.ModelProvider;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import java.math.BigDecimal;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Model Management Center service:
 * - Tenant/owner-isolated CRUD for model configurations with AES-256-GCM encrypted API keys;
 * - Live HTTP connection & authentication testing;
 * - Task role routing (planning, sql, review, classification) with ordered fallback chains;
 * - Real-time per-owner ModelRegistry resolution without restart;
 * - Token usage and cost aggregation by model, task role, and Run.
 */
@Service
class ModelCenterService {

    static final List<String> ROLES = List.of("planning", "sql", "review", "classification");

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final SecretCipher cipher;
    private final AgentSettings settings;
    private final Clock clock;
    private final RunRepository runRepository;
    private final Map<String, ModelRegistry> ownerRegistryCache = new ConcurrentHashMap<>();
    private final AtomicLong policyCounter = new AtomicLong(1);

    ModelCenterService(JdbcTemplate db, ObjectMapper json, SecretCipher cipher,
                       AgentSettings settings, Clock clock, RunRepository runRepository,
                       ModelRouter router) {
        this.db = db;
        this.json = json;
        this.cipher = cipher;
        this.settings = settings;
        this.clock = clock;
        this.runRepository = runRepository;
        // Wire live per-run registry lookup so user-configured models take effect immediately without restart.
        router.setRunRegistryResolver(this::resolveRegistryForRun);
    }

    record ModelConfigView(
            String modelId,
            String displayName,
            String providerType,
            String baseUrl,
            String modelName,
            String apiKeyMasked,
            boolean hasApiKey,
            boolean enabled,
            boolean supportsStreaming,
            boolean supportsTools,
            boolean supportsJson,
            int maxContextTokens,
            int maxOutputTokens,
            int timeoutMs,
            BigDecimal inputPricePerM,
            BigDecimal outputPricePerM,
            String lastTestStatus,
            Long lastTestLatencyMs,
            String lastTestMessage,
            Instant createdAt,
            Instant updatedAt
    ) {}

    private record StoredModel(ModelConfigView view, String apiKeyEncrypted) {}

    record RoleBindingView(String roleName, String primaryModelId, List<String> fallbackModelIds, Instant updatedAt) {}

    record UpsertModelRequest(
            String displayName,
            String providerType,
            String baseUrl,
            String modelName,
            String apiKey,
            Boolean enabled,
            Boolean supportsStreaming,
            Boolean supportsTools,
            Boolean supportsJson,
            Integer maxContextTokens,
            Integer maxOutputTokens,
            Integer timeoutMs,
            BigDecimal inputPricePerM,
            BigDecimal outputPricePerM
    ) {}

    record RoleUpdateItem(String roleName, String primaryModelId, List<String> fallbackModelIds) {}

    record TestResultView(boolean ok, int httpStatus, long latencyMs, String resolvedModel, String message) {}

    record UsageBucketView(String key, long calls, long errors, long inputTokens, long outputTokens,
                           long totalTokens, BigDecimal estimatedCostUsd, double avgLatencyMs) {}

    record RunUsageView(String runId, String goal, String domainId, String state, long calls,
                        long inputTokens, long outputTokens, long totalTokens, BigDecimal estimatedCostUsd,
                        Instant createdAt) {}

    record UsageReportView(
            long totalCalls,
            long totalErrors,
            long totalInputTokens,
            long totalOutputTokens,
            long totalTokens,
            BigDecimal totalCostUsd,
            List<UsageBucketView> byModel,
            List<UsageBucketView> byRole,
            List<RunUsageView> byRun
    ) {}

    List<ModelConfigView> listModels(AgentSettings.Account account) {
        return loadStoredModels(account.tenant(), account.name()).stream().map(StoredModel::view).toList();
    }

    List<RoleBindingView> listRoles(AgentSettings.Account account) {
        Map<String, RoleBindingView> byRole = new LinkedHashMap<>();
        for (String role : ROLES) {
            byRole.put(role, new RoleBindingView(role, null, List.of(), null));
        }
        db.query("""
                SELECT role_name, primary_model_id, fallback_model_ids_json, updated_at
                FROM agent_model_role_binding WHERE tenant_id = ? AND owner_id = ?
                """, rs -> {
            String role = rs.getString(1);
            String primary = rs.getString(2);
            List<String> fallbacks = readStringList(rs.getString(3));
            Timestamp ts = rs.getTimestamp(4);
            byRole.put(role, new RoleBindingView(role, primary, fallbacks, ts == null ? null : ts.toInstant()));
        }, account.tenant(), account.name());
        return List.copyOf(byRole.values());
    }

    ModelConfigView createModel(AgentSettings.Account account, UpsertModelRequest req) {
        validateModelRequest(req, true);
        String id = "mdl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String providerType = normalizeProviderType(req.providerType());
        String rawKey = req.apiKey() == null ? "" : req.apiKey().trim();
        String encrypted = rawKey.isEmpty() ? "" : cipher.encrypt(rawKey);
        String masked = rawKey.isEmpty() ? "" : SecretCipher.mask(rawKey);
        Instant now = clock.instant();

        db.update("""
                INSERT INTO agent_model_config (
                    model_id, tenant_id, owner_id, display_name, provider_type, base_url, model_name,
                    api_key_encrypted, api_key_masked, enabled, supports_streaming, supports_tools,
                    supports_json, max_context_tokens, max_output_tokens, timeout_ms,
                    input_price_per_m, output_price_per_m, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id, account.tenant(), account.name(),
                req.displayName().trim(), providerType,
                normalizeBaseUrl(providerType, req.baseUrl()), req.modelName().trim(),
                encrypted, masked,
                req.enabled() == null || req.enabled(),
                req.supportsStreaming() == null || req.supportsStreaming(),
                req.supportsTools() == null || req.supportsTools(),
                req.supportsJson() == null || req.supportsJson(),
                clampInt(req.maxContextTokens(), 2048, 1_000_000, 32768),
                clampInt(req.maxOutputTokens(), 256, 65536, 4096),
                clampInt(req.timeoutMs(), 1000, 300_000, 30_000),
                nonNegativeDecimal(req.inputPricePerM(), BigDecimal.ONE),
                nonNegativeDecimal(req.outputPricePerM(), BigDecimal.valueOf(3)),
                Timestamp.from(now), Timestamp.from(now)
        );
        invalidateCache(account.tenant(), account.name());
        return getOwned(account, id).view();
    }

    ModelConfigView updateModel(AgentSettings.Account account, String modelId, UpsertModelRequest req) {
        StoredModel existing = getOwned(account, modelId);
        validateModelRequest(req, false);
        String providerType = normalizeProviderType(req.providerType() == null ? existing.view().providerType() : req.providerType());
        String rawKey = req.apiKey() == null ? "" : req.apiKey().trim();
        String encrypted = rawKey.isEmpty() ? existing.apiKeyEncrypted() : cipher.encrypt(rawKey);
        String masked = rawKey.isEmpty() ? existing.view().apiKeyMasked() : SecretCipher.mask(rawKey);
        Instant now = clock.instant();

        db.update("""
                UPDATE agent_model_config SET
                    display_name = ?, provider_type = ?, base_url = ?, model_name = ?,
                    api_key_encrypted = ?, api_key_masked = ?, enabled = ?, supports_streaming = ?,
                    supports_tools = ?, supports_json = ?, max_context_tokens = ?, max_output_tokens = ?,
                    timeout_ms = ?, input_price_per_m = ?, output_price_per_m = ?, updated_at = ?
                WHERE model_id = ? AND tenant_id = ? AND owner_id = ?
                """,
                req.displayName().trim(), providerType,
                normalizeBaseUrl(providerType, req.baseUrl()), req.modelName().trim(),
                encrypted, masked,
                req.enabled() == null ? existing.view().enabled() : req.enabled(),
                req.supportsStreaming() == null ? existing.view().supportsStreaming() : req.supportsStreaming(),
                req.supportsTools() == null ? existing.view().supportsTools() : req.supportsTools(),
                req.supportsJson() == null ? existing.view().supportsJson() : req.supportsJson(),
                clampInt(req.maxContextTokens(), 2048, 1_000_000, existing.view().maxContextTokens()),
                clampInt(req.maxOutputTokens(), 256, 65536, existing.view().maxOutputTokens()),
                clampInt(req.timeoutMs(), 1000, 300_000, existing.view().timeoutMs()),
                nonNegativeDecimal(req.inputPricePerM(), existing.view().inputPricePerM()),
                nonNegativeDecimal(req.outputPricePerM(), existing.view().outputPricePerM()),
                Timestamp.from(now),
                modelId, account.tenant(), account.name()
        );
        invalidateCache(account.tenant(), account.name());
        return getOwned(account, modelId).view();
    }

    ModelConfigView toggleModel(AgentSettings.Account account, String modelId, boolean enabled) {
        getOwned(account, modelId);
        db.update("UPDATE agent_model_config SET enabled = ?, updated_at = ? WHERE model_id = ? AND tenant_id = ? AND owner_id = ?",
                enabled, Timestamp.from(clock.instant()), modelId, account.tenant(), account.name());
        invalidateCache(account.tenant(), account.name());
        return getOwned(account, modelId).view();
    }

    void deleteModel(AgentSettings.Account account, String modelId) {
        getOwned(account, modelId);
        db.update("DELETE FROM agent_model_config WHERE model_id = ? AND tenant_id = ? AND owner_id = ?",
                modelId, account.tenant(), account.name());
        // Clean references in role bindings
        for (RoleBindingView binding : listRoles(account)) {
            boolean changed = modelId.equals(binding.primaryModelId()) || binding.fallbackModelIds().contains(modelId);
            if (changed) {
                String nextPrimary = modelId.equals(binding.primaryModelId()) ? null : binding.primaryModelId();
                List<String> nextFallbacks = binding.fallbackModelIds().stream().filter(id -> !id.equals(modelId)).toList();
                saveSingleRole(account, binding.roleName(), nextPrimary, nextFallbacks);
            }
        }
        invalidateCache(account.tenant(), account.name());
    }

    TestResultView testModel(AgentSettings.Account account, String modelId) {
        StoredModel stored = getOwned(account, modelId);
        ModelConfigView v = stored.view();
        TestResultView result;
        if ("MOCK".equals(v.providerType())) {
            result = new TestResultView(true, 200, 1L, v.modelName(), "本地模拟模型连接正常");
        } else {
            String apiKey = stored.apiKeyEncrypted() == null || stored.apiKeyEncrypted().isEmpty()
                    ? "" : cipher.decrypt(stored.apiKeyEncrypted());
            if (apiKey.isBlank()) {
                result = new TestResultView(false, 401, 0L, v.modelName(), "未配置 API Key，请先填写有效密钥");
            } else {
                try {
                    OpenAiCompatibleModelProvider provider = new OpenAiCompatibleModelProvider(
                            new OpenAiCompatibleModelProvider.Config(
                                    v.modelId(), v.baseUrl(), apiKey,
                                    Duration.ofMillis(Math.min(5000, v.timeoutMs()))),
                            settings.sendEffort());
                    var tr = provider.testConnection(v.modelName(), Math.min(10_000, v.timeoutMs()));
                    result = new TestResultView(tr.ok(), tr.httpStatus(), tr.latencyMs(), tr.resolvedModel(),
                            SecretCipher.redactText(tr.message()));
                } catch (IllegalArgumentException badUrl) {
                    result = new TestResultView(false, 0, 0L, v.modelName(), badUrl.getMessage());
                }
            }
        }
        db.update("""
                UPDATE agent_model_config SET last_test_status = ?, last_test_latency_ms = ?,
                    last_test_message = ?, updated_at = ?
                WHERE model_id = ? AND tenant_id = ? AND owner_id = ?
                """,
                result.ok() ? "OK" : "FAILED",
                result.latencyMs(),
                truncate(result.message(), 500),
                Timestamp.from(clock.instant()),
                modelId, account.tenant(), account.name()
        );
        return result;
    }

    List<RoleBindingView> updateRoles(AgentSettings.Account account, List<RoleUpdateItem> updates) {
        Set<String> validIds = loadStoredModels(account.tenant(), account.name()).stream()
                .map(m -> m.view().modelId()).collect(java.util.stream.Collectors.toSet());
        for (RoleUpdateItem item : updates) {
            if (item == null || item.roleName() == null || !ROLES.contains(item.roleName().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Unsupported model role: " + (item == null ? "null" : item.roleName()));
            }
            String role = item.roleName().toLowerCase(Locale.ROOT);
            String primary = blankToNull(item.primaryModelId());
            if (primary != null && !validIds.contains(primary)) {
                throw new IllegalArgumentException("Unknown primary modelId: " + primary);
            }
            List<String> fallbacks = new ArrayList<>();
            if (item.fallbackModelIds() != null) {
                for (String fb : item.fallbackModelIds()) {
                    if (fb == null || fb.isBlank() || fb.equals(primary)) continue;
                    if (!validIds.contains(fb)) throw new IllegalArgumentException("Unknown fallback modelId: " + fb);
                    if (!fallbacks.contains(fb)) fallbacks.add(fb);
                }
            }
            saveSingleRole(account, role, primary, fallbacks);
        }
        invalidateCache(account.tenant(), account.name());
        return listRoles(account);
    }

    private void saveSingleRole(AgentSettings.Account account, String role, String primary, List<String> fallbacks) {
        db.update("""
                MERGE INTO agent_model_role_binding (tenant_id, owner_id, role_name, primary_model_id, fallback_model_ids_json, updated_at)
                KEY (tenant_id, owner_id, role_name)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                account.tenant(), account.name(), role, primary, writeJson(fallbacks), Timestamp.from(clock.instant()));
    }

    UsageReportView usageReport(AgentSettings.Account account) {
        Map<String, MutableBucket> byModel = new LinkedHashMap<>();
        Map<String, MutableBucket> byRole = new LinkedHashMap<>();
        Map<String, MutableRunUsage> byRun = new LinkedHashMap<>();
        MutableBucket total = new MutableBucket("total");

        db.query("""
                SELECT r.run_id, r.goal, r.domain_id, r.state, r.created_at,
                       c.resolved_model, c.task_type, c.elapsed_ms,
                       c.input_tokens, c.output_tokens, c.estimated_cost_usd, c.error_category
                FROM agent_model_call c
                JOIN agent_run r ON r.run_id = c.run_id
                WHERE r.tenant_id = ? AND r.owner_id = ?
                ORDER BY c.id DESC
                """, rs -> {
            String runId = rs.getString(1);
            String goal = rs.getString(2);
            String domainId = rs.getString(3);
            String state = rs.getString(4);
            Instant createdAt = rs.getTimestamp(5).toInstant();
            String model = rs.getString(6) == null ? "unknown" : rs.getString(6);
            String taskType = rs.getString(7) == null ? "UNKNOWN" : rs.getString(7);
            String role = mapTaskTypeToRole(taskType);
            long elapsed = rs.getLong(8);
            long inTok = rs.getObject(9) == null ? 0L : rs.getLong(9);
            long outTok = rs.getObject(10) == null ? 0L : rs.getLong(10);
            BigDecimal cost = rs.getBigDecimal(11) == null ? BigDecimal.ZERO : rs.getBigDecimal(11);
            boolean err = rs.getString(12) != null;

            total.add(elapsed, inTok, outTok, cost, err);
            byModel.computeIfAbsent(model, MutableBucket::new).add(elapsed, inTok, outTok, cost, err);
            byRole.computeIfAbsent(role, MutableBucket::new).add(elapsed, inTok, outTok, cost, err);
            byRun.computeIfAbsent(runId, k -> new MutableRunUsage(runId, goal, domainId, state, createdAt))
                    .add(inTok, outTok, cost);
        }, account.tenant(), account.name());

        return new UsageReportView(
                total.calls, total.errors, total.inTok, total.outTok, total.inTok + total.outTok, total.cost,
                byModel.values().stream().map(MutableBucket::toView).toList(),
                byRole.values().stream().map(MutableBucket::toView).toList(),
                byRun.values().stream().limit(50).map(MutableRunUsage::toView).toList()
        );
    }

    /**
     * Resolves a live tenant/owner-isolated ModelRegistry for a specific runId.
     * Returns null when the owner has no enabled custom models, allowing ModelRouter to fall back
     * seamlessly to the default system registry (local mock or boot-configured OpenAI).
     */
    ModelRegistry resolveRegistryForRun(String runId) {
        Optional<RunRecord> runOpt = runRepository.findRun(runId);
        if (runOpt.isEmpty()) return null;
        RunRecord run = runOpt.get();
        return getOrBuildOwnerRegistry(run.tenantId(), run.ownerId());
    }

    /**
     * Optional helper for auxiliary tasks (e.g., LLM-assisted DB schema understanding).
     */
    Optional<ModelRegistry> findCustomRegistryForOwner(String tenantId, String ownerId) {
        return Optional.ofNullable(getOrBuildOwnerRegistry(tenantId, ownerId));
    }

    private ModelRegistry getOrBuildOwnerRegistry(String tenantId, String ownerId) {
        String cacheKey = tenantId + "::" + ownerId;
        ModelRegistry cached = ownerRegistryCache.get(cacheKey);
        if (cached != null) return cached;

        List<StoredModel> enabledModels = loadStoredModels(tenantId, ownerId).stream()
                .filter(m -> m.view().enabled())
                .toList();
        if (enabledModels.isEmpty()) {
            return null;
        }

        Map<String, StoredModel> byId = new LinkedHashMap<>();
        for (StoredModel m : enabledModels) byId.put(m.view().modelId(), m);

        Map<String, List<String>> roleChains = new LinkedHashMap<>();
        db.query("""
                SELECT role_name, primary_model_id, fallback_model_ids_json
                FROM agent_model_role_binding WHERE tenant_id = ? AND owner_id = ?
                """, rs -> {
            String role = rs.getString(1);
            List<String> chain = new ArrayList<>();
            String primary = rs.getString(2);
            if (primary != null && byId.containsKey(primary)) chain.add(primary);
            for (String fb : readStringList(rs.getString(3))) {
                if (byId.containsKey(fb) && !chain.contains(fb)) chain.add(fb);
            }
            roleChains.put(role, chain);
        }, tenantId, ownerId);

        List<String> allIds = new ArrayList<>(byId.keySet());
        RoutingPolicy.Builder policyBuilder = RoutingPolicy.builder("user-cfg-v" + policyCounter.incrementAndGet());
        for (ModelTaskType taskType : ModelTaskType.values()) {
            String role = mapTaskTypeToRole(taskType.name());
            List<String> chain = new ArrayList<>(roleChains.getOrDefault(role, List.of()));
            for (String id : allIds) {
                if (!chain.contains(id)) chain.add(id);
            }
            policyBuilder.route(taskType, chain);
        }

        ModelRegistry registry = new ModelRegistry(policyBuilder.build(), clock, 5_000L);
        for (StoredModel stored : enabledModels) {
            ModelConfigView v = stored.view();
            ModelProvider provider;
            if ("MOCK".equals(v.providerType())) {
                provider = v.modelName().toLowerCase(Locale.ROOT).contains("review")
                        ? DemoModels.reviewer() : DemoModels.planner();
            } else {
                String apiKey = stored.apiKeyEncrypted() == null || stored.apiKeyEncrypted().isEmpty()
                        ? "" : cipher.decrypt(stored.apiKeyEncrypted());
                if (apiKey.isBlank()) continue;
                provider = new OpenAiCompatibleModelProvider(
                        new OpenAiCompatibleModelProvider.Config(
                                v.modelId(), v.baseUrl(), apiKey,
                                Duration.ofMillis(Math.min(5000, v.timeoutMs()))),
                        settings.sendEffort());
            }
            ModelCapabilities caps = new ModelCapabilities(
                    v.modelId(),
                    v.modelName(),
                    v.maxContextTokens(),
                    v.maxOutputTokens(),
                    v.supportsStreaming(),
                    v.supportsJson(),
                    Set.of("low", "medium", "high"),
                    Set.of(DataClass.SYNTHETIC, DataClass.AGGREGATE),
                    4,
                    v.timeoutMs(),
                    v.inputPricePerM(),
                    v.outputPricePerM(),
                    null
            );
            registry.register(caps, provider);
        }

        if (!registry.isAvailable()) return null;
        ownerRegistryCache.put(cacheKey, registry);
        return registry;
    }

    private void invalidateCache(String tenantId, String ownerId) {
        ownerRegistryCache.remove(tenantId + "::" + ownerId);
    }

    private StoredModel getOwned(AgentSettings.Account account, String modelId) {
        return loadStoredModels(account.tenant(), account.name()).stream()
                .filter(m -> m.view().modelId().equals(modelId))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("Model not found: " + modelId));
    }

    private List<StoredModel> loadStoredModels(String tenantId, String ownerId) {
        return db.query("""
                SELECT model_id, display_name, provider_type, base_url, model_name,
                       api_key_encrypted, api_key_masked, enabled, supports_streaming,
                       supports_tools, supports_json, max_context_tokens, max_output_tokens,
                       timeout_ms, input_price_per_m, output_price_per_m,
                       last_test_status, last_test_latency_ms, last_test_message,
                       created_at, updated_at
                FROM agent_model_config
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at ASC
                """, (rs, i) -> mapStoredModel(rs), tenantId, ownerId);
    }

    private static StoredModel mapStoredModel(ResultSet rs) throws SQLException {
        String enc = rs.getString(6);
        String masked = rs.getString(7);
        Long latency = rs.getObject(18) == null ? null : rs.getLong(18);
        ModelConfigView view = new ModelConfigView(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                masked == null ? "" : masked,
                enc != null && !enc.isBlank(),
                rs.getBoolean(8),
                rs.getBoolean(9),
                rs.getBoolean(10),
                rs.getBoolean(11),
                rs.getInt(12),
                rs.getInt(13),
                rs.getInt(14),
                rs.getBigDecimal(15),
                rs.getBigDecimal(16),
                rs.getString(17),
                latency,
                rs.getString(19),
                rs.getTimestamp(20).toInstant(),
                rs.getTimestamp(21).toInstant()
        );
        return new StoredModel(view, enc);
    }

    private static void validateModelRequest(UpsertModelRequest req, boolean creating) {
        if (req == null) throw new IllegalArgumentException("Request body required");
        if (req.displayName() == null || req.displayName().isBlank())
            throw new IllegalArgumentException("模型显示名称不能为空");
        if (req.modelName() == null || req.modelName().isBlank())
            throw new IllegalArgumentException("模型名称（modelName）不能为空");
        String provider = normalizeProviderType(req.providerType());
        if (!"MOCK".equals(provider)) {
            if (req.baseUrl() == null || req.baseUrl().isBlank())
                throw new IllegalArgumentException("OpenAI 兼容模型必须填写 Base URL");
            URI uri = URI.create(req.baseUrl().trim());
            boolean safe = uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null
                    && ("https".equals(uri.getScheme())
                    || ("http".equals(uri.getScheme()) && Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost())));
            if (!safe) {
                throw new IllegalArgumentException("模型 Base URL 仅允许 HTTPS 或本机回环 HTTP（localhost/127.0.0.1）");
            }
            if (creating && (req.apiKey() == null || req.apiKey().isBlank())) {
                throw new IllegalArgumentException("新建外部模型时必须填写 API Key");
            }
        }
    }

    private static String normalizeProviderType(String raw) {
        if (raw == null || raw.isBlank()) return "OPENAI_COMPATIBLE";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("MOCK".equals(u)) return "MOCK";
        return "OPENAI_COMPATIBLE";
    }

    private static String normalizeBaseUrl(String providerType, String raw) {
        if ("MOCK".equals(providerType)) return raw == null ? "" : raw.trim();
        return raw == null ? "" : raw.trim().replaceAll("/+$", "");
    }

    static String mapTaskTypeToRole(String taskType) {
        if (taskType == null) return "planning";
        return switch (taskType.toUpperCase(Locale.ROOT)) {
            case "SQL_GENERATE", "SQL_REPAIR" -> "sql";
            case "VERIFY" -> "review";
            case "INTENT_CLASSIFY", "PARAM_EXTRACT", "DATA_SUMMARY", "REFLECT" -> "classification";
            default -> "planning";
        };
    }

    private List<String> readStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try { return json.writeValueAsString(obj); }
        catch (Exception ex) { throw new IllegalStateException("JSON serialization failed", ex); }
    }

    private static int clampInt(Integer val, int min, int max, int fallback) {
        if (val == null) return fallback;
        return Math.max(min, Math.min(max, val));
    }

    private static BigDecimal nonNegativeDecimal(BigDecimal val, BigDecimal fallback) {
        if (val == null || val.compareTo(BigDecimal.ZERO) < 0) return fallback;
        return val;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static final class MutableBucket {
        final String key;
        long calls, errors, totalLatency, inTok, outTok;
        BigDecimal cost = BigDecimal.ZERO;
        MutableBucket(String key) { this.key = key; }
        void add(long elapsed, long in, long out, BigDecimal c, boolean err) {
            calls++;
            if (err) errors++;
            totalLatency += Math.max(0L, elapsed);
            inTok += in;
            outTok += out;
            cost = cost.add(c);
        }
        UsageBucketView toView() {
            return new UsageBucketView(key, calls, errors, inTok, outTok, inTok + outTok, cost,
                    calls == 0 ? 0.0 : (double) totalLatency / calls);
        }
    }

    private static final class MutableRunUsage {
        final String runId, goal, domainId, state;
        final Instant createdAt;
        long calls, inTok, outTok;
        BigDecimal cost = BigDecimal.ZERO;
        MutableRunUsage(String runId, String goal, String domainId, String state, Instant createdAt) {
            this.runId = runId; this.goal = goal; this.domainId = domainId; this.state = state; this.createdAt = createdAt;
        }
        void add(long in, long out, BigDecimal c) {
            calls++; inTok += in; outTok += out; cost = cost.add(c);
        }
        RunUsageView toView() {
            return new RunUsageView(runId, goal, domainId, state, calls, inTok, outTok, inTok + outTok, cost, createdAt);
        }
    }
}
