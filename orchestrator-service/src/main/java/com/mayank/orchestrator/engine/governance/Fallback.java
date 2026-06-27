package com.mayank.orchestrator.engine.governance;

import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;

/**
 * Alternate execution path invoked when all retry attempts are exhausted or a non-retryable
 * exception escapes {@code Stage.execute()}.
 *
 * <p>A fallback returning {@code Success} lets the workflow continue (e.g. serve cached data,
 * use a default value). A fallback returning {@code Failure} causes the engine to trigger rollback.
 * Returning {@code Skipped} is treated as {@code Success.empty()} — the stage is bypassed cleanly.
 */
@FunctionalInterface
public interface Fallback {

    /** Default: propagate the exhaustion as an explicit failure — there is no alternate path. */
    Fallback FAIL =
            (ctx, reason) -> new StageResult.Failure("retries exhausted — no fallback defined: " + reason);

    StageResult attempt(WorkflowContext ctx, String exhaustionReason);
}
