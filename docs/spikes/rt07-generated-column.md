# RT-07 비교: 생성 컬럼 + 3컬럼 복합 FK 대안

> **상태: 비교 완료 → CEO가 (a)안(V1 수정)으로 채택 결정(2026-10-29).** 아래 비교는 채택 *전*에 작성한 기록이며, 본문의 "채택하지 않음"·"V1 불변" 서술은 비교 시점의 상태다.
> 채택 결과: V1 이 `thread_root` 와 `fk_comments_thread` 를 직접 포함한다(V2 없음). 정식 테스트는 `CommentConstraintsTest`(RT-07 4개), `RelationMappingTest`, `EntityRoundTripTest` 에 있다.
> 아래 `rt07/` 실험 코드는 **저장소에 포함하지 않았다**(로컬 브랜치 `exp/rt07-generated-column` 에만 있고 push 하지 않음). 그 코드는 V1 이 스레드 컬럼 없이 시작한다고 가정해 채택 후에는 맞지 않는다. 아래 수치는 그 실행의 기록이다.

- 실험 코드: `backend/src/test/java/rt07/experiment/`, 대안 SQL: `backend/src/test/resources/rt07/migration/V2__comments_thread_root_fk.sql`
- 실행: `cd backend && ./gradlew experimentTest` (`@Tag("experiment")`, 기본 `test`/`build`/CI에서는 제외됨 — 기본 `test`는 59개 그대로)
- 환경: macOS arm64, Colima, Temurin 21.0.13+9, PostgreSQL 17.11, Hibernate 7.4.13, Flyway 12.4.0 (2026-10-29, **이 머신에서 한 번**의 실행. 크기·시간은 3회 재측정)

## 비교 대상
- **기본안(V1, 현재)**: 복합 FK 2개 `(post_id, reply_to_comment_id)`, `(post_id, root_comment_id)` → `comments(post_id, id)`.
- **대안(V1 + V2 후보)**: 두 FK를 지우고 생성 컬럼 `thread_root = COALESCE(root_comment_id, id)`(STORED)를 추가, `unique(post_id, thread_root, id)`와 FK `(post_id, root_comment_id, reply_to_comment_id) → comments(post_id, thread_root, id)` 하나로 대체.

## 결과

### 1. DB 불변식 보장 범위 (직접 SQL, 시나리오마다 새 스키마, 결정적)
| 시나리오 | 기본안(V1) | 대안(V1+V2) |
|---|---|---|
| S1 정상: 같은 스레드의 답글에 답글 | ACCEPT | ACCEPT |
| S2 다른 게시글의 댓글을 부모로 | REJECT `fk_comments_reply_to` | REJECT `fk_comments_thread` |
| S3 다른 게시글의 댓글을 루트로 | REJECT `fk_comments_root` | REJECT `fk_comments_thread` |
| **S4 루트로 지정한 댓글이 답글(루트가 아님)** | **ACCEPT** | REJECT `fk_comments_thread` |
| **S5 부모가 다른 스레드(루트와 불일치)** | **ACCEPT** | REJECT `fk_comments_thread` |
| **S6 UPDATE: 답글의 루트를 다른 스레드로 변경** | **ACCEPT** | REJECT |
| **S7 UPDATE: 자식이 있는 원댓글을 답글로 변경** | **ACCEPT** | REJECT |
| S8 통제: 자식 있는 원댓글의 소프트 삭제 | ACCEPT | ACCEPT |

- 대안이 추가로 막는 것: 루트가 실제 원댓글이 아닌 경우, 부모의 스레드와 루트의 불일치, 그리고 **UPDATE로 트리를 깨는 경로**(S6, S7). 기본안은 이 넷을 모두 허용하며 서비스 계산(RT-16)과 테스트에 의존한다.
- 대안이 잃는 것: 위반 제약 이름이 `fk_comments_thread` 하나로 합쳐져(S2/S3), DB 오류만으로는 "다른 게시글"과 "루트 불일치"를 구분할 수 없다. 서비스는 어차피 삽입 전에 부모를 읽어 404/409를 판단하므로(계약 §2) 영향은 제한적이라고 보지만 이것은 설계 추론이다.
- 소프트 삭제(S8)는 영향받지 않는다(계약은 하드 삭제를 쓰지 않음).

### 2. Hibernate 매핑·validate 호환성 (Spring 없이 `SessionFactory`를 직접 구성, `hbm2ddl=validate`)
| 구성 | 결과 |
|---|---|
| **현재 엔티티(`thread_root` 미매핑) + 대안 스키마** | validate 통과, 저장 성공, `INSERT comments`에 `thread_root` 없음, 원시 값 정상(원댓글=자기 id, 답글=루트 id). **엔티티 변경 불필요** |
| `thread_root` 읽기 전용 매핑(`insertable/updatable=false`) | validate 통과, INSERT에 없음, `find()` 시 값 채워짐 |
| `@Generated(event=INSERT)` + 읽기 전용 | validate 통과, 실제 SQL `insert into … (…) values (…) returning thread_root`, persist+flush 직후 값 채워짐 |
| 쓰기 가능 매핑(기본) | INSERT 실패: `ERROR: cannot insert a non-DEFAULT value into column "thread_root"` |
| `thread_root` 매핑 엔티티 + **기본안 스키마** | validate 실패: `Schema validation: missing column [thread_root] in table [comments]` — 엔티티가 V2에 결합됨 |
- 이번 실험은 단일 컬럼 `@ManyToOne`·스칼라 UUID 구성만 다뤘다. **복합 FK를 `@ManyToOne`으로 매핑하는 방식은 여전히 시도하지 않았다**(미검증).

