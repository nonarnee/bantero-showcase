package com.bantero.ai;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 분류 결과. 로거가 받는 유일한 입력이라 자유 문자열·Throwable 을 담지 않는다(열거형·검증된 SQLState·클래스 이름·UUID 만).
 *
 * @param schemaFault SQLState 42(스키마·구문): 전역 결함이라 서킷을 즉시 연다
 */
public record ClaimClassification(Kind kind, ClaimPhase phase, UUID jobId, String sqlState, String exceptionClass, String rootClass, boolean schemaFault) {

    public enum Kind {
        /** R-A: 연결·자원·타임아웃·교착 등. 작업 책임이 아니다. 서킷 입력. */
        SYSTEM,
        /** 작업을 안전하게 식별할 수 없는 예외. 집계하지 않고 서킷 입력. */
        UNIDENTIFIED,
        /** PICK 행으로 신원이 확실하고 작업 입력 단계에서 난 예외(관대+방어). 서킷에 영향 없음. */
        JOB_SPECIFIC,
        /** R-B: 예산 정합성. 서킷에 영향 없음, 임의 보정 금지, ERROR. */
        BUDGET_INCONSISTENT,
        /** 행 락을 쥔 작업 UPDATE 0행·트리거 부재: 불변식 위반. 서킷에 영향 없음, ERROR. */
        INVARIANT,
        /** R-C: COMMIT 결과 불명. 서킷 입력. */
        COMMIT_UNKNOWN,
        /** 종료·취소 인터럽트. 서킷 입력 아님. */
        INTERRUPTED
    }

    private static final Pattern SQL_STATE = Pattern.compile("[0-9A-Z]{5}");
    private static final Pattern CLASS_NAME = Pattern.compile("[\\w.$]{1,200}");

    public ClaimClassification {
        sqlState = sqlState != null && SQL_STATE.matcher(sqlState).matches() ? sqlState : null;
        exceptionClass = safeName(exceptionClass);
        rootClass = safeName(rootClass);
    }

    private static String safeName(String name) {
        return name != null && CLASS_NAME.matcher(name).matches() ? name : "?";
    }

    boolean feedsCircuit() {
        return kind == Kind.SYSTEM || kind == Kind.UNIDENTIFIED || kind == Kind.COMMIT_UNKNOWN;
    }

    /** 작업에 귀속되는 실패(확산 검출·suspect poison 의 입력). jobId 가 있다는 것만으로는 귀속이 아니다. */
    boolean attributable() {
        return kind == Kind.JOB_SPECIFIC && jobId != null;
    }
}
