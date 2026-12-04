# Bantero API (2단계: 저장 API·DB)

Java 21 / Spring Boot 4.1.2 / Gradle 8.14.6 / PostgreSQL 17(정확한 패치는 `docs/IMPLEMENTATION-v01.md` §2.1). 단일 모듈, 기능 단위 패키지(`com.bantero.<기능>`).

> 현재 구현 범위는 **actors, posts, comments, idempotency_requests** 와 해당 API 로 제한된다(`docs/contracts/stage2-api-db.md`).
> AI 작업·워커·예산·프런트엔드 연동은 구현하지 않는다. 이 문서의 "현재 상태" 절을 참고한다.

## 필요 환경
| 항목 | 값 | 비고 |
|---|---|---|
| JDK | Temurin(Adoptium) 21, 승인 패치(`docs/IMPLEMENTATION-v01.md` §2.1) | `build.gradle` 의 toolchain 이 vendor 를 Adoptium 으로 요구한다. 패치 버전은 toolchain 으로 고정되지 않으므로 `.sdkmanrc`(루트)와 CI 에서 맞추고, `./gradlew --version` 의 Launcher JVM 으로 확인한다. |
| Gradle | 8.14.6 | `./gradlew` 를 쓴다. 래퍼는 공식 배포 체크섬(`distributionSha256Sum`)을 고정한다. |
| Docker 엔진 | 통합 테스트에 필요 | Testcontainers 가 `PostgresTestConfig.IMAGE`(§2.1 승인 패치 태그)를 띄운다. |

SDKMAN 사용 시(식별자 확인 여부는 `.sdkmanrc` 주석 참고):
```bash
sdk env install   # 루트 .sdkmanrc 기준
```

## 명령 (backend 디렉터리에서)
```bash
./gradlew build     # 컴파일 + 테스트 (Docker 필요)
./gradlew test      # 통합 테스트만
./gradlew -version  # 런처 JVM 확인
```