### 3. 저장·조회 동작 (엔티티 경로)
- 엔티티 경로로 "부모는 한 스레드, 루트는 다른 스레드"인 답글을 저장: **기본안 ACCEPT, 대안 REJECT `fk_comments_thread`**(플러시 시점). 정상 저장·조회는 두 스키마 모두 동일.
- 이 실험은 `save()`(JPA persist)만 다뤘다. 계약이 요구하는 **네이티브 `INSERT … SELECT GREATEST(…)`와의 결합은 실행하지 않았다**(미검증).

### 4. Flyway V2 필요성과 위험 (실제 Flyway로 V1 적용 → 데이터 삽입 → V2 적용)
| 상황 | 결과 |
|---|---|
| 정상 데이터 + V2 | 성공. `flyway_schema_history = 1:true,2:true`, 백필된 `thread_root`가 규칙과 다른 행 0, V1 체크섬 `validate` 통과 |
| 기본안이 허용했던 불일치 행(루트가 답글)이 이미 있음 + V2 | **실패**: `violates foreign key constraint "fk_comments_thread"`. PostgreSQL 트랜잭션 DDL로 롤백 — 실패 후 `thread_root` 컬럼 0개, `flyway_schema_history = 1:true`(실패한 V2는 기록되지 않음) |
- V1은 병합·실행된 뒤에는 체크섬 때문에 수정할 수 없다. 따라서 채택 방법은 둘이다: **(a) V1이 병합되기 전에 V1을 고친다**(PR #6 기록을 다시 써야 하며 V2 불필요, 기존 DB가 없으므로 데이터 위험 없음), **(b) 병합 후 V2를 추가한다**(위 표처럼 불일치 데이터가 있으면 실패하므로 사전 점검 필요).
- 생성 컬럼(STORED) 추가는 테이블을 다시 쓰는 DDL이다. 이번 실험은 4만 행이며 **대용량 테이블에서의 잠금·소요 시간은 측정하지 않았다**(미검증).

### 5. 유지보수 복잡도 (같은 데이터 40,000행, 합성, 3회 측정)
| 항목 | 기본안(V1) | 대안(V1+V2) |
|---|---:|---:|
| 총 크기 | 약 13.2~13.3 MB | 약 17.5~17.7 MB (**+약 32%**) |
| 인덱스 크기 | 약 8.1 MB | 약 11.7 MB |
| 제약 수 | 13 | 13 (FK 2개 삭제, unique + FK 추가) |
| 인덱스 수 | 5 | 6 |
| 삽입 시간(ms, 3회) | 465 / 418 / 445 | 433 / 442 / 427 — **차이 없음(노이즈 수준)** |
- 생성 컬럼·unique 인덱스·FK가 늘어 스키마 이해 비용이 증가한다. 엔티티 코드는 변하지 않는다(미매핑 구성).
- 크기·시간은 합성 데이터 한 벌의 측정이며 개발 규모 밖으로 일반화하지 않는다.

## 정리 (판단 자료)
| | 기본안 유지 | 대안 채택 |
|---|---|---|
| 불변식 | 서비스 계산(RT-16)과 테스트가 지킨다. DB는 4가지 불일치를 허용 | DB가 직접 강제, UPDATE 경로까지 포함 |
| 엔티티 변경 | 없음 | 없음(미매핑 구성) |
| 스키마 | V1 그대로 | (a) V1 수정 또는 (b) V2 추가 |
| 비용 | 없음 | 인덱스 1개, 총 크기 +약 32%(이 데이터 기준), 오류 구분 저하 |
| 위험 | 서비스 버그가 트리 불일치를 DB에 남길 수 있음 | (b)는 기존 불일치 데이터가 있으면 V2 실패, 대용량 재작성 미측정 |

**의견(메인 세션, 결정 아님)**: 비용이 작고 되돌리기 쉬운 편이라, 방어 심층을 원한다면 **V1이 아직 병합되기 전인 지금이 가장 싼 시점**(a)이다. 반대로 모든 답글 삽입이 하나의 서비스 진입점(RT-24, 네이티브 `INSERT … SELECT`)을 거치고 RT-16 테스트가 루트 계산을 고정한다면 기본안으로도 충분하다는 판단이 가능하다. 후자의 "구성상 충분하다"는 아직 실행으로 확인되지 않았다.

## 확인하지 못한 것 [미검증]
- 네이티브 `INSERT … SELECT GREATEST(…)`(부모 `FOR SHARE`)와 대안 스키마의 결합, 동시성 시나리오.
- 복합 FK의 `@ManyToOne` 매핑.
- 대용량 테이블에서의 V2 잠금·소요 시간, 다른 PostgreSQL 버전, 다른 머신·CI에서의 재현(이 실험은 CI에서 실행하지 않음).
- 오류 매핑에서 `fk_comments_thread` 단일 이름이 실제로 문제가 되는지.
