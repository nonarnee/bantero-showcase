# 2단계 회귀 테스트 계획 (Testcontainers)

- 상태: **진행 중**. 2026-10-29 `backend/`에 DB 제약 테스트(RT-02~06, RT-08, RT-09)와 엔티티 테스트(RT-01 완성, RT-30, RT-31)를 작성·실행했다(실제 PostgreSQL 17.11 Testcontainers, 59개 통과). 나머지 항목은 `미작성`이다. 상태 표기: `통과` = 작성했고 `./gradlew test`에서 통과, `일부` = 범위의 일부만, `미작성`.
- 근거: `docs/spikes/RESULTS.md`(스파이크 결과), `docs/contracts/stage2-api-db.md`(계약), ADR 0002–0005.
- 기본 환경: **Docker + Testcontainers PostgreSQL 17.11**(IMPLEMENTATION §2.1). H2 등 대체 DB는 `ON CONFLICT`·행 잠금·CHECK/복합 FK 동작이 달라 쓰지 않는다.
- 스파이크 코드는 이 테스트로 **이관하지 않고 다시 작성**한다(`docs/spikes/README.md`). 스파이크는 `public` 필드 등 실험 편의 코드다.
- 실행하지 못한 테스트는 "미실행"으로 보고하고 성공으로 간주하지 않는다.

## 원칙
1. **DB 제약은 서비스를 우회한 직접 INSERT로 고정한다.** `ddl-auto=validate`는 FK·CHECK를 검증하지 않고, 서비스 검증이 통과해도 DB가 마지막 방어선이어야 하기 때문이다.
2. **동시성은 트랜잭션을 실제로 커밋·대기시키는 다중 트랜잭션 테스트로 고정한다.** 테스트 전체를 `@Transactional`로 감싸면 동시성이 검증되지 않는다. 스레드 두 개 이상, 래치/대기로 인터리빙을 만든다.
3. **스파이크가 확인한 것은 SQL 수준이다.** JPA/Hibernate 경로(PESSIMISTIC_READ, 네이티브 `INSERT … SELECT`, 생성 컬럼 매핑)는 구현 단계에서 처음 검증한다. 이 계획의 해당 항목은 `[미검증 경로]`로 표시한다.
4. **알려진 한계는 "보장하지 않음"을 특성 테스트로 명시한다**(RT-26). 한계를 숨기는 테스트를 쓰지 않는다.
5. RT 번호의 빈 구간(RT-17~19, RT-28~29, RT-35 이후)은 예약이며 아직 쓰지 않았다.

## 환경 메모
- Colima에서 실행 시 `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock`, `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`가 필요했다(스파이크 관찰). Docker Desktop·CI에서는 필요 여부를 확인하지 않았다.
- Boot 4.1.2 BOM 기준 스파이크에서 쓴 아티팩트: `spring-boot-starter-flyway`, `flyway-database-postgresql`, `spring-boot-testcontainers`, `testcontainers-postgresql`, `testcontainers-junit-jupiter`. 정식 프로젝트의 의존성은 구현 시 다시 결정한다.

## 백엔드 회귀 테스트