### Colima 사용 시
Colima 에서는 Testcontainers 가 Docker 소켓을 찾도록 환경변수가 필요했다(이 머신 단일 구성에서 확인. Docker Desktop·CI 는 미확인). 머신 종속 값이라 저장소 파일에 넣지 않는다.
```bash
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

## 로컬 실행 (서버를 직접 띄워 호출하기)
통합 테스트는 Testcontainers 가 DB 를 띄우지만, 서버를 직접 실행하려면 PostgreSQL 이 필요하다. 아래 절차는 2026-10-30 에 이 머신(macOS arm64, Colima)에서 실제로 실행해 확인했다(Docker Desktop·Linux 는 미확인).

1. PostgreSQL 컨테이너 (**로컬 일회용**, 볼륨 없음 — 컨테이너를 지우면 데이터도 사라지고 시드로 다시 채운다)
   ```bash
   export BANTERO_DB_PASSWORD=$(openssl rand -hex 16)   # 저장소에 두지 않는다. 컨테이너 환경(docker inspect)에는 남는다
   docker run -d --name bantero-pg \
     -e POSTGRES_PASSWORD=$BANTERO_DB_PASSWORD -e POSTGRES_DB=bantero \
     -p 127.0.0.1:5432:5432 postgres:17.12            # 루프백에만 노출한다(승인 패치와 같은 태그)
   until docker exec bantero-pg pg_isready -h 127.0.0.1 -U postgres -d bantero >/dev/null 2>&1; do sleep 1; done
   ```
   `-h 127.0.0.1` 로 **TCP 준비**를 기다린다. 이미지는 초기화 중 Unix 소켓만 여는 임시 서버를 먼저 띄우는데, 소켓 기준 `pg_isready` 는 그 사이(이 머신에서 약 0.26초)에도 성공할 수 있어 앱이 연결 거절을 만날 수 있다(그 창이 실제로 있었음을 컨테이너 로그로 확인, 앱 연결 실패 자체는 재현하지 않음).
   **새 셸에서는 컨테이너를 다시 만든다.** 비밀번호는 컨테이너를 처음 만들 때만 적용되므로, 새 셸에서 `openssl rand` 로 새 값을 만들고 기존 컨테이너를 그대로 쓰면 비밀번호가 맞지 않고, 같은 이름으로 `docker run` 하면 이름 충돌이 난다. 새 셸이면 `docker rm -f bantero-pg` 후 1번부터 다시 한다. 비밀번호는 `docker run` 인자로 실행 순간 `ps` 에 보이고 `SPRING_DATASOURCE_PASSWORD` 는 JVM 환경에 남는다(같은 사용자 범위의 로컬 일회용 값으로만 쓴다).
   호스트의 5432 가 이미 쓰이고 있으면 `-p 127.0.0.1:5433:5432` 처럼 바꾸고 아래 URL 의 포트도 맞춘다.
2. 서버 기동 (backend 디렉터리에서). datasource 는 Spring 기본 환경변수로 주입한다. 프로파일은 **명시적으로** 켠다(`build.gradle` 에 박지 않았다: 개발 사용자는 `local` 에서만 켜진다).
   ```bash
   export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/bantero
   export SPRING_DATASOURCE_USERNAME=postgres
   export SPRING_DATASOURCE_PASSWORD=$BANTERO_DB_PASSWORD
   ./gradlew bootRun --args='--spring.profiles.active=local'
   ```
   기동 로그에 `로컬 시드 완료. 시드 게시글 id: …` 가 나온다. 서버는 `127.0.0.1:8080` 에만 바인딩된다(기본값 `application.properties` 의 `server.address=127.0.0.1`, 모든 프로파일 공통). `SERVER_ADDRESS`·`--server.address` 로 바꿀 수 있지만 숫자 루프백 주소(`127.0.0.1`, `::1` 등)만 허용되고 `localhost`·`0.0.0.0` 등은 기동이 거절된다.
3. curl 로 확인 (시드 게시글 id 는 고정이다: `474bd73f-e258-32a5-a8c7-fc1a0b664f5c`)
   ```bash
   P=474bd73f-e258-32a5-a8c7-fc1a0b664f5c; B=http://127.0.0.1:8080/api/v1
   curl -sS $B/posts/$P                      # 게시글 (isSample=true, source=null)
   curl -sS $B/posts/$P/threads              # 원댓글 5개(삭제 자리표시자 포함)와 답글
   K=$(uuidgen)                              # 같은 키로 다시 보내면 200 으로 같은 댓글을 돌려준다
   curl -sS -X POST $B/posts/$P/comments -H "Idempotency-Key: $K" -H 'Content-Type: application/json' -d '{"body":"첫 댓글"}'
   curl -sS -X DELETE $B/comments/<댓글 id>   # 204. 내가 쓴(HUMAN) 댓글만 지워진다. AI 댓글은 403
   ```
   `local` 이 아닌 프로파일(프로파일 없음·`default` 포함)은 루프백 주소 외에 비로컬 부팅 가드(`auth.NonLocalBootGuard`, 계약 §7 개정 R6)를 DB 연결 전에 통과해야 기동한다: 공개 URL `bantero.public-url=https://<호스트>[:포트]` 가 필요하고(기본값 없음), `application.properties` 의 세션 쿠키(`__Host-bantero_sid`, `Secure`·`HttpOnly`·`SameSite=Lax`·`Path=/`)·유휴 30분·`persistent=false`·쿠키 전용 추적·프록시 신뢰(`127.0.0.1/32`) 기본값을 바꾸거나 CORS·개발 사용자 설정을 주면 기동이 거절된다. 메일 설정 검사는 PR-1(c) 에서 추가되며 그 전에는 비로컬 배포를 하지 않는다. 비로컬에서는 `server.address` 가 정확히 `127.0.0.1` 이어야 한다(`::1` 등 다른 루프백도 거절: 신뢰 프록시 `127.0.0.1/32` 와 맞추기 위해서, `local` 은 숫자 루프백 모두 허용).
   익명(사용자 없음) 호출은 `local` 프로파일에서는 만들 수 없다(개발 사용자가 항상 켜진다). 익명 쓰기가 401 인 것은 기본 프로파일 테스트로 확인한다.
4. 정리: `Ctrl+C` 로 서버를 멈추고, **초기화가 필요할 때만** `docker rm -f bantero-pg`. 전체 기록 삭제는 기본 개발 명령에 넣지 않는다.

