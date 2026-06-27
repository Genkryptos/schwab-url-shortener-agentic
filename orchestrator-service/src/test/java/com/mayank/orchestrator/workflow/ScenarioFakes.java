package com.mayank.orchestrator.workflow;

import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmResponse;

/** Deterministic, thread-safe fake LLM responses for scenario tests — no network, no key. */
final class ScenarioFakes {

    private ScenarioFakes() {}

    /** One artifact that satisfies every scenario validator (greenfield/brownfield/ambiguous). */
    static final String KITCHEN_SINK = String.join("\n",
            "# SDLC Artifact",
            "Core: create short URLs (shorten) and redirect. Endpoints: POST /shorten, GET /{code}.",
            "Brownfield cache: Redis read-through cache. Impacted modules: RedirectService, repo.",
            "Data flows: request -> cache -> store. Cache invalidation points: on update/delete.",
            "Analytics: a click is a successful redirect; bot handling via user-agent filtering;",
            "real-time vs batch: batch aggregation; referrer granularity: host-level.",
            "Assumptions: stated explicitly above.");

    private static final String TEST_REPORT = String.join("\n",
            "1. POST /shorten validates input.",
            "2. GET /{code} redirects.",
            "3. Bad input returns 400.",
            "Verdict: PASS");

    private static final String DOCS = "API: POST /shorten creates a short URL; GET /{code} redirects.";

    /** Compliant responder: routes testing/documentation by prompt, everything else to the sink. */
    static LlmClient compliant() {
        return request -> {
            String prompt = request.userPrompt();
            if (prompt.startsWith("Validate")) {
                return new LlmResponse(TEST_REPORT);
            }
            if (prompt.startsWith("Document")) {
                return new LlmResponse(DOCS);
            }
            return new LlmResponse(KITCHEN_SINK);
        };
    }

    /**
     * Like {@link #compliant()} but returns a non-compliant artifact for the stage whose user
     * prompt contains {@code brokenPromptMarker} — used to prove a scenario's special validator
     * actually blocks bad artifacts.
     */
    static LlmClient nonCompliantFor(String brokenPromptMarker) {
        return request -> {
            String prompt = request.userPrompt();
            if (prompt.contains(brokenPromptMarker)) {
                return new LlmResponse("Looks fine to me."); // fails the stage's validator
            }
            if (prompt.startsWith("Validate")) {
                return new LlmResponse(TEST_REPORT);
            }
            if (prompt.startsWith("Document")) {
                return new LlmResponse(DOCS);
            }
            return new LlmResponse(KITCHEN_SINK);
        };
    }
}
