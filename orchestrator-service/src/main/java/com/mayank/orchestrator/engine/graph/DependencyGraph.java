package com.mayank.orchestrator.engine.graph;

import com.mayank.orchestrator.engine.domain.Stage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Immutable directed acyclic graph of {@link Stage}s. Acyclicity and reference completeness are
 * validated at construction time using Kahn's level-order BFS; any violation throws a typed
 * exception rather than propagating a corrupt graph into the engine.
 *
 * <p>Stages are grouped into parallel {@link #waves()}: all stages in the same wave have no
 * intra-wave dependencies and can execute concurrently. Topological order is deterministic for a
 * given input ordering (LinkedHashMap/LinkedHashSet preserve insertion order).
 */
public final class DependencyGraph {

    private final Map<String, Stage> stages;
    private final List<String> topologicalOrder;
    private final List<List<String>> waves;
    private final Map<String, List<String>> dependents;

    public DependencyGraph(Collection<? extends Stage> stages) {
        // 1. Index and check for duplicate IDs
        Map<String, Stage> index = new LinkedHashMap<>();
        for (Stage s : stages) {
            if (index.put(s.id(), s) != null) {
                throw new IllegalArgumentException("Duplicate stage id: '" + s.id() + "'.");
            }
        }

        // 2. Verify all dependsOn references name existing stages
        for (Stage s : stages) {
            for (String dep : s.dependsOn()) {
                if (!index.containsKey(dep)) {
                    throw new UnknownStageException(s.id(), dep);
                }
            }
        }

        // 3. Kahn's level-order BFS — computes waves and detects cycles.
        //    Each iteration drains the current frontier (one BFS level = one wave) and seeds
        //    the next frontier from newly zero-in-degree nodes.
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();

        for (String id : index.keySet()) {
            inDegree.put(id, 0);
            dependents.put(id, new ArrayList<>());
        }
        for (Stage s : stages) {
            for (String dep : s.dependsOn()) {
                dependents.get(dep).add(s.id());
                inDegree.merge(s.id(), 1, Integer::sum);
            }
        }

        Queue<String> current = new ArrayDeque<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) current.add(e.getKey());
        }

        List<List<String>> computedWaves = new ArrayList<>();
        List<String> order = new ArrayList<>(index.size());

        while (!current.isEmpty()) {
            List<String> wave = List.copyOf(current); // snapshot this BFS level
            computedWaves.add(wave);
            order.addAll(wave);
            Queue<String> next = new ArrayDeque<>();
            for (String id : wave) {
                for (String dep : dependents.get(id)) {
                    if (inDegree.merge(dep, -1, Integer::sum) == 0) {
                        next.add(dep);
                    }
                }
            }
            current = next;
        }

        if (order.size() != index.size()) {
            Set<String> remaining = new LinkedHashSet<>(index.keySet());
            remaining.removeAll(order);
            throw new CyclicDependencyException(remaining);
        }

        Map<String, List<String>> immutableDependents = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : dependents.entrySet()) {
            immutableDependents.put(e.getKey(), List.copyOf(e.getValue()));
        }

        this.stages = Map.copyOf(new HashMap<>(index));
        this.topologicalOrder = List.copyOf(order);
        this.waves = List.copyOf(computedWaves);
        this.dependents = Map.copyOf(immutableDependents);
    }

    public List<String> topologicalOrder() {
        return topologicalOrder;
    }

    /** BFS-level groups — stages in the same wave have no intra-wave dependencies. */
    public List<List<String>> waves() {
        return waves;
    }

    public Stage stage(String id) {
        Stage s = stages.get(id);
        if (s == null) throw new UnknownStageException("<engine>", id);
        return s;
    }

    /**
     * All stages transitively downstream of {@code changedIds}, computed by BFS over the existing
     * dependency edges (no separate graph). The seed stages themselves are excluded — their changed
     * artifact is the trigger, not a stage to re-run. Used by re-planning to mark the stale subset.
     */
    public Set<String> transitiveDependents(Collection<String> changedIds) {
        for (String id : changedIds) {
            if (!stages.containsKey(id)) {
                throw new UnknownStageException("<replan>", id);
            }
        }
        Set<String> result = new LinkedHashSet<>();
        Queue<String> frontier = new ArrayDeque<>(changedIds);
        while (!frontier.isEmpty()) {
            String current = frontier.poll();
            for (String dependent : dependents.getOrDefault(current, List.of())) {
                if (result.add(dependent)) {
                    frontier.add(dependent);
                }
            }
        }
        result.removeAll(changedIds); // a seed is never re-run, even if downstream of another seed
        return result;
    }
}
