package com.zzp.aiagent.usage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UsagePropertiesTest {
    @Test void missingBudgetAndQuotaAreFailClosedDefaults() {
        UsageProperties properties = new UsageProperties();
        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.isAllowlistOnly()).isTrue();
        assertThat(properties.getAllowedUserIds()).isEmpty();
        assertThat(properties.getDailyPlatformBudgetMicros()).isZero();
        assertThat(properties.policy(UsageAction.TEXT_CHAT).getDailyQuota()).isZero();
    }
}
