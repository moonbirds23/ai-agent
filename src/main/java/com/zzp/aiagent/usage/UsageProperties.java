package com.zzp.aiagent.usage;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@ConfigurationProperties("app.usage")
public class UsageProperties {
    private boolean enabled = true;
    private boolean allowlistOnly = true;
    private Set<Long> allowedUserIds = new HashSet<>();
    private Duration reservationTtl = Duration.ofMinutes(15);
    private long dailyPlatformBudgetMicros;
    private long budgetAlertMicros;
    private Map<UsageAction, Policy> actions = new EnumMap<>(UsageAction.class);

    public Policy policy(UsageAction action) { return actions.getOrDefault(action, new Policy()); }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public boolean isAllowlistOnly() { return allowlistOnly; }
    public void setAllowlistOnly(boolean allowlistOnly) { this.allowlistOnly = allowlistOnly; }
    public Set<Long> getAllowedUserIds() { return allowedUserIds; }
    public void setAllowedUserIds(Set<Long> allowedUserIds) { this.allowedUserIds = allowedUserIds == null ? new HashSet<>() : allowedUserIds; }
    public Duration getReservationTtl() { return reservationTtl; }
    public void setReservationTtl(Duration reservationTtl) { this.reservationTtl = reservationTtl; }
    public long getDailyPlatformBudgetMicros() { return dailyPlatformBudgetMicros; }
    public void setDailyPlatformBudgetMicros(long value) { this.dailyPlatformBudgetMicros = value; }
    public long getBudgetAlertMicros() { return budgetAlertMicros; }
    public void setBudgetAlertMicros(long value) { this.budgetAlertMicros = value; }
    public Map<UsageAction, Policy> getActions() { return actions; }
    public void setActions(Map<UsageAction, Policy> actions) {
        EnumMap<UsageAction, Policy> copy = new EnumMap<>(UsageAction.class);
        if (actions != null) copy.putAll(actions);
        this.actions = copy;
    }

    public static class Policy {
        private long dailyQuota;
        private long reservedUnits = 1;
        private long reservedCostMicros;
        private String provider = "zhipu";
        private String model = "unknown";
        public long getDailyQuota() { return dailyQuota; }
        public void setDailyQuota(long value) { dailyQuota = value; }
        public long getReservedUnits() { return reservedUnits; }
        public void setReservedUnits(long value) { reservedUnits = value; }
        public long getReservedCostMicros() { return reservedCostMicros; }
        public void setReservedCostMicros(long value) { reservedCostMicros = value; }
        public String getProvider() { return provider; }
        public void setProvider(String value) { provider = value; }
        public String getModel() { return model; }
        public void setModel(String value) { model = value; }
    }
}
