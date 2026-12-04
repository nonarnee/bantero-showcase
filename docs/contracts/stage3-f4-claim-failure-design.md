# 3단계 F4 claim 반복 예외: 단계적 도입 정책과 CTO 상세 설계

- 작성: 2026-10-31. **문서 전용**이며 코드·운영 스키마·운영 마이그레이션은 바꾸지 않았다(후보 V2 는 테스트 리소스). 워커·정산·복구는 구현하지 않았다. ADR 0008 은 최종 승인 보류. **2026-10-31 CEO 가 §13 의 확정 대기 9건을 권고안대로 승인했다(§13).**
- 구분: **승인**(CEO 결정) / **CTO 제안**(권고, 미확정) / **`[결정 필요]`** / **`[미검증]`**(PostgreSQL 에서 실행하지 않은 동작). 이 문서의 SQL·락·동시성 동작은 모두 `[미검증]` 이다. X1~X7 실험(`stage3-r-p1-policy-and-experiments.md` §4)은 SQL 수준의 한정된 관찰이며 F4 설계를 검증하지 않았다.
- CTO 보고 생성 시 작업 트리가 실험 브랜치였고 #35·#36 문서가 없어 RT-58~84 본문·실험 결과·이전 제안 본문을 읽지 못했다고 CTO 가 밝혔다. 아래 §10·§11 의 대조는 이를 반영해 정리자가 직접 맞췄다.

## 1. 승인된 정책 (CEO 2026-10-31, 단계적 도입)
1. 작업별 오류와 시스템 전체 오류를 구분한다.
2. 실패 기록은 원래 claim 트랜잭션의 롤백과 **독립적으로 보존**한다.
3. 특정 작업을 **안전하게 식별할 수 없는** 예외는 작업별 실패로 집계하지 않는다.
4. 작업별 오류는 **3회 상한, 1분·5분 backoff** 를 기본으로 한다.
5. 3회 도달 시 **`FAILED(CLAIM_FAILED)`** 로 종결하며, 예약이 남아 있으면 **같은 트랜잭션에서 해제**한다.
6. **재선택 방지 조건을 명시적으로 설계**한다.
7. 시스템 오류는 작업 실패 횟수로 집계하지 않고 워커 실행을 제한하는 **별도 회복 정책**을 쓴다.
8. `BUDGET_INCONSISTENT` 는 일반 작업별 오류와 **구분**하고 예산 정합성 문제로 **경고·조사**한다. **임의로 예약을 해제하거나 소비값을 보정하지 않는다.**
9. 진단 로그에 **phase, SQLState, 예외 클래스명** 포함은 승인. 사용자 본문·SQL 바인딩 값·자격 증명 등 민감 정보는 기록 금지.
10. `claim_failure_count` 와 재선택 시점 저장 방식은 CTO 가 스키마·트랜잭션·fencing 조건을 구체화한 뒤 CEO 가 확정한다. **승인된 정책을 이유로 바로 운영 스키마를 바꾸지 않는다.**
- 이에 따라 내부 코드 `CLAIM_FAILED` 가 사용된다(공개 매핑은 미매핑 기본 규칙으로 `GENERATION_FAILED`). 계약의 "`BUDGET_INCONSISTENT` 를 별도 트랜잭션에서 `FAILED(BUDGET_INCONSISTENT)` 로 닫는다"(§3.1.3)는 승인 8 과 어긋나 **대체 대상**이다(CTO D-1).

