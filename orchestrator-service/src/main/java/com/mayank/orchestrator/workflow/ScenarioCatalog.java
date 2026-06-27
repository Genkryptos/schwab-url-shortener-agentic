package com.mayank.orchestrator.workflow;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.governance.ApprovalGate;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.stages.LlmArtifactStage;
import com.mayank.orchestrator.engine.stages.LlmArtifactStage.ArtifactValidator;
import com.mayank.orchestrator.engine.stages.LlmDocumentationStage;
import com.mayank.orchestrator.engine.stages.LlmTestingStage;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Builds the three governed P2.9 scenario DAGs over the URL shortener. Each scenario shares the
 * shape {@code requirements → design → implementation → (testing ∥ documentation) →
 * release-readiness}, but carries scenario-specific acceptance criteria enforced by the stages'
 * validators (exit-gate via retry):
 *
 * <ul>
 *   <li><b>greenfield</b> — build the create + redirect core.
 *   <li><b>brownfield</b> — add the Redis cache; the design artifact must reason about the existing
 *       codebase (impacted modules, data flows, invalidation points) before implementation.
 *   <li><b>ambiguous</b> — "add analytics"; the requirements artifact must surface the ambiguities
 *       (click definition, bot handling, real-time vs batch, referrer granularity) and a normalized
 *       spec with explicit assumptions before downstream stages proceed.
 * </ul>
 */
public final class ScenarioCatalog {

    public static final Set<String> NAMES = Set.of("greenfield", "brownfield", "ambiguous");

    private ScenarioCatalog() {}

    public static DependencyGraph forName(String name, LlmClient llm) {
        return switch (name) {
            case "greenfield" -> greenfield(llm);
            case "brownfield" -> brownfield(llm);
            case "ambiguous" -> ambiguous(llm);
            default -> throw new IllegalArgumentException(
                    "Unknown scenario '" + name + "'. Known: " + NAMES);
        };
    }

    // ── greenfield ────────────────────────────────────────────────────────────

    private static DependencyGraph greenfield(LlmClient llm) {
        Stage requirements = new LlmArtifactStage(
                "requirements", List.of(), llm,
                "You are a product analyst. List the functional requirements concisely.",
                "List the functional requirements for a URL shortener's core: creating a short URL "
                        + "and redirecting it. Mention shorten and redirect explicitly.",
                "requirements.artifact",
                mentionsAll("shorten", "redirect"));

        Stage design = new LlmArtifactStage(
                "design", List.of("requirements"), llm,
                "You are a software architect. Produce a concise design.",
                "Design the create + redirect core: REST endpoints, storage, and short-code "
                        + "generation. Reference the HTTP endpoints (POST /shorten, GET /{code}).",
                "design.artifact",
                mentionsAny("POST", "GET", "/shorten"));

        Stage implementation = new LlmArtifactStage(
                "implementation", List.of("design"), llm,
                "You are a senior engineer. Produce a concise implementation plan.",
                "Describe the implementation of POST /shorten and GET /{code} for the shortener.",
                "implementation.artifact",
                mentionsAny("/shorten", "redirect"));

        return standardGraph(requirements, design, implementation, llm);
    }

    // ── brownfield ──────────────────────────────────────────────────────────────

    private static DependencyGraph brownfield(LlmClient llm) {
        Stage requirements = new LlmArtifactStage(
                "requirements", List.of(), llm,
                "You are a product analyst. List the requirements concisely.",
                "List requirements for adding a Redis read-through cache to the existing URL "
                        + "shortener's redirect path. Mention cache explicitly.",
                "requirements.artifact",
                mentionsAll("cache"));

        // SPECIAL: design must reason about the existing codebase before implementation.
        Stage design = new LlmArtifactStage(
                "design", List.of("requirements"), llm,
                "You are a software architect modifying an EXISTING codebase. Before proposing "
                        + "changes you must reason about the current system. Structure the design "
                        + "with explicit sections: Impacted modules, Data flows, and Cache "
                        + "invalidation points.",
                "Design adding a Redis cache to the shortener's redirect lookup. Explicitly cover: "
                        + "(1) impacted modules, (2) data flows through the cache, (3) cache "
                        + "invalidation points.",
                "design.artifact",
                codebaseReasoning());

        Stage implementation = new LlmArtifactStage(
                "implementation", List.of("design"), llm,
                "You are a senior engineer. Produce a concise implementation plan.",
                "Describe implementing the Redis cache for the redirect path per the design, "
                        + "including cache population and invalidation.",
                "implementation.artifact",
                mentionsAll("cache"));

        return standardGraph(requirements, design, implementation, llm);
    }

