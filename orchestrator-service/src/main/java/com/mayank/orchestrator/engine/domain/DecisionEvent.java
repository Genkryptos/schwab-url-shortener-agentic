package com.mayank.orchestrator.engine.domain;

import java.time.Instant;

public record DecisionEvent(
        String workflowId, String stageId, EventType type, String detail, Instant occurredAt) {

    public enum EventType {
        // ── Normal transitions ──────────────────────────────────────────────
        STAGE_ENTERED,
        STAGE_SKIPPED,
        STAGE_COMPLETED,
        STAGE_FAILED,
        COMPENSATION_TRIGGERED,

        // ── Governance ──────────────────────────────────────────────────────
        /** A RetryableException was caught; another attempt will follow. */
        STAGE_RETRYING,
        /** All retries exhausted (or non-retryable exception); fallback is being invoked. */
        FALLBACK_ATTEMPTED,
        /** Rollback sweep of all previously completed stages has begun. */
        ROLLBACK_STARTED,
        /** A completed stage was compensated as part of a rollback sweep. */
        ROLLBACK_COMPENSATED,
        /**
         * A stage's {@code compensate()} threw while being rolled back. The rollback sweep
         * continues (best-effort), but the failure is recorded so the audit trail never hides a
         * compensation that did not complete.
         */
        COMPENSATION_FAILED,
        /** Cooperative stop was requested; workflow halted at a safe point. */
        SAFE_STOPPED,

        // ── Human-in-the-loop ───────────────────────────────────────────────
        /** Engine paused and is awaiting a human decision before the stage may proceed. */
        APPROVAL_REQUESTED,
        /** A human (or injected provider) granted approval; stage will now execute. */
        APPROVAL_GRANTED,
        /** A human (or injected provider) rejected approval; workflow will safe-stop. */
        APPROVAL_REJECTED,

        // ── Policy guardrails ────────────────────────────────────────────────
        /**
         * A {@link com.mayank.orchestrator.engine.policy.PolicyRule} blocked the stage
         * pre-execution. Detail encodes {@code rule: reason}; workflow fails with rollback.
         */
        POLICY_VIOLATED,

        // ── Dynamic re-planning ─────────────────────────────────────────────
        /**
         * An upstream artifact changed; re-planning began. Detail encodes the changed stage(s)
         * and the stale downstream set that will be re-executed.
         */
        REPLAN_TRIGGERED,
        /** A downstream stage was marked stale by a re-plan and will be re-executed. */
        STAGE_STALE
    }

    // ── existing factory methods ────────────────────────────────────────────

    public static DecisionEvent entered(String workflowId, String stageId) {
        return new DecisionEvent(workflowId, stageId, EventType.STAGE_ENTERED, null, Instant.now());
    }

    public static DecisionEvent skipped(String workflowId, String stageId, String reason) {
        return new DecisionEvent(
                workflowId, stageId, EventType.STAGE_SKIPPED, reason, Instant.now());
    }

    public static DecisionEvent completed(String workflowId, String stageId) {
        return new DecisionEvent(
                workflowId, stageId, EventType.STAGE_COMPLETED, null, Instant.now());
    }

    public static DecisionEvent failed(String workflowId, String stageId, String reason) {
        return new DecisionEvent(
                workflowId, stageId, EventType.STAGE_FAILED, reason, Instant.now());
    }

    public static DecisionEvent compensationTriggered(String workflowId, String stageId) {
        return new DecisionEvent(
                workflowId, stageId, EventType.COMPENSATION_TRIGGERED, null, Instant.now());
    }

    // ── governance factory methods ──────────────────────────────────────────

    public static DecisionEvent retrying(
            String workflowId, String stageId, int attempt, String reason) {
        return new DecisionEvent(
                workflowId,
                stageId,
                EventType.STAGE_RETRYING,
                "attempt " + attempt + ": " + reason,
                Instant.now());
    }

    public static DecisionEvent fallbackAttempted(String workflowId, String stageId) {
        return new DecisionEvent(
                workflowId, stageId, EventType.FALLBACK_ATTEMPTED, null, Instant.now());
    }

    /** stageId is null — rollback is a workflow-level event, not tied to one stage. */
    public static DecisionEvent rollbackStarted(String workflowId) {
        return new DecisionEvent(workflowId, null, EventType.ROLLBACK_STARTED, null, Instant.now());
    }

    public static DecisionEvent rollbackCompensated(String workflowId, String stageId) {
        return new DecisionEvent(
                workflowId, stageId, EventType.ROLLBACK_COMPENSATED, null, Instant.now());
    }

    public static DecisionEvent compensationFailed(
            String workflowId, String stageId, String reason) {
        return new DecisionEvent(
                workflowId, stageId, EventType.COMPENSATION_FAILED, reason, Instant.now());
    }

    /** stageId is null — safe-stop is a workflow-level event, not tied to one stage. */
    public static DecisionEvent safeStopped(String workflowId) {
        return new DecisionEvent(workflowId, null, EventType.SAFE_STOPPED, null, Instant.now());
    }

    // ── human-in-the-loop factory methods ──────────────────────────────────

    public static DecisionEvent approvalRequested(String workflowId, String stageId) {
        return new DecisionEvent(
                workflowId, stageId, EventType.APPROVAL_REQUESTED, null, Instant.now());
    }

    /** {@code decidedAt} records when the human responded, not when the engine processed it. */
    public static DecisionEvent approvalGranted(
            String workflowId, String stageId, String approver, Instant decidedAt) {
        return new DecisionEvent(
                workflowId, stageId, EventType.APPROVAL_GRANTED, "approver=" + approver, decidedAt);
    }

    public static DecisionEvent approvalRejected(
            String workflowId, String stageId, String approver, Instant decidedAt) {
        return new DecisionEvent(
                workflowId, stageId, EventType.APPROVAL_REJECTED, "approver=" + approver, decidedAt);
    }

    // ── policy factory method ───────────────────────────────────────────────

    /** Detail encodes the rule name and reason separated by {@code ": "} for audit queries. */
    public static DecisionEvent policyViolated(
            String workflowId, String stageId, String rule, String reason) {
        return new DecisionEvent(
                workflowId, stageId, EventType.POLICY_VIOLATED, rule + ": " + reason, Instant.now());
    }

    // ── re-planning factory methods ─────────────────────────────────────────

    /** stageId is null — re-plan is a workflow-level event. Detail encodes changed → stale sets. */
    public static DecisionEvent replanTriggered(
            String workflowId, java.util.Collection<String> changed, java.util.Collection<String> stale) {
        return new DecisionEvent(
                workflowId,
                null,
                EventType.REPLAN_TRIGGERED,
                "changed=" + changed + " stale=" + stale,
                Instant.now());
    }

    public static DecisionEvent stageStale(String workflowId, String stageId) {
        return new DecisionEvent(workflowId, stageId, EventType.STAGE_STALE, null, Instant.now());
    }
}