### 시드 (local 프로파일 전용)
- `local` 프로파일로 기동하면 `ApplicationRunner` 가 목업과 같은 데이터를 넣는다: 게시글 1개(`is_sample=true`, 샘플 표기는 DB 에만 있고 응답 `source` 는 `null`), 작성자 5명, 댓글 21개(대화 5개, 삭제 2개, 깊이 6). 시드 코드는 `com.bantero.seed`, 문구는 `frontend/src/data/mockPost.ts` 에서 그대로 옮겼다.
- **반복 실행해도 안전하다**: 모든 INSERT 가 `ON CONFLICT (seed_key) DO NOTHING` 이라 이미 있는 행(사용자가 지운 댓글 포함)은 건드리지 않는다. 재기동해도 행 수가 늘지 않고 사용자가 쓴 댓글은 남는다(확인함).
- 그래서 **시드 문구·표기를 코드에서 고쳐도 기존 DB 에는 반영되지 않는다.** 반영하려면 컨테이너를 지우고 다시 만든다.
- 개발 사용자(주말감자)의 id 는 `bantero.dev-user.id` 다. 이 id 를 다른 actor 가 쓰고 있거나, 설정을 바꾼 뒤 예전 DB 에 시드하면 **부팅이 중단된다**(조용히 넘기지 않는다). DB 를 초기화한다.
- 시드는 `DevUserGuard` 를 통과한 제공자(`CurrentUserProvider`)가 있어야만 만들어진다. 가드는 **DB 대상을 검사하지 않는다**: `SPRING_DATASOURCE_URL` 이 공유·원격 DB 를 가리키면 시드(와 개발 사용자 쓰기)가 거기에 들어간다. 시드는 시작할 때 대상 DB 호스트를 로그에 남긴다. 로컬 DB 만 가리키게 한다.
- 시작 시 시드는 `bantero.seed.on-startup=false` 로 끌 수 있다(기본 켜짐). 통합 테스트(`DatabaseTest`)는 끈다: 러너 버그가 `local` 프로파일 통합 테스트 전부를 컨텍스트 로드 실패로 깨뜨리는 결합을 끊기 위해서다. 시드가 필요한 테스트는 `LocalSeeder.seed()` 를 직접 부르고, 러너 연결은 `SeedRunnerWiringTest` 가 켜서 확인한다. (참고: 테스트 컨테이너는 컨텍스트마다 새로 뜨므로 부팅 시 시드는 항상 빈 DB 에서 돈다.)

## 규칙
- **DB 스키마는 Flyway 가 관리**하고 Hibernate 는 `ddl-auto=validate` 로 검증만 한다. 마이그레이션은 `src/main/resources/db/migration` 의 `V<번호>__<설명>.sql`.
  - 병합되어 어느 DB 에서든 실행된 마이그레이션은 수정하지 않는다(체크섬). 변경은 새 버전으로 한다.
  - 시드 데이터는 버전 마이그레이션에 넣지 않는다(local 프로파일 러너가 넣는다: 아래 "로컬 실행" 의 시드).
- **제약 이름은 테이블 접두사 규칙**(`fk_comments_thread`, `ck_comments_state` 등)을 따른다. 테스트가 제약 이름으로 단언하므로 이름이 사실상 계약이다.
- **DB 제약 테스트는 서비스를 우회한 직접 INSERT(JDBC)로 한다.** `@Transactional` 롤백을 쓰지 않는다(지연 FK 는 커밋 시점에 검사되고, 제약 위반 시 PostgreSQL 트랜잭션이 중단 상태가 되며, 동시성 테스트는 커밋된 데이터가 필요하다). 테스트 사이에는 `TRUNCATE` 로 비운다.
- Testcontainers 컨테이너는 JVM 당 하나를 공유하고 재사용(`withReuse`)하지 않는다(빈 DB 마이그레이션 검증을 가리지 않기 위해). 테스트는 병렬 실행하지 않는다.
- 댓글 본문을 로그에 남기지 않는다. SQL·바인딩 로그를 켜지 않는다.
- datasource 설정과 비밀값을 저장소에 커밋하지 않는다.

