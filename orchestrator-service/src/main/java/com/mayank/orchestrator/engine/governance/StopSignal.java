package com.mayank.orchestrator.engine.governance;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cooperative kill switch. The engine checks this between stages; the currently executing stage
 * always runs to completion (no mid-execution interrupt). A safe-stop is distinguishable from a
 * failure in the audit trail via {@code DecisionEvent.EventType.SAFE_STOPPED}.
 *
 * <p>Thread-safe: any thread may call {@link #requestStop()}; the engine polls on its own thread.
 */
public class StopSignal {

    private static final StopSignal NEVER = new StopSignal() {
        @Override
        public boolean isStopRequested() {
            return false;
        }

        @Override
        public void requestStop() {
            // intentional no-op: this signal never fires
        }
    };

    private final AtomicBoolean requested = new AtomicBoolean(false);

    public void requestStop() {
        requested.set(true);
    }

    public boolean isStopRequested() {
        return requested.get();
    }

    /** A signal that never fires — use when safe-stop is not needed. */
    public static StopSignal neverStop() {
        return NEVER;
    }
}
