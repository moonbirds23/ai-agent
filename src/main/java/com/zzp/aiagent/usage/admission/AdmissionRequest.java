package com.zzp.aiagent.usage.admission;

import com.zzp.aiagent.usage.UsageAction;

public record AdmissionRequest(
        long userId,
        UsageAction action,
        String provider,
        String model,
        String leaseId,
        boolean paidRequest
) {
}
