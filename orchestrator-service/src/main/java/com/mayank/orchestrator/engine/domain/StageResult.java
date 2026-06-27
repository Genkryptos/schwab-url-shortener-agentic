package com.mayank.orchestrator.engine.domain;

import java.util.Map;

public sealed interface StageResult permits StageResult.Success, StageResult.Failure, StageResult.Skipped {

    record Success(Map<String, Object> outputs) implements StageResult {
        public Success {
            outputs = Map.copyOf(outputs);
        }

        public static Success of(String key, Object value) {
            return new Success(Map.of(key, value));
        }

        public static Success empty() {
            return new Success(Map.of());
        }
    }

    record Failure(String reason, Throwable cause) implements StageResult {
        public Failure(String reason) {
            this(reason, null);
        }
    }

    record Skipped(String reason) implements StageResult {}
}
