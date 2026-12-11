package com.zzp.aiagent.exception;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StageGErrorCodeContractTest {

    @Test
    void moderationCodesMatchCoreContract() {
        assertThat(ErrorCode.CONTENT_BLOCKED.getCode()).isEqualTo(40200);
        assertThat(ErrorCode.CONTENT_REVIEW_REQUIRED.getCode()).isEqualTo(40201);
        assertThat(ErrorCode.SAFETY_SERVICE_UNAVAILABLE.getCode()).isEqualTo(50210);
    }

    @Test
    void imageProviderCodesUseFrozenRange() {
        assertThat(ErrorCode.IMAGE_PROVIDER_REJECTED.getCode()).isEqualTo(50020);
        assertThat(ErrorCode.IMAGE_PROVIDER_AUTH_FAILED.getCode()).isEqualTo(50021);
        assertThat(ErrorCode.IMAGE_PROVIDER_RATE_LIMITED.getCode()).isEqualTo(50022);
        assertThat(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN.getCode()).isEqualTo(50023);
        assertThat(ErrorCode.IMAGE_PROVIDER_FAILED.getCode()).isEqualTo(50024);
    }
}
