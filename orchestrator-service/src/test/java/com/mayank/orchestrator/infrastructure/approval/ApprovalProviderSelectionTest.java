package com.mayank.orchestrator.infrastructure.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mayank.orchestrator.engine.governance.ApprovalDecision;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ApprovalProviderSelectionTest {

    // ── selection ──────────────────────────────────────────────────────────────

    @Test
    void autoMode_alwaysSelectsAutoApprover_evenWithTty() {
        assertThat(ApprovalConfig.select(true, false)).isInstanceOf(AutoApprovalProvider.class);
        assertThat(ApprovalConfig.select(true, true)).isInstanceOf(AutoApprovalProvider.class);
    }

    @Test
    void interactiveTty_noAuto_selectsHumanConsoleGate() {
        assertThat(ApprovalConfig.select(false, true)).isInstanceOf(ConsoleApprovalProvider.class);
    }

    @Test
    void nonInteractive_noAuto_selectsFailFast() {
        assertThat(ApprovalConfig.select(false, false)).isInstanceOf(FailFastApprovalProvider.class);
    }

    // ── mode parsing ────────────────────────────────────────────────────────────

    @Test
    void isAutoMode_trueFor_envProperty_and_flag_falseOtherwise() {
        assertThat(ApprovalConfig.isAutoMode(new MockEnvironment())).isFalse();
        assertThat(ApprovalConfig.isAutoMode(new MockEnvironment().withProperty("APPROVAL_MODE", "auto")))
                .isTrue();
        assertThat(ApprovalConfig.isAutoMode(
                new MockEnvironment().withProperty("orchestrator.approval.mode", "auto"))).isTrue();
        assertThat(ApprovalConfig.isAutoMode(new MockEnvironment().withProperty("auto-approve", "")))
                .isTrue();
        assertThat(ApprovalConfig.isAutoMode(new MockEnvironment().withProperty("APPROVAL_MODE", "manual")))
                .isFalse();
    }

    // ── provider behaviours ──────────────────────────────────────────────────────

    @Test
    void autoApprover_approves_withNonHumanIdentity() {
        ApprovalDecision decision = new AutoApprovalProvider().request("wf", "release");
        assertThat(decision.approved()).isTrue();
        assertThat(decision.approver()).isEqualTo(AutoApprovalProvider.APPROVER);
        assertThat(decision.approver()).isNotEqualTo(System.getProperty("user.name"));
    }

    @Test
    void failFast_throwsWithGuidance_notARejection() {
        assertThatThrownBy(() -> new FailFastApprovalProvider().request("wf", "release"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APPROVAL_MODE=auto")
                .hasMessageContaining("TTY");
    }
}
