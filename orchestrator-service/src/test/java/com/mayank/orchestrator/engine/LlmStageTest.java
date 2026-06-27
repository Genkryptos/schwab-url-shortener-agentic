package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.RetryableException;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.engine.llm.LlmResponse;
import com.mayank.orchestrator.engine.stages.LlmArtifactStage;
import com.mayank.orchestrator.engine.stages.LlmDocumentationStage;
import com.mayank.orchestrator.engine.stages.LlmTestingStage;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import com.mayank.orchestrator.infrastructure.llm.LlmException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for LLM-backed SDLC stages. All tests use {@link FakeLlmClient} — no network calls.
 *
 * <p>Tests cover: happy path, acceptance-criteria rejection routing to retry, retry exhaustion
 * routing to fallback, and both LLM stages wired into a full SDLC workflow.
 */
class LlmStageTest {

    // ── test double ──────────────────────────────────────────────────────────

    /**
     * Deterministic fake: returns pre-loaded responses in FIFO order.
     * Throws {@link IllegalStateException} if polled past the last response.
     * No network, no key, no side effects.
     */
    static final class FakeLlmClient implements LlmClient {

        private final Queue<String> responses = new ArrayDeque<>();

        FakeLlmClient(String... canned) {
            for (String r : canned) {
                responses.add(r);
            }
        }

        @Override
        public LlmResponse complete(LlmRequest request) {
            String r = responses.poll();
            if (r == null) {
                throw new IllegalStateException("FakeLlmClient: no more canned responses");
            }
            return new LlmResponse(r);
        }
    }

    // ── canned artifacts ─────────────────────────────────────────────────────

    private static final String VALID_TEST_REPORT =
            "Test Validation Report — URL Shortener\n"
            + "1. POST /shorten with valid URL returns 201 and a short code.\n"
            + "2. GET /{code} redirects to the original URL with 301.\n"
            + "3. POST /shorten with missing URL returns 400 Bad Request.\n"
            + "Verdict: PASS";

    private static final String VALID_DOCUMENTATION =
            "## URL Shortener API\n"
            + "### POST /shorten\n"
            + "Creates a short URL. Body: {\"url\": \"https://example.com\"}.\n"
            + "Response: 201 {\"code\": \"abc123\"}.\n"
            + "### GET /{code}\n"
            + "Redirects to the original URL. Response: 301 Location header.\n"
            + "Example: GET /abc123 → 301 Location: https://example.com";

    // ── helpers ──────────────────────────────────────────────────────────────

