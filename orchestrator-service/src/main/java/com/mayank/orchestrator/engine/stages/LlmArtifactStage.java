package com.mayank.orchestrator.engine.stages;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.governance.Fallback;
import com.mayank.orchestrator.engine.governance.RetryPolicy;
import com.mayank.orchestrator.engine.governance.RetryableException;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmRequest;
import com.mayank.orchestrator.engine.policy.rules.ArtifactContentLintRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactPathAllowlistRule;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Generic LLM-backed SDLC stage: sends intent + constraints + acceptance criteria, then validates
 * the returned artifact against an injected {@link ArtifactValidator} before the stage may pass.
 * Validation failure throws {@link RetryableException}, routing into the engine's retry/fallback
 * path. This generalises the fixed testing/documentation stages so scenario-specific stages
 * (e.g. brownfield "design" must reason about the codebase; ambiguous "requirements" must surface
 * assumptions) are declared as data rather than bespoke classes.
 */
public final class LlmArtifactStage implements Stage {

    /** Returns empty when the artifact satisfies the acceptance criteria, else a failure reason. */
    @FunctionalInterface
    public interface ArtifactValidator {
        Optional<String> validate(String artifact);
    }

    private static final int MAX_ATTEMPTS = 3;

    private final String id;
    private final List<String> dependsOn;
    private final LlmClient llm;
    private final String systemPrompt;
    private final String userPrompt;
    private final String outputKey;
    private final ArtifactValidator validator;

    public LlmArtifactStage(
            String id,
            List<String> dependsOn,
            LlmClient llm,
            String systemPrompt,
            String userPrompt,
            String outputKey,
            ArtifactValidator validator) {
        this.id = id;
        this.dependsOn = List.copyOf(dependsOn);
        this.llm = llm;
        this.systemPrompt = systemPrompt;
        this.userPrompt = userPrompt;
        this.outputKey = outputKey;
        this.validator = validator;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public List<String> dependsOn() {
        return dependsOn;
    }

    @Override
    public RetryPolicy retryPolicy() {
        return RetryPolicy.of(MAX_ATTEMPTS, Duration.ofSeconds(1));
    }

    @Override
    public Fallback fallback() {
        return (ctx, reason) ->
                new StageResult.Failure("LLM artifact '" + id + "' failed validation after retries: "
                        + reason);
    }

    @Override
    public StageResult execute(WorkflowContext ctx) {
        String artifact = llm.complete(
                new LlmRequest(LlmRequest.DEFAULT_MODEL, systemPrompt, userPrompt)).text();

        Optional<String> failure = validator.validate(artifact);
        if (failure.isPresent()) {
            throw new RetryableException(failure.get());
        }
        // Publish the artifact under its own key AND under the policy-contract keys, so the
        // pre-execution policy phase (content lint + path allowlist) evaluates the REAL artifact
        // before any downstream stage runs.
        return new StageResult.Success(Map.of(
                outputKey, artifact,
                ArtifactContentLintRule.CONTEXT_KEY, artifact,
                ArtifactPathAllowlistRule.CONTEXT_KEY,
                "docs/scenarios/artifacts/" + outputKey + ".md"));
    }
}
