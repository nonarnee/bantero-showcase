# 스파이크 결과

실행 조건·방법은 [`README.md`](README.md). 원본 출력은 [`results/postgres-sql-run1.txt`](results/postgres-sql-run1.txt), [`results/spring-jpa-run1.txt`](results/spring-jpa-run1.txt).

## 분류 기준
| 분류 | 의미 | 일반화 범위 |
|---|---|---|
| **결정적** | 입력이 같으면 항상 같은 결과가 나오는 제약·함수 동작(세션 한 개). 실행 순서나 타이밍에 의존하지 않는다. | PostgreSQL 17.11에서의 해당 동작. 다른 메이저 버전은 확인하지 않음 |
| **단일 시나리오** | 두 세션의 특정 인터리빙 **한 가지**를 `pg_sleep`으로 만들어 관찰했다. 여러 번 반복해도 같은 인터리빙이다. | "이 인터리빙에서 이렇게 된다"까지. 다른 인터리빙·부하·다중 인스턴스로 일반화하지 않는다 |
| **단일 데이터셋** | 합성 데이터 한 벌에서의 실행 계획. | 데이터 분포가 다르면 계획이 달라질 수 있다 |
| **Spring 단일 구성** | Boot 4.1.2 스택(README 표)의 이 구성·이 엔티티에서 관찰. | 구현 코드가 아닌 스파이크 코드에서의 관찰. 구현 시 통합 테스트로 다시 확인해야 한다 |
| **미검증** | 이번에 실행하지 않았다. | — |

반복: SQL 스크립트는 저장소 파일 그대로 **3회**, Spring 테스트는 복사본에서 **2회** 재실행했고 정규화 후 판정이 같았다. **저장소에 보존한 원본 출력은 1회차뿐이며 2·3회차는 정규화한 판정 비교 결과만 확인했다(해당 로그는 저장소에 없다)**(대기 시간 범위: FK만 0.06~0.07초, `FOR SHARE`·`ON CONFLICT` 대기 2.03~2.06초, Spring 선점 대기 2008·2012ms). 같은 머신·같은 인터리빙의 반복이다.

## 읽는 법
- 보존 로그에서 `psql`의 오류(stderr)는 결과(stdout)와 섞여 출력 순서가 어긋날 수 있다. ID별 판정은 스크립트 순서와 오류 메시지의 제약 이름으로 대응시켰다.
- Spring 스파이크 테스트는 대부분 단언 없이 관찰을 `FINDING:` 줄로 출력한다. **통과는 관찰이 일치한다는 뜻이 아니며**, 출력된 FINDING 내용이 결과다.

## 1. SQL 수준 (PostgreSQL 17.11, `psql`, JPA 아님)

