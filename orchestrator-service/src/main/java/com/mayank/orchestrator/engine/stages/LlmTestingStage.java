package com.mayank.orchestrator.engine.stages;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.governance.Fallback;
import com.mayank.orchestrator.engine.governance.RetryPolicy;
import com.mayank.orchestrator.engine.governance.RetryableException;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.engine.policy.ArtifactScopedRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactContentLintRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactPathAllowlistRule;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * SDLC testing stage backed by the LLM.
 *
 * <p>Prompt carries intent + constraints + acceptance criteria. The LLM response is validated
 * before the stage may pass: the report must contain a PASS or FAIL verdict. Failure to meet
 * criteria throws {@link RetryableException}, routing into the engine's P2.2 retry path (up to
 * {@value #MAX_ATTEMPTS} total attempts). Exhausting retries routes into the fallback path.
 */
public final class LlmTestingStage implements Stage {

    private static final int MAX_ATTEMPTS = 3;

    private static final String SYSTEM_PROMPT =
            "You are a QA engineer validating a URL shortener service. "
            + "Generate a brief test validation report. "
            + "Requirements: include at least 3 numbered assertions covering input validation, "
            + "redirect behaviour, and error handling. "
            + "Conclude with a verdict line that reads exactly 'PASS' or 'FAIL'. "
            + "Keep the report under 200 words.";

    private final LlmClient llm;

    public LlmTestingStage(LlmClient llm) {
        this.llm = llm;
    }

    @Override
    public String id() {
        return "testing";
    }

    @Override
    public List<String> dependsOn() {
        return List.of("implementation");
    }

    @Override
    public RetryPolicy retryPolicy() {
        return RetryPolicy.of(MAX_ATTEMPTS, Duration.ofSeconds(1));
    }

    @Override
    public Fallback fallback() {
        return (ctx, reason) ->
                new StageResult.Failure("LLM test report validation failed after retries: " + reason);
    }

    @Override
    public StageResult execute(WorkflowContext ctx) {
        LlmRequest request = new LlmRequest(
                LlmRequest.DEFAULT_MODEL,
                SYSTEM_PROMPT,
                "Validate the URL shortener's POST /shorten and GET /{code} endpoints. "
                + "Cover: input validation, redirect behaviour, and error handling. "
                + "End with PASS or FAIL.");

        String artifact = llm.complete(request).text();

        String lower = artifact.toLowerCase();
        if (!lower.contains("pass") && !lower.contains("fail")) {
            throw new RetryableException(
                    "Test report missing PASS/FAIL verdict");
        }

        // Also publish under this stage's per-stage namespaced policy-contract keys so the content
        // lint + path allowlist fire on THIS stage's own artifact post-execution — and so the
        // concurrent documentation branch can never overwrite the key being linted.
        return new StageResult.Success(Map.of(
                "test.report", artifact,
                ArtifactScopedRule.keyFor(ArtifactContentLintRule.CONTEXT_KEY, id()), artifact,
                ArtifactScopedRule.keyFor(ArtifactPathAllowlistRule.CONTEXT_KEY, id()),
                "docs/scenarios/artifacts/test.report.md"));
    }
}