### A. 마이그레이션·DB 제약 (직접 INSERT, 단일 트랜잭션)
| ID | 고정할 동작 | 근거 | 우선순위 | 상태 |
|---|---|---|---|---|
| RT-01 | 빈 DB에서 Flyway 마이그레이션 + `ddl-auto=validate` 통과 | S1 | P0 | **통과**: 마이그레이션 성공·제약 이름 집합·인덱스·지연 FK(5개) + 정식 엔티티 4개로 `validate` 통과(3개). `validate`가 놓치는 방향(DB 컬럼을 엔티티가 매핑하지 않음)은 컬럼 집합 비교 테스트가 잡는다 — 변이 실험 근거는 `backend/README.md` |
| RT-02 | 다른 게시글의 댓글을 `reply_to_comment_id`/`root_comment_id`로 지정하면 복합 FK가 거절 | T1c | P0 | **통과** (양성 대조, 두 FK 각각, 없는 부모·게시글·작성자 포함). 단순 FK로 바꾼 변이를 테스트가 잡음 |
| RT-03 | 원댓글(두 컬럼 NULL) 허용, 한쪽만 NULL이면 CHECK가 거절 | T1a, T1d | P0 | **통과** (양쪽 방향) |
| RT-04 | `reply_to_comment_id = id`, `root_comment_id = id` 거절 | T1e (`ck_self_root`는 스파이크에서 미시험) | P1 | **통과** (`ck_comments_root_not_self` 포함) |
| RT-05 | 상태 CHECK: `ACTIVE`+body NULL, `DELETED`+body 존재, `deleted_at` 조합 거절 | T1f, T1g (스파이크는 일부 조합만) | P0 | **통과** (유효 2·무효 6 조합 표 기반). 알 수 없는 status는 `ck_comments_state`가 보고하며 `ck_comments_status`는 이에 포함되는 중복 제약임을 관찰 |
| RT-06 | 본문 길이 DB CHECK: 이모지 1000개 통과, 1001개·빈 문자열 거절 | T1h, T1i | P1 | **통과** |
| RT-07 | (**채택 2026-10-29, V1 반영**) 생성 컬럼 + 3컬럼 복합 FK로 "답글을 루트로 지정", "다른 스레드의 부모" 거절 `[미검증 경로: Hibernate 생성 컬럼 매핑]` | T1m | 조건부 | 작성됨 (`CommentConstraintsTest` 4개, 직접 INSERT/UPDATE). 미검증: 네이티브 `INSERT…SELECT GREATEST` 결합, 복합 FK `@ManyToOne` |
| RT-08 | `actors.kind` CHECK, `seed_key` UNIQUE(NULL 중복 허용)·`posts` FK, `created_at` 명시 필수(기본값 없음, NOT NULL 23502), 3단계 컬럼(`generated_by_job_id`, `like_count`) 부재 | CTO 구현 검토(테스트 계획 구멍) | P1 | **통과** |
| RT-09 | `idempotency_requests`: PK 중복 거절, actor FK, `comment_id` 지연 FK(요청 행 먼저·댓글 나중 통과, 댓글 없이 커밋 시 커밋 시점에 거절하고 행이 남지 않음) | T5c, T5d, CTO 검토 | P0 | **통과** |

### B. 입력 검증·API 오류 계약 (서비스+DB)
| ID | 고정할 동작 | 근거 | 우선순위 | 상태 |
|---|---|---|---|---|
| RT-10 | 본문에 NUL → 400, 고립 서로게이트(JSON `\ud800`) → 400. **서비스가 거절하지 않으면 NUL은 500, 서로게이트는 `?`로 조용히 변조된다** | T1j, T1k, S6, S7 | P0 | **작성(API·단위)**: NUL(앞·중간·뒤)·고립 서로게이트·불가시 문자를 `CommentBodyTest`(strip 전 검사 포함)와 `CommentCreateApiTest`(JSON 이스케이프, 400+fieldErrors)가 고정. 거절하지 않으면 500/변조가 된다는 점은 스파이크 근거 그대로 |
| RT-11 | 길이 1,000/1,001 **코드 포인트**(이모지 포함) 경계, 정규화 후 판정(`@Size` 미사용) | T1h, 계약 §6 | P0 | **작성**: 1,000/1,001 코드 포인트(가·이모지), 정규화 뒤 판정, CRLF 1자 계산(`CommentBodyTest`), API 경계 저장(`CommentCreateApiTest`) |
| RT-13 | 오류 코드 매핑: 부모 없음/다른 게시글 404 `REPLY_TARGET_NOT_FOUND`, 삭제된 부모 409 `REPLY_TARGET_DELETED`, 키 누락 400 `IDEMPOTENCY_KEY_MISSING`·형식 오류 400 `IDEMPOTENCY_KEY_INVALID`, 멱등성 충돌 409 `IDEMPOTENCY_CONFLICT`, 게시글 없음 404 `POST_NOT_FOUND`, 없는 댓글/루트가 아닌 ID로 답글 조회 404 `COMMENT_NOT_FOUND`, 잘못된 커서 400 `INVALID_CURSOR`(채택 시), 429는 반환하지 않음 | 계약 §2 | P0 | **일부**: 등록·삭제 관련 코드(`REPLY_TARGET_NOT_FOUND`·`REPLY_TARGET_DELETED`·`IDEMPOTENCY_KEY_MISSING`/`INVALID`·`IDEMPOTENCY_CONFLICT`·`POST_NOT_FOUND`·`UNAUTHENTICATED`·`FORBIDDEN`·삭제의 `COMMENT_NOT_FOUND`)는 `CommentCreateApiTest`·`CommentCreateActorTest`·`CommentDeleteApiTest` |
| RT-14 | 삭제 멱등 204, 타인·AI 댓글 삭제 403, 없는 ID 404, 삭제 후 본문 비노출·작성자 유지 | ADR 0004 | P0 | **작성**: 삭제 204·멱등(`deleted_at` 불변)·404·타인/AI/삭제된 타인·AI 댓글 403(행 불변), 삭제 뒤 본문 비노출·작성자 유지·`canDelete` false·`replyCount`/`threadCounts` 유지·`commentCounts` 감소(`CommentDeleteApiTest`). UPDATE 의 `status='ACTIVE'` 조건을 빼면 실패함을 확인 |
| RT-15 | 필터(`authorKind`)와 `threadCounts`(삭제된 원댓글 포함) 일치, 필터 변경 시 이전 커서 처리, 커서 scope 불일치(다른 게시글·필터·원댓글/답글 목록·다른 원댓글) 거절 | ADR 0002, 계약 §3.2 | P1 | **일부**: 필터(원댓글 작성자 기준)·`threadCounts` 일치·다른 필터·다른 게시글·답글 커서 400 통과(`ThreadApiTest`), 코덱의 다른 원댓글 답글 커서·구조·버전 거절(`PageCursorTest`). 필터 변경 시 클라이언트 동작은 연동 단계 |
| RT-16 | **루트·부모 불변식(기본안)**: 서버가 `root_comment_id`를 부모에서 계산한다. 클라이언트가 보낸 값을 신뢰하지 않으며, 부모가 답글이면 루트는 그 부모의 루트이고 원댓글이면 부모 자신이다. RT-07 채택으로 DB가 "루트가 답글인 행"·"다른 스레드의 부모"를 막지만, 루트 계산 자체는 서비스 테스트로 고정한다 | T1l, 계약 §5 | P0 | **작성**: 원댓글에 답하면 루트=부모, 답글에 답하면 루트=원댓글, 본문의 `authorId`·`rootCommentId` 무시(`CommentCreateApiTest`) |

