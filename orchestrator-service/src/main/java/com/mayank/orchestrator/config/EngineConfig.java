package com.mayank.orchestrator.config;

import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.policy.PolicyEngine;
import com.mayank.orchestrator.engine.policy.rules.ArtifactContentLintRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactPathAllowlistRule;
import com.mayank.orchestrator.engine.policy.rules.NoSecretInContextRule;
import com.mayank.orchestrator.engine.store.StateStore;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class EngineConfig {

    @Bean
    public PolicyEngine policyEngine() {
        return new PolicyEngine(List.of(
                new NoSecretInContextRule(),
                // Artifacts may only be written under docs/scenarios/** — matches what the LLM
                // stages declare as artifact.path and what ScenarioRunner is permitted to write.
                new ArtifactPathAllowlistRule(Set.of("docs/scenarios")),
                new ArtifactContentLintRule()));
    }

    @Bean
    public WorkflowEngine workflowEngine(
            StateStore stateStore,
            ApprovalProvider approvalProvider,
            PolicyEngine policyEngine) {
        return new WorkflowEngine(stateStore, Sleeper.real(), approvalProvider, policyEngine);
    }
}
