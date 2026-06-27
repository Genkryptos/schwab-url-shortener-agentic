package com.mayank.orchestrator.engine.governance;

import com.mayank.orchestrator.engine.domain.WorkflowContext;

/**
 * Context-aware predicate that decides whether a stage requires human approval before executing.
 *
 * <p>Evaluated after the entry gate (no point prompting for a stage that's about to be skipped)
 * and before {@code STAGE_ENTERED} is logged (the stage is considered un-started until approval
 * is granted). Rejection results in {@code SAFE_STOPPED}, not {@code STAGE_FAILED}.
 */
@FunctionalInterface
public interface ApprovalGate {

    /** Default — stage never requires approval. */
    ApprovalGate NEVER = ctx -> false;

    boolean requires(WorkflowContext ctx);
}