## 의존성
- 직접 의존성은 Spring Boot BOM(4.1.2)이 버전을 정한다. 최초 빌드에서 해석된 목록은 [`RESOLVED-DEPENDENCIES.txt`](RESOLVED-DEPENDENCIES.txt).
- `flyway-database-postgresql`: Flyway 12 에서 PostgreSQL 지원 모듈이다. 스파이크는 포함한 채 통과했다. 제거 시 동작 확인 결과는 아래 "확인 기록"을 본다.
- `spring-boot-starter-security`·`spring-boot-starter-security-test`(시험): B0-β 보안 체인(ADR 0014, PR-1(a), CEO 승인 2026-12-02). 체인은 `com.bantero.auth.SecurityConfig` 다: `local` 이 아니면 공개 읽기 3종(GET·HEAD)만 익명 허용, 나머지는 익명 401, 경로 변형은 400 `REQUEST_REJECTED`. `local` 은 모두 허용·CSRF 끔으로 개발 흐름을 보존한다. Boot 의 기본 메모리 사용자(`UserDetailsServiceAutoConfiguration`, 생성 비밀번호 로그)는 모든 프로파일에서 제외했다.
- 아직 추가하지 않은 것(필요한 작업에서 추가): `spring-boot-starter-webmvc`(웹 API 작업), `spring-boot-starter-validation`(계약이 `@Size`를 쓰지 않음), actuator, Lombok.

## 엔티티 매핑 (2026-10-29)
- 엔티티: `Actor`, `Post`, `Comment`, `IdempotencyRequest` (+ 저장소 인터페이스). 컨트롤러·서비스·비즈니스 로직은 아직 없다.
- **DB 제약은 Flyway 가 유일하게 소유한다.** Hibernate 는 FK 를 만들거나 바꾸지 않는다. 단 `nullable=false` 필드의 null 은 Hibernate 가 **SQL 을 내기 전에** `PropertyValueException`(Spring 이 `DataIntegrityViolationException` 으로 감쌈)으로 거절해 DB 의 `23502` 에 도달하지 않는다 — 이후 오류 매핑은 이 경로도 처리해야 한다(`EntityRoundTripTest`).
  - `comments` 의 `post_id`, `root_comment_id`, `reply_to_comment_id` 는 **스칼라 UUID** 로 매핑하고, 같은 컬럼의 **읽기 전용 연관**(`root`, `replyTo`: `insertable=false, updatable=false`)을 겹쳐 둔다.
  - **복합 FK 를 `@ManyToOne` 으로 매핑하는 방식은 시도하지 않았다**(미검증). 단일 컬럼 연관과 스칼라 필드로 충분했고 DB 제약이 그대로 적용됨을 테스트로 확인했다.
  - `author` 는 단일 컬럼 FK 라 `@ManyToOne(LAZY)` 이다. 신규 저장 시에는 `getReferenceById` 로 프록시 참조를 쓴다(SELECT 없음).
- **UUID 는 앱이 할당**하고 신규 여부는 `NewAwareEntity`(`Persistable.isNew`)로 알린다. 없으면 `save()` 가 merge 경로를 타 선행 SELECT 가 나간다.
- `idempotency_requests` 의 복합 기본키는 `@EmbeddedId` 레코드(`IdempotencyRequestId`)이고, 컬럼 `key` 의 프로퍼티 이름은 HQL `key()` 와 겹치지 않도록 `requestKey` 다. Hibernate 가 `key` 를 따옴표 없이 내보내며 PostgreSQL 에서 동작했다.