### 제약·값 처리
| ID | 확인한 것 | 결과 | 분류 |
|---|---|---|---|
| T1a | 원댓글(`root_comment_id`, `reply_to_comment_id` 둘 다 NULL) 삽입 시 복합 FK `(post_id, …)`가 NULL을 검사하는가 | 통과. 복합 FK(`MATCH SIMPLE`)는 NULL이 있는 행을 검사하지 않았다 | 결정적 |
| T1b | 같은 게시글의 답글 삽입 | 통과 | 결정적 |
| T1c | 다른 게시글의 댓글을 `reply_to_comment_id`로 지정 | `fk_reply` 위반으로 거절. 같은 설계의 **단순 FK(`parent → comments(id)`)는 다른 게시글 부모를 허용**했다(대조) | 결정적 |
| T1d | `root_comment_id`만 NULL | `ck_both` 위반으로 거절 | 결정적 |
| T1e | `reply_to_comment_id = id`(자기 참조) | `ck_self_reply` 위반으로 거절. (`ck_self_root`는 별도로 시험하지 않았다) | 결정적 |
| T1f | `ACTIVE`인데 `body` NULL | `ck_state` 위반 | 결정적 |
| T1g | `DELETED`인데 `body` 존재 | `ck_state` 위반. (`deleted_at` 조합의 다른 경우는 시험하지 않았다) | 결정적 |
| T1h | `char_length`가 코드 포인트를 세는가 | 이모지 1000개: `char_length`=1000, 바이트 4000, 삽입 통과. 1001개는 `ck_len` 위반 | 결정적 |
| T1i | 빈 문자열 | `ck_len` 위반 | 결정적 |
| T1j | NUL 바이트를 UTF-8 텍스트로 | `invalid byte sequence for encoding "UTF8": 0x00`. (리터럴 `E'a\\000b'`는 문자 그대로의 텍스트로 해석되어 증거가 되지 않는다) | 결정적 |
| T1k | 고립 서로게이트의 UTF-8 바이트(`ED A0 80`) | `invalid byte sequence for encoding "UTF8"` | 결정적 |
| T1l | 기본 스키마가 "루트가 답글인 행"을 막는가 | **막지 못한다**(루트가 답글인 행이 삽입됨) | 결정적 |
| T1m | 대안: 생성 컬럼 `thread_root = COALESCE(root_comment_id, id)` + `unique(post_id, thread_root, id)` + FK `(post_id, root_comment_id, reply_to_comment_id)` | 정상 3건 삽입 통과. "답글을 루트로 지정"과 "다른 스레드의 부모"는 `fk_thread` 위반으로 거절. **Hibernate 매핑은 확인하지 않았다** | 결정적 (SQL만) |
| T2f | `timestamptz`의 정밀도와 7번째 자리 처리 | 마이크로초 6자리 저장. `…0.1234567` → `…0.123457`로 **반올림** | 결정적 |

### 시각·정렬 (문제 A)
| ID | 확인한 것 | 결과 | 분류 |
|---|---|---|---|
| T2a | `now()`(트랜잭션 시작 시각)로 `created_at`을 채우면 자식이 부모보다 이를 수 있는가 | **가능했다**. 먼저 시작한 B 트랜잭션의 자식 시각이 늦게 시작·커밋한 A의 부모 시각보다 약 1초 이르렀다 | 단일 시나리오 |
| T2b | 같은 시나리오에서 `clock_timestamp()` | 자식 시각 > 부모 시각 | 단일 시나리오 |
| T2c | 부모·자식 `created_at`이 같고 자식 `id` < 부모 `id` | `(created_at, id)` 정렬에서 **자식이 부모보다 앞**에 나왔다 | 결정적 |
| T2d | 부모 `FOR SHARE` 후 `INSERT … SELECT … GREATEST(clock_timestamp(), parent.created_at + INTERVAL '1 microsecond')` (부모 시각이 +1시간 미래인 경우) | 자식이 부모보다 정확히 1µs 크다(`strictly_greater = t`) | 결정적 (단일 문장) |
| T2e | 같은 문장에서 부모가 `DELETED`일 때 | `ACTIVE` 조건으로 0행이 삽입됨(409 판단의 근거) | 결정적 |

### 커서·동시 삽입 (문제 B)
| ID | 확인한 것 | 결과 | 분류 |
|---|---|---|---|
| T3 | 커밋이 늦은 행이 키셋 커서 뒤로 밀려 누락되는가 | **재현됨**. A가 `P-parent`(시각 t1)를 삽입하고 4초 뒤 커밋, 그동안 B가 `X-other`(t2>t1)를 커밋. 1페이지가 `X-other`로 커서를 만든 뒤 `P-parent`가 커밋되어, 그 커서로 이어 받는 조회에서는 **영구 누락**(커서보다 앞의 시각이라 도착하지 않음), 이어 `C-child`(부모의 자식)가 2페이지에 나타나 **부모 없는 고아**가 됐다. 같은 로그의 마지막 전체 조회에는 `P-parent`가 있어 **처음부터 다시 조회하면 보인다** | 단일 시나리오 |
| T3b | 완화 후보(**실험**): `xmin`이 스냅샷 `xmin`보다 작은 행만 노출 | 진행 중인 트랜잭션(A)이 있는 동안 `X-other`가 숨겨졌고(`[]`), A 커밋 후 `P-parent, X-other` 순서로 노출됨. **연구 후보이며 채택·구현하지 않는다.** 32비트 xid 마스크 편법, 장시간 트랜잭션의 노출 지연, 다른 시나리오는 확인하지 않았다 | 단일 시나리오 |
| T6d | 커서의 `created_at`을 밀리초로 줄이면 | 같은 밀리초의 `us-1`이 **중복 반환**됨. 마이크로초 커서는 `us-2`만 반환 | 결정적 |