### C. 멱등성 (순차 + 다중 트랜잭션)
| ID | 고정할 동작 | 근거 | 우선순위 | 상태 |
|---|---|---|---|---|
| RT-12 | 순차 재전송 → 댓글 하나·200 재생. 같은 키+다른 본문 409. **다른 게시글에서 같은 키 재사용 409**(해시에 `postId` 포함). 삭제 후 재전송은 `DELETED`로 본문 비노출. 최초 성공 뒤 부모가 삭제돼도 재생은 200(재검증 없음) | ADR 0003, 계약 §3.5 | P0 | **작성**: 순차 재전송 200·댓글 1개, 다른 본문/부모/게시글 409, 정규화 동치(공백·CRLF)는 재생, 부모 삭제 뒤 재생 200, 댓글 삭제 뒤 재생은 현재 상태(DELETED, body 없음), 404/409 는 키 미소비(`CommentCreateApiTest`) |
| RT-20 | **동시** 같은 키: 후발자가 선점자 커밋까지 대기하고 충돌(영향 행 0) 후 같은 `comment_id`를 재생 `[JPA 경로는 확인됨(2026-10-30)]` | T5a, S8 | P0 | **일부**: 같은 키 동시 15라운드(201 하나·200 하나·같은 댓글)와, 선점자 커밋 때 후발자가 대기했다가 200 재생·해시가 다르면 409(`CommentCreateConcurrencyTest`, pg_stat_activity 로 대기 확인). 라운드 테스트는 인터리빙을 통제하지 않아 **확률적**이다. 선점 로직을 일부러 깨뜨린 변이 확인은 하지 못했다 |
| RT-21 | 선점자 롤백 시 후발자가 선점 성공(댓글까지 저장) — 스파이크는 간접 확인뿐이었음 | T5b | P1 | **작성**: 선점자 롤백 → 대기하던 후발자가 201 로 새로 생성, 댓글·키 행 각 1개(`CommentCreateConcurrencyTest`) |
| RT-30 | 앱이 UUID를 할당한 신규 엔티티 저장 시 불필요한 선행 SELECT가 없음(`Persistable`/`persist`) | S2 | P2 | **통과**: 4개 엔티티 모두 `save()`가 INSERT뿐(Hibernate가 실제로 낸 SQL로 단언), 대조군 `merge()`는 SELECT 선행. 복합 기본키 포함 |

