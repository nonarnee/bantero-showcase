package com.bantero.ai;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * 예외 분류(F4 설계 §3). 우선순위 R-A(시스템) > R-B(예산) > R-C(COMMIT) > R-D(작업별). 어느 것도 아니면 비집계(식별 불가)다.
 *
 * <p>jobId 는 {@link ClaimFailure#pickedJobId()} 만 쓴다. 예외 메시지를 읽거나 파싱하지 않는다(메시지에 값이 들어 있을 수 있다).
 * 원인 체인에서는 SQLState·예외 클래스만 본다. 제약 이름은 읽지 않는다: 예산 단계의 문장은 {@code ai_daily_budgets} 만 건드리므로
 * 그 단계의 23514 는 그 테이블의 CHECK 위반이다(pgjdbc 타입에 의존하지 않기 위함).
 */
final class ClaimFailureClassifier {

    private static final int MAX_DEPTH = 10;
    /** R-A 시스템 SQLState 클래스: 연결 08, 자원 53, 취소·타임아웃 57, 교착·직렬화 40, 잠금 55, 트랜잭션 상태 25, 스키마·구문 42, 내부 XX, 미지원 0A. */
    private static final Set<String> SYSTEM_STATE_CLASSES = Set.of("08", "53", "57", "40", "55", "25", "42", "XX", "0A");

    private ClaimFailureClassifier() {}

    static ClaimClassification classify(ClaimFailure failure, boolean threadInterrupted) {
        Scan scan = scan(failure.getCause());
        ClaimPhase phase = failure.phase();
        UUID jobId = failure.pickedJobId();
        ClaimClassification.Kind kind = kindOf(phase, jobId, scan, threadInterrupted);
        boolean schemaFault = kind == ClaimClassification.Kind.SYSTEM && scan.sqlState != null && scan.sqlState.startsWith("42");
        return new ClaimClassification(kind, phase, jobId, scan.sqlState, nameOf(failure.getCause()), nameOf(scan.root), schemaFault);
    }

    /** 연결 계열 오류(재시도 대상): 연결 클래스, SQLState 08, 취소·타임아웃 57014. 55P03(락 대기 초과)은 포함하지 않는다. */
    static boolean isConnectionFailure(Throwable t) {
        Scan scan = scan(t);
        return scan.connectionClass || (scan.sqlState != null && (scan.sqlState.startsWith("08") || scan.sqlState.equals("57014")));
    }

    /** 원인 체인에서 얻은 SQLState(5자 형식이 아니면 null). */
    static String sqlStateOf(Throwable t) {
        return scan(t).sqlState;
    }

    private static ClaimClassification.Kind kindOf(ClaimPhase phase, UUID jobId, Scan scan, boolean threadInterrupted) {
        if (scan.interrupted || threadInterrupted) {
            return ClaimClassification.Kind.INTERRUPTED;
        }
        if (scan.systemState || scan.connectionClass) { // R-A: phase 와 무관하게 먼저
            return ClaimClassification.Kind.SYSTEM;
        }
        if (scan.invariant) {
            if (phase.isBudget()) { // R-B: 예산 (b)(c) 0행
                return ClaimClassification.Kind.BUDGET_INCONSISTENT;
            }
            return phase == ClaimPhase.JOB_UPDATE || phase == ClaimPhase.TRIGGER_READ
                    ? ClaimClassification.Kind.INVARIANT : ClaimClassification.Kind.UNIDENTIFIED;
        }
        if (phase.isBudget()) {
            return "23514".equals(scan.sqlState) ? ClaimClassification.Kind.BUDGET_INCONSISTENT : ClaimClassification.Kind.UNIDENTIFIED;
        }
        if (phase == ClaimPhase.COMMIT) { // R-C
            return ClaimClassification.Kind.COMMIT_UNKNOWN;
        }
        if (phase == ClaimPhase.PICK) {
            return ClaimClassification.Kind.UNIDENTIFIED;
        }
        return jobId != null ? ClaimClassification.Kind.JOB_SPECIFIC : ClaimClassification.Kind.UNIDENTIFIED; // R-D
    }

    private static final class Scan {
        String sqlState;
        boolean systemState;
        boolean connectionClass;
        boolean invariant;
        boolean interrupted;
        Throwable root;
    }

    /** 원인 체인과 {@code getNextException} 체인을 깊이 상한·순환 방지로 훑는다. */
    private static Scan scan(Throwable start) {
        Scan scan = new Scan();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        walk(start, scan, seen, 0);
        return scan;
    }

    private static void walk(Throwable t, Scan scan, Set<Throwable> seen, int depth) {
        while (t != null && depth < MAX_DEPTH && seen.add(t)) {
            scan.root = t;
            if (t instanceof InterruptedException) {
                scan.interrupted = true;
            }
            if (t instanceof ClaimInvariantException) {
                scan.invariant = true;
            }
            if (isConnectionClass(t)) {
                scan.connectionClass = true;
            }
            if (t instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.length() == 5) {
                    if (scan.sqlState == null) {
                        scan.sqlState = state;
                    }
                    if (SYSTEM_STATE_CLASSES.contains(state.substring(0, 2))) {
                        scan.systemState = true;
                        if (scan.sqlState == null || !SYSTEM_STATE_CLASSES.contains(scan.sqlState.substring(0, 2))) {
                            scan.sqlState = state;
                        }
                    }
                }
                walk(sql.getNextException(), scan, seen, depth + 1);
            }
            t = t.getCause();
            depth++;
        }
    }

    private static boolean isConnectionClass(Throwable t) {
        return t instanceof SQLTransientConnectionException || t instanceof SQLNonTransientConnectionException
                || t instanceof SQLTimeoutException || t instanceof DataAccessResourceFailureException
                || t instanceof CannotCreateTransactionException || t instanceof QueryTimeoutException || t instanceof IOException;
    }

    private static String nameOf(Throwable t) {
        return t == null ? "?" : t.getClass().getName();
    }
}
