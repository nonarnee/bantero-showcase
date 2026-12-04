package com.bantero.thread;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.auth.CurrentUserProvider;
import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** local 이 아닐 때(프로파일 없음): 사용자가 없어 canDelete 는 항상 false 이고 읽기 API 는 정상 동작한다(fail-closed, CEO 2026-10-29). */
@AutoConfigureMockMvc
class CanDeleteFailClosedTest extends DatabaseTest {

    @Autowired MockMvc mvc;
    @Autowired CurrentUserProvider currentUser;

    @BeforeEach
    void seed() {
        db.baseline();
    }

    @Test
    @DisplayName("프로파일이 없으면 현재 사용자가 없다")
    void noCurrentUser() {
        assertThat(currentUser.currentActorId()).isEmpty();
    }

    @Test
    @DisplayName("사람이 쓴 ACTIVE 댓글도 canDelete=false, 헤더로 사칭해도 동일, 읽기 API 는 200")
    void everythingIsFalse() throws Exception {
        UUID root = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "원댓글", "ACTIVE", T0.plusSeconds(1), null, null);
        db.comment(UUID.randomUUID(), POST_1, HUMAN, root, root, "답글", "ACTIVE", T0.plusSeconds(2), null, null);
        mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads").header("X-User-Id", HUMAN.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].root.canDelete").value(false))
                .andExpect(jsonPath("$.items[0].replies[0].canDelete").value(false));
        mvc.perform(get("/api/v1/comments/" + root + "/replies").header("X-User-Id", HUMAN.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].canDelete").value(false));
    }
}
