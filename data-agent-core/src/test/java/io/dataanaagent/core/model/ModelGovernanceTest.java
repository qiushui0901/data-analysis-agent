package io.dataanaagent.core.model;

import io.dataanaagent.spi.control.BudgetSnapshot;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelCapabilities;
import io.dataanaagent.spi.model.ModelException;
import io.dataanaagent.spi.model.ModelProvider;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.model.ModelUsage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ModelGovernanceTest {

    @Test
    void enforcesMaxTwoPhysicalAttemptsAndOneForCorrectOnce() {
        AtomicInteger calls = new AtomicInteger(0);
        ModelProvider failingProvider = new ModelProvider() {
            @Override public String providerId() { return "fail"; }
            @Override public ModelResponse complete(String modelId, ModelRequest request) {
                calls.incrementAndGet();
                throw new ModelException("TIMEOUT", "transient timeout", true);
            }
        };

        RoutingPolicy policy = RoutingPolicy.builder("p1")
                .route(ModelTaskType.PLAN, List.of("m1", "m2", "m3"))
                .build();
        ModelRegistry registry = new ModelRegistry(policy);
        for (String alias : List.of("m1", "m2", "m3")) {
            registry.register(new ModelCapabilities(alias, alias + "-id", 16384, 2048, true, true,
                    Set.of("low", "medium"), Set.of(DataClass.AGGREGATE), 2, 5000, null, null, null), failingProvider);
        }

        ModelRouter router = new ModelRouter(registry);
        BudgetLedger budget = new BudgetLedger(10, 50_000, 60_000);
        ModelCallContext ctx = new ModelCallContext("run1", 1, 1, "p1", "v1", budget, null, null, null);
        ModelRequest req = new ModelRequest(ModelTaskType.PLAN, "sys", "usr", 512, DataClass.AGGREGATE, "low", 5000);

        assertThrows(ModelException.class, () -> router.complete(ModelTaskType.PLAN, ctx, req));
        assertEquals(2, calls.get(), "complete() must cap physical attempts at 2 even with 3 candidates");

        calls.set(0);
        assertThrows(ModelException.class, () -> router.correctOnce(ModelTaskType.PLAN, ctx, req));
        assertEquals(1, calls.get(), "correctOnce() must cap physical attempts at 1");
    }

    @Test
    void verifyExcludesOriginalPlanningModelAndNeverSwitchesAfterStreamChunk() {
        ModelProvider m1 = new ModelProvider() {
            @Override public String providerId() { return "m1"; }
            @Override public ModelResponse complete(String modelId, ModelRequest request) {
                return new ModelResponse("from-m1", modelId, new ModelUsage(10L, 10L, 0L), "stop", 5L);
            }
            @Override public ModelResponse stream(String modelId, ModelRequest request, Consumer<String> onChunk) {
                onChunk.accept("partial-token");
                throw new ModelException("STREAM_DROPPED", "connection reset mid-stream", true);
            }
        };
        ModelProvider m2 = new ModelProvider() {
            @Override public String providerId() { return "m2"; }
            @Override public ModelResponse complete(String modelId, ModelRequest request) {
                return new ModelResponse("from-m2", modelId, new ModelUsage(10L, 10L, 0L), "stop", 5L);
            }
        };

        RoutingPolicy policy = RoutingPolicy.builder("p2")
                .route(ModelTaskType.VERIFY, List.of("m1", "m2"))
                .route(ModelTaskType.REPORT_GENERATE, List.of("m1", "m2"))
                .build();
        ModelRegistry registry = new ModelRegistry(policy);
        registry.register(new ModelCapabilities("m1", "model-alpha", 16384, 2048, true, true,
                Set.of(), Set.of(DataClass.AGGREGATE), 2, 5000, new BigDecimal("1.0"), new BigDecimal("2.0"), null), m1);
        registry.register(new ModelCapabilities("m2", "model-beta", 16384, 2048, true, true,
                Set.of(), Set.of(DataClass.AGGREGATE), 2, 5000, new BigDecimal("1.0"), new BigDecimal("2.0"), null), m2);

        ModelRouter router = new ModelRouter(registry);
        BudgetLedger budget = new BudgetLedger(10, 50_000, 60_000);

        // VERIFY must require excludedModelId and pick model-beta when model-alpha is excluded
        ModelCallContext missingExcl = new ModelCallContext("r1", 1, 1, "p2", "v1", budget, null, null, null);
        ModelRequest verifyReq = new ModelRequest(ModelTaskType.VERIFY, "sys", "usr", 512, DataClass.AGGREGATE, null, 5000);
        assertThrows(IllegalArgumentException.class, () -> router.complete(ModelTaskType.VERIFY, missingExcl, verifyReq));

        ModelCallContext withExcl = new ModelCallContext("r1", 1, 1, "p2", "v1", budget, "model-alpha", null, null);
        ModelResponse verifyResp = router.complete(ModelTaskType.VERIFY, withExcl, verifyReq);
        assertEquals("model-beta", verifyResp.modelId());

        // Stream failure AFTER emitting first chunk must NOT fallback to m2, AND must count failure on m1!
        ModelRequest streamReq = new ModelRequest(ModelTaskType.REPORT_GENERATE, "sys", "usr", 512, DataClass.AGGREGATE, null, 5000);
        ModelCallContext streamCtx = new ModelCallContext("r1", 2, 1, "p2", "v1", budget, null, null, null);
        long tokensBefore = budget.tokensLeft();
        assertThrows(ModelException.class, () -> router.stream(ModelTaskType.REPORT_GENERATE, streamCtx, streamReq, chunk -> {}));
        // Minor-1: Failed call refunds estimated token reservation while consuming physical call count
        assertEquals(tokensBefore, budget.tokensLeft(), "Failed attempt should refund token reservation");
        // Trigger 2 more stream failures -> 3 consecutive retryable failures must trip m1 circuit breaker
        assertThrows(ModelException.class, () -> router.stream(ModelTaskType.REPORT_GENERATE, streamCtx, streamReq, chunk -> {}));
        assertThrows(ModelException.class, () -> router.stream(ModelTaskType.REPORT_GENERATE, streamCtx, streamReq, chunk -> {}));
        // Now m1 is circuit-broken, so next stream routes cleanly to m2!
        ModelResponse afterCircuitTrip = router.stream(ModelTaskType.REPORT_GENERATE, streamCtx, streamReq, chunk -> {});
        assertEquals("model-beta", afterCircuitTrip.modelId());
    }

    @Test
    void budgetLedgerRestoresAcrossPauseWithoutResettingLimits() {
        BudgetLedger ledger = new BudgetLedger(5, 10_000, 60_000);
        ledger.reserve(2_000, 10_000);
        ledger.settle(2_000, new ModelUsage(300L, 200L, 0L), new BigDecimal("0.005"));

        BudgetSnapshot snap = ledger.snapshot();
        assertEquals(4, snap.callsLeft());
        assertEquals(9_500L, snap.tokensLeft());
        assertEquals(0, snap.knownCostUsd().compareTo(new BigDecimal("0.005")));

        BudgetLedger restored = BudgetLedger.restore(snap);
        assertEquals(4, restored.callsLeft());
        assertEquals(9_500L, restored.tokensLeft());
        assertEquals(0, restored.knownCostUsd().compareTo(new BigDecimal("0.005")));
    }

    @Test
    void usageMonitorUsesBoundedAsyncQueueAndTracksAggregates() throws Exception {
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try (UsageMonitor monitor = new UsageMonitor(100, 1, ZoneId.of("UTC"), rec -> {
            started.countDown();
            try { blocker.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        })) {
            for (int i = 1; i <= 10; i++) {
                monitor.record(new io.dataanaagent.spi.storage.ModelCallAuditRecord(
                        "r1", i, 1, 1, "PLAN", "p1", "v1", "h", "m1", "model-alpha",
                        "medium", null, 50L, 100L, 50L, 0L, new BigDecimal("0.001"), "KNOWN", null,
                        Clock.systemUTC().instant()));
                if (i == 1) started.await(1, TimeUnit.SECONDS);
            }
            blocker.countDown();

            UsageMonitor.UsageSummary summary = monitor.summary();
            assertEquals(10, summary.total().calls());
            assertEquals(1000L, summary.total().inputTokens());
            assertTrue(summary.byModel().containsKey("model-alpha"));
            assertTrue(summary.byTaskType().containsKey("PLAN"));
            assertFalse(summary.dailyTrend().isEmpty());
            assertTrue(summary.droppedAsyncWrites() > 0, "Bounded queue must drop excess async writes instead of OOM");
        }
    }
}
