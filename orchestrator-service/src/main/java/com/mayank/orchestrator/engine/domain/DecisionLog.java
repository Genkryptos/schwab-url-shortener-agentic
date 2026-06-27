package com.mayank.orchestrator.engine.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;

/** Append-only sequence of {@link DecisionEvent}s recording every workflow state transition. */
public final class DecisionLog {

    private final List<DecisionEvent> events;

    public static DecisionLog empty() {
        return new DecisionLog(List.of());
    }

    @JsonCreator
    public DecisionLog(@JsonProperty("events") List<DecisionEvent> events) {
        this.events = List.copyOf(events);
    }

    public DecisionLog append(DecisionEvent event) {
        var next = new ArrayList<>(events);
        next.add(event);
        return new DecisionLog(List.copyOf(next));
    }

    @JsonProperty("events")
    public List<DecisionEvent> events() {
        return events;
    }

    public List<DecisionEvent> forStage(String stageId) {
        return events.stream().filter(e -> stageId.equals(e.stageId())).toList();
    }
}
