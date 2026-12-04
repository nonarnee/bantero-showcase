package com.bantero.comment;

import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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

/**
 * 실제 DB 오류 경로의 로그 시험(계약 §7). DB 오류 메시지에 댓글 본문이 들어가는 상황을 테스트 전용 트리거로 만든다
 * (PostgreSQL 은 제약 위반 시 행 값을 메시지에 담는다). 500 응답과 서버 로그 어디에도 본문이 없어야 한다.
 */
@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CommentCreateLogLeakTest extends DatabaseTest {

    @Autowired MockMvc mvc;

    @BeforeEach
    void installLeakyTrigger() {
        db.baseline();
        jdbc.sql("""
                create or replace function test_leak_body() returns trigger language plpgsql as $$
                begin raise exception 'Failing row contains (%)', new.body; end $$
                """).update();
        jdbc.sql("drop trigger if exists test_leak on comments").update();
        jdbc.sql("create trigger test_leak before insert on comments for each row execute function test_leak_body()").update();
    }

    @AfterEach
    void removeTrigger() {
        jdbc.sql("drop trigger if exists test_leak on comments").update();
        jdbc.sql("drop function if exists test_leak_body()").update();
    }

    @Test
    @DisplayName("DB 오류 메시지에 본문이 있어도 500 응답과 서버 로그에는 본문이 남지 않는다")
    void bodyNeverReachesLogs(CapturedOutput output) throws Exception {
        String secret = "SENTINEL-본문-노출금지";
        var result = mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"" + secret + "\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain(secret);
        String log = output.getOut() + output.getErr();
        // MockMvc 가 실패한 테스트에서 찍는 요청 덤프("Body = …")는 테스트 하네스의 출력이라 제외한다.
        String serverLog = log.lines().filter(l -> !l.matches("^\\s+Body = .*")).collect(java.util.stream.Collectors.joining("\n"));
        assertThat(serverLog).contains("처리되지 않은 오류").doesNotContain(secret).doesNotContain("Failing row");
    }
}
