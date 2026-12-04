package com.bantero.auth;

import com.bantero.web.ErrorResponseWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import java.util.function.Supplier;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Spring Security 체인(ADR 0014 결정 1·4·5, 계약 §7 "B0-β 접근 계약 개정" R1~R3, 백엔드 PR-1(a)).
 *
 * <p>{@code local} 이 아닌 프로파일: 공개 읽기 3종(GET·HEAD, 경로 변수는 UUID 형식만)만 익명 허용이고 나머지 요청(쓰기·삭제·AI 작업 조회·
 * 미등록 경로·OPTIONS·외부 {@code /error})은 익명 401 {@code UNAUTHENTICATED} 다. 공개 목록은 명시 목록이라 새 엔드포인트는 목록에
 * 넣기 전까지 비공개다. 판정 순서는 서블릿 필터의 415 → 413(체인보다 앞, 체인 등록 순서 -100) → 401 → 403 {@code CSRF_REJECTED} 다.
 * 익명 요청은 세션·쿠키를 만들지 않는다({@link NullRequestCache}, {@link NoSessionCsrfTokenRepository}).
 *
 * <p>{@code local}: 개발 흐름을 보존한다(모두 허용, CSRF 끔). 개발 사용자({@link DevCurrentUserProvider})·{@link WriteAuthInterceptor}·
 * MVC CORS({@code CorsConfig}) 는 그대로다. 경로 방화벽({@code StrictHttpFirewall})은 체인 밖의 {@code FilterChainProxy} 전역이라
 * local 에도 적용된다.
 *
 * <p>PR-1(b-2): 계정 로그인 세션({@link AccountSessionContextRepository} 가 요청마다 DB 재확인), 계정 API 공개 목록({@link AuthPaths}),
 * 정지 403 {@code ACCOUNT_SUSPENDED}, 재확인 DB 실패 500 {@code INTERNAL_ERROR}. 판정 순서는 415 → 413 → 방화벽 400 → (재확인 실패 500)
 * → 401 → 403 {@code ACCOUNT_SUSPENDED} → 403 {@code CSRF_REJECTED} 다. {@link WriteAuthInterceptor} 는 2차 방어선으로 남는다.
 * 직접 만든 서블릿 필터는 추가하지 않는다(R2): 확장점(진입점·접근 거부 처리기·방화벽 거절 처리기·CSRF 저장소 래퍼·세션 저장소·인가 관리자)만 쓴다.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    static final String UNAUTHENTICATED = "UNAUTHENTICATED";
    /** 기존 {@link CurrentUserProvider#requireActorId()} 의 401 과 같은 메시지(익명 쓰기 401 본문 유지, 계약 R8). */
    static final String UNAUTHENTICATED_MESSAGE = "로그인이 필요해요.";
    static final String CSRF_REJECTED = "CSRF_REJECTED";
    static final String CSRF_REJECTED_MESSAGE = "요청을 확인할 수 없어요. 새로고침 후 다시 시도해 주세요.";
    static final String FORBIDDEN = "FORBIDDEN";
    static final String FORBIDDEN_MESSAGE = "권한이 없어요.";
    static final String ACCOUNT_SUSPENDED = "ACCOUNT_SUSPENDED";
    static final String ACCOUNT_SUSPENDED_MESSAGE = "이용이 정지된 계정이에요.";
    /** GlobalExceptionHandler 의 500 과 같은 code·message. */
    static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    static final String INTERNAL_ERROR_MESSAGE = "일시적인 오류가 발생했어요. 잠시 후 다시 시도해 주세요.";
    /** 방화벽 거절(경로 변형, 허용되지 않는 HTTP 메서드, 헤더 값의 제어문자 등). 계약 R3·R4 가 구현 PR 에서 이름을 확정하도록 한 코드다. */
    static final String REQUEST_REJECTED = "REQUEST_REJECTED";
    static final String REQUEST_REJECTED_MESSAGE = "요청 형식이 올바르지 않아요.";

    private static final String UUID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    /** 공개 읽기 목록(R1). 경로만 보고(쿼리 무관) 정규화된 경로와 정확히 일치해야 한다. 후행 슬래시·대소문자 변형은 목록 밖이다. */
    static final RequestMatcher PUBLIC_READ = publicRead(
            "/api/v1/posts/{postId:" + UUID + "}",
            "/api/v1/posts/{postId:" + UUID + "}/threads",
            "/api/v1/comments/{rootCommentId:" + UUID + "}/replies");

    private static final AuthenticationTrustResolver TRUST = new AuthenticationTrustResolverImpl();

    private static RequestMatcher publicRead(String... patterns) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        RequestMatcher[] matchers = new RequestMatcher[patterns.length * 2];
        for (int i = 0; i < patterns.length; i++) {
            matchers[i * 2] = paths.matcher(HttpMethod.GET, patterns[i]);
            matchers[i * 2 + 1] = paths.matcher(HttpMethod.HEAD, patterns[i]);
        }
        return new OrRequestMatcher(matchers);
    }

    @Bean
    @Profile("!local")
    SecurityFilterChain apiSecurityFilterChain(HttpSecurity http, AccountSessionContextRepository sessions,
            CsrfTokenRepository csrfTokens, CsrfTokenRequestHandler csrfHandler) throws Exception {
        http
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                // CORS 는 MVC(CorsConfig)가 맡는다. 비로컬은 허용 origin 이 비어 있어 CORS 헤더가 붙지 않는다.
                .cors(AbstractHttpConfigurer::disable)
                // 익명 401 이 요청을 세션에 저장하지 않게 한다(기본 HttpSessionRequestCache 는 세션을 만든다).
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .securityContext(context -> context.securityContextRepository(sessions))
                // 로그인 POST 만 CSRF 토큰 대신 같은 출처 검사(SameOriginGuard)로 막는다(R4). 로그인 컨트롤러가 같은 저장소·핸들러 빈으로 토큰을 다시 발급한다.
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens).csrfTokenRequestHandler(csrfHandler)
                        .ignoringRequestMatchers(AuthPaths.CSRF_EXEMPT))
                .authorizeHttpRequests(auth -> auth
                        // 내부 오류 디스패치(컨테이너의 sendError)는 응답을 보존하려고 허용한다. 외부의 /error 직접 요청은 REQUEST 라 아래에서 막힌다.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .anyRequest().access(SecurityConfig::authorize))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(unauthenticatedEntryPoint())
                        .accessDeniedHandler(delegatingAccessDeniedHandler()));
        return http.build();
    }

    /** 계정 비밀번호 인코더({bcrypt}, V3 의 해시 형식 체크와 맞는다). 사용자 저장소·인증 관리자 빈은 만들지 않는다(로그인 컨트롤러가 직접 비교). */
    @Bean
    @Profile("!local")
    PasswordEncoder accountPasswordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /** 체인과 로그인 컨트롤러가 같은 저장소를 쓴다. 세션이 없으면 토큰을 저장하지 않는다(익명 응답에 Set-Cookie 없음). */
    @Bean
    @Profile("!local")
    CsrfTokenRepository apiCsrfTokenRepository() {
        return new NoSessionCsrfTokenRepository(new HttpSessionCsrfTokenRepository());
    }

    /** 기본 Xor 핸들러: 응답에는 요청 속성의 마스킹된 토큰을 담는다(저장된 원본 토큰은 거절된다, 스파이크 실측). */
    @Bean
    @Profile("!local")
    CsrfTokenRequestHandler apiCsrfTokenRequestHandler() {
        return new XorCsrfTokenRequestAttributeHandler();
    }

    /** 익명 허용 목록(공개 읽기 API + 계정 API 의 공개 경로). 인가 판정과 정지 계정 강등이 같은 목록을 쓰도록 한 곳에 둔다. */
    static boolean isPublic(HttpServletRequest request) {
        return PUBLIC_READ.matches(request) || AuthPaths.PUBLIC.matches(request);
    }

    /**
     * 인가(R1·R3·R5). 재확인 실패 표지는 모든 요청을 거부(처리기가 500), 공개 목록은 허용(정지 계정은 저장소가 이미 익명으로 강등),
     * 정지 계정은 로그아웃만 허용, 그 밖에는 인증 필요. 부작용(세션 무효화)은 두지 않는다.
     */
    static AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication current = authentication.get();
        if (current instanceof UnverifiedAuthentication) {
            return new AuthorizationDecision(false);
        }
        HttpServletRequest request = context.getRequest();
        if (isPublic(request)) {
            return new AuthorizationDecision(true);
        }
        if (current instanceof AccountAuthentication account && account.suspended()) {
            return new AuthorizationDecision(AuthPaths.SUSPENDED_ALLOWED.matches(request));
        }
        return new AuthorizationDecision(!isAnonymous(current));
    }

    @Bean
    @Profile("local")
    SecurityFilterChain localSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }

    /** 방화벽 거절을 Boot 기본 오류 형식이 아니라 API 오류 형식 400 으로 쓴다(R3). 모든 프로파일 공통(FilterChainProxy 전역). 순서는 415 → 413 → 방화벽 400 → 401. */
    @Bean
    WebSecurityCustomizer requestRejectedAsApiError() {
        return web -> web.requestRejectedHandler(new ApiRequestRejectedHandler());
    }

    static AuthenticationEntryPoint unauthenticatedEntryPoint() {
        return (request, response, e) -> {
            if (SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication() instanceof UnverifiedAuthentication) {
                ErrorResponseWriter.write(response, 500, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            } else {
                writeUnauthenticated(response);
            }
        };
    }

    /**
     * 판정 순서: 세션 재확인 실패 표지면 500 {@code INTERNAL_ERROR}, 익명(인증 정보 없음 포함)이면 401, 정지 계정이면 403
     * {@code ACCOUNT_SUSPENDED}(단 정지 계정에 허용된 로그아웃의 CSRF 실패는 {@code CSRF_REJECTED}), 인증 사용자의 CSRF 실패는 403
     * {@code CSRF_REJECTED}, 그 밖의 거부는 403 {@code FORBIDDEN}. 예외 종류가 아니라 현재 인증으로 먼저 판정한다
     * (CSRF 필터는 인가보다 앞이라 정지·재확인 실패도 CSRF 예외로 들어온다). CSRF 필터는 익명 판별 필터보다 앞이라 인증 정보가 null 일 수 있다.
     */
    static AccessDeniedHandler delegatingAccessDeniedHandler() {
        return (request, response, e) -> {
            Authentication current = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
            if (current instanceof UnverifiedAuthentication) {
                ErrorResponseWriter.write(response, 500, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            } else if (isAnonymous(current)) {
                writeUnauthenticated(response);
            } else if (current instanceof AccountAuthentication account && account.suspended()
                    && !(e instanceof CsrfException && AuthPaths.SUSPENDED_ALLOWED.matches(request))) {
                ErrorResponseWriter.write(response, 403, ACCOUNT_SUSPENDED, ACCOUNT_SUSPENDED_MESSAGE);
            } else if (e instanceof CsrfException) {
                ErrorResponseWriter.write(response, 403, CSRF_REJECTED, CSRF_REJECTED_MESSAGE);
            } else {
                ErrorResponseWriter.write(response, 403, FORBIDDEN, FORBIDDEN_MESSAGE);
            }
        };
    }

    static boolean isAnonymous(Authentication authentication) {
        return authentication == null || !authentication.isAuthenticated() || TRUST.isAnonymous(authentication);
    }

    private static void writeUnauthenticated(HttpServletResponse response) throws IOException {
        ErrorResponseWriter.write(response, 401, UNAUTHENTICATED, UNAUTHENTICATED_MESSAGE);
    }

    /** 거절 사유(경로·헤더 조각 포함 가능)는 응답·로그에 담지 않는다. 이 처리기는 HeaderWriterFilter 앞이라 보안 헤더가 붙지 않는다(본문은 상수). */
    static final class ApiRequestRejectedHandler implements RequestRejectedHandler {
        @Override
        public void handle(HttpServletRequest request, HttpServletResponse response, RequestRejectedException e) throws IOException {
            ErrorResponseWriter.write(response, 400, REQUEST_REJECTED, REQUEST_REJECTED_MESSAGE);
        }
    }
}
