package com.mayank.orchestrator.engine.policy;

/**
 * Marker for {@link PolicyRule}s that evaluate a SINGLE producing stage's OWN artifact (its content
 * or declared write path), rather than scanning the whole shared context.
 *
 * <p><strong>Why this distinction exists.</strong> In a parallel wave (e.g. {@code testing ∥
 * documentation}) two stages produce artifacts concurrently. A single shared context key cannot
 * represent both producers — the deterministic merge is last-writer-wins, so one artifact silently
 * overwrites the other — and relying on a <em>successor's</em> pre-execution check means a terminal
 * producer's artifact is never linted at all. Artifact-scoped rules are therefore run
 * POST-execution, per producing stage, against that stage's own per-stage {@link #keyFor namespaced
 * key} — before its outputs merge into the parent context or reach disk. Context-wide rules (e.g.
 * secret scanning) are NOT artifact-scoped and continue to run over the full context in the
 * pre-execution phase.
 */
public interface ArtifactScopedRule extends PolicyRule {

    /** Canonical (un-namespaced) context key this rule reads when evaluating a single artifact. */
    String contextKey();

    /**
     * Per-producer namespaced key for {@code stageId}. There is one producer per stage, so
     * concurrent producers in the same wave write distinct keys and never overwrite each other.
     */
    static String keyFor(String contextKey, String stageId) {
        return contextKey + "." + stageId;
    }
}
