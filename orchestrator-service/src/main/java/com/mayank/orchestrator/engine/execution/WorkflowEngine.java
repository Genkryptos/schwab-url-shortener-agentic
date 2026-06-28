package com.mayank.orchestrator.engine.execution;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.governance.ApprovalDecision;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import com.mayank.orchestrator.engine.governance.RetryPolicy;
import com.mayank.orchestrator.engine.governance.RetryableException;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.governance.StopSignal;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.policy.PolicyEngine;
import com.mayank.orchestrator.engine.policy.PolicyVerdict;
import com.mayank.orchestrator.engine.store.StateStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Governed workflow executor.
 *
 * <p><strong>Entry / exit gates:</strong> entry blocked → stage skipped, workflow continues.
 * Exit rejected → treated as stage failure (compensation + rollback).
 *
 * <p><strong>Retry semantics:</strong> only {@link RetryableException} triggers a retry. Explicit
 * {@code StageResult.Failure} and any other exception go directly to fallback without retrying.
 *
 * <p><strong>Rollback:</strong> previously completed stages compensated in reverse completion
 * order. Idempotent — each stage's {@code compensate()} is called at most once per run. A
 * {@code compensate()} that throws does not abort the sweep: it is recorded as
 * {@code COMPENSATION_FAILED} and rollback continues with the next stage.
 *
 * <p><strong>Safe-stop:</strong> checked before each wave. The active stage always completes first;
 * outcome is {@link WorkflowResult.Outcome#SAFE_STOPPED}, distinct from {@code STAGE_FAILED}.
 *
 * <p><strong>Approval:</strong> handled only on sequential (single-stage) waves. An approval gate
 * on a stage that lands inside a parallel wave is rejected as a misconfiguration (fail fast) —
 * concurrent human approval over one channel is unsound.
 *
 * <p><strong>Parallel waves:</strong> stages in the same {@link DependencyGraph#waves() wave} run
 * concurrently on virtual threads. Contexts merge deterministically (alphabetical by stage ID).
 * Any branch failure — including an unexpected throw, which is contained and converted to a branch
 * failure rather than escaping the join — triggers rollback of the entire wave plus all prior
 * completed stages. {@code CompletableFuture.allOf().join()} is bounded by stage completion — no
 * deadlock.
 *
 * <p>Zero Spring dependencies — wired in {@code EngineConfig}.
 */
public final class WorkflowEngine {

    private static final Logger LOG = LoggerFactory.getLogger(WorkflowEngine.class);

    private final StateStore store;
    private final Sleeper sleeper;
    private final ApprovalProvider approvalProvider;
    private final PolicyEngine policyEngine;

    public WorkflowEngine(StateStore store) {
        this(store, Sleeper.real(), ApprovalProvider.autoApprove(), PolicyEngine.allowAll());
    }

    public WorkflowEngine(StateStore store, Sleeper sleeper) {
        this(store, sleeper, ApprovalProvider.autoApprove(), PolicyEngine.allowAll());
    }

    public WorkflowEngine(StateStore store, Sleeper sleeper, ApprovalProvider approvalProvider) {
        this(store, sleeper, approvalProvider, PolicyEngine.allowAll());
    }

    public WorkflowEngine(
            StateStore store,
            Sleeper sleeper,
            ApprovalProvider approvalProvider,
            PolicyEngine policyEngine) {
        this.store = Objects.requireNonNull(store, "StateStore is required");
        this.sleeper = Objects.requireNonNull(sleeper, "Sleeper is required");
        this.approvalProvider = Objects.requireNonNull(approvalProvider, "ApprovalProvider is required");
        this.policyEngine = Objects.requireNonNull(policyEngine, "PolicyEngine is required");
    }

    /** Convenience — safe-stop never fires. */
    public WorkflowResult run(DependencyGraph graph, WorkflowContext initial) {
        return run(graph, initial, StopSignal.neverStop());
    }

    public WorkflowResult run(
            DependencyGraph graph, WorkflowContext initial, StopSignal stopSignal) {
        return execute(graph, initial, DecisionLog.empty(),
                new HashSet<>(graph.topologicalOrder()), stopSignal);
    }

    /** Convenience — re-plan with no safe-stop. */
    public WorkflowResult replan(
            DependencyGraph graph,
            WorkflowContext priorContext,
            DecisionLog priorLog,
            Set<String> changedStageIds) {
        return replan(graph, priorContext, priorLog, changedStageIds, StopSignal.neverStop());
    }

    /**
     * Auto-detecting re-plan: derives the changed upstream stage(s) by diffing {@code priorContext}
     * against {@code changedContext} (attributing each changed key to its producing stage via the
     * prior lineage), then re-plans their dependents. The caller supplies the new context rather
     * than naming the stage — change-detection is automatic.
     */
    public WorkflowResult replan(
            DependencyGraph graph,
            WorkflowContext priorContext,
            WorkflowContext changedContext,
            DecisionLog priorLog) {
        return replan(graph, priorContext, changedContext, priorLog, StopSignal.neverStop());
    }

    public WorkflowResult replan(
            DependencyGraph graph,
            WorkflowContext priorContext,
            WorkflowContext changedContext,
            DecisionLog priorLog,
            StopSignal stopSignal) {
        Set<String> changed = StalenessDetector.changedStages(priorContext, changedContext);
        return replan(graph, changedContext, priorLog, changed, stopSignal);
    }

    /**
     * Dynamic re-planning on upstream change. Given a prior run's context + log and the upstream
     * stage(s) whose artifacts changed, mark exactly their transitive dependents STALE — over the
     * existing DAG edges, no separate graph — and re-execute only that subset under the same gates,
     * approvals, policy, retry and rollback. Stages not downstream of a change keep their prior
     * outputs and are never re-run. The re-plan is audited distinctly ({@code REPLAN_TRIGGERED} +
     * {@code STAGE_STALE}); the prior log is preserved and appended to, so the full history (initial
     * run and re-plan) remains reconstructable.
     */
    public WorkflowResult replan(
            DependencyGraph graph,
            WorkflowContext priorContext,
            DecisionLog priorLog,
            Set<String> changedStageIds,
            StopSignal stopSignal) {

        Set<String> stale = graph.transitiveDependents(changedStageIds);

        DecisionLog log = priorLog.append(
                DecisionEvent.replanTriggered(priorContext.workflowId(), changedStageIds, stale));
        for (String id : graph.topologicalOrder()) {
            if (stale.contains(id)) {
                log = log.append(DecisionEvent.stageStale(priorContext.workflowId(), id));
            }
        }

        return execute(graph, priorContext, log, stale, stopSignal);
    }

    /**
     * Shared driver for {@link #run} and {@link #replan}. Executes only the stages in {@code active}
     * (run = every stage; re-plan = the stale subset), wave by wave, applying all governance.
     * Inactive stages are passed over with their prior context outputs intact.
     */
    private WorkflowResult execute(
            DependencyGraph graph,
            WorkflowContext initial,
            DecisionLog initialLog,
            Set<String> active,
            StopSignal stopSignal) {
        var ctx = initial;
        var log = initialLog;
        List<String> completed = new ArrayList<>(); // completion order; drives reverse rollback
        Set<String> compensated = new HashSet<>();  // enforces idempotency across compensation paths

        store.save(ctx, log);

        for (List<String> fullWave : graph.waves()) {
            List<String> wave = fullWave.stream().filter(active::contains).toList();
            if (wave.isEmpty()) {
                continue; // nothing active in this wave (e.g. unaffected stages during re-plan)
            }

            // ── safe-stop ──────────────────────────────────────────────────
            if (stopSignal.isStopRequested()) {
                log = log.append(DecisionEvent.safeStopped(ctx.workflowId()));
                store.save(ctx, log);
                return WorkflowResult.safeStopped(ctx, log);
            }

            if (wave.size() == 1) {
                // ── sequential stage ───────────────────────────────────────
                String stageId = wave.get(0);
                Stage stage = graph.stage(stageId);

                if (!stage.entryGate().allows(ctx)) {
                    log = log.append(
                            DecisionEvent.skipped(ctx.workflowId(), stageId, "entry gate blocked"));
                    store.save(ctx, log);
                    continue;
                }

                // ── policy check ───────────────────────────────────────────
                PolicyVerdict verdict = policyEngine.evaluate(ctx, stage);
                if (verdict instanceof PolicyVerdict.Violation v) {
                    log = log.append(DecisionEvent.policyViolated(
                            ctx.workflowId(), stageId, v.rule(), v.reason()));
                    log = rollback(completed, graph, ctx, log, compensated);
                    store.save(ctx, log);
                    return WorkflowResult.failed(ctx, log, stageId,
                            "policy[" + v.rule() + "]: " + v.reason());
                }

                // ── approval gate ──────────────────────────────────────────
                if (stage.approvalGate().requires(ctx)) {
                    log = log.append(DecisionEvent.approvalRequested(ctx.workflowId(), stageId));
                    ApprovalDecision decision = approvalProvider.request(ctx.workflowId(), stageId);
                    if (!decision.approved()) {
                        log = log.append(DecisionEvent.approvalRejected(
                                ctx.workflowId(), stageId, decision.approver(), decision.decidedAt()));
                        log = log.append(DecisionEvent.safeStopped(ctx.workflowId()));
                        store.save(ctx, log);
                        return WorkflowResult.safeStopped(ctx, log);
                    }
                    log = log.append(DecisionEvent.approvalGranted(
                            ctx.workflowId(), stageId, decision.approver(), decision.decidedAt()));
                }

                log = log.append(DecisionEvent.entered(ctx.workflowId(), stageId));

                var outcome = executeWithRetry(stage, ctx, log);
                log = outcome.log();

                switch (outcome.result()) {
                    case StageResult.Success success -> {
                        // Post-execution policy: lint THIS stage's own artifact before its outputs
                        // merge into the parent context. A violation fails the stage that produced
                        // it (compensate + rollback), so no unlinted artifact is ever merged.
                        PolicyVerdict artifactVerdict =
                                policyEngine.evaluateArtifact(success.outputs(), stage);
                        if (artifactVerdict instanceof PolicyVerdict.Violation v) {
                            log = log.append(DecisionEvent.policyViolated(
                                    ctx.workflowId(), stageId, v.rule(), v.reason()));
                            log = triggerCompensation(stage, ctx, log, compensated);
                            log = rollback(completed, graph, ctx, log, compensated);
                            store.save(ctx, log);
                            return WorkflowResult.failed(ctx, log, stageId,
                                    "policy[" + v.rule() + "]: " + v.reason());
                        }
                        for (Map.Entry<String, Object> entry : success.outputs().entrySet()) {
                            ctx = ctx.put(stageId, entry.getKey(), entry.getValue());
                        }
                        if (!stage.exitGate().accepts(ctx, success)) {
                            String reason = "exit gate rejected";
                            log = log.append(DecisionEvent.failed(ctx.workflowId(), stageId, reason));
                            log = triggerCompensation(stage, ctx, log, compensated);
                            log = rollback(completed, graph, ctx, log, compensated);
                            store.save(ctx, log);
                            return WorkflowResult.failed(ctx, log, stageId, reason);
                        }
                        log = log.append(DecisionEvent.completed(ctx.workflowId(), stageId));
                        completed.add(stageId);
                    }
                    case StageResult.Failure failure -> {
                        log = log.append(
                                DecisionEvent.failed(ctx.workflowId(), stageId, failure.reason()));
                        log = triggerCompensation(stage, ctx, log, compensated);
                        log = rollback(completed, graph, ctx, log, compensated);
                        store.save(ctx, log);
                        return WorkflowResult.failed(ctx, log, stageId, failure.reason());
                    }
                    case StageResult.Skipped skipped ->
                            log = log.append(
                                    DecisionEvent.skipped(
                                            ctx.workflowId(), stageId, skipped.reason()));
                }

                store.save(ctx, log);

            } else {
                // ── parallel wave ──────────────────────────────────────────
                WaveStep step = runParallelWave(wave, graph, ctx, log, completed, compensated);
                if (step.isHalt()) {
                    store.save(step.ctx(), step.log());
                    return step.haltResult();
                }
                ctx = step.ctx();
                log = step.log();
                store.save(ctx, log);
            }
        }

        return WorkflowResult.succeeded(ctx, log);
    }

    // ── parallel wave ───────────────────────────────────────────────────────

    private record BranchOutcome(String stageId, StageResult result, DecisionLog branchLog) {}

    private record WaveStep(WorkflowContext ctx, DecisionLog log, WorkflowResult haltResult) {
        boolean isHalt() {
            return haltResult != null;
        }
    }

    /**
     * Runs all stages in {@code wave} concurrently on virtual threads, then merges results.
     *
     * <p>Context merges alphabetically by stage ID (deterministic regardless of completion order).
     * Any branch failure: logs COMPLETED for successful branches, logs FAILED + compensates for
     * failed branches, then rolls back all wave-completed stages and all prior {@code completed}.
     */
    private WaveStep runParallelWave(
            List<String> wave,
            DependencyGraph graph,
            WorkflowContext baseCtx,
            DecisionLog baseLog,
            List<String> completed,
            Set<String> compensated) {

        // Approval is an inherently sequential human interaction; prompting concurrently from
        // multiple branches over a single channel is unsound. Refuse it as a misconfiguration
        // (fail fast) rather than silently skipping the gate. We consult only the approval gate
        // here — entry gates are user code that may throw and are evaluated safely per branch.
        for (String id : wave) {
            if (graph.stage(id).approvalGate().requires(baseCtx)) {
                throw new IllegalStateException(
                        "Approval gate is not supported inside a parallel wave (stage '" + id
                                + "'); place approval-gated stages in their own sequential wave.");
            }
        }

        List<BranchOutcome> outcomes;
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<BranchOutcome>> futures = wave.stream()
                    .map(id -> CompletableFuture.supplyAsync(
                            () -> executeBranch(graph.stage(id), baseCtx), exec))
                    .toList();
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            outcomes = futures.stream().map(CompletableFuture::join).toList();
        }

        // Merge per-branch logs into baseLog
        DecisionLog log = baseLog;
        for (BranchOutcome o : outcomes) {
            for (DecisionEvent e : o.branchLog().events()) {
                log = log.append(e);
            }
        }

        List<BranchOutcome> failures = outcomes.stream()
                .filter(o -> o.result() instanceof StageResult.Failure)
                .toList();

        if (!failures.isEmpty()) {
            // Log COMPLETED for branches that succeeded before we declare the wave failed
            List<String> waveCompleted = outcomes.stream()
                    .filter(o -> o.result() instanceof StageResult.Success)
                    .map(BranchOutcome::stageId)
                    .toList();
            for (String id : waveCompleted) {
                log = log.append(DecisionEvent.completed(baseCtx.workflowId(), id));
            }
            for (BranchOutcome f : failures) {
                String reason = ((StageResult.Failure) f.result()).reason();
                log = log.append(DecisionEvent.failed(baseCtx.workflowId(), f.stageId(), reason));
                log = triggerCompensation(graph.stage(f.stageId()), baseCtx, log, compensated);
            }

            // Rollback: prior completed + wave's successful branches (in wave order, reversed)
            List<String> toRollback = new ArrayList<>(completed);
            toRollback.addAll(waveCompleted);
            log = rollback(toRollback, graph, baseCtx, log, compensated);

            BranchOutcome first = failures.get(0);
            String failReason = ((StageResult.Failure) first.result()).reason();
            return new WaveStep(baseCtx, log,
                    WorkflowResult.failed(baseCtx, log, first.stageId(), failReason));
        }

        // All branches succeeded — merge contexts alphabetically for determinism
        WorkflowContext ctx = baseCtx;
        List<BranchOutcome> successes = outcomes.stream()
                .filter(o -> o.result() instanceof StageResult.Success)
                .sorted(Comparator.comparing(BranchOutcome::stageId))
                .toList();
        for (BranchOutcome o : successes) {
            for (Map.Entry<String, Object> entry : ((StageResult.Success) o.result()).outputs().entrySet()) {
                ctx = ctx.put(o.stageId(), entry.getKey(), entry.getValue());
            }
            log = log.append(DecisionEvent.completed(baseCtx.workflowId(), o.stageId()));
            completed.add(o.stageId());
        }

        return new WaveStep(ctx, log, null);
    }

    /**
     * Executes a single branch with entry-gate check and retry/fallback governance.
     * Starts from an empty log so the caller can merge branch events cleanly after all branches
     * complete (avoids duplicating the shared base log into each branch result).
     *
     * <p>Runs on a worker thread, so it must never let an exception escape: a throw here would
     * surface as a {@code CompletionException} from {@code allOf().join()} and bypass the rollback
     * path. {@code execute()} exceptions are already contained by {@link #executeWithRetry}; this
     * method additionally guards the surrounding gate/policy scaffolding so any unexpected throw
     * becomes a branch {@code Failure} that the join treats like any other failing branch.
     */
    private BranchOutcome executeBranch(Stage stage, WorkflowContext ctx) {
        DecisionLog branchLog = DecisionLog.empty();
        try {
            if (!stage.entryGate().allows(ctx)) {
                branchLog = branchLog.append(
                        DecisionEvent.skipped(ctx.workflowId(), stage.id(), "entry gate blocked"));
                return new BranchOutcome(
                        stage.id(), new StageResult.Skipped("entry gate blocked"), branchLog);
            }

            // Policy check is automated — safe to run concurrently inside parallel branches
            PolicyVerdict branchVerdict = policyEngine.evaluate(ctx, stage);
            if (branchVerdict instanceof PolicyVerdict.Violation v) {
                branchLog = branchLog.append(DecisionEvent.policyViolated(
                        ctx.workflowId(), stage.id(), v.rule(), v.reason()));
                return new BranchOutcome(stage.id(),
                        new StageResult.Failure("policy[" + v.rule() + "]: " + v.reason()), branchLog);
            }

            branchLog = branchLog.append(DecisionEvent.entered(ctx.workflowId(), stage.id()));
            ExecutionOutcome outcome = executeWithRetry(stage, ctx, branchLog);

            // Post-execution policy on THIS branch's own artifact, before it merges into the wave.
            // Namespaced per-stage keys mean a concurrent producer's artifact can never be the one
            // linted here, so a terminal producer (e.g. documentation) can no longer be shadowed by
            // a peer (e.g. testing) overwriting a shared key. A violation fails this branch, routing
            // into the wave's existing failure/rollback path and auditing the offending stage.
            if (outcome.result() instanceof StageResult.Success success) {
                PolicyVerdict artifactVerdict = policyEngine.evaluateArtifact(success.outputs(), stage);
                if (artifactVerdict instanceof PolicyVerdict.Violation v) {
                    DecisionLog violationLog = outcome.log().append(DecisionEvent.policyViolated(
                            ctx.workflowId(), stage.id(), v.rule(), v.reason()));
                    return new BranchOutcome(stage.id(),
                            new StageResult.Failure("policy[" + v.rule() + "]: " + v.reason()),
                            violationLog);
                }
            }
            return new BranchOutcome(stage.id(), outcome.result(), outcome.log());
        } catch (Exception e) {
            // The canonical FAILED event is appended by runParallelWave for every failing branch;
            // we only translate the throw into a Failure outcome (and a diagnostic log line).
            LOG.warn("branch_error workflow={} stage={} type={}",
                    ctx.workflowId(), stage.id(), e.getClass().getSimpleName());
            return new BranchOutcome(stage.id(),
                    new StageResult.Failure("branch error: " + e.getMessage()), branchLog);
        }
    }

    // ── retry + fallback ────────────────────────────────────────────────────

    private record ExecutionOutcome(StageResult result, DecisionLog log) {}

    private ExecutionOutcome executeWithRetry(Stage stage, WorkflowContext ctx, DecisionLog log) {
        RetryPolicy policy = stage.retryPolicy();

        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            try {
                StageResult r = stage.execute(ctx);
                return new ExecutionOutcome(r, log);
            } catch (RetryableException e) {
                log = log.append(
                        DecisionEvent.retrying(ctx.workflowId(), stage.id(), attempt, e.getMessage()));
                if (policy.hasMoreAttempts(attempt)) {
                    sleeper.sleep(policy.delayBefore(attempt + 1));
                } else {
                    log = log.append(DecisionEvent.fallbackAttempted(ctx.workflowId(), stage.id()));
                    return new ExecutionOutcome(stage.fallback().attempt(ctx, e.getMessage()), log);
                }
            } catch (Exception e) {
                log = log.append(DecisionEvent.fallbackAttempted(ctx.workflowId(), stage.id()));
                return new ExecutionOutcome(stage.fallback().attempt(ctx, e.getMessage()), log);
            }
        }

        throw new IllegalStateException(
                "Retry loop exited without a result for stage: " + stage.id());
    }

    // ── compensation helpers ────────────────────────────────────────────────

    private DecisionLog triggerCompensation(
            Stage stage, WorkflowContext ctx, DecisionLog log, Set<String> compensated) {
        if (compensated.contains(stage.id())) return log;
        compensated.add(stage.id());
        log = log.append(DecisionEvent.compensationTriggered(ctx.workflowId(), stage.id()));
        try {
            stage.compensate(ctx);
        } catch (Exception e) {
            LOG.warn("compensation_failed workflow={} stage={} type={}",
                    ctx.workflowId(), stage.id(), e.getClass().getSimpleName());
            log = log.append(
                    DecisionEvent.compensationFailed(ctx.workflowId(), stage.id(), e.getMessage()));
        }
        return log;
    }

    private DecisionLog rollback(
            List<String> completedIds,
            DependencyGraph graph,
            WorkflowContext ctx,
            DecisionLog log,
            Set<String> compensated) {
        if (completedIds.isEmpty()) return log;
        log = log.append(DecisionEvent.rollbackStarted(ctx.workflowId()));
        for (int i = completedIds.size() - 1; i >= 0; i--) {
            String id = completedIds.get(i);
            if (compensated.contains(id)) continue;
            compensated.add(id);
            log = log.append(DecisionEvent.rollbackCompensated(ctx.workflowId(), id));
            try {
                graph.stage(id).compensate(ctx);
            } catch (Exception e) {
                LOG.warn("rollback_compensation_failed workflow={} stage={} type={}",
                        ctx.workflowId(), id, e.getClass().getSimpleName());
                log = log.append(
                        DecisionEvent.compensationFailed(ctx.workflowId(), id, e.getMessage()));
            }
        }
        return log;
    }
}
