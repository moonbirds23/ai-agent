package com.zzp.aiagent.health;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AdminSystemHealthFacadeTest {
    @Test
    void aggregatesWithoutAddingProviderDetails() {
        var registry = new PassiveDependencyHealthRegistry(List.of("CORE", "ZHIPU"),
                Duration.ofMinutes(1), Clock.systemUTC());
        registry.success("CORE");
        registry.failure("ZHIPU", HealthErrorCategory.RATE_LIMIT);

        var facade = new AdminSystemHealthFacade(registry);
        assertThat(facade.aggregateStatus()).isEqualTo(ComponentStatus.DEGRADED);
        assertThat(facade.components()).extracting(ComponentHealth::component)
                .contains("CORE", "ZHIPU");
    }
}
