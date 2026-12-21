package io.dataanaagent.runtime.state;

import io.dataanaagent.spi.storage.RunState;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Strict 8-state finite state machine for durable analysis runs:
 * QUEUED -> RUNNING <-> WAITING_TOOL / WAITING_USER -> COMPLETED | PARTIAL | FAILED | CANCELLED.
 */
public final class RunStateMachine {

    public static final class IllegalStateTransitionException extends RuntimeException {
        public IllegalStateTransitionException(RunState from, RunState to) {
            super("Illegal run state transition: " + from + " -> " + to);
        }
    }

    private static final Map<RunState, Set<RunState>> ALLOWED = new EnumMap<>(RunState.class);

    static {
        ALLOWED.put(RunState.QUEUED, EnumSet.of(
                RunState.RUNNING, RunState.CANCELLED, RunState.FAILED));
        ALLOWED.put(RunState.RUNNING, EnumSet.of(
                RunState.RUNNING, RunState.WAITING_TOOL, RunState.WAITING_USER,
                RunState.COMPLETED, RunState.PARTIAL, RunState.FAILED, RunState.CANCELLED));
        ALLOWED.put(RunState.WAITING_TOOL, EnumSet.of(
                RunState.RUNNING, RunState.WAITING_TOOL, RunState.PARTIAL, RunState.FAILED, RunState.CANCELLED));
        ALLOWED.put(RunState.WAITING_USER, EnumSet.of(
                RunState.QUEUED, RunState.PARTIAL, RunState.FAILED, RunState.CANCELLED));
        ALLOWED.put(RunState.COMPLETED, EnumSet.noneOf(RunState.class));
        ALLOWED.put(RunState.PARTIAL, EnumSet.noneOf(RunState.class));
        ALLOWED.put(RunState.FAILED, EnumSet.noneOf(RunState.class));
        ALLOWED.put(RunState.CANCELLED, EnumSet.noneOf(RunState.class));
    }

    private RunStateMachine() {}

    public static boolean canTransition(RunState from, RunState to) {
        if (from == null || to == null) return false;
        return ALLOWED.getOrDefault(from, Set.of()).contains(to);
    }

    public static void assertTransition(RunState from, RunState to) {
        if (!canTransition(from, to)) {
            throw new IllegalStateTransitionException(from, to);
        }
    }
}
