package io.dataanaagent.core.model;

import io.dataanaagent.spi.model.ModelException;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Governance-enforcing model router:
 * - Hard limit of at most 2 physical attempts per logical completion/stream call;
 * - {@link #correctOnce} strictly allows at most 1 physical attempt;
 * - {@link ModelTaskType#VERIFY} strictly requires and excludes the original planning model ID;
 * - Never switches fallback models once the first streamed token chunk has been emitted;
 * - Atomically reserves/settles {@link BudgetLedger} and emits audit records to {@link UsageMonitor} & observers.
 */
public final class ModelRouter {
    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    private final ModelRegistry registry;
    private final UsageMonitor usageMonitor;
    private final Clock clock;
    private volatile java.util.function.Function<String, ModelRegistry> runRegistryResolver;

    public ModelRouter(ModelRegistry registry, UsageMonitor usageMonitor, Clock clock) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.usageMonitor = usageMonitor;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ModelRouter(ModelRegistry registry, UsageMonitor usageMonitor) {
        this(registry, usageMonitor, Clock.systemUTC());
    }

    public ModelRouter(ModelRegistry registry) {
        this(registry, null, Clock.systemUTC());
    }

    /**
     * Optional dynamic resolver allowing per-run / per-tenant model registries to take effect
     * immediately without restart while preserving the default fallback registry.
     */
    public void setRunRegistryResolver(java.util.function.Function<String, ModelRegistry> resolver) {
        this.runRegistryResolver = resolver;
    }

    private ModelRegistry resolveRegistry(String runId) {
        var resolver = this.runRegistryResolver;
        if (resolver != null && runId != null) {
            ModelRegistry dynamic = resolver.apply(runId);
            if (dynamic != null && dynamic.isAvailable()) {
                return dynamic;
            }
        }
        return this.registry;
    }

    public String policyVersion() {
        return registry.policyVersion();
    }

    public String policyVersionForRun(String runId) {
        return resolveRegistry(runId).policyVersion();
    }

    public boolean isAvailable() {
        return registry.isAvailable();
    }

    public ModelResponse complete(ModelTaskType taskType, ModelCallContext ctx, ModelRequest request) {
        return route(taskType, ctx, request, null, 2);
    }

    /** Strictly one physical attempt for correcting an invalid structured output. */
    public ModelResponse correctOnce(ModelTaskType taskType, ModelCallContext ctx, ModelRequest request) {
        return route(taskType, ctx, request, null, 1);
    }

    public ModelResponse stream(ModelTaskType taskType, ModelCallContext ctx, ModelRequest request, Consumer<String> onChunk) {
        return route(taskType, ctx, request, Objects.requireNonNull(onChunk, "onChunk"), 2);
    }

    private ModelResponse route(ModelTaskType taskType,
                                ModelCallContext ctx,
                                ModelRequest request,
                                Consumer<String> onChunk,
                                int maxAttempts) {
        if (taskType == ModelTaskType.VERIFY
                && (ctx.excludedModelId() == null || ctx.excludedModelId().isBlank())) {
            throw new IllegalArgumentException("VERIFY requires excludedModelId of the original planning model");
        }
        ModelRegistry activeRegistry = resolveRegistry(ctx.runId());
        String effectivePolicyVersion = (activeRegistry == this.registry) ? ctx.policyVersion() : activeRegistry.policyVersion();
        ModelRegistry.Selection selection = activeRegistry.select(taskType, effectivePolicyVersion, ctx.runId());
        ModelException lastRetryable = null;
        int attempts = 0;

        for (ModelRegistry.Target target : selection.targets()) {
            ctx.cancellationToken().throwIfCancelled();
            if (attempts >= maxAttempts) {
                break;
            }
            if (!target.acquire(request, onChunk != null, ctx.excludedModelId())) {
                continue;
            }
            try {
                long reservation = request.estimatedReservationTokens();
                int timeoutMs = ctx.budget().reserve(reservation, target.capabilities().timeoutMs());
                attempts++;
                String effort = selection.effort(target);
                String fallbackReason = lastRetryable == null ? null : lastRetryable.errorCode();
                ModelRequest effectiveReq = new ModelRequest(
                        taskType,
                        request.systemPrompt(),
                        request.userPrompt(),
                        request.maxOutputTokens(),
                        request.dataClass(),
                        effort != null ? effort : request.effort(),
                        timeoutMs,
                        ctx.cancellationToken()
                );

                long startNanos = System.nanoTime();
                ModelResponse response = null;
                String outcome = "ERROR";
                TrackingSink sink = onChunk == null ? null : new TrackingSink(onChunk);
                try {
                    response = sink == null
                            ? target.provider().complete(target.capabilities().modelId(), effectiveReq)
                            : target.provider().stream(target.capabilities().modelId(), effectiveReq, sink);
                    target.recordOutcome(true);
                    outcome = "OK";
                    return response;
                } catch (ModelException ex) {
                    outcome = ex.errorCode();
                    if (ex.retryable()) {
                        target.recordOutcome(false);
                    }
                    if (!ex.retryable() || (sink != null && sink.emitted)) {
                        throw ex;
                    }
                    lastRetryable = ex;
                } finally {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    BigDecimal cost = response == null ? null : target.estimateCostUsd(response.usage());
                    ctx.budget().settle(reservation, response != null, response == null ? null : response.usage(), cost);

            ModelCallAuditRecord audit = new ModelCallAuditRecord(
                    ctx.runId(),
                    ctx.decisionNo(),
                    ctx.callNo(),
                    attempts,
                    taskType.name(),
                    effectivePolicyVersion,
                    ctx.promptVersion(),
                            sha256(request.systemPrompt() + "\n" + request.userPrompt()),
                            target.capabilities().alias(),
                            target.capabilities().modelId(),
                            effectiveReq.effort(),
                            fallbackReason,
                            elapsedMs,
                            response == null || response.usage() == null ? null : response.usage().inputTokens(),
                            response == null || response.usage() == null ? null : response.usage().outputTokens(),
                            response == null || response.usage() == null ? null : response.usage().cachedTokens(),
                            cost,
                            cost == null ? "UNKNOWN" : "KNOWN",
                            "OK".equals(outcome) ? null : outcome,
                            clock.instant()
                    );
                    if (usageMonitor != null) {
                        usageMonitor.record(audit);
                    }
                    if (ctx.observer() != null) {
                        try {
                            ctx.observer().onAttempt(audit);
                        } catch (RuntimeException ex) {
                            log.warn("Model call observer failed run={} attempt={}", ctx.runId(), attempts, ex);
                        }
                    }
                }
            } finally {
                target.release();
            }
        }
        if (lastRetryable != null) {
            throw lastRetryable;
        }
        throw new IllegalStateException("MODEL_NO_ELIGIBLE_CANDIDATE");
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static final class TrackingSink implements Consumer<String> {
        private final Consumer<String> delegate;
        private boolean emitted;

        TrackingSink(Consumer<String> delegate) {
            this.delegate = delegate;
        }

        @Override
        public void accept(String chunk) {
            if (chunk != null && !chunk.isEmpty()) {
                emitted = true;
                delegate.accept(chunk);
            }
        }
    }
}
