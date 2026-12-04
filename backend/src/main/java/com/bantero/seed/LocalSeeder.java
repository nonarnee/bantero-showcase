package com.bantero.seed;

import com.bantero.auth.CurrentUserProvider;
import com.bantero.seed.SeedData.SeedActor;
import com.bantero.seed.SeedData.SeedComment;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * local 프로파일 개발 시드(계약 §6·§7, IMPLEMENTATION-v01.md §4). 반복 실행해도 안전하다: 모든 INSERT 는 {@code ON CONFLICT (seed_key) DO NOTHING} 이라
 * 이미 있는 행(사용자가 지운 댓글 포함)은 건드리지 않는다. 운영 쓰기 경로({@code CommentRepository})와 SQL 을 공유하지 않는다 — 시드는 seed_key·삭제 상태·
 * 고정 시각이 필요하고, 운영 쓰기 SQL 을 시드용으로 넓히면 이미 시험된 경로가 바뀐다.
 *
 * <p><b>시각</b>: 시드 게시글은 처음 만들 때 {@code 분 단위 실행 시각 - 300분}, 이후 모든 댓글은 <b>DB 에 있는 그 게시글의 created_at</b> 에서 목업 오프셋을 더한 값이다.
 * 그래서 재실행(부분 시드 포함)해도 형제 순서가 목업과 같다. 답글은 운영 규칙과 같게 {@code GREATEST(…, 부모 + 1µs)} 로 부모보다 엄격히 늦다(ADR 0005).
 * 삭제된 댓글(c15, c19)은 처음부터 DELETED·body NULL·deleted_at 으로 넣는다(재실행이 상태를 되돌릴 수 없다).
 *
 * <p>개발 사용자 id 는 {@link CurrentUserProvider} 로 얻는다. 그래서 {@code DevUserGuard} 를 통과한 제공자 빈이 없으면 이 빈은 만들어지지 않는다.
 * 가드는 DB 대상을 검사하지 않으므로(프로파일·루프백 바인딩만 본다) 시드 대상 DB 호스트를 로그에 남긴다.
 */
@Component
@Profile("local")
public class LocalSeeder {

    private static final Logger log = LoggerFactory.getLogger(LocalSeeder.class);

    private static final String INSERT_ACTOR =
            "insert into actors (id, kind, display_name, seed_key) values (:id, :kind, :name, :key) on conflict (seed_key) do nothing";

    private static final String INSERT_POST = """
            insert into posts (id, author_id, title, category, body, source_label, source_summary, is_sample, created_at, seed_key)
            select :id, a.id, :title, :category, :body, :label, :summary, true,
                   date_trunc('minute', now()) - interval '1 minute' * :age, :key
            from actors a where a.seed_key = :author
            on conflict (seed_key) do nothing
            """;

    private final JdbcClient jdbc;
    private final CurrentUserProvider users;
    private final DataSource dataSource;

    public LocalSeeder(JdbcClient jdbc, CurrentUserProvider users, DataSource dataSource) {
        this.jdbc = jdbc;
        this.users = users;
        this.dataSource = dataSource;
    }

    @Transactional
    public void seed() {
        UUID devUserId = users.requireActorId();
        log.info("로컬 시드를 시작해요(대상 DB 호스트: {}).", dbHost());

        requireDevUserIdFree(devUserId);
        for (SeedActor actor : SeedData.ACTORS) {
            UUID id = SeedData.DEV_USER_ACTOR.equals(actor.key()) ? devUserId : SeedData.idOf(actor.key());
            jdbc.sql(INSERT_ACTOR).param("id", id).param("kind", actor.kind()).param("name", actor.name()).param("key", actor.key()).update();
        }
        requireDevUserIsSeeded(devUserId);

        jdbc.sql(INSERT_POST)
                .param("id", SeedData.idOf(SeedData.POST_KEY)).param("title", SeedData.POST_TITLE).param("category", SeedData.POST_CATEGORY)
                .param("body", SeedData.POST_BODY).param("label", SeedData.SOURCE_LABEL).param("summary", SeedData.SOURCE_SUMMARY)
                .param("age", SeedData.POST_AGE_MINUTES).param("key", SeedData.POST_KEY).param("author", SeedData.DEV_USER_ACTOR)
                .update();

        for (SeedComment comment : SeedData.COMMENTS) {
            insertComment(comment);
        }
        verifyCounts();
        log.info("로컬 시드 완료. 시드 게시글 id: {}", SeedData.idOf(SeedData.POST_KEY));
    }

