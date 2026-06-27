package com.mayank.orchestrator.engine.execution;

import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.observability.WorkflowMetrics;

public record WorkflowResult(
        WorkflowContext finalContext,
        DecisionLog log,
        Outcome outcome,
        String failedStageId,
        String failureReason) {

    public enum Outcome {
        SUCCEEDED,
        FAILED,
        /** Cooperative stop was requested; no stage failed — distinguish in the audit trail. */
        SAFE_STOPPED
    }

    /** True only for {@link Outcome#SUCCEEDED}; false for FAILED and SAFE_STOPPED. */
    public boolean succeeded() {
        return outcome == Outcome.SUCCEEDED;
    }

    /** Reliability metrics derived purely from {@link #log()} — the single source of truth. */
    public WorkflowMetrics metrics() {
        return WorkflowMetrics.from(finalContext.workflowId(), log);
    }

    public static WorkflowResult succeeded(WorkflowContext ctx, DecisionLog log) {
        return new WorkflowResult(ctx, log, Outcome.SUCCEEDED, null, null);
    }

    public static WorkflowResult failed(
            WorkflowContext ctx, DecisionLog log, String stageId, String reason) {
        return new WorkflowResult(ctx, log, Outcome.FAILED, stageId, reason);
    }

    public static WorkflowResult safeStopped(WorkflowContext ctx, DecisionLog log) {
        return new WorkflowResult(ctx, log, Outcome.SAFE_STOPPED, null, null);
    }
}
