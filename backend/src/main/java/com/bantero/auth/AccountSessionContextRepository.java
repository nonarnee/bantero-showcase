package com.bantero.auth;

import com.bantero.auth.AccountAuthentication.AccountSession;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.DeferredSecurityContext;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

/**
 * 세션 저장소(계약 §7 개정 R5, ADR 0014 결정 4). 세션에는 {@link AccountSession}(계정 id·actor id·로그인 때 DB 에서 읽은
 * {@code password_changed_at}·로그인 시각)만 두고, 세션이 있는 요청마다 계정 행을 한 번 다시 읽어 인증을 만든다.
 * <ul>
 *   <li>계정 없음·actor 불일치·{@code password_changed_at} 불일치·로그인 뒤 12시간(절대 만료) → 세션 무효화, 익명.</li>
 *   <li>정지 → 공개 목록(공개 읽기·로그인·{@code /auth/me})이면 세션 무효화 후 익명으로 강등, 그 밖에는 정지 표지
 *       ({@link AccountAuthentication#suspended()})를 단 인증. 정지 판정의 응답은 인가·접근 거부 처리기가 한다.</li>
 *   <li>DB 조회 실패(모든 {@link RuntimeException}) → {@link UnverifiedAuthentication}(fail-closed 500). 로그에는 예외 클래스만 남긴다.</li>
 * </ul>
 * 결과는 요청 속성에 캐시해 한 요청(ERROR·INCLUDE 디스패치 포함)에서 DB 를 한 번만 읽는다. 유휴 30분 만료는 서블릿 컨테이너가 한다.
 * 빈을 직접 만든 서블릿 필터가 아니라 Spring Security 의 확장점(R2)이다.
 */
@Component
@Profile("!local")
class AccountSessionContextRepository implements SecurityContextRepository {

    static final String SESSION_ATTRIBUTE = AccountSessionContextRepository.class.getName() + ".SESSION";
    private static final String REQUEST_CACHE = AccountSessionContextRepository.class.getName() + ".RESOLVED";
    static final Duration ABSOLUTE_TIMEOUT = Duration.ofHours(12);

    private static final Logger log = LoggerFactory.getLogger(AccountSessionContextRepository.class);

    private final JdbcClient jdbc;
    private final Clock clock;

    AccountSessionContextRepository(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 요청 속성에 둘 캐시. 인증이 없음(null)도 캐시한다. */
    private record Resolved(Authentication authentication) {}

    private record AccountRow(UUID actorId, Instant passwordChangedAt, Instant suspendedAt) {}

    @Override
    @Deprecated
    public SecurityContext loadContext(org.springframework.security.web.context.HttpRequestResponseHolder holder) {
        return loadDeferredContext(holder.getRequest()).get();
    }

    @Override
    public DeferredSecurityContext loadDeferredContext(HttpServletRequest request) {
        return new DeferredSecurityContext() {
            @Override
            public SecurityContext get() {
                return new SecurityContextImpl(resolve(request));
            }

            @Override
            public boolean isGenerated() {
                return resolve(request) == null;
            }
        };
    }

    private Authentication resolve(HttpServletRequest request) {
        if (request.getAttribute(REQUEST_CACHE) instanceof Resolved cached) {
            return cached.authentication();
        }
        Authentication authentication = verify(request);
        request.setAttribute(REQUEST_CACHE, new Resolved(authentication));
        return authentication;
    }

    private Authentication verify(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object value;
        try {
            value = session.getAttribute(SESSION_ATTRIBUTE);
        } catch (IllegalStateException alreadyInvalidated) {
            return null;
        }
        if (!(value instanceof AccountSession snapshot)) {
            return null;
        }
        if (!clock.instant().isBefore(snapshot.loginAt().plus(ABSOLUTE_TIMEOUT))) {
            invalidate(session);
            return null;
        }
        Optional<AccountRow> row;
        try {
            row = jdbc.sql("select actor_id, password_changed_at, suspended_at from accounts where id = :id")
                    .param("id", snapshot.accountId())
                    .query((rs, n) -> new AccountRow(rs.getObject(1, UUID.class), instant(rs.getObject(2, OffsetDateTime.class)),
                            instant(rs.getObject(3, OffsetDateTime.class))))
                    .optional();
        } catch (RuntimeException e) {
            log.warn("세션의 계정을 다시 확인하지 못했어요: {}", e.getClass().getName());
            return new UnverifiedAuthentication();
        }
        if (row.isEmpty() || !row.get().actorId().equals(snapshot.actorId())
                || !row.get().passwordChangedAt().equals(snapshot.passwordChangedAt())) {
            invalidate(session);
            return null;
        }
        if (row.get().suspendedAt() != null) {
            if (SecurityConfig.isPublic(request)) {
                invalidate(session); // 공개 경로의 정지 계정은 익명으로 강등한다(쿠키를 계속 보내도 세션이 없다).
                return null;
            }
            return new AccountAuthentication(snapshot, true);
        }
        return new AccountAuthentication(snapshot, false);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    /** 로그인 컨트롤러가 새 세션을 만든 뒤 부른다. 세션이 없으면 아무것도 하지 않는다(세션을 만들지 않는다). */
    @Override
    public void saveContext(SecurityContext context, HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        Authentication authentication = context.getAuthentication();
        if (session != null) {
            try {
                if (authentication instanceof AccountAuthentication account) {
                    session.setAttribute(SESSION_ATTRIBUTE, account.session());
                } else {
                    session.removeAttribute(SESSION_ATTRIBUTE);
                }
            } catch (IllegalStateException alreadyInvalidated) {
                return;
            }
        }
        request.setAttribute(REQUEST_CACHE, new Resolved(authentication instanceof AccountAuthentication ? authentication : null));
    }

    @Override
    public boolean containsContext(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        try {
            return session != null && session.getAttribute(SESSION_ATTRIBUTE) != null;
        } catch (IllegalStateException alreadyInvalidated) {
            return false;
        }
    }

    /** 동시 요청이 같은 세션을 먼저 지웠으면 {@link IllegalStateException} 이 난다. 이미 지워졌으므로 흡수한다. */
    static void invalidate(HttpSession session) {
        try {
            session.invalidate();
        } catch (IllegalStateException alreadyInvalidated) {
            // 이미 무효
        }
    }
}
