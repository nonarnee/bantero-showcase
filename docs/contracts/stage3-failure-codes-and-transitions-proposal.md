# 3단계 실패 코드·상태 전이 SQL 제안 (CTO) 과 CEO 결정

## CEO 결정 (2026-10-31, PR #35 제안에 대한 결정)
| # | 결정 | 상태 |
|---|---|---|
| 1 | 내부 실패 코드 `TRANSIENT_ERROR`, `PERMANENT_ERROR`, `ATTEMPTS_EXHAUSTED` 승인. **`attempt_count` 는 최초 실행을 포함하는 총 시도 횟수** | **승인** |
| 2 | 외부 API 는 **A안(내부·공개 코드 분리)** 승인. `TRANSIENT_ERROR`·`PERMANENT_ERROR`·`ATTEMPTS_EXHAUSTED`·`LEASE_EXPIRED` → 공개 `GENERATION_FAILED`, `BUDGET_LIMIT` → 공개 `BUDGET_LIMIT`. 공개 응답에 내부 재시도·lease 정보나 원문 공급자 오류를 노출하지 않는다. 재생 200 에서 FAILED 인 `aiReply.reason` 은 현재 상태에 해당하는 공개 코드, FAILED 가 아니면 `null`. **위에 없는 다른 내부 코드는 임의로 노출하지 말고 별도 매핑안을 보고**(아래 §1.1, 제안) | **승인**(매핑 표의 5개 코드). 나머지 코드 매핑은 **미승인(제안)** |
| 3 | 정리 방식 **B1 의 방향** 승인(claim 트랜잭션에서 정리 대상을 잠그고 FAILED 로 전이). B2(별도 sweep)는 도입하지 않음. **정산 R/S/T, 예약 예산 해제, 상태 전이 SQL 은 미확정** | 방향만 승인 |
| 4 | 실제 AI 공급자 오류 코드는 DB `failure_code` 에 직접 저장하지 않는다. DB 에는 승인된 고정 내부 코드만. 원문 오류는 민감정보를 제거한 구조화 로그에서만 관리 | **승인** |
| 5 | 실패 코드의 DB 열거값 CHECK 는 도입하지 않는다. **형식 CHECK: UPPER_SNAKE_CASE, 최대 40자** 승인. `max_attempts` 설정은 1 이상이어야 하며 부팅 시 잘못된 설정을 거절 | **승인** |
| 6 | `INVALID_OUTPUT` 개명은 당시 보류였으나 **이후 개명하지 않고 유지로 결정**(CEO 2026-11-01). `JOB_NOT_FOUND` 추가 **승인**: 존재하지 않는 작업과 접근할 수 없는 작업은 동일한 404 응답 | 개명 안 함(유지) / 추가 승인 |
| 7 | 정산 R/S/T, 복구·취소 우선순위, 예산 실패 처리, `limit_calls` 스냅샷은 미확정. ADR 0008 최종 승인 보류 | **미확정** |
승인된 것도 **코드·운영 DB 마이그레이션은 아직 없다.** 아래 SQL 은 PostgreSQL 미실행(`[미검증]`)이고 RT-58~72 는 모두 미작성이다. 후보 스키마(테스트 리소스)에는 형식 CHECK 가 아직 없다(변경하지 않았다).

# (원래 제안 문서) 3단계 실패 코드·상태 전이 SQL 제안 (CTO)

- 작성: 2026-10-31. 아래 본문은 CTO 제안이다. 위 CEO 결정 표에서 승인된 항목은 "승인", 나머지는 확정 전이다. CEO 는 이름과 세부 SQL 을 "CTO 가 제안하고 기존 API 오류 계약과 일치하는지 확인한 뒤 확정"하도록 했다(아래는 그 제안과 확인 결과).
- **승인된 정책(CEO 2026-10-31)**: O4 중 **fencing + O1**.
  1. 모든 RUNNING 이탈 UPDATE 에 fencing(`status='RUNNING' and attempt_count=:n`).
  2. 정상 경로에서 attempt_count 가 MAX 에 도달한 Transient 오류는 즉시 최종 FAILED 로 전환.
  3. 비정상적으로 `QUEUED, attempt_count=MAX` 상태가 존재하면 **claim 단계에서 최종 FAILED 로 정리**.
  4. 단순히 claim 대상에서 제외해 QUEUED 에 영구 잔류시키는 구현은 **금지**.
  5. 정리와 claim 간 경쟁은 PostgreSQL 테스트로 검증.
