package com.mayank.orchestrator.infrastructure.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mayank.orchestrator.engine.domain.DecisionLog;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.store.StateStore;
import com.mayank.orchestrator.engine.store.WorkflowState;
import java.util.Optional;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis-backed {@link StateStore}. Each workflow is a single JSON value under
 * {@code orchestrator:workflow:{id}}. The full context (including lineage) and decision log are
 * serialized together, so a cold restart can reconstruct the complete execution history.
 *
 * <p>If Redis is unavailable at save time the exception propagates — callers should treat state
 * persistence as a hard requirement for restart-survival, not a best-effort side effect.
 */
@Component
public class RedisStateStore implements StateStore {

    static final String KEY_PREFIX = "orchestrator:workflow:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public RedisStateStore(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    @Override
    public void save(WorkflowContext ctx, DecisionLog log) {
        String key = KEY_PREFIX + ctx.workflowId();
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(new WorkflowState(ctx, log)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Failed to serialize workflow state for id=" + ctx.workflowId(), e);
        }
    }

    @Override
    public Optional<WorkflowState> load(String workflowId) {
        String json = redis.opsForValue().get(KEY_PREFIX + workflowId);
        if (json == null) return Optional.empty();
        try {
            return Optional.of(mapper.readValue(json, WorkflowState.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Failed to deserialize workflow state for id=" + workflowId, e);
        }
    }
}
