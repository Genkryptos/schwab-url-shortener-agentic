package com.mayank.orchestrator.engine.policy;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.WorkflowContext;

/**
 * A single composable guardrail evaluated before every stage executes.
 *
 * <p>Rules are data/objects — add new ones by implementing this interface and registering them
 * with the {@link PolicyEngine}. No if-chains in the engine core.
 *
 * <p>Rules operate on the current {@link WorkflowContext} (what prior stages produced) and the
 * {@link Stage} being evaluated (its metadata/id). They cannot observe stage internals.
 */
public interface PolicyRule {

    String name();

    PolicyVerdict evaluate(WorkflowContext ctx, Stage stage);
}
