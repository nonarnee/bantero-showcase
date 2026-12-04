package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** mode=off 이면 워커는 작업을 건드리지 않는다(기본값 off 의 의미: 운영 동작이 바뀌지 않는다). */
@TestPropertySource(properties = {"bantero.ai.mode=off", "bantero.ai.worker.enabled=false"})
class AiWorkerDisabledTest extends AiApiTestBase {

    @Autowired AiReplyWorker worker;

    @Test
    @DisplayName("mode=off: runOnce 는 DISABLED 이고 QUEUED 작업을 claim 하지 않는다")
    void disabledDoesNothing() {
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, created_at, updated_at)
                values (gen_random_uuid(), :agent, :t, 'QUEUED', 1, now() - interval '1 minute', now(), now())
                """).param("agent", com.bantero.support.DbFixtures.AI).param("t", nasaRoot).update();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.DISABLED);
        assertThat(count("select count(*) from ai_reply_jobs where status = 'QUEUED' and attempt_count = 1")).isEqualTo(1);
        assertThat(count("select count(*) from ai_daily_budgets")).isZero();
    }
}