### 잠금·경쟁
| ID | 확인한 것 | 결과 | 분류 |
|---|---|---|---|
| T4a | 자식 INSERT(FK 검사만) 중 부모 삭제 UPDATE | 삭제 UPDATE가 0.06~0.07초에 통과, 결과: **부모 `DELETED`, 자식 존재** → FK 검사만으로는 삭제 경쟁을 막지 못한다 | 단일 시나리오 |
| T4b | 답글 쪽이 먼저 `SELECT … WHERE status='ACTIVE' FOR SHARE` 후 INSERT, 그 사이 삭제 UPDATE(`UPDATE … WHERE status='ACTIVE'`) | 삭제 UPDATE가 약 2.04초 대기 후 통과(답글 → 삭제 순서). 결과: 자식 존재, 부모 `DELETED` | 단일 시나리오 |
| T4c | 삭제 트랜잭션(`UPDATE … WHERE status='ACTIVE'`)이 먼저 진행 중일 때 `FOR SHARE … WHERE status='ACTIVE'` | 약 2.05초 대기 후 **0행** | 단일 시나리오 |
| T5a | 같은 `(actor_id, key)`로 동시 `INSERT … ON CONFLICT DO NOTHING` | 후발자가 선점자의 커밋까지 약 2.03초 대기 후 **0행**(충돌). 이후 SELECT가 선점자의 `comment_id`를 읽음. 기본 격리 수준 `read committed` | 단일 시나리오 |
| T5b | 선점자가 롤백하면 후발자가 선점에 성공하는가 | **간접 확인만**: 후발자 INSERT가 대기 후 실행되어 커밋 시 `fk_idem_comment` 위반(댓글을 만들지 않아서)이 났다. 이는 INSERT 자체는 수행됐다는 뜻이다 | 단일 시나리오 (간접) |
| T5c | `DEFERRABLE INITIALLY DEFERRED` FK: 요청 행을 먼저, 댓글을 나중에 삽입 후 커밋 | 커밋 성공 | 결정적 |
| T5d | 댓글을 만들지 않고 커밋 | 커밋에서 `fk_idem_comment` 위반, 요청 행 미생성 | 결정적 |

### 실행 계획
| ID | 확인한 것 | 결과 | 분류 |
|---|---|---|---|
| T6a | 원댓글 키셋 `(created_at, id) > (…)` + 부분 인덱스 `(post_id, created_at, id) WHERE root_comment_id IS NULL` | Index Only Scan이 행 값 비교 조건(`ROW(created_at, id) > …`)으로 사용됨 | 단일 데이터셋 |
| T6b | 답글 키셋 + 인덱스 `(root_comment_id, created_at, id)` | Index Only Scan, 같은 조건 사용 | 단일 데이터셋 |
| T6c | 작성자 종류 필터(조인) 포함 | 해당 종류(`AI`)의 원댓글이 없는 데이터에서 인덱스 스캔이 9,206행을 훑고 0건 반환(3회 실행 모두 같은 값. 초기 수동 실행에서는 9,213으로 읽었으나 보존 로그와 반복 실행은 9,206이다). **필터 결과가 적은 경우 최악 경로가 있다.** 개발 규모(수만 행 이하)에서만 관찰 | 단일 데이터셋 |

데이터: 원댓글 20,000개 + 한 원댓글에 답글 5,000개(합성). `ANALYZE` 후.

## 2. Spring 스택 수준 (Boot 4.1.2 / Hibernate 7.4.13 / Flyway 12.4.0 / Testcontainers 2.0.5, 스파이크 코드)