    private void insertComment(SeedComment c) {
        boolean deleted = c.deleted();
        boolean reply = c.parentKey() != null;
        String body = deleted ? "cast(null as text)" : ":body";
        String status = deleted ? "'DELETED'" : "'ACTIVE'";
        String deletedAt = deleted ? "t.at + interval '1 minute'" : "cast(null as timestamptz)";
        String sql;
        if (reply) {
            sql = """
                    insert into comments (id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, deleted_at, seed_key)
                    select :id, par.post_id, a.id, coalesce(par.root_comment_id, par.id), par.id, %s, %s, t.at, %s, :key
                    from comments par
                    join posts p on p.id = par.post_id
                    join actors a on a.seed_key = :author
                    cross join lateral (select greatest(p.created_at + interval '1 minute' * :offset,
                                                        par.created_at + interval '1 microsecond') as at) t
                    where par.seed_key = :parent
                    on conflict (seed_key) do nothing
                    """.formatted(body, status, deletedAt);
        } else {
            sql = """
                    insert into comments (id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, deleted_at, seed_key)
                    select :id, p.id, a.id, cast(null as uuid), cast(null as uuid), %s, %s, t.at, %s, :key
                    from posts p
                    join actors a on a.seed_key = :author
                    cross join lateral (select p.created_at + interval '1 minute' * :offset as at) t
                    where p.seed_key = :post
                    on conflict (seed_key) do nothing
                    """.formatted(body, status, deletedAt);
        }
        var statement = jdbc.sql(sql)
                .param("id", SeedData.idOf(c.key())).param("key", c.key()).param("author", c.authorKey())
                .param("offset", SeedData.FIRST_COMMENT_GAP_MINUTES + c.minute());
        if (!deleted) {
            statement = statement.param("body", c.body());
        }
        statement = reply ? statement.param("parent", c.parentKey()) : statement.param("post", SeedData.POST_KEY);
        statement.update();
    }

    /** 개발 사용자 id 를 이미 다른 actor(수동 INSERT, AI 등)가 쓰고 있으면 조용히 넘기지 않고 중단한다. */
    private void requireDevUserIdFree(UUID devUserId) {
        jdbc.sql("select kind, seed_key from actors where id = :id").param("id", devUserId)
                .query((rs, n) -> new String[] {rs.getString("kind"), rs.getString("seed_key")})
                .optional()
                .ifPresent(row -> {
                    if (!"HUMAN".equals(row[0]) || !SeedData.DEV_USER_ACTOR.equals(row[1])) {
                        throw new IllegalStateException("bantero.dev-user.id 의 actor 가 이미 있지만 시드가 만든 HUMAN 개발 사용자가 아니에요. "
                                + "로컬 DB 를 초기화하거나 bantero.dev-user.id 를 바꿔 주세요.");
                    }
                });
    }

    /** 시드가 만든 주말감자 actor 의 id 가 현재 설정과 같아야 한다(설정을 바꾼 뒤 예전 DB 에 시드하면 개발 사용자가 쓰기에서 401 이 된다). */
    private void requireDevUserIsSeeded(UUID devUserId) {
        Long ok = jdbc.sql("select count(*) from actors where id = :id and seed_key = :key and kind = 'HUMAN'")
                .param("id", devUserId).param("key", SeedData.DEV_USER_ACTOR).query(Long.class).single();
        if (ok != 1) {
            throw new IllegalStateException("시드한 주말감자 actor 의 id 가 bantero.dev-user.id 와 달라요. 설정을 바꿨다면 로컬 DB 를 초기화해 주세요.");
        }
    }

    /** 부모 시드 키 오타·삽입 순서 오류는 INSERT … SELECT 가 오류 없이 0행이 되므로 끝에서 개수로 잡는다. */
    private void verifyCounts() {
        check("actors", "actor:%", SeedData.ACTORS.size());
        check("posts", "post:%", 1);
        check("comments", "comment:%", SeedData.COMMENTS.size());
    }

    private void check(String table, String keyPattern, int expected) {
        Long actual = jdbc.sql("select count(*) from " + table + " where seed_key like :p").param("p", keyPattern).query(Long.class).single();
        if (actual != expected) {
            throw new IllegalStateException("시드 행 수가 달라요: " + table + " 기대 " + expected + ", 실제 " + actual);
        }
    }

    private String dbHost() {
        try (var connection = dataSource.getConnection()) {
            String url = connection.getMetaData().getURL();
            var matcher = java.util.regex.Pattern.compile("^jdbc:postgresql://([^:/?]+)").matcher(url == null ? "" : url);
            return matcher.find() ? matcher.group(1) : "알 수 없음";
        } catch (Exception e) {
            return "알 수 없음";
        }
    }
}
