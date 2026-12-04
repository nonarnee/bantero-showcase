package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bantero.support.MutableClock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** RT-97: claim 실패 로그에는 phase·SQLState·예외 클래스명·jobId 만 있고 예외 메시지·Detail·스택은 없다. */
class ClaimFailureLoggingTest {

    private static final String SENTINEL = "SENTINEL_본문_바인딩값_Detail";
    private static final Instant T0 = Instant.parse("2026-11-09T12:00:00Z");

    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final MutableClock clock = new MutableClock(T0);

    @BeforeEach
    void attach() {
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void detach() {
        root.detachAppender(appender);
    }

    /** 메시지·toString·nextException·cause·suppressed 모든 경로에 센티널을 심은 예외. */
    private static SQLException sentinelException(String state) {
        SQLException e = new SQLException(SENTINEL + " message", state, new IllegalStateException(SENTINEL + " cause") {
            @Override
            public String toString() {
                return SENTINEL + " toString";
            }
        }) {
            @Override
            public String getLocalizedMessage() {
                return SENTINEL + " localized";
            }
        };
        e.setNextException(new SQLException(SENTINEL + " detail", "22001"));
        e.addSuppressed(new RuntimeException(SENTINEL + " suppressed"));
        return e;
    }

    private List<ILoggingEvent> events() {
        return appender.list.stream().filter(e -> e.getLoggerName().startsWith("com.bantero.ai")).toList();
    }

    @Test
    @DisplayName("모든 분류·서킷·확산·탐침 로그에 센티널이 없고 예외 객체(스택)가 붙지 않는다. 허용 항목(phase·SQLState·클래스명·jobId)은 있다")
    void noSensitiveContentInAnyLog() {
        ClaimFailureGuard g = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { throw new IllegalStateException(SENTINEL + " probe"); }, () -> 0.0);
        UUID job = UUID.randomUUID();
        for (ClaimPhase phase : ClaimPhase.values()) {
            g.onClaimFailure(new ClaimFailure(phase, phase == ClaimPhase.PICK ? null : job, sentinelException("22001")));
            g.onClaimFailure(new ClaimFailure(phase, phase == ClaimPhase.PICK ? null : job, sentinelException("08006")));
            g.onClaimFailure(new ClaimFailure(phase, phase == ClaimPhase.PICK ? null : job, new ClaimInvariantException(SENTINEL)));
        }
        for (int i = 0; i < 3; i++) { // 확산 승격 경로
            g.onClaimFailure(new ClaimFailure(ClaimPhase.MAP, UUID.randomUUID(), sentinelException("23502")));
        }
        clock.set(T0.plusSeconds(60));
        g.beforeClaim(); // 탐침 실패 경로

        assertThat(events()).isNotEmpty();
        for (ILoggingEvent e : events()) {
            assertThat(e.getFormattedMessage()).as(e.getFormattedMessage()).doesNotContain("SENTINEL");
            assertThat(e.getThrowableProxy()).as("예외 객체를 로그에 붙이지 않는다(스택·메시지 출력 방지)").isNull();
            for (Object arg : e.getArgumentArray() == null ? new Object[0] : e.getArgumentArray()) {
                assertThat(arg instanceof Throwable).as("로그 인자에 Throwable 금지").isFalse();
            }
        }
        String all = String.join("\n", events().stream().map(ILoggingEvent::getFormattedMessage).toList());
        assertThat(all).contains("phase=PICK", "sqlState=08006", "exception=com.bantero.ai.ClaimFailureLoggingTest$2", "jobId=" + job, "kind=BUDGET_INCONSISTENT");
        assertThat(all).contains("서킷 open", "확산 검출", "half-open 연결 점검 실패");
    }

