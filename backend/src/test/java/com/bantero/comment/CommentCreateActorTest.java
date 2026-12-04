package com.bantero.comment;

import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 개발 사용자 actor 가 DB 에 없거나 AI 일 때 쓰기는 401 이다(CEO 2026-10-30). FK 위반 500 과 AI 명의 댓글 생성을 막는다. */
@ExtendWith(OutputCaptureExtension.class)
class CommentCreateActorTest {

    private static final String UNSEEDED = "00000000-0000-0000-0000-0000000000a9";
    private static final String AI_ID = "00000000-0000-0000-0000-0000000000a2"; // = DbFixtures.AI

    abstract static class Base extends DatabaseTest {
        @Autowired MockMvc mvc;

        @BeforeEach
        void seed() {
            db.baseline();
        }

        void assertRejected(CapturedOutput output, String actorId) throws Exception {
            mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"SENTINEL-본문\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
            assertThat(jdbc.sql("select count(*) from comments").query(Long.class).single()).isZero();
            assertThat(jdbc.sql("select count(*) from idempotency_requests").query(Long.class).single()).isZero();
            String log = output.getOut() + output.getErr();
            assertThat(log).contains("작성자 actor 가 DB 에 없거나 HUMAN 이 아니에요").doesNotContain(actorId).doesNotContain("SENTINEL");
        }
    }

    @Nested
    @AutoConfigureMockMvc
    @ActiveProfiles("local")
    @TestPropertySource(properties = "bantero.dev-user.id=" + UNSEEDED)
    class ActorNotSeeded extends Base {
        @Test
        @DisplayName("actors 에 개발 사용자가 없으면 500(FK 위반)이 아니라 401, 로그에는 사용자 ID·본문이 없다")
        void notSeeded(CapturedOutput output) throws Exception {
            assertRejected(output, UNSEEDED);
        }
    }

    @Nested
    @AutoConfigureMockMvc
    @ActiveProfiles("local")
    @TestPropertySource(properties = "bantero.dev-user.id=" + AI_ID)
    class ActorIsAi extends Base {
        @Test
        @DisplayName("개발 사용자 ID 가 AI actor 를 가리키면 AI 명의 댓글을 만들지 않고 401")
        void aiActor(CapturedOutput output) throws Exception {
            assertRejected(output, AI_ID);
        }
    }
}
