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
 * SDLC documentation stage backed by the LLM.
 *
 * <p>Prompt carries intent + constraints + acceptance criteria. The LLM response is validated
 * before the stage may pass: the artifact must reference at least one API endpoint. Failure to
 * meet criteria throws {@link RetryableException}, routing into the engine's P2.2 retry path (up
 * to {@value #MAX_ATTEMPTS} total attempts). Exhausting retries routes into the fallback path.
 */
public final class LlmDocumentationStage implements Stage {

    private static final int MAX_ATTEMPTS = 3;

    private static final String SYSTEM_PROMPT =
            "You are a technical writer documenting a REST API. "
            + "Generate brief API documentation. "
            + "Requirements: include endpoint paths, request/response format, and at least one example. "
            + "The documentation must mention at least one HTTP endpoint path (e.g. POST /shorten). "
            + "Keep the documentation under 200 words.";

    private final LlmClient llm;

    public LlmDocumentationStage(LlmClient llm) {
        this.llm = llm;
    }

    @Override
    public String id() {
        return "documentation";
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
                new StageResult.Failure("LLM documentation validation failed after retries: " + reason);
    }

    @Override
    public StageResult execute(WorkflowContext ctx) {
        LlmRequest request = new LlmRequest(
                LlmRequest.DEFAULT_MODEL,
                SYSTEM_PROMPT,
                "Document the URL shortener API: "
                + "POST /shorten (creates a short URL from a long URL) and "
                + "GET /{code} (redirects to the original URL). "
                + "Include request format, response format, and a usage example.");

        String artifact = llm.complete(request).text();

        boolean hasEndpointRef = artifact.contains("/shorten")
                || artifact.contains("/{code}")
                || artifact.contains("POST")
                || artifact.contains("GET");

        if (!hasEndpointRef) {
            throw new RetryableException(
                    "Documentation missing endpoint references");
        }

        // Also publish under this stage's per-stage namespaced policy-contract keys so the content
        // lint + path allowlist fire on THIS stage's own artifact post-execution — and so the
        // concurrent testing branch can never overwrite the key being linted.
        return new StageResult.Success(Map.of(
                "documentation.artifact", artifact,
                ArtifactScopedRule.keyFor(ArtifactContentLintRule.CONTEXT_KEY, id()), artifact,
                ArtifactScopedRule.keyFor(ArtifactPathAllowlistRule.CONTEXT_KEY, id()),
                "docs/scenarios/artifacts/documentation.artifact.md"));
    }
}
