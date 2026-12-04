package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ModelIdsTest {

    @Test
    @DisplayName("stub- 접두어 규약: stub- 로 시작하면 STUB, 그 밖(null, 빈 값, 대소문자·중간 포함, 실제 모델 id)은 아니다")
    void prefixConvention() {
        assertThat(ModelIds.STUB_PREFIX).isEqualTo("stub-");
        assertThat(ModelIds.isStub("stub-v1")).isTrue();
        assertThat(ModelIds.isStub("stub-")).isTrue();
        for (String other : new String[] {null, "", "stub", "Stub-v1", "my-stub-v1", "claude-sonnet-5-5"}) {
            assertThat(ModelIds.isStub(other)).as(String.valueOf(other)).isFalse();
        }
    }

    @Test
    @DisplayName("공개 실패 코드: BUDGET_LIMIT 만 그대로, 나머지 내부 코드(미매핑 포함)는 GENERATION_FAILED")
    void publicFailureCodes() {
        assertThat(AiReplyView.publicFailureCode("BUDGET_LIMIT")).isEqualTo("BUDGET_LIMIT");
        for (String internal : new String[] {"TRANSIENT_ERROR", "PERMANENT_ERROR", "ATTEMPTS_EXHAUSTED", "LEASE_EXPIRED", "CLAIM_FAILED", "INVALID_OUTPUT", "UNEXPECTED"}) {
            assertThat(AiReplyView.publicFailureCode(internal)).as(internal).isEqualTo("GENERATION_FAILED");
        }
    }
}
