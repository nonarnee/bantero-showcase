// SPIKE ONLY — 실험용 코드이며 프로덕션 구현이 아니다. 패키지 구조, public 필드, 에러 처리는 의도적으로 단순화했다.
// 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
package spike;

import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SpikeTests {
    @Container @ServiceConnection
    static PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17.11");

    @Autowired EntityManager em;
    @Autowired CommentRepo repo;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @LocalServerPort int port;

    static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    static final UUID POST = UUID.fromString("00000000-0000-0000-0000-0000000000b1");

    static void f(String s) { System.out.println("FINDING: " + s); }

    @BeforeEach void seed() {
        jdbc.update("delete from idempotency_requests"); jdbc.update("delete from comments");
        jdbc.update("insert into actors(id,kind,display_name) values (?, 'HUMAN','u') on conflict do nothing", ACTOR);
        jdbc.update("insert into posts(id,author_id,title,category,body) values (?,?,'t','c','b') on conflict do nothing", POST, ACTOR);
    }

    Comment newComment(String body, Instant at) {
        Comment c = new Comment(); c.id = UUID.randomUUID(); c.postId = POST; c.authorId = ACTOR;
        c.body = body; c.status = "ACTIVE"; c.createdAt = at; return c;
    }

    @Test @Order(1) void flywayAndValidate() {
        Integer n = jdbc.queryForObject("select count(*) from flyway_schema_history", Integer.class);
        String v = jdbc.queryForObject("select version()", String.class);
        f("Flyway+ddl-auto=validate 컨텍스트 기동 성공. flyway_schema_history 행=" + n + ", " + v.substring(0, 30));
    }

    @Test @Order(2) void saveWithAssignedUuidIsMergeOrPersist() {
        Statistics st = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        long b1 = st.getPrepareStatementCount();
        tx.executeWithoutResult(s -> { repo.save(newComment("via-save", Instant.now())); em.flush(); });
        long saveStmts = st.getPrepareStatementCount() - b1;
        long b2 = st.getPrepareStatementCount();
        tx.executeWithoutResult(s -> { em.persist(newComment("via-persist", Instant.now())); em.flush(); });
        long persistStmts = st.getPrepareStatementCount() - b2;
        f("앱이 UUID를 직접 할당한 신규 엔티티: repository.save() prepared statements=" + saveStmts + " (2면 SELECT+INSERT=merge), em.persist()=" + persistStmts);
    }

    @Test @Order(3) void readOnlyAssociationMapping() {
        Comment root = newComment("root", Instant.parse("2026-01-01T00:00:00Z"));
        Comment reply = newComment("reply", Instant.parse("2026-01-01T00:00:01Z"));
        reply.rootCommentId = root.id; reply.replyToCommentId = root.id;
        tx.executeWithoutResult(s -> { em.persist(root); em.flush(); em.persist(reply); });
        tx.executeWithoutResult(s -> {
            Comment r = em.find(Comment.class, reply.id);
            boolean isProxy = r.replyTo instanceof org.hibernate.proxy.HibernateProxy;
            f("읽기 전용 @ManyToOne 중복 매핑: replyTo 프록시=" + isProxy + ", getter로 읽은 replyTo.body=" + r.replyTo.getBody() + " (public 필드 직접 접근 값=" + r.replyTo.body + " ← 프록시 필드는 null이므로 getter 필요), replyToCommentId=" + r.replyToCommentId);
        });
    }

    @Test @Order(4) void tupleComparisonHql() {
        for (int i = 0; i < 5; i++) { Comment c = newComment("r" + i, Instant.parse("2026-02-01T00:00:0" + i + "Z")); tx.executeWithoutResult(s -> em.persist(c)); }
        try {
            var list = em.createQuery("select c from Comment c where c.postId = :p and c.rootCommentId is null and (c.createdAt, c.id) > (:ts, :id) order by c.createdAt, c.id", Comment.class)
                .setParameter("p", POST).setParameter("ts", Instant.parse("2026-02-01T00:00:02Z")).setParameter("id", new UUID(0, 0)).setMaxResults(20).getResultList();
            f("HQL 튜플 비교 (c.createdAt, c.id) > (:ts, :id): 성공, 결과=" + list.size() + "건");
        } catch (Exception e) { f("HQL 튜플 비교 실패: " + e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage()).split("\n")[0]); }
        var or = em.createQuery("select c from Comment c where c.postId = :p and c.rootCommentId is null and (c.createdAt > :ts or (c.createdAt = :ts and c.id > :id)) order by c.createdAt, c.id", Comment.class)
            .setParameter("p", POST).setParameter("ts", Instant.parse("2026-02-01T00:00:02Z")).setParameter("id", new UUID(0, 0)).getResultList();
        f("HQL OR 형태 키셋: " + or.size() + "건");
    }

    @Test @Order(5) void instantPrecisionRoundTrip() {
        Instant micro = Instant.parse("2026-01-01T00:00:00.123456Z");
        Instant nanos = Instant.parse("2026-01-01T00:00:00.123456789Z");
        Comment a = newComment("micro", micro), b = newComment("nanos", nanos);
        tx.executeWithoutResult(s -> { em.persist(a); em.persist(b); });
        em.clear();
        f("Instant 왕복: micro 저장→" + em.find(Comment.class, a.id).createdAt + " / nanos(…123456789) 저장→" + em.find(Comment.class, b.id).createdAt);
        f("Instant.now() 정밀도 샘플: " + Instant.now());
    }

    String post(String json) throws Exception {
        var res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/echo"))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
        return res.statusCode() + " " + res.body();
    }

    @Test @Order(6) void jacksonJsonHandling() throws Exception {
        f("Jackson 3 응답(Instant 직렬화 포함): " + post("{\"body\":\"hi😀\"}"));
        f("Jackson 3 고립 서로게이트 JSON \\ud800 입력: " + post("{\"body\":\"a\\ud800b\"}"));
        f("Jackson 3 NUL JSON \\u0000 입력: " + post("{\"body\":\"a\\u0000b\"}"));
    }

    @Test @Order(7) void jdbcWithNulAndLoneSurrogate() {
        for (String[] t : new String[][]{{"NUL", "a\u0000b"}, {"lone-surrogate", "a\ud800b"}}) {
            try {
                tx.executeWithoutResult(s -> { Comment c = newComment(t[1], Instant.now()); em.persist(c); em.flush(); });
                String stored = jdbc.queryForObject("select body from comments where body like 'a%b' order by created_at desc limit 1", String.class);
                f(t[0] + " 저장: 성공, 저장된 값 코드유닛=" + stored.chars().mapToObj(x -> String.format("%04x", x)).toList());
            } catch (Exception e) { Throwable r = e; while (r.getCause() != null) r = r.getCause(); f(t[0] + " 저장: 실패 → " + r.getClass().getSimpleName() + ": " + r.getMessage().split("\n")[0]); }
        }
    }

    @Test @Order(8) void concurrentIdempotencyClaim() throws Exception {
        UUID key = UUID.randomUUID(); UUID c1 = UUID.randomUUID(), c2 = UUID.randomUUID();
        String claim = "insert into idempotency_requests(actor_id,key,request_hash,comment_id) values (?,?,?,?) on conflict (actor_id,key) do nothing";
        CountDownLatch aClaimed = new CountDownLatch(1);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        Future<Integer> a = ex.submit(() -> tx.execute(s -> {
            int n = jdbc.update(claim, ACTOR, key, new byte[]{1}, c1);
            Comment c = newComment("winner", Instant.now()); c.id = c1; em.persist(c); em.flush();
            aClaimed.countDown();
            try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            return n;
        }));
        aClaimed.await();
        long t0 = System.nanoTime();
        Future<Integer> b = ex.submit(() -> tx.execute(s -> jdbc.update(claim, ACTOR, key, new byte[]{1}, c2)));
        int nb = b.get(); long ms = (System.nanoTime() - t0) / 1_000_000; int na = a.get();
        UUID stored = jdbc.queryForObject("select comment_id from idempotency_requests where actor_id=? and key=?", UUID.class, ACTOR, key);
        f("JdbcTemplate에서 ON CONFLICT DO NOTHING: 선점자 영향 행=" + na + ", 후발자 영향 행=" + nb + "(0=충돌), 후발자 대기 " + ms + "ms, 저장된 comment_id==선점자? " + stored.equals(c1));
        ex.shutdown();
    }
}
