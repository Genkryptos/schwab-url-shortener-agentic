package com.mayank.orchestrator.engine.domain;

@FunctionalInterface
public interface EntryGate {

    EntryGate ALWAYS = ctx -> true;

    boolean allows(WorkflowContext ctx);
}