### 매핑에서 발견한 것
| 발견 | 근거 |
|---|---|
| `ddl-auto=validate` 는 **엔티티가 매핑한 컬럼이 DB 에 없거나 타입이 다를 때**만 실패한다. DB 컬럼을 엔티티가 매핑하지 않아도 통과한다. | 변이 E3(`seedKey` 를 `@Transient` 로): 컨텍스트는 정상 기동, 컬럼 집합 비교 테스트와 왕복 테스트만 실패 |
| 위 빈틈 때문에 `EntityColumns`(리플렉션)로 엔티티 매핑 컬럼 집합과 `information_schema` 를 비교하는 테스트를 둔다. | `HibernateValidationTest` |
| `@Column` 이 붙은 **레코드 컴포넌트**의 어노테이션은 `RecordComponent` 가 아니라 같은 이름의 **필드/접근자**로 전파된다. 테스트 도구가 컴포넌트에서 읽다 NPE 가 났다(엔티티 코드 문제가 아니라 도구 결함). | 최초 실행 실패 로그 |
| `PSQLException` 은 `Iterable<Throwable>` 이기도 해 AssertJ `assertThat` 이 모호해진다(`Throwable` 로 단언). | 첫 작업 |
| 같은 컬럼에 읽기 전용이 아닌 연관을 겹치면 **시작 시** 실패한다: `Column 'reply_to_comment_id' is duplicated in mapping ... (use '@Column(insertable=false, updatable=false)')`. | 변이 E4 |
| 프록시의 필드는 `null` 이다. 연관은 getter 로 읽어야 초기화된다. | RT-31 |
| **엔티티 왕복만으로는 같은 타입 컬럼의 교차 매핑(title↔body 등)을 잡지 못한다.** 쓰기와 읽기가 같은 쪽으로 어긋나 상쇄되며, `validate` 와 컬럼 이름 집합 비교도 통과한다. 엔티티로 저장한 뒤 **원시 SQL 로 컬럼 값을 직접 대조**(`DbRows`)해야 잡힌다. 기존 57개 테스트는 이 변이를 모두 통과시켰고, 보강 후 2개씩 잡는다. | 변이 E6·E7 |
| `nullable=false` 에 null 을 넣으면 Hibernate 가 SQL 전에 거절한다(실행된 SQL 0개). | `EntityRoundTripTest` |
| `@Enumerated(EnumType.STRING)` 이 `varchar` 컬럼과 맞고, `ORDINAL` 로 바꾸면 validate 가 `wrong column type ... found [varchar], but expecting [smallint]` 로 막는다. | 변이 E5 |

### 변이 실험 (커밋하지 않음, 각 실험 후 원복)
| 변이 | 결과 |
|---|---|
| E1 컬럼 이름 오타(`created_on`) | 컨텍스트 기동 실패, 57/57 실패: `Schema validation: missing column [created_on] in table [comments]` |
| E2 `isNew()` 가 항상 false | RT-30·RT-31 의 6개 실패(merge 경로의 SELECT 감지) |
| E3 엔티티가 `seed_key` 를 매핑하지 않음(`@Transient`) | 2개 실패(컬럼 집합 비교, Actor 왕복). **validate 는 통과** |
| E4 읽기 전용 해제 | 기동 실패, 57/57 실패: `Column 'reply_to_comment_id' is duplicated in mapping` |
| E5 enum ORDINAL | 기동 실패, 57/57 실패: `wrong column type ... [kind] ... found [varchar], but expecting [smallint]` |
| E6 `Post.title`↔`body` 컬럼 맞바꿈 | **보강 전: 57개 모두 통과(못 잡음)**. 보강 후: 2개 실패(컬럼 값 직접 대조) |
| E7 `Post.sourceLabel`↔`sourceSummary` 맞바꿈 | 보강 전: 57개 모두 통과. 보강 후: 2개 실패 |

위 수치와 오류 메시지는 **이 머신에서 한 번** 실행한 결과다(2026-10-29, 커밋하지 않은 변이 후 원복). 재현하려면 해당 엔티티를 표의 설명대로 일시적으로 바꾸고 `./gradlew cleanTest test` 를 실행한다.

### 실제 실행된 SQL (Hibernate `StatementInspector` 기록, 바인드 값은 `?`)
```
-- save(Actor)                      → insert 1문장
insert into actors (avatar_url,display_name,kind,seed_key,id) values (?,?,?,?,?)
-- save(Post) + save(Comment)       → insert 2문장, SELECT 없음
insert into posts (author_id,body,category,created_at,is_sample,seed_key,source_label,source_summary,title,id) values (?,?,?,?,?,?,?,?,?,?)
insert into comments (author_id,body,created_at,deleted_at,post_id,reply_to_comment_id,root_comment_id,seed_key,status,id) values (?,?,?,?,?,?,?,?,?,?)
-- save(IdempotencyRequest)         → 복합 키 insert, 지연 FK 라 댓글보다 먼저 저장 가능
insert into idempotency_requests (comment_id,created_at,request_hash,actor_id,key) values (?,?,?,?,?)
-- 대조군 em.merge(새 Actor)        → SELECT 선행
select a1_0.id,a1_0.avatar_url,a1_0.display_name,a1_0.kind,a1_0.seed_key from actors a1_0 where a1_0.id=?
insert into actors (avatar_url,display_name,kind,seed_key,id) values (?,?,?,?,?)
```

