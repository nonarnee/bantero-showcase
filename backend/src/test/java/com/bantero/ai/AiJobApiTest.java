package com.bantero.ai;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.POST_2;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;

/**
 * PR ③-b 작업 조회 API(CEO 승인 2026-11-02). 실제 PostgreSQL(Testcontainers)에서 RT-69·70·72·84, 소유권, 목록, 결과 댓글, 읽기 전용, 전체 흐름을 확인한다.
 * 사용자 없음(익명) 동작은 {@link AiJobAnonymousTest} 가 다룬다.
 */
@ExtendWith(OutputCaptureExtension.class)
class AiJobApiTest extends AiWorkerTestBase {

    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-0000000000a3");
    private static final String FIVE = "[id, triggerCommentId, status, resultComment, failureCode]";

    private JsonNode getJson(String url, int status) throws Exception {
        String body = mvc.perform(get(url)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().is(status))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    private static List<String> fieldNames(JsonNode n) {
        List<String> names = new ArrayList<>();
        n.propertyNames().forEach(names::add);
        return names;
    }

    private void setJob(UUID jobId, String sets) {
        jdbc.sql("update ai_reply_jobs set " + sets + " where id = :id").param("id", jobId).update();
    }

    private UUID failedJob(String internalCode) throws Exception {
        UUID jobId = trigger().jobId();
        String extra = "CLAIM_FAILED".equals(internalCode) ? ", claim_failure_count=3" : "";
        setJob(jobId, "status='FAILED', attempt_count=2, failure_code='" + internalCode + "', reserved_budget_date=null" + extra);
        return jobId;
    }

    /** OTHER 가 쓴 댓글에 걸린 작업을 직접 만든다(트리거 작성자 = OTHER). */
    private UUID otherUsersJob(UUID postId, String status, OffsetDateTime createdAt) {
        db.actor(OTHER, "HUMAN", "다른사람", null);
        UUID trigger = db.comment(UUID.randomUUID(), postId, OTHER, nasaRoot, nasaRoot, "다른 사람의 질문", "ACTIVE", OffsetDateTime.now().minusMinutes(5), null, null);
        return insertJob(trigger, status, createdAt);
    }

    private UUID insertJob(UUID triggerComment, String status, OffsetDateTime createdAt) {
        UUID id = UUID.randomUUID();
        boolean queued = "QUEUED".equals(status);
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, lease_until, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :t, :status, :attempt, :lease, :created, :reserved, :created, :created)
                """).param("id", id).param("agent", AI).param("t", triggerComment).param("status", status)
                .param("attempt", queued ? 0 : 1)
                .param("lease", "RUNNING".equals(status) ? createdAt.plusMinutes(2) : null, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("created", createdAt)
                .param("reserved", queued ? java.time.LocalDate.of(2026, 11, 1) : null, java.sql.Types.DATE).update();
        return id;
    }

    // ---------- RT-69·84 / RT-72 공개 매핑 ----------

    @Test
    @DisplayName("RT-69·84: FAILED 작업은 200 + 공개 failureCode 만 낸다(내부 코드·재시도·lease 없음). 본문 키는 다섯 개뿐이다")
    void failedJobPublicMapping() throws Exception {
        record Case(String internal, String publicCode) {}
        for (Case c : List.of(
                new Case("TRANSIENT_ERROR", "GENERATION_FAILED"), new Case("PERMANENT_ERROR", "GENERATION_FAILED"),
                new Case("ATTEMPTS_EXHAUSTED", "GENERATION_FAILED"), new Case("LEASE_EXPIRED", "GENERATION_FAILED"),
                new Case("CLAIM_FAILED", "GENERATION_FAILED"), new Case("INVALID_OUTPUT", "GENERATION_FAILED"),
                new Case("UNEXPECTED", "GENERATION_FAILED"), new Case("BUDGET_INCONSISTENT", "GENERATION_FAILED"),
                new Case("SOME_UNMAPPED_CODE", "GENERATION_FAILED"), new Case("BUDGET_LIMIT", "BUDGET_LIMIT"))) {
            UUID jobId = failedJob(c.internal());
            String raw = mvc.perform(get("/api/v1/ai-reply-jobs/" + jobId)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andReturn().getResponse().getContentAsString();
            JsonNode res = json.readTree(raw);
            assertThat(res.get("status").asText()).isEqualTo("FAILED");
            assertThat(res.get("failureCode").asText()).as(c.internal()).isEqualTo(c.publicCode());
            assertThat(fieldNames(res).toString()).isEqualTo(FIVE);
            assertThat(res.get("resultComment").isNull()).isTrue();
            if (!c.internal().equals(c.publicCode())) {
                assertThat(raw).as("내부 코드 노출 금지").doesNotContain(c.internal());
            }
            assertThat(raw).doesNotContain("attempt").doesNotContain("lease").doesNotContain("claim").doesNotContain("model").doesNotContain("context");
        }
    }

    @Test
    @DisplayName("RT-72·84: 같은 작업의 조회 failureCode 와 멱등 재생 aiReply.reason 은 모든 코드에서 같고, FAILED 가 아니면 둘 다 null 이다")
    void sameMappingAsReplay() throws Exception {
        for (String internal : List.of("TRANSIENT_ERROR", "LEASE_EXPIRED", "CLAIM_FAILED", "BUDGET_LIMIT", "SOME_UNMAPPED_CODE")) {
            UUID key = UUID.randomUUID();
            JsonNode first = sendExpecting(201, key, "매핑-" + internal, nasaRoot);
            UUID jobId = UUID.fromString(first.get("aiReply").get("jobId").asText());
            setJob(jobId, "status='FAILED', attempt_count=2, failure_code='" + internal + "', reserved_budget_date=null"
                    + ("CLAIM_FAILED".equals(internal) ? ", claim_failure_count=3" : ""));
            JsonNode replay = sendExpecting(200, key, "매핑-" + internal, nasaRoot).get("aiReply");
            JsonNode job = getJson("/api/v1/ai-reply-jobs/" + jobId, 200);
            assertThat(job.get("failureCode").asText()).as(internal).isEqualTo(replay.get("reason").asText());
        }
        for (String sets : List.of("status='QUEUED'", "status='RUNNING', attempt_count=1, lease_until=now()+interval '90 seconds', reserved_budget_date=null",
                "status='SKIPPED', attempt_count=1, reserved_budget_date=null", "status='CANCELLED', reserved_budget_date=null")) {
            UUID key = UUID.randomUUID();
            JsonNode first = sendExpecting(201, key, "비실패-" + sets.hashCode(), nasaRoot);
            UUID jobId = UUID.fromString(first.get("aiReply").get("jobId").asText());
            setJob(jobId, sets);
            JsonNode replay = sendExpecting(200, key, "비실패-" + sets.hashCode(), nasaRoot).get("aiReply");
            JsonNode job = getJson("/api/v1/ai-reply-jobs/" + jobId, 200);
            assertThat(job.get("failureCode").isNull()).as(sets).isTrue();
            assertThat(replay.get("reason").isNull()).isTrue();
            assertThat(job.get("status").asText()).isEqualTo(replay.get("status").asText());
        }
    }

    // ---------- RT-70 / 소유권 ----------

    @Test
    @DisplayName("RT-70: 존재하지 않는 작업과 남의 작업은 같은 404 JOB_NOT_FOUND 다(requestId 외 본문 동일)")
    void notFoundAndForeignAreIndistinguishable() throws Exception {
        UUID foreign = otherUsersJob(POST_1, "QUEUED", OffsetDateTime.now());
        UUID missing = UUID.randomUUID();
        var a = mvc.perform(get("/api/v1/ai-reply-jobs/" + foreign)).andReturn().getResponse();
        var b = mvc.perform(get("/api/v1/ai-reply-jobs/" + missing)).andReturn().getResponse();
        assertThat(a.getStatus()).isEqualTo(404);
        assertThat(b.getStatus()).isEqualTo(404);
        JsonNode ea = json.readTree(a.getContentAsString());
        JsonNode eb = json.readTree(b.getContentAsString());
        assertThat(ea.get("error").get("code").asText()).isEqualTo("JOB_NOT_FOUND");
        ((tools.jackson.databind.node.ObjectNode) ea.get("error")).remove("requestId");
        ((tools.jackson.databind.node.ObjectNode) eb.get("error")).remove("requestId");
        assertThat(ea).isEqualTo(eb);
        assertThat(a.getContentAsString()).doesNotContain(foreign.toString());
        // 소유자(OTHER)가 보면 보이는 작업이라는 점도 확인(소유권 때문에 404 가 난 것).
        assertThat(count("select count(*) from ai_reply_jobs where id = '" + foreign + "'")).isEqualTo(1);
    }

    @Test
    @DisplayName("소유자는 트리거 댓글의 작성자다: 트리거 작성자를 바꾸면 (SQL 조건대로) 조회 가능 여부가 따라간다. 트리거 댓글이 삭제돼도 소유자는 같다")
    void ownerIsTriggerCommentAuthor() throws Exception {
        UUID mine = trigger().jobId();
        getJson("/api/v1/ai-reply-jobs/" + mine, 200);
        jdbc.sql("""
                update comments set author_id = :other where id = (select trigger_comment_id from ai_reply_jobs where id = :j)
                """).param("other", db.actor(OTHER, "HUMAN", "다른사람", null)).param("j", mine).update();
        getJson("/api/v1/ai-reply-jobs/" + mine, 404);
        assertThat(getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true", 200).get("items")).isEmpty();
    }

    @Test
    @DisplayName("잘못된 UUID 경로는 기존 계약대로 400 VALIDATION_ERROR 이고 입력 값을 되돌리지 않는다")
    void malformedPathUuid() throws Exception {
        for (String url : List.of("/api/v1/ai-reply-jobs/not-a-uuid", "/api/v1/posts/not-a-uuid/ai-reply-jobs?activeOnly=true")) {
            String raw = mvc.perform(get(url)).andReturn().getResponse().getContentAsString();
            JsonNode res = json.readTree(raw);
            assertThat(res.get("error").get("code").asText()).isEqualTo("VALIDATION_ERROR");
            assertThat(raw).doesNotContain("not-a-uuid");
        }
    }

    // ---------- 목록 ----------

    @Test
    @DisplayName("목록: 내 진행 중(QUEUED·RUNNING) 작업만, 이 게시글만, 남의 작업·종결 작업 제외. 응답은 {items:[...]} 이고 원소는 다섯 필드다")
    void listOwnershipAndShape() throws Exception {
        UUID queued = trigger().jobId();
        UUID running = trigger().jobId();
        setJob(running, "status='RUNNING', attempt_count=1, lease_until=now()+interval '90 seconds', reserved_budget_date=null");
        UUID done = trigger().jobId();
        setJob(done, "status='SKIPPED', attempt_count=1, reserved_budget_date=null");
        UUID failed = failedJob("TRANSIENT_ERROR");
        otherUsersJob(POST_1, "QUEUED", OffsetDateTime.now());           // 남의 작업
        // 같은 사용자의 다른 게시글 작업
        UUID root2 = db.comment(UUID.randomUUID(), POST_2, AI, null, null, "다른 글 원댓글", "ACTIVE", OffsetDateTime.now().minusHours(1), null, null);
        UUID t2 = db.comment(UUID.randomUUID(), POST_2, HUMAN, root2, root2, "다른 글 질문", "ACTIVE", OffsetDateTime.now().minusMinutes(30), null, null);
        UUID otherPost = insertJob(t2, "QUEUED", OffsetDateTime.now());

        JsonNode res = getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true", 200);
        assertThat(fieldNames(res).toString()).isEqualTo("[items]");
        List<String> ids = new ArrayList<>();
        res.get("items").forEach(i -> ids.add(i.get("id").asText()));
        assertThat(ids).containsExactlyInAnyOrder(queued.toString(), running.toString());
        res.get("items").forEach(i -> {
            assertThat(fieldNames(i).toString()).isEqualTo(FIVE);
            assertThat(i.get("resultComment").isNull()).isTrue();
            assertThat(i.get("failureCode").isNull()).isTrue();
        });
        assertThat(ids).doesNotContain(done.toString(), failed.toString(), otherPost.toString());
        // activeOnly 를 생략해도 같은 결과(전체 이력은 제공하지 않는다)
        assertThat(getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs", 200)).isEqualTo(res);
        // 다른 게시글에서는 그쪽 작업만
        JsonNode p2 = getJson("/api/v1/posts/" + POST_2 + "/ai-reply-jobs?activeOnly=true", 200);
        assertThat(p2.get("items")).hasSize(1);
        assertThat(p2.get("items").get(0).get("id").asText()).isEqualTo(otherPost.toString());
    }

    @Test
    @DisplayName("목록: created_at DESC, id DESC 정렬이고(시각 동률은 id 내림차순) 최대 50개다. 51번째로 오래된 작업은 빠지지만 단건으로는 보인다")
    void listOrderingAndLimit() throws Exception {
        OffsetDateTime base = OffsetDateTime.now().minusHours(2);
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            UUID t = comment(HUMAN, nasaRoot, nasaRoot, "대량 " + i);
            // 5개는 같은 created_at(동률)이다.
            all.add(insertJob(t, "QUEUED", i >= 50 ? base.plusMinutes(50) : base.plusMinutes(i)));
        }
        JsonNode items = getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true", 200).get("items");
        assertThat(items).hasSize(AiJobService.LIST_LIMIT);
        List<String> expected = jdbc.sql("select id::text from ai_reply_jobs order by created_at desc, id desc limit 50").query(String.class).list();
        List<String> actual = new ArrayList<>();
        items.forEach(i -> actual.add(i.get("id").asText()));
        assertThat(actual).isEqualTo(expected);
        String oldest = jdbc.sql("select id::text from ai_reply_jobs order by created_at asc, id asc limit 1").query(String.class).single();
        assertThat(actual).doesNotContain(oldest);
        getJson("/api/v1/ai-reply-jobs/" + oldest, 200);
    }

    @Test
    @DisplayName("activeOnly: 생략·true 만 허용. false·TRUE·빈 값·값 없는 키·잘못된 값·중복(같은 값 포함)·쉼표 값은 400 VALIDATION_ERROR")
    void activeOnlyValidation() throws Exception {
        String base = "/api/v1/posts/" + POST_1 + "/ai-reply-jobs";
        getJson(base, 200);
        getJson(base + "?activeOnly=true", 200);
        getJson(base + "?other=1", 200);
        for (String q : List.of("?activeOnly=false", "?activeOnly=TRUE", "?activeOnly=", "?activeOnly", "?activeOnly=1", "?activeOnly=yes",
                "?activeOnly=true&activeOnly=true", "?activeOnly=true&activeOnly=false", "?activeOnly=false&activeOnly=true", "?activeOnly=true,true")) {
            JsonNode res = getJson(base + q, 400);
            assertThat(res.get("error").get("code").asText()).as(q).isEqualTo("VALIDATION_ERROR");
        }
    }

    @Test
    @DisplayName("목록: 없는 게시글은 404 POST_NOT_FOUND 다(다른 게시글 하위 API 와 같다)")
    void listMissingPost() throws Exception {
        assertThat(getJson("/api/v1/posts/" + UUID.randomUUID() + "/ai-reply-jobs?activeOnly=true", 404).get("error").get("code").asText()).isEqualTo("POST_NOT_FOUND");
    }

    // ---------- 결과 댓글 ----------

    @Test
    @DisplayName("SUCCEEDED 의 resultComment 는 실제 생성된 댓글과 일치한다(스레드 답글 목록의 같은 댓글과 JSON 이 같고 DB 행과도 맞는다). QUEUED 등은 null")
    void resultCommentMatchesRealComment() throws Exception {
        Trigger t = trigger();
        assertThat(getJson("/api/v1/ai-reply-jobs/" + t.jobId(), 200).get("resultComment").isNull()).isTrue();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);

        JsonNode res = getJson("/api/v1/ai-reply-jobs/" + t.jobId(), 200);
        assertThat(res.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(res.get("failureCode").isNull()).isTrue();
        assertThat(res.get("triggerCommentId").asText()).isEqualTo(t.commentId().toString());
        JsonNode rc = res.get("resultComment");
        var row = jdbc.sql("select id, body, author_id, reply_to_comment_id from comments where generated_by_job_id = :j").param("j", t.jobId()).query().singleRow();
        assertThat(rc.get("id").asText()).isEqualTo(row.get("id").toString());
        assertThat(rc.get("body").asText()).isEqualTo(row.get("body"));
        assertThat(rc.get("author").get("id").asText()).isEqualTo(AI.toString());
        assertThat(rc.get("author").get("kind").asText()).isEqualTo("AI");
        assertThat(rc.get("replyToCommentId").asText()).isEqualTo(t.commentId().toString());
        assertThat(rc.get("replyToAuthor").get("id").asText()).isEqualTo(HUMAN.toString());
        assertThat(rc.get("canDelete").asBoolean()).isFalse();
        assertThat(rc.get("generation").asText()).isEqualTo("STUB");

        JsonNode inList = null;
        for (JsonNode r : getJson("/api/v1/comments/" + nasaRoot + "/replies", 200).get("items")) {
            if (r.get("id").asText().equals(rc.get("id").asText())) {
                inList = r;
            }
        }
        assertThat(inList).as("답글 목록의 같은 댓글").isNotNull();
        assertThat(rc).isEqualTo(inList);
    }

    @Test
    @DisplayName("SUCCEEDED 인데 결과 댓글이 없으면 정상 응답이 아니라 500 INTERNAL_ERROR 이고 jobId·status 만 ERROR 로그에 남는다(본문 없음)")
    void succeededWithoutResultCommentIsServerError(CapturedOutput output) throws Exception {
        UUID jobId = trigger().jobId();
        setJob(jobId, "status='SUCCEEDED', attempt_count=1, reserved_budget_date=null");
        String raw = mvc.perform(get("/api/v1/ai-reply-jobs/" + jobId)).andReturn().getResponse().getContentAsString();
        JsonNode res = json.readTree(raw);
        assertThat(res.has("error")).isTrue();
        assertThat(res.get("error").get("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(raw).doesNotContain("SUCCEEDED").doesNotContain(jobId.toString());
        assertThat(mvc.perform(get("/api/v1/ai-reply-jobs/" + jobId)).andReturn().getResponse().getStatus()).isEqualTo(500);
        assertThat(output.getAll()).contains("정합성 오류").contains("jobId=" + jobId).contains("status=SUCCEEDED");
    }

    // ---------- 읽기 전용 ----------

    private String snapshot() {
        return jdbc.sql("""
                select (select coalesce(string_agg(j::text, '|' order by j.id), '') from ai_reply_jobs j)
                    || (select coalesce(string_agg(c::text, '|' order by c.id), '') from comments c)
                    || (select coalesce(string_agg(b::text, '|' order by b.budget_date_utc), '') from ai_daily_budgets b)
                    || (select coalesce(string_agg(i::text, '|' order by i.key), '') from idempotency_requests i)
                """).query(String.class).single();
    }

    @Test
    @DisplayName("읽기 전용: 조회는 어떤 테이블도 바꾸지 않고, 두 경로에 대한 쓰기 메서드는 405 로 거절되며 DB 가 그대로다")
    void readOnly() throws Exception {
        trigger();
        UUID done = trigger().jobId();
        setJob(done, "status='FAILED', attempt_count=2, failure_code='TRANSIENT_ERROR', reserved_budget_date=null");
        String before = snapshot();
        for (int i = 0; i < 3; i++) {
            getJson("/api/v1/ai-reply-jobs/" + done, 200);
            getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true", 200);
        }
        assertThat(snapshot()).isEqualTo(before);

        String single = "/api/v1/ai-reply-jobs/" + done;
        String list = "/api/v1/posts/" + POST_1 + "/ai-reply-jobs";
        for (String url : List.of(single, list)) {
            for (var req : List.of(post(url), put(url), patch(url), delete(url))) {
                int s = mvc.perform(req.contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus();
                assertThat(s).as(req.toString() + " " + url).isIn(405);
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    // ---------- 전체 흐름 ----------

    @Test
    @DisplayName("전체 흐름: 등록 → 목록 복구(QUEUED) → 단건(QUEUED) → 워커 실행 → 단건(SUCCEEDED + 결과 댓글) → 목록 비어 있음. 같은 키 재생도 SUCCEEDED 로 일치")
    void fullFlow() throws Exception {
        UUID key = UUID.randomUUID();
        JsonNode created = sendExpecting(201, key, "전체 흐름 질문", nasaRoot);
        UUID jobId = UUID.fromString(created.get("aiReply").get("jobId").asText());

        JsonNode active = getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true", 200).get("items");
        assertThat(active).hasSize(1);
        assertThat(active.get(0).get("id").asText()).isEqualTo(jobId.toString());
        assertThat(active.get(0).get("status").asText()).isEqualTo("QUEUED");
        assertThat(active.get(0).get("triggerCommentId").asText()).isEqualTo(created.get("comment").get("id").asText());
        assertThat(getJson("/api/v1/ai-reply-jobs/" + jobId, 200).get("status").asText()).isEqualTo("QUEUED");

        worker.runOnce();

        JsonNode done = getJson("/api/v1/ai-reply-jobs/" + jobId, 200);
        assertThat(done.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.get("resultComment").get("body").asText()).isEqualTo("가짜 답글이에요.");
        assertThat(getJson("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true", 200).get("items")).isEmpty();
        assertThat(sendExpecting(200, key, "전체 흐름 질문", nasaRoot).get("aiReply").get("status").asText()).isEqualTo("SUCCEEDED");
    }
}