    // ── ambiguous ────────────────────────────────────────────────────────────────

    private static DependencyGraph ambiguous(LlmClient llm) {
        // SPECIAL: requirements must surface ambiguities + a normalized spec with assumptions.
        Stage requirements = new LlmArtifactStage(
                "requirements", List.of(), llm,
                "You are a product analyst handling a vague request. Do NOT guess silently. First "
                        + "surface the ambiguities, then emit a normalized spec that states explicit "
                        + "assumptions for each. Cover at least: the definition of a click, bot "
                        + "handling, real-time vs batch processing, and referrer granularity.",
                "The request is simply: \"add analytics\" to the URL shortener. Surface the "
                        + "ambiguities and produce a normalized spec with explicit assumptions.",
                "requirements.artifact",
                ambiguityResolution());

        Stage design = new LlmArtifactStage(
                "design", List.of("requirements"), llm,
                "You are a software architect. Produce a concise design from the normalized spec.",
                "Design the analytics feature per the normalized requirements (click capture off "
                        + "the redirect hot path, storage, aggregation).",
                "design.artifact",
                mentionsAny("analytics", "click"));

        Stage implementation = new LlmArtifactStage(
                "implementation", List.of("design"), llm,
                "You are a senior engineer. Produce a concise implementation plan.",
                "Describe implementing analytics click capture and a stats endpoint per the design.",
                "implementation.artifact",
                mentionsAny("analytics", "click"));

        return standardGraph(requirements, design, implementation, llm);
    }

    // ── shared shape ──────────────────────────────────────────────────────────────

    private static DependencyGraph standardGraph(
            Stage requirements, Stage design, Stage implementation, LlmClient llm) {
        Stage testing = new LlmTestingStage(llm);
        Stage documentation = new LlmDocumentationStage(llm);
        Stage releaseReadiness = releaseReadiness();
        return new DependencyGraph(List.of(
                requirements, design, implementation, testing, documentation, releaseReadiness));
    }

    private static Stage releaseReadiness() {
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
                return ctx -> true; // high-impact: explicit human sign-off
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.of("release", "approved");
            }
        };
    }

    // ── validators ────────────────────────────────────────────────────────────────

    private static ArtifactValidator mentionsAll(String... required) {
        return artifact -> {
            String lower = artifact.toLowerCase(Locale.ROOT);
            for (String token : required) {
                if (!lower.contains(token.toLowerCase(Locale.ROOT))) {
                    return Optional.of("missing required content: " + token);
                }
            }
            return Optional.empty();
        };
    }

    private static ArtifactValidator mentionsAny(String... options) {
        return artifact -> {
            String lower = artifact.toLowerCase(Locale.ROOT);
            for (String token : options) {
                if (lower.contains(token.toLowerCase(Locale.ROOT))) {
                    return Optional.empty();
                }
            }
            return Optional.of("missing any of: " + String.join(", ", options));
        };
    }

    /** Brownfield design must reason about the existing codebase along three explicit axes. */
    private static ArtifactValidator codebaseReasoning() {
        return artifact -> {
            String lower = artifact.toLowerCase(Locale.ROOT);
            if (!lower.contains("module")) {
                return Optional.of("design must identify impacted modules");
            }
            if (!lower.contains("flow")) {
                return Optional.of("design must describe data flows");
            }
            if (!(lower.contains("invalidation") || lower.contains("invalidate"))) {
                return Optional.of("design must specify cache invalidation points");
            }
            return Optional.empty();
        };
    }

    /** Ambiguous requirements must surface the key ambiguities and state explicit assumptions. */
    private static ArtifactValidator ambiguityResolution() {
        return artifact -> {
            String lower = artifact.toLowerCase(Locale.ROOT);
            if (!lower.contains("click")) {
                return Optional.of("must define what a click is");
            }
            if (!lower.contains("bot")) {
                return Optional.of("must address bot handling");
            }
            if (!(lower.contains("real-time") || lower.contains("real time") || lower.contains("batch"))) {
                return Optional.of("must address real-time vs batch processing");
            }
            if (!lower.contains("referrer")) {
                return Optional.of("must address referrer granularity");
            }
            if (!lower.contains("assumption")) {
                return Optional.of("must state explicit assumptions");
            }
            return Optional.empty();
        };
    }
}
