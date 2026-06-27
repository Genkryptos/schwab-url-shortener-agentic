package com.mayank.orchestrator.infrastructure.redis;

import static com.mayank.orchestrator.engine.domain.DecisionEvent.EventType.STAGE_COMPLETED;
import static com.mayank.orchestrator.engine.domain.DecisionEvent.EventType.STAGE_ENTERED;
import static com.mayank.orchestrator.engine.domain.DecisionEvent.EventType.STAGE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.store.WorkflowState;
import com.redis.testcontainers.RedisContainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Integration test for {@link RedisStateStore} against a real Redis (Testcontainers). Proves the
 * P2.1 acceptance criterion with the actual runtime store: a full context (state + append-only
 * lineage) and decision log survive a serialize → Redis → deserialize round-trip with fidelity.
 */
@Testcontainers
class RedisStateStoreIT {

    @Container
    static final RedisContainer REDIS =
            new RedisContainer(DockerImageName.parse("redis:7-alpine"));

    private RedisStateStore store;

    @BeforeEach
    void setUp() {
        var config = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getFirstMappedPort());
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        var template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();

        var mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();

        store = new RedisStateStore(template, mapper);
    }

    @Test
    void saveThenLoad_roundTripsContextLineageAndDecisionLog() {
        String id = "wf-redis-roundtrip";
        WorkflowContext ctx = WorkflowContext.start(id)
                .put("requirements", "answer", 42)
                .put("testing", "status", "green");

        DecisionLog log = DecisionLog.empty()
                .append(DecisionEvent.entered(id, "requirements"))
                .append(DecisionEvent.completed(id, "requirements"))
                .append(DecisionEvent.failed(id, "testing", "verdict missing"));

        store.save(ctx, log);

        WorkflowState loaded = store.load(id).orElseThrow();

        // Current state survives, including numeric typing
        assertThat(loaded.context().get("answer")).contains(42);
        assertThat(loaded.context().get("status")).contains("green");

        // Append-only lineage is fully reconstructable, in order, with captured previous values
        assertThat(loaded.context().lineage()).hasSize(2);
        var first = loaded.context().lineage().get(0);
        assertThat(first.stageId()).isEqualTo("requirements");
        assertThat(first.key()).isEqualTo("answer");
        assertThat(first.previousValue()).isNull();
        assertThat(first.value()).isEqualTo(42);
        assertThat(first.capturedAt()).isNotNull();

        // Decision log round-trips with event types and timestamps intact
        assertThat(loaded.log().forStage("requirements"))
                .extracting(DecisionEvent::type)
                .containsExactly(STAGE_ENTERED, STAGE_COMPLETED);
        var failure = loaded.log().forStage("testing").get(0);
        assertThat(failure.type()).isEqualTo(STAGE_FAILED);
        assertThat(failure.detail()).isEqualTo("verdict missing");
        assertThat(failure.occurredAt()).isNotNull();
    }

    @Test
    void load_unknownWorkflowId_returnsEmpty() {
        assertThat(store.load("never-saved")).isEmpty();
    }
}