### D. 삭제 vs 답글 경쟁 (다중 트랜잭션)
| ID | 고정할 동작 | 근거 | 우선순위 | 상태 |
|---|---|---|---|---|
| RT-22 | 부모 `SELECT … FOR SHARE`(status 필터 없이 잠그고 상태를 읽음) 후 답글 저장 중 삭제 → 삭제가 대기했다가 통과(답글 → 삭제 순서), 삭제가 먼저면 답글이 409 `[네이티브 `FOR SHARE` 로 구현, SQL 확인됨(2026-10-30)]` | T4b, T4c | P0 | **작성(양방향)**: 삭제 먼저 → 답글 409(`FOR SHARE` 대기 확인), 답글 먼저 → 삭제가 대기 후 204 이고 자식 유지, 동시 이중 삭제 204·`deleted_at` 불변, 삭제는 같은 키 재생을 막지 않음(`CommentDeleteConcurrencyTest`). 실제 서비스 메서드를 외부 트랜잭션에서 호출해 락을 유지하고 `pg_stat_activity` 쿼리 텍스트로 대기 확인. 방향별 한 가지 인터리빙. 잠금(`FOR SHARE`) 제거 변이는 #18 PR 에서 수동 확인(회귀 테스트로 자동화하지 않았고, 이후 RT-23 `CommentParentLockPremiseTest` 가 `lockParent` 의 `FOR SHARE` 제거 변이를 자동으로 잡는다) |
| RT-23 | **음성 대조**: 잠금 없이 FK 검사만 있으면 경쟁이 발생함을 보이는 테스트(잠금을 빼면 실패해야 함, 변경 감지용) | T4a | P2 | **작성**(`CommentParentLockPremiseTest`): ① 잠금 없는 답글 INSERT 와 삭제가 대기 없이 통과해 삭제된 부모 아래 ACTIVE 답글이 남음, ② 실제 `lockParent` 의 `FOR SHARE` 가 `softDelete` 를 대기시킴(`lock_timeout`, 55P03). `for share` 제거 변이는 ②가 실패함을 로컬에서 확인(2026-10-30). 한 가지 인터리빙 |

