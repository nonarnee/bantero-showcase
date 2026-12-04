package com.bantero.auth;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 이메일 정규화(설계 r4 §5.2 L1). 중복 판정·로그인 조회의 키를 만든다. 발송용 원문은 따로 둔다({@link #trimmedOriginal}).
 *
 * <p>ASCII 만 받는다(비ASCII 로컬 부분·따옴표·주석·공백 거절, 국제화 도메인은 punycode 로 입력된 것만). 앞뒤 공백 제거, 254자 상한,
 * {@code Locale.ROOT} 소문자, 도메인 끝 점 하나 제거, 로컬 부분의 {@code +태그} 제거, {@code gmail.com}·{@code googlemail.com} 은
 * 로컬 부분의 점을 지우고 도메인을 {@code gmail.com} 으로 통일한다.
 *
 * <p>받아들인 원문과 결과는 언제나 V3 의 형식 체크({@link #DB_FORMAT}, 254자, 정규화 결과는 소문자)를 통과한다(시험으로 고정).
 * 그래야 가입(PR-1(c))의 INSERT 가 체크 위반 500 으로 끝나지 않는다.
 */
final class EmailCanonicalizer {

    static final int MAX_LENGTH = 254;
    /** V3 ck_accounts_email_format·ck_accounts_email_canonical_format 의 형식식과 같다. */
    static final Pattern DB_FORMAT = Pattern.compile("^[!-?A-~]+@[!-?A-~]+$");

    /** RFC 5322 atext 와 점(따옴표·괄호·역슬래시·쉼표 등은 없음). */
    private static final Pattern LOCAL = Pattern.compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~.-]+");
    /** 라벨: 영문자·숫자·하이픈, 하이픈으로 시작·끝나지 않음. punycode(xn--) 포함. */
    private static final Pattern DOMAIN = Pattern.compile("(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\\.)*[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?");

    private EmailCanonicalizer() {}

    /** 정규화 키. 받아들일 수 없는 입력이면 비어 있다(로그인은 같은 401 로 처리한다). */
    static Optional<String> canonicalize(String input) {
        Optional<String> original = trimmedOriginal(input);
        if (original.isEmpty()) {
            return Optional.empty();
        }
        String value = original.get();
        int at = value.indexOf('@');
        String local = value.substring(0, at).toLowerCase(Locale.ROOT);
        String domain = value.substring(at + 1).toLowerCase(Locale.ROOT);
        if (domain.endsWith(".")) {
            domain = domain.substring(0, domain.length() - 1);
        }
        int plus = local.indexOf('+');
        if (plus >= 0) {
            local = local.substring(0, plus);
        }
        if (domain.equals("gmail.com") || domain.equals("googlemail.com")) {
            local = local.replace(".", "");
            domain = "gmail.com";
        }
        if (local.isEmpty() || !DOMAIN.matcher(domain).matches()) {
            return Optional.empty();
        }
        String canonical = local + "@" + domain;
        return canonical.length() <= MAX_LENGTH && DB_FORMAT.matcher(canonical).matches() ? Optional.of(canonical) : Optional.empty();
    }

    /** 발송용 원문: 앞뒤 공백만 제거한 값. 형식이 맞지 않으면 비어 있다. */
    static Optional<String> trimmedOriginal(String input) {
        if (input == null) {
            return Optional.empty();
        }
        String value = input.strip();
        if (value.isEmpty() || value.length() > MAX_LENGTH || !DB_FORMAT.matcher(value).matches()) {
            return Optional.empty();
        }
        int at = value.indexOf('@');
        String local = value.substring(0, at);
        String domain = value.substring(at + 1);
        String domainWithoutDot = domain.endsWith(".") ? domain.substring(0, domain.length() - 1) : domain;
        if (!LOCAL.matcher(local).matches() || !DOMAIN.matcher(domainWithoutDot).matches()) {
            return Optional.empty();
        }
        return Optional.of(value);
    }
}
