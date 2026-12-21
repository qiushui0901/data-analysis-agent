package io.dataanaagent.core.model;

import io.dataanaagent.spi.model.ModelCapabilities;
import io.dataanaagent.spi.model.ModelProvider;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.model.ModelUsage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registry of model targets with capability checks, data-class gating, concurrency limits,
 * circuit breaking (3 consecutive retryable failures -> cooldown), and pricing estimation.
 */
public final class ModelRegistry {

    private static final BigDecimal ONE_MILLION = new BigDecimal("1000000");

    private final Map<String, Target> targets = new ConcurrentHashMap<>();
    private volatile RoutingPolicy policy;
    private final Clock clock;
    private final long circuitCooldownMs;

    public ModelRegistry(RoutingPolicy initialPolicy, Clock clock, long circuitCooldownMs) {
        this.policy = Objects.requireNonNull(initialPolicy, "initialPolicy");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.circuitCooldownMs = Math.max(1_000L, circuitCooldownMs);
    }

    public ModelRegistry(RoutingPolicy initialPolicy) {
        this(initialPolicy, Clock.systemUTC(), 30_000L);
    }

    public void register(ModelCapabilities capabilities, ModelProvider provider) {
        Objects.requireNonNull(capabilities, "capabilities");
        Objects.requireNonNull(provider, "provider");
        targets.put(capabilities.alias(), new Target(capabilities, provider, clock, circuitCooldownMs));
    }

    public void unregister(String alias) {
        if (alias != null) {
            targets.remove(alias);
        }
    }

    public boolean hasTarget(String alias) {
        return alias != null && targets.containsKey(alias);
    }

    public String policyVersion() {
        return policy.version();
    }

    public void updatePolicy(RoutingPolicy newPolicy) {
        this.policy = Objects.requireNonNull(newPolicy, "newPolicy");
    }

    public boolean isAvailable() {
        return !targets.isEmpty();
    }

    public Selection select(ModelTaskType taskType, String expectedPolicyVersion, String runId) {
        RoutingPolicy snapshot = this.policy;
        if (expectedPolicyVersion != null && !expectedPolicyVersion.isBlank()
                && !expectedPolicyVersion.equals(snapshot.version())) {
            throw new IllegalStateException("MODEL_POLICY_MISMATCH: expected=" + expectedPolicyVersion
                    + " active=" + snapshot.version());
        }
        List<String> aliases = new ArrayList<>(snapshot.candidatesFor(taskType));
        if (aliases.size() >= 2) {
            int weight = snapshot.primaryWeightPercent(taskType);
            if (weight < 100) {
                int bucket = Math.floorMod(Objects.toString(runId, "").hashCode(), 100);
                if (bucket >= weight) {
                    String first = aliases.remove(0);
                    aliases.add(first);
                }
            }
        }
        List<Target> resolved = new ArrayList<>();
        for (String alias : aliases) {
            Target t = targets.get(alias);
            if (t != null) {
                resolved.add(t);
            }
        }
        return new Selection(snapshot, taskType, resolved);
    }

    public record Selection(RoutingPolicy policy, ModelTaskType taskType, List<Target> targets) {
        public String effort(Target target) {
            String configured = policy.effortFor(taskType, target.capabilities().alias());
            if (configured == null || configured.isBlank()) {
                return null;
            }
            if (!target.capabilities().supportedEfforts().isEmpty()
                    && !target.capabilities().supportedEfforts().contains(configured)) {
                return null;
            }
            return configured;
        }
    }

    public static final class Target {
        private final ModelCapabilities capabilities;
        private final ModelProvider provider;
        private final Semaphore concurrency;
        private final Clock clock;
        private final long cooldownMs;
        private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        private final AtomicLong openUntilMs = new AtomicLong(0L);

        Target(ModelCapabilities capabilities, ModelProvider provider, Clock clock, long cooldownMs) {
            this.capabilities = capabilities;
            this.provider = provider;
            this.concurrency = new Semaphore(capabilities.maxConcurrency());
            this.clock = clock;
            this.cooldownMs = cooldownMs;
        }

        public ModelCapabilities capabilities() { return capabilities; }
        public ModelProvider provider() { return provider; }

        public boolean acquire(ModelRequest request, boolean streaming, String excludedModelId) {
            if (excludedModelId != null && !excludedModelId.isBlank()
                    && excludedModelId.equals(capabilities.modelId())) {
                return false;
            }
            if (!capabilities.allowedDataClasses().contains(request.dataClass())) {
                return false;
            }
            if (streaming && !capabilities.supportsStreaming()) {
                return false;
            }
            if (request.maxOutputTokens() > capabilities.maxOutputTokens()) {
                return false;
            }
            if (request.estimatedReservationTokens() > capabilities.maxContextTokens()) {
                return false;
            }
            if (clock.millis() < openUntilMs.get()) {
                return false;
            }
            return concurrency.tryAcquire();
        }

        public void release() {
            concurrency.release();
        }

        public void recordOutcome(boolean success) {
            if (success) {
                consecutiveFailures.set(0);
                openUntilMs.set(0L);
            } else if (consecutiveFailures.incrementAndGet() >= 3) {
                openUntilMs.set(clock.millis() + cooldownMs);
            }
        }

        public BigDecimal estimateCostUsd(ModelUsage usage) {
            if (usage == null || usage.inputTokens() == null || usage.outputTokens() == null) {
                return null;
            }
            if (capabilities.inputPricePerMillionUsd() == null || capabilities.outputPricePerMillionUsd() == null) {
                return null;
            }
            long cached = usage.cachedTokens() == null ? 0L : Math.max(0L, usage.cachedTokens());
            long billableInput = Math.max(0L, usage.inputTokens() - cached);
            BigDecimal cachedRate = capabilities.cachedPricePerMillionUsd() != null
                    ? capabilities.cachedPricePerMillionUsd()
                    : capabilities.inputPricePerMillionUsd();
            BigDecimal inCost = BigDecimal.valueOf(billableInput)
                    .multiply(capabilities.inputPricePerMillionUsd())
                    .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
            BigDecimal cacheCost = BigDecimal.valueOf(cached)
                    .multiply(cachedRate)
                    .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
            BigDecimal outCost = BigDecimal.valueOf(Math.max(0L, usage.outputTokens()))
                    .multiply(capabilities.outputPricePerMillionUsd())
                    .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
            return inCost.add(cacheCost).add(outCost);
        }
    }
}