### E. 시각·정렬·커서
| ID | 고정할 동작 | 근거 | 우선순위 | 상태 |
|---|---|---|---|---|
| RT-24 | 모든 답글 삽입 경로(시드 포함)에서 자식 `created_at` > 부모 `created_at`(엄격). 부모 시각이 미래여도 +1µs. 삭제된 부모는 0행 → 409 `[JPA 경유 네이티브 경로 확인됨(2026-10-30)]` | T2a–T2e | P0 | **일부**: 답글 시각 > 부모, 부모가 1시간 미래여도 정확히 +1µs, `GREATEST` 를 빼면 실패함을 확인, 삭제된 부모는 409. JPA 경유 네이티브 INSERT … SELECT 가 동작함을 확인. **시드 경로는 확인(`LocalSeederTest`: 모든 시드 답글 > 부모, 부모를 미래로 옮긴 부분 시드에서 `GREATEST` 가 쓰임 — 제거하면 실패함을 확인). 다중 인스턴스·시계 역행은 미검증** |
| RT-25 | 커서가 `created_at`을 **마이크로초**까지 인코딩. 같은 밀리초 행의 중복·누락 없음. 같은 `created_at`일 때 `id`로 안정 정렬. 앞쪽 N개 답글에 조상 포함(순차 삽입 조건) | T6d, T2c | P0 | **일부(커서·정렬은 통과, 조상 선행은 가정 하)**: 마이크로초 왕복·같은 `created_at`의 uuid 바이트 순서(최상위 비트 1 포함)·모든 limit 순회 무중복·무누락. 변이(밀리초 절단)를 3개 테스트가 잡음. 답글 목록(`ReplyApiTest`)에서도 같은 항목을 고정하고 순차 삽입 조건의 조상 선행은 **테스트가 단조 시각을 직접 넣은 읽기 순서 확인일 뿐이며 삽입 경로의 보장(RT-24 `GREATEST`)은 미검증**. 스레드 목록 `nextRepliesCursor` 이어 읽기를 확인. 지연 커밋·다중 인스턴스 조건은 RT-26 범위 |
| RT-26 | **특성 테스트(알려진 한계)**: 지연 커밋으로 커서 이후 시각에 커밋된 더 이른 행은 누락될 수 있고, 그 후손은 부모 없이 나타날 수 있음을 명시적으로 기록한다. 인터리빙은 `sleep`이 아니라 래치/대기 확인(`pg_stat_activity`)으로 결정적으로 만든다 | T3 | P1 | 미작성 |
| RT-27 | 원댓글·답글 키셋 쿼리가 의도한 인덱스를 사용함(`EXPLAIN`). 합성 데이터 의존이라 회귀 감시용 | T6a, T6b | P2 | 미작성 |
| RT-31 | 관계 컬럼 매핑(스칼라 UUID, 읽기 전용 `@ManyToOne`) 저장·조회, 프록시 필드가 아닌 getter 접근 | S3 | P1 | **통과**: 스칼라 UUID + 읽기 전용 연관 왕복, INSERT가 관계 컬럼을 한 번만 씀, Hibernate 경로에서도 `fk_comments_reply_to`·CHECK 적용. **복합 FK를 `@ManyToOne`으로 매핑하는 방식은 시도하지 않았다** [미검증] |
| RT-32 | HQL 튜플 비교 키셋 쿼리가 결과를 올바르게 반환 | S4 | P1 | **일부**: 원댓글 키셋 쿼리의 HQL 행 값 비교가 Hibernate SQL `(created_at,id)>(?,?)`로 나가고 결과가 맞음. 답글 목록 키셋 쿼리도 같은 방식으로 확인(`ReplyApiTest`, `>=` 변이를 5개 테스트가 잡음). 인덱스 사용은 미검증 |
| RT-33 | `Instant` 왕복: 마이크로초 반올림, 201과 200 재생의 `createdAt` 일치 | S5, 계약 §3.5 | P1 | **일부**: 201 응답 `createdAt` 이 DB 저장값과 같고(마이크로초) 200 재생 응답이 201 과 동일(`CommentCreateApiTest`) |
| RT-34 | **락 순서·교착**: 멱등성 선점(`ON CONFLICT`) → 부모 `FOR SHARE` → 삽입을, 삭제·동시 재전송과 함께 여러 트랜잭션으로 실행해 교착 없이 직렬화되는지 확인한다 `[미검증: 스파이크에서 시험하지 않음]` | CTO 문서 리뷰 | P1 | **일부**: 새 키 답글·같은 키 재전송·부모 삭제·반복 삭제 동시 40라운드에서 교착·500·멈춤 없음, 응답과 행 수 일치, 409 는 `REPLY_TARGET_DELETED` 뿐(`CommentDeleteConcurrencyTest`). **확률적 보조 시험이며 교착 부재의 증명이 아니다** — 근거는 락 순서 논증(키 행 → 부모 FOR SHARE → INSERT, 삭제는 단문). 락 모드(FOR NO KEY UPDATE)는 NOWAIT 탐침으로 결정적으로 확인(FOR UPDATE 격상 변이를 잡음) |
| RT-35 | **실제 HTTP(RANDOM_PORT)**: 익명 쓰기의 경로 변형이 성공하지 않고 DB 를 바꾸지 않음, local 왕복 POST→GET→DELETE, CORS(허용·비허용 origin·실제 쓰기 403), 교차 출처 단순 요청 비쓰기, `/api` 밖 쓰기 매핑 없음 | CTO PR2 리뷰 | P0 | **작성(2026-10-30)**: `AnonymousHttpSmokeTest`(양성 대조군 401, 인터셉터만의 401, 14개 경로 변형), `LocalHttpSmokeTest`(루프백 바인딩, 왕복·재전송 200·다른 본문 409, 단순 요청 5종 415, CORS 실제 응답, 405·415·404·406·`/error` 관찰), `CorsApiTest`·`CorsConfigTest`(MockMvc·단위), `ApiMappingInvariantTest`. 변이 확인: 인터셉터 경로 제거 → 해당 시험 실패, 노출 헤더·자격증명·origin 정규식 변경 → 실패, 매핑을 `/api` 밖으로 이동 → 불변식 실패. 한계: 표준 포트·프록시·HTTP/2·브라우저 동작은 미검증 |
| RT-36 | **요청 크기 상한**: Content-Length·chunked 초과는 413 PAYLOAD_TOO_LARGE(400 아님), 경계 ±1, 정상 최악 요청(약 12KB) 통과, 익명에서도 413 이 401 보다 먼저, 설정 범위 밖은 부팅 거절 | CTO 크기 상한 리뷰 | P0 | **작성(2026-10-30)**: `RequestSizeLimitFilterTest`(단위: 범위·선검사·getInputStream·getReader 세기·혼용 거절), `RequestSizeLimitHttpSmokeTest`·`AnonymousHttpSmokeTest`(실제 HTTP). 변이: 선검사 `>`→`>=`, 핸들러 413 분기 제거, getReader 세기 우회, 래퍼 제거, 선검사 제거 → 각각 해당 시험 실패. 한계·미해결(chunked form 500, 413 의 CORS 헤더 없음, 큰 본문의 연결 끊김)은 계약 §7 참고 |
| RT-37 | **쓰기 JSON 전용**: form·multipart(작은 것·3MB, Content-Length·chunked)·`text/plain`·json5·`*+json`·잘못된 charset·타입 중복·타입 없는 본문은 415(500 아님), 3MB chunked form 후 서버 정상·DB 불변, JSON 정상 201, JSON 16 KiB+1 은 Content-Length·chunked 모두 413, 본문·타입 없는 DELETE 통과·DELETE form 415, 익명도 판정 순서 415→413→401, 필터는 본문을 읽지 않음 | CEO 결정(JSON 전용) | P0 | **작성(2026-10-30)**: `JsonOnlyWriteFilterTest`(단위 35), `JsonOnlyHttpSmokeTest`(실제 HTTP 9), `AnonymousHttpSmokeTest`(순서), 관찰 시험의 단언을 415 로 고정. 변이 확인: 필터 무력화, `application/*` 로 완화, `Transfer-Encoding` 조건 제거(단위 시험과 익명 타입 없는 chunked 시험이 실패), 중복 헤더 허용, 본문 있는 타입 없음 통과, 필터 순서 역전 → 각각 해당 시험 실패. 한계: 2MB 이하 chunked form 이 이전에 상한을 우회했는지는 실험하지 않음 |

