package com.bantero.thread;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 설정 오류: 개발 사용자 ID 가 AI actor 의 ID 와 같아도 AI 댓글은 삭제할 수 없다(canDelete 는 작성자 kind=HUMAN 을 요구한다). */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a2") // = DbFixtures.AI
class CanDeleteMisconfigTest extends DatabaseTest {

    @Autowired MockMvc mvc;

    @BeforeEach
    void seed() {
        db.baseline();
    }

    @Test
    @DisplayName("개발 사용자 ID 가 AI 의 ID 와 같아도 AI 댓글은 canDelete=false, 사람 댓글도 false")
    void aiIdMisconfigured() throws Exception {
        UUID aiRoot = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "AI 원댓글", "ACTIVE", T0.plusSeconds(1), null, null);
        db.comment(UUID.randomUUID(), POST_1, HUMAN, aiRoot, aiRoot, "사람 답글", "ACTIVE", T0.plusSeconds(2), null, null);
        mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].root.author.kind").value("AI"))
                .andExpect(jsonPath("$.items[0].root.canDelete").value(false))
                .andExpect(jsonPath("$.items[0].replies[0].canDelete").value(false));
        mvc.perform(get("/api/v1/comments/" + aiRoot + "/replies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].canDelete").value(false));
    }
}
