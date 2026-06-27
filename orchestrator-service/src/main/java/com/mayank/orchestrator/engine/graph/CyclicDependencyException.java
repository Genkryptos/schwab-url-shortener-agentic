package com.mayank.orchestrator.engine.graph;

import java.util.Set;

public final class CyclicDependencyException extends RuntimeException {

    private final Set<String> cycleParticipants;

    public CyclicDependencyException(Set<String> participants) {
        super("Cycle detected among stages: " + participants
                + ". A workflow graph must be a directed acyclic graph (DAG).");
        this.cycleParticipants = Set.copyOf(participants);
    }

    public Set<String> cycleParticipants() {
        return cycleParticipants;
    }
}
