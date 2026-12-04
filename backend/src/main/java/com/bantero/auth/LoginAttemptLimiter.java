package com.bantero.auth;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 로그인 실패 지연(CEO 결정 2026-12-03 D, 결정 자료 §10.3 B'). 잠금이 아니라 "다음 시도 허용 시각"이다.
 * <ul>
 *   <li>키 두 종류, 표를 따로 둔다(한 표를 채워 다른 표의 항목을 밀어내지 못하게): (정규화 이메일의 HMAC, IP) 쌍과 IP 단독.
 *       이메일 단독 키는 쓰지 않는다(피해자 계정을 남이 묶어 두는 DoS).</li>
 *   <li>쌍: 5회 실패까지 지연 없음, 6회째 실패부터 다음 허용 시각을 1→2→4…초 뒤로(상한 60초). IP: 30회까지 없음, 그다음 같은 방식.
 *       마지막 실패 뒤 15분간 실패가 없으면 그 키는 초기화된다.</li>
 *   <li>허용 시각 전의 요청은 비밀번호를 평가하지 않고 같은 401 이며 계수하지 않는다(인코더 호출 0회, 키가 계정 존재와 무관해 존재가 드러나지 않음).</li>
 *   <li><b>판정은 키마다 원자적</b>이다: 한 번의 {@code compute} 안에서 허용 판정과 "실패로 먼저 기록(예약)"을 같이 한다. 동시에 보낸 요청
 *       N 개가 모두 판정을 통과해 bcrypt 를 N 번 도는 것을 막는다. 로그인이 성공하면 쌍 키는 지우고 IP 키는 예약만 되돌린다.</li>
 *   <li>인메모리, 표마다 최대 10,000개. 가득 차면 만료된 항목, 그래도 차 있으면 가장 오래된 항목부터 지운다(로그인은 열어 둔다).
 *       재시작하면 초기화된다(수용). 이메일 키는 프로세스마다 새로 만든 비밀키의 HMAC 이라 메모리에 원문이 없다.</li>
 *   <li>IP 는 {@code request.getRemoteAddr()}(프록시 전달 헤더는 127.0.0.1 에서만 신뢰, PR-1(b-1)). IPv4 매핑 IPv6 는 IPv4 로, IPv6 는 /64 단위.</li>
 * </ul>
 */
@Component
@Profile("!local")
class LoginAttemptLimiter {

    static final Duration QUIET_RESET = Duration.ofMinutes(15);
    static final int PAIR_FREE_FAILURES = 5;
    static final int IP_FREE_FAILURES = 30;
    static final Duration MAX_DELAY = Duration.ofSeconds(60);
    static final int MAX_ENTRIES = 10_000;

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(?:\\.\\d{1,3}){3}");
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9A-Fa-f:][0-9A-Fa-f:.]{1,44}");

    private final Clock clock;
    private final SecretKeySpec hmacKey;
    private final Table pairs = new Table(PAIR_FREE_FAILURES);
    private final Table ips = new Table(IP_FREE_FAILURES);

    LoginAttemptLimiter(Clock clock) {
        this.clock = clock;
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        this.hmacKey = new SecretKeySpec(key, "HmacSHA256");
    }

    /** 시도 하나. 거절이면 비밀번호를 평가하지 않는다. 허용이면 이미 실패로 기록돼 있으므로 성공했을 때만 {@link #succeeded()} 를 부른다. */
    final class Attempt {
        private final Reservation ip;
        private final Reservation pair;

        private Attempt(Reservation ip, Reservation pair) {
            this.ip = ip;
            this.pair = pair;
        }

        boolean allowed() {
            return ip != null;
        }

        void succeeded() {
            if (ip != null) {
                ips.release(ip);
            }
            if (pair != null) {
                pairs.map.remove(pair.key());
            }
        }
    }

    /** {@code canonicalEmail} 이 null 이면(정규화 실패) IP 키로만 계수한다. */
    Attempt tryAcquire(String canonicalEmail, String remoteAddr) {
        Instant now = clock.instant();
        String ip = ipKey(remoteAddr);
        Reservation ipReservation = ips.reserve(ip, now);
        if (ipReservation == null) {
            return new Attempt(null, null);
        }
        Reservation pairReservation = null;
        if (canonicalEmail != null) {
            pairReservation = pairs.reserve(hmac(canonicalEmail) + "|" + ip, now);
            if (pairReservation == null) {
                ips.release(ipReservation);
                return new Attempt(null, null);
            }
        }
        return new Attempt(ipReservation, pairReservation);
    }

    /** 시험용: 표를 비운다(같은 컨텍스트를 쓰는 시험끼리 카운터가 섞이지 않게). */
    void clear() {
        pairs.map.clear();
        ips.map.clear();
    }

    int trackedPairs() {
        return pairs.map.size();
    }

    int trackedIps() {
        return ips.map.size();
    }

    static Duration delayAfter(int failuresOverFree) {
        if (failuresOverFree <= 0) {
            return Duration.ZERO;
        }
        if (failuresOverFree > 7) { // 2^6 = 64초 > 상한
            return MAX_DELAY;
        }
        Duration d = Duration.ofSeconds(1L << (failuresOverFree - 1));
        return d.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : d;
    }

    private String hmac(String canonicalEmail) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(hmacKey);
            return HexFormat.of().formatHex(mac.doFinal(canonicalEmail.getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 을 쓸 수 없어요.", e);
        }
    }

    /** 이름 조회를 하지 않는다: 숫자 주소 모양일 때만 파싱한다. 그 밖의 값은 잘라서 그대로 키로 쓴다. */
    static String ipKey(String remoteAddr) {
        if (remoteAddr == null) {
            return "none";
        }
        if (IPV4.matcher(remoteAddr).matches()) {
            return remoteAddr;
        }
        if (remoteAddr.indexOf(':') >= 0 && IPV6_CHARS.matcher(remoteAddr).matches()) {
            try {
                InetAddress parsed = InetAddress.getByName(remoteAddr); // ':' 가 있는 숫자 표기는 이름 조회 없이 해석된다
                if (parsed instanceof Inet6Address) {
                    return "v6:" + HexFormat.of().formatHex(parsed.getAddress(), 0, 8);
                }
                return parsed.getHostAddress(); // ::ffff:a.b.c.d
            } catch (UnknownHostException e) {
                // 아래로
            }
        }
        return "other:" + (remoteAddr.length() > 64 ? remoteAddr.substring(0, 64) : remoteAddr);
    }

    private record Entry(int failures, Instant lastFailure, Instant allowedAt) {}

    /** {@code previous}: 예약 전 기록(없거나 만료면 null), {@code written}: 이 예약이 쓴 기록(되돌릴 때 그 사이 다른 기록이 있었는지 가리는 데 쓴다). */
    private record Reservation(String key, Entry previous, Entry written) {}

    private final class Table {
        final Map<String, Entry> map = new ConcurrentHashMap<>();
        final int freeFailures;

        Table(int freeFailures) {
            this.freeFailures = freeFailures;
        }

        /** 허용이면 실패 하나를 예약하고 되돌리기 정보를, 허용 시각 전이면 null 을 돌려준다(계수하지 않음). */
        Reservation reserve(String key, Instant now) {
            if (!map.containsKey(key) && map.size() >= MAX_ENTRIES) {
                evict(now);
            }
            Reservation[] out = new Reservation[1];
            map.compute(key, (k, current) -> {
                Entry e = current != null && now.isBefore(current.lastFailure().plus(QUIET_RESET)) ? current : null;
                if (e != null && now.isBefore(e.allowedAt())) {
                    return current; // 거절: 바꾸지 않는다
                }
                int failures = (e == null ? 0 : e.failures()) + 1;
                Entry written = new Entry(failures, now, now.plus(delayAfter(failures - freeFailures)));
                out[0] = new Reservation(k, e, written);
                return written;
            });
            return out[0];
        }

        /**
         * 예약 하나를 되돌린다(성공한 시도·쌍 거절). 그 사이 다른 기록이 없으면 예약 전 기록을 그대로 복원하고(마지막 실패 시각·허용 시각 포함),
         * 다른 시도가 그 뒤에 기록했으면 횟수만 하나 빼고 시각은 둔다(다른 시도가 만든 지연을 지우지 않는 엄격한 쪽).
         */
        void release(Reservation reservation) {
            map.computeIfPresent(reservation.key(), (k, e) -> {
                if (e == reservation.written()) {
                    return reservation.previous(); // null 이면 항목 제거
                }
                int failures = e.failures() - 1;
                return failures <= 0 ? null : new Entry(failures, e.lastFailure(), e.allowedAt());
            });
        }

        private void evict(Instant now) {
            map.entrySet().removeIf(en -> !now.isBefore(en.getValue().lastFailure().plus(QUIET_RESET)));
            for (int i = 0; i < 100 && map.size() >= MAX_ENTRIES; i++) { // 동시 삽입이 있어도 끝나게 횟수를 제한한다
                map.entrySet().stream().min((a, b) -> a.getValue().lastFailure().compareTo(b.getValue().lastFailure()))
                        .ifPresent(oldest -> map.remove(oldest.getKey(), oldest.getValue()));
            }
        }
    }
}
