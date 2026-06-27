package com.mayank.orchestrator.engine.store;

import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Test double. Thread-safe for independent workflow IDs; concurrent access on the same ID races. */
public final class InMemoryStateStore implements StateStore {

    private final ConcurrentHashMap<String, WorkflowState> store = new ConcurrentHashMap<>();

    @Override
    public void save(WorkflowContext ctx, DecisionLog log) {
        store.put(ctx.workflowId(), new WorkflowState(ctx, log));
    }

    @Override
    public Optional<WorkflowState> load(String workflowId) {
        return Optional.ofNullable(store.get(workflowId));
    }
}
