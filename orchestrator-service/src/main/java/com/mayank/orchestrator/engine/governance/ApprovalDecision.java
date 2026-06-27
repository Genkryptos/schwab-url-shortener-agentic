package com.mayank.orchestrator.engine.governance;

import java.time.Instant;

/**
 * Immutable outcome of a human (or injected) approval request.
 *
 * <p>{@code approver} identifies who made the decision (e.g. OS username for CLI, service account
 * for an automated gate). {@code decidedAt} becomes the {@code occurredAt} timestamp stored in the
 * {@link com.mayank.orchestrator.engine.domain.DecisionEvent}, so the audit trail reflects when
 * the human actually responded, not when the engine processed the response.
 */
public record ApprovalDecision(boolean approved, String approver, Instant decidedAt) {}
