package com.mayank.orchestrator.engine.observability;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Renders a run as a human-readable audit trace followed by its derived metrics summary. Both the
 * trace and the metrics come from the same {@link DecisionLog}, so the printed numbers always
 * reconcile with the printed events — there is no second source to disagree with.
 */
public final class AuditReport {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private AuditReport() {}

    /** Full report: the timestamped event trace followed by the derived metrics summary. */
    public static String render(String runId, DecisionLog log) {
        return renderTrace(runId, log) + renderMetrics(runId, log);
    }

    /** The reconstructable event trace alone — every transition, timestamped and run-correlated. */
    public static String renderTrace(String runId, DecisionLog log) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Audit trace: ").append(runId).append(" ===").append(System.lineSeparator());
        for (DecisionEvent e : log.events()) {
            sb.append(String.format("  %s  %-22s %-18s %s%n",
                    TIME.format(e.occurredAt()),
                    e.type(),
                    e.stageId() == null ? "-" : e.stageId(),
                    e.detail() == null ? "" : e.detail()));
        }
        return sb.toString();
    }

    /** The metrics summary alone, derived from the same log. */
    public static String renderMetrics(String runId, DecisionLog log) {
        WorkflowMetrics m = WorkflowMetrics.from(runId, log);
        StringBuilder sb = new StringBuilder();
        sb.append("=== Metrics: ").append(runId).append(" ===").append(System.lineSeparator());
        sb.append(String.format("  stages: entered=%d completed=%d failed=%d skipped=%d%n",
                m.stagesEntered(), m.stagesCompleted(), m.stagesFailed(), m.stagesSkipped()));
        sb.append(String.format("  success rate: %.1f%%%n", m.successRate() * 100));
        sb.append(String.format("  retries=%d fallbacks=%d rollbacks=%d compensationFailures=%d%n",
                m.retryCount(), m.fallbackCount(), m.rollbackCount(), m.compensationFailedCount()));
        sb.append(String.format(
                "  policyViolations=%d approvals(granted/rejected)=%d/%d safeStopped=%b%n",
                m.policyViolationCount(), m.approvalsGranted(), m.approvalsRejected(),
                m.safeStopped()));
        sb.append(String.format("  end-to-end latency: %s%n", human(m.endToEndLatency())));
        sb.append(String.format("  MTTR: %s%n",
                m.meanTimeToRecovery().isZero() ? "n/a" : human(m.meanTimeToRecovery())));
        return sb.toString();
    }

    private static String human(Duration d) {
        long millis = d.toMillis();
        return millis < 1000 ? millis + "ms" : String.format("%.3fs", millis / 1000.0);
    }
}
