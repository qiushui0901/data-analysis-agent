package io.dataanaagent.runtime.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.spi.event.EventEnvelope;
import io.dataanaagent.spi.event.EventPublisher;
import io.dataanaagent.spi.event.EventSubscriber;
import io.dataanaagent.spi.storage.EventRecord;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.RunState;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Real-time sequenced event stream hub with replay, gap healing, deduplication, and heartbeat:
 * - Registers subscriber with {@code ready=false} BEFORE initial replay so live publishes never skip early events;
 * - Detects sequence gaps ({@code seq > lastSentSeq + 1}) and heals them via ordered repository replay;
 * - Marks answered clarifications as {@code superseded=true} without terminating stream prematurely;
 * - Fixes double-query polling pitfall: performs ONE consistent {@link RunRepository#pollSnapshot}
 *   and ONE authorization check per poll tick.
 */
public final class EventStreamService implements EventPublisher, AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final RunRepository repository;
    private final long heartbeatIntervalMs;
    private final Clock clock;
    private final Map<String, Set<Subscription>> subscribers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;

    public EventStreamService(RunRepository repository, long heartbeatIntervalMs, Clock clock) {
        this.repository = repository;
        this.heartbeatIntervalMs = Math.max(50L, heartbeatIntervalMs);
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "data-agent-event-stream");
            t.setDaemon(true);
            return t;
        });
    }

    public EventStreamService(RunRepository repository) {
        this(repository, 15_000L, Clock.systemUTC());
    }

    @Override
    public void publish(String runId, List<EventEnvelope> committedEvents) {
        if (runId == null || committedEvents == null || committedEvents.isEmpty()) return;
        Set<Subscription> set = subscribers.get(runId);
        if (set == null || set.isEmpty()) return;
        for (Subscription sub : set) {
            sub.onLiveEvents(committedEvents);
        }
    }

    public Subscription subscribe(String runId,
                                  long afterSeq,
                                  long pollIntervalMs,
                                  EventSubscriber sink,
                                  BooleanSupplier authCheck) {
        Subscription sub = registerPending(runId, afterSeq, sink, authCheck);
        sub.activate(pollIntervalMs);
        return sub;
    }

    /**
     * Registers a subscriber in {@code ready=false} state prior to initial replay (also useful for gap tests).
     */
    public Subscription registerPending(String runId,
                                        long afterSeq,
                                        EventSubscriber sink,
                                        BooleanSupplier authCheck) {
        Subscription sub = new Subscription(runId, Math.max(0L, afterSeq), sink, authCheck);
        subscribers.computeIfAbsent(runId, k -> new CopyOnWriteArraySet<>()).add(sub);
        return sub;
    }

    public int activeSubscribers(String runId) {
        Set<Subscription> set = subscribers.get(runId);
        return set == null ? 0 : set.size();
    }

    @SuppressWarnings("unchecked")
    public static EventEnvelope toEnvelope(EventRecord rec) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (rec.payloadJson() != null && !rec.payloadJson().isBlank()) {
            try {
                Map<String, Object> parsed = JSON.readValue(rec.payloadJson(), Map.class);
                if (parsed != null) payload.putAll(parsed);
            } catch (Exception ignored) {
                payload.put("raw", rec.payloadJson());
            }
        }
        return new EventEnvelope(rec.runId(), rec.seq(), rec.eventType(), payload, rec.createdAt());
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        for (Set<Subscription> set : subscribers.values()) {
            for (Subscription sub : set) {
                sub.unsubscribe();
            }
        }
        subscribers.clear();
    }

    public final class Subscription {
        private final String runId;
        private final EventSubscriber sink;
        private final BooleanSupplier authCheck;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private long lastSentSeq;
        private boolean ready;
        private boolean dirty;
        private long lastActivityMs;
        private ScheduledFuture<?> pollFuture;

        Subscription(String runId, long afterSeq, EventSubscriber sink, BooleanSupplier authCheck) {
            this.runId = runId;
            this.lastSentSeq = afterSeq;
            this.sink = sink;
            this.authCheck = authCheck;
            this.lastActivityMs = clock.millis();
        }

        public synchronized void activate(long pollIntervalMs) {
            if (closed.get()) return;
            replaySingleSnapshot();
            this.ready = true;
            if (this.dirty && !closed.get()) {
                this.dirty = false;
                replaySingleSnapshot();
            }
            if (!closed.get() && pollIntervalMs > 0) {
                this.pollFuture = scheduler.scheduleWithFixedDelay(
                        this::pollTick, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
            }
        }

        synchronized void onLiveEvents(List<EventEnvelope> liveEvents) {
            if (closed.get()) return;
            if (!ready) {
                // Live publish arrived before initial replay finished; mark dirty so replay catches up in order
                dirty = true;
                return;
            }
            if (authCheck != null && !authCheck.getAsBoolean()) {
                completeAndClose();
                return;
            }
            for (EventEnvelope ev : liveEvents) {
                if (closed.get()) return;
                if (ev.seq() <= lastSentSeq) {
                    continue; // Deduplicate
                }
                if (ev.seq() > lastSentSeq + 1) {
                    // Gap detected: heal deterministically via single consistent snapshot replay
                    replaySingleSnapshot();
                    return;
                }
                emitEnvelope(ev, null);
                if ("done".equals(ev.eventType())) {
                    completeAndClose();
                    return;
                }
            }
        }

        /**
         * Single-snapshot poll tick: ONE auth check + ONE consistent repository snapshot query.
         */
        public synchronized void pollTick() {
            if (closed.get()) return;
            replaySingleSnapshot();
            if (!closed.get() && clock.millis() - lastActivityMs >= heartbeatIntervalMs) {
                lastActivityMs = clock.millis();
                try {
                    sink.onHeartbeat(lastActivityMs);
                } catch (Exception ex) {
                    unsubscribe();
                }
            }
        }

        private void replaySingleSnapshot() {
            if (closed.get()) return;
            if (authCheck != null && !authCheck.getAsBoolean()) {
                completeAndClose();
                return;
            }
            Optional<RunRepository.RunPollSnapshot> snapOpt = repository.pollSnapshot(runId, lastSentSeq, 200);
            if (snapOpt.isEmpty()) {
                completeAndClose();
                return;
            }
            RunRepository.RunPollSnapshot snap = snapOpt.get();
            RunRecord run = snap.run();
            List<EventRecord> records = snap.newEvents();
            for (int i = 0; i < records.size(); i++) {
                EventRecord rec = records.get(i);
                if (rec.seq() <= lastSentSeq) continue;
                EventEnvelope env = toEnvelope(rec);
                boolean isLast = (i == records.size() - 1);

                // If a clarify event was already answered (run no longer WAITING_USER or newer events exist),
                // tag superseded=true and continue streaming!
                if ("clarify".equals(env.eventType())
                        && (run.state() != RunState.WAITING_USER || !isLast)) {
                    Map<String, Object> patched = new LinkedHashMap<>(env.payload());
                    patched.put("superseded", true);
                    env = new EventEnvelope(env.runId(), env.seq(), env.eventType(), patched, env.createdAt());
                }

                emitEnvelope(env, run);
                if ("done".equals(env.eventType())) {
                    completeAndClose();
                    return;
                }
                if ("clarify".equals(env.eventType()) && run.state() == RunState.WAITING_USER && isLast) {
                    completeAndClose();
                    return;
                }
            }
            if (run.state().isTerminal() && lastSentSeq >= snap.lastSeq()) {
                completeAndClose();
            }
        }

        private void emitEnvelope(EventEnvelope env, RunRecord run) {
            try {
                sink.onEvent(env);
                lastSentSeq = env.seq();
                lastActivityMs = clock.millis();
            } catch (Exception ex) {
                unsubscribe();
            }
        }

        private void completeAndClose() {
            if (closed.compareAndSet(false, true)) {
                cleanup();
                try {
                    sink.onComplete();
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }

        public void unsubscribe() {
            if (closed.compareAndSet(false, true)) {
                cleanup();
            }
        }

        private void cleanup() {
            if (pollFuture != null) pollFuture.cancel(false);
            Set<Subscription> set = subscribers.get(runId);
            if (set != null) {
                set.remove(this);
                if (set.isEmpty()) subscribers.remove(runId, set);
            }
        }

        public long lastSentSeq() {
            return lastSentSeq;
        }
    }
}
