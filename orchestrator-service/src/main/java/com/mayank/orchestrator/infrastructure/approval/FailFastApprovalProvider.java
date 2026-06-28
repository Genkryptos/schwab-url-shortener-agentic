package com.mayank.orchestrator.infrastructure.approval;

import com.mayank.orchestrator.engine.governance.ApprovalDecision;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;

/**
 * Selected when stdin is non-interactive (no TTY) and no auto-approval mode is set. Rather than
 * silently reject — which would safe-stop every run as if a human declined — it fails loudly with
 * guidance, so the operator knows exactly how to proceed.
 */
public class FailFastApprovalProvider implements ApprovalProvider {

    static final String GUIDANCE =
            "Release approval is required but stdin is non-interactive (no TTY). "
            + "Set APPROVAL_MODE=auto for an audited non-interactive approval, or attach a TTY "
            + "(e.g. `docker compose --profile orchestrator run` / a terminal) to use the human gate.";

    @Override
    public ApprovalDecision request(String workflowId, String stageId) {
        throw new IllegalStateException(GUIDANCE);
    }
}
