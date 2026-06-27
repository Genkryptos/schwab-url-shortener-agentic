package com.mayank.orchestrator.engine.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AuditReportTest {

    @Test
    void render_includesEveryEvent_andAMetricsSummaryThatReconciles() {
        String id = "wf-report";
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        DecisionLog log = new DecisionLog(List.of(
                new DecisionEvent(id, "A", EventType.STAGE_ENTERED, null, t0),
                new DecisionEvent(id, "A", EventType.STAGE_RETRYING, "attempt 1: boom",
                        t0.plusSeconds(1)),
                new DecisionEvent(id, "A", EventType.STAGE_COMPLETED, null, t0.plusSeconds(2)),
                new DecisionEvent(id, "B", EventType.STAGE_ENTERED, null, t0.plusSeconds(2)),
                new DecisionEvent(id, "B", EventType.STAGE_FAILED, "bad", t0.plusSeconds(3)),
                new DecisionEvent(id, null, EventType.ROLLBACK_STARTED, null, t0.plusSeconds(3)),
                new DecisionEvent(id, "A", EventType.ROLLBACK_COMPENSATED, null,
                        t0.plusSeconds(4))));

        String report = AuditReport.render(id, log);

        // Trace: header + every event type rendered, correlated by run id.
        assertThat(report).contains("=== Audit trace: " + id + " ===");
        assertThat(report)
                .contains("STAGE_ENTERED")
                .contains("STAGE_RETRYING")
                .contains("STAGE_COMPLETED")
                .contains("STAGE_FAILED")
                .contains("ROLLBACK_STARTED")
                .contains("ROLLBACK_COMPENSATED")
                .contains("attempt 1: boom");

        // Metrics summary: numbers reconcile with the events above.
        assertThat(report).contains("=== Metrics: " + id + " ===");
        assertThat(report).contains("entered=2 completed=1 failed=1");
        assertThat(report).contains("success rate: 50.0%");
        assertThat(report).contains("retries=1");
        assertThat(report).contains("rollbacks=1");
        // A retried@+1 then completed@+2 (1s); rollback +3→+4 (1s) → MTTR 1s.
        assertThat(report).contains("MTTR: 1.000s");
        assertThat(report).contains("end-to-end latency: 4.000s");
    }

    @Test
    void render_cleanRun_showsMttrNotApplicable() {
        String id = "wf-clean";
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        DecisionLog log = new DecisionLog(List.of(
                new DecisionEvent(id, "A", EventType.STAGE_ENTERED, null, t0),
                new DecisionEvent(id, "A", EventType.STAGE_COMPLETED, null, t0.plusSeconds(1))));

        String report = AuditReport.render(id, log);

        assertThat(report).contains("success rate: 100.0%");
        assertThat(report).contains("MTTR: n/a");
    }
}
