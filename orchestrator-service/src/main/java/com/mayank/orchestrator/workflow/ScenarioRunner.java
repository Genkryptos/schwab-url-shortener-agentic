package com.mayank.orchestrator.workflow;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.observability.AuditReport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Executes a named governed scenario DAG and persists its deliverables under
 * {@code <baseDir>/<scenario>/}: one file per produced artifact, the reconstructable audit trace,
 * and the metrics summary. All three derive from the single run, so they always reconcile.
 */
@Component
public class ScenarioRunner {

    private final WorkflowEngine engine;
    private final LlmClient llm;

    public ScenarioRunner(WorkflowEngine engine, LlmClient llm) {
        this.engine = engine;
        this.llm = llm;
    }

    public record ScenarioOutcome(String runId, Path directory, WorkflowResult result) {}

    public ScenarioOutcome runAndPersist(String scenario, Path baseDir) throws IOException {
        DependencyGraph graph = ScenarioCatalog.forName(scenario, llm);
        String runId = scenario + "-" + Instant.now().toEpochMilli();

        WorkflowResult result = engine.run(graph, WorkflowContext.start(runId));

        Path dir = baseDir.resolve(scenario);
        persist(dir, runId, result);
        return new ScenarioOutcome(runId, dir, result);
    }

    private void persist(Path dir, String runId, WorkflowResult result) throws IOException {
        Path artifacts = dir.resolve("artifacts");
        Files.createDirectories(artifacts);

        for (Map.Entry<String, Object> entry : result.finalContext().state().entrySet()) {
            Path file = artifacts.resolve(sanitize(entry.getKey()) + ".md");
            Files.writeString(file, String.valueOf(entry.getValue()), StandardCharsets.UTF_8);
        }

        Files.writeString(dir.resolve("audit-trace.txt"),
                AuditReport.renderTrace(runId, result.log()), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("metrics.txt"),
                AuditReport.renderMetrics(runId, result.log()), StandardCharsets.UTF_8);
    }

    private static String sanitize(String key) {
        return key.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
