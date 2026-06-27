package com.mayank.orchestrator.engine.domain;

import com.mayank.orchestrator.engine.governance.ApprovalGate;
import com.mayank.orchestrator.engine.governance.Fallback;
import com.mayank.orchestrator.engine.governance.RetryPolicy;
import java.util.List;

public interface Stage {

    String id();

    List<String> dependsOn();

    default EntryGate entryGate() {
        return EntryGate.ALWAYS;
    }

    default ExitGate exitGate() {
        return ExitGate.ALWAYS;
    }

    default RetryPolicy retryPolicy() {
        return RetryPolicy.noRetry();
    }

    /**
     * Alternate path invoked when all retry attempts are exhausted or a non-retryable exception
     * escapes {@link #execute}. Returning {@code Success} lets the workflow continue; returning
     * {@code Failure} triggers rollback of completed prior stages.
     */
    default Fallback fallback() {
        return Fallback.FAIL;
    }

    /**
     * Whether this stage requires explicit human approval before it may execute.
     * Checked after the entry gate; rejection results in {@code SAFE_STOPPED}, not
     * {@code STAGE_FAILED}. Defaults to {@link ApprovalGate#NEVER}.
     */
    default ApprovalGate approvalGate() {
        return ApprovalGate.NEVER;
    }

    StageResult execute(WorkflowContext ctx);

    default void compensate(WorkflowContext ctx) {}
}