    private static Stage constantStage(String id, List<String> deps) {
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
                return StageResult.Success.of(id + ".done", "true");
            }
        };
    }

    // ── testing stage ─────────────────────────────────────────────────────────

    /**
     * REQUIRED: happy path — valid report containing PASS verdict returns Success with artifact.
     */
    @Test
    void testingStage_validReport_returnsSuccess() {
        LlmTestingStage stage = new LlmTestingStage(new FakeLlmClient(VALID_TEST_REPORT));

        StageResult result = stage.execute(WorkflowContext.start("wf-test-ok"));

        assertThat(result).isInstanceOf(StageResult.Success.class);
        StageResult.Success success = (StageResult.Success) result;
        assertThat(success.outputs()).containsKey("test.report");
        assertThat(success.outputs().get("test.report")).isEqualTo(VALID_TEST_REPORT);
    }

    /**
     * REQUIRED: response missing PASS/FAIL verdict → stage throws {@link RetryableException},
     * routing into the engine's retry path.
     */
    @Test
    void testingStage_missingVerdict_throwsRetryableException() {
        LlmTestingStage stage = new LlmTestingStage(
                new FakeLlmClient("The tests ran but no conclusion was drawn."));

        assertThatThrownBy(() -> stage.execute(WorkflowContext.start("wf-test-bad")))
                .isInstanceOf(RetryableException.class)
                .hasMessageContaining("PASS/FAIL");
    }

    /**
     * REQUIRED: all retry attempts return an invalid report → engine exhausts retries →
     * fallback → workflow fails. STAGE_RETRYING events must appear for each attempt.
     */
    @Test
    void testingStage_allAttemptsInvalid_workflowFails_withRetryAudit() {
        FakeLlmClient fake = new FakeLlmClient(
                "No verdict here.",
                "No verdict here.",
                "No verdict here.");

        WorkflowEngine engine = new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp());

        Stage impl = constantStage("implementation", List.of());
        LlmTestingStage testingStage = new LlmTestingStage(fake);

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(impl, testingStage)),
                WorkflowContext.start("wf-test-retry-exhaust"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("testing");
        assertThat(result.failureReason()).contains("LLM test report validation failed after retries");

        // At least one STAGE_RETRYING event must be in the audit log
        assertThat(result.log().forStage("testing"))
                .anyMatch(e -> e.type() == EventType.STAGE_RETRYING);
        // FALLBACK_ATTEMPTED must be present after retries exhausted
        assertThat(result.log().forStage("testing"))
                .anyMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
    }

    // ── documentation stage ───────────────────────────────────────────────────

    /**
     * REQUIRED: happy path — valid docs containing endpoint references returns Success with artifact.
     */
    @Test
    void documentationStage_validArtifact_returnsSuccess() {
        LlmDocumentationStage stage = new LlmDocumentationStage(
                new FakeLlmClient(VALID_DOCUMENTATION));

        StageResult result = stage.execute(WorkflowContext.start("wf-doc-ok"));

        assertThat(result).isInstanceOf(StageResult.Success.class);
        StageResult.Success success = (StageResult.Success) result;
        assertThat(success.outputs()).containsKey("documentation.artifact");
        assertThat(success.outputs().get("documentation.artifact")).isEqualTo(VALID_DOCUMENTATION);
    }

    /**
     * REQUIRED: documentation missing any endpoint reference → throws {@link RetryableException}.
     */
    @Test
    void documentationStage_missingEndpointRef_throwsRetryableException() {
        LlmDocumentationStage stage = new LlmDocumentationStage(
                new FakeLlmClient("This service shortens long URLs into compact codes."));

        assertThatThrownBy(() -> stage.execute(WorkflowContext.start("wf-doc-bad")))
                .isInstanceOf(RetryableException.class)
                .hasMessageContaining("endpoint");
    }

    /**
     * REQUIRED: documentation all retries invalid → workflow fails with retry audit.
     */
    @Test
    void documentationStage_allAttemptsInvalid_workflowFails_withRetryAudit() {
        FakeLlmClient fake = new FakeLlmClient(
                "This service shortens long URLs.",
                "This service shortens long URLs.",
                "This service shortens long URLs.");

        WorkflowEngine engine = new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp());

        Stage impl = constantStage("implementation", List.of());
        LlmDocumentationStage docsStage = new LlmDocumentationStage(fake);

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(impl, docsStage)),
                WorkflowContext.start("wf-doc-retry-exhaust"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("documentation");
        assertThat(result.failureReason()).contains("LLM documentation validation failed after retries");
        assertThat(result.log().forStage("documentation"))
                .anyMatch(e -> e.type() == EventType.STAGE_RETRYING);
        assertThat(result.log().forStage("documentation"))
                .anyMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
    }

    // ── provider transport failure routing ────────────────────────────────────

    /**
     * A provider HTTP failure surfaces as {@link LlmException} (not a raw 5xx) from the adapter;
     * through a stage it must route into the engine's fallback path, not escape.
     */
    @Test
    void providerLlmException_routesToFallback_workflowFails() {
        LlmClient throwing = request -> {
            throw new LlmException("LLM provider openai-compatible failed after 3 transport attempts");
        };
        Stage stage = new LlmArtifactStage(
                "requirements", List.of(), throwing, "sys", "usr", "out", a -> Optional.empty());

        WorkflowEngine engine = new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp());
        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(stage)), WorkflowContext.start("wf-llm-exception"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("requirements");
        assertThat(result.log().forStage("requirements"))
                .anyMatch(e -> e.type() == EventType.FALLBACK_ATTEMPTED);
    }

    // ── full SDLC with both LLM stages ────────────────────────────────────────

    /**
     * REQUIRED: both LLM stages wired into the full SDLC DAG with separate fake clients.
     * testing ∥ documentation run concurrently; release-readiness (JOIN) receives both artifacts.
     * No network calls — entirely driven by FakeLlmClient.
     */
    @Test
    void sdlc_bothLlmStages_succeedInWorkflow() {
        Stage requirements = constantStage("requirements", List.of());
        Stage design = constantStage("design", List.of("requirements"));
        Stage implementation = constantStage("implementation", List.of("design"));

        LlmTestingStage testing = new LlmTestingStage(new FakeLlmClient(VALID_TEST_REPORT));
        LlmDocumentationStage documentation = new LlmDocumentationStage(
                new FakeLlmClient(VALID_DOCUMENTATION));

        Stage releaseReadiness = new Stage() {
            @Override
            public String id() {
                return "release-readiness";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("testing", "documentation");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                // JOIN: both LLM artifacts must be present
                assertThat(ctx.get("test.report")).isPresent();
                assertThat(ctx.get("documentation.artifact")).isPresent();
                return StageResult.Success.of("release", "approved");
            }
        };

        WorkflowResult result = new WorkflowEngine(new InMemoryStateStore()).run(
                new DependencyGraph(List.of(
                        requirements, design, implementation,
                        testing, documentation, releaseReadiness)),
                WorkflowContext.start("sdlc-llm-wf"));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("release")).contains("approved");
        assertThat(result.finalContext().get("test.report")).isPresent();
        assertThat(result.finalContext().get("documentation.artifact")).isPresent();
    }
}