| ID | 확인한 것 | 결과 | 분류 |
|---|---|---|---|
| S1 | Flyway 마이그레이션 + `ddl-auto=validate` + Testcontainers `@ServiceConnection`(PostgreSQL 17.11) | 컨텍스트 기동 성공, `flyway_schema_history` 1행. 사용한 아티팩트: `spring-boot-starter-flyway`, `flyway-database-postgresql`, `spring-boot-starter-webmvc`, `testcontainers-postgresql`, `testcontainers-junit-jupiter`. Colima에서는 환경변수 `DOCKER_HOST`, `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` 필요. (스파이크 스키마는 복합 FK를 포함하지만 생성 컬럼 대안 T1m은 포함하지 않았다) | Spring 단일 구성 |
| S2 | 앱이 UUID를 할당한 신규 엔티티를 `repository.save()` vs `em.persist()` | `save()`: prepared statement 2개(SELECT + INSERT, merge), `persist()`: 1개 | Spring 단일 구성 |
| S3 | 스칼라 UUID 필드 + 같은 컬럼의 읽기 전용 `@ManyToOne(insertable=false, updatable=false)` 중복 매핑 | 기동·저장 성공. `replyTo`는 프록시이며 getter로 읽으면 부모 본문(`root`)이 나온다(프록시의 `public` 필드는 `null`이므로 getter 필요). **복합 FK를 `@ManyToOne`으로 매핑하는 방식은 시험하지 않았다** | Spring 단일 구성 |
| S4 | HQL 튜플 비교 `(c.createdAt, c.id) > (:ts, :id)` | 성공, OR 형태와 같은 3건 반환 | Spring 단일 구성 |
| S5 | `Instant` 왕복 | 마이크로초 값은 그대로, 나노초(`…123456789`)는 `…123457`로 반올림되어 돌아옴. `Instant.now()`는 이 머신에서 마이크로초 정밀도 | Spring 단일 구성 |
| S6 | Jackson 3(3.1.7) 입력 처리 | JSON `"\ud800"`(고립 서로게이트)와 `"\u0000"`(NUL)이 **오류 없이 그대로 통과**했다. `Instant`는 `2026-01-01T00:00:00.123456Z`로 직렬화 | Spring 단일 구성 |
| S7 | JPA로 NUL·고립 서로게이트 저장 | NUL: `PSQLException: invalid byte sequence for encoding "UTF8": 0x00`(검증이 없으면 500). 고립 서로게이트: **오류 없이 `?`(0x3F)로 바뀌어 저장됨**(조용한 변조) → API 경계에서 두 가지 모두 400으로 거절해야 한다 | Spring 단일 구성 |
| S8 | `JdbcTemplate`에서 `ON CONFLICT DO NOTHING` 동시 선점 | 선점자 영향 행 1, 후발자 영향 행 0, 후발자 대기 2008ms(2회차 2012ms), 저장된 `comment_id`는 선점자의 것 | Spring 단일 구성 |

## 3. 확인하지 못한 것 [미검증]
- JPA `LockModeType.PESSIMISTIC_READ`가 `FOR SHARE`로 나가는지(SQL 수준 `FOR SHARE`만 확인).
- JPA/Hibernate 경유 **네이티브 `INSERT … SELECT GREATEST(…)`** 실행(SQL 수준만 확인).
- 생성 컬럼(`thread_root`)의 Hibernate 매핑(`validate` 포함), 복합 FK `@ManyToOne` 매핑.
- JPA 경로의 삭제 vs 답글 경쟁, 멱등성 선점 롤백 경로(직접 시험하지 않음).
- `xmin` 필터의 다른 인터리빙·장시간 트랜잭션 영향.
- 다중 인스턴스, 부하, 다른 격리 수준, 다른 PostgreSQL 메이저 버전, Temurin JDK(실행은 Oracle 21.0.1), CI(GitHub Actions) 환경.
- 필터(작성자 종류) 쿼리의 대용량 성능.
- 위 모두는 구현 단계의 필수 검증으로 남는다(`docs/contracts/stage2-regression-test-plan.md`).
