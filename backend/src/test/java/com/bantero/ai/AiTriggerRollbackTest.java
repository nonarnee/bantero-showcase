package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

/** 댓글 등록·예산 예약·작업 생성은 한 트랜잭션이다(CEO 2026-10-31). 예약 성공 뒤 작업 INSERT 가 실패하면 모두 롤백되고 멱등 키도 소비되지 않는다. */
class AiTriggerRollbackTest extends AiApiTestBase {

    @MockitoSpyBean AiReplyJobRepository jobs;

    @Test
    @DisplayName("예약 성공 후 작업 INSERT 가 실패하면 500 이고 댓글·예산 예약·멱등 키가 모두 롤백되며, 같은 키로 재시도하면 정상 생성된다")
    void jobInsertFailureRollsEverythingBack() throws Exception {
        long commentsBefore = count("select count(*) from comments");
        doThrow(new DataAccessResourceFailureException("주입된 실패")).when(jobs).insertQueued(any(), any(), any(), any(), any());

        UUID key = UUID.randomUUID();
        send(key, "롤백", nasaRoot).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isInternalServerError());

        assertThat(count("select count(*) from comments")).isEqualTo(commentsBefore);
        assertThat(count("select count(*) from ai_daily_budgets")).as("예약이 롤백되어 예산 행도 없다").isZero();
        assertThat(count("select count(*) from ai_reply_jobs")).isZero();
        assertThat(count("select count(*) from idempotency_requests")).as("키가 소비되지 않았다").isZero();

        reset(jobs);
        JsonNode retry = sendExpecting(201, key, "롤백", nasaRoot);
        assertThat(retry.get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(1);
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(1);
    }
}
