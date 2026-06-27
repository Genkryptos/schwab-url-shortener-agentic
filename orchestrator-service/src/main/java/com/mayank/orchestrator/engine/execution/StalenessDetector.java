package com.mayank.orchestrator.engine.execution;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.domain.WorkflowContext.ContextSnapshot;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Derives which upstream stages changed by diffing a prior run's context against a current one, so a
 * re-plan can be triggered automatically rather than by the caller naming the changed stage.
 *
 * <p>Attribution comes from the <strong>prior lineage</strong>: each context key is mapped back to
 * the stage that produced it during the original run (last writer wins). A key whose value differs
 * between the two contexts is attributed to that original producer — independent of how the edit was
 * applied. New keys with no prior producer are ignored (nothing downstream depended on them yet).
 */
public final class StalenessDetector {

    private StalenessDetector() {}

    public static Set<String> changedStages(WorkflowContext prior, WorkflowContext current) {
        Map<String, String> producers = producersOf(prior);

        Set<String> keys = new LinkedHashSet<>(prior.state().keySet());
        keys.addAll(current.state().keySet());

        Set<String> changed = new LinkedHashSet<>();
        for (String key : keys) {
            Object before = prior.get(key).orElse(null);
            Object after = current.get(key).orElse(null);
            if (!Objects.equals(before, after)) {
                String producer = producers.get(key);
                if (producer != null) {
                    changed.add(producer);
                }
            }
        }
        return changed;
    }

    private static Map<String, String> producersOf(WorkflowContext ctx) {
        Map<String, String> producers = new HashMap<>();
        for (ContextSnapshot snapshot : ctx.lineage()) {
            producers.put(snapshot.key(), snapshot.stageId()); // last writer wins
        }
        return producers;
    }
}
