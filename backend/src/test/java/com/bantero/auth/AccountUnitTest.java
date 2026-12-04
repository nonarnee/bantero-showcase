package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.auth.AccountAuthentication.AccountSession;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

/** 비밀번호 비교·현재 사용자 제공자·세션 내용 단위 시험. */
class AccountUnitTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    static final class Counting implements PasswordEncoder {
        final PasswordEncoder delegate = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        final AtomicInteger matches = new AtomicInteger();

        @Override
        public String encode(CharSequence raw) {
            return delegate.encode(raw);
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            matches.incrementAndGet();
            return delegate.matches(raw, encoded);
        }
    }

    @Test
    @DisplayName("bcrypt 함정 실측 고정: 인코더의 matches 는 73바이트도 앞 72바이트가 같으면 true 지만 AccountPasswords 는 false")
    void over72BytesNeverMatches() {
        Counting encoder = new Counting();
        AccountPasswords passwords = new AccountPasswords(encoder);
        String p72 = "a".repeat(72);
        String hash = encoder.encode(p72);
        assertThat(encoder.delegate.matches(p72 + "b", hash)).as("라이브러리 동작(이 때문에 사전 검사가 필요)").isTrue();
        assertThat(passwords.matches(p72 + "b", hash)).isFalse();
        assertThat(passwords.matches(p72, hash)).isTrue();
    }

    @Test
    @DisplayName("비교는 항상 인코더 matches 정확히 1회(없는 계정·null·72바이트 초과·정상)")
    void exactlyOneMatchPerCall() {
        Counting encoder = new Counting();
        AccountPasswords passwords = new AccountPasswords(encoder);
        String hash = encoder.encode("pw");
        for (String[] c : new String[][] {{"pw", null}, {null, hash}, {"a".repeat(73), hash}, {"pw", hash}, {"no", hash}}) {
            int before = encoder.matches.get();
            passwords.matches(c[0], c[1]);
            assertThat(encoder.matches.get() - before).as(Arrays.toString(c)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("현재 사용자: 활성 계정만 actor, 정지·재확인 실패·다른 인증·없음은 빈 값")
    void currentUser() {
        SessionCurrentUserProvider provider = new SessionCurrentUserProvider();
        UUID actor = UUID.randomUUID();
        AccountSession session = new AccountSession(UUID.randomUUID(), actor, Instant.EPOCH, Instant.EPOCH);
        assertThat(provider.currentActorId()).isEmpty();
        SecurityContextHolder.getContext().setAuthentication(new AccountAuthentication(session, false));
        assertThat(provider.currentActorId()).contains(actor);
        SecurityContextHolder.getContext().setAuthentication(new AccountAuthentication(session, true));
        assertThat(provider.currentActorId()).isEmpty();
        SecurityContextHolder.getContext().setAuthentication(new UnverifiedAuthentication());
        assertThat(provider.currentActorId()).isEmpty();
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated("x", null, List.of()));
        assertThat(provider.currentActorId()).as("우리 계정이 아닌 인증(시험의 user())은 actor 없음").isEmpty();
    }

    @Test
    @DisplayName("세션 내용에는 계정 id·actor id·시각만 있고 이메일·비밀번호가 없다. 인증의 이름은 계정 id")
    void sessionHoldsNoSecrets() {
        assertThat(Arrays.stream(AccountSession.class.getRecordComponents()).map(c -> c.getName()))
                .containsExactly("accountId", "actorId", "passwordChangedAt", "loginAt");
        UUID account = UUID.randomUUID();
        var auth = new AccountAuthentication(new AccountSession(account, UUID.randomUUID(), Instant.EPOCH, Instant.EPOCH), false);
        assertThat(auth.getName()).isEqualTo(account.toString());
        assertThat(auth.getCredentials()).isEqualTo("");
        assertThat(auth.isAuthenticated()).isTrue();
        assertThat(new UnverifiedAuthentication().isAuthenticated()).isFalse();
    }
}
