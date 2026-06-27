package com.mayank.orchestrator.workflow;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.governance.ApprovalGate;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.stages.LlmDocumentationStage;
import com.mayank.orchestrator.engine.stages.LlmTestingStage;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Assembles the SDLC orchestration DAG over the URL shortener:
 *
 * <pre>
 * requirements → design → implementation → (testing ∥ documentation) → release-readiness
 * </pre>
 *
 * <p>{@code requirements}, {@code design}, and {@code implementation} are lightweight coordination
 * stages — the orchestrator drives the SDLC, it does not regenerate the product. {@code testing}
 * and {@code documentation} are the real LLM-backed stages whose artifacts are validated by their
 * exit gates. {@code release-readiness} is the JOIN and the single high-impact stage gated behind
 * explicit human approval.
 */
@Component
public class SdlcWorkflow {

    private final LlmClient llm;

    public SdlcWorkflow(LlmClient llm) {
        this.llm = llm;
    }

    public DependencyGraph graph() {
        Stage requirements = coordinationStage(
                "requirements", List.of(), "requirements.summary",
                "Requirements captured for the URL shortener service.");
        Stage design = coordinationStage(
                "design", List.of("requirements"), "design.summary",
                "Design confirmed: REST endpoints, Postgres system-of-record, Redis cache.");
        Stage implementation = coordinationStage(
                "implementation", List.of("design"), "implementation.summary",
                "Implementation in place: POST /shorten and GET /{code}.");

        Stage testing = new LlmTestingStage(llm);
        Stage documentation = new LlmDocumentationStage(llm);
        Stage releaseReadiness = releaseReadinessStage();

        return new DependencyGraph(List.of(
                requirements, design, implementation, testing, documentation, releaseReadiness));
    }

    private static Stage coordinationStage(
            String id, List<String> dependsOn, String outputKey, String summary) {
        return new Stage() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public List<String> dependsOn() {
                return dependsOn;
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Success(Map.of(outputKey, summary));
            }
        };
    }

    private static Stage releaseReadinessStage() {
        return new Stage() {
            @Override
            public String id() {
                return "release-readiness";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("testing", "documentation");
            }

            @Override
            public ApprovalGate approvalGate() {
                // High-impact: always requires explicit human sign-off before release.
                return ctx -> true;
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.of("release", "approved");
            }
        };
    }
}
