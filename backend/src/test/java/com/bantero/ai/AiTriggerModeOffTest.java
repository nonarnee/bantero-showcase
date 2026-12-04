package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** mode=off(기본)에서는 나사 댓글에 답해도 aiReply=null 이고 작업·예약이 없다(CEO 확정 2026-10-31). */
@TestPropertySource(properties = {"bantero.ai.mode=off", "bantero.ai.worker.enabled=false"})
class AiTriggerModeOffTest extends AiApiTestBase {

    @Test
    @DisplayName("mode=off: 트리거 조건을 모두 만족해도 aiReply=null 이고 ai_reply_jobs·ai_daily_budgets 에 행이 없다")
    void offCreatesNothing() throws Exception {
        var res = sendExpecting(201, UUID.randomUUID(), "off 모드", nasaRoot);
        assertThat(res.has("aiReply")).isTrue();
        assertThat(res.get("aiReply").isNull()).isTrue();
        assertThat(count("select count(*) from ai_reply_jobs")).isZero();
        assertThat(count("select count(*) from ai_daily_budgets")).isZero();
    }
}