### 엔티티 사용 시 규칙 (후속 작업이 지킬 것)
- **롤백 뒤 객체를 재사용하지 않는다.** `@PostPersist` 가 INSERT 직후 신규 플래그를 내리므로, 롤백된 객체를 다시 `save()` 하면 merge 경로(SELECT 후 새 복사본 INSERT)를 탄다. 재시도(멱등성 포함)는 객체를 새로 만든다.
- **저장 직후 같은 영속성 컨텍스트에서 `getRoot()`/`getReplyTo()` 를 믿지 않는다.** 읽기 전용 연관은 refresh 전에는 채워지지 않을 수 있다. 연관은 새 트랜잭션에서 읽을 때만 검증됐다.
- **시각은 마이크로초로 다룬다.** PostgreSQL 은 마이크로초로 저장하고 7번째 자리를 반올림하므로 `save()` 가 돌려준 객체의 `createdAt` 이 재조회 값과 다를 수 있다(RT-33). 응답은 DB 저장값 기준.
- **답글 삽입에 `save()` 를 쓰지 않는다.** 답글 `createdAt` > 부모는 DB 가 막지 못하며(ADR 0005) 계약은 부모 `FOR SHARE` 아래 네이티브 `INSERT … SELECT GREATEST` 를 요구한다(RT-24). `Comment` 의 public 생성자와 `save()` 는 임의 시각으로 저장할 수 있으므로 서비스는 이 경로를 쓰지 않는다.
- `equals`/`hashCode` 가 없다. 비교는 id 로만 한다. 엔티티를 API 응답으로 직접 내보내지 않는다(`Persistable.isNew()` 가 노출될 수 있음, DTO 를 쓴다).
- `Comment` 에는 변경 수단(setter, `@Version`)이 없다. 삭제는 더티체킹이 아니라 도메인 메서드 또는 `UPDATE … WHERE status='ACTIVE'` 쿼리로 구현한다.

### 알려진 테스트 한계
- `FlywayMigrationTest` 는 `pg_constraint` 이름 집합과 `pg_indexes.indexdef` 문자열을 정확히 비교한다. PostgreSQL 18 이상으로 올리면 NOT NULL 제약이 `pg_constraint` 에 나타나거나 표기가 달라져 깨질 수 있다고 알려져 있다(확인하지 않음). 이미지는 `PostgresTestConfig.IMAGE`(승인 패치 태그, latest 금지)로 고정되어 있다.
- `CommentConstraintsTest` 의 알 수 없는 status 단언은 PostgreSQL 이 CHECK 를 이름 순으로 평가하는 동작에 의존한다(17.11 에서 관찰, 보장 아님).
- `SqlRecorder` 는 정적 저장소라 테스트를 병렬 실행하지 않는다는 전제(`maxParallelForks = 1`)에 의존한다.

## 현재 상태
- 프로젝트 골격, Flyway 초기 스키마, DB 제약 통합 테스트, JPA 엔티티 4개와 저장소, 읽기 API(게시글·스레드·답글 목록), 쓰기 API(댓글 등록·삭제), local 프로파일 개발 사용자·시드, 로컬 실행 절차(위 "로컬 실행")가 있다. local 한정 CORS, 실제 HTTP 스모크 테스트가 있다. 요청 크기 상한이 있다. 아직 없는 것은 인증(운영 사용자)과 AI 작업이다.
- 테스트 계획과 상태: `docs/contracts/stage2-regression-test-plan.md`.

