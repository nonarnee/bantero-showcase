package com.bantero.ai;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;

@Configuration
public class AiConfig {

    /** {@code @Lazy(false)}: lazy-initialization=true 여도 설정 검사가 부팅 때 실행돼야 한다. */
    @Bean
    @Lazy(false)
    AiSettings aiSettings(Environment env) {
        return AiSettings.from(env);
    }

    /** 작업 시각과 UTC 예산 날짜는 이 시계의 한 순간에서 함께 계산한다. 댓글 created_at 은 DB clock_timestamp() 라 두 시계가 섞인다(계약 §4). */
    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }
}