    @Test
    @DisplayName("같은 작업의 같은 실패가 폴링마다 반복돼도 샘플링 주기당 한 줄만 남고, 다음 줄에 억제 횟수가 붙는다")
    void repeatedPoisonIsSampled() {
        ClaimFailureGuard g = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { }, () -> 0.0);
        UUID job = UUID.randomUUID();
        for (int i = 0; i < 10; i++) {
            g.onClaimFailure(new ClaimFailure(ClaimPhase.MAP, job, new SQLException("r", "22001")));
        }
        assertThat(events().stream().filter(e -> e.getFormattedMessage().startsWith("claim 실패")).toList()).hasSize(1);
        clock.set(T0.plusSeconds(61));
        g.onClaimFailure(new ClaimFailure(ClaimPhase.MAP, job, new SQLException("r", "22001")));
        List<ILoggingEvent> lines = events().stream().filter(e -> e.getFormattedMessage().startsWith("claim 실패")).toList();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(1).getFormattedMessage()).endsWith("suppressed=9");
    }

    @Test
    @DisplayName("서킷이 같은 작업에서 3번 열리면 suspect poison ERROR (자동 종결 없음)")
    void suspectPoisonAlarm() {
        ClaimFailureGuard g = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { }, () -> 0.0);
        UUID job = UUID.randomUUID();
        for (int round = 0; round < 3; round++) {
            clock.set(T0.plusSeconds(round * 2000L));
            for (int i = 0; i < 5; i++) {
                g.onClaimFailure(new ClaimFailure(ClaimPhase.BUDGET_D, job, new SQLException("r", "08006")));
            }
            g.breaker().reset(); // 닫힌 뒤 다시 열리는 주기를 만든다
        }
        assertThat(events().stream().map(ILoggingEvent::getFormattedMessage)).anyMatch(m -> m.startsWith("suspect poison") && m.contains(job.toString()));
    }

    @Test
    @DisplayName("서킷 open 간격이 15분 상한에 닿으면 ERROR 알람")
    void maxIntervalAlarm() {
        ClaimFailureGuard g = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { throw new IllegalStateException("down"); }, () -> 0.0);
        for (int i = 0; i < 5; i++) {
            g.onClaimFailure(new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006")));
        }
        long t = 0;
        for (int i = 0; i < 8; i++) {
            t += 1000; // 간격보다 충분히 뒤
            clock.set(T0.plusSeconds(t));
            g.beforeClaim();
        }
        assertThat(events().stream().map(ILoggingEvent::getFormattedMessage)).anyMatch(m -> m.contains("상한에 도달"));
    }

    @Test
    @DisplayName("기록 서비스 로그(성공·정상 경합·이상·기록 실패·건너뜀)에도 센티널이 없고 예외 객체가 붙지 않는다. 기록 실패는 예외 클래스와 SQLState 만 남긴다")
    void recorderLogsAreSafe() {
        com.bantero.ai.AiWorkerRepository repo = org.mockito.Mockito.mock(com.bantero.ai.AiWorkerRepository.class);
        org.springframework.transaction.PlatformTransactionManager tm = org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.mockito.Mockito.when(tm.getTransaction(org.mockito.ArgumentMatchers.any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        ClaimFailureGuard g = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { }, () -> 0.0);
        ClaimFailureRecorder rec = new ClaimFailureRecorder(repo, tm, clock, ClaimFailureRecordSettings.defaults(true), g);
        UUID job = UUID.randomUUID();
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 0, java.time.LocalDate.of(2026, 11, 11));
        // 기록 트랜잭션 자체 실패(결정적 오류, 센티널 메시지)
        org.mockito.Mockito.when(repo.lockForFailureRecord(job)).thenThrow(new RuntimeException(SENTINEL + " lock", sentinelException("23514")));
        rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, job, seen, sentinelException("22001")));
        // 정상 경합·이상·성공 경로
        org.mockito.Mockito.reset(repo);
        org.mockito.Mockito.when(repo.lockForFailureRecord(job)).thenReturn(java.util.Optional.empty());
        clock.set(T0.plusSeconds(120));
        rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, job, seen, sentinelException("22001")));
        org.mockito.Mockito.when(repo.lockForFailureRecord(job)).thenReturn(java.util.Optional.of(new com.bantero.ai.AiWorkerRepository.LockedJob("QUEUED", 0, 2, java.time.LocalDate.of(2026, 11, 11))));
        org.mockito.Mockito.when(repo.recordClaimFailure(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(java.util.Optional.of(3));
        clock.set(T0.plusSeconds(240));
        rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, job, new ClaimSeen("QUEUED", 0, 2, java.time.LocalDate.of(2026, 11, 11)), sentinelException("22001")));

        String all = String.join("\n", events().stream().map(ILoggingEvent::getFormattedMessage).toList());
        assertThat(all).contains("claim 실패 기록 자체 실패", "ROW_MISSING", "claim 실패 3회 도달", "exception=java.lang.RuntimeException", "sqlState=23514");
        for (ILoggingEvent e : events()) {
            assertThat(e.getFormattedMessage()).doesNotContain("SENTINEL");
            assertThat(e.getThrowableProxy()).isNull();
        }
    }

    @Test
    @DisplayName("소스 스캔: 분류기·로거·가드·ClaimFailure 가 예외 메시지·Detail·스택 출력 API 를 쓰지 않는다")
    void sourceDoesNotUseForbiddenApis() throws IOException {
        Pattern forbidden = Pattern.compile("getMessage|getLocalizedMessage|getDetail|getHint|getServerErrorMessage|printStackTrace|getStackTrace|getSuppressed");
        for (String file : List.of("ClaimFailureClassifier", "ClaimFailureLogger", "ClaimFailureGuard", "ClaimFailureRecorder", "ClaimSeen", "ClaimFailureRecordSettings", "ClaimFailure", "ClaimClassification", "SpreadDetector", "WorkerCircuitBreaker")) {
            String src = Files.readString(Path.of("src/main/java/com/bantero/ai/" + file + ".java"));
            assertThat(forbidden.matcher(src).find()).as(file + " 에 금지 API").isFalse();
            assertThat(Pattern.compile("log\\.(trace|debug|info|warn|error)\\([^;]*,\\s*(e|ex|t|failure|cause)\\s*\\)\\s*;").matcher(src).find())
                    .as(file + " 이 로그에 예외 객체를 넘긴다").isFalse();
        }
    }
}
