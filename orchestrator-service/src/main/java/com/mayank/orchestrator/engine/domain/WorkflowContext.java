package com.mayank.orchestrator.engine.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable cross-stage state carrier. Each write via {@link #put} produces a new instance;
 * the full {@link #lineage} is the append-only history of every write, enabling complete
 * reconstruction of how the workflow arrived at its current state.
 *
 * <p>Values stored in the context must be JSON-serializable primitives (String, Number, Boolean,
 * List, Map). Complex types require Jackson annotations for round-trip fidelity through Redis.
 */
public final class WorkflowContext {

    private final String workflowId;
    private final Map<String, Object> state;
    private final List<ContextSnapshot> lineage;

    public record ContextSnapshot(
            String stageId,
            String key,
            Object previousValue,
            Object value,
            Instant capturedAt) {}

    public static WorkflowContext start(String workflowId) {
        Objects.requireNonNull(workflowId, "workflowId is required");
        return new WorkflowContext(workflowId, Map.of(), List.of());
    }

    @JsonCreator
    public WorkflowContext(
            @JsonProperty("workflowId") String workflowId,
            @JsonProperty("state") Map<String, Object> state,
            @JsonProperty("lineage") List<ContextSnapshot> lineage) {
        this.workflowId = Objects.requireNonNull(workflowId, "workflowId is required");
        this.state = Map.copyOf(state);
        this.lineage = List.copyOf(lineage);
    }

    /** Returns a new context with {@code key} bound to {@code value} and the snapshot appended. */
    public WorkflowContext put(String stageId, String key, Object value) {
        var snap = new ContextSnapshot(stageId, key, state.get(key), value, Instant.now());
        var newState = new HashMap<>(state);
        newState.put(key, value);
        var newLineage = new ArrayList<>(lineage);
        newLineage.add(snap);
        return new WorkflowContext(workflowId, Map.copyOf(newState), List.copyOf(newLineage));
    }

    public Optional<Object> get(String key) {
        return Optional.ofNullable(state.get(key));
    }

    @JsonProperty("workflowId")
    public String workflowId() {
        return workflowId;
    }

    @JsonProperty("state")
    public Map<String, Object> state() {
        return state;
    }

    @JsonProperty("lineage")
    public List<ContextSnapshot> lineage() {
        return lineage;
    }
}
