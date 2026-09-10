package com.zzp.aiagent.health;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;

import java.util.LinkedHashMap;
import java.util.Map;

public class PassiveDependencyHealthIndicator implements HealthIndicator {
    private static final Status DEGRADED = new Status("DEGRADED");
    private final String component;
    private final boolean readinessCritical;
    private final PassiveDependencyHealthRegistry registry;

    public PassiveDependencyHealthIndicator(String component, boolean readinessCritical,
                                            PassiveDependencyHealthRegistry registry) {
        this.component = component;
        this.readinessCritical = readinessCritical;
        this.registry = registry;
    }

    @Override
    public Health health() {
        ComponentHealth value = registry.snapshot(component);
        Status actuatorStatus = switch (value.status()) {
            case UP -> Status.UP;
            case DOWN -> Status.DOWN;
            case DEGRADED -> readinessCritical ? Status.DOWN : DEGRADED;
            case UNKNOWN -> readinessCritical ? Status.DOWN : Status.UNKNOWN;
        };
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("component", value.component());
        details.put("status", value.status().name());
        details.put("checkedAt", value.checkedAt());
        details.put("lastSuccessAt", value.lastSuccessAt());
        details.put("errorCategory", value.errorCategory());
        details.put("cacheAge", value.cacheAge());
        return Health.status(actuatorStatus).withDetails(details).build();
    }
}
