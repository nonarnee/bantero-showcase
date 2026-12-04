package com.bantero.ai;

/** {@code bantero.ai.mode}. 기본 off(ADR 0010). stub 은 가짜 AI 작업을 만든다. 실제 AI 공급자 모드는 6단계. */
public enum AiMode {
    OFF,
    STUB;

    static AiMode parse(String value) {
        return switch (value) {
            case "off" -> OFF;
            case "stub" -> STUB;
            default -> throw new IllegalStateException("bantero.ai.mode 는 off 또는 stub 이어야 해요.");
        };
    }
}
