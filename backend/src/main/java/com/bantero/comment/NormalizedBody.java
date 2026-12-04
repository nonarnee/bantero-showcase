package com.bantero.comment;

/**
 * {@link CommentBody#parse} 를 통과한 본문. 생성자를 패키지 안으로 막아, 검증·정규화를 거치지 않은 문자열이
 * 해시 입력이나 저장 경로로 들어가지 못하게 한다(고립 서로게이트는 UTF-8 변환에서 '?'로 바뀌어 서로 다른 본문이 같은 해시가 될 수 있다).
 */
public final class NormalizedBody {

    private final String value;

    NormalizedBody(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
