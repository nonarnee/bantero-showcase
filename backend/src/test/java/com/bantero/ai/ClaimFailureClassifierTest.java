package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.ai.ClaimClassification.Kind;
import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.CannotCreateTransactionException;

/** RT-85: phase × SQLState·예외 클래스 분류표(F4 설계 §3). DB 없이 예외 객체로 시험한다. */
class ClaimFailureClassifierTest {

    private static final UUID JOB = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    private static ClaimClassification classify(ClaimPhase phase, UUID job, Throwable cause) {
        return ClaimFailureClassifier.classify(new ClaimFailure(phase, job, cause), false);
    }

    static Stream<Arguments> systemStates() {
        return Stream.of("08006", "53300", "57014", "40P01", "40001", "55P03", "25P02", "XX000", "0A000")
                .flatMap(state -> Stream.of(ClaimPhase.PICK, ClaimPhase.MAP, ClaimPhase.TRIGGER_READ, ClaimPhase.BUDGET_B, ClaimPhase.BUDGET_D,
                        ClaimPhase.JOB_UPDATE, ClaimPhase.COMMIT).map(phase -> Arguments.of(state, phase)));
    }

    @ParameterizedTest(name = "R-A: SQLState {0} 는 {1} 에서도 SYSTEM (phase 보다 우선)")
    @MethodSource("systemStates")
    void systemStatesWinOverEverything(String state, ClaimPhase phase) {
        UUID job = phase == ClaimPhase.PICK ? null : JOB;
        ClaimClassification c = classify(phase, job, new SQLException("r", state));
        assertThat(c.kind()).isEqualTo(Kind.SYSTEM);
        assertThat(c.feedsCircuit()).isTrue();
        assertThat(c.attributable()).as("시스템 오류는 jobId 가 있어도 작업에 귀속하지 않는다").isFalse();
        assertThat(c.sqlState()).isEqualTo(state);
    }

    @Test
    @DisplayName("SQLState 42(스키마·구문)는 SYSTEM 이면서 schemaFault(서킷 즉시 open 대상)")
    void state42IsSchemaFault() {
        ClaimClassification c = classify(ClaimPhase.MAP, JOB, new SQLException("r", "42703"));
        assertThat(c.kind()).isEqualTo(Kind.SYSTEM);
        assertThat(c.schemaFault()).isTrue();
        assertThat(classify(ClaimPhase.MAP, JOB, new SQLException("r", "08006")).schemaFault()).isFalse();
    }

    @Test
    @DisplayName("SQLState 가 없는 연결 오류(풀 타임아웃·트랜잭션 생성 실패·소켓)는 클래스로 SYSTEM — 작업별로 오분류하지 않는다")
    void connectionClassesWithoutSqlStateAreSystem() {
        for (Throwable t : new Throwable[] {new SQLTransientConnectionException("pool"), new SQLTimeoutException("t"),
                new DataAccessResourceFailureException("x"), new CannotCreateTransactionException("x"), new IOException("socket")}) {
            assertThat(classify(ClaimPhase.JOB_UPDATE, JOB, t).kind()).as(t.getClass().getSimpleName()).isEqualTo(Kind.SYSTEM);
            assertThat(classify(ClaimPhase.TRIGGER_READ, JOB, new RuntimeException(t)).kind()).as("래핑된 " + t.getClass().getSimpleName()).isEqualTo(Kind.SYSTEM);
        }
    }

