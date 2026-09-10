package com.zzp.aiagent.usage.admission;

public record AdmissionLease(
        AdmissionDecision decision,
        String leaseId,
        long expiresAtMillis,
        long retryAtMillis,
        String userLeaseKey,
        String providerLeaseKey,
        String leaseMember
) {
    public boolean allowed() {
        return decision == AdmissionDecision.ALLOWED || decision == AdmissionDecision.BYPASSED;
    }
}
