package com.bantero.comment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bantero.web.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CommentBodyTest {

    private static void assertInvalid(String raw) {
        assertThatThrownBy(() -> CommentBody.normalize(raw))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status().value()).isEqualTo(400);
                    assertThat(e.code()).isEqualTo("VALIDATION_ERROR");
                    assertThat(e.fieldErrors()).extracting("field").containsExactly("body");
                });
    }

    @Test
    @DisplayName("앞뒤 공백을 지우고 개행은 보존한다")
    void stripsEdgesKeepsInnerNewlines() {
        assertThat(CommentBody.normalize("  첫 줄\n\n둘째 줄  \n")).isEqualTo("첫 줄\n\n둘째 줄");
    }

    @Test
    @DisplayName("CRLF·CR 은 LF 로 통일한다")
    void normalizesLineEndings() {
        assertThat(CommentBody.normalize("a\r\nb\rc\nd")).isEqualTo("a\nb\nc\nd");
    }

    @Test
    @DisplayName("null·빈 문자열·공백만은 거절한다")
    void rejectsEmpty() {
        assertInvalid(null);
        assertInvalid("");
        assertInvalid("  \n\t 　 ");
    }

    @Test
    @DisplayName("길이는 코드 포인트 기준 1000 까지: 이모지 1000개는 통과, 1001개는 거절")
    void countsCodePoints() {
        assertThat(CommentBody.normalize("😀".repeat(1000))).hasSize(2000); // UTF-16 2000, 코드 포인트 1000
        assertInvalid("😀".repeat(1001));
        assertThat(CommentBody.normalize("가".repeat(1000))).hasSize(1000);
        assertInvalid("가".repeat(1001));
    }

    @Test
    @DisplayName("정규화 뒤 길이로 판단한다: 앞뒤 공백·CRLF 가 한도를 좌우하지 않는다")
    void lengthIsAfterNormalization() {
        assertThat(CommentBody.normalize("  " + "가".repeat(1000) + "  ")).hasSize(1000);
        assertThat(CommentBody.normalize("a\r\n".repeat(499) + "a")).hasSize(999); // a 500개 + 개행 499개, CRLF 는 1자로 센다
    }

    @Test
    @DisplayName("NUL 은 거절한다: 중간, 앞뒤(strip 전에 검사해 우회되지 않는다)")
    void rejectsNul() {
        assertInvalid("a\u0000b");
        assertInvalid("\u0000a");
        assertInvalid("a\u0000");
        assertInvalid("\u0000");
    }

    @Test
    @DisplayName("고립 서로게이트는 거절하고 올바른 쌍은 통과한다")
    void rejectsLoneSurrogates() {
        assertInvalid("a\ud800b");
        assertInvalid("a\udc00b");
        assertInvalid("a\ud800");
        assertInvalid("\udc00\ud800"); // 순서가 뒤집힌 쌍
        assertThat(CommentBody.normalize("a😀b")).isEqualTo("a😀b");
    }

    @Test
    @DisplayName("NBSP 는 Java strip() 이 지우지 않아 남는다(JS trim() 과 다른 점, 계약 §6 에 기록)")
    void nbspIsKept() {
        assertThat(CommentBody.normalize(" a ")).isEqualTo(" a ");
    }

    @Test
    @DisplayName("오류 메시지에 입력 값을 담지 않는다")
    void messagesDoNotEchoInput() {
        assertThatThrownBy(() -> CommentBody.normalize("SENTINEL\u0000"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getMessage()).doesNotContain("SENTINEL");
                    assertThat(e.fieldErrors().toString()).doesNotContain("SENTINEL");
                });
    }

    @Test
    @DisplayName("불가시 문자: 제어 문자·방향 제어·폭 0 문자는 거절한다(\\n·\\t 는 허용)")
    void rejectsInvisibleCharacters() {
        for (String bad : new String[] {"a\u200Bb", "\u200B", "a\u2060b", "a\uFEFFb", "a\u202Eb", "a\u2066b", "a\u200Fb", "a\u0001b", "a\u007Fb", "a\u000Bb"}) {
            assertInvalid(bad);
        }
        assertThat(CommentBody.normalize("a\tb\nc")).isEqualTo("a\tb\nc");
    }

    @Test
    @DisplayName("ZWJ 이모지 시퀀스와 ZWNJ 는 허용한다")
    void allowsJoiners() {
        String family = "👨\u200D👩\u200D👧";
        assertThat(CommentBody.normalize(family)).isEqualTo(family);
        assertThat(CommentBody.normalize("می\u200Cخواهم")).contains("\u200C");
    }

    @Test
    @DisplayName("보이는 글자가 없는 본문은 거절한다: NBSP·ZWJ·변이 선택자뿐")
    void rejectsBodyWithoutVisibleCharacters() {
        assertInvalid("\u00a0\u00a0");
        assertInvalid("\u200D");
        assertInvalid("\u200C\u200D");
        assertInvalid("\uFE0F");
        assertInvalid("\u2003\u3000\n");
    }
}
