package com.zzp.aiagent.health;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records real business-call outcomes. Reading health never calls a provider, so it cannot
 * create billable traffic or a concurrent probe storm.
 */
public class PassiveDependencyHealthRegistry {
    private final Map<String, Observation> observations = new ConcurrentHashMap<>();
    private final List<String> components;
    private final Duration freshness;
    private final Clock clock;

    public PassiveDependencyHealthRegistry(Collection<String> components, Duration freshness, Clock clock) {
        this.components = components.stream().map(PassiveDependencyHealthRegistry::normalize).distinct().toList();
        this.freshness = Objects.requireNonNull(freshness, "freshness");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (freshness.isNegative() || freshness.isZero()) {
            throw new IllegalArgumentException("freshness must be positive");
        }
    }

    public void success(String component) {
        String key = requireKnown(component);
        Instant now = clock.instant();
        observations.compute(key, (ignored, previous) -> new Observation(now, now, null));
    }

    public void failure(String component, HealthErrorCategory category) {
        String key = requireKnown(component);
        Instant now = clock.instant();
        observations.compute(key, (ignored, previous) -> new Observation(now,
                previous == null ? null : previous.lastSuccessAt(),
                category == null ? HealthErrorCategory.UNKNOWN : category));
    }

    public ComponentHealth snapshot(String component) {
        String key = requireKnown(component);
        Instant now = clock.instant();
        Observation observation = observations.get(key);
        if (observation == null) {
            return new ComponentHealth(key, ComponentStatus.UNKNOWN, now, null,
                    HealthErrorCategory.UNKNOWN, 0);
        }
        long age = Math.max(0, Duration.between(observation.checkedAt(), now).toMillis());
        if (age > freshness.toMillis()) {
            return new ComponentHealth(key, ComponentStatus.UNKNOWN, observation.checkedAt(),
                    observation.lastSuccessAt(), HealthErrorCategory.STALE, age);
        }
        ComponentStatus status = observation.errorCategory() == null
                ? ComponentStatus.UP : ComponentStatus.DEGRADED;
        return new ComponentHealth(key, status, observation.checkedAt(), observation.lastSuccessAt(),
                observation.errorCategory(), age);
    }

    public List<ComponentHealth> snapshots() {
        return components.stream().map(this::snapshot).toList();
    }

    public Map<String, ComponentHealth> snapshotMap() {
        Map<String, ComponentHealth> result = new LinkedHashMap<>();
        snapshots().forEach(value -> result.put(value.component(), value));
        return Map.copyOf(result);
    }

    private String requireKnown(String component) {
        String key = normalize(component);
        if (!components.contains(key)) {
            throw new IllegalArgumentException("Unknown health component");
        }
        return key;
    }

    private static String normalize(String component) {
        if (component == null || component.isBlank()) {
            throw new IllegalArgumentException("component is required");
        }
        return component.trim().toUpperCase(Locale.ROOT);
    }

    private record Observation(Instant checkedAt, Instant lastSuccessAt,
                               HealthErrorCategory errorCategory) {
    }
}
