package com.bantero.comment;

import com.bantero.web.ApiError;
import com.bantero.web.ApiException;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * 댓글 본문 검증·정규화(계약 §6, CEO 승인 2026-10-30). 서버가 정본이다.
 * 순서: ① 원본에서 NUL 거절 ② 고립 서로게이트 거절 ③ {@code strip()} ④ {@code \r\n}·{@code \r} → {@code \n} ⑤ 불가시 문자 거절 ⑥ 1~1,000 코드 포인트.
 * NUL·서로게이트 검사는 반드시 {@code strip()} 전에 한다(앞뒤 NUL 이 trim 계열에 조용히 지워져 검사를 우회하지 않게).
 * 불가시 문자(CEO 2026-10-30): {@code \n}·{@code \t} 외 제어 문자, 방향 제어, U+200B·U+2060·U+FEFF 는 거절한다. ZWJ(U+200D)·ZWNJ(U+200C)는
 * 이모지 시퀀스와 일부 표기에 쓰여 허용하되, 눈에 보이는 문자가 하나도 없는 본문(공백·서식 문자뿐)은 거절한다.
 * Java {@code strip()} 은 NBSP(U+00A0)를 지우지 않고 JS {@code trim()} 은 지운다. U+FEFF 는 반대다. 프런트 글자 수와 어긋날 수 있다.
 * 오류 메시지에는 입력 값을 담지 않는다.
 */
public final class CommentBody {

    public static final int MAX_CODE_POINTS = 1000;

    private CommentBody() {}

    /** {@link #normalize} 를 거친 값을 타입으로 표시한다. 저장·해시 경로는 이 타입만 받는다. */
    public static NormalizedBody parse(String raw) {
        return new NormalizedBody(normalize(raw));
    }

    /** 정규화한 본문을 돌려주고, 위반하면 400 {@code VALIDATION_ERROR}(fieldErrors 에 body). */
    public static String normalize(String raw) {
        if (raw == null) {
            throw invalid("본문을 입력해 주세요.");
        }
        if (raw.indexOf('\u0000') >= 0) {
            throw invalid("사용할 수 없는 문자가 들어 있어요.");
        }
        if (hasLoneSurrogate(raw)) {
            throw invalid("사용할 수 없는 문자가 들어 있어요.");
        }
        String text = raw.strip().replace("\r\n", "\n").replace('\r', '\n');
        rejectInvisible(text);
        int length = text.codePointCount(0, text.length());
        if (length < 1) {
            throw invalid("본문을 입력해 주세요.");
        }
        if (length > MAX_CODE_POINTS) {
            throw invalid("본문은 " + MAX_CODE_POINTS + "자 이하로 써 주세요.");
        }
        return text;
    }

    private static void rejectInvisible(String text) {
        boolean visible = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (isForbiddenInvisible(cp)) {
                throw invalid("사용할 수 없는 문자가 들어 있어요.");
            }
            visible |= isVisible(cp);
        }
        if (!visible) {
            throw invalid("본문을 입력해 주세요.");
        }
    }

    private static boolean isForbiddenInvisible(int cp) {
        if (cp == '\n' || cp == '\t') {
            return false;
        }
        return Character.getType(cp) == Character.CONTROL
                || cp == 0x200B || cp == 0x2060 || cp == 0xFEFF
                || cp == 0x200E || cp == 0x200F
                || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069);
    }

    /** 공백(Zs·Zl·Zp 포함, NBSP 도)·제어·서식 문자(ZWJ·ZWNJ 포함)·변이 선택자는 눈에 보이는 글자로 치지 않는다. */
    private static boolean isVisible(int cp) {
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
            return false;
        }
        int type = Character.getType(cp);
        if (type == Character.CONTROL || type == Character.FORMAT) {
            return false;
        }
        return !(cp >= 0xFE00 && cp <= 0xFE0F);
    }

    private static boolean hasLoneSurrogate(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                    i++;
                } else {
                    return true;
                }
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "요청 내용을 확인해 주세요.",
                List.of(new ApiError.FieldError("body", message)));
    }
}
