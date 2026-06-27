package com.mayank.orchestrator.engine.policy;

/**
 * Outcome of a {@link PolicyRule} evaluation.
 *
 * <p>{@link Pass} — the stage is clear to proceed.
 * {@link Violation} — the stage is blocked; carries the rule name and human-readable reason that
 * land verbatim in the {@link com.mayank.orchestrator.engine.domain.DecisionEvent} audit trail.
 */
public sealed interface PolicyVerdict permits PolicyVerdict.Pass, PolicyVerdict.Violation {

    record Pass() implements PolicyVerdict {}

    record Violation(String rule, String reason) implements PolicyVerdict {}

    static PolicyVerdict pass() {
        return new Pass();
    }

    static PolicyVerdict violation(String rule, String reason) {
        return new Violation(rule, reason);
    }

    default boolean isViolation() {
        return this instanceof Violation;
    }
}
