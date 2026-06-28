package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.ApprovalDecision;
import com.mayank.orchestrator.engine.governance.ApprovalGate;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import com.mayank.orchestrator.infrastructure.approval.AutoApprovalProvider;
import com.mayank.orchestrator.infrastructure.approval.FailFastApprovalProvider;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ApprovalGateTest {

    // ── helpers ──────────────────────────────────────────────────────────────

    private static WorkflowEngine engineWith(ApprovalProvider provider) {
        return new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp(), provider);
    }

    /** A single stage that always requires approval and records whether execute() was called. */
    private static Stage gatedStage(String id, AtomicBoolean executed) {
        return new Stage() {
            @Override public String id() { return id; }
            @Override public List<String> dependsOn() { return List.of(); }
            @Override public ApprovalGate approvalGate() { return ctx -> true; }
            @Override public StageResult execute(WorkflowContext ctx) {
                executed.set(true);
                return StageResult.Success.of("done", true);
            }
        };
    }

    private static ApprovalProvider approve(String approver) {
        return (wfId, stageId) -> new ApprovalDecision(true, approver, Instant.now());
    }

    private static ApprovalProvider reject(String approver) {
        return (wfId, stageId) -> new ApprovalDecision(false, approver, Instant.now());
    }

    // ── REQUIRED tests ───────────────────────────────────────────────────────

    /**
     * REQUIRED: approval granted → stage executes and APPROVAL_GRANTED is in the audit log.
     * Event sequence must be: APPROVAL_REQUESTED → APPROVAL_GRANTED → STAGE_ENTERED → STAGE_COMPLETED.
     */
    @Test
    void approve_stageExecutes_andIsFullyAudited() {
        var executed = new AtomicBoolean(false);
        WorkflowResult result = engineWith(approve("alice"))
                .run(new DependencyGraph(List.of(gatedStage("release", executed))),
                        WorkflowContext.start("wf-approve"));

        assertThat(result.succeeded()).isTrue();
        assertThat(executed.get()).isTrue();
        assertThat(result.finalContext().get("done")).contains(true);

        var events = result.log().forStage("release");
        assertThat(events)
                .extracting(DecisionEvent::type)
                .containsSequence(
                        EventType.APPROVAL_REQUESTED,
                        EventType.APPROVAL_GRANTED,
                        EventType.STAGE_ENTERED,
                        EventType.STAGE_COMPLETED);

        // Approver name is audited
        assertThat(events)
                .filteredOn(e -> e.type() == EventType.APPROVAL_GRANTED)
                .singleElement()
                .satisfies(e -> assertThat(e.detail()).contains("alice"));
    }

    /**
     * REQUIRED: approval rejected → safe-stops without executing the stage.
     * APPROVAL_REJECTED and SAFE_STOPPED appear in the log; STAGE_ENTERED does not.
     */
    @Test
    void reject_safeStops_stageNeverExecutes() {
        var executed = new AtomicBoolean(false);
        WorkflowResult result = engineWith(reject("bob"))
                .run(new DependencyGraph(List.of(gatedStage("release", executed))),
                        WorkflowContext.start("wf-reject"));

        assertThat(result.outcome()).isEqualTo(WorkflowResult.Outcome.SAFE_STOPPED);
        assertThat(result.succeeded()).isFalse();
        assertThat(executed.get()).isFalse(); // stage never ran

        var events = result.log().forStage("release");
        assertThat(events)
                .extracting(DecisionEvent::type)
                .containsSequence(EventType.APPROVAL_REQUESTED, EventType.APPROVAL_REJECTED);
        assertThat(events)
                .noneMatch(e -> e.type() == EventType.STAGE_ENTERED);

        // Workflow-level SAFE_STOPPED is also present
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.SAFE_STOPPED);

        // Approver name is audited even on rejection
        assertThat(events)
                .filteredOn(e -> e.type() == EventType.APPROVAL_REJECTED)
                .singleElement()
                .satisfies(e -> assertThat(e.detail()).contains("bob"));
    }

    /**
     * REQUIRED: both approve and reject paths record the approver name and a non-null timestamp
     * in the DecisionEvent, so the audit trail is attributable and temporally ordered.
     */
    @Test
    void approvalDecision_recordsApproverAndTimestamp_inBothDirections() {
        var beforeApprove = Instant.now();
        WorkflowResult approved = engineWith(approve("carol"))
                .run(new DependencyGraph(List.of(gatedStage("S", new AtomicBoolean()))),
                        WorkflowContext.start("wf-ts-approve"));

        DecisionEvent grantedEvent = approved.log().forStage("S").stream()
                .filter(e -> e.type() == EventType.APPROVAL_GRANTED)
                .findFirst()
                .orElseThrow();
        assertThat(grantedEvent.detail()).isEqualTo("approver=carol");
        assertThat(grantedEvent.occurredAt()).isAfterOrEqualTo(beforeApprove);

        var beforeReject = Instant.now();
        WorkflowResult rejected = engineWith(reject("dave"))
                .run(new DependencyGraph(List.of(gatedStage("S", new AtomicBoolean()))),
                        WorkflowContext.start("wf-ts-reject"));

        DecisionEvent rejectedEvent = rejected.log().forStage("S").stream()
                .filter(e -> e.type() == EventType.APPROVAL_REJECTED)
                .findFirst()
                .orElseThrow();
        assertThat(rejectedEvent.detail()).isEqualTo("approver=dave");
        assertThat(rejectedEvent.occurredAt()).isAfterOrEqualTo(beforeReject);
    }

    /**
     * An approval gate inside a parallel wave is a misconfiguration: human approval is inherently
     * sequential and must not be silently skipped. The engine fails fast.
     */
    @Test
    void approvalGate_insideParallelWave_failsFast() {
        // Two root stages form a single parallel wave; one of them requires approval.
        Stage gated = gatedStage("gated", new AtomicBoolean());
        Stage plain = new Stage() {
            @Override public String id() { return "plain"; }
            @Override public List<String> dependsOn() { return List.of(); }
            @Override public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }
        };

        WorkflowEngine engine = engineWith(approve("alice"));
        DependencyGraph graph = new DependencyGraph(List.of(gated, plain));

        assertThatThrownBy(() -> engine.run(graph, WorkflowContext.start("wf-wave-approval")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Approval gate is not supported inside a parallel wave")
                .hasMessageContaining("gated");
    }

    // ── non-interactive approval (FIX 3) ──────────────────────────────────────

    /**
     * Non-interactive auto-approval proceeds, and the audit records a machine approver — never a
     * human username — so the governance story stays honest.
     */
    @Test
    void autoApprover_proceeds_andAuditRecordsMachineApprover() {
        var executed = new AtomicBoolean(false);
        WorkflowResult result = engineWith(new AutoApprovalProvider())
                .run(new DependencyGraph(List.of(gatedStage("release", executed))),
                        WorkflowContext.start("wf-auto"));

        assertThat(result.succeeded()).isTrue();
        assertThat(executed.get()).isTrue();
        DecisionEvent granted = result.log().forStage("release").stream()
                .filter(e -> e.type() == EventType.APPROVAL_GRANTED)
                .findFirst().orElseThrow();
        // Machine identity, exactly — never mislabeled as a human approval.
        assertThat(granted.detail()).isEqualTo("approver=" + AutoApprovalProvider.APPROVER);
    }

    /**
     * Non-interactive WITHOUT auto-approval fails loudly (an exception with guidance) — distinct
     * from a human rejection, which would safe-stop with a {@code SAFE_STOPPED} result.
     */
    @Test
    void nonInteractiveWithoutAuto_failsLoudly_notSilentSafeStop() {
        WorkflowEngine engine = engineWith(new FailFastApprovalProvider());
        DependencyGraph graph = new DependencyGraph(List.of(gatedStage("release", new AtomicBoolean())));

        assertThatThrownBy(() -> engine.run(graph, WorkflowContext.start("wf-noauth")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APPROVAL_MODE=auto");
    }
}
