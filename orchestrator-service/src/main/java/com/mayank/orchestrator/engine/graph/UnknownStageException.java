package com.mayank.orchestrator.engine.graph;

public final class UnknownStageException extends RuntimeException {

    public UnknownStageException(String fromStageId, String unknownDependencyId) {
        super("Stage '" + fromStageId + "' declares dependency on unknown stage '"
                + unknownDependencyId + "'.");
    }
}