    @Test
    @DisplayName("원인 체인 깊은 곳과 getNextException 체인의 SQLState 도 찾는다. 순환 체인에서도 끝난다")
    void walksCauseAndNextExceptionChainsSafely() {
        SQLException next = new SQLException("n", "40P01");
        SQLException first = new SQLException("f", "22001");
        first.setNextException(next);
        assertThat(classify(ClaimPhase.MAP, JOB, new RuntimeException(new RuntimeException(first))).kind()).isEqualTo(Kind.SYSTEM);

        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b); // 순환
        assertThat(classify(ClaimPhase.MAP, JOB, a).kind()).isEqualTo(Kind.JOB_SPECIFIC);
    }

    @Test
    @DisplayName("R-D: PICK 행으로 신원이 확실한 MAP·TRIGGER_READ·JOB_UPDATE 의 22/23/앱 예외는 JOB_SPECIFIC 이고 귀속된다")
    void jobSpecificWhenIdentified() {
        for (ClaimPhase phase : new ClaimPhase[] {ClaimPhase.MAP, ClaimPhase.TRIGGER_READ, ClaimPhase.JOB_UPDATE}) {
            for (Throwable t : new Throwable[] {new SQLException("r", "22001"), new SQLException("r", "23502"),
                    new DataIntegrityViolationException("x", new SQLException("r", "23505")), new NullPointerException()}) {
                ClaimClassification c = classify(phase, JOB, t);
                assertThat(c.kind()).as(phase + " " + t.getClass().getSimpleName()).isEqualTo(Kind.JOB_SPECIFIC);
                assertThat(c.attributable()).isTrue();
                assertThat(c.feedsCircuit()).isFalse();
            }
        }
    }

    @Test
    @DisplayName("jobId 가 없으면 같은 예외도 UNIDENTIFIED — 집계하지 않고 서킷 입력이다. PICK 은 jobId 가 있어도 식별 불가")
    void withoutJobIdIsUnidentified() {
        assertThat(classify(ClaimPhase.MAP, null, new SQLException("r", "22001")).kind()).isEqualTo(Kind.UNIDENTIFIED);
        assertThat(classify(ClaimPhase.PICK, null, new SQLException("r", "22001")).kind()).isEqualTo(Kind.UNIDENTIFIED);
        assertThat(classify(ClaimPhase.PICK, JOB, new NullPointerException()).kind()).isEqualTo(Kind.UNIDENTIFIED);
        assertThat(classify(ClaimPhase.PICK, null, new NullPointerException()).feedsCircuit()).isTrue();
    }

    @Test
    @DisplayName("R-B: 예산 단계의 불변식 위반·23514 는 BUDGET_INCONSISTENT(서킷 비입력). 그 밖의 예산 단계 예외는 UNIDENTIFIED")
    void budgetPhases() {
        for (ClaimPhase phase : new ClaimPhase[] {ClaimPhase.BUDGET_B, ClaimPhase.BUDGET_C, ClaimPhase.BUDGET_D}) {
            ClaimClassification inv = classify(phase, JOB, new ClaimInvariantException("0행"));
            assertThat(inv.kind()).isEqualTo(Kind.BUDGET_INCONSISTENT);
            assertThat(inv.feedsCircuit()).isFalse();
            assertThat(inv.attributable()).isFalse();
            assertThat(classify(phase, JOB, new SQLException("r", "23514")).kind()).isEqualTo(Kind.BUDGET_INCONSISTENT);
            assertThat(classify(phase, JOB, new SQLException("r", "22003")).kind()).isEqualTo(Kind.UNIDENTIFIED);
            assertThat(classify(phase, JOB, new NullPointerException()).kind()).isEqualTo(Kind.UNIDENTIFIED);
        }
        assertThat(classify(ClaimPhase.MAP, JOB, new SQLException("r", "23514")).kind()).as("작업 테이블의 23514 는 예산이 아니다").isEqualTo(Kind.JOB_SPECIFIC);
    }

    @Test
    @DisplayName("작업 UPDATE 0행·트리거 부재는 INVARIANT(ERROR, 서킷 비입력) — 정상 경합으로 숨기지 않는다")
    void invariantViolations() {
        for (ClaimPhase phase : new ClaimPhase[] {ClaimPhase.JOB_UPDATE, ClaimPhase.TRIGGER_READ}) {
            ClaimClassification c = classify(phase, JOB, new ClaimInvariantException("0행"));
            assertThat(c.kind()).isEqualTo(Kind.INVARIANT);
            assertThat(c.feedsCircuit()).isFalse();
        }
    }

    @Test
    @DisplayName("R-C: COMMIT 단계는 결과 불명(서킷 입력, 비귀속). 단 시스템 SQLState 면 SYSTEM")
    void commitPhase() {
        ClaimClassification c = classify(ClaimPhase.COMMIT, JOB, new RuntimeException());
        assertThat(c.kind()).isEqualTo(Kind.COMMIT_UNKNOWN);
        assertThat(c.feedsCircuit()).isTrue();
        assertThat(c.attributable()).isFalse();
    }

    @Test
    @DisplayName("인터럽트(원인 체인 또는 스레드 플래그)는 INTERRUPTED 로 서킷 입력이 아니다")
    void interrupted() {
        ClaimClassification viaCause = classify(ClaimPhase.PICK, null, new RuntimeException(new InterruptedException()));
        assertThat(viaCause.kind()).isEqualTo(Kind.INTERRUPTED);
        assertThat(viaCause.feedsCircuit()).isFalse();
        assertThat(ClaimFailureClassifier.classify(new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006")), true).kind())
                .isEqualTo(Kind.INTERRUPTED);
    }

    @Test
    @DisplayName("jobId 는 ClaimFailure 의 값만 쓴다 — 예외 메시지에 다른 UUID 가 있어도 따르지 않는다")
    void jobIdNeverComesFromMessages() {
        UUID decoy = UUID.randomUUID();
        ClaimClassification c = classify(ClaimPhase.MAP, JOB, new IllegalStateException("작업의 트리거 댓글이 없어요: jobId=" + decoy));
        assertThat(c.jobId()).isEqualTo(JOB).isNotEqualTo(decoy);
        assertThat(classify(ClaimPhase.MAP, null, new IllegalStateException("jobId=" + decoy)).jobId()).isNull();
    }

    @Test
    @DisplayName("분류 결과는 형식이 어긋난 SQLState·클래스 이름을 '?'/null 로 걸러낸다")
    void classificationSanitizes() {
        ClaimClassification c = new ClaimClassification(Kind.SYSTEM, ClaimPhase.PICK, null, "bad state with body", "evil\nname=본문", "ok.Name$1", false);
        assertThat(c.sqlState()).isNull();
        assertThat(c.exceptionClass()).isEqualTo("?");
        assertThat(c.rootClass()).isEqualTo("ok.Name$1");
    }
}