## 2. 확인된 문제 (계약·후보 스키마 대조, 실행 없음)
| # | 내용 | 근거 |
|---|---|---|
| F4 본체 | claim 중 예외는 전부 롤백되고 `attempt_count` 도 오르지 않아 같은 행이 다시 pick 된다(계약 §3.1.4 #27 의 공백). 실제 피해는 무한 실패보다 **앞줄 막힘**이다: poison 이 가장 오래된 `next_attempt_at` 이라 단일 스레드가 매번 먼저 고른다. 그래서 재선택 방지(backoff)가 종결(3회)보다 먼저 가치가 있다 | 계약 §3.1.4 #27, pick 의 `order by next_attempt_at`(X6 PICK) |
| D-1 | 계약 §3.1.3 의 `FAILED(BUDGET_INCONSISTENT)` 별도 닫기가 승인 8(경고·조사, 임의 해제 금지)과 충돌 | 계약 §3.1.3 |
| D-3 | pick 은 DB `now()`(X6), 계약 §4 는 `Clock` 파라미터. 구현 전 하나로 정해야 함. CTO 설계는 `:now`(Clock)로 통일 | `X6CleanupVsClaimRaceTest`, 계약 §4 |
| D-4 | 후보 CHECK 는 FAILED 면 `reserved_budget_date` 가 NULL 이어야 한다. 예산 `(c)` 가 0행인데 작업만 FAILED 로 커밋하면 "임의 해제"가 되므로 종결 전체를 롤백해야 한다 | 후보 V2 예약-상태 CHECK |
| D-5 | claim 인덱스는 QUEUED 부분 인덱스뿐이라 RUNNING 만료 분기를 덮지 못한다(기존 미결) | 후보 V2, 계약 §2 |
| 후보 부족(**해소**) | 후보 V2 에 `claim_failure_count` 컬럼과 `failure_code` 형식 CHECK(UPPER_SNAKE_CASE·40자)가 없었다 → PR #40 으로 후보 V2(테스트 리소스)에 추가하고 `F4CandidateColumnsTest` 6개로 DB 제약 수준을 고정했다(CI 성공, 운영 마이그레이션 아님) | 후보 V2, PR #40 |

## 3. 예외 분류표 (CTO 제안)
### 3.1 규칙
"귀속 가능" = ① jobId 가 같은 claim 트랜잭션의 PICK 결과 행에서만 취득되고 ② 예외가 그 작업 고유 입력을 쓰는 단계에서 난 경우. 로그 문자열·예외 메시지 파싱으로 jobId 를 얻는 것은 금지. 우선순위 R-A > R-B > R-C > R-D, 어느 것도 아니면 **기본값은 비집계**.
| 규칙 | 내용 |
|---|---|
| R-A 시스템 SQLState(phase 무관 우선) | 08(연결), 53(자원), 57(`57014` timeout 등), 40(교착·직렬화), 55(`55P03`), 25, 42(스키마·구문=전역 결함), XX, 0A → **시스템**, 집계하지 않음 |
| R-B 예산 구분 | 예산 단계 `(b)(c)` 0행, 또는 제약이 `ai_daily_budgets` 의 `ck_*` 인 23514 → **BUDGET_INCONSISTENT**, 집계하지 않음 |
| R-C COMMIT | COMMIT 단계 예외는 결과 불명 → 집계·기록하지 않음 |
| R-D 작업별 후보 | phase ∈ {MAP, TRIGGER_READ, JOB_UPDATE} 이고 R-A·R-B 가 아니면 작업별. **확정**: SQLState 22*, 23*(`ai_daily_budgets` 제외), 허용 목록 앱 예외 `JobDataException`. **잠정**: 그 밖의 미분류 앱 예외(집계하되 §3.3 방어 대상) |
PostgreSQL 예외는 `getCause()` 체인에서 `PSQLException` 을 찾아 SQLState·테이블·제약 이름만 읽는다(Spring 번역 예외 클래스만 보고 판단하지 않음).
### 3.2 phase × 예외
| phase | 예외 | 귀속 | 분류 | 집계 | 처리 |
|---|---|---|---|---|---|
| 스케줄러 최상단 | 어떤 예외든 | 불가 | 식별 불가 | X | 서킷 입력, WARN. 최상단 catch 필수(스레드 생존) |
| PICK | R-A 전부(풀 고갈 포함) | 불가(행 반환 전) | 시스템 | X | 서킷 입력 |
| PICK | 22/23/42, 행 파싱 실패, 앱 예외 | 불가 | 식별 불가 | X | 서킷 입력. 42 는 즉시 ERROR |
| MAP(행→객체) | `JobDataException` | 가능 | 작업별(확정) | O | 기록 tx |
| MAP | 미분류 `RuntimeException` | 가능(신원만) | 작업별(잠정) | O(§3.3 방어) | 기록 tx, 시그니처 수집 |
| TRIGGER_READ(락 없음) | 22*, 23* | 가능 | 작업별(확정) | O | 기록 tx |
| TRIGGER_READ | R-A | 가능하나 원인은 비귀속 | 시스템 | X | 서킷 입력 |
| 예산 `(b)(c)` | 0행 또는 `ck_ai_daily_budgets_*` 23514 | 작업은 알지만 원인은 예산 | BUDGET_INCONSISTENT | X(카운터와 분리) | 롤백, 보류, ERROR(§8) |
| 예산 `(d)` | 0행 | 정상 분기 | 오류 아님(한도 도달) | n/a | `FAILED(BUDGET_LIMIT)`(기존 규칙) |
| 예산 `(d)` | `ck_ai_daily_budgets_*` 23514 | 가능 | BUDGET_INCONSISTENT | X | `(b)(c)` 와 같음 |
| 예산 전체 | R-A | 불가 | 시스템 | X | 서킷 입력(예산 문장에는 작업 고유 입력이 없음) |
| 예산 전체 | 그 밖 | 불가 | 식별 불가 | X | 서킷 입력 |
| JOB_UPDATE(RUNNING 전이·취소·`BUDGET_LIMIT`·O1 정리) | 23*(작업 테이블), 22* | 가능 | 작업별(확정) | O | 기록 tx |
| JOB_UPDATE (**claim tx 안**, 행 락 보유) | 영향 0행 | 가능 | **불변식 위반**(INVARIANT, CEO 승인 2026-11-11) | X | 롤백, ERROR 로그, 서킷 비입력. 정상 경합으로 숨기지 않는다 |
| 기록 tx(2단계) 의 조건부 UPDATE(seen-fencing) | 영향 0행 | 가능 | **정상 경합일 수 있음**(다른 워커의 claim·완료·삭제로 행이 바뀐 경우, CEO 승인 2026-11-11). 모든 0행을 무조건 정상으로 보지 않는다 | X | 원인 구분은 §5.1 의 R1 상태 비교(판정표)로 정했고 PR #55 로 구현했다: 상태 비교로 정상 경합(SUPERSEDED·ALREADY_RECORDED·NOT_RECORDABLE·LOCK_BUSY)과 이상(ROW_MISSING·COUNT_REGRESSED·RESERVATION_MISMATCH)을 가르고, 락 아래 R2 0행은 항상 불변식 위반이다 |
| JOB_UPDATE | R-A | 가능하나 비귀속 | 시스템 | X | 서킷 입력 |
| JOB_UPDATE | 미분류 앱 예외 | 가능 | 작업별(잠정) | O | 기록 tx |
| COMMIT | 어떤 예외든 | 결과 불명 | 식별 불가 | X | 기록·모델 호출 안 함. 커밋됐다면 RUNNING 이 lease 복구로 처리. 서킷 입력 |
| RECORD(기록 tx 자체) | 어떤 예외든 | 가능 | 기록 실패(시스템 취급) | X | 최대 2회 재시도 후 포기, 서킷 입력 |
모델 호출·완료의 반복 실패는 이번 범위 밖이다(기존 Transient/Permanent/UNEXPECTED 와 `attempt<MAX`, 완료 tx 반복 실패는 lease 만료 → attempt 증가 → `LEASE_EXPIRED` 로 유한).
### 3.3 오판 피해와 방어
| 오판 | 피해 | 방어 |
|---|---|---|
| 시스템 오류를 작업별로 집계 | 정상 작업이 연쇄로 닫힘 | ① R-A 가 phase 보다 우선 ② 1·2회차 backoff(1분·5분)라 종결까지 최소 약 6분, 그 사이 서킷이 먼저 열림 ③ **확산 검출**: 같은 (예외 클래스, SQLState, phase) 가 10분 안에 서로 다른 jobId 3개 이상 → 전역 결함 승격(서킷 open, 이후 집계 중단, ERROR) ④ **종결 가드**: 서킷이 열렸거나 확산 판정이 최근 10분 안에 있으면 시스템 결함 의심으로 보고 **작업별 실패 기록과 종결을 건너뛴다**(count·재선택 시각 불변, §13 #5 정정 이력 참조) |
| 작업별 poison 을 시스템으로 분류 | 안 닫히고 서킷이 반복 열려 처리량 저하 | 같은 jobId 가 서킷 open 주기에서 3회 이상 마지막 pick 이면 ERROR "suspect poison"(자동 종결 없음, 운영자 조사) |
| 잠정 예외를 집계했는데 실제로는 코드 결함 | 정상 작업이 닫힐 수 있음 | ③④. 큐에 2건 이하면 확산 검출이 작동하지 않아 2건이 닫힐 수 있고 이는 감수 |
| COMMIT 응답 유실을 실패로 기록 | RUNNING 이 된 작업을 QUEUED 로 되돌림 | R-C 로 기록 안 함. 기록해도 `status='QUEUED' and attempt_count=:seen` fencing 에서 0행 |
### 3.4 `[결정 필요]` "안전한 식별"의 해석
| 안 | 내용 | 결과 |
|---|---|---|
| 엄격 | 확정 허용 목록(22*, 23*, `JobDataException`)만 집계 | 미분류 앱 예외 poison(행 데이터 NPE 같은 가장 흔한 형태)이 안 닫혀 F4 가 남고 서킷이 반복 열려 큐가 느려짐 |
| 관대+방어(CTO 권고) | 신원(PICK 행)이 확실하고 phase 가 작업 입력 단계이며 R-A·R-B 가 아니면 집계하고 확산 검출·종결 가드로 방어 | 방어가 작동하는 한 대량 닫힘을 막음(`[미검증]`) |
뒤집히는 조건: 확산 검출 오탐이 잦거나 큐가 항상 2건 이하라 확산을 판별할 수 없으면 엄격 안.

## 4. 스키마 (후보 V2 기준 제안, 운영 마이그레이션 없음 — 승인 10)
### 4.1 `claim_failure_count`
| 항목 | CTO 제안 | 비고 |
|---|---|---|
| 위치 | `ai_reply_jobs.claim_failure_count integer not null default 0` | `attempt_count` 가 같은 행에 있어 별도 테이블 불필요 |
| CHECK | `check (claim_failure_count >= 0)` | 상한(3)은 DDL 에 넣지 않는다(설정값과 불일치 위험, O3 와 같은 이유) |
| 선택 CHECK | `failure_code = 'CLAIM_FAILED'` 이면 `claim_failure_count >= 1` | 방어층 `[결정 필요]` |
| 리셋 | claim 성공 UPDATE 가 `claim_failure_count = 0` 을 같이 씀(권고) vs 평생 누적 | 성공은 "그 작업은 claim poison 이 아니다"의 증거. `[결정 필요]` |
| 종결 후 | 값 유지(진단용) | |
| 마이그레이션 | 상수 기본값 `ADD COLUMN … NOT NULL DEFAULT 0` 은 PG11+ 에서 재작성 없다고 알려져 있음 `[미검증]` | 엔티티 매핑 또는 `EntityColumns` 집합 비교 시험 갱신 필요 |
### 4.2 재선택 시점 저장 방식
| 대안 | pick 인덱스 | 후보 CHECK 정합 | 정상 Transient 의 `next_attempt_at` 와 충돌 | 마이그레이션 | 평가 |
|---|---|---|---|---|---|
| (i) `next_attempt_at` 재사용(QUEUED) | 변화 없음(QUEUED 부분 인덱스 범위) | 영향 없음 | 의미("다음 claim 가능 시각")가 같고 QUEUED 에서 claim 만 쓰므로 덮어쓰기 충돌 없음. 구분은 `claim_failure_count>0`(성공 시 리셋 가정) | 없음 | 비용 0 |
| (ii) 별도 `claim_retry_at` | 범위 하나만 인덱스, 나머지 필터 | 영향 없음, NULL 관리 규칙 증가 | 두 시각 중 최종 규칙 필요 | 컬럼+인덱스 재검토 | 변경 면적 최대, 이득 작음 |
| (iii) RUNNING 만료는 `lease_until` 연장 | 부분 인덱스가 RUNNING 을 덮지 못함(D-5) | `(status='RUNNING')=(lease_until is not null)` 충족 | Transient 는 QUEUED 에서만이라 충돌 없음, `lease_until` 의미가 일시 변함 | 없음 | RUNNING 에는 (i) 를 쓸 수 없음(pick 술어에 `next_attempt_at` 없음) |
**CTO 권고**: (i)+(iii) 병용 + `claim_failure_count` 한 컬럼. 새 시각 컬럼 없음. 뒤집히는 조건: 계약 미결의 `visible_at` 단일 컬럼 채택 시 수렴, 감사·UI 가 claim 대기와 Transient 대기를 구분해야 하면 (ii).
RUNNING 만료 poison: 기록 tx 가 `lease_until=:now+backoff` 로 연장(attempt·소비 불변), 3회째 `FAILED(CLAIM_FAILED)`·lease NULL·예산 접근 없음. 원래 워커가 연장된 lease 안에 완료하면 fencing(`attempt_count=n`)으로 수용되고, 종결 뒤 완료는 0행이라 호출 비용이 낭비된다(수용). `attempt=MAX` 복구 대상은 원래 `LEASE_EXPIRED` 인데 claim 반복 실패 종결 시 `CLAIM_FAILED` 가 원인을 덮으므로 로그에 attempt·이전 상태를 남긴다.

## 5. 실패 기록 트랜잭션
### 5.1 F4 2단계 확정: 잠금 후 검증 R1·R2 (CEO 승인 2026-11-11, 구현 브랜치 `feat/api-claim-failure-record`, 로컬 구현·시험·커밋까지 승인)
아래 5.2 의 원안(S0·S1·S2, 조건부 UPDATE 한 문장)은 UPDATE 0행의 원인을 구분할 수 없다. 2단계는 **같은 트랜잭션에서 행 락을 잡고 현재 값을 읽어 정상 경합과 이상 상태를 판정한 뒤 갱신**하는 구조로 정정한다. **운영 마이그레이션은 필요 없다**: 운영 V2 에 `claim_failure_count`·CHECK 2종·부분 인덱스가 이미 있고 claim 성공 시 리셋(`startRunning`)도 구현돼 있다.
```sql
-- R0 (트랜잭션 로컬)
select set_config('lock_timeout', '2000ms', true);  select set_config('statement_timeout', '5000ms', true);  -- statement_timeout 은 lock_timeout 보다 커야 한다(같으면 락 경합이 57014 가 되어 LOCK_BUSY 가 아니라 RECORD_FAILED 가 된다)
-- R1: 행 락 + 현재 세대 읽기. 이 락은 R2 까지 같은 트랜잭션에서 유지된다. 락 대기 초과는 lock_timeout 의 55P03(NOWAIT 은 쓰지 않는다)
select status, attempt_count, claim_failure_count, reserved_budget_date from ai_reply_jobs where id = :id for no key update;
-- (Java) R1 결과를 seen 과 비교 → 판정표(아래). 진행할 때만 R2. :until = 락을 얻은 뒤 한 번 계산한 now + (count 0 이면 60초, 아니면 300초)
-- R2: 정산·상태·예약은 건드리지 않는다. 더 긴 대기를 단축하지 않도록 greatest
update ai_reply_jobs set claim_failure_count = claim_failure_count + 1,
       next_attempt_at = case when status = 'QUEUED'  then greatest(next_attempt_at, :until) else next_attempt_at end,
       lease_until     = case when status = 'RUNNING' then greatest(lease_until, :until)     else lease_until end,
       updated_at = :now
 where id = :id and status = :seenStatus and attempt_count = :seenAttempt and claim_failure_count = :seenCount
returning claim_failure_count;
```
- **CHECK 통과**: R2 는 `status`·`attempt_count`·`reserved_budget_date`·`failure_code` 를 바꾸지 않으므로 `ck_ai_reply_jobs_reservation`·`_lease`·`_failure`·`_failure_code_format`·`_claim_failures`·`_claim_failed_count` 를 그대로 통과한다(QUEUED attempt 0·QUEUED attempt ≥ 1·RUNNING 분기를 RT-98 로 실행 확인). 예약 날짜는 `ck_ai_reply_jobs_reservation` 상 status·attempt 가 같으면 항상 같으므로 R2 의 WHERE 에서 빼고 R1 의 Java 비교에만 둔다.
- **판정표(R1 결과 대 seen = claim 이 PICK 행에서 읽은 status·attempt_count·claim_failure_count·예약 날짜)**

| R1 결과 | 판정 | 로그 | 서킷 |
|---|---|---|---|
| status 또는 attempt_count 가 다름(다른 워커 claim·완료·취소·세대 변경) | **정상 경합** `SUPERSEDED` | INFO | 비입력 |
| 기록 대상 상태(QUEUED·RUNNING)가 아님 | 정상 경합 `NOT_RECORDABLE` | INFO | 비입력 |
| 같은 세대에서 count > seen(이미 기록됨) | 정상 경합 `ALREADY_RECORDED`(안전한 과소 집계) | INFO | 비입력 |
| R1 이 lock_timeout 으로 55P03 | 정상 경합 `LOCK_BUSY`(재시도하지 않음) | INFO | 비입력 |
| 행 없음 | **이상** `ROW_MISSING`(어떤 코드도 작업 행을 삭제하지 않는다) | ERROR | 비입력 |
| 같은 세대에서 count < seen | **이상** `COUNT_REGRESSED`(리셋은 attempt+1 과 함께만) | ERROR | 비입력 |
| 같은 status·attempt·count 인데 예약 날짜가 다름 | **이상** `RESERVATION_MISMATCH` | ERROR | 비입력 |
| 전부 일치했는데 락 아래 R2 가 0행 | **이상(불변식 위반)** `UPDATE_ZERO_UNDER_LOCK` | ERROR | 비입력 |
| 그 밖의 예외(연결 계열만 최대 2회·합계 5초 재시도) | `RECORD_FAILED` | WARN | **입력**(성공 보고는 하지 않음) |

> **알려진 동작(CEO 수용 2026-11-12)**: 재시도 여부는 실패 *뒤에* 5초 deadline 을 검사한다. `statement_timeout`(5초)이 deadline(5초)과 같아, 문장 타임아웃(57014)으로 끝난 시도는 이미 deadline 에 닿아 재시도하지 않는다. 즉 실제로 재시도되는 것은 빠르게 실패하는 연결 계열 오류(08xxx 등)뿐이다. 서킷 입력은 늘지 않아 안전하며, 합계 5초는 엄격한 상한이 아니다(마지막 시도가 deadline 직전에 시작하면 R1 2초 + R2 5초까지 갈 수 있다). deadline 을 올리거나 재시도 대상을 바꾸는 것은 별도 결정이다.

모든 0행을 정상으로 보지 않는다: 정상 경합은 R1 의 상태 비교로만 판정하고, 락을 쥔 R2 의 0행은 항상 불변식 위반이다.
- **seen 취득**: `JobRow` 가 `claim_failure_count` 를 읽고 `ClaimSeen` 을 `ClaimFailure` 에 싣는다. MAP 실패(`RowMappingException`)는 세대 네 컬럼(status·attempt_count·claim_failure_count·예약 날짜)을 먼저 읽은 경우에만 seen 을 가진다. **세대를 확인하지 못하면 현재 행이 pick 가능하다는 이유만으로 횟수를 올리지 않는다**: 기록을 건너뛰고 1단계의 진단·서킷 경로에만 맡긴다.
- **기록 대상**: 귀속 가능한 작업별 오류(`JOB_SPECIFIC` + jobId + seen)만. `INVARIANT`·`BUDGET_INCONSISTENT`·시스템·식별 불가·COMMIT 불명은 count 를 올리는 기록 대상이 아니다(기존 정합성 경고 정책 유지). `BUDGET_INCONSISTENT` 는 F4 3a 에서 count 비집계 **보류**(§8, 가시 시각만 +1시간)로 처리한다.
- **시스템 결함 의심 가드(임시, 3단계 종결 가드의 선행)**: 서킷이 열려 있거나(막지 않는 모드 포함), 이번 실패로 확산이 승격됐거나, 열림·승격 후 확산 창(10분) 안이면 기록을 건너뛴다. 서킷·확산 상태를 모두 갱신한 **뒤의** 상태로 판정한다. 승격 전의 실패는 이미 기록돼 있을 수 있으나 2단계 기록은 종결이 아니라 지연(+1분·+5분)이라 감수한다.
- **3회 이후**: 종결하지 않고 5분 backoff 를 반복한다. count 가 3 에 처음 도달하면 ERROR 1회, 이후는 jobId 별 60초 샘플링 WARN. **이것은 3단계 종결 이전의 임시 정책이다. `FAILED(CLAIM_FAILED)` 와 예약 해제(c)는 F4 3단계.**
- **설정**: `bantero.ai.worker.claim-failure-record.enabled`(기본 true). false 면 1단계 동작 그대로 — 분류·로그·서킷·확산 검출은 유지하고 작업 행을 읽거나 쓰지 않는다. 다른 수치(1분·5분·2초·재시도 2회·5초)는 설계 확정값이며 설정으로 열지 않는다.
- **알려진 제한(2단계 병합 시점의 서술)**: Transient 로 RUNNING→QUEUED 가 되면 `claim_failure_count` 가 0 으로 내려가지 않아 다음 실패의 backoff 가 처음부터 5분일 수 있고 "3회 도달" ERROR 가 이르게 나올 수 있다(claim 성공 시 리셋). **F4 3b(PR #67, 병합 `7d642df`)가 이 결정을 구현했다: `transientFailure` 의 QUEUED 복귀 분기에서만 count 를 0 으로 되돌린다(정산표 #19). PR #67 병합 전의 main 은 이 서술대로 동작했다.**
- **락 순서**(2단계 서술, 종결 경로는 3b 구현 상태 참조): 이 트랜잭션은 `ai_reply_jobs` 한 행만 잡고 예산·comments 를 건드리지 않는다. **3b 의 종결(PR #67, 병합됨)은 예약이 있을 때 예산 행도 잡으며 작업 행 → 예산 행 순서다.** 락을 쥔 채 다른 락을 기다리지 않으므로 교착 사이클에 참여할 수 없다는 **논증**이며, 인터리빙 시험(RT-90)은 정해진 경우의 관찰이지 증명이 아니다.
- **검증 범위(로컬 Testcontainers PostgreSQL 17.11, 2026-11-11)**: R0·R1·R2 SQL 은 실제 실행·시험했다(RT-87·88·90·91·92·96·98·99). 운영 규모·다중 인스턴스 성능과 장시간 동작은 미검증이다. 아래 5.2 의 S1 종결 분기·S2 는 **실행하지 않았다(`[미검증]`)**.

### 5.2 원안(3단계 종결 분기 포함, 2단계에서 사용하지 않음, `[미검증]`)
3단계 착수 시 위 R1·R2 구조로 종결·예약 해제 분기를 다시 설계한다(S1 의 CASE 종결과 S2 `(c)` 를 그대로 쓰지 않는다).

러너는 비트랜잭션이다. claim 빈이 던진 예외를 catch 한 뒤 별도 빈 `ClaimFailureRecorder.record(ctx, classification)`(`@Transactional`, 새 tx)를 호출한다. claim tx 는 이미 롤백되어 락이 풀렸다. `ctx` 는 PICK 행 직후에만 jobId 를 설정하고 `seenStatus·seenAttempt·seenCount·seenReservedDate·phase` 를 담는다. 시각은 기록 tx 에서 `Clock` 으로 한 번 계산(R3.1)하고, 예산 날짜는 새로 계산하지 않고 작업이 쥔 `seenReservedDate` 로 해제한다.
```sql
-- S0: 기록 tx 의 대기 상한(트랜잭션 로컬)
select set_config('lock_timeout', '2s', true);
-- S1: 한 문장으로 count+1, 재선택 시각, 종결 판정 (:claimMax=3)
update ai_reply_jobs set
  claim_failure_count = claim_failure_count + 1,
  status = case when claim_failure_count + 1 >= :claimMax then 'FAILED' else status end,
  failure_code = case when claim_failure_count + 1 >= :claimMax then 'CLAIM_FAILED' else failure_code end,
  reserved_budget_date = case when claim_failure_count + 1 >= :claimMax then null else reserved_budget_date end,
  lease_until = case when claim_failure_count + 1 >= :claimMax then null
                     when status = 'RUNNING' then :now + (case claim_failure_count when 0 then interval '1 minute' else interval '5 minutes' end)
                     else lease_until end,
  next_attempt_at = case when claim_failure_count + 1 < :claimMax and status = 'QUEUED'
                         then :now + (case claim_failure_count when 0 then interval '1 minute' else interval '5 minutes' end)
                         else next_attempt_at end,
  updated_at = :now
where id = :id and status = :seenStatus and attempt_count = :seenAttempt
  and claim_failure_count = :seenCount
  and reserved_budget_date is not distinct from :seenReservedDate
returning status, claim_failure_count;
-- S2: S1 이 1행이고 returning status = 'FAILED' 이며 :seenReservedDate 가 null 이 아닐 때만 (c)
update ai_daily_budgets set reserved_calls = reserved_calls - 1
 where budget_date_utc = :seenReservedDate and reserved_calls > 0;
```
- UPDATE 의 우변은 모두 갱신 전 값이다(`[미검증]` PG 동작). backoff 는 갱신 전 count 로 분기: 0 → 1분, 1 → 5분, 2 → 종결. 구현은 `:nextAt` 파라미터 바인딩으로 CASE 를 줄일 수 있다.
- CHECK 충족(갱신 후 행 기준): QUEUED(a=0) 비종결은 예약 날짜 유지, QUEUED(a≥1) 비종결은 날짜가 원래 NULL, RUNNING 비종결은 `lease_until` NOT NULL, 종결은 FAILED + `failure_code` + lease·날짜 NULL.
- fencing 역할: `status` — 다른 워커가 claim 했거나 종료된 경우·COMMIT 유실 후 실제 커밋된 claim 을 0행으로 막음 / `attempt_count` — 세대가 바뀐 작업 보호(기존 fencing 형식) / `claim_failure_count=:seenCount` — 같은 실패의 중복 기록 방지(기록 tx 재시도·재전송 멱등, 다른 워커 실패를 가려도 과소 집계 방향이라 안전) / `reserved_budget_date is not distinct from` — `(c)` 가 읽은 날짜와 같은 날짜로만 해제.
- 종결 순서: S1(작업 UPDATE, 락 계급 3) → S2(예산 `(c)`, 계급 4). **`(c)` 가 0행이면 트랜잭션 전체를 롤백**한다(S1 도 취소, 작업은 QUEUED·count 불변). 작업만 FAILED 로 커밋하면 "임의 해제"가 되고 D-4 와 충돌한다. 이를 BUDGET_INCONSISTENT 로 분류하고(§8) 카운터에는 포함하지 않는다. 예산 행·소비값·예약값은 이 경로 어디서도 쓰지 않는다.
- 기록 tx 자체가 실패하면: DB 중단·풀 고갈은 claim 도 실패한 상태라 카운터 불변·계속 후보이고 연속 실패가 서킷으로 간다. S1 의 `55P03`(다른 워커가 락 보유)은 INFO 로 포기하며 서킷 연속 카운트에 넣지 않는다(정상 경합). 기록 SQL 의 결정적 오류(구현 결함)는 같은 작업을 반복 선택해 F4 가 재발하므로 기록 실패는 같은 jobId 여도 서킷 입력이고, 열린 뒤에도 같은 jobId 가 마지막 pick 이면 suspect poison 알람이다. 기록 tx 재시도는 시계·네트워크 오류일 때만 최대 2회·합계 5초(seen-fencing 이라 멱등).
- 기록과 다른 워커 claim 의 경쟁(모두 `[미검증]`): A 롤백 후 B 가 claim 성공 → A 의 S1 은 0행(로그만) / B claim 중 A 기록 도착 → A 가 행 락 대기(최대 2초), B 커밋이면 0행·롤백이면 진행 / 같은 `seenCount` 로 두 기록 → 뒤쪽 0행(1건 과소 집계, 안전 방향) / 종결 UPDATE 와 동시 pick → 행 락을 쥐므로 `SKIP LOCKED` 가 건너뜀(X6-1 은 정리 UPDATE 에 대한 같은 형태를 관찰) / 종결 뒤 낡은 워커 Transient → `status='RUNNING'` 이 아니라 0행(X6-3 형태).

## 6. 재선택 방지 (CTO 제안)
pick 은 기존 술어 그대로이며 **새 영구 술어를 넣지 않는다**: QUEUED 는 `next_attempt_at <= :now`, RUNNING 만료는 `lease_until < :now`, `for no key update skip locked`. 부분 인덱스(QUEUED 한정)를 쓰려면 QUEUED 질의와 RUNNING 만료 질의를 분리해야 한다(D-5, 기존 미결). `claim_failure_count < 3` 같은 상태 술어를 넣으면 그것이 금지된 단순 제외다.
- "단순 제외 금지"와 충돌하지 않는 이유: 제외 기준이 **시각**이라 자동으로 풀리고(최대 5분), 3회째 실패 기록이 종결시켜 영구 QUEUED 가 남지 않는다. 실패한 작업은 `next_attempt_at` 이 미래로 밀려 풀린 뒤에도 정상 작업보다 뒤에 놓여 앞줄 막힘이 해소된다.
- 시스템 오류·워커 정지만 이어질 때는 카운트가 오르지 않아 종결이 일어나지 않는다. 이 체류는 설계상 상한이 없고 의도된 설계(시스템 오류는 작업 책임이 아님)이며, 그동안 최초 시도 작업(attempt=0)은 일일 한도 슬롯 1개를 쥐고 UTC 자정 뒤에는 rebase 경로가 해제하며 한도 도달 시 `FAILED(BUDGET_LIMIT)`(승인 정책). 알람으로 운영자가 개입한다. 작업별 오류만 있을 때 첫 실패에서 종결까지 최소 6분 + 3 폴링 주기 동안 예약 슬롯 1개를 쥔다.

## 7. 시스템 오류 서킷 (CTO 제안, 승인 7 의 구체화)
| 항목 | 설계 |
|---|---|
| 입력 | 폴링 결과: {성공, 시스템, 식별 불가, 기록 실패, 작업별, BUDGET_INCONSISTENT, 정상 경합}. 작업별·BUDGET·경합은 서킷에 영향 없음 |
| closed → open | 연속 **K=5**(시스템+식별 불가+기록 실패). 서로 다른 jobId 요건은 두지 않는다(같은 jobId 반복도 열어야 기록 실패 루프를 막음). 성공 폴링 1회가 카운터를 0 으로. 즉시 open: SQLState 42, 확산 검출 |
| open 간격 | 30초 → 1분 → 2분 …, 상한 15분, 지터 ±20% |
| half-open | 간격 후 탐침 1회: 1단계 연결 점검(2초 타임아웃), 통과 시 2단계 정상 pick 1회. 실패 시 간격 2배로 재 open |
| 탐침 작업 | 정상 pick(가장 오래된 후보). 마지막에 poison 이 걸리면 작업별 처리(count++, backoff) |
| 종료 | 탐침 pick 이 시스템 오류 없이 끝나면 closed. 간격 지수는 5분간 재개방이 없으면 초기화 |
| 상태 저장 | **인스턴스 메모리(권고)**: DB 장애 시 DB 상태를 읽고 쓸 수 없음. 다중 인스턴스는 독립 판단(문제 인스턴스만 정지해 격리 유리). 재시작 시 초기화는 수용, 크래시 루프는 오케스트레이터 제한. 인스턴스 간 공유는 `[결정 필요]` |
| 대량 닫기와의 관계 | 작업 실패 횟수와 분리. 서킷이 열려 있으면 claim 자체를 하지 않아 카운터가 오르지 않고, 열려 있는 동안·직후 10분은 종결 가드로 작업별 기록과 3회째 종결을 건너뜀 |
| 알람 | open 진입 ERROR(1회), 15분 상한 도달 ERROR, suspect poison, BUDGET_INCONSISTENT ERROR |

## 8. BUDGET_INCONSISTENT (승인 8 반영, CTO 제안)
| 구분 | 이전 제안(계약 §3.1.3 등) | 이번 CEO 조건 |
|---|---|---|
| 취급 | 작업별 종결 특수형, 별도 tx 로 `FAILED(BUDGET_INCONSISTENT)` | 일반 작업별 오류와 분리, 경고·조사 |
| 집계 | 즉시 종결이라 카운터와 무관 | 카운터에 포함하지 않음 |
| 예산 | 건드리지 않음 | 건드리지 않음, 임의 해제·보정 금지 |
| 작업 상태 | FAILED | **선택 필요**(아래) |
### 작업 상태 `[결정 필요]`
| 안 | 동작 | 장점 | 단점 |
|---|---|---|---|
| A 계약 안 | 작업을 `FAILED(BUDGET_INCONSISTENT)`. CHECK 가 예약 NULL 을 요구해 작업 쪽 예약이 사라짐 | 사용자 상태 확정 | 작업 쪽 예약만 비워져 이중 장부 불일치가 감사에 안 보일 수 있고 조사 증거가 줄며 "임의 해제" 논란 |
| **B 보류(CTO 권고)** | 롤백 후 별도 tx 로 가시 시각만 +1시간(QUEUED 는 `next_attempt_at`, RUNNING 은 `lease_until`). 예약·카운터·예산 불변, ERROR | 증거 보존, 새 상태 불필요, 조사 후 정상 재개 | 작업이 QUEUED("준비 중")로 체류. 운영자 개입 전제 |
| C 워커 정지 | 서킷의 별도 INTEGRITY 상태, 수동 해제 | 가장 보수적 | 정상 날짜 작업도 정지(금전 한도는 `reserved_calls>0` 조건·CHECK 로 이미 지켜짐) |
뒤집히는 조건: "준비 중 무한 체류"를 허용 못 하면 A. 보류 문장 `update ai_reply_jobs set next_attempt_at = :now + interval '1 hour' … where id=:id and status=:seenStatus and attempt_count=:seenAttempt and claim_failure_count=:seenCount`(RUNNING 은 `lease_until`) `[미검증]`.
**구현(F4 3a, 브랜치 `feat/api-budget-inconsistent-hold`, 로컬 구현·시험·변이 검증·커밋까지 CEO 승인 2026-11-14, push·PR 생성 승인 2026-11-16, **PR #66 으로 main 병합 완료(`7e49f69`, 2026-11-16)** — 병합 완료, 명시적 CEO 병합 승인 근거 미확인(두 PR 본문은 push·PR 생성까지만 승인으로 적었고 병합 승인 기록은 확인되지 않았다. 병합 수행 계정은 `nonarnee` 이며 이것이 승인 자체를 증명하지는 않는다. 사후 승인으로 소급하지 않는다))**: B 보류를 §5.1 의 잠금 후 검증 구조(R0·R1·판정·R2 자리에 보류 UPDATE)로 구현했다. `BUDGET_INCONSISTENT`(예산 단계의 불변식 0행·SQLState 23514)로 claim 이 롤백되면 새 트랜잭션에서 R1 로 행 락을 잡고 seen(status·attempt·count) fencing 을 판정한 뒤 `next_attempt_at`(QUEUED)·`lease_until`(RUNNING)만 `greatest(현재, now+1시간)` 으로 미룬다. 작업 상태·시도·`claim_failure_count`·예약 날짜·예산은 바꾸지 않는다. 정상 경합(SUPERSEDED·ALREADY_RECORDED·NOT_RECORDABLE·LOCK_BUSY)·이상(락 아래 0행 등)·보류 성공은 서킷 비입력이고 **보류 트랜잭션 자체의 실패(HOLD_FAILED)는 ERROR 로 진단하고 서킷에 입력**한다. 시스템 결함 의심 가드는 적용하지 않는다(보류는 시각만 미루는 보수적 쓰기이고 이 분류는 연결·자원 오류보다 뒤에 온다). 설정 `claim-failure-record.enabled=false` 면 보류도 하지 않는다(1단계 동작). 1시간은 설정으로 열지 않는 확정값이다. **한계**: 보류 트랜잭션이 실패하면 같은 작업이 매 폴링 다시 선택되는 반복은 해소되지 않는다(진단·서킷 입력으로 알릴 뿐). 보류 SQL 은 실제 PostgreSQL 에서 실행·시험했으나(`AiWorkerBudgetHoldTest`, RT-95 일부) 운영 규모·다중 인스턴스·장시간 동작은 검증하지 않았다.
조사 절차: ① ERROR 로그(jobId, phase `BUDGET_B/C/D`, kind, SQLState·예외 클래스·원인 클래스 — `ClaimFailureLogger` 경계상 이것만 남는다. 상태·attempt·`claim_failure_count`·예약 날짜·제약 이름은 로그에 없으므로 DB 에서 조회한다) ② 감사 쿼리 I4(날짜별 `reserved_calls` 대 예약 보유 작업 수, 예산 행 없는 날짜의 작업 포함)와 I5(`sum(consumed)` 대 `sum(attempt_count)`), `REPEATABLE READ READ ONLY` ③ 운영자가 원인 파악 후 수동 정정(CEO 승인 영역, 코드는 자동 보정 금지) ④ 보류 시각이 지나면 자동 재시도, 여전히 불일치면 다시 보류·ERROR.

## 9. 진단 로그 (승인 9 의 구체화, CTO 제안)
| 항목 | 판정 |
|---|---|
| jobId, status, failureCode, attempt, `claim_failure_count`, phase(고정 enum), SQLState, 예외 클래스명(원인 체인 포함), 예약 날짜 | 허용 |
| 제약·테이블 이름 | 허용(스키마 메타데이터, 값 없음; 예산 구분 분류에도 필요) |
| 댓글 본문, 프롬프트, SQL 바인딩 값, 자격 증명, 모델 응답 | 금지 |
| `PSQLException.getMessage()`·`getServerErrorMessage().getDetail()`·`getHint()` | 금지(Detail 에 행 값이 들어감) |
| 스택 트레이스 전체 출력(`log.error(msg, e)`) | 금지(예외 메시지가 함께 출력됨). 프레임(클래스·메서드·줄)만 직접 포매팅해 DEBUG |
| Spring/Hibernate 래핑 예외 메시지, SQL·바인딩 로그 | 금지, 운영에서 끔 |
레벨: 작업별 1·2회 WARN / 3회 종결·BUDGET_INCONSISTENT·서킷 open·suspect poison·확산 승격 ERROR / 시스템·식별 불가 개별 폴링 WARN(분당 상한 샘플링) / 정상 경합·half-open·closed 복귀 INFO·DEBUG.

## 10. 이전 제안(`stage3-r-p1-policy-and-experiments.md` §5)과 달라진 점 (정리자 대조)
| 항목 | 이전 | 이번 |
|---|---|---|
| BUDGET_INCONSISTENT | 즉시 종결 특수형으로 통합 | 분리·비집계·보류(권고), 임의 보정 금지(승인 8) |
| 분류 | A~F(작업 귀속 D, 불명 F 기본 귀속) | R-A~R-D + "식별 불가" 개념, 안전 식별 해석 `[결정 필요]`, 확산 검출 |
| 대량 닫기 방어 | 10분 창 M 건 초과 시 중단 | 확산 검출(서로 다른 jobId 3개)과 종결 가드로 대체 |
| 서킷 입력 | 연속 K 회 + 서로 다른 jobId 2개 이상 | 서로 다른 jobId 요건 제거(기록 실패 루프 방지), 확산 검출에서만 사용 |
| 시계 | 미언급 | pick·기록 모두 `Clock` 파라미터(D-3) |
| 재선택 시각 | 미정 | (i)+(iii), 새 시각 컬럼 없음 |
| 리셋 | 미언급 | claim 성공 시 0 으로 리셋(권고) `[결정 필요]` |

## 11. 테스트 계획 (모두 미작성·미실행)
CTO 는 RT-73~84 본문을 읽지 못해 주제별 신규 번호 RT-85~99 로 제시했다. 정리자의 대응 추정(CTO 확인 아님)은 아래 표 끝에 적었다. **RT-73~84 와 RT-85~99 는 구현 전에 하나로 합쳐야 한다(`[결정 필요]`)**.
| RT | 시나리오 | 기대 | 변이 확인 대상 | 수준 |
|---|---|---|---|---|
| RT-85 | 분류표 단위 시험(phase × SQLState 08/53/57/40/55/42/22/23, 앱 예외, 타임아웃) | 표와 일치, jobId 는 PICK 행 이후에만 | R-A 우선순위 제거, jobId 를 PICK 이전에 채움 | 단위 |
| RT-86 | PICK 단계 예외 | 어떤 작업도 집계 안 됨, 서킷 입력만 | PICK 예외를 작업별로 | 서비스 |
| RT-87 | 기록 tx: count+1, 1분/5분 backoff, 3회째 종결 | `next_attempt_at` +1분·+5분, 3회째 `FAILED(CLAIM_FAILED)`, 예약 해제 | `>=`→`>`, backoff 순서 교환 | PG |
| RT-88 | 롤백 독립성: claim tx 롤백 후 기록 tx 커밋 | claim 의 작업·예산 변화는 없고 기록만 남음 | 기록을 claim tx 안에서 수행 | PG |
| RT-89 | 종결+해제 원자성: S1 후 `(c)` 0행이면 전체 롤백 | 작업 QUEUED·count 불변, 예산 불변, 보류 tx 실행 | `(c)` 생략, 0행인데 커밋 | PG |
| RT-90 | 기록 대 다른 워커 claim 동시(§5 경쟁 표 전 항목) | 표대로, 이중 집계·되돌림 없음 | seen-fencing 조건 제거 | PG 인터리빙 |
| RT-91 | 재선택 방지: backoff 중 pick 이 건너뜀, 풀린 뒤 다시 후보, 정상 작업이 앞섬 | | 영구 술어 추가 시 영구 QUEUED(X6-5 형태 대조) | PG |
| RT-92 | RUNNING 만료 poison: `lease_until` 연장, 3회째 `FAILED(CLAIM_FAILED)`, 예산 불변 | | RUNNING 에 `next_attempt_at` 사용 | PG |
| RT-93 | 서킷: 연속 K 에서 open, 간격 지수·상한, half-open, closed 복귀, 같은 jobId 기록 실패 루프도 open | | K 조건에 "서로 다른 jobId" 추가, 성공 시 카운터 미초기화 | 단위(Clock 제어) |
| RT-94 | 확산 검출·종결 가드: 서로 다른 job 3개가 같은 시그니처 → open, 집계 중단, 기록·종결 건너뜀(count 불변) | | 가드 제거 | 서비스 |
| RT-95 | BUDGET_INCONSISTENT: `(b)(c)` 0행·예산 CHECK 위반 → 카운터 불변, 작업 보류, 예산 행 불변, ERROR | | 카운터에 포함, 예산 UPDATE 추가 | PG |
| RT-96 | COMMIT 응답 유실 모사 | 기록 0행(status 불일치), 모델 호출 없음 | 기록 시 status 조건 제거 | PG |
| RT-97 | 로그 금지 항목: 본문·바인딩 값·Detail 이 로그에 없음, 스택 트레이스 전체 비출력 | 센티널 문자열 없음 | 메시지 출력 추가 | 서비스 |
| RT-98 | CHECK 정합: 종결·보류·비종결 각 분기가 후보 CHECK 통과, 위반 분기는 23514 | | CASE 의 `lease_until`/날짜 분기 제거 | PG |
| RT-99 | 리셋: claim 성공이 `claim_failure_count` 를 0 으로 | | 리셋 제거 | PG |
정리자 대응 추정(미확인): RT-73↔85, RT-74↔87·91, RT-75↔93·95, RT-76↔88, RT-77·78↔89·98, RT-79↔90, RT-80↔94, RT-81↔91 일부, RT-82↔97, RT-83↔98·99, RT-84↔RT-69·72 확장(유지).
이미 SQL 수준으로 관찰된 것(X 실험, 서비스 수준 아님): `SKIP LOCKED` 가 잠긴 행을 대기 없이 건너뛰고 롤백 후 다시 후보(X4·X6), 낡은 fenced Transient 0행(E2·X6-3), 단순 제외의 영구 QUEUED(X6-5), pick 의 부분 인덱스 EXPLAIN(X6-6). **전부 미검증**: `claim_failure_count`, S1 의 CASE·CHECK 충족, `(c)` 순서, seen-fencing, 기록 대 claim 인터리빙, `lock_timeout`, 서킷, 확산 검출, 로그 비노출, `ADD COLUMN` 비재작성.

## 12. 단계적 도입 (CTO 제안, 승인된 단계적 도입의 구체화 — 단계 구분은 미확정)
| 단계 | 내용 | 전제 | 검증 | 롤백 | 정산 R 불변식 영향 |
|---|---|---|---|---|---|
| 1 | 분류 + 로그 + 서킷 + 알람. 스키마 변경 없음 | 워커 구현 | RT-85·86·93·94·97 | 서킷을 로그 전용 모드(플래그) | 영향 없음. 단 poison 은 여전히 매 폴링 고름(앞줄 막힘 미해소), 감지·알람만 |
| 2 | `claim_failure_count` + 기록 tx(§5.1 R1·R2) + backoff. 3회 이후에도 종결하지 않고 5분 backoff 반복(**3단계 종결 이전의 임시 정책**) | CEO 확정(§13)·2026-11-11 승인. **마이그레이션 불필요**(운영 V2 에 컬럼·CHECK 있음). **PR #55 로 병합(2026-11-12, `6bcaafb`, local 검증 범위·운영 사용 미승인)** | RT-87·88·90·91·92·96·98·99 | `bantero.ai.worker.claim-failure-record.enabled=false`(컬럼은 남김, 1단계 동작) | 예약·소비 불변이라 I3·I4 영향 없음. 앞줄 막힘 해소, 작업은 QUEUED 에 남아 슬롯 1개를 쥔 채 5분마다 재시도 |
| 3 | 3회째 `FAILED(CLAIM_FAILED)` + 예약 해제 `(c)` | 2단계 안정, 종결 가드(시스템 결함 의심 시 기록·종결 건너뜀) | RT-87·89·94·95 | 종결 플래그를 끔 → 2단계 동작(**이미 닫힌 작업은 자동 복원 안 됨**) | I3 직접 영향(작업 날짜 NULL + `(c)` 가 같은 tx), I4 감사로 확인, I5 영향 없음, I1·I2 는 `(c)` 의 `reserved_calls>0` 조건과 CHECK |

## 13. CEO 확정 (2026-10-31, "권고안대로 승인")
CEO 가 확정 대기 9건을 CTO 권고안대로 승인했다. **승인은 정책·설계 방향에 대한 것이며 운영 스키마·운영 마이그레이션·워커·정산·복구는 아직 변경·구현하지 않았다**(이 승인 시점에는 운영 `db/migration` 에 V1 뿐이었다. 이후 PR ① #43 이 운영 V2 를 추가했다). 후보 V2(테스트 리소스)에는 PR #40 으로 컬럼·형식 CHECK 를 반영했다(운영 마이그레이션은 아님). 모든 SQL 은 PostgreSQL 미실행(`[미검증]`)이고 RT 는 미작성이다. ADR 0008 최종 승인은 보류.
| # | 항목 | 확정 내용 | 비고 |
|---|---|---|---|
| 1 | `claim_failure_count` | `ai_reply_jobs.claim_failure_count integer not null default 0` + `check (claim_failure_count >= 0)`. **claim 성공 UPDATE 가 0 으로 리셋**(평생 누적 안 함). 상한(3)은 DDL 에 넣지 않음. 종결 후 값 유지 | **선택 CHECK**(`CLAIM_FAILED` → count ≥ 1)는 이 승인 때는 미채택이었으나 **CEO 가 2026-10-31 후속 결정으로 채택**했다(계약 §0.2 #1). 운영 V2 반영과 시험은 PR ① #43 에서 했다 |
| 2 | 재선택 시점 저장 | **(i)+(iii) 병용**: QUEUED 는 `next_attempt_at`, RUNNING 만료는 `lease_until`. 새 시각 컬럼 없음, pick 에 새 영구 술어 없음 | `visible_at` 통합은 **CEO 가 2026-10-31 후속 결정으로 도입하지 않기로** 했다(계약 §0.2 #2). QUEUED·RUNNING 만료 부분 인덱스를 PR ① #43 에서 분리했고 EXPLAIN 은 한 번의 관찰이다(운영 규모 `[미검증]`) |
| 3 | 안전한 식별 | **관대 + 방어**: PICK 행에서 신원이 확실하고 phase 가 작업 입력 단계이며 R-A·R-B 가 아니면 집계하고 확산 검출·종결 가드로 방어 | 방어 동작은 `[미검증]`. 큐 2건 이하에서는 확산 검출이 작동하지 않아 2건이 닫힐 수 있음을 감수 |
| 4 | `BUDGET_INCONSISTENT` 작업 상태 | **B 보류**: 롤백 후 별도 tx 로 가시 시각만 +1시간(QUEUED `next_attempt_at`, RUNNING `lease_until`). 예약·카운터·예산 불변, ERROR, 감사 I4·I5 로 조사. 임의 해제·보정 금지 | 작업이 QUEUED 로 체류하므로 운영자 개입 전제. "QUEUED 영구 잔류 금지"와 긴장은 알람·조사 절차로 관리 |
| 5 | 종결 가드·수치 | 종결 가드 **채택**(서킷이 열렸거나 확산 판정 후 10분 안이면 시스템 결함 의심으로 보고 작업별 실패 기록과 종결을 건너뜀. **2026-11-14 CEO 결정으로 원문 "3회째에도 닫지 않고 count 를 올리지 않은 채 5분 backoff 연장"에서 정정**, 아래 "결정 변경 이력" 참조). 서킷 K=5, 확산 임계 서로 다른 jobId 3개, 확산 창 10분, open 간격 30초→1분→2분… 상한 15분 지터 ±20%, 기록 tx `lock_timeout` 2초 | 수치는 기본값이며 구현·시험에서 조정하려면 별도 결정 |
| 6 | 단계 분할 | **1단계**(분류+로그+서킷+알람, 스키마 변경 없음) → **2단계**(`claim_failure_count`+기록 tx+backoff, 3회 이후에도 종결하지 않고 5분 backoff 반복하는 중간 안전 상태) → **3단계**(3회째 `FAILED(CLAIM_FAILED)`+예약 해제 `(c)`). 단계별 전제·검증·롤백은 §12 | 각 단계 구현은 별도 승인 |
| 7 | `failure_code` 형식 CHECK | 승인된 형식 CHECK(UPPER_SNAKE_CASE, 최대 40자, 열거 CHECK 없음)를 **후보 V2 에 추가하는 방향** 확정 | **후보 V2(테스트 리소스) 반영 완료**: PR #40(병합, CI 성공)에서 `claim_failure_count integer not null default 0`·`≥0` CHECK 와 형식 CHECK 를 추가하고 DB 제약 시험 6개로 고정. 당시에는 운영 마이그레이션 아님(이후 PR #43 이 운영 V2 로 승격) |
| 8 | RT 통합 | **RT-85~99 를 기준 번호로 통합**하고 RT-73~84 는 이에 흡수(대체)한다. 대응은 §11 의 정리자 추정을 따른다(RT-84 는 RT-69·72 확장으로 유지) | 모두 미작성. 대응표는 CTO 확인이 아닌 추정이며 구현 시 재확인 |
| 9 | 서킷 상태·기록 재시도 | 서킷 상태는 **인스턴스 메모리**(인스턴스 간 공유 없음). 기록 tx 재시도는 시계·네트워크 오류일 때만 최대 2회·합계 5초(seen-fencing 으로 멱등) | 다중 인스턴스 공유가 필요해지면 재결정 |
### 해석한 부분
- (정정 2026-10-31) 권고가 없어 채택하지 않았던 1 의 선택 CHECK 와 2 의 `visible_at` 통합은 CEO 후속 결정으로 각각 채택·미도입이 확정됐다(계약 §0.2).
- 3 의 "관대+방어"는 CTO 권고 그대로이며 잠정 예외(미분류 앱 예외)를 집계한다.
- 후보 V2 보강(`claim_failure_count` 컬럼, 형식 CHECK)은 PR #40 으로 반영했다. 검증 범위는 **DB 제약 수준**이며 실패 기록 트랜잭션·서킷·재선택 동작·`ADD COLUMN` 재작성 여부는 확인하지 않았다.

### 결정 변경 이력
| 일자 | 대상 | 변경 전 | 변경 후 | 근거 |
|---|---|---|---|---|
| 2026-11-14(CEO 결정, 문서 반영 2026-11-16) | §13 #5, §3.3 ④, §7 "대량 닫기와의 관계", §11 RT-94, §12 3단계 행(CEO 지시의 "#5·#7·#11·#12"에 해당) 종결 가드 | 서킷 open 또는 확산 후 10분 안이면 3회째에도 닫지 않고 **count 를 올리지 않은 채 5분 backoff 연장** | 시스템 결함 의심 시 **작업별 실패 기록과 종결을 건너뜀**(count·재선택 시각 불변). 2단계(PR #55)가 이미 구현한 "기록 건너뜀"을 3단계도 유지한다 | 연장 쓰기를 새로 만들면 의심 구간에 쓰기 경로가 늘고, 건너뛰어도 작업은 기존 backoff 시각에 다시 후보가 된다. 구현이 이미 건너뜀이라 문서를 구현에 맞춤 |
| 2026-11-14 | 종결 기능 기본값 | (미정) | `bantero.ai.worker.claim-failure-terminal.enabled` **기본 false**. 3b 구현·병합은 운영 활성화 승인이 아니다 | CEO 결정 |
| 2026-11-14 | 종결 속도 상한 | (미채택) | 인스턴스당 **5건/10분**, 실제 커밋된 종결만 집계. 상한 도달 시 종결하지 않고 비종결 기록으로 둔다 | CEO 조건부 채택 |
| 2026-11-16 | 예산 락 경합 | (미정) | `TERMINATION_BUDGET_LOCK_BUSY` = 정상 경합: count 불변, 서킷 비입력, 종결 대상 아님. 별도 트랜잭션에서 가시 시각을 최소 30초 미룸(`BUDGET_LOCK_DELAYED`). 3a 의 1시간 보류와 분리 | CEO 결정 |

**보존한 한계**: 건너뜀은 인스턴스 메모리 기반이라 재시작하면 가드가 초기화된다. 확산 승격은 해당 시그니처 기록을 비우므로 승격 전 실패 2건은 이미 count+1 이다.

### 3b 구현 상태 (브랜치 `feat/api-claim-failure-terminal`, **PR #67 로 main 병합 완료(`7d642df`, 2026-11-16)**: 병합 완료, 명시적 CEO 병합 승인 근거 미확인(두 PR 본문은 push·PR 생성까지만 승인으로 적었고 병합 승인 기록은 확인되지 않았다. 병합 수행 계정은 `nonarnee` 이며 이것이 승인 자체를 증명하지는 않는다. 사후 승인으로 소급하지 않는다). 종결 설정은 기본 false 이고 운영 활성화는 별도 CEO 승인이며 아직 승인되지 않았다. PR ④ 동시성 검증·ADR 0008 최종 승인도 미완료다)
종결(`FAILED(CLAIM_FAILED)`)과 같은 트랜잭션의 예약 해제(작업이 쥔 날짜, QUEUED attempt 0 만)를 `ClaimFailureRecorder` 에 구현했다. 설정 `bantero.ai.worker.claim-failure-terminal.enabled` **기본 false**(구현·병합은 운영 활성화 승인이 아니다). 속도 상한은 인스턴스당 5건/10분이며 커밋에 성공한 종결만 센다(상수, 설정으로 열지 않음). 예산 해제가 0행이면 전체 롤백 후 `handle()` 이 3a 보류를 실행하고, 예산 행 락 대기 초과(55P03)는 단계 표시(시도마다 새로 만듦)로 작업 행 락 경합과 구분해 `TERMINATION_BUDGET_LOCK_BUSY` 로 분류한다. 이 경우 별도 트랜잭션(`DELAY` 모드)에서 seen 세대 fencing 과 `greatest` 로 가시 시각만 30초 미룬다(`BUDGET_LOCK_DELAYED`, 실패는 `DELAY_FAILED` = ERROR·서킷 입력). `holdSeconds`(1시간)와 `delaySeconds`(30초)는 설정으로 열지 않는 상수이고 지연 반복 횟수를 세는 알람·카운터는 이번 단계에 두지 않는다. Transient 의 QUEUED 복귀 분기에서만 `claim_failure_count` 를 0 으로 되돌린다. 락 순서는 claim 과 같다(작업 행 → 예산 행).
**시험 범위(로컬 Testcontainers PostgreSQL 17, 운영 규모·다중 인스턴스·장시간은 검증하지 않음)**: `AiWorkerClaimFailureTerminalTest`(실제 PostgreSQL, 개수는 `test_summary.py` 출력이 기준) 3회째 종결·예약 해제, 과거 날짜 해제, 예약 없는 경로의 예산 미접근(예산 행 락 보유 중에도 막히지 않음), 해제 0행 전체 롤백과 3a 보류 연결, 이중 종결, 작업 행·claim·완료·복구·등록과의 경합, 예산 락 경합 30초 지연과 재선택, 지연 fencing·`greatest`·실패 구분, 속도 상한, Transient count 초기화, 종결 SQL 자체의 세대 fencing, 종결 설정이 켜져 있어도 `BUDGET_INCONSISTENT` 는 3a 보류로 가는지, 속도 상한에 걸린 작업이 count≥3 에서도 종결 후보로 남아 상한이 풀리면 종결되는지, 롤백된 종결 시도의 로그가 관찰한 기존 count 를 찍는지. `ClaimFailureTerminalUnitTest`(mock 단위, 개수는 같은 출력 기준) 설정 기본값·분기 조건·상한(커밋된 종결만)·가드 순서(확산 검출이 먼저, 다른 시그니처면 상한)·단계 표시 초기화·서킷 입력 회귀. 서킷 입력에 관해: 종결까지 오는 작업의 원래 오류 종류(JOB_SPECIFIC)는 서킷 입력이 아니며(`feedsCircuit` 은 SYSTEM·UNIDENTIFIED·COMMIT_UNKNOWN 만) 예산 락 경합 결과도 입력이 아니다. 시스템 계열 오류는 종전대로 입력된다(회귀 시험).
**알려진 한계**: ① 커밋은 됐는데 응답이 유실돼 `tx.execute` 가 예외를 던지면 속도 상한 슬롯이 기록되지 않아 상한을 **과소 집계**할 수 있다(재시도는 `NOT_RECORDABLE` 로 끝남, 안전한 방향이지만 상한은 그만큼 느슨해짐). ② 같은 작업에서 예산 행 락 경합이 계속되면 30초마다 재선택돼 종결이 작업 행 락을 쥔 채 예산 행을 최대 `lock_timeout`(2초)까지 기다리는 일이 반복되고 그동안 단일 폴링 스레드의 한 번이 멈춘다(교착은 아님, 반복 횟수를 세는 알람·카운터는 이번 단계에 없음). ③ 속도 상한의 확인과 기록은 한 임계구역이 아니다(폴링 스레드가 하나라는 전제에서만 상한이 지켜진다). ④ 지연 트랜잭션이 계속 실패하는 DB 상태에서는 같은 작업이 매 폴링 선택돼 락 대기·종결 시도가 반복된다(진단·서킷 입력으로 알릴 뿐). 속도 상한은 반응 시간을 줄 뿐 대량 종결을 방지하지 않는다(일일 한도 L=30 이면 약 60분에 하루 큐 전체). 상한·가드는 인스턴스 메모리 기반이라 재시작 시 초기화되고 다중 인스턴스는 인스턴스별로 독립이다. 종결·해제 SQL 의 교착 부재는 시험된 인터리빙까지만이며 증명이 아니다.

## 14. 종결(F4 3b) 운영 절차 (문서 전용, 실행·자동화 없음)
**이 절은 절차의 틀이다. 운영 DB 를 바꾸는 SQL 과 자동 복구 코드는 포함하지 않으며, 절차의 실행과 운영 활성화는 각각 별도 CEO 승인이다.**

### 14.1 종결 활성화 전 필수 점검(count ≥ 3 작업)
종결 기능을 켜는 순간, 2단계 동작으로 5분마다 재시도 중인 `claim_failure_count ≥ 3` 작업은 다음 실패에서 일괄 종결 후보가 된다. 켜기 전에 읽기 전용으로 다음을 확인하고 보고한다.
1. `claim_failure_count ≥ 3` 인 작업의 수. 0 이 아니면 활성화 전에 원인을 먼저 조사한다.
2. 그 작업들의 status(QUEUED·RUNNING), `attempt_count`, 예약 날짜(`reserved_budget_date`, QUEUED attempt 0 이면 있음, 과거 날짜 포함), 마지막 실패 종류(ERROR 로그의 phase·SQLState·예외 클래스).
3. 같은 시그니처 실패가 서로 다른 작업에 걸쳐 있는지(시스템 결함 의심). 그렇다면 종결이 아니라 원인 해결이 먼저다.
4. 예산 감사 I4·I5(§8 조사 절차 ②)가 위반 0 인지.
5. 활성화 승인 요청에는 위 결과, 종결 속도 상한(인스턴스당 5건/10분)이 있어도 일일 한도 L 에 따라 짧은 시간에 다수가 닫힐 수 있다는 점(상한은 반응 시간을 줄 뿐 방지하지 않음), 재시작·다중 인스턴스에서 가드·상한이 인스턴스별로 초기화·독립이라는 점을 적는다.

### 14.2 오종결된 작업의 수동 복구 대응(틀)
`FAILED(CLAIM_FAILED)` 로 닫힌 작업은 자동 복원되지 않는다(종결 플래그를 꺼도 마찬가지). 오종결이 의심되면 다음 순서로 대응하며 **각 쓰기 단계는 CEO 승인 뒤에 별도로 실행한다.**
1. **조회**: 종결 시각대의 종결 ERROR 로그(jobId, phase, 종결 직전 count, 예약 해제 여부)로 대상을 특정하고, DB 에서 읽기 전용으로 status·failure_code·attempt·count·예약 날짜(NULL)·소비·`updated_at` 을 확인한다.
2. **원인 확인**: 종결 직전 실패가 작업 귀속인지 시스템 결함인지 판단한다(같은 시그니처가 여러 작업에 걸렸는지, 같은 시각 서킷·확산 승격 로그가 있는지).
3. **예약·소비 정합 확인**: 종결은 QUEUED attempt 0 의 예약을 작업이 쥐었던 날짜에서 같은 트랜잭션으로 해제했으므로, 복구가 예약을 되살린다면 그 날짜의 예산 행과 I3·I4·I5 가 맞는지 먼저 확인한다. 과거 날짜의 예산 행은 한도 계산에 쓰이지 않을 수 있다. 소비(`consumed`)와 `attempt_count` 는 종결이 바꾸지 않았다.
4. **복구 승인**: 복구 방식(새 작업 재등록 등 사용자 데이터를 건드리지 않는 방안 포함)과 영향 범위를 CEO 에게 보고하고 승인을 받는다. CHECK(`ck_ai_reply_jobs_*`)가 상태·예약·lease·count 조합을 제한하므로 임의 UPDATE 로 되돌리지 않는다.
5. **사후 점검**: 복구 뒤 I3·I4·I5 감사(REPEATABLE READ READ ONLY), 해당 작업의 재처리 결과, 같은 시그니처 재발 여부를 확인하고 기록한다.
