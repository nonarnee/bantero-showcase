package com.bantero.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * local 시드(계약 §6·§7, RT-24 시드 경로). 러너는 컨텍스트가 뜰 때도 한 번 돌지만 {@link DatabaseTest} 가 매 테스트 전에 TRUNCATE 하므로,
 * 각 테스트는 빈 DB 에서 {@link LocalSeeder#seed()} 를 직접 호출해 시작한다.
 */
@AutoConfigureMockMvc
@ActiveProfiles("local")
class LocalSeederTest extends DatabaseTest {

    @Autowired LocalSeeder seeder;
    @Autowired MockMvc mvc;
    @Value("${bantero.dev-user.id}") UUID devUserId;

    private static UUID comment(String id) {
        return SeedData.idOf("comment:" + id);
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private Map<String, String> snapshot() {
        return jdbc.sql("select seed_key, status || '|' || coalesce(body, '<null>') || '|' || created_at || '|' || coalesce(deleted_at::text, '') as v from comments")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getString(2))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Map<String, Instant> times() {
        return jdbc.sql("select seed_key, created_at from comments")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getObject(2, java.time.OffsetDateTime.class).toInstant())).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    @Test
    @DisplayName("시드: 작성자 5명·게시글 1개·댓글 21개, 개발 사용자 주말감자는 설정의 id, 게시글은 샘플 표기를 DB 에 저장한다")
    void seedsExpectedRows() {
        seeder.seed();
        assertThat(count("select count(*) from actors")).isEqualTo(5);
        assertThat(count("select count(*) from posts")).isEqualTo(1);
        assertThat(count("select count(*) from comments")).isEqualTo(21);
        assertThat(jdbc.sql("select kind from actors where id = :id and seed_key = 'actor:weekend-potato'").param("id", devUserId).query(String.class).single())
                .isEqualTo("HUMAN");
        assertThat(count("select count(*) from actors where kind = 'AI'")).isEqualTo(2);
        var post = jdbc.sql("select is_sample, source_label, category, author_id from posts").query((rs, n) ->
                List.of(rs.getBoolean(1), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class))).single();
        assertThat(post).containsExactly(true, "디자인 샘플 · 실제 기사가 아닙니다", "취미·기기", devUserId);
    }

    @Test
    @DisplayName("멱등: 두 번 실행해도 행 수와 모든 행의 상태·본문·시각이 같다")
    void seedingTwiceChangesNothing() {
        seeder.seed();
        Map<String, String> first = snapshot();
        seeder.seed();
        assertThat(snapshot()).isEqualTo(first);
        assertThat(count("select count(*) from actors")).isEqualTo(5);
        assertThat(count("select count(*) from posts")).isEqualTo(1);
    }

    @Test
    @DisplayName("삭제 댓글(c15 원댓글, c19 중간 부모)은 처음부터 DELETED·body NULL·deleted_at 이고 재실행해도 되돌아가지 않는다. 자식은 유지된다")
    void deletedCommentsStayDeleted() {
        seeder.seed();
        seeder.seed();
        assertThat(count("select count(*) from comments where status = 'DELETED' and body is null and deleted_at is not null")).isEqualTo(2);
        assertThat(jdbc.sql("select seed_key from comments where status = 'DELETED' order by seed_key").query(String.class).list())
                .containsExactly("comment:c15", "comment:c19");
        assertThat(count("select count(*) from comments where seed_key in ('comment:c16','comment:c20') and status = 'ACTIVE'")).isEqualTo(2);
    }

    @Test
    @DisplayName("사용자가 지운 시드 댓글은 재실행이 되살리지 않는다(ON CONFLICT DO NOTHING)")
    void userDeletionSurvivesReseed() {
        seeder.seed();
        jdbc.sql("update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where seed_key = 'comment:c1'").update();
        seeder.seed();
        assertThat(jdbc.sql("select status from comments where seed_key = 'comment:c1'").query(String.class).single()).isEqualTo("DELETED");
    }

    @Test
    @DisplayName("RT-24 시드 경로: 모든 답글의 created_at 이 부모보다 엄격히 크고 루트·부모 관계가 목업과 같다(c21 은 깊이 6: c9→…→c14→c21)")
    void repliesAreAfterParentsAndShapeMatchesMock() {
        seeder.seed();
        assertThat(count("select count(*) from comments c join comments p on p.id = c.reply_to_comment_id where c.created_at <= p.created_at")).isZero();
        assertThat(count("select count(*) from comments where root_comment_id is null")).isEqualTo(5);
        assertThat(jdbc.sql("select seed_key from comments where root_comment_id is null order by created_at").query(String.class).list())
                .containsExactly("comment:c1", "comment:c6", "comment:c9", "comment:c15", "comment:c18");
        var c21 = jdbc.sql("select root_comment_id, reply_to_comment_id from comments where seed_key = 'comment:c21'")
                .query((rs, n) -> List.of(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).single();
        assertThat(c21).containsExactly(comment("c9"), comment("c14"));
        assertThat(count("select count(*) from comments where root_comment_id = '" + comment("c9") + "'")).isEqualTo(6);
    }

    @Test
    @DisplayName("부분 시드 안정성: 댓글만 지우고 다시 실행해도 시각이 같다(기준이 실행 시각이 아니라 DB 에 있는 시드 게시글의 created_at)")
    void timesAreStableAcrossPartialReseed() {
        seeder.seed();
        Map<String, Instant> first = times();
        jdbc.sql("delete from comments").update();
        seeder.seed();
        assertThat(times()).isEqualTo(first);
    }

    @Test
    @DisplayName("부분 시드에서 부모가 미래여도 자식은 부모보다 엄격히 늦다(GREATEST 가 실제로 쓰이는 경우)")
    void greatestKeepsChildAfterFutureParent() {
        seeder.seed();
        // c1 만 미래로 옮기고 자식(c2, c5)만 지운 뒤 재실행 → 자식은 새로 계산된 오프셋이 아니라 부모 + 1µs 이상이어야 한다.
        jdbc.sql("delete from comments where seed_key in ('comment:c2','comment:c3','comment:c4','comment:c5')").update();
        jdbc.sql("update comments set created_at = now() + interval '1 hour' where seed_key = 'comment:c1'").update();
        seeder.seed();
        assertThat(count("select count(*) from comments c join comments p on p.id = c.reply_to_comment_id where c.created_at <= p.created_at")).isZero();
        assertThat(count("select count(*) from comments where seed_key = 'comment:c2' and created_at = (select created_at + interval '1 microsecond' from comments where seed_key = 'comment:c1')")).isEqualTo(1);
    }

    @Test
    @DisplayName("읽기 API 로 보면 목업과 같은 모양이다: 원댓글 5개(삭제 자리표시자 포함), c9 스레드 답글 6개, 삭제 원댓글의 본문·canDelete")
    void readApisMatchMockShape() throws Exception {
        seeder.seed();
        mvcThreads()
                .andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.items[0].root.id").value(comment("c1").toString()))
                .andExpect(jsonPath("$.items[0].root.author.kind").value("AI"))
                .andExpect(jsonPath("$.items[0].replyCount").value(4))
                .andExpect(jsonPath("$.items[2].root.id").value(comment("c9").toString()))
                .andExpect(jsonPath("$.items[2].replyCount").value(6))
                .andExpect(jsonPath("$.items[3].root.id").value(comment("c15").toString()))
                .andExpect(jsonPath("$.items[3].root.status").value("DELETED"))
                .andExpect(jsonPath("$.items[3].root.body").doesNotExist())
                .andExpect(jsonPath("$.items[3].root.canDelete").value(false))
                .andExpect(jsonPath("$.items[3].replyCount").value(2))
                .andExpect(jsonPath("$.items[4].replies[0].status").value("DELETED"));
        mvc.perform(get("/api/v1/posts/" + SeedData.idOf(SeedData.POST_KEY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isSample").value(true))
                .andExpect(jsonPath("$.source").doesNotExist())
                .andExpect(jsonPath("$.commentCounts.total").value(19))
                .andExpect(jsonPath("$.threadCounts.all").value(5));
    }

    private org.springframework.test.web.servlet.ResultActions mvcThreads() throws Exception {
        return mvc.perform(get("/api/v1/posts/" + SeedData.idOf(SeedData.POST_KEY) + "/threads")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("개발 사용자 id 를 이미 AI 나 시드 키 없는 actor 가 쓰고 있으면 조용히 넘기지 않고 중단한다")
    void failsWhenDevUserIdIsTaken() {
        db.actor(devUserId, "AI", "누군가", null);
        assertThatThrownBy(() -> seeder.seed()).isInstanceOf(IllegalStateException.class).hasMessageContaining("bantero.dev-user.id");
        assertThat(count("select count(*) from posts")).isZero();
    }

    @Test
    @DisplayName("개발 사용자 id 를 HUMAN 이지만 시드 키가 없는 actor 가 쓰고 있어도 중단한다")
    void failsWhenDevUserIdIsHumanWithoutSeedKey() {
        db.actor(devUserId, "HUMAN", "수동으로 만든 사람", null);
        assertThatThrownBy(() -> seeder.seed()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("설정의 개발 사용자 id 를 바꾼 뒤 예전 DB 에 시드하면 중단한다(그대로 두면 개발 사용자 쓰기가 401 이 된다)")
    void failsWhenDevUserIdChanged() {
        db.actor(UUID.randomUUID(), "HUMAN", "예전 주말감자", "actor:weekend-potato");
        assertThatThrownBy(() -> seeder.seed()).isInstanceOf(IllegalStateException.class).hasMessageContaining("초기화");
    }

    @Test
    @DisplayName("트랜잭션: 시드 중간에 실패(행 수 불일치)하면 이미 넣은 actors·posts·comments 가 모두 롤백된다")
    void failureRollsBackEverything() {
        // 다른 seed_key 의 게시글이 이미 있으면 시드 끝의 posts 행 수 검증(기대 1)이 실패한다 — 그 전에 actors·post·comments 가 삽입된 상태다.
        UUID author = db.actor(UUID.randomUUID(), "HUMAN", "다른 사람", null);
        db.post(UUID.randomUUID(), author, "post:other");
        assertThatThrownBy(() -> seeder.seed()).isInstanceOf(IllegalStateException.class).hasMessageContaining("posts");
        assertThat(count("select count(*) from actors")).as("시드 actors 롤백, 수동 actor 1개만").isEqualTo(1);
        assertThat(count("select count(*) from posts")).as("수동 게시글 1개만").isEqualTo(1);
        assertThat(count("select count(*) from comments")).as("시드 댓글 롤백").isZero();
    }
}