- 아직 확정하지 않은 것: 정산 R/S/T, 복구·취소 우선순위, 예산 실패 처리, `limit_calls` 스냅샷. ADR 0008 은 방향 승인·최종 승인 보류. 워커·예산 정산·lease 복구 구현은 시작하지 않았다.
- **이 문서의 모든 SQL 은 PostgreSQL 에서 실행하지 않았다(`[미검증]`).** CTO 는 후보 스키마를 빌드 산출물 복사본으로 읽었고(브랜치 최신본과 같은지 미확인), E2 실험 SQL 은 기록 문서의 표로만 확인했다. 관련 RT 는 모두 미작성이다.

## 1. 실패 코드 후보와 이름
후보 스키마: `failure_code varchar(40)`, `ck_ai_reply_jobs_failure = (status='FAILED') = (failure_code is not null)`. 모든 코드는 40자 이하 UPPER_SNAKE(기존 HTTP 오류 코드와 같은 규칙).
| 코드 | 사용 전이(정산표 #) | 정상/방어 | 의존하는 미확정 정책 |
|---|---|---|---|
| `TRANSIENT_ERROR` (**승인**) | Transient 가 attempt ≥ MAX 에서 발생 → 즉시 FAILED (#20) | 정상 경로 | 없음 |
| `PERMANENT_ERROR` (**승인**) | Permanent → FAILED (#21) | 정상 경로 | 없음 |
| `INVALID_OUTPUT` | 출력 검증 실패 (#22) | 정상 경로 | 없음 |
| `UNEXPECTED` | 알 수 없는 예외 마킹 (#23) | 정상 경로 | 없음 |
| `ATTEMPTS_EXHAUSTED` (**승인**) | claim 의 `QUEUED & attempt_count ≥ MAX` 정리 | **방어층. 정상 경로에서 0건이 기대값(알람 대상)** | 없음(예산을 건드리지 않음) |
| `LEASE_EXPIRED` | 복구 claim 의 RUNNING 만료 & attempt ≥ MAX (#13) | 정상 경로 | 복구·취소 우선순위 (#14) |
| `BUDGET_LIMIT` | #6, #9, #12 | 정상 경로 | 예산 실패 처리, 정산 R/S/T |
| `BUDGET_INCONSISTENT` | 예산 UPDATE 0행·예산 CHECK 위반 | 불변식 위반. **일반 작업별 오류와 구분, 경고·조사, 임의 해제·보정 금지**(CEO 2026-10-31). 작업을 이 코드로 종결할지는 미확정(`stage3-f4-claim-failure-design.md` §8) | 정산 R 확정 |
| `CLAIM_FAILED` (**CEO 승인 2026-10-31 사용**) | claim 중 작업별 예외가 3회 도달(F4 단계적 도입) | 작업별 반복 예외의 종결. 공개 매핑은 미매핑 기본 규칙으로 `GENERATION_FAILED` | 없음(`stage3-f4-claim-failure-design.md`) |
`ATTEMPTS_EXHAUSTED` 이름 대안: `RETRIES_EXHAUSTED`(시도 한도는 최초 포함이라 오해), `MAX_ATTEMPTS_EXCEEDED`(실제로는 "도달"이며 41자로 한도 여유 작음), `TRANSIENT_ERROR` 재사용(원인이 Transient 가 아닐 수 있음), `LEASE_EXPIRED` 재사용(원인 오진·감사 오염). CTO 권고는 `ATTEMPTS_EXHAUSTED`.

### 1.1 공개 코드 매핑 (A안 승인) 과 미매핑 코드의 매핑안
| 내부 코드 | 공개 `failureCode`(작업 응답)·재생 `aiReply.reason`(FAILED 일 때) | 상태 |
|---|---|---|
| `TRANSIENT_ERROR`, `PERMANENT_ERROR`, `ATTEMPTS_EXHAUSTED`, `LEASE_EXPIRED` | `GENERATION_FAILED` | **승인** |
| `BUDGET_LIMIT` | `BUDGET_LIMIT` | **승인** |
| `INVALID_OUTPUT` | `GENERATION_FAILED` | **승인**(미매핑 기본 규칙, 2026-10-31). 명칭 유지(CEO 2026-11-01) |
| `UNEXPECTED` | `GENERATION_FAILED` | **승인**(미매핑 기본 규칙, 2026-10-31) |
| `BUDGET_INCONSISTENT` | `GENERATION_FAILED` | **승인**(미매핑 기본 규칙, 2026-10-31). 불변식 위반 신호이므로 내부 상태를 드러내는 `BUDGET_LIMIT` 로 보내지 않음 |
| 위 표에 없는 코드(앞으로 추가될 코드 포함) | `GENERATION_FAILED` (기본 거부 규칙) | **승인**(2026-10-31: 내부 상세 코드는 API 에 노출하지 않고 로그에 기록) |
- 재생 200: 작업이 FAILED 면 `aiReply.reason` 에 위 표의 공개 코드, FAILED 가 아니면(QUEUED·RUNNING·SUCCEEDED·SKIPPED·CANCELLED 또는 작업 없음) `null`(승인).
- 공개 응답에 내부 재시도 횟수·lease·공급자 원문 오류를 넣지 않는다(승인). 공개 코드 값 집합은 열린 목록으로 보고 클라이언트는 모르는 값을 허용해야 한다(제안).

### 노출과 사용자 문구
- 화면 문구는 코드와 무관하게 FAILED 면 'AI 답글을 불러오지 못했어요.' 한 가지다(IMPLEMENTATION §5.5). 현재 `frontend/src` 에 `failureCode` 소비자는 없다(CTO grep 0건).
- 충돌: `LEASE_EXPIRED`·`ATTEMPTS_EXHAUSTED` 는 재시도·lease 라는 내부 진단 정보를 드러내 IMPLEMENTATION §6 의 "재시도 횟수 같은 내부 진단 정보는 화면에 노출하지 않는다"에 걸린다.
- CTO 권고(`[결정 필요]`): DB 에는 세분 코드를 저장하고, 응답 `failureCode` 에는 서버가 공개 집합(예: `BUDGET_LIMIT`, `GENERATION_FAILED`)으로 변환한 값을 낸다. 세분 코드는 로그에만 남긴다. 공개 값 집합은 열린 목록으로 두고 클라이언트는 모르는 값을 허용한다. DB 에 코드 값 CHECK 는 두지 않는 것을 권고(형식 CHECK `~ '^[A-Z][A-Z0-9_]*$'` 만 선택). 공급자의 Transient·Permanent 코드는 DB 에 고정 코드만 저장하고 공급자 코드는 로그에만 남기는 것을 권고.

## 2. 기존 API 오류 계약과의 일치 확인 (CTO 확인 결과)
- 네임스페이스는 다르다: HTTP 오류 코드(비2xx 의 `error.code`: `VALIDATION_ERROR`, `IDEMPOTENCY_CONFLICT`, `REPLY_TARGET_DELETED`, `INTERNAL_ERROR` …), 작업 `failureCode`(200 응답 본문 필드), `aiReply.reason`(201 의 `aiReply`, `BUDGET_LIMIT`). 세 코드는 서로 다른 필드에 있고 `error` 봉투를 쓰지 않는다. "작업이 FAILED 라서 비2xx 가 되는 일"은 없다.
- 조회 API 는 `GET /ai-reply-jobs/{id}` 가 HTTP 200 + `status=FAILED` + `failureCode` 로 표현하면 되므로 오류 봉투와 HTTP 계약은 바꾸지 않아도 되고, FAILED 의 코드 값 집합을 채우는 추가만 필요하다.
| # | 불일치·모호한 곳 | 권고 |
|---|---|---|
| A1 | `BUDGET_LIMIT` 이 `aiReply.reason` 과 `failureCode` 에서 같은 단어 | 같은 의미임을 "AI 사유 코드 공유 어휘"로 명시 |
| A2 | `UNEXPECTED` 대 `INTERNAL_ERROR` 의미가 비슷하고 이름이 다름 | 다른 네임스페이스임을 한 줄로 구분, 이름 변경 불필요 |
| A3 | (개명하지 않음, CEO 2026-11-01 유지 결정) `INVALID_OUTPUT` 이 HTTP 쪽 `INVALID_CURSOR`·`VALIDATION_ERROR` 와 접두사가 비슷해 "클라이언트 입력 오류"로 오독될 수 있음 | 우선순위 낮음. 바꾸려면 `MODEL_OUTPUT_INVALID`(21자) `[결정 필요]` |
| A4 | (**결정됨**: FAILED 면 공개 코드, 아니면 null) 재생 200 의 `aiReply` 가 FAILED 일 때 `reason` 에 무엇을 넣는지 정의 없음(현재 `{jobId,status,reason}`, `failureCode` 없음) | `null` 로 할지 공개 코드로 채울지 `[결정 필요]` |
| A5 | 소유자가 아닌 작업 404 의 `error.code` 가 stage2 목록에 없음 | **`JOB_NOT_FOUND` 추가 승인**, 존재하지 않는 작업과 접근할 수 없는 작업은 동일한 404(존재 여부를 알리지 않음) |
| A6 | §6.5 가 `failureCode` 값 집합을 정의하지 않았고 비노출 규칙과 충돌 가능 | 위 노출 결정 |

## 3. 상태 전이 SQL 제안 (후보 스키마 기준, 모두 `[미검증]`)
바인딩: `:id` 작업 id, `:n` claim 으로 얻은 attempt, `:max`, `:now`(`Clock` 에서 한 번), `:retryAt`, `:leaseUntil`. 전제: RUNNING 이탈 UPDATE 는 `lease_until=null`(`ck_ai_reply_jobs_lease`), FAILED 전이는 `failure_code` 동반(`ck_ai_reply_jobs_failure`), QUEUED(attempt ≥ 1)는 `reserved_budget_date is null`(`ck_ai_reply_jobs_reservation`)이라 정리는 예산을 건드리지 않는다. **MAX ≥ 1 을 가정**하며 MAX ≤ 0 이면 attempt 0 인 QUEUED(예약 보유)가 정리 대상이 되어 예약 CHECK 위반(23514)이 나므로 부팅 시 `max>=1` 검증이 필요하다.

### (a) 정상 경로: RUNNING 이탈 UPDATE (fencing 포함)
Transient — 한 문장에서 MAX 를 판정(CTO 권고):
```sql
update ai_reply_jobs
   set status          = case when attempt_count < :max then 'QUEUED' else 'FAILED' end,
       failure_code    = case when attempt_count < :max then null     else 'TRANSIENT_ERROR' end,
       next_attempt_at = case when attempt_count < :max then :retryAt else next_attempt_at end,
       lease_until     = null,
       updated_at      = :now
 where id = :id and status = 'RUNNING' and attempt_count = :n
returning status, failure_code;
```
이 문장은 행 락 아래의 `attempt_count` 로 판정하므로 앱이 `:n < :max` 를 따로 계산하다 어긋날 위험이 없다. 0행은 fencing 실패이며 아무것도 쓰지 않고 로그만 남긴다(0행의 성공 취급 N3 는 미승인). 대안: 두 문장으로 분기(변이 확인이 쉬우나 앱 판단이 DB 값과 어긋날 여지) `[결정 필요]`(낮음).
Permanent·검증 실패·UNEXPECTED 마킹: `update … set status='FAILED', failure_code=:code, lease_until=null, updated_at=:now where id=:id and status='RUNNING' and attempt_count=:n`. Skip: 같은 형태로 `status='SKIPPED'`. Reply 완료는 계약 §3.1.5 순서에 `and attempt_count=:n` 포함. 모두 PK 조회라 별도 인덱스 불필요.

### (b) claim 단계의 정리 전이 (승인된 O1) — 결합 방식
| 방식 | 내용 | 평가 |
|---|---|---|
| **B1 (CTO 권고)** | 선택 → 락 → 판정 → 정리면 같은 트랜잭션에서 FAILED 를 쓰고 커밋 | "claim 단계에서 정리"와 문자 그대로 일치. 정리 대상을 pick 후보에서 빼지 않으므로 단순 제외가 되지 않음. 예산 접근 전에 판정 |
| B2 | claim 트랜잭션 맨 앞 일괄 sweep UPDATE | `SKIP LOCKED` 없이면 다른 트랜잭션의 행에서 대기, 있으면 건너뛴 행이 이번 poll 에는 남음. CEO 가 "claim 단계"라고 했으므로 B2 는 승인된 정책의 일부가 아니며 선택 시 별도 결정 |
| B3 | 한 문장 CTE 로 pick+정리+claim | 비권고(예산 문장·트리거 읽기를 한 문장에 담기 어렵고 정리 대상의 attempt 를 올릴 위험) |
B1 문장:
```sql
-- 1. pick (QUEUED 분기). attempt_count < :max 조건을 넣지 않는 것이 핵심(금지 구현과의 차이)
select id, attempt_count, trigger_comment_id, reserved_budget_date
  from ai_reply_jobs
 where status = 'QUEUED' and next_attempt_at <= :now
 order by next_attempt_at
 for no key update skip locked
 limit 1;

-- 2. 정리 (pick 이 attempt_count >= :max 를 돌려준 경우). 이미 락을 쥐고 있어 대기하지 않음. 0행이면 불변식 위반 → 롤백 + ERROR
update ai_reply_jobs
   set status='FAILED', failure_code='ATTEMPTS_EXHAUSTED', lease_until=null, updated_at=:now
 where id=:id and status='QUEUED' and attempt_count >= :max
returning id;

-- 3. claim (정리 대상이 아닌 경우). 예산 문장·트리거 읽기는 정산 방식에 따라 달라지며 이 제안의 범위 밖
update ai_reply_jobs
   set status='RUNNING', attempt_count=attempt_count+1, lease_until=:leaseUntil, reserved_budget_date=null, updated_at=:now
 where id=:id and status='QUEUED' and attempt_count = :seen and attempt_count < :max
returning attempt_count;
```
인덱스: 후보 `ix_ai_reply_jobs_claim`(status, next_attempt_at, 부분 `status='QUEUED'`)을 쓴다. RUNNING 의 lease 만료 분기는 이 인덱스가 덮지 못하는 기존 미결 결함이다(계약 §2). EXPLAIN 사용 여부는 미검증.
반환값 처리: claim 서비스는 `Claimed(job) | Cleaned(id) | Empty` 를 돌려주고 `Cleaned` 는 오류가 아니다. 같은 `runOnce` 안에서 다음 pick 을 반복하되 반복 상한(예: 50)을 둔다(상한에 걸리면 남은 행은 다음 poll 에서 처리되므로 영구 잔류가 아니다). 정리한 행마다 WARN 로그(jobId, attempt, failureCode 만, 본문 금지). 정리는 claim 의 시도 한도에 넣지 않으며 정상 작업이 굶지 않게 한다. 정리 트랜잭션은 claim 의 후속 실패와 분리된 짧은 트랜잭션으로 커밋한다.

### (c) 정리 대 claim 경쟁 — 락과 기대 결과 (모두 `[미검증]`)
| 상황 | 기대 결과 |
|---|---|
| 두 claim 이 같은 QUEUED(a ≥ MAX) 행을 동시에 | 먼저 잠근 쪽이 정리, 다른 쪽은 건너뛰어 `Empty` 이거나 다음 행. 대기하지 않음 |
| 먼저 잠근 쪽이 커밋 | 행은 FAILED, 이후 pick 에 안 잡힘 |
| 먼저 잠근 쪽이 롤백 | 행은 QUEUED(a ≥ MAX) 로 남지만 다음 poll 에서 pick 되어 정리됨(건너뜀이 포기가 아님) |
| 낡은 워커의 fenced Transient 가 QUEUED(a=MAX) 행에 | WHERE 가 `status='RUNNING'` 이라 어느 순서에서도 0행 |
정리 대상은 정상 경로에서는 생기지 않는다(fencing 으로 낡은 Transient 가 QUEUED 를 못 만들고 Transient 는 MAX 에서 바로 FAILED). 현실적 경로는 MAX 설정을 낮춘 뒤 배포했는데 QUEUED(a=기존 MAX)인 작업이 있는 경우, 코드 결함, 수동 DB 수정이다.

### (d) 금지된 단순 제외 구현과의 차이
```sql
-- 금지: 정리 없이 pick 에서 제외. 행이 영구히 QUEUED 에 남는다(E2-4 의 상태).
select id from ai_reply_jobs
 where status='QUEUED' and next_attempt_at <= :now and attempt_count < :max
 order by next_attempt_at for no key update skip locked limit 1;
```
| | B1 | 금지 구현 |
|---|---|---|
| 정리 대상 | pick 하여 FAILED 로 전이 | pick 에서 제외 |
| N 번 poll 뒤 | FAILED | QUEUED 그대로 |
| UI | 최종 FAILED 안내 | '준비하고 있어요' 영구 표시 |
| 시험의 판정 | 상태 == FAILED | 상태 == QUEUED 이면 실패 |

## 4. PostgreSQL 검증 시험 제안 (RT-58~69, 모두 미작성)
방법은 E1·E2 와 같다(두 세션 수동 트랜잭션, `pg_stat_activity` 로 대기 확인, sleep 으로 순서를 가정하지 않음). 상세는 `stage3-regression-test-plan.md` 의 RT-58~69 행.
## 5. 의존 지점 (미확정 정책이 이 제안에 미치는 영향)
| 미확정 정책 | 관계 |
|---|---|
| 정산 R | 정리와 정상 경로 SQL 은 예산을 건드리지 않음. QUEUED(a ≥ 1)가 예약을 쥐지 않는 전제가 성립. 독립 |
| 정산 S | **의존**. Transient 확정 시 재시도 예약이 생겨 QUEUED(a ≥ 1)가 예약을 쥘 수 있음 → 정리·Transient→FAILED 가 예약 해제를 포함해야 하고 예약 CHECK 도 바뀜(a-Transient, 정리 UPDATE, RT-58) |
| 정산 T | 예약 개념이 없어 독립 |
| 복구·취소 우선순위(#14) | **의존**. 삭제된 트리거의 QUEUED(a ≥ MAX)를 CANCELLED 로 닫을지 `ATTEMPTS_EXHAUSTED` 로 닫을지. "삭제는 항상 CANCELLED" 로 통일하면 정리 앞에 트리거 읽기가 추가됨. 이 제안은 정리 시 트리거를 읽지 않는 가정 |
| 예산 실패 처리 | 코드 목록(`BUDGET_LIMIT`, `BUDGET_INCONSISTENT`)에만 의존 |
| `limit_calls` 스냅샷 | 독립 |
| N3(0행 성공 판정) | 부분 의존. 이 제안은 0행에 쓰기 없이 로그만 규정 |
| 노출 정책 | **새 결정**: 공개 `failureCode` 변환표(RT-69) |

## 6. CEO 확정 대기 항목 (2026-10-31 결정 후 남은 것)
남은 것: 미매핑 코드 매핑안(§1.1) 승인, B1 의 세부 SQL(정산 방식과 연동), 정산 R/S/T·복구·취소 우선순위·예산 실패 처리·`limit_calls`. 아래 원문 목록 중 1·2(재생 reason)·4·5·6(JOB_NOT_FOUND)·B1 방향은 위 결정으로 정리됐고 `INVALID_OUTPUT` 은 명칭 유지(CEO 2026-11-01), B2 는 도입하지 않는다.
1. 이름 3개(`TRANSIENT_ERROR`, `PERMANENT_ERROR`, `ATTEMPTS_EXHAUSTED`) 확정 여부.
2. 응답 `failureCode` 공개 값 집합(내부 세분 코드 비노출)과 재생 200 의 `aiReply.reason`(A4).
3. 정리를 B1(claim 이 정리)만으로 할지 B2(선행 sweep)를 함께 둘지. 주기 정리(O2)는 이번 정책에서 배제된 것으로 이해.
4. 공급자 Transient·Permanent 코드를 DB 에 저장할지 고정 코드만 둘지.
5. DB 코드 형식 CHECK 여부, 부팅 시 `max>=1` 검증.
6. `INVALID_OUTPUT` 개명(A3)과 `JOB_NOT_FOUND`(A5) 추가.
