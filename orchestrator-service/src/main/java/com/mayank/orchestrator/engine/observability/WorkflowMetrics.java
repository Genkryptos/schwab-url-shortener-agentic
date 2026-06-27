package com.mayank.orchestrator.engine.observability;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-run reliability metrics derived <strong>entirely</strong> from the {@link DecisionLog} — the
 * single source of truth. There is deliberately no parallel bookkeeping in the engine that could
 * drift from the audit trail: {@link #from(String, DecisionLog)} is a pure function of the log, so
 * any persisted run can be re-measured identically after the fact.
 *
 * <p>Definitions:
 * <ul>
 *   <li><b>successRate</b> — {@code completed / entered} stages (1.0 for an empty run).
 *   <li><b>retryCount</b> — number of {@code STAGE_RETRYING} events.
 *   <li><b>rollbackCount</b> — number of {@code ROLLBACK_COMPENSATED} events (stages unwound).
 *   <li><b>endToEndLatency</b> — span between the earliest and latest event timestamp.
 *   <li><b>meanTimeToRecovery</b> — mean duration of recovery episodes: each stage that retried and
 *       then completed (first retry → completion), plus the rollback sweep (start → last
 *       compensation). {@code ZERO} when there were no such episodes.
 * </ul>
 */
public record WorkflowMetrics(
        String runId,
        long stagesEntered,
        long stagesCompleted,
        long stagesFailed,
        long stagesSkipped,
        long retryCount,
        long fallbackCount,
        long rollbackCount,
        long compensationFailedCount,
        long policyViolationCount,
        long approvalsGranted,
        long approvalsRejected,
        boolean safeStopped,
        double successRate,
        Duration endToEndLatency,
        Duration meanTimeToRecovery) {

    public static WorkflowMetrics from(String runId, DecisionLog log) {
        List<DecisionEvent> events = log.events();

        long entered = count(events, EventType.STAGE_ENTERED);
        long completed = count(events, EventType.STAGE_COMPLETED);

        double successRate = entered == 0 ? 1.0 : (double) completed / entered;

        return new WorkflowMetrics(
                runId,
                entered,
                completed,
                count(events, EventType.STAGE_FAILED),
                count(events, EventType.STAGE_SKIPPED),
                count(events, EventType.STAGE_RETRYING),
                count(events, EventType.FALLBACK_ATTEMPTED),
                count(events, EventType.ROLLBACK_COMPENSATED),
                count(events, EventType.COMPENSATION_FAILED),
                count(events, EventType.POLICY_VIOLATED),
                count(events, EventType.APPROVAL_GRANTED),
                count(events, EventType.APPROVAL_REJECTED),
                events.stream().anyMatch(e -> e.type() == EventType.SAFE_STOPPED),
                successRate,
                endToEndLatency(events),
                meanTimeToRecovery(events));
    }

    private static long count(List<DecisionEvent> events, EventType type) {
        return events.stream().filter(e -> e.type() == type).count();
    }

    /** Min/max scan (not first/last): merged parallel branches and approval timestamps may reorder. */
    private static Duration endToEndLatency(List<DecisionEvent> events) {
        if (events.size() < 2) {
            return Duration.ZERO;
        }
        Instant min = events.get(0).occurredAt();
        Instant max = min;
        for (DecisionEvent e : events) {
            if (e.occurredAt().isBefore(min)) {
                min = e.occurredAt();
            }
            if (e.occurredAt().isAfter(max)) {
                max = e.occurredAt();
            }
        }
        return Duration.between(min, max);
    }

    private static Duration meanTimeToRecovery(List<DecisionEvent> events) {
        List<Duration> episodes = new ArrayList<>();

        // Episode type 1: a stage that retried and then recovered (first retry → completion).
        Map<String, Instant> firstRetry = new LinkedHashMap<>();
        Map<String, Instant> completion = new LinkedHashMap<>();
        for (DecisionEvent e : events) {
            if (e.stageId() == null) {
                continue;
            }
            if (e.type() == EventType.STAGE_RETRYING) {
                firstRetry.putIfAbsent(e.stageId(), e.occurredAt());
            } else if (e.type() == EventType.STAGE_COMPLETED) {
                completion.put(e.stageId(), e.occurredAt());
            }
        }
        for (Map.Entry<String, Instant> entry : firstRetry.entrySet()) {
            Instant done = completion.get(entry.getKey());
            if (done != null) {
                episodes.add(Duration.between(entry.getValue(), done).abs());
            }
        }

        // Episode type 2: the rollback sweep (start → last compensation, successful or failed).
        Instant rollbackStart = null;
        Instant lastCompensation = null;
        for (DecisionEvent e : events) {
            if (e.type() == EventType.ROLLBACK_STARTED) {
                rollbackStart = e.occurredAt();
            } else if (rollbackStart != null
                    && (e.type() == EventType.ROLLBACK_COMPENSATED
                            || e.type() == EventType.COMPENSATION_FAILED)) {
                lastCompensation = e.occurredAt();
            }
        }
        if (rollbackStart != null && lastCompensation != null) {
            episodes.add(Duration.between(rollbackStart, lastCompensation).abs());
        }

        if (episodes.isEmpty()) {
            return Duration.ZERO;
        }
        long meanNanos =
                Math.round(episodes.stream().mapToLong(Duration::toNanos).average().orElse(0));
        return Duration.ofNanos(meanNanos);
    }
}
