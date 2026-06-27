package com.mayank.orchestrator.engine.governance;

import java.time.Instant;

/**
 * Strategy for requesting human (or automated) approval before a high-impact stage executes.
 *
 * <p>Injectable: production wires {@code ConsoleApprovalProvider}; tests supply a lambda.
 * The interface carries no Spring dependency so the engine core stays framework-free.
 */
@FunctionalInterface
public interface ApprovalProvider {

    ApprovalDecision request(String workflowId, String stageId);

    /**
     * Sentinel used when no approval gates are declared — auto-approves every request so the
     * default {@link com.mayank.orchestrator.engine.execution.WorkflowEngine} constructors remain
     * backward-compatible.
     */
    static ApprovalProvider autoApprove() {
        return (workflowId, stageId) -> new ApprovalDecision(true, "auto", Instant.now());
    }
}