## 웹 계층 (GET /posts/{postId})
- 응답 형태는 계약 §3.1. `commentCounts` 는 삭제되지 않은 모든 댓글, `threadCounts` 는 삭제된 원댓글을 포함한 원댓글 수(작성자 종류별). 조회는 SELECT 3개(게시글+작성자 join, 집계 2개)이고 READ COMMITTED 라 세 조회가 같은 스냅샷은 아니다.
- `source` 는 **2단계에서 항상 `null`** 이다(`source_label`·`source_summary` 컬럼에 값이 있어도). 유튜브 등 외부 출처는 URL·종류 검증과 메타데이터 조회가 서버 일이고 구조가 달라질 수 있어, 형태는 후속 단계에서 CEO 결정으로 정한다. 응답 필드 내용 확장은 호환 변경이다.
- 오류는 `{"error":{code,message,fieldErrors,requestId}}`. 없는 게시글 404 `POST_NOT_FOUND`, UUID 아닌 경로 값 400 `VALIDATION_ERROR`(입력 값 미반사), 없는 경로 404 `NOT_FOUND`·허용 안 되는 메서드 405 `METHOD_NOT_ALLOWED`[이 두 코드 이름은 계약에 없는 제안], 예기치 못한 오류 500 `INTERNAL_ERROR`(메시지·스택 미노출, 서버 로그에만).
- `requestId` 는 서버가 요청마다 UUID 로 만들어 MDC·응답 헤더 `X-Request-Id`·오류 본문에 같은 값을 쓴다. 클라이언트가 보낸 값은 무시한다.
- **개발 사용자 제공자(local 프로파일)**: `auth/` 패키지. `local` 프로파일로 실행하면 `application-local.properties` 의 `bantero.dev-user.id` 사용자가 현재 사용자가 되어 `canDelete` 가 계산된다. 그 외 프로파일에서는 사용자가 없어 `canDelete` 는 항상 false 다. 쓰기 API(`/api/**` 의 GET·HEAD·OPTIONS 외)는 사용자가 없으면 401 `UNAUTHENTICATED` 이다(`WriteAuthInterceptor`). 부팅 가드: **모든 프로파일**에서 최종 `server.address` 가 숫자 루프백 주소가 아니면(빈 값, `0.0.0.0`·`::`, 비루프백, `localhost` 같은 이름) DB 연결 전에 부팅 실패(`LoopbackBindingGuard`, `SERVER_ADDRESS` 환경변수·명령행으로 덮어써도 최종 값을 검사한다). `local` 이면 추가로 `local` 단독이 아니면 부팅 실패(`DevUserGuard`). B0-β 인증 전까지 공개 바인딩은 허용하지 않는다(계약 §7). 통합 테스트는 `@ActiveProfiles("local")` 로 검증하고, 앱을 실제로 띄워 호출한 결과는 위 "로컬 실행"에 있다.
- **CORS**: `bantero.cors.allowed-origins` 가 비어 있으면(기본) CORS 헤더가 붙지 않는다. `application-local.properties` 에만 `http://localhost:5173`, `http://127.0.0.1:5173`(Vite 기본 포트)이 있다. 루프백 http 형식이 아닌 값(와일드카드·외부 도메인 등)은 부팅이 거절된다. 시드는 개발 사용자 actor 를 `bantero.dev-user.id` 와 같은 id 로 만든다.
- **요청 크기 상한**: 쓰기 요청 본문은 16 KiB(`bantero.request.max-body-bytes`, 16 KiB~1 MiB, 밖이면 부팅 실패). 초과는 413 `PAYLOAD_TOO_LARGE`. 역방향 프록시를 둘 때는 프록시의 본문 상한도 맞춘다.
- **계정 로그인(B0-β PR-1(b-2), `local` 이 아닌 프로파일)**: Flyway V3 `accounts` 와 `POST /api/v1/auth/login`(`{email, password}`, 같은 출처 `Origin` 필요) → 200 `{authenticated:true, csrfToken}` + 세션 쿠키, `POST /api/v1/auth/logout`(세션 + `X-CSRF-TOKEN`) → 204, `GET /api/v1/auth/me`. 로그인 뒤 쓰기는 세션 쿠키와 `X-CSRF-TOKEN` 헤더가 필요하다. 가입 API 는 아직 없어(PR-1(c)) 계정은 DB 에 직접 넣는다(`password_hash` 는 `{bcrypt}` 형식이고 앱과 같은 인코더 기본 비용 10 으로 만든다: 비용이 다르면 없는 계정과 응답 시간이 달라져 계정 존재가 드러난다). 동작과 오류 코드는 계약 §2·§7 "PR-1(b-2) 구현 상태". `local` 프로파일은 이 API 를 띄우지 않고 기존 개발 사용자를 쓴다.
- **아직 만들지 않았다**: 가입·초대 코드·메일·비밀번호 재설정(PR-1(c)), AI 작업. 쓰기 API 는 JSON 전용이라 form·multipart 등 다른 Content-Type 은 본문을 읽기 전에 415 다(계약 §2). 파일 업로드 API 를 추가할 때는 그 경로를 JSON 필터·크기 필터에서 명시적으로 예외 처리한다.

