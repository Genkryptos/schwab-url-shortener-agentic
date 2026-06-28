package com.mayank.orchestrator.infrastructure.approval;

import com.mayank.orchestrator.engine.governance.ApprovalDecision;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Scanner;

/**
 * Interactive (human) implementation of {@link ApprovalProvider}, selected by {@link ApprovalConfig}
 * when a TTY is present.
 *
 * <p>Prints a prompt to stdout and blocks until the operator types {@code y} / {@code yes}
 * (case-insensitive) or anything else (interpreted as rejection). The OS username is recorded as
 * the approver so the {@link com.mayank.orchestrator.engine.domain.DecisionEvent} audit trail
 * identifies who made the decision.
 *
 * <p>Swap this for a Slack/PagerDuty/webhook implementation without touching the engine core.
 */
public class ConsoleApprovalProvider implements ApprovalProvider {

    private final Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8);

    @Override
    public ApprovalDecision request(String workflowId, String stageId) {
        System.out.printf(
                "%nStage '%s' requires approval (workflow: %s)%n  Approve? [y/N]: ",
                stageId, workflowId);
        System.out.flush();
        String input = scanner.hasNextLine() ? scanner.nextLine().trim() : "";
        boolean approved = input.equalsIgnoreCase("y") || input.equalsIgnoreCase("yes");
        String approver = System.getProperty("user.name", "operator");
        return new ApprovalDecision(approved, approver, Instant.now());
    }
}
