package io.dataanaagent.core.model;

import io.dataanaagent.spi.model.ModelTaskType;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable routing policy snapshot mapping each {@link ModelTaskType} to ordered candidate aliases
 * and per-model reasoning effort levels.
 */
public final class RoutingPolicy {
    private final String version;
    private final Map<ModelTaskType, List<String>> routes;
    private final Map<ModelTaskType, Map<String, String>> taskEfforts;
    private final Map<ModelTaskType, Integer> primaryWeightPercent;

    public RoutingPolicy(String version,
                         Map<ModelTaskType, List<String>> routes,
                         Map<ModelTaskType, Map<String, String>> taskEfforts,
                         Map<ModelTaskType, Integer> primaryWeightPercent) {
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("Routing policy version is required");
        }
        this.version = version;
        Map<ModelTaskType, List<String>> r = new EnumMap<>(ModelTaskType.class);
        if (routes != null) {
            routes.forEach((k, v) -> r.put(k, v == null ? List.of() : List.copyOf(v)));
        }
        this.routes = Collections.unmodifiableMap(r);

        Map<ModelTaskType, Map<String, String>> e = new EnumMap<>(ModelTaskType.class);
        if (taskEfforts != null) {
            taskEfforts.forEach((k, v) -> e.put(k, v == null ? Map.of() : Map.copyOf(v)));
        }
        this.taskEfforts = Collections.unmodifiableMap(e);

        Map<ModelTaskType, Integer> w = new EnumMap<>(ModelTaskType.class);
        if (primaryWeightPercent != null) {
            w.putAll(primaryWeightPercent);
        }
        this.primaryWeightPercent = Collections.unmodifiableMap(w);
    }

    public String version() {
        return version;
    }

    public List<String> candidatesFor(ModelTaskType taskType) {
        return routes.getOrDefault(taskType, List.of());
    }

    public String effortFor(ModelTaskType taskType, String alias) {
        Map<String, String> map = taskEfforts.get(taskType);
        return map == null ? null : map.get(alias);
    }

    public int primaryWeightPercent(ModelTaskType taskType) {
        return Math.max(0, Math.min(100, primaryWeightPercent.getOrDefault(taskType, 100)));
    }

    public static Builder builder(String version) {
        return new Builder(version);
    }

    public static final class Builder {
        private final String version;
        private final Map<ModelTaskType, List<String>> routes = new EnumMap<>(ModelTaskType.class);
        private final Map<ModelTaskType, Map<String, String>> taskEfforts = new EnumMap<>(ModelTaskType.class);
        private final Map<ModelTaskType, Integer> primaryWeights = new EnumMap<>(ModelTaskType.class);

        private Builder(String version) {
            this.version = version;
        }

        public Builder route(ModelTaskType taskType, List<String> aliases) {
            routes.put(taskType, List.copyOf(aliases));
            return this;
        }

        public Builder efforts(ModelTaskType taskType, Map<String, String> efforts) {
            taskEfforts.put(taskType, new LinkedHashMap<>(efforts));
            return this;
        }

        public Builder primaryWeight(ModelTaskType taskType, int percent) {
            primaryWeights.put(taskType, percent);
            return this;
        }

        public RoutingPolicy build() {
            return new RoutingPolicy(version, routes, taskEfforts, primaryWeights);
        }
    }
}