## 확인 기록
- `flyway-database-postgresql` 은 **필수**다. 의존성을 빼고 `./gradlew test` 를 실행하면 컨텍스트가 뜨지 않고
  `FlywayException: Unsupported Database: PostgreSQL 17.11` 이 발생했다(Flyway 12.4.0, 2026-10-29, 이 머신 한 번의 실험).
- Toolchain: 런처를 Oracle JDK 21.0.1 로 띄워도 컴파일은 Temurin 21.0.13+9 toolchain 으로 수행됨을 확인했다(`compileJava -i`).
  테스트 JVM 도 같은 toolchain(Temurin 21.0.13+9)이었다(`cleanTest test -i` 의 Test Executor 경로로 확인).
- `ck_comments_status` 는 `ck_comments_state` 에 논리적으로 포함되는 **중복 제약**이다. `status = 'ARCHIVED'` 는 두 제약을 동시에 위반하고
  PostgreSQL 17.11 은 `ck_comments_state` 로 보고했다(`ck_comments_status` 단독 보고는 관찰되지 않음). 계약이 명시한 제약이라 유지하고 테스트에 기록했다.

## 실행 기록 (2026-10-29)
| 항목 | 값 |
|---|---|
| 명령 | `cd backend && ./gradlew clean test` (Colima 환경변수 설정) |
| 결과 | 77개 테스트, 실패 0, 건너뜀 0 (FlywayMigrationTest 5, CommentConstraintsTest 27, ActorPostConstraintsTest 6, IdempotencyConstraintsTest 7, HibernateValidationTest 3, PersistPathTest 6, RelationMappingTest 6, EntityRoundTripTest 6, PostApiTest 11) |
| 멱등성 제약 추가 | `uq_idempotency_requests_comment`(comment_id UNIQUE), `ck_idempotency_requests_hash_length`(32바이트) 를 V1 에 추가(CEO 승인 2026-10-29). 두 제약을 지우면 3개 테스트 실패(새 2개 + 이름 집합) 확인 후 원복. |
| DB | Testcontainers `postgres:17.11` (실제 PostgreSQL) |
| 환경 | macOS 15.7.5 arm64, Colima 0.10.3, 테스트 JVM Temurin 21.0.13+9, Gradle 8.14.6 |
| 변이 실험 | V1 제약을 일부러 망가뜨려(복합 FK→단순 FK, 길이 1000→1001, 지연 FK 해제, 상태 CHECK 완화, 두 컬럼 CHECK 삭제, FK 삭제) 해당 테스트가 실패함을 확인하고 원복했다(커밋하지 않음). |
| RT-07 반영 | V1 의 두 FK(`fk_comments_reply_to`·`fk_comments_root`)를 생성 컬럼 `thread_root` + 3컬럼 복합 FK `fk_comments_thread` 로 대체(CEO 승인 2026-10-29, `docs/spikes/rt07-generated-column.md` 참고). 새 테스트 4개(루트가 답글 / 다른 스레드의 부모 / UPDATE 두 경로). 변이: V1 을 이전 두 FK 로 되돌리면 8개 실패(새 4개 + 이름 단언 4개) 확인 후 원복. `thread_root` 는 엔티티에 매핑하지 않는다. |
| 미실행 | CI(GitHub Actions)·Docker Desktop·다른 OS. 이 PR 시점에 `.github/` 가 없다. |
