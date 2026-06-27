package com.mayank.orchestrator;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.observability.AuditReport;
import com.mayank.orchestrator.workflow.ScenarioCatalog;
import com.mayank.orchestrator.workflow.ScenarioRunner;
import com.mayank.orchestrator.workflow.SdlcWorkflow;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class OrchestratorApplication implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(OrchestratorApplication.class);

    private static final String RUN_ARG = "run-sdlc";
    private static final Path SCENARIO_BASE_DIR = Path.of("docs", "scenarios");

    private final WorkflowEngine engine;
    private final SdlcWorkflow sdlcWorkflow;
    private final ScenarioRunner scenarioRunner;

    public OrchestratorApplication(
            WorkflowEngine engine, SdlcWorkflow sdlcWorkflow, ScenarioRunner scenarioRunner) {
        this.engine = engine;
        this.sdlcWorkflow = sdlcWorkflow;
        this.scenarioRunner = scenarioRunner;
    }

    public static void main(String[] args) {
        SpringApplication.run(OrchestratorApplication.class, args);
    }

    @Override
    public void run(String... args) {
        String scenario = Arrays.stream(args)
                .filter(ScenarioCatalog.NAMES::contains)
                .findFirst()
                .orElse(null);
        if (scenario != null) {
            runScenario(scenario);
            return;
        }

        if (Arrays.asList(args).contains(RUN_ARG)) {
            runSdlc();
            return;
        }

        log.info("Orchestrator ready. Usage: pass a scenario <{}> or '{}'.",
                String.join("|", ScenarioCatalog.NAMES), RUN_ARG);
    }

    private void runScenario(String scenario) {
        log.info("Running scenario '{}'", scenario);
        try {
            ScenarioRunner.ScenarioOutcome outcome =
                    scenarioRunner.runAndPersist(scenario, SCENARIO_BASE_DIR);
            log.info("Scenario '{}' outcome={} artifacts={}",
                    scenario, outcome.result().outcome(), outcome.directory().toAbsolutePath());
            log.info(System.lineSeparator()
                    + AuditReport.render(outcome.runId(), outcome.result().log()));
            if (!outcome.result().succeeded()) {
                log.warn("Scenario '{}' did not succeed: stage={} reason={}", scenario,
                        outcome.result().failedStageId(), outcome.result().failureReason());
            }
        } catch (IOException e) {
            log.error("Failed to persist scenario '{}' artifacts: {}", scenario, e.getMessage());
        }
    }

    private void runSdlc() {
        String workflowId = "sdlc-" + Instant.now().toEpochMilli();
        log.info("Starting SDLC workflow id={}", workflowId);

        WorkflowResult result =
                engine.run(sdlcWorkflow.graph(), WorkflowContext.start(workflowId));

        log.info("SDLC workflow id={} outcome={}", workflowId, result.outcome());
        log.info(System.lineSeparator() + AuditReport.render(workflowId, result.log()));
        if (!result.succeeded()) {
            log.warn("Workflow did not succeed: stage={} reason={}",
                    result.failedStageId(), result.failureReason());
        }
    }
}
