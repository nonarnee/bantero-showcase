package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.MutableClock;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * RT-41(한도 경계), limit_calls 스냅샷(CEO 2026-10-31), 한도 도달 시 댓글만 저장, 자정 경계(작업 시각과 예산 날짜가 같은 Clock 순간에서 나온다).
 * 한도는 3 으로 낮춰 경계를 직접 본다.
 */
@TestPropertySource(properties = "bantero.ai.daily-limit=3")
@Import(AiBudgetLimitTest.ClockConfig.class)
class AiBudgetLimitTest extends AiApiTestBase {

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.parse("2026-11-01T12:00:00Z"));
        }
    }

    @Autowired MutableClock clock;

    private String statusOf(JsonNode res) {
        return res.get("aiReply").get("status").asText();
    }

    @Test
    @DisplayName("RT-41: 한도 L=3 — 1~3번째는 QUEUED, 4번째는 NOT_SCHEDULED/BUDGET_LIMIT 이고 댓글은 저장되며 작업은 3개, reserved=3 이다")
    void boundaryAtLimit() throws Exception {
        clock.set(Instant.parse("2026-11-01T12:00:00Z"));
        for (int i = 1; i <= 3; i++) {
            assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "한도-" + i, nasaRoot))).isEqualTo("QUEUED");
        }
        long commentsBefore = count("select count(*) from comments");
        JsonNode over = sendExpecting(201, UUID.randomUUID(), "한도-4", nasaRoot);
        assertThat(statusOf(over)).isEqualTo("NOT_SCHEDULED");
        assertThat(over.get("aiReply").get("jobId").isNull()).isTrue();
        assertThat(over.get("aiReply").get("reason").asText()).isEqualTo("BUDGET_LIMIT");
        assertThat(count("select count(*) from comments")).as("댓글은 정상 저장").isEqualTo(commentsBefore + 1);
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(3);
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(3);
    }

    @Test
    @DisplayName("RT-41: L-1 상태(reserved+consumed = L-1)에서 한 번 더 예약되고, L 상태에서는 거절된다(소비분도 한도에 포함)")
    void consumedCountsTowardLimit() throws Exception {
        clock.set(Instant.parse("2026-11-01T12:00:00Z"));
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values ('2026-11-01', 0, 2, 3)").update();
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "L-1", nasaRoot))).isEqualTo("QUEUED");
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "L", nasaRoot))).isEqualTo("NOT_SCHEDULED");
        assertThat(count("select reserved_calls + consumed_calls from ai_daily_budgets")).isEqualTo(3);
    }

    @Test
    @DisplayName("limit_calls 스냅샷: 이미 만들어진 행의 limit_calls(2)가 설정값(3)보다 우선한다. 행이 없을 때만 설정값이 고정된다")
    void existingRowSnapshotWinsOverConfig() throws Exception {
        clock.set(Instant.parse("2026-11-01T12:00:00Z"));
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values ('2026-11-01', 0, 0, 2)").update();
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "s1", nasaRoot))).isEqualTo("QUEUED");
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "s2", nasaRoot))).isEqualTo("QUEUED");
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "s3", nasaRoot))).isEqualTo("NOT_SCHEDULED");

        clock.set(Instant.parse("2026-11-02T12:00:00Z"));
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "다음날", nasaRoot))).isEqualTo("QUEUED");
        assertThat(jdbc.sql("select limit_calls from ai_daily_budgets where budget_date_utc = '2026-11-02'").query(Integer.class).single())
                .as("새 행은 생성 시점의 설정값 3 으로 고정").isEqualTo(3);
    }

    @Test
    @DisplayName("자정 경계: 23:59:59.999999Z 는 11-01 행, 00:00:00Z 는 11-02 행에 예약되고 각 작업의 예약 날짜는 자기 next_attempt_at(UTC)의 날짜와 같다")
    void midnightBoundary() throws Exception {
        clock.set(Instant.parse("2026-11-01T23:59:59.999999Z"));
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "자정 전", nasaRoot))).isEqualTo("QUEUED");
        clock.set(Instant.parse("2026-11-02T00:00:00Z"));
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "자정 후", nasaRoot))).isEqualTo("QUEUED");

        var budgets = jdbc.sql("select budget_date_utc::text d, reserved_calls r from ai_daily_budgets order by 1").query().listOfRows();
        assertThat(budgets).extracting(m -> m.get("d") + ":" + m.get("r")).containsExactly("2026-11-01:1", "2026-11-02:1");
        long mismatched = count("select count(*) from ai_reply_jobs where reserved_budget_date <> (next_attempt_at at time zone 'UTC')::date");
        assertThat(mismatched).as("예약 날짜와 작업 시각은 같은 Clock 순간에서 계산된다").isZero();
        assertThat(jdbc.sql("select next_attempt_at from ai_reply_jobs order by next_attempt_at").query(java.time.OffsetDateTime.class).list())
                .extracting(t -> t.toInstant()).containsExactly(Instant.parse("2026-11-01T23:59:59.999999Z"), Instant.parse("2026-11-02T00:00:00Z"));
    }

    @Test
    @DisplayName("Clock 은 작업 시각에만 쓰이고 댓글 created_at(DB 시계)과의 절대 순서에 의존하지 않는다: 시계가 과거여도 등록이 성공한다")
    void clockInPastDoesNotAffectCommentOrdering() throws Exception {
        clock.set(Instant.parse("2001-01-01T00:00:00Z"));
        assertThat(statusOf(sendExpecting(201, UUID.randomUUID(), "과거 시계", nasaRoot))).isEqualTo("QUEUED");
        assertThat(count("select count(*) from ai_daily_budgets where budget_date_utc = '2001-01-01'")).isEqualTo(1);
    }
}
