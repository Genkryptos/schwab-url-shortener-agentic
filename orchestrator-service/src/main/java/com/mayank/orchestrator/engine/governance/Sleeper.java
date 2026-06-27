package com.mayank.orchestrator.engine.governance;

import java.time.Duration;

/**
 * Abstracts thread sleep so retry backoff is injectable and tests never block.
 *
 * <p>Production: {@link #real()} sleeps the calling thread; interrupt is handled by re-flagging
 * the thread and returning early (the retry loop continues without further delay).
 * Tests: {@link #noOp()} returns immediately, keeping tests deterministic and fast.
 */
@FunctionalInterface
public interface Sleeper {

    void sleep(Duration duration);

    static Sleeper real() {
        return duration -> {
            if (duration.isZero()) return;
            try {
                Thread.sleep(duration.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    static Sleeper noOp() {
        return duration -> {};
    }
}
