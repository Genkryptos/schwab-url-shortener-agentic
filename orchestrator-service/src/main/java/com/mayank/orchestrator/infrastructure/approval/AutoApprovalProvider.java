package com.mayank.orchestrator.infrastructure.approval;

import com.mayank.orchestrator.engine.governance.ApprovalDecision;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import java.time.Instant;

/**
 * Opt-in non-interactive approver for container / CI runs (selected when {@code APPROVAL_MODE=auto}).
 * Approves automatically, but with a deliberately non-human {@link #APPROVER} identity so the audit
 * trail can never mislabel a machine approval as a human one — the governance story stays honest.
 */
public class AutoApprovalProvider implements ApprovalProvider {

    /** Audit identity recorded for machine approvals — intentionally not an OS username. */
    public static final String APPROVER = "non-interactive-auto-approver";

    @Override
    public ApprovalDecision request(String workflowId, String stageId) {
        return new ApprovalDecision(true, APPROVER, Instant.now());
    }
}
