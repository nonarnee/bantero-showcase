package com.bantero.seed;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * local 프로파일에서 부팅 때 시드를 넣는다. Flyway 는 컨텍스트 refresh 중에 끝나므로 이 시점에는 스키마가 있다. 실패하면 부팅이 중단된다(fail-fast).
 * 트랜잭션은 {@link LocalSeeder#seed()} 가 소유한다(테스트가 TRUNCATE 뒤에 같은 시드를 다시 넣을 수 있게 분리).
 *
 * <p>{@code bantero.seed.on-startup=false} 로 끌 수 있다(기본 켜짐). 통합 테스트({@code DatabaseTest})는 끈다: 러너 버그가 local 프로파일 통합 테스트
 * 전부를 컨텍스트 로드 실패로 깨뜨리는 결합을 끊고, 시드는 필요한 테스트가 {@link LocalSeeder#seed()} 를 직접 호출한다.
 */
@Component
@Profile("local")
@ConditionalOnProperty(name = "bantero.seed.on-startup", havingValue = "true", matchIfMissing = true)
class LocalSeedRunner implements ApplicationRunner {

    private final LocalSeeder seeder;

    LocalSeedRunner(LocalSeeder seeder) {
        this.seeder = seeder;
    }

    @Override
    public void run(ApplicationArguments args) {
        seeder.seed();
    }
}
