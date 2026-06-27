package com.mayank.orchestrator.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScenarioRunnerTest {

    @Test
    void runAndPersist_writesArtifactSet_auditTrace_andMetrics(@TempDir Path baseDir)
            throws IOException {
        var runner = new ScenarioRunner(
                new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp()),
                ScenarioFakes.compliant());

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isTrue();

        Path dir = baseDir.resolve("greenfield");
        assertThat(outcome.directory()).isEqualTo(dir);

        // Artifact set — one file per produced context output.
        Path artifacts = dir.resolve("artifacts");
        assertThat(artifacts.resolve("requirements.artifact.md")).exists();
        assertThat(artifacts.resolve("design.artifact.md")).exists();
        assertThat(artifacts.resolve("implementation.artifact.md")).exists();
        assertThat(artifacts.resolve("test.report.md")).exists();
        assertThat(artifacts.resolve("documentation.artifact.md")).exists();
        assertThat(artifacts.resolve("release.md")).exists();

        // Reconstructable audit log.
        Path trace = dir.resolve("audit-trace.txt");
        assertThat(trace).exists();
        assertThat(Files.readString(trace))
                .contains("=== Audit trace: " + outcome.runId())
                .contains("STAGE_COMPLETED")
                .contains("APPROVAL_GRANTED");

        // Metrics summary.
        Path metrics = dir.resolve("metrics.txt");
        assertThat(metrics).exists();
        assertThat(Files.readString(metrics))
                .contains("=== Metrics: " + outcome.runId())
                .contains("success rate: 100.0%");
    }
}
