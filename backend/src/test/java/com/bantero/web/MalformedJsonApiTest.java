package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 본문을 받는 쓰기 요청의 파싱 오류 처리. 익명은 파싱 전에 401 이라 개발 사용자가 있는 local 프로파일에서 시험한다. */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(MalformedJsonApiTest.EchoController.class)
class MalformedJsonApiTest extends DatabaseTest {

    @RestController
    static class EchoController {
        record Echo(String body) {}

        @PostMapping("/api/v1/_test/echo")
        String echo(@RequestBody Echo echo) {
            return echo.body();
        }
    }

    @Autowired MockMvc mvc;

    @Test
    @DisplayName("깨진 JSON·잘못된 필드 형식·빈 본문: 500 이 아니라 400 VALIDATION_ERROR, 입력 조각은 응답에 없다")
    void malformedJsonIs400() throws Exception {
        for (String bad : new String[] {"{\"body\": \"SENTINEL-조각", "[1,2]", "{\"body\": {\"a\":1}}", ""}) {
            MvcResult result = mvc.perform(post("/api/v1/_test/echo").contentType(MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
                    .andReturn();
            assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("SENTINEL");
        }
    }
}
