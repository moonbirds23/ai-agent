package com.zzp.aiagent.health;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PassiveDependencyHealthRegistryTest {
    @Test
    void recordsSuccessFailureAndExpiresWithoutCallingDependency() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-10T00:00:00Z"));
        var registry = new PassiveDependencyHealthRegistry(List.of("CORE", "ZHIPU"),
                Duration.ofSeconds(30), clock);

        assertThat(registry.snapshot("CORE").status()).isEqualTo(ComponentStatus.UNKNOWN);
        registry.success("CORE");
        assertThat(registry.snapshot("CORE")).satisfies(value -> {
            assertThat(value.status()).isEqualTo(ComponentStatus.UP);
            assertThat(value.lastSuccessAt()).isEqualTo(clock.instant());
            assertThat(value.errorCategory()).isNull();
        });

        clock.advance(Duration.ofSeconds(5));
        registry.failure("CORE", HealthErrorCategory.TIMEOUT);
        assertThat(registry.snapshot("CORE")).satisfies(value -> {
            assertThat(value.status()).isEqualTo(ComponentStatus.DEGRADED);
            assertThat(value.lastSuccessAt()).isEqualTo(Instant.parse("2026-09-10T00:00:00Z"));
            assertThat(value.errorCategory()).isEqualTo(HealthErrorCategory.TIMEOUT);
        });

        clock.advance(Duration.ofSeconds(31));
        assertThat(registry.snapshot("CORE")).satisfies(value -> {
            assertThat(value.status()).isEqualTo(ComponentStatus.UNKNOWN);
            assertThat(value.errorCategory()).isEqualTo(HealthErrorCategory.STALE);
            assertThat(value.cacheAge()).isEqualTo(31_000);
        });
    }

    @Test
    void criticalDependencyFailsReadinessButOptionalDependencyOnlyDegrades() {
        var registry = new PassiveDependencyHealthRegistry(List.of("CORE", "ZHIPU"),
                Duration.ofMinutes(1), Clock.systemUTC());
        registry.failure("CORE", HealthErrorCategory.CONNECTION);
        registry.failure("ZHIPU", HealthErrorCategory.UPSTREAM);

        assertThat(new PassiveDependencyHealthIndicator("CORE", true, registry).health().getStatus())
                .isEqualTo(Status.DOWN);
        assertThat(new PassiveDependencyHealthIndicator("ZHIPU", false, registry).health().getStatus().getCode())
                .isEqualTo("DEGRADED");
    }

    @Test
    void healthDetailsExposeOnlyFrozenSanitizedFields() {
        var registry = new PassiveDependencyHealthRegistry(List.of("ZHIPU"),
                Duration.ofMinutes(1), Clock.systemUTC());
        registry.failure("ZHIPU", HealthErrorCategory.AUTHENTICATION);

        assertThat(new PassiveDependencyHealthIndicator("ZHIPU", false, registry).health().getDetails())
                .containsOnlyKeys("component", "status", "checkedAt", "lastSuccessAt",
                        "errorCategory", "cacheAge");
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private MutableClock(Instant instant) { this.instant = instant; }
        void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
