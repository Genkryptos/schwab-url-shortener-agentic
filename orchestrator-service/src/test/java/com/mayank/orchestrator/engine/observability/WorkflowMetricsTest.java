package com.mayank.orchestrator.engine.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.Fallback;
import com.mayank.orchestrator.engine.governance.RetryPolicy;
import com.mayank.orchestrator.engine.governance.RetryableException;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WorkflowMetricsTest {

    // -----------------------------------------------------------------------
    // Deterministic derivation from a hand-built log with explicit timestamps
    // -----------------------------------------------------------------------

    /**
     * A synthetic failed run: A completes, B retries twice then completes, C fails and the workflow
     * rolls back B and A. Explicit timestamps make latency and MTTR exactly assertable.
     */
    @Test
    void from_syntheticLog_derivesCountsLatencyAndMttrExactly() {
        String id = "wf-synthetic";
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        DecisionLog log = new DecisionLog(List.of(
                ev(id, "A", EventType.STAGE_ENTERED, t0),
                ev(id, "A", EventType.STAGE_COMPLETED, t0.plusSeconds(1)),
                ev(id, "B", EventType.STAGE_ENTERED, t0.plusSeconds(1)),
                ev(id, "B", EventType.STAGE_RETRYING, t0.plusSeconds(2)),
                ev(id, "B", EventType.STAGE_RETRYING, t0.plusSeconds(3)),
                ev(id, "B", EventType.STAGE_COMPLETED, t0.plusSeconds(4)),
                ev(id, "C", EventType.STAGE_ENTERED, t0.plusSeconds(4)),
                ev(id, "C", EventType.STAGE_FAILED, t0.plusSeconds(5)),
                ev(id, "C", EventType.COMPENSATION_TRIGGERED, t0.plusSeconds(5)),
                ev(id, null, EventType.ROLLBACK_STARTED, t0.plusSeconds(6)),
                ev(id, "B", EventType.ROLLBACK_COMPENSATED, t0.plusSeconds(7)),
                ev(id, "A", EventType.ROLLBACK_COMPENSATED, t0.plusSeconds(8))));

        WorkflowMetrics m = WorkflowMetrics.from(id, log);

        assertThat(m.runId()).isEqualTo(id);
        assertThat(m.stagesEntered()).isEqualTo(3);
        assertThat(m.stagesCompleted()).isEqualTo(2);
        assertThat(m.stagesFailed()).isEqualTo(1);
        assertThat(m.retryCount()).isEqualTo(2);
        assertThat(m.rollbackCount()).isEqualTo(2);
        assertThat(m.successRate()).isEqualTo(2.0 / 3, within(1e-9));
        assertThat(m.endToEndLatency()).isEqualTo(Duration.ofSeconds(8));
        // Recovery episodes: B (retry@+2 → complete@+4 = 2s) and rollback (+6 → +8 = 2s) → mean 2s.
        assertThat(m.meanTimeToRecovery()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void from_emptyLog_isAllZero_successRateOne() {
        WorkflowMetrics m = WorkflowMetrics.from("wf-empty", DecisionLog.empty());

        assertThat(m.stagesEntered()).isZero();
        assertThat(m.successRate()).isEqualTo(1.0);
        assertThat(m.endToEndLatency()).isEqualTo(Duration.ZERO);
        assertThat(m.meanTimeToRecovery()).isEqualTo(Duration.ZERO);
    }

    // -----------------------------------------------------------------------
    // REQUIRED: metrics reconcile with the audit trail on an injected failure
    // -----------------------------------------------------------------------

    /**
     * REQUIRED: a real run with an injected failure (B retries to exhaustion → fallback fails →
     * rollback of A) produces metrics whose counts equal the corresponding event counts in the
     * audit log — proving metrics are derived from the log, not tracked separately.
     */
    @Test
    void metrics_reconcileWithAuditTrail_onInjectedFailure() {
        var engine = new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp());

        Stage a = new Stage() {
            @Override public String id() { return "A"; }
            @Override public List<String> dependsOn() { return List.of(); }
            @Override public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }
            @Override public void compensate(WorkflowContext ctx) { /* recorded as rollback */ }
        };
        var bAttempts = new AtomicInteger();
        Stage b = new Stage() {
            @Override public String id() { return "B"; }
            @Override public List<String> dependsOn() { return List.of("A"); }
            @Override public RetryPolicy retryPolicy() {
                return RetryPolicy.of(3, Duration.ZERO);
            }
            @Override public Fallback fallback() {
                return (ctx, reason) -> new StageResult.Failure("fallback also failed");
            }
            @Override public StageResult execute(WorkflowContext ctx) {
                bAttempts.incrementAndGet();
                throw new RetryableException("transient");
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b)), WorkflowContext.start("wf-reconcile"));

        WorkflowMetrics m = result.metrics();
        List<DecisionEvent> events = result.log().events();

        assertThat(result.succeeded()).isFalse();
        assertThat(m.runId()).isEqualTo("wf-reconcile");
        assertThat(m.retryCount()).isEqualTo(countOf(events, EventType.STAGE_RETRYING));
        assertThat(m.fallbackCount()).isEqualTo(countOf(events, EventType.FALLBACK_ATTEMPTED));
        assertThat(m.rollbackCount()).isEqualTo(countOf(events, EventType.ROLLBACK_COMPENSATED));
        assertThat(m.stagesCompleted()).isEqualTo(countOf(events, EventType.STAGE_COMPLETED));
        assertThat(m.stagesFailed()).isEqualTo(countOf(events, EventType.STAGE_FAILED));
        assertThat(m.stagesEntered()).isEqualTo(countOf(events, EventType.STAGE_ENTERED));

        // A completed then rolled back; B never completed → 1/2 stages succeeded.
        assertThat(m.stagesCompleted()).isEqualTo(1);
        assertThat(m.rollbackCount()).isEqualTo(1);
        assertThat(m.successRate()).isEqualTo(0.5, within(1e-9));
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private static DecisionEvent ev(String id, String stageId, EventType type, Instant at) {
        return new DecisionEvent(id, stageId, type, null, at);
    }

    private static long countOf(List<DecisionEvent> events, EventType type) {
        return events.stream().filter(e -> e.type() == type).count();
    }
}
