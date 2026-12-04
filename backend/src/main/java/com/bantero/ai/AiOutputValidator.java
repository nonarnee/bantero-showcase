package com.bantero.ai;

import com.bantero.comment.CommentBody;
import com.bantero.web.ApiException;

/**
 * 모델 출력 검증(계약 §4): 공급자 비의존. 비어 있지 않음, 500 코드 포인트 이하, {@link CommentBody} 와 같은 불가시 문자 규칙.
 * 실패하면 {@code FAILED(INVALID_OUTPUT)} 이다(명칭 유지, CEO 2026-11-01). 반환값이 저장되는 정규화 본문이다.
 */
final class AiOutputValidator {

    static final int MAX_CODE_POINTS = 500;

    private AiOutputValidator() {}

    /** 정규화한 본문, 위반이면 null. */
    static String validate(String raw) {
        try {
            String text = CommentBody.normalize(raw);
            return text.codePointCount(0, text.length()) <= MAX_CODE_POINTS ? text : null;
        } catch (ApiException e) {
            return null;
        }
    }
}
