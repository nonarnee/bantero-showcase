package com.bantero.stage3;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertAccepted;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.bantero.support.Stage3CandidateDatabaseTest;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;

/**
 * F4 후보 스키마 보강(CEO 승인 2026-10-31)의 DB 제약 시험: `claim_failure_count`(RT-83 중 스키마 부분)와 `failure_code` 형식 CHECK(RT-71 중 후보 부분).
 * 대상은 운영 마이그레이션 V2 다. 서비스를 우회한 직접 INSERT 로 확인하며, 선택 CHECK(`CLAIM_FAILED` → count ≥ 1)는 CEO 가 채택했다.
 */
class F4CandidateColumnsTest extends Stage3CandidateDatabaseTest {

    private UUID root;

    @BeforeEach
    void seed() {
        db.baseline();
        root = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "나사 댓글", "ACTIVE", OffsetDateTime.now().minusMinutes(5), null, null);
    }

    private UUID freshTrigger() {
        return db.comment(UUID.randomUUID(), POST_1, HUMAN, root, root, "사람 답글", "ACTIVE", OffsetDateTime.now().minusMinutes(1), null, null);
    }

    private UUID insertFailed(String failureCode, int claimFailures) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, failure_code, claim_failure_count, created_at, updated_at)
                values (:id, :agent, :trigger, 'FAILED', 0, now(), :code, :count, now(), now())
                """).param("id", id).param("agent", AI).param("trigger", freshTrigger()).param("code", failureCode).param("count", claimFailures).update();
        return id;
    }

    private UUID insertQueuedWithoutCounter() {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :trigger, 'QUEUED', 0, now(), current_date, now(), now())
                """).param("id", id).param("agent", AI).param("trigger", freshTrigger()).update();
        return id;
    }

    private static PSQLException pg(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof PSQLException e) {
                return e;
            }
        }
        throw new AssertionError("PostgreSQL 예외가 원인에 없다: " + t);
    }

    @Test
    @DisplayName("claim_failure_count: 컬럼을 생략하면 기본 0 이고, 0 이상은 통과하며(상한은 DDL 에 없음), 음수는 ck_ai_reply_jobs_claim_failures 가 거절한다")
    void claimFailureCountDefaultAndCheck() {
        UUID job = insertQueuedWithoutCounter();
        assertThat(jdbc.sql("select claim_failure_count from ai_reply_jobs where id = :id").param("id", job).query(Integer.class).single()).isZero();
        assertAccepted(() -> insertFailed("CLAIM_FAILED", 3));
        assertAccepted(() -> insertFailed("CLAIM_FAILED", 99)); // 상한은 설정값이지 DDL 이 아니다
        assertViolation(CHECK_VIOLATION, "ck_ai_reply_jobs_claim_failures", () -> insertFailed("ATTEMPTS_EXHAUSTED", -1));
    }

    @Test
    @DisplayName("claim_failure_count 는 NOT NULL 이다(NULL 은 23502)")
    void claimFailureCountNotNull() {
        Throwable thrown = catchThrowable(() -> jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, claim_failure_count, created_at, updated_at)
                values (:id, :agent, :trigger, 'QUEUED', 0, now(), current_date, null, now(), now())
                """).param("id", UUID.randomUUID()).param("agent", AI).param("trigger", freshTrigger()).update());
        assertThat(thrown).isNotNull();
        assertThat(pg(thrown).getSQLState()).isEqualTo("23502");
    }

    @Test
    @DisplayName("failure_code 형식 CHECK: 승인된 코드와 새 UPPER_SNAKE_CASE 코드는 통과한다(열거 CHECK 없음)")
    void formatAcceptsUpperSnakeCase() {
        List<String> accepted = List.of("TRANSIENT_ERROR", "PERMANENT_ERROR", "ATTEMPTS_EXHAUSTED", "LEASE_EXPIRED", "BUDGET_LIMIT", "INVALID_OUTPUT",
                "UNEXPECTED", "BUDGET_INCONSISTENT", "CLAIM_FAILED", "SOME_FUTURE_CODE_2", "A", "X".repeat(40));
        for (String code : accepted) {
            // CLAIM_FAILED 는 선택 CHECK 때문에 count >= 1 이어야 한다.
            assertAccepted(() -> insertFailed(code, "CLAIM_FAILED".equals(code) ? 1 : 0));
        }
    }

    @Test
    @DisplayName("failure_code 형식 CHECK: 소문자·혼합·숫자 시작·공백·하이픈·빈 문자열·한글은 ck_ai_reply_jobs_failure_code_format 이 거절한다")
    void formatRejectsOthers() {
        for (String code : List.of("attempts_exhausted", "Claim_Failed", "1ABC", "CLAIM FAILED", "CLAIM-FAILED", "", "_LEADING", "실패코드")) {
            assertViolation(CHECK_VIOLATION, "ck_ai_reply_jobs_failure_code_format", () -> insertFailed(code, 0));
        }
    }

    @Test
    @DisplayName("failure_code 는 41자부터 거절된다(컬럼 길이 varchar(40), 22001). 형식 CHECK 의 40자 조건과 일치한다")
    void rejectsOver40Characters() {
        Throwable thrown = catchThrowable(() -> insertFailed("X".repeat(41), 0));
        assertThat(thrown).isNotNull();
        assertThat(pg(thrown).getSQLState()).as("value too long for type character varying(40)").isEqualTo("22001");
    }

    @Test
    @DisplayName("선택 CHECK(CEO 채택 2026-10-31): CLAIM_FAILED 는 count 0 이면 거절되고 1 이상이면 통과한다. 다른 실패 코드는 count 0 도 통과한다")
    void claimFailedRequiresPositiveCount() {
        assertViolation(CHECK_VIOLATION, "ck_ai_reply_jobs_claim_failed_count", () -> insertFailed("CLAIM_FAILED", 0));
        assertAccepted(() -> insertFailed("CLAIM_FAILED", 1));
        assertAccepted(() -> insertFailed("CLAIM_FAILED", 3));
        assertAccepted(() -> insertFailed("ATTEMPTS_EXHAUSTED", 0));
    }

    @Test
    @DisplayName("선택 CHECK: 종결 후 값을 유지하는 UPDATE 는 통과하고, 카운터를 0 으로 되돌리는 UPDATE 는 거절된다")
    void terminalCounterCannotBeResetToZero() {
        UUID id = insertFailed("CLAIM_FAILED", 3);
        assertAccepted(() -> jdbc.sql("update ai_reply_jobs set updated_at = now() where id = :id").param("id", id).update());
        assertViolation(CHECK_VIOLATION, "ck_ai_reply_jobs_claim_failed_count",
                () -> jdbc.sql("update ai_reply_jobs set claim_failure_count = 0 where id = :id").param("id", id).update());
    }
}