## 후속 프런트 연동 테스트 (2단계에서는 작성하지 않음)
| ID | 고정할 동작 | 근거 | 상태 |
|---|---|---|---|
| FT-01 | **부모가 없는 답글이 화면에 표시되는 경우**(지연 커밋·커서 한계로 인한 일시적 상태): 답글을 버리지 않고 원댓글 아래에 "답글 대상 댓글을 불러오지 못했습니다"를 표시하며, 목록을 **처음부터 다시 조회**하거나 새로고침하면 부모가 도착해 정상 위치로 이동한다(같은 커서로 이어 받는 "더 보기"로는 누락된 부모가 도착하지 않는다 — 부모가 커서보다 앞의 시각이므로). 이는 정상 페이지네이션의 해결책이 아니라 **알려진 한계에 대한 일시적 표시**다 | T3, ADR 0005 | 미작성 |
| FT-02 | 필터 변경 시 커서를 버리고 처음부터 조회 | ADR 0002 | **구현(2026-10-30, `ServerPostPage`)**, 시험 없음: 필터 변경은 커서·목록을 버리고 처음부터 조회하며 이전 응답은 세대 번호로 버린다. **필터 클릭은 실제 브라우저에서 실행하지 않았다**(미검증) |
| FT-03 | 서버 연동 모드에서 시각을 파싱해 재정렬하지 않음(서버 순서 존중) | ADR 0005 | **작성(2026-10-30)**: `commentView.test.ts`(`buildThreads(…, 'server')`가 같은 밀리초 형제·원댓글을 입력 순서대로 유지, `oldest`와 대조). 실제 서버 화면의 순서 일치는 눈으로 확인하지 않음 |
| FT-04 | 서버 연동 화면에서 인기순 비활성 | ADR 0002 | **구현·확인(2026-10-30)**: 서버 화면에 인기순 버튼·"공감" 줄이 없음(헤드리스 Chrome DOM 확인, 자동 시험 아님) |
| FT-05 | `nextCursor`/`nextRepliesCursor`가 있을 때 새 원댓글·답글을 병합하지 않고 재조회 | 계약 §3.2 | **작성(2026-10-30)**: `lib/submit.test.ts`(`planAfterCreate`: 원댓글 nextCursor·필터가 전체가 아니면 전체로 전환·이미 있는 id, 답글 nextRepliesCursor·부모 미로드·스레드 없음 → 재조회, 그 외 병합), 변이 확인 6종(키 재사용·대상 비교·nextCursor·AI 필터·부모 확인·5xx 키 유지). 실제 서버·브라우저(헤드리스 Chrome CDP)로 원댓글·답글 병합, 필터 → 전체 전환, 헤더 수 갱신을 확인했다. nextCursor 가 있는 긴 목록의 재조회와 스크롤은 시드(5개 스레드)로는 실행하지 못했다 |
| FT-06 | 전체 댓글 수와 필터 숫자는 서버 값(`commentCounts`, `threadCounts`) 사용 | 계약 §9 | **구현·확인(2026-10-30)**: 헤더·제목 수 19(= 삭제 2개 제외), 필터 5·3·2(헤드리스 Chrome DOM, 시드 데이터 한 벌, 자동 시험 아님) |
| FT-07 | 새로고침 후 `Idempotency-Key` 보관 방식 | 계약 §9 | **작성(2026-10-30)**: `draftStorage.test.ts`(서버 초안 저장·복원·하위 호환·손상), `submit.test.ts`(`resolveSubmitKey`·`mapSubmitError`). 브라우저 실제 확인: 백엔드를 끈 채 제출 → 오류·입력·키 유지, 새로고침 후에도 같은 키, 재시작 후 같은 키로 재시도 → 댓글 1개. 한계: 서버가 커밋한 뒤 응답이 유실된 경우(200 재생)는 브라우저에서 재현하지 못했다(서버 쪽 RT-20·33 이 고정) |
| FT-08 | **서버 모드 삭제 UX**(인라인 2단계 확인, DESIGN §5.7): 확인 문구·`role=group`·취소로 포커스, 취소·Esc 복원, 요청 중 중복 방지, 성공 시 자리표시자·자식 유지·헤더 수 감소·필터 숫자 불변·포커스 이동, 실패 시 원본 유지·오류·재시도, 403·404·204(이미 삭제), 답글 대상 삭제, 재귀 답글 전달, 360px | CEO 결정 | P0 | **작성(2026-10-30)**: `delete.test.ts`·`deleteFlow.test.ts`·`api.test.ts`(vitest 29개), 변이 확인 9종 중 8종에서 시험이 실패(5xx 분기 제거는 마지막 기본 분기와 같은 결과인 동등 변이). 실제 서버 + 헤드리스 Chrome(CDP, 저장소 밖 일회성 스크립트) 34개 통과: 키보드·포커스·확인 문구, 더블클릭 DELETE 1회, 원댓글·깊은 답글 삭제, 실제 백엔드의 204(재삭제 포함)·403·404, 응답의 `canDelete` 만 가장해 실제 백엔드 403 확인, 요청 URL 을 바꿔 실제 백엔드 404 확인, 백엔드 중단 후 재시도, 360px. 삭제 직후 늦게 도착하는 삭제 전 목록 응답 경합은 지연 시나리오로 재현해 확인(방어를 모두 끄면 본문이 되살아남, 재조회가 막는 것을 확인. `deletedIds` 재패치 단독 효과는 브라우저에서 구분하지 못함). 한계: 컴포넌트 상태는 DOM 시험 도구가 없어 reducer·브라우저로만 확인 |

## 작성 순서 제안 (구현 단계)
1. P0 중 DB 제약(RT-01~03, 05)과 입력 검증(RT-10, 11)을 마이그레이션과 함께 먼저 만든다.
2. 멱등성(RT-12, 20)과 삭제 경쟁(RT-22)은 서비스 구현과 같은 PR에서 다중 트랜잭션 테스트로 작성한다. 이때 JPA 경로(PESSIMISTIC_READ, 네이티브 INSERT)를 처음 검증하고, 안 되면 계약의 해당 방식을 수정하고 CEO에게 보고한다.
3. 시각 보장(RT-24)과 커서(RT-25, 26)는 시드 구현 이후에 작성한다(시드는 구현됨 2026-10-30: RT-24 시드 경로 작성, RT-25·26 은 아직).
