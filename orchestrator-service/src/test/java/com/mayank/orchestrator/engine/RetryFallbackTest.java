package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RetryFallbackTest {

    private WorkflowEngine engine;
    private InMemoryStateStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryStateStore();
        engine = new WorkflowEngine(store, Sleeper.noOp()); // no sleeping in tests
    }

    // -----------------------------------------------------------------------
    // REQUIRED: retry-then-fallback
    // -----------------------------------------------------------------------

    /**
     * REQUIRED: retry-then-fallback — stage fails with RetryableException for the first N-1
     * attempts, then succeeds on the last attempt. No fallback is invoked.
     */
    @Test
    void retry_succeedsOnThirdAttempt_nofallbackInvoked() {
        var attempts = new AtomicInteger(0);
        Stage stage = stageWithRetry(
                "R",
                RetryPolicy.of(3, Duration.ZERO),
                ctx -> {
                    if (attempts.incrementAndGet() < 3) throw new RetryableException("transient");
                    return StageResult.Success.of("attempts", attempts.get());
                },
                Fallback.FAIL);

        WorkflowResult result = engine.run(new DependencyGraph(List.of(stage)),
                WorkflowContext.start("wf-retry-success"));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("attempts")).contains(3);
        // Two STAGE_RETRYING events logged (attempts 1 and 2)
        assertThat(result.log().forStage("R"))
                .filteredOn(e -> e.type() == EventType.STAGE_RETRYING)
                .hasSize(2);
        // No fallback invoked
        assertThat(result.log().forStage("R"))
                .noneMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
    }

    /**
     * REQUIRED: retry-then-fallback — all retries exhausted, fallback returns Success so the
     * workflow continues rather than dying.
     */
    @Test
    void retry_exhausted_fallbackSucceeds_workflowContinues() {
        var attempts = new AtomicInteger(0);
        Stage stage = stageWithRetry(
                "R",
                RetryPolicy.of(3, Duration.ZERO),
                ctx -> {
                    attempts.incrementAndGet();
                    throw new RetryableException("always fails");
                },
                (ctx, reason) -> StageResult.Success.of("source", "fallback"));

        WorkflowResult result = engine.run(new DependencyGraph(List.of(stage)),
                WorkflowContext.start("wf-retry-fallback-ok"));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("source")).contains("fallback");
        assertThat(attempts.get()).isEqualTo(3); // all 3 attempts made

        var rEvents = result.log().forStage("R");
        assertThat(rEvents)
                .filteredOn(e -> e.type() == EventType.STAGE_RETRYING)
                .hasSize(3);
        assertThat(rEvents)
                .anyMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
        assertThat(rEvents)
                .anyMatch(e -> e.type() == EventType.STAGE_COMPLETED);
    }

    /**
     * REQUIRED: retry-then-fallback — retries exhausted, fallback returns Failure, triggers
     * rollback of earlier completed stage.
     */
    @Test
    void retry_exhaustedFallbackFails_triggersRollback() {
        var aCompensated = new AtomicInteger(0);
        Stage a = new Stage() {
            @Override
            public String id() {
                return "A";
            }

            @Override
            public List<String> dependsOn() {
                return List.of();
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                aCompensated.incrementAndGet();
            }
        };
        Stage b = stageWithRetry(
                "B",
                RetryPolicy.of(2, Duration.ZERO),
                ctx -> { throw new RetryableException("network down"); },
                (ctx, reason) -> new StageResult.Failure("fallback also failed"));
        b = addDependsOn(b, "A");

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b)),
                WorkflowContext.start("wf-retry-rollback"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("B");
        assertThat(aCompensated.get()).isEqualTo(1); // A rolled back

        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_COMPENSATED
                        && "A".equals(e.stageId()));
    }

    @Test
    void nonRetryableException_goesDirectlyToFallback_noRetryEvents() {
        var attempts = new AtomicInteger(0);
        Stage stage = stageWithRetry(
                "NR",
                RetryPolicy.of(5, Duration.ZERO),
                ctx -> {
                    attempts.incrementAndGet();
                    throw new RuntimeException("non-retryable");
                },
                (ctx, reason) -> StageResult.Success.of("recovered", true));

        WorkflowResult result = engine.run(new DependencyGraph(List.of(stage)),
                WorkflowContext.start("wf-non-retryable"));

        assertThat(result.succeeded()).isTrue();
        assertThat(attempts.get()).isEqualTo(1); // only one attempt — no retry
        assertThat(result.log().forStage("NR"))
                .noneMatch(e -> e.type() == EventType.STAGE_RETRYING);
        assertThat(result.log().forStage("NR"))
                .anyMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
    }

    @Test
    void explicitStageFailure_doesNotRetry_doesNotInvokeFallback() {
        var attempts = new AtomicInteger(0);
        Stage stage = stageWithRetry(
                "EF",
                RetryPolicy.of(3, Duration.ZERO),
                ctx -> {
                    attempts.incrementAndGet();
                    return new StageResult.Failure("deliberate");
                },
                (ctx, reason) -> StageResult.Success.empty());

        WorkflowResult result = engine.run(new DependencyGraph(List.of(stage)),
                WorkflowContext.start("wf-explicit-fail"));

        assertThat(result.succeeded()).isFalse();
        assertThat(attempts.get()).isEqualTo(1); // executed exactly once
        assertThat(result.log().forStage("EF"))
                .noneMatch(e -> e.type() == EventType.STAGE_RETRYING);
        assertThat(result.log().forStage("EF"))
                .noneMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    @FunctionalInterface
    interface Executor {
        StageResult execute(WorkflowContext ctx);
    }

    private static Stage stageWithRetry(
            String id, RetryPolicy policy, Executor exec, Fallback fallback) {
        return new Stage() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public List<String> dependsOn() {
                return List.of();
            }

            @Override
            public RetryPolicy retryPolicy() {
                return policy;
            }

            @Override
            public Fallback fallback() {
                return fallback;
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return exec.execute(ctx);
            }
        };
    }

    /** Wraps a stage to add a dependsOn list (helper for inline test stages). */
    private static Stage addDependsOn(Stage delegate, String... deps) {
        return new Stage() {
            @Override
            public String id() {
                return delegate.id();
            }

            @Override
            public List<String> dependsOn() {
                return List.of(deps);
            }

            @Override
            public RetryPolicy retryPolicy() {
                return delegate.retryPolicy();
            }

            @Override
            public Fallback fallback() {
                return delegate.fallback();
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return delegate.execute(ctx);
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                delegate.compensate(ctx);
            }
        };
    }

    private static Stage constantStage(String id, List<String> deps, StageResult result) {
        return new Stage() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public List<String> dependsOn() {
                return deps;
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return result;
            }
        };
    }
}
