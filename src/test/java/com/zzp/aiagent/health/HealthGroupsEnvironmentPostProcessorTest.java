package com.zzp.aiagent.health;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

class HealthGroupsEnvironmentPostProcessorTest {
    @Test
    void livenessIsLocalAndReadinessContainsOnlyRequiredDependencies() {
        var environment = new MockEnvironment();
        new HealthGroupsEnvironmentPostProcessor().postProcessEnvironment(environment, null);

        assertThat(environment.getProperty("management.endpoint.health.group.liveness.include"))
                .isEqualTo("livenessState");
        assertThat(environment.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,db,redis,core");
        assertThat(environment.getProperty("management.endpoint.health.group.liveness.include"))
                .doesNotContain("db", "redis", "core", "zhipu", "tokenHub", "pexels");
    }

    @Test
    void processorIsRegisteredForSpringBootStartup() throws Exception {
        assertThat(new ClassPathResource("META-INF/spring.factories").getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("org.springframework.boot.env.EnvironmentPostProcessor")
                .contains(HealthGroupsEnvironmentPostProcessor.class.getName());
    }
}
