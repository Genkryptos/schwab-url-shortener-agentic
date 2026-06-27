package com.mayank.orchestrator.engine.store;

import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import java.util.Optional;

/**
 * Persistence abstraction for workflow state. The engine is agnostic to the backing store:
 * in-memory for unit tests; Redis for runtime restart-survival.
 *
 * <p>Concurrent behavior: two engine instances running the <em>same</em> workflowId is undefined.
 * Different workflow IDs are fully independent.
 */
public interface StateStore {

    /** Persists the current context and decision log, overwriting any prior save for this ID. */
    void save(WorkflowContext ctx, DecisionLog log);

    /** Returns the last saved state, or empty if the workflow has never been saved. */
    Optional<WorkflowState> load(String workflowId);
}
