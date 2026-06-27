package com.mayank.orchestrator.engine.store;

import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.WorkflowContext;

public record WorkflowState(WorkflowContext context, DecisionLog log) {}
