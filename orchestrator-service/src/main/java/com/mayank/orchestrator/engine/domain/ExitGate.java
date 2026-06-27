package com.mayank.orchestrator.engine.domain;

@FunctionalInterface
public interface ExitGate {

    ExitGate ALWAYS = (ctx, result) -> true;

    boolean accepts(WorkflowContext ctx, StageResult result);
}
