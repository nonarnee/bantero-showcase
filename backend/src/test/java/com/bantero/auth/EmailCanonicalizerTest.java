package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 이메일 정규화(설계 r4 §5.2 L1). 받아들인 값은 V3 형식 체크를 항상 통과한다. */
class EmailCanonicalizerTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "a@example.com|a@example.com",
            "  A@Example.COM  |a@example.com",
            "A+x@gmail.com|a@gmail.com",
            "a.b.c+tag@googlemail.com|abc@gmail.com",
            "A.B@Gmail.com.|ab@gmail.com",
            "first.last+x@example.com|first.last@example.com",
            "user@xn--hy1bm6g.kr|user@xn--hy1bm6g.kr",
            "o'brien@example.com|o'brien@example.com",
            "a@example.com.|a@example.com"})
    @DisplayName("정규화: 공백 제거, 소문자, +태그 제거, Gmail 점 제거·도메인 통일, 도메인 끝 점 제거")
    void canonical(String input, String expected) {
        assertThat(EmailCanonicalizer.canonicalize(input)).contains(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "noat", "a@", "@b.c", "a@@b.c", "a@b@c.d", "\"q\"@example.com", "a(c)@example.com", "a b@example.com",
            "한글@example.com", "a@한글.kr", "a@-bad.com", "a@bad-.com", "a@b..c", "+tag@example.com", "a\\b@example.com", "a@exa_mple.com",
            "a\t@example.com"})
    @DisplayName("거절: 비ASCII·따옴표·주석·공백·@ 개수 오류·도메인 형식 오류·로컬 부분이 태그뿐")
    void rejected(String input) {
        assertThat(EmailCanonicalizer.canonicalize(input)).isEmpty();
    }

    @Test
    @DisplayName("254자: 원문·정규화 결과 모두 254자까지만")
    void length() {
        String ok = "a".repeat(244) + "@example.co"; // 244 + 11 = 255 → 거절
        assertThat(EmailCanonicalizer.canonicalize(ok)).isEmpty();
        String edge = "a".repeat(243) + "@example.co"; // 254
        assertThat(EmailCanonicalizer.canonicalize(edge)).isPresent();
        assertThat(EmailCanonicalizer.canonicalize(null)).isEmpty();
    }

    @Test
    @DisplayName("속성: 무작위 ASCII 입력 20만 개 중 받아들인 원문과 정규화 결과는 V3 형식식·254자·소문자를 만족한다(가입 INSERT 500 예방)")
    void acceptedValuesSatisfyDbChecks() {
        Random random = new Random(20261203);
        String alphabet = "abcAB.+-_@'!#%~{}|xyz09 \"\\(),;:<>[]\t";
        int accepted = 0;
        for (int i = 0; i < 200_000; i++) {
            StringBuilder sb = new StringBuilder();
            int len = 1 + random.nextInt(20);
            for (int j = 0; j < len; j++) {
                sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String input = sb.toString();
            var original = EmailCanonicalizer.trimmedOriginal(input);
            var canonical = EmailCanonicalizer.canonicalize(input);
            if (canonical.isPresent()) {
                accepted++;
                assertThat(original).isPresent();
                assertThat(EmailCanonicalizer.DB_FORMAT.matcher(original.get()).matches()).as(input).isTrue();
                assertThat(EmailCanonicalizer.DB_FORMAT.matcher(canonical.get()).matches()).as(input).isTrue();
                assertThat(canonical.get()).isEqualTo(canonical.get().toLowerCase(java.util.Locale.ROOT)).hasSizeLessThanOrEqualTo(254);
            }
        }
        assertThat(accepted).as("양성 대조: 받아들인 입력이 충분히 있다").isGreaterThan(100);
    }
}
