# 3단계 계약: DB 작업 큐·예산·stub AI

상태: **일부 승인, 설계 미완성 항목 있음**(2026-10-31 갱신, 2026-11-18 CEO 확정 반영: 아래 §0.3. ADR 0008 은 2026-11-18 최종 승인됐다: 아래 §0.4). CEO 승인 항목, 설계 제안(미승인) 항목을 §0 과 §3.1 에서 구분한다. D4 데이터 모델은 PostgreSQL 검증 뒤 확정 승인됐지만 워커 동시성·교착 부재·예산 정산의 안전성은 승인 범위 밖이다. 정산 방식 비교와 재제안은 `stage3-settlement-fencing-comparison.md`, 실험 기록은 `stage3-experiments-e1-e2.md` 에 있다. ADR 0009 는 승인됐고 ADR 0008 은 방향 승인(2026-10-30) 뒤 **2026-11-18 최종 승인**됐다(운영 활성화 승인 아님). 구현 착수는 PR 단위로 승인한다(§0.2). 아래 §0.2 의 "PR ③④ 착수 승인 전 구현 금지"는 **당시(2026-10-31) 승인 단계의 기록**이며 현재 상태가 아니다. 현재(2026-11-18)는 PR ③④(워커·정산·복구, #61~#73)가 구현·병합됐고(§0.3), ADR 0008 은 최종 승인됐으며(§0.4) F4 종결 기능과 워커의 운영 활성화는 승인되지 않았다.
기준: `docs/IMPLEMENTATION-v01.md` §5.5·§7·§8, `docs/contracts/stage2-api-db.md`, ADR 0003·0004·0005. 충돌하면 이 문서가 덮어쓰지 않고 아래 §1 표에 사유를 적는다.
표기: `[미검증]` 실제 PostgreSQL 에서 실행해 확인하지 않은 주장. `[결정 필요]` CEO(또는 CTO 권고 후 CEO)가 정해야 하는 항목. 이 문서의 어떤 `[미검증]` 도 사실로 읽지 않는다.

## 0. 결정 현황
| # | 항목 | 상태 | 내용 |
|---|---|---|---|
| D1 | AI 모드 기본값 | **CEO 확정**(2026-10-30, ADR 0010 승인) | `off` 기본, local 프로파일에서만 `stub`. IMPLEMENTATION §8.2 의 "stub 기본"을 개정 |
| D2 | 트리거 대상 | **CEO 승인**(2026-10-30) | 나사만. 허용 목록(seed_key `actor:nasa`)을 쓴다. 트리거가 되는 댓글 계층 조건은 §0.1. 모든 AI 로 넓히면 별도 승인 |
| D3 | 예산 범위 | **CEO 확정** | 예약·소비·해제·재시도 예약 전체 회계. 토큰 컬럼은 6단계 |
| D4 | 결과 댓글 연결 | **CEO 확정 승인**(2026-10-30) | `comments.generated_by_job_id`(unique)로 유도, `result_comment_id` 없음. 근거는 T6-1~7 실제 PostgreSQL 검증 결과(§2.1, PR #32, 로컬 통과 + CI 성공). **승인 범위는 데이터 모델에 한정**: 워커 동시성, 교착 부재, 예산 정산의 안전성은 승인하지 않았다. 후보 스키마는 테스트 리소스이고 운영 Flyway 마이그레이션은 아직 없다 |
| D5 | 응답 계약 | **CEO 확정** | 댓글에 `generation`(null\|"STUB"), 작업 응답에 `resultComment` 추가 |
| D6 | 멱등 재생 200 | **CEO 승인**(2026-10-30) | 작업 행이 있으면 현재 상태로 `aiReply` 를 만들고, 없으면 null. `NOT_SCHEDULED` 안내는 최초 201 에서만 제공되며 재생 200 에서 사라질 수 있다(한계, §5) |
| D7 | 비로컬 AI actor | **CEO 승인**(2026-10-30) | 3단계에서는 보장하지 않는다(actor 가 없으면 트리거하지 않는 fail-closed). 배포·인증 단계로 이월 |
| D8 | stub 실패·지연 주입 | **CEO 승인**(2026-10-30) | 설정 `bantero.ai.stub.scenario=reply\|skip\|transient\|permanent\|delay`, `delay-ms`. 사용자 본문 마커는 쓰지 않는다 |
| D9 | 일일 한도 | **CEO 승인**(2026-10-30) | 기본 30회, 설정 가능 |
| ADR 0009 | 응답 계약 | **CEO 승인**(2026-10-30) | `{comment, aiReply}`, `Comment.generation`, `resultComment`. 응답은 DB 의 실제 상태와 일치해야 한다 |
| fencing 방향 | 모든 RUNNING 이탈 UPDATE fencing | **CEO 방향 승인**(2026-10-31) | E2 결과(PostgreSQL 17.11·READ COMMITTED·단일 행·2세션, `stage3-experiments-e1-e2.md`)를 근거로 모든 RUNNING 이탈 UPDATE 에 `status='RUNNING' and attempt_count=:n` 을 적용하는 설계 방향을 승인. **필수 조건**: claim 재시도 상한 검사(`attempt_count < MAX`)와, 한도 도달 작업이 QUEUED 에 영구 잔류하지 않는 최종 상태 전이 — **방식은 'fencing + O1' 로 CEO 승인**(정상 경로 MAX 도달 Transient 는 즉시 FAILED, 비정상 `QUEUED & attempt=MAX` 는 claim 단계에서 FAILED 로 정리, 단순 제외 금지). 실패 코드 이름·세부 SQL(`stage3-failure-codes-and-transitions-proposal.md`)과 0행 처리 규칙 N3 는 미확정 |
| F4 claim 반복 예외 | 단계적 도입 정책 | **CEO 정책 승인**(2026-10-31, 단계적 도입) | 작업별/시스템 오류 구분, 롤백과 독립된 실패 기록, 식별 불가 예외 비집계, 작업별 3회·1분·5분 backoff, 3회째 `FAILED(CLAIM_FAILED)`(예약이 남아 있으면 같은 트랜잭션에서 해제), 명시적 재선택 방지, 시스템 오류는 작업 횟수와 분리된 워커 실행 제한(서킷), `BUDGET_INCONSISTENT` 분리·경고·조사(임의 해제·보정 금지), 로그에 phase·SQLState·예외 클래스명 허용(본문·바인딩 값·자격 증명 금지). **세부 확정(CEO 2026-10-31, 권고안대로)**: `claim_failure_count integer not null default 0`(≥0 CHECK, claim 성공 시 0 으로 리셋), 재선택은 QUEUED `next_attempt_at`·RUNNING `lease_until` 재사용(새 시각 컬럼 없음), 안전 식별은 관대+방어, `BUDGET_INCONSISTENT` 는 작업 +1시간 보류(예약·카운터·예산 불변), 종결 가드와 서킷 수치(K=5, 확산 3 jobId·10분, open 30초~15분, 기록 `lock_timeout` 2초), 3단계 도입, `failure_code` 형식 CHECK 를 후보 V2 에 추가하는 방향, RT-85~99 통합, 서킷은 인스턴스 메모리. **후보 V2(테스트 리소스)에는 PR #40 으로 반영 완료**(DB 제약 시험 6개). **아직 하지 않은 것**: 운영 스키마·마이그레이션 변경, 구현. 선택 CHECK·`visible_at` 통합은 미채택/미결. 상세 `stage3-f4-claim-failure-design.md`(모든 SQL `[미검증]`) |
| 정산 R · 복구 P1 | 정산 방식 R, 복구·취소 우선순위 P1 | **CEO 정책 승인**(2026-10-31) | R: D3 예약·소비·해제 회계와 I3·I5 유지. P1: 트리거가 삭제된 작업은 복구·B1 정리에서 CANCELLED 우선, 트리거는 락 없이 읽으며 최선 노력(이미 소비된 호출은 소급 취소하지 않음). 예산: 재시도 전용 예약 없음(F1 허용), 날짜 변경 뒤 새 날짜 한도 부족 시 `FAILED(BUDGET_LIMIT)`(이월·대기 없음). **`QUEUED` 는 생성 성공을 보장하지 않는다.** `limit_calls` 스냅샷은 2026-10-31 채택(§0.2). **R 의 PostgreSQL 동시성 안전성은 최종 검증되지 않았다**(X1~X7 은 관찰 범위가 한정된 로컬 실험, `stage3-r-p1-policy-and-experiments.md`). 미매핑 내부 코드는 외부 API 에서 기본 `GENERATION_FAILED`, `FAILED(BUDGET_LIMIT)` 화면 문구는 "오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요." |
| 실패 코드·공개 매핑 | 내부 코드 3개, A안, B1 방향, JOB_NOT_FOUND | **CEO 승인**(2026-10-31) | 위 §5. **미확정**: 정산 R/S/T·복구·취소 우선순위·예산 실패 처리·`limit_calls`, 세부 상태 전이 SQL, 미매핑 코드 매핑, `INVALID_OUTPUT` 명칭은 유지(CEO 2026-11-01), B2 는 도입하지 않음 |
| ADR 0008 | 작업 큐·락 순서 | **최종 승인**(2026-11-18, 운영 활성화 승인 아님. 방향 승인 2026-10-30, 당시 최종 승인 보류) | DB 작업 테이블, `FOR NO KEY UPDATE SKIP LOCKED`, DB 를 쓰는 단일 스레드 스케줄러(호출용 별도 스레드는 §4.1), 모델 호출은 트랜잭션 밖, fencing, 예산 행 마지막 잠금. (당시 조건: §3.1 의 5가지 설계가 완성·승인되기 전에는 최종 승인하지 않는다. 2026-11-18 CEO 가 충족으로 판정해 최종 승인됐다, §0.4) |

### 0.1 D2: 트리거가 되는 댓글 계층 조건
등록하는 댓글이 아래를 **모두** 만족할 때만 작업을 만든다(IMPLEMENTATION §5.5).
1. 작성자가 사람(HUMAN)이다.
2. `reply_to_comment_id` 로 직접 가리키는 부모가 있고, 그 부모가 `ACTIVE` 상태이며 작성자의 `seed_key` 가 설정 허용 목록(`actor:nasa`)에 있다. 부모는 원댓글이든 어느 깊이의 답글이든 상관없다.
3. `bantero.ai.mode` 가 `off` 가 아니다(D1).

트리거가 **아닌** 경우: 사람의 원댓글, 사람 댓글에 단 답글, AI 가 작성한 댓글, 허용 목록 밖 AI 에 대한 답글, 삭제된 부모(기존 409 `REPLY_TARGET_DELETED`), `mode=off`, 허용 목록의 actor 가 DB 에 없는 경우(D7 fail-closed: 어떤 부모도 나사 작성이 될 수 없다). AI 는 댓글을 하나 쓰거나 skip 하며 AI 끼리 이어 쓰지 않는다.
주의: 사람이 나사의 답글에 다시 답하면 새 트리거다(사람이 개입했으므로 "AI 끼리 이어 쓰지 않음"과 충돌하지 않는다). 한 스레드에서 연속 답글마다 호출 슬롯이 소비되며 일일 한도가 유일한 상한이다.
구현 지침(제안): 부모의 작성자 판정에는 `lockParent`(부모 `FOR SHARE`, 상태만 읽음)를 바꾸지 않고, 락 없이 부모의 `author_id`(불변)를 읽는다. `lockParent` 에 `actors` 조인을 넣으면 `actors` 행에 `FOR SHARE` 가 걸릴 수 있고 RT-23 을 건드린다.

## 0.2 CEO 결정 (2026-10-31, 3단계 결정 대기 5건)
승인 단계를 세 가지로 구분한다. 서로를 전제로 삼지 않아 순환 의존이 없다.
| 단계 | 의미 | 현재 |
|---|---|---|
| 설계 승인 | 정책·데이터 모델·방향에 대한 승인. 구현·검증의 완료가 아니다 | 위 §0 표의 항목들 |
| PR별 구현 착수 승인 | 특정 PR 의 구현을 시작해도 된다는 승인. ADR 0008 최종 승인을 전제하지 않는다 | **PR ①②만 승인**. PR ③④는 별도 착수 승인을 받아야 한다 |
| 최종 검증 승인 | PR ③④ 구현 뒤 실제 PostgreSQL 시험 결과를 보고받고 하는 승인(ADR 0008 최종 승인) | 당시(2026-10-31) **보류**, 조건은 PR ③④ 의 시험 결과. **2026-11-18 최종 승인됨(§0.4)** |
착수 승인은 설계 승인에 근거하고 최종 검증 승인은 착수 승인 뒤에 나오는 시험 결과에 근거하므로 어느 쪽도 상대의 선행 조건이 아니다. PR ③④ 착수 승인이 나기 전에는 워커·예산 정산·lease 복구 코드를 구현하지 않는다.
| # | 항목 | 결정 | 비고 |
|---|---|---|---|
| 1 | 선택 CHECK | **채택**: `failure_code='CLAIM_FAILED'` 이면 `claim_failure_count >= 1`. 종결 후 실패 횟수는 유지한다 | PR ① #43 에서 운영 V2 에 반영하고 `F4CandidateColumnsTest` 에 정상·위반 케이스를 추가했다(로컬 통과, PR CI 성공) |
| 2 | `visible_at` 통합 | **도입하지 않음**. `next_attempt_at`(QUEUED)과 `lease_until`(RUNNING 만료)을 구분해 유지한다 | QUEUED 조회와 RUNNING 만료 조회 조건을 분리하고 PR ① #43 에서 분리하고 EXPLAIN 으로 각 조회가 자기 부분 인덱스를 쓰는 것을 약 4천 행 혼합 테이블 한 번 관찰했다. 운영 규모의 성능은 `[미검증]` |
| 3 | `limit_calls` 스냅샷 | **채택**: 예산 행이 최초 생성될 때의 설정값을 저장하고 같은 UTC 날짜 동안 고정한다. 예약·소비량이 저장된 한도를 넘지 않도록 DB CHECK 를 적용한다 | 해당 날짜의 예산 행이 아직 없으면 변경된 설정이 그 행의 최초 생성 때 반영될 수 있다(이미 만들어진 행은 바뀌지 않는다) |
| 4 | `INVALID_OUTPUT` 개명 | **개명하지 않고 기존 명칭 유지**(CEO 2026-11-01, §4 "명칭은 유지한다"). 이전의 "보류, PR ③ 착수 전 결정" 기록은 이 결정으로 대체됐다 | |
| 5 | ADR 0008 최종 검증 승인 | 당시(2026-10-31) **보류**: PR ③④ 의 시험을 최종 승인 조건으로 삼는다. **2026-11-18 최종 승인됨(§0.4)** | 위 표의 세 단계 구분 참고 |
| 6 | 구현 착수 | PR ① 운영 마이그레이션·예산 스키마, PR ② 등록 트리거·응답 계약 **승인**. PR ③④ 는 별도 착수 승인 필요 | 워커·예산 정산·lease 복구 코드는 구현하지 않는다. **PR ① 착수 전에 구체 구현 계획(운영 마이그레이션, 인덱스, CHECK, 시험 범위)을 먼저 보고한다** |
| 7 | `mode` 와 응답·부팅 | `mode=off` 이면 신규 등록 응답의 `aiReply` 는 **null 로 확정**. `mode≠off` 인데 워커가 비활성이면 **부팅을 거절**한다 | 부팅 검사는 설정 조합 검사일 뿐 워커가 정상 가동 중임을 보장하지 않는다. 실제 처리 여부는 워커 구현 이후 상태·감사로 확인해야 한다 |
위 결정은 모두 설계·착수 단계의 승인이다. PostgreSQL 에서 실행해 확인한 것은 추가되지 않았고 기존 `[미검증]` 표시는 그대로다.

## 0.3 CEO 확정 (2026-11-18, ADR 0008 최종 승인 전 마지막 보강)
(당시 기록. 이 확정 시점의 ADR 상태는 "방향 승인, 최종 승인 보류"였고 2026-11-18 에 최종 승인됐다. §0.4) 아래는 정책 확정이다. 이번 결정에 포함되지 않은 이 문서의 `[결정 필요]`·`[미검증]` 은 승인되지 않은 채 남는다.
- **병합 상태(사실 정정)**: F4 3a PR #66, F4 3b PR #67(병합 승인 근거 미확인, `stage3-f4-claim-failure-design.md` 참조), 서비스 수준 동시성 시험 PR #72(`2715be9`), ADR 0008 추가 검증 PR #73(`f4569f7`)은 모두 main 에 병합됐다. 위 §0.2 의 "PR ③④ 는 별도 착수 승인 필요"는 당시 기록이며 현재 이 PR들은 병합됐다. 병합은 ADR 최종 승인도, F4 종결(`bantero.ai.worker.claim-failure-terminal.enabled`, 기본 false)의 운영 활성화도 뜻하지 않는다.
- **확정 정책**: ① 정산 방식 R. ② P1 최선 노력 취소 우선순위(#14): 복구가 DELETED 를 관찰하면 CANCELLED 우선, ACTIVE 관찰 뒤 삭제가 확정되면 `FAILED(LEASE_EXPIRED)` 허용. ③ R3.5: 날짜 변경 뒤 새 날짜 한도 부족이면 `FAILED(BUDGET_LIMIT)`(이월 없음). ④ `limit_calls` 날짜별 스냅샷 유지. ⑤ 일일 정산은 감사·보고만, 자동 보정 금지. ⑥ I6 직접 감사 불가를 잔여 위험으로 수용, 슬롯 이벤트 원장 미도입. ⑦ `lease_until` 은 완료 fencing 조건에서 제외, RUNNING 이탈 UPDATE 는 `status='RUNNING' AND attempt_count=:n` 으로 fencing. ⑧ RT-52 운영 감사 쿼리·보고 절차는 운영 워커 활성화 전 필수 조건.
- **잔여 위험으로 수용(검증 완료 아님)**: 신규 예산 행 INSERT 경로, 멱등 키 행의 직접 락 탐침, FK KEY SHARE 전체 경로의 락 모드는 현재 검증 환경에서 확인하지 않았다. 별도 프로세스·운영 규모·장시간 검증, N4(3a 보류와 등록·삭제 경합), N6(완료 시간 예산·ABANDONED)도 수행하지 않았다. 이 항목들은 ADR 설계 승인의 차단 조건에서 제외하되 미검증 위험으로 기록한다.
- **RT-43(정산표 #1~#31) 검증 수준**은 `stage3-regression-test-plan.md` RT-43 행의 행별 표가 기준이다(직접·간접·미보강 구분 유지).

## 0.4 ADR 0008 최종 승인 (2026-11-18, CEO)
ADR 0008 은 **최종 승인**됐다. 최종 승인 조건 5가지를 CEO 가 충족으로 판정했고 명시된 잔여 위험은 수용했다(검증 완료가 아니다). 근거: main `49498ec`(PR #74), main CI run 44240838500 성공, `test_summary.py` 기준 783개·실패 0·건너뜀 0. 이 문서의 §0.2·§0.3 와 §3.1 의 "보류"·"미승인" 서술은 당시 기록이다. 운영 활성화 승인이 아니다(AI 워커 운영 활성화·F4 종결 기본값 false 변경·실제 AI 모델 연결·운영 배포는 각각 별도 승인, RT-52 운영 감사 쿼리·보고는 운영 활성화 전 필수).
- **계속 남는 것**: 교착 부재 증명 불가와 제한된 PostgreSQL 시험 범위, I6 직접 감사 불가, N4·N6·별도 프로세스·운영 규모·장시간 시험 미수행, #27 의 COMMIT 결과 불명·`expectOne` 0행 미검증, 미검출 변이 2건의 동등성 미증명, §9 의 CEO 미확정 항목(4·5·7·9번 등).

## 1. IMPLEMENTATION §7 과의 차이
| 항목 | §7 | 이 계약 | 사유 |
|---|---|---|---|
| `ai_reply_jobs.result_comment_id` | 있음 | 없음(D4, 확정 승인) | `comments.generated_by_job_id` 와 서로를 가리키는 순환(사후 UPDATE 필요), 이중 기록 |
| `ai_reply_jobs.reserved_budget_date` | 없음 | 추가 | 예약일 D 의 작업을 D+1 에 소비하면 예산 행이 어긋난다 |
| `ai_daily_budgets` 토큰 컬럼 | 있음 | 이월 | stub 은 토큰을 쓰지 않는다(6단계) |
| AI 모드 기본 | stub | off(local 만 stub) | 비로컬에서 가짜 AI 댓글 공개 방지(D1) |
| ADR 0003 의 `job_id` | 필요하면 추가 | 불필요 | `trigger_comment_id` 로 작업을 찾을 수 있다 |

## 2. 스키마(V2, 제안)
- `ai_reply_jobs(id, agent_id → actors, trigger_comment_id → comments, status, attempt_count, lease_until, next_attempt_at, failure_code, model_id, prompt_version, context_comment_ids, reserved_budget_date, created_at, updated_at)`; `unique(agent_id, trigger_comment_id)`; status CHECK(QUEUED/RUNNING/SUCCEEDED/SKIPPED/CANCELLED/FAILED).
- `ai_daily_budgets(budget_date_utc PK, reserved_calls, consumed_calls)`; 음수 금지 CHECK. 한도(reserved+consumed ≤ 한도)는 현재 코드가 보장한다. `limit_calls` 스냅샷 컬럼은 채택됐고(§0.2 #3) 작업 상태 CHECK 후보는 §3.1.
- `comments.generated_by_job_id uuid null unique → ai_reply_jobs`. 삭제 UPDATE 가 바꾸는 컬럼(status, body, deleted_at)과 무관해야 한다. 삭제의 락 모드가 FOR NO KEY UPDATE 로 유지되는 근거는 "삭제 UPDATE 가 어떤 key 컬럼의 값도 바꾸지 않는다"이다(정정: 이전 문구는 "새 유니크 인덱스가 위 컬럼을 포함하지 않으므로"라고 썼으나 정확한 근거는 이쪽이다. `softDelete` 주석 전제와 같은 결론). D4 검증 결과는 §2.1.
- 인덱스: claim 용 `(status, next_attempt_at)` 부분 인덱스, 게시글별 활성 작업 조회용. 인덱스 사용은 EXPLAIN 시험으로 확인한다.
- **미결 결함(CTO 지적, `[결정 필요]`)**:
  - claim 인덱스 `(status, next_attempt_at)` 는 RUNNING 의 lease 만료 분기(`lease_until`)를 덮지 못한다. 인덱스를 둘로 나누거나 `visible_at` 같은 단일 컬럼을 두는 방안이 필요하다. **결정(§0.2 #2)**: `visible_at` 은 도입하지 않고 QUEUED·RUNNING 만료 조회를 분리해 실행 계획으로 검증한다.
  - `unique(agent_id, trigger_comment_id)` 의 선행 컬럼이 `agent_id` 라서 D6 의 `trigger_comment_id` 단독 조회에 맞지 않는다. 컬럼 순서를 `(trigger_comment_id, agent_id)` 로 바꾸거나 보조 인덱스가 필요하다.
  - `bantero.ai.mode≠off` 인데 `bantero.ai.worker.enabled=false` 이면 작업과 예약만 쌓이고 처리되지 않는다. 부팅 시 조합 검증·경고·거절 중 하나를 정해야 한다. **결정(§0.2 #7)**: 부팅을 거절한다(설정 조합 검사일 뿐 가동 보장은 아니다).

### 2.1 D4 검증 계획과 결과
검증은 백엔드 PR ① 로 실제 PostgreSQL(Testcontainers)에서 실행했다(PR #32, 브랜치 `test/api-d4-lock-verification`, 커밋 `34645d6`). 구조는 `CommentDeleteConcurrencyTest` 의 `Hold` 와 NOWAIT 탐침을 재사용한다. 아래 표의 "기대"는 설계이고, 결과는 표 아래 "결과"에 있다.
| # | 시험 | 기대 | 설계와 다르면 |
|---|---|---|---|
| T6-1 | 삭제를 보류하고 부모에 NOWAIT 탐침: `for key share` 통과, `for share`·`for no key update`·`for update` 는 55P03 | 삭제 락 모드 NO KEY UPDATE 유지 | `for key share` 가 막히면 **D4 기각**하고 CEO 에 보고 |
| T6-2 | 트리거 삭제를 보류하고 작업 행에 `for update nowait` | 통과(삭제가 작업 행을 잠그지 않음) | 막히면 삭제 경로와 큐 락의 새 의존이 생김. 보고 |
| T6-3 | `lockParent` 가 여전히 삭제를 대기시킴(RT-23 ②) | 기존 시험 그대로 통과 | 실패하면 보고 |
| T6-4 | 완료 트랜잭션 보류 중 작업 행에 `for key share nowait` 통과, `for no key update nowait` 는 55P03 | 작업 UPDATE 는 NO KEY UPDATE | KEY SHARE 가 막히면 claim 의 `FOR UPDATE` 가 FK 검사와 충돌 |
| T6-5 | 같은 `generated_by_job_id` 로 두 댓글 INSERT 는 23505, NULL 은 여러 개 허용 | 지정한 제약 이름으로 거절 | 거절 못 하면 **D4 기각** |
| T6-6 | `pg_index` 로 새 인덱스 컬럼이 `generated_by_job_id` 하나뿐 | 삭제가 바꾸는 컬럼 미포함 | 포함하면 락 모드가 달라질 수 있음 |
| T6-7 | V2 가 V1 데이터가 있는 DB 위에서 성공하고 `validate` 통과 | 통과 | 실패 시 변경 범위 보고 |
- **결과(2026-10-31, 로컬 실행 16개 통과, 후보 스키마는 테스트 리소스 `db/stage3-candidate/V2__stage3_candidate.sql`)**: 설계와 다른 결과는 없었다.
  | 항목 | 실행·확인된 것 |
  |---|---|
  | T6-1 | 후보 스키마에서 삭제 중 KEY SHARE 통과, SHARE·NO KEY UPDATE·UPDATE 는 55P03 |
  | T6-2 | 트리거 삭제가 작업 행을 잠그지 않음(작업 행 FOR UPDATE NOWAIT 통과) |
  | T6-3 | 등록의 부모 `FOR SHARE` 가 삭제를 대기시키고 커밋 뒤 삭제 통과, 답글 유지 |
  | T6-4a | 완료 순서(트리거 FOR SHARE → 작업 UPDATE → AI 댓글 INSERT) 중 작업 행은 KEY SHARE 만 통과, NO KEY UPDATE 는 충돌, 트리거 삭제는 완료와 직렬화 |
  | T6-4b | AI 댓글 INSERT 만 쥘 때 작업 행은 NO KEY UPDATE 호환·FOR UPDATE 충돌 → claim 은 FOR NO KEY UPDATE 여야 함 |
  | T6-5 | `uq_comments_generated_by_job` 23505, NULL 다중 허용, 없는 job 은 FK 23503 |
  | T6-6 | `generated_by_job_id` 를 포함한 유니크 인덱스는 그 컬럼 하나뿐, status·body·deleted_at 포함 유니크 인덱스 없음 |
  | T6-7 | 빈 DB 에서 V1+V2 와 Hibernate validate 통과, V1 데이터가 있는 DB 위에서도 V2 성공·기존 행 그대로·새 컬럼 NULL |
  추가 확인: 작업 CHECK(유효 7·위반 10), 예산 CHECK, `unique(agent_id, trigger_comment_id)`, FK 가 DEFERRABLE 이 아님, 한쪽만 TRUNCATE 하면 0A000. 변이 확인 5개(예: `unique(generated_by_job_id, status)` 로 바꾸면 T6-1·T6-6 실패) 모두 해당 시험이 실패했다.
  **검증하지 않은 것**: 워커 동시성, 교착 부재, 예산 정산, claim 쿼리 자체, 낡은 워커. CI(Linux)는 PR #32 에서 gradle clean build 성공(실행 41082743840).
- 결과가 설계와 다르면(T6-1·2·5 실패는 D4 기각 사유) 대안(별도 테이블 `ai_reply_results(job_id pk, comment_id unique)` 또는 원안 `result_comment_id`)과 함께 CEO 에 보고한다. T6-3·4 가 다르면 §3.1 의 락 순서표를 다시 쓴 뒤 보고한다. T6-6·7 이 다르면 이 절의 문구만 정정한다.
- **순환 FK**: 행 수준 순환은 없다(`result_comment_id` 를 없앴으므로 작업은 사람 트리거 댓글을, AI 댓글은 작업을 가리킨다. 삽입 순서는 사람 댓글 → 작업 → AI 댓글). DEFERRABLE 은 필요 없다. 테이블 수준에서는 서로 참조하므로 `DatabaseTest` 의 TRUNCATE 에 `ai_reply_jobs`·`ai_daily_budgets` 를 같은 문장으로 넣어야 한다. AI 댓글 픽스처는 작업을 먼저 만든다. `[미검증]`
- **마이그레이션이 깨뜨리는 기존 시험(의도적으로 갱신, PR 본문에 따로 적는다)**: RT-08(`ActorPostConstraintsTest` 의 `generated_by_job_id` 부재 단언, 직접 확인), `FlywayMigrationTest` 의 제약 이름 집합과 지연 FK 개수, `EntityColumns` 컬럼 집합 비교(`Comment` 엔티티가 새 컬럼을 매핑해야 통과). 뒤의 둘은 본문을 읽지 않은 추정이다.

## 3. 락 순서 규칙(ADR 0008, 2026-11-18 최종 승인. 방향 승인 2026-10-30. 잔여 위험은 §0.4)
예산 행은 **모든 트랜잭션에서 마지막**에 잠그고, 그 뒤에는 새 행 INSERT 만 한다(정정 제안: 작업 INSERT 도 FK 검사로 `actors` 와 트리거 댓글에 KEY SHARE 를 잡는다. 실질 위험은 없지만 "새 행 INSERT 만"은 정확하지 않으므로 §3.1 의 계급 표현으로 바꾼다). 삭제 경로(`softDelete`)는 바꾸지 않는다.
| 트랜잭션 | 순서 |
|---|---|
| 등록 | 키 행 → 부모 `FOR SHARE` → 댓글 INSERT → 예산 행(조건부 upsert) → 작업 INSERT |
| claim | 작업 `FOR NO KEY UPDATE SKIP LOCKED` → 예산. 트리거 상태는 락 없이 읽기만(조기 취소 최적화) |
| 완료 | 트리거 `FOR SHARE OF c`(`actors` 행까지 잠그지 않는다) → 작업 → AI 댓글 INSERT(`GREATEST` 시각, `generated_by_job_id`) |
- 완료에서 트리거를 잠근 뒤 상태를 읽는다(`where status='ACTIVE'` 를 걸면 대기 후 재평가에서 행이 사라져 삭제와 부재를 구분 못 한다).
- 삭제가 먼저 커밋되면 CANCELLED 로 처리하고 게시하지 않는다. 워커가 먼저 잡으면 삭제 UPDATE 가 대기하고 AI 답글은 유지된다(IMPLEMENTATION §8.3).
- 삭제 트랜잭션에는 작업 취소 로직을 넣지 않는다.
- **(2026-11-18 갱신 전 원문, 구현 PR 전 기록) 미완성 — 아래 §3.1 에 CTO 설계 제안이 있으나 CEO 미승인이며 실제 PostgreSQL 시험이 없다. 완료로 표시하지 않는다. 현재는 PR ③④(#61~#73) 시험과 §0.3 의 CEO 확정이 있고, 항목별 시험 근거와 판정은 ADR 0008 조건 표가 기준이며 이 목록을 완료로 읽지 않는다**: ① 성공·실패·취소 시 예약 예산 정산 ② lease 만료·워커 중단 후 복구 ③ 날짜 변경을 수반하는 재시도와 예약 예산 이동 ④ 작업 완료 저장 실패 시 중복 결과 방지 ⑤ 락 순서·교착의 실제 PostgreSQL 회귀 시험. 테이블 수준에서는 `comments ↔ ai_reply_jobs` FK 가 순환이므로 구현 PR 에서 `DatabaseTest` 의 TRUNCATE 에 두 테이블을 같은 문장으로 넣어야 한다.
- 교착은 이 순서 논증과 확률 시험으로 보완한다. **증명이 아니다.**

### 3.1 설계 제안 — CTO 검토 2026-10-30 (제목은 작성 당시 상태. 이후 CEO 확정 항목은 §0.3, 시험 상태는 ADR 0008 조건 표 참조)
이 절은 CTO 가 문서와 코드를 읽고 쓴 제안이다. 작성 당시에는 새 SQL 이나 시험을 실행하지 않았으므로 PostgreSQL 동작에 관한 서술에 `[미검증]` 이 붙어 있다. 이후 PR ③④ 시험(서비스 수준 PostgreSQL 17.11)이 일부를 확인했지만 개별 `[미검증]` 표기는 해당 시험이 그 문장을 직접 확인했다고 대조된 곳에서만 지운다. 이번(2026-11-18) 정정에서는 표기를 일괄 제거하지 않았다. 아래 `[결정 필요]` 중 §0.3 이 확정한 항목은 해당 위치에 확정을 병기했다.

기호: L 일일 한도(기본 30), MAX 시도 한도 = 최초 1 + 재시도 1 = 2, E 트랜잭션이 `Clock` 에서 한 번만 계산한 UTC 날짜, D 작업의 `reserved_budget_date`, n claim 으로 얻은 `attempt_count`.

#### 3.1.1 정산 방식 (**R 채택, CEO 2026-10-31**. S·T 는 채택하지 않음. 아래 비교는 근거로 남긴다)
| | 방식 R (CTO 권고) | 방식 S (IMPLEMENTATION §8.2 문구에 가장 가까움) |
|---|---|---|
| 예약 | 최초 시도만 등록 시 예약. 재시도·복구는 claim 시 "예약+소비"를 한 문장으로 처리 | 재시도도 실패 확정 시 미리 예약 |
| 소비 | claim 트랜잭션 안(= 시도 시작) | 호출 직전 별도 트랜잭션 |
| 완료 트랜잭션의 예산 접근 | 없음 | 재시도 예약 때문에 있음 |
| 크래시 후 남는 예약 | RUNNING 에는 남지 않는다(이미 소비) | RUNNING 에 남을 수 있어 보수 정산 코드 필요 |
| 비용 | 호출 전 취소가 claim 이후이면 슬롯이 환불되지 않는다(보수적, 정책과 합치) | 상태·날짜 이동 경로와 락 사이클 후보 증가 |
이하 표는 R 기준이다. S 를 택하면 §3.1.3 의 표 일부를 다시 써야 한다. R/S/T 의 시나리오별 비교와 E1·E2 결과를 반영한 재제안은 `stage3-settlement-fencing-comparison.md` §2·§6 에 있다(모두 제안, 미승인).

#### 3.1.2 데이터 의미와 CHECK 후보
- `reserved_budget_date`: "최초 시도 예약이 걸려 있는 예산 행의 UTC 날짜". 등록 시 한 번 쓰고 claim(소비)이나 취소(해제)에서 NULL. 현재 시각으로 다시 계산하지 않는다.
- (F3) 아래 후보 CHECK 3종 중 예약-상태 CHECK 는 **정산 R 의 전제**다(S 채택 시 교체, T 채택 시 제거가 필요했다). R 채택으로 후보와 일치하며, 후보 V2 는 PR ① #43 으로 운영 마이그레이션 V2 가 됐다.
- `ai_daily_budgets.limit_calls int not null`: 행을 만들 때 설정값 L 을 복사한다. 한도 불변식이 DB CHECK 가 되는 대신 설정 변경은 다음 UTC 날짜부터 적용된다. **채택(CEO 2026-10-31, §0.2 #3)**: 해당 날짜의 행이 아직 없으면 변경된 설정이 최초 생성 때 반영될 수 있다.
| 제약 | 식 | 막는 것 |
|---|---|---|
| 예약-상태 | `(status='QUEUED' and attempt_count=0) = (reserved_budget_date is not null)` | 종료·RUNNING 작업이 예약을 쥔 채 남는 상태, 예약 없는 최초 QUEUED |
| lease-상태 | `(status='RUNNING') = (lease_until is not null)` | lease 누락 |
| 실패 코드 | `(status='FAILED') = (failure_code is not null)` | 실패 코드 없는 FAILED |
| 예산 | `reserved_calls>=0 and consumed_calls>=0 and reserved_calls+consumed_calls<=limit_calls` | 음수, 한도 초과 |

#### 3.1.3 예산 SQL 4종 `[미검증]`
```sql
-- (a) 등록 시 예약. 영향 행 1이면 성공, 0이면 한도 도달(NOT_SCHEDULED)
insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
select :d, 1, 0, :limit where :limit > 0
on conflict (budget_date_utc) do update
   set reserved_calls = ai_daily_budgets.reserved_calls + 1
 where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls;

-- (b) 예약 → 소비 (최초 시도 claim, D == E). 반드시 1행
update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 1
 where budget_date_utc = :d and reserved_calls > 0;

-- (c) 해제 (호출 전 취소, 날짜 이동). 반드시 1행
update ai_daily_budgets set reserved_calls = reserved_calls - 1
 where budget_date_utc = :d and reserved_calls > 0;

-- (d) 재시도·복구: 예약과 소비를 한 문장으로
insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
select :e, 0, 1, :limit where :limit > 0
on conflict (budget_date_utc) do update
   set consumed_calls = ai_daily_budgets.consumed_calls + 1
 where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls;
```
- 첫 INSERT 분기에는 ON CONFLICT 의 WHERE 가 적용되지 않으므로 `where :limit > 0` 을 붙였다. 한도 0 이하 설정은 부팅 시 거절해야 한다. 동시에 첫 행을 만들 때 후발자가 대기한 뒤 충돌 분기의 WHERE 를 최신 행 버전으로 다시 평가한다는 PostgreSQL READ COMMITTED 동작은 **E1 실험으로 확인했다**(PostgreSQL 17.11, 단일 행·2세션: (a)·(d) 모두 대기 뒤 WHERE 를 다시 평가해 한도 경계에서 0행, CHECK 위반 0 — `stage3-experiments-e1-e2.md`). 3개 이상 동시 세션과 40건 동시(RT-40)는 `[미검증]`.
- (b)·(c)가 0행이면 불변식 위반이다. 트랜잭션을 롤백하고 ERROR 로그를 남긴다. ~~같은 작업이 매 폴링마다 다시 실패하지 않도록 별도 트랜잭션에서 `FAILED(BUDGET_INCONSISTENT)` 로 닫는다~~ — **CEO 승인(2026-10-31)으로 대체**: `BUDGET_INCONSISTENT` 는 일반 작업별 오류와 구분하고 예산 정합성 문제로 경고·조사하며, **임의로 예약을 해제하거나 소비값을 보정하지 않는다.** 이때 작업의 상태(종결/보류/워커 정지)는 미확정이다(`stage3-f4-claim-failure-design.md` §8, CTO 권고는 보류). 예산 행은 건드리지 않는다.

#### 3.1.4 상태 × 이벤트 정산표 (R 기준)
"없음"은 예산 행을 읽지도 쓰지도 않는다는 뜻이다. 종료 상태(SUCCEEDED, SKIPPED, CANCELLED, FAILED)에서는 어떤 이벤트가 와도 UPDATE 의 상태 조건이 0행이 되어 아무 일도 없다(#26).
| # | 이벤트 | 시작 상태·조건 | 작업 전이 | 예산 변화 |
|---|---|---|---|---|
| 1 | 등록, 트리거이고 `mode≠off`, 여유 있음 | (작업 없음) | INSERT QUEUED(attempt 0, D=E, next_attempt_at=now) | E: reserved +1 |
| 2 | 등록, 트리거이고 한도 도달 | (없음) | 작업 없음. 응답 `NOT_SCHEDULED/BUDGET_LIMIT` | 없음 |
| 3 | 등록, 비트리거 또는 `mode=off` | (없음) | 작업 없음, `aiReply=null` | 없음 |
| 4 | claim, 트리거 ACTIVE, D==E | QUEUED, attempt 0 | RUNNING, attempt 1, lease=now+90s, D=NULL | E: reserved −1, consumed +1 |
| 5 | claim, D≠E, ACTIVE, E 여유 있음 | QUEUED, attempt 0 | RUNNING, attempt 1, D=NULL | D: reserved −1, 그 다음 E: (d)로 consumed +1 (§3.1.6) |
| 6 | claim, D≠E, E 한도 도달 | QUEUED, attempt 0 | FAILED(BUDGET_LIMIT), D=NULL | D: reserved −1 만 |
| 7 | claim, 트리거 DELETED (호출 전 취소) | QUEUED, attempt 0 | CANCELLED, D=NULL | D: reserved −1 (해제) |
| 8 | claim, 재시도, ACTIVE, 여유 있음 | QUEUED, attempt ≥1 | RUNNING, attempt +1 | E: (d) consumed +1 |
| 9 | 같은 조건에서 한도 도달 | QUEUED, attempt ≥1 | FAILED(BUDGET_LIMIT) | 없음 |
| 10 | 같은 조건에서 트리거 DELETED | QUEUED, attempt ≥1 | CANCELLED | 없음 (예약 없음) |
| 11 | lease 만료 복구, attempt<MAX, ACTIVE, 여유 있음 | RUNNING, `lease_until<now` | RUNNING, attempt +1, 새 lease | E: (d) consumed +1 |
| 12 | 복구, attempt<MAX, 한도 도달 | RUNNING 만료 | FAILED(BUDGET_LIMIT) | 없음 |
| 13 | 복구, attempt≥MAX | RUNNING 만료 | FAILED(LEASE_EXPIRED) | 없음 (이미 소비됨, 보수 정산) |
| 14 | 복구, 트리거 DELETED | RUNNING 만료 | CANCELLED (#13 보다 우선). **P1 최선 노력으로 확정(CEO 2026-11-18)**: 복구가 DELETED 를 관찰하면 CANCELLED 우선, ACTIVE 관찰 뒤 삭제가 확정되면 `FAILED(LEASE_EXPIRED)`(또는 소비 후 취소)가 가능함을 허용한다 | 없음 |
| 15 | 모델 호출 시작 | RUNNING | DB 변화 없음 (로그만) | 없음. claim 에서 이미 소비 |
| 16 | Reply, 검증 통과, 트리거 ACTIVE | RUNNING, attempt n | SUCCEEDED + AI 댓글 INSERT | 없음 |
| 17 | Reply, 트리거 DELETED | RUNNING, attempt n | CANCELLED (결과 폐기) | 없음 (소비 유지, 호출이 실제로 일어났다) |
| 18 | Skip | RUNNING, attempt n | SKIPPED | 없음 |
| 19 | Transient, attempt<MAX | RUNNING, attempt n | QUEUED(next_attempt_at=now+backoff), D=NULL. **F4 3b: `claim_failure_count`=0 으로 초기화**(RUNNING 중 복구 경로 claim 실패가 QUEUED claim 3회에 합산되는 것을 막음. 이 분기에서만) | 없음 (재시도 슬롯은 #8 에서) |
| 20 | Transient, attempt≥MAX | RUNNING, attempt n | FAILED(코드) | 없음 |
| 21 | Permanent | RUNNING, attempt n | FAILED(코드) | 없음 |
| 22 | 출력 검증 실패 | RUNNING, attempt n | FAILED(INVALID_OUTPUT) | 없음 |
| 23 | 알 수 없는 예외 | RUNNING, attempt n | FAILED(UNEXPECTED). 이 마킹마저 실패하면 RUNNING 유지 → #11/#13 | 없음 |
| 24 | fencing 실패(UPDATE 0행) | 상태나 attempt 가 달라짐 | 변화 없음. 오류가 아니라 무시 | 없음 |
| 25 | 트리거 삭제(삭제 트랜잭션) | 임의 | 작업을 건드리지 않음 | 없음 |
| 26 | 종료 상태에서 임의 이벤트 | SUCCEEDED/SKIPPED/CANCELLED/FAILED | 0행 | 없음 |
| 27 | claim 트랜잭션 중 예외 | QUEUED/RUNNING | 전부 롤백 | 없음 |
| 28 | claim 실패 기록 3회째 종결(F4 3b, PR #67 병합 `7d642df`(병합 승인 근거 미확인), 종결 설정 켜짐(기본 false 유지, 운영 활성화 미승인), 가드·속도 상한 통과), 작업이 예약 보유 | QUEUED, attempt 0 | FAILED(CLAIM_FAILED), count+1, D=NULL, lease NULL | D(작업이 쥔 날짜, 과거일 수 있음): reserved −1 같은 트랜잭션. 0행이면 전체 롤백(작업·예산 불변) 뒤 3a 보류 |
| 29 | 같은 조건, 예약 없음 | QUEUED, attempt ≥1 또는 RUNNING | FAILED(CLAIM_FAILED), count+1, lease NULL | 없음 (예산 행 접근 안 함) |
| 30 | claim 뒤 모델 호출 전에 트리거가 DELETED 로 관찰됨(PR B, CEO 확정 2026-11-18, §4.2) | RUNNING, attempt n(claim 직후) | CANCELLED(외부 호출 없음) | 없음 (claim 에서 소비된 슬롯 유지, 환불 없음, 예산 UPDATE 없음) |
| 31 | claim 뒤 모델 호출 전에 트리거 ACTIVE 이나 부모·게시글이 없거나 유효하지 않음, 또는 트리거 행 없음(PR B, §4.2) | RUNNING, attempt n(claim 직후) | FAILED(UNEXPECTED)(외부 호출 없음) | 없음 (소비 유지, 예산 UPDATE 없음) |
- **#30·#31(PR B 추가, 2026-11-18)**: 번호를 새로 붙였고 #1~#29 의 의미는 바꾸지 않았다. 둘 다 예산 문장을 실행하지 않으므로 I1·I2·I4 는 영향이 없다. I3(RUNNING·종료 작업은 예약을 쥐지 않음)은 claim 이 이미 `reserved_budget_date` 를 NULL 로 만든 뒤라 유지된다. I5(`sum(consumed)=sum(attempt_count)`)는 claim 에서 소비 1·attempt 1 이 함께 올라간 상태 그대로라 유지된다(소비 후 환불 경로를 만들지 않은 이유: 환불하면 I5 가 깨진다). I7 은 AI 댓글을 만들지 않는 종료라 영향이 없다. #30 은 #17(호출 뒤 트리거 삭제)과 같은 상태·예산 결과이나 외부 호출이 없었다는 점이 다르다. 시험: `AiWorkerRequestContextTest`(종료 직후 `assertAudit` I1~I5·I7).
- **N1(검증된 결함, SQL 수준)**: 위 표의 #8·#11(claim 의 재시도·복구 경로)에는 `attempt_count < MAX` 검사가 없다. 낡은 워커의 미fenced Transient 가 작업을 QUEUED(attempt 2)로 되돌리면 상한 없는 claim 이 attempt 3 으로 올려 시도 한도를 넘긴다 — E2-2 로 SQL 수준 재현(`stage3-experiments-e1-e2.md`). 정정안은 비교 문서 §5(제안, 미승인).
- #14 가 #13 보다 우선하는 것은 "삭제된 댓글에는 더 쓰지 않는다"를 앞세운 정책이며 P1 최선 노력으로 확정됐다(CEO 2026-11-18, §0.3). 복구가 트리거를 락 없이 읽으므로 ACTIVE 관찰 뒤 삭제가 커밋되는 틈은 허용된다(시험: `AiWorkerLeaseExpiredRaceTest` A4-a~d, 현재 동작 고정).
- #23 은 "알 수 없는 예외는 재시도하지 않는다"(§4)와 충돌한다. 마킹 실패 후 복구가 호출을 한 번 더 할 수 있고 시도 한도로만 제한된다. 문서에 그 한계를 둔다.

불변식과 지키는 장치:
| ID | 불변식 | 지키는 장치 |
|---|---|---|
| I1 | reserved, consumed ≥ 0 | CHECK + (b)(c)의 `reserved_calls>0` 조건. 0행이면 롤백 |
| I2 | reserved + consumed ≤ limit_calls | CHECK + (a)(d)의 `<` 조건. (b)(c)는 합을 늘리지 않는다 |
| I3 | 종료·RUNNING 작업은 예약을 쥐지 않는다. 최초 QUEUED 만 쥔다 | 작업 CHECK(예약-상태) |
| I4 | 날짜 d 마다 `reserved_calls(d)` = `count(jobs where reserved_budget_date=d)` | 감사 쿼리(이중 장부 일치) |
| I5 | `sum(consumed_calls)` = `sum(attempt_count)` (행이 삭제되지 않는 한) | 감사 쿼리. 소비 1회 = claim 1회 |
| I6 | 슬롯당 정산은 정확히 1회 | 아래 토큰 규칙 |
| I7 | `SUCCEEDED` ⇔ `generated_by_job_id=job.id` 인 댓글이 정확히 1개 | 같은 트랜잭션 + unique + 감사 쿼리(교차 테이블이라 DB CHECK 불가) |
I6 토큰 규칙: 작업 행이 토큰이다. 예약을 바꾸는 모든 경로는 (1) 작업 행을 `FOR NO KEY UPDATE` 로 잠그고 상태를 확인하거나 작업 UPDATE 의 영향 행이 1임을 확인한 뒤 (2) 같은 트랜잭션에서 예산 UPDATE 를 한다. 두 번째 시도는 작업 쪽 조건에서 걸려 예산 문장에 도달하지 못한다. 등록은 반대 방향이다: 예산 upsert 가 1행일 때만 작업을 INSERT 하고, `unique(agent_id, trigger_comment_id)` 위반이 나면 트랜잭션 전체가 롤백되어 예약도 사라진다.
일일 정산은 "감사 보고만"으로 하고 자동 보정은 하지 않는다 — **확정(CEO 2026-11-18)**. 운영 감사 쿼리·보고 절차(RT-52)는 **운영 워커 활성화 전 필수 조건**이다(현재 시험 쪽 감사만 있고 운영 쿼리는 미작성). I6(슬롯당 정산 1회)은 슬롯 이벤트 원장이 없어 직접 감사할 수 없으며 **잔여 위험으로 수용하고 원장은 현 단계에서 도입하지 않는다**(CEO 2026-11-18). I1·I4·I5·I7 집계 감사가 통과해도 슬롯 단위 정확성은 입증되지 않는다.

#### 3.1.5 fencing 범위, 크래시 복구, 완료 저장
- **fencing(정정 제안, N2: 계약 §4 의 "완료 UPDATE 만 fencing"과 불일치 — E2-1·E2-3 이 이 형태의 SQL 동작을, E2-2 가 미fenced 형태의 위험을 확인)**: 완료뿐 아니라 RUNNING 에서 나가는 모든 UPDATE(Reply, Skip, Transient, Permanent, 검증 실패, UNEXPECTED 마킹)가 `where id=:id and status='RUNNING' and attempt_count=:n` 을 쓴다. `attempt_count` 는 claim 에서만 증가하고 단조 증가라 `(RUNNING, n)` 이 한 번의 점유를 유일하게 식별한다. `lease_until` 은 fencing 조건에 넣지 않는다(만료됐어도 재점유 전이면 원래 워커의 완료를 받아들이는 편이 비용이 적다) — **확정(CEO 2026-11-18)**. RUNNING 이탈 UPDATE 의 fencing 은 `status='RUNNING' AND attempt_count=:n` 이다.
| 크래시 지점 | DB 상태 | 모델 호출 | 복구 경로 | 슬롯 | AI 댓글 |
|---|---|---|---|---|---|
| claim 커밋 전 | QUEUED 유지(롤백) | 없음 | 다음 폴링에서 정상 claim | 변화 없음 | 0 |
| claim 커밋 후, 호출 전 | RUNNING(n), 소비됨 | 없음 | lease 만료 후 #11 또는 #13 | 이미 소비, 재점유 시 추가 1 | 0 |
| 호출 중 | 위와 같음 | 공급자가 처리했을 수 있음 | 위와 같음. 재호출 시 중복 호출(비용) 가능 | 위와 같음 | 0 |
| 호출 후, 완료 트랜잭션 전 | 위와 같음, 결과는 메모리에서 소실 | 이미 발생 | 위와 같음 | 위와 같음 | 0 |
| 완료 트랜잭션 중 오류 | RUNNING(n) 유지(롤백) | 이미 발생 | 프로세스 안 재시도 → 실패하면 lease 복구 | 위와 같음 | 0 |
| 완료 커밋 직후, 응답 유실 | 종료 상태 | 이미 발생 | 재시도하면 fencing 0행 → 무시 | 변화 없음 | 1 |
- 시도 한도는 transient 재시도와 lease 복구가 공유한다: 1회차 크래시 → 복구(attempt 1→2), 2회차 크래시 → `FAILED(LEASE_EXPIRED)`, 1회차 Transient → 재시도 → 크래시 → `FAILED(LEASE_EXPIRED)`, 복구 2회차가 Transient 면 `FAILED(코드)`(재시도 없음).
- **위험(이월)**: lease 90초에는 하트비트가 없다. 호출 timeout 30초에 완료 재시도 시간을 더한 값이 lease 보다 작아야 한다(프로세스 안 완료 재시도 최대 2회, 합계 10초 이내를 권고). 호출 timeout 을 강제하려면 호출을 별도 스레드에서 `Future.get(timeout)` 로 감싸야 한다(단일 스레드 스케줄러가 직접 블로킹하면 강제할 수 없다).
- **완료 트랜잭션 순서(제안)**: ① `select status from comments where id=:trigger for share of c`(status 필터 없이) ② DELETED → 작업 UPDATE CANCELLED(fencing, 0행이면 무시), ACTIVE → 작업 UPDATE SUCCEEDED(fencing, 0행이면 롤백·무시) ③ AI 댓글 INSERT(`generated_by_job_id=:job`, `GREATEST` 시각, 영향 행 1 확인). Skip·Transient·Permanent·검증 실패는 INSERT 가 없으므로 ① 잠금 없이 작업 UPDATE 만 한다(락 순서의 부분 집합). 작업 UPDATE 를 INSERT 보다 앞에 둔다(fencing 판정이 INSERT 의 관문, `unique(generated_by_job_id)` 는 이중 안전장치).
- **"AI 댓글 ≤ 1개" 논증**:
| 상황 | 결과 | 막는 장치 |
|---|---|---|
| 같은 결과를 두 번 저장(재시도, 응답 유실 후 재전송) | 두 번째는 fencing 0행 → 무시, INSERT 에 도달하지 않음 | fencing |
| 낡은 워커(attempt 1)가 재점유(attempt 2) 뒤에 완료 | 작업 UPDATE 가 재점유 트랜잭션의 행 락을 기다린 뒤 조건 불일치로 0행 | fencing |
| 두 워커가 동시에 같은 attempt 로 완료 | 먼저 잠근 쪽이 성공, 뒤쪽은 0행 | 행 락 + fencing |
| 코드 결함으로 fencing 을 우회 | 두 번째 INSERT 가 23505, 트랜잭션 전체 롤백 | `unique(generated_by_job_id)` |
| 작업 UPDATE 는 성공했는데 INSERT 가 실패 | 같은 트랜잭션이라 작업 UPDATE 도 롤백, RUNNING 유지 | 원자성 |
  claim 을 `FOR NO KEY UPDATE` 로 하면 AI 댓글 INSERT 의 KEY SHARE 와 충돌하지 않는다(권고). `[미검증]`
- **호출 중복과 게시 중복의 구분(문서에 쓸 문장)**: 모델 호출은 exactly-once 가 아니다. 호출 후 완료 전 크래시, lease 복구, Transient 재시도로 같은 트리거에 최대 MAX 회 호출될 수 있고 호출마다 슬롯을 소비한다. 댓글 게시는 작업당 최대 1개이며 fencing 과 `unique(generated_by_job_id)` 가 보장한다. 게시된 내용은 호출 중 하나의 결과이며 어느 호출인지는 보장하지 않는다.
- **완료 저장 실패 후 상태와 예산**: 완료 트랜잭션 SQL 오류(롤백) → RUNNING(n) 유지, 예산 변화 없음(완료는 예산을 만지지 않는다), 프로세스 안 동일 결과로 재시도(최대 2회, 합 10초)하고 모두 실패하면 포기해 lease 복구에 맡긴다. 커밋 응답 유실 → 이미 종료, 재시도의 fencing 0행은 종료 상태를 읽어 성공으로 취급(오류 아님). 23505 → 결함 신호, ERROR 로그, 재시도하지 않고 lease 복구. 모든 경우에 모델 결과는 메모리에만 있어 복구가 재호출하면 슬롯이 추가로 소비된다(비용 위험). 완료 UPDATE 0행을 "종료 상태 확인 후 정상 종료"와 "상태가 달라서 오류"로 구분해야 한다.

#### 3.1.6 UTC 자정과 예산 행 이동
| 규칙 | 내용 |
|---|---|
| R3.1 | 날짜는 트랜잭션마다 `Clock` 에서 `LocalDate` 로 한 번만 계산하고 같은 변수를 예산 문장과 작업 컬럼에 모두 바인딩한다(두 번 계산하면 자정에 예약일이 어긋난다) |
| R3.2 | 등록은 오늘(E) 행에만 예약한다. 미래 날짜 행을 만들지 않는다 |
| R3.3 | claim 에서 D==E 이면 (b). D≠E 이면 날짜 오름차순으로 "D 해제 → E 획득", E<D 이면 E 먼저(시계 오차 가정, 같은 오름차순 규칙) |
| R3.4 | 재시도·복구는 예약을 쥐지 않으므로 claim 시점 E 에서 (d). D 행 이동 불필요 |
| R3.5 | E 행에 여유가 없으면 FAILED(BUDGET_LIMIT)이고 D 는 해제한다. 다음 날로 미루지 않는다(오래된 댓글에 늦은 답글을 달지 않음). **확정(CEO 2026-10-31 정책 승인, 2026-11-18 재확인)**. |
| R3.6 | 한도는 UTC 달력일 단위다. 23:59:59 와 00:00:01 에 각각 L 회 가능해 어떤 24시간 구간에서는 2L 까지 간다. "하루"의 의미를 문서에 명시한다 |
claim(D<E) 트랜잭션: ① 작업 행 `for no key update skip locked` ② 트리거 상태 읽기(락 없음) ③ (c) D 행 해제(날짜 낮은 행 먼저) ④ (d) E 행 ⑤ ④가 1행이면 작업 UPDATE RUNNING, 0행이면 FAILED(BUDGET_LIMIT). 등록은 E 행 하나만 잡고 그 뒤 다른 행을 기다리지 않으므로 대기 사슬은 "claim(D) → claim(E) ← 등록(E)" 이며 사이클이 없다. `[미검증]`

#### 3.1.7 트랜잭션별 락 획득 순서표와 사이클 부재 논증(증명 아님)
"KEY SHARE(FK)"는 FK 검사가 잡는 암묵적 락이다. 자기 트랜잭션이 막 INSERT 한 행의 FK 검사는 대기가 없다.
| 트랜잭션 | 1 | 2 | 3 | 4 | 5 |
|---|---|---|---|---|---|
| 등록(트리거) | `idempotency_requests` 키 행 INSERT ON CONFLICT (`CommentCreateService.java:64`) | 부모 댓글 `FOR SHARE` (`:76`, `CommentRepository.java:106`) | 댓글 INSERT (KEY SHARE: posts, actors, 부모) | 예산 행 오늘(E) upsert, NO KEY UPDATE `[미검증: 모드]` | 작업 INSERT (KEY SHARE: actors, 트리거 댓글=자기 행) |
| 등록(비트리거) | 키 행 | 부모 `FOR SHARE` | 댓글 INSERT | (없음) | (없음) |
| claim(R) | 작업 행 `FOR NO KEY UPDATE SKIP LOCKED` | 트리거 댓글 읽기(락 없음) | 예산 행 D(해제) | 예산 행 E (오름차순) | 작업 UPDATE |
| 완료(Reply) | 트리거 `FOR SHARE OF c` | 작업 UPDATE (NO KEY UPDATE) | AI 댓글 INSERT (KEY SHARE: posts, actors, 트리거(자기 FOR SHARE), 작업(자기)) | (없음) | (없음) |
| 완료(Skip/Transient/Permanent/실패) | 작업 UPDATE | (없음) | (없음) | (없음) | (없음) |
| claim 실패 기록·종결(F4 3b) | 작업 행 `FOR NO KEY UPDATE`(R1, 보류·지연 포함) | (없음) | 종결 때만 예산 행 D(작업이 쥔 날짜) UPDATE. QUEUED attempt ≥1·RUNNING 은 예산 접근 없음 | (없음) | (없음) |
| 취소·복구(claim 안) | claim 의 1~4 와 동일. 복구는 해제 없이 예산 E (d) | | | | |
| 삭제 | 댓글 행 UPDATE, NO KEY UPDATE (`CommentRepository.java:147-153`). 한 문장 | | | | |
| 감사(일일 정산) | 행 락 없음. `REPEATABLE READ READ ONLY` 스냅샷 | | | | |
락 계급: 1 = 키 행, 2 = 댓글 행, 3 = 작업 행, 4 = 예산 행(날짜 오름차순), 5 = 새로 INSERT 한 행과 KEY SHARE. 등록은 1·2·4·5, claim 은 3·4, 완료는 2·3·5, 삭제는 2, 감사는 락 없음이므로 모든 트랜잭션이 계급을 비감소로 올라가고 같은 계급 안에서는 오름차순이다. 서로를 기다리는 사슬이 한 방향이라 사이클이 없다는 것이 논증이다. **증명이 아니며** 한계는 다음과 같다.
| 한계 | 설명 |
|---|---|
| 암묵적 FK 락 | KEY SHARE 를 계급 5 로 취급했다. 어떤 경로에서도 FOR UPDATE 나 key 변경이 없다는 전제가 필요. 삭제는 key 컬럼을 바꾸지 않는 단문 UPDATE |
| 테이블 수준 락 | 일반 DML 은 ROW EXCLUSIVE 로 서로 충돌하지 않는다. TRUNCATE 만 ACCESS EXCLUSIVE 이며 시험의 `DatabaseTest` 에서만 쓴다 |
| JPA 플러시 순서 | 엔티티 UPDATE 를 쓰면 Hibernate 가 문장 순서를 바꿔 계급이 뒤집힐 수 있다. 이 경로들은 기존 패턴처럼 네이티브 SQL 로 쓴다 |
| ON CONFLICT 투기 삽입 | 키·예산 행 INSERT 의 충돌 대기를 계급 1·4 로 취급했다 |
| 풀 고갈 | 앱 수준 자원 교착. 모델 호출은 트랜잭션 밖이라 연결을 쥐지 않는다는 점을 RT-50 이 확인한다 |
| 시계·인스턴스 수 | 다중 인스턴스에서 E<D 같은 역전이 있어도 오름차순 규칙이 같다. 시계 오차는 가정이다 |

## 4. 워커 규칙
- DB 를 읽고 쓰는 스레드는 단일 스케줄러 스레드 하나다(모델 호출용 별도 스레드는 §4.1, 그 스레드는 DB 를 만지지 않는다). `bantero.ai.worker.enabled`(기본 false)와 `bantero.ai.mode`(기본 off)로 켠다. 테스트는 `runOnce()` 를 직접 부른다. (`mode≠off` 인데 워커가 꺼진 조합의 처리는 §2 미결.)
- runner 는 비트랜잭션이고 claim·complete 는 별도 빈이다(프록시 자기호출 방지, 모델 호출이 트랜잭션 밖).
- **fencing(방향 CEO 승인 2026-10-31, N2 정정 반영)**: RUNNING 에서 나가는 모든 UPDATE(Reply 완료, Skip, Transient, Permanent, 검증 실패, UNEXPECTED 마킹)는 `status='RUNNING' and attempt_count=:내 시도번호` 로 fencing 한다(lease 만료 후 재점유된 작업을 늦은 워커가 덮어쓰지 못하게). 이전에는 이 절이 완료 UPDATE 만 말해 §3.1.5 와 달랐다(N2). 필수 조건: claim 의 재시도·복구 경로에 `attempt_count < MAX` 검사, 한도 도달 작업이 QUEUED 에 영구 잔류하지 않는 최종 상태 전이. 구현 방식·실패 코드·0행 처리 규칙(N3)은 미확정이다(비교 문서 §5·§9).
- lease 만료 작업은 claim 대상에 포함한다. 복구는 허용된 재시도 1회로 보고 새 슬롯을 소비하며, 시도 한도에 이미 도달했으면 `FAILED(LEASE_EXPIRED)`. 소비 문장은 §3.1.3 (d) 제안.
- 출력 검증은 공급자 비의존으로 워커에 둔다: 비어 있지 않음, 500 코드 포인트 이하, `CommentBody` 와 같은 불가시 문자 규칙, 실패 시 `FAILED(INVALID_OUTPUT)`. 알 수 없는 예외는 `FAILED(UNEXPECTED)` 로 재시도하지 않는다(비용 통제). 단 마킹이 실패하면 복구가 한 번 더 호출할 수 있다(§3.1.4 #23).
- `AiReplyClient.generate(AiReplyRequest)` 는 sealed 결과 `Reply(text) | Skip | Transient(code) | Permanent(code)` 를 돌려준다.
- 시간은 `Clock` 빈에서 받아 SQL 파라미터로 넘긴다(lease·`next_attempt_at`·예산 날짜). 모델 호출 timeout 은 `System.nanoTime` 기준 실시간이라 시험에서 `Clock` 을 움직여도 변하지 않는다(의도된 분리, §4.1). 댓글 `created_at` 은 계속 DB `clock_timestamp()` 이므로 두 시계가 섞인다. 다중 인스턴스 시계 오차는 lease 90초 대비 무시 가능하다고 가정한다. `[미검증]`
- 모델 공급자 호출의 exactly-once 는 보장하지 않는다. 댓글 게시만 한 번으로 보장한다.

### 4.1 ③-a 확정 설계 (CTO 검토 2026-11-01 → CEO 승인 2026-11-01. **local 검증 범위이며 운영 사용을 승인하지 않았다. 아래 PostgreSQL 동작은 구현 PR 의 시험 전까지 `[미검증]`**)
- **완료(Reply) 0행 처리(N3)**: 순서는 트리거 `FOR SHARE`(status 필터 없음) → 작업 fencing UPDATE(`where id=:id and status='RUNNING' and attempt_count=:n`, ACTIVE 면 SUCCEEDED·DELETED 면 CANCELLED) → 정확히 1행일 때만 AI 댓글 INSERT(`generated_by_job_id`, `GREATEST` 시각). 0행이면 아무것도 쓰지 않고 트랜잭션을 끝낸 뒤 **별도 READ COMMITTED 읽기 전용 트랜잭션**에서 락 없이 한 문장으로 작업 상태·attempt·결과 댓글 존재를 읽는다. 재조회는 진단·보고용이며 INSERT 나 상태 재변경을 하지 않는다. 판정: 같은 attempt 의 SUCCEEDED 이고 결과 댓글이 존재할 때만 멱등 성공. `FAILED(LEASE_EXPIRED)`(복구는 `attempt_count` 를 올리지 않고 닫는다), CANCELLED, 그 밖의 최종 상태, 더 큰 attempt 로 재점유된 경우, SUCCEEDED 인데 댓글이 없는 경우(불변식 위반, ERROR)는 성공으로 오인하지 않는다. `attempt_count` 만으로는 내 성공과 복구 종결을 구분할 수 없다. **불변식: 같은 attempt 번호로 RUNNING 에 재진입하지 않는다**(attempt 는 claim 에서만 올라가는 단조 증가). 이 문서의 §3.1.5 "종료 상태를 읽어 성공으로 취급"과 §3.1.4 #24 "오류가 아니라 무시"는 이 규칙으로 좁혀 읽는다(비교 문서 N3 의 "쓰려던 종료 상태와 같을 때만 성공"은 Reply 에는 맞지 않는다: 커밋 뒤 트리거가 삭제된 상태에서 재시도하면 의도(CANCELLED)와 관찰(SUCCEEDED)이 어긋나는 정상 경우가 있다). Skip·Transient·Permanent·검증 실패·UNEXPECTED 의 0행은 쓰기 없이 로그만 남긴다. 0행은 재시도 트리거가 아니며 완료 재시도(최대 2회·합계 10초)는 SQL 예외에만 적용한다.
- **호출 오류 분류**: timeout 은 Transient 로 처리한다(시도 한도 미만이면 backoff 재시도, 도달하면 `FAILED(TRANSIENT_ERROR)`). stub 의 명시적 Transient·Permanent 는 그대로 분류한다. 종료·취소 과정의 인터럽트는 UNEXPECTED 와 구분한다. 그 밖의 예기치 않은 호출 예외는 `FAILED(UNEXPECTED)`. 실제 HTTP 공급자의 네트워크 오류 분류는 공급자 연동 단계에서 따로 정한다.
- **호출 timeout 실행**: (a) 논리적 타임아웃 — 스케줄러 스레드가 `future.get(T)`(기본 30초, `System.nanoTime` 기준)로 기다리다 포기한다. 호출이 중단됐다는 뜻이 **아니다**. (b) 실제 중단 — `cancel(true)` 인터럽트이며 효과는 호출 코드에 달렸다(stub `delay` 는 인터럽트에 반응한다. 실제 HTTP 클라이언트는 자체 connect/read timeout 이 필요하며 4단계에서 정한다). (c) 늦은 결과 — 호출 스레드는 결과를 반환만 하고 DB 에 접근하지 않는다. 완료·실패 기록은 항상 스케줄러 스레드가 하므로 늦은 결과는 버려지고, DB fencing `(RUNNING, n)` 이 두 번째 방어선이다. **논리적 timeout 은 실제 호출 중단을 보장하지 않는다.**
- **스레드·대기열 제한**: 호출 executor 는 `ThreadPoolExecutor(K, K, SynchronousQueue, 데몬 스레드, AbortPolicy)`, 기본 K=2(설정 가능). `Semaphore(K)` 허가증을 `runOnce` 시작에서 먼저 잡고 못 잡으면 claim 을 시작하지 않는다(claim 이 슬롯을 소비하므로). 허가증은 실제 호출 스레드가 끝날 때 반납하며, claim 결과가 `Claimed` 가 아니거나 제출 실패·시작 전 취소 때는 스케줄러가 한 번만 반납한다(이중 반납 금지). 끝나지 않는 호출 스레드가 K 개 쌓이면 워커는 새 claim 을 하지 않고 ERROR 를 남긴다(복구는 재시작). 호출 없이 B1 정리만 하는 모드는 ③-a 에서 만들지 않는다. 종료 시에는 새 claim 을 막고 대기 중 호출을 `cancel(true)` 하며 DB 에는 쓰지 않는다(RUNNING 은 lease 복구가 처리).
- **시간 예산(보장값이 아니라 설계상 예산이며 시험 결과로 검증한다)**: claim 은 한 번에 1건. claim 커밋 후 컨텍스트 읽기 약 2초 + 호출 30초 + 완료·재조회 합계 10초 ≈ 42초 < lease 90초(단일 인스턴스 가정, 다중 인스턴스에서는 성립하지 않는다). 10초는 마감 시각으로 구현하고 `lock_timeout` 을 남은 시간 이하로 줄인다.
- **메타데이터**: `model_id`·`prompt_version`·`context_comment_ids` 는 SUCCEEDED 전이의 fencing UPDATE 에서 쓴다(생성에 실제로 쓴 문맥을 보존). stub 의 `model_id` 는 `stub-` 접두어 규약. 실패 작업의 `model_id` 는 null 로 남는다(허용). 실제 공급자 도입 시 실패 시도의 진단 메타데이터 보존은 따로 검토한다.
- **stub transient**: 전역 시나리오에 더해 시도 번호별 동작을 지원한다(예: 1회차 Transient → 2회차 Reply). 단순 설정 값으로만 구현하며 규칙 엔진·사용자 본문 마커는 만들지 않는다. 요청(`AiReplyRequest`)에는 시도 번호가 들어간다.
- `INVALID_OUTPUT` 명칭은 유지한다(개명하지 않음, CEO 2026-11-01).

### 4.2 실제 공급자(REAL) 연동 계약 초안 — **일부만 CEO 확정(PR B 범위 3항목), 나머지는 제안·미승인** (ADR 0012, 2026-11-18)
이 절은 설계 초안이다. **"CEO 정책 확정" 으로 표시한 항목(요청 문맥·입력 제한, 호출 전 종료, `context_comment_ids`)만 확정**이고 나머지(HTTP·timeout·분류 정책 초안 등)는 CEO 확정이 아니다. 기존 승인 설계(fencing·정산 R·lease·ADR 0008)는 바꾸지 않는다. 같은 작업이 문서에 "4단계"(`CLAUDE.md` 개발 순서)와 "6단계"(§0 D3·§1 표·§6, ADR 0010, `IMPLEMENTATION` §10 의 6번)로 적혀 있다. 둘은 **실제 공급자 연동**의 현재 명칭과 옛 표기이며 번호 관계는 ADR 0012 §1 이다.
- **요청 문맥·입력 제한(CEO 정책 확정 2026-11-18, PR B)**: `AiReplyRequest` 는 게시글(제목·본문), 직접 부모, 트리거, 주변 댓글을 담고 선택이 끝난 값이다(`AiRequestAssembler`, 순수 함수). 상한은 **코드 포인트**다: 전체 동적 입력 6,000, 트리거 1,000, 부모 1,000, 게시글 제목 200, 게시글 본문 1,500. 우선순위는 트리거 → 부모 → 게시글 제목·본문 → 주변 댓글이다. 필수 항목은 필요하면 코드 포인트 경계(서로게이트 쌍을 가르지 않음)에서 잘라 `truncated` 로 표시한다. 주변 댓글은 최신 것부터 **통째로** 포함하거나 제외하며(잘라 넣지 않음) 남은 예산에 맞지 않는 첫 댓글에서 멈춘다. 댓글은 트리거·부모를 포함해 **최대 10개**, id 로 중복을 없애고 프롬프트에는 시간순이다. 트리거·부모·게시글은 `readTarget` 한 문장(락 없음)으로 읽고 주변 댓글은 `readContext`(최근 ACTIVE 10개)로 읽는다. 두 읽기는 같은 읽기 전용 트랜잭션이지만 READ COMMITTED 라 같은 스냅샷이 아니다(두 읽기 사이의 삭제는 P1 최선 노력 범위이며 영향은 프롬프트 내용뿐이다). 댓글 본문은 DB 에서 1,000 코드 포인트 이하라 트리거·부모의 1,000 절단은 현재 데이터로는 도달하지 않는 방어이고, 게시글 제목·본문은 DB 길이 제약이 없어 절단이 도달 가능하다. 시간순은 `created_at, id` 정렬이라 같은 시각 댓글이 있으면 트리거가 맨 뒤가 아닐 수 있다(프롬프트 순서에만 영향). 공급자 토큰 상한은 별도 요구사항이며 폐기하지 않는다(환산은 평가에서 실측, `[미검증]`). 전송하지 않는 값: 모든 id, 표시 이름(ADR 0012 §7). 이 PR B 는 요청 조립까지이며 실제 공급자 호출·REAL 모드는 포함하지 않는다.
- **HTTP**: JDK `HttpClient`(CEO 방향 승인). `followRedirects(NEVER)`, 내부 재시도 없음, 슬롯 1개 = 요청 최대 1건. 시험으로 요청 수 1 을 고정한다. 요청 timeout 을 `callTimeoutMs`(기본 30000, 논리적 timeout)보다 작게 두고 부팅 때 관계를 검증한다(기본값 후보 25000, 미확정). JDK `HttpRequest.timeout` 이 응답 헤더 수신까지만 거는지 본문 수신까지 거는지는 `[미검증]`이므로 느린 본문 수신 시험을 PR C fake 서버 시험에 포함한다. `InterruptedException` 은 전파한다. 인터럽트가 요청을 중단하는지는 `[미검증]`.
- **중복 과금 위험**: 논리적 timeout 은 중단을 보장하지 않으므로 늦게 끝나는 요청은 과금될 수 있고 결과는 버려진다(§4.1). 재시도(Transient)와 lease 복구는 새 슬롯을 소비하므로(`AiJobClaimer`) 호출 수는 일일 한도(기본 30)를 넘지 않는다. 일일 한도는 금액 상한이 아니다. 외부 호출 exactly-once 는 보장하지 않는다.
- **분류 정책 초안**(공급자 문서 기준, **실호출로 확인하지 않음 `[미검증]`**. 공급자별 상세 매핑은 평가에서 실측한 항목만 확정한다)

| 관찰 | 결과 | 비고 |
|---|---|---|
| 연결 실패, 연결·읽기 timeout, I/O 오류 | Transient | 시도 한도 미만이면 backoff 재시도 |
| 429(속도 제한·`retry-after` 있음), 500, 504, 529 | Transient | `retry-after` 를 backoff 에 반영할지는 실측 뒤 판단(현재는 고정 `transient-backoff-seconds`) |
| 429 중 계정 spend cap(`retry-after` 없음), 우리 쪽 spend limit 400 | Permanent | 재시도가 실패를 되풀이함 |
| 401, 402, 403, 404, 413, 그 밖의 4xx | Permanent | 키·권한·결제·요청 문제 |
| 응답 중단 사유가 거절(refusal) 또는 출력 토큰 상한 도달(max_tokens) | Permanent | 정확한 응답 형태는 평가에서 실측 `[미검증]` |
| 2xx 인데 JSON 파싱·스키마 위반 | Permanent | 자동 재시도 안 함(`IMPLEMENTATION` §8.2) |
| `action=skip` | Skip | |
| `action=reply` | Reply → `AiOutputValidator` | 검증 실패는 기존 `FAILED(INVALID_OUTPUT)` |
- 세부 실패 사유(예: 공급자 timeout 과 일반 timeout 구분)는 DB `failure_code` 로 올리지 않고 기존 `TRANSIENT_ERROR`·`PERMANENT_ERROR` 를 쓰며 세부는 로그의 고정 코드·HTTP 상태·request-id 로만 남기는 안을 제안한다. 공개 매핑에 없는 코드는 §5 의 미승인 항목이다.
- **호출 전 종료(CEO 정책 확정 2026-11-18, PR B)**: 대상 읽기는 `readTarget`(트리거 상태·본문, 직접 부모, 게시글)이며 **`readContext` 목록에 트리거가 없다는 것은 삭제의 근거가 아니다**(조회가 `created_at <= 트리거 시각` 최신순 10개라 같은 시각에 id 가 더 큰 댓글이 10개 이상이면 ACTIVE 트리거도 빠질 수 있다. 트리거는 명시적으로 읽는다). 결과 분기:
  - 트리거가 DELETED: 외부 호출 없이 `RUNNING(n) → CANCELLED`(정산표 #30). 기존 `AiJobCompleter.finish`·fencing UPDATE 재사용, **예산 UPDATE 없음, claim 에서 소비된 슬롯은 환불하지 않는다**. 읽은 뒤 삭제되는 경쟁은 기존 P1 최선 노력(완료의 #17)이다.
  - 트리거 ACTIVE 인데 직접 부모가 없거나 ACTIVE 가 아니거나 게시글이 없음(현재 계약상 유효하지 않은 입력): 외부 호출 없이 `FAILED(UNEXPECTED)`(정산표 #31, 소비 슬롯 유지). 트리거 행 자체가 없는 경우도 같다(claim 이 방금 읽었으므로 불변식 위반).
  - 읽기 **예외**(일시 장애)는 위와 구분한다: 기존대로 RUNNING 유지, 허가증 반납, lease 복구(새 슬롯 소비 후 재시도).
  - 완료 UPDATE 가 실패하면 RUNNING 이 남고 기존 lease 복구 정책을 따른다(#14: 트리거 DELETED 면 소비 없이 CANCELLED).
  - 호출 스레드를 만들지 않으므로 허가증은 `runOnce` 의 finally 가 반납한다. 완료 결과가 `APPLIED_TERMINAL` 이 아니면(포기·0행) "호출 전 종료" 로 기록하지 않는다.
  - 도달 가능성(코드 확인): 직접 부모는 항상 허용 목록 AI 의 댓글이고 삭제 API 는 HUMAN 본인 댓글만 허용해 부모 삭제는 현재 API 로 도달할 수 없다. 게시글은 조회 API 만 있고 `comments→posts` FK 에 `ON DELETE` 가 없다. 이 분기는 방어용이며 부모·게시글 삭제를 정상 흐름으로 지원하는 신규 제품 기능은 만들지 않는다.
- **`context_comment_ids`(CEO 정책 확정 2026-11-18)**: 조회한 댓글 전체가 아니라 **프롬프트에 실제 포함된 댓글 id**(트리거·부모 포함, 중복 없음, 시간순)를 기록한다. 선택이 끝난 요청에서 파생한다(`AiReplyRequest.includedCommentIds()`). DB 컬럼·완료 SQL·fencing 은 바뀌지 않는다. 운영 코드에서 이 값을 읽는 곳은 찾지 못했다(쓰기 UPDATE 와 시험뿐, RT-52 운영 감사 쿼리는 미작성).

## 5. 응답 계약(ADR 0009, CEO 승인)
- 원칙: **응답은 DB 의 실제 상태와 일치해야 한다.**
- `POST /posts/{postId}/comments`: `{comment, aiReply}`. 트리거가 아니면 `aiReply=null`. 예산 부족이면 `{status:"NOT_SCHEDULED", reason:"BUDGET_LIMIT"}`(최초 201 에서만).
- **D6 멱등 재생 200**: 작업 행이 있으면 그 행의 현재 상태로 `aiReply` 를 만들고, 없으면 null. 재생 경로에서는 작업을 만들지 않는다(없으면 중복 작업 위험).
  - **한계(CEO 승인 시 명시)**: 최초 201 에서만 주는 `NOT_SCHEDULED/BUDGET_LIMIT` 안내는 작업 행이 없으므로 재생 200 에서 `aiReply=null` 이 되어 사라질 수 있다(응답 유실 후 재전송 시 클라이언트가 예산 초과 안내를 못 봄). ADR 0003(응답 스냅샷 비보관)과 일관된 선택이다.
  - 재생의 `aiReply.status` 는 작업의 현재 상태이므로 QUEUED 외에 RUNNING·SUCCEEDED·SKIPPED·CANCELLED·FAILED 도 나올 수 있다. IMPLEMENTATION §6.3 은 QUEUED 와 NOT_SCHEDULED 만 적고 있다. **CEO 결정(2026-10-31)**: 재생의 `aiReply.status` 는 작업 상태 6종(QUEUED, RUNNING, SUCCEEDED, SKIPPED, CANCELLED, FAILED) 전체를 허용하고 DB 현재 상태와 일치해야 하며 `reason` 은 FAILED 에서만 공개 코드, 나머지는 null. `mode=off` 의 신규 등록 응답은 `aiReply=null` 로 확정.
- `Comment.generation`: `null | "STUB"`. 진실은 DB `model_id`(`stub-…`)이고, 목록의 AI 댓글 `generated_by_job_id` 집합을 한 번에 조회해 채운다(`parentAuthors` 배치 패턴).
- `GET /ai-reply-jobs/{jobId}`, `GET /posts/{postId}/ai-reply-jobs?activeOnly=true`: 작업 응답에 완료 시 `resultComment` 를 포함한다(스레드가 20개를 넘어 AI 답글이 뒤쪽 페이지로 밀려도 화면에 올리기 위함). 소유자가 아닌 작업은 404 — **`error.code` 는 `JOB_NOT_FOUND`(CEO 승인 2026-10-31)이며 존재하지 않는 작업과 접근할 수 없는 작업은 동일한 404 응답**이다(존재 여부를 알리지 않음).
- **공개 실패 코드(A안, CEO 승인 2026-10-31)**: 내부 코드 `TRANSIENT_ERROR`·`PERMANENT_ERROR`·`ATTEMPTS_EXHAUSTED`·`LEASE_EXPIRED` 는 응답에서 `GENERATION_FAILED`, `BUDGET_LIMIT` 은 `BUDGET_LIMIT` 로 변환한다. 내부 재시도·lease 정보와 공급자 원문 오류는 공개 응답에 넣지 않는다. 재생 200 에서 FAILED 인 `aiReply.reason` 은 현재 상태의 공개 코드, FAILED 가 아니면 `null`. `INVALID_OUTPUT`·`UNEXPECTED`·`BUDGET_INCONSISTENT` 등 다른 내부 코드의 매핑은 미승인이다(`stage3-failure-codes-and-transitions-proposal.md` §1.1 의 제안). 실제 공급자 오류 코드는 DB `failure_code` 에 저장하지 않고 고정 내부 코드만 저장한다. `failure_code` 는 열거값 CHECK 없이 형식 CHECK(UPPER_SNAKE_CASE, 최대 40자)만 적용하고(운영 마이그레이션은 아직 없음), `max_attempts` 는 1 이상이 아니면 부팅을 거절한다. `attempt_count` 는 최초 실행을 포함하는 총 시도 횟수다.
- 프런트 폴링은 별도 PR(약 3초, 숨김 탭 중지, 최종 상태에서 중단).
- **PR ② 구현 결과(2026-10-31, 등록 트리거·응답 계약만. 워커·claim·정산·완료·작업 조회 API·stub 시나리오는 아직 없음)**:
  - 설정(`AiSettings`, 잘못되면 부팅 실패): `bantero.ai.mode`(off 기본|stub), `bantero.ai.worker.enabled`(false), `bantero.ai.daily-limit`(30, 1 이상), `bantero.ai.trigger-seed-keys`(`actor:nasa`). `mode≠off` 인데 `worker.enabled=false` 이면 부팅 거절. **이 검사는 설정 조합만 본다. `worker.enabled=true` 는 워커가 실제로 가동 중임을 보장하지 않는다**(PR ② 에는 워커가 없다). local 프로파일의 mode 는 PR ② 에서 `off`, PR ③ 에서 `stub`+`worker.enabled=true` 로 전환한다.
  - 등록 트랜잭션: 키 → 부모 `FOR SHARE` → 댓글 INSERT → 예산 upsert((a), 네이티브) → 작업 INSERT. 작업 시각과 UTC 예산 날짜는 같은 `Clock` 순간에서 계산한다. 예약 성공 뒤 작업 INSERT 가 실패하면 댓글·예약·멱등 키가 함께 롤백된다. 한도 도달 시 댓글만 저장하고 `NOT_SCHEDULED/BUDGET_LIMIT`. 멱등 재생은 작업·예약을 만들지 않고 `trigger_comment_id` 로 찾은 작업의 현재 상태만 반환한다. 댓글 `created_at`(DB 시계)과의 절대 순서를 전제로 하는 로직은 없다.
  - 트리거 판정: 부모 작성자의 `kind='AI'` 이고 `seed_key` 가 허용 목록에 있을 때. 부모 작성자는 `lockParent` 에 조인하지 않고 잠금 없이 따로 읽는다. 부모 `comments.author_id` 는 `FOR SHARE` 로 잠긴 동안 바뀌지 않는다. `actors.seed_key` 는 잠그지 않으며 앱 코드에 갱신 경로가 없지만 **DB 가 불변을 강제하지는 않는다**(수동 SQL 로는 바꿀 수 있다). 불변 강제(트리거 등)는 스키마 변경이라 하지 않았고 CEO 보고 사항이다.
  - `Comment.generation`: 서버 내부 모델 식별자 규약 — `ai_reply_jobs.model_id` 가 `stub-` 로 시작하면 `"STUB"`, 아니면 null(`ModelIds`). 새 DB 컬럼 없음. `comments.generated_by_job_id` 를 읽기 전용으로 매핑하고, 목록당 작업 id 배치 한 번으로 조회한다(생성 작업이 있는 댓글이 없으면 쿼리 없음). 실제 AI 댓글은 PR ③ 이전에 생기지 않으므로 값은 DB 직접 삽입 시험으로만 확인했다.
- **PR ③-a 구현 결과(2026-11-01, 로컬 구현·시험만. push·PR 전. 워커 핵심만: 작업 조회 API(③-b)·F4 1~3단계(③-c)는 없다. local 검증 범위이며 운영 사용을 승인하지 않았다)**:
  - 구성(`com.bantero.ai`): `AiWorkerSettings`(`bantero.ai.max-attempts` 2, `lease-seconds` 90, `call-timeout-ms` 30000, `call-threads` 2, `completion-budget-ms` 10000, `transient-backoff-seconds` 30, `worker.auto-poll`, `worker.poll-interval-ms`, `stub.scenario`(쉼표로 시도별), `stub.delay-ms`; 잘못되면 부팅 거절), `AiJobClaimer`(claim 트랜잭션), `AiJobCompleter`(완료·N3 진단), `AiReplyWorker`(비트랜잭션 러너, 허가증), `AiWorkerRepository`(네이티브 SQL), `StubAiReplyClient`, `AiWorkerConfig`(전용 스케줄러 스레드 1개 + 호출 executor).
  - claim: 만료된 RUNNING 먼저, 없으면 QUEUED(질의 분리, 각자의 부분 인덱스). 정산표 #4~#14 적용, 예산은 날짜 오름차순, 한 번의 `runOnce` 는 호출로 이어지는 claim 1건. B1 정리와 호출 전 취소는 호출 없이 끝나므로 같은 `runOnce` 안에서 다음 후보를 이어 본다(최대 50).
  - 완료 Reply: 트리거 `FOR SHARE` → fencing 작업 UPDATE → 정확히 1행일 때만 AI 댓글 INSERT. 0행이면 쓰지 않고 별도 READ COMMITTED 읽기 전용 트랜잭션으로 진단(§4.1). 제약 위반(23505 등)은 결함 신호로 재시도하지 않고 RUNNING 을 둔다.
  - 호출: `ThreadPoolExecutor(K,K,SynchronousQueue,데몬)`. 호출 스레드가 허가증을 반납한 직후 아직 큐를 폴링하기 전의 틈에 제출이 겹치면 거절되므로 **거절 처리기가 1초까지만 기다렸다가 거절한다**(승인된 AbortPolicy 의 구현 세부 보정; 같은 `RejectedExecutionException`). 거절되면 RUNNING 을 두고 lease 복구에 맡긴다.
  - 설정 변경: `spring.datasource.hikari.connection-timeout=5000`(풀 고갈 대기가 완료 시간 예산을 깨지 않게), local 프로파일 `bantero.ai.mode=stub`+`worker.enabled=true`(PR ② 조건). `DatabaseTest` 는 AI 와 무관한 기존 시험이 영향을 받지 않도록 기본 `mode=off`·`auto-poll=false` 를 둔다.
  - 시험(로컬, Testcontainers PostgreSQL 17.11): 신규 57개, 전체 486개 통과. 작성한 RT: 42(claim 경쟁·SKIP LOCKED 단일 실행), 43(정산표 #4~#14·#16~#23 일부), 44 최소판(완료↔트리거 삭제 경쟁 양방향 직렬화: `AiWorkerCompletionRaceTest`, `pg_stat_activity` 로 대기 확인), 45, 47, 50, 54, 55, 56, 57, 58, 59, 65, 67 일부(설정 부팅 검증). 병합 전 보완(CEO 2026-11-01)으로 허가증 소유권(시작 전 취소·시작 후 포기·예외·이중 반납 단위 시험, 제출 거절 `AiWorkerSubmitRejectionTest`, 컨텍스트 읽기 실패 `AiWorkerContextFailureTest`)과 기본 설정의 시간 예산 산술(호출 timeout 30초 + 완료 예산 10초 < lease 90초; **설정값 관계만 확인하며 실측한 시간 보장이 아니다**)을 추가했다. **미작성·미검증**: RT-44 전체(복수 인스턴스·다른 인터리빙), 48(락 순서 확률), 49(락 모드 탐침), 60~64, 66, 68, 90 등 PR ④ 범위와 F4 RT-85~99. 동시성 시험은 단일 실행이며 교착 부재는 증명하지 않았다.
  - 변이 검증(로컬): 19건 모두 시험이 잡았다 — SKIP LOCKED, 두 fencing 조건, B1 정리 경계, 취소 시 예약 해제, 복구의 취소 우선, GREATEST, 진단의 복구 종결 오인, 0행 INSERT, 예산 한도 WHERE, 리셋, Transient MAX, 호출 스레드의 허가증 반납, 예산 날짜, timeout 분류, 만료 한도, **완료의 트리거 `FOR SHARE` 제거(처음에는 못 잡았고 완료↔삭제 경쟁 시험 추가 뒤 양방향 모두 검출)**, 시작 전 취소 시 허가증 반납 제거, 제출 거절 시 러너의 허가증 반납 제거. 락 모드 탐침(RT-49)은 여전히 없다.
  - 호출 없이 슬롯이 소비되는 경로(local 검증 범위에서 허용, CEO 2026-11-01): claim 커밋 뒤 컨텍스트 읽기가 실패하거나 호출 스레드 제출이 거절되면 모델 호출 없이 RUNNING 이 남고, claim 에서 이미 소비된 슬롯은 환불되지 않는다(정산 R 의 보수적 비용). lease 가 만료되면 복구가 시도 번호를 올리고 새 슬롯을 한 칸 더 소비해 다시 시도하므로 한 작업이 호출 없이 슬롯을 1칸 잃을 수 있다. 시험으로 확인했다(`AiWorkerSubmitRejectionTest`, `AiWorkerContextFailureTest`). 시도 한도에 이르면 `FAILED(LEASE_EXPIRED)` 다.
  - 알려진 한계: 논리적 timeout 은 호출 중단을 보장하지 않는다(끝나지 않는 호출 스레드 K 개면 워커가 새 claim 을 멈춘다; 정리 전용 모드 없음). 컨텍스트 읽기 실패·호출 제출 거절은 RUNNING 을 두고 lease 복구로 처리한다. claim 이 반복 예외로 실패하면 같은 행이 계속 고려될 수 있다(F4, ③-c). 완료 시간 10초와 42초 합계는 시험으로 검증하지 않은 설계상 예산이다.
- **PR ③-b 구현 결과(2026-11-02, 로컬 구현·시험만. push·PR 전. 작업 조회 API만: 워커·F4·프런트 폴링·운영 스키마는 바꾸지 않았다)**:
  - 소유자는 트리거 댓글 작성자(`comments.author_id`)이며 별도 컬럼은 없다. 단건·목록 모두 소유권(과 게시글) 조건이 SQL 에 들어간다. 결과 댓글 id 는 `comments.generated_by_job_id` 조인으로 작업과 같은 문장에서 읽는다.
  - `GET /ai-reply-jobs/{jobId}`: 응답 필드는 `id`·`triggerCommentId`·`status`·`resultComment`·`failureCode` 다섯 개뿐이다. 없는 작업·남의 작업·**현재 사용자 없음**은 모두 같은 404 `JOB_NOT_FOUND`. 경로 UUID 형식 오류는 기존 핸들러의 400 `VALIDATION_ERROR`.
  - `GET /posts/{postId}/ai-reply-jobs`: `{"items":[...]}`, QUEUED·RUNNING 만, `created_at DESC, id DESC`, 최대 50개. 게시글이 없으면 404 `POST_NOT_FOUND`, **현재 사용자 없음은 200 + 빈 items**. `activeOnly` 는 생략하거나 정확히 한 번 `true` 일 때만 허용하고 `false`·빈 값·잘못된 값·중복은 400 `VALIDATION_ERROR`. 전체 이력 조회는 제공하지 않는다.
  - `resultComment` 는 SUCCEEDED 일 때만 실제 생성된 댓글(`CommentViews` 공통 매핑)이다. SUCCEEDED 인데 결과 댓글이 없으면 정상 응답으로 숨기지 않고 ERROR 로그(jobId·status 만) 후 500 으로 처리한다(완료가 작업 UPDATE 와 AI 댓글 INSERT 를 한 트랜잭션에서 하므로 정상 경로에서는 발생하지 않는 정합성 결함 신호). 단건 조회는 작업과 결과 댓글 id 를 한 문장으로 읽지만 댓글 본문은 이어서 읽으므로 전체가 한 스냅샷은 아니다(읽기 전용 트랜잭션, READ COMMITTED).
  - `failureCode` 는 `AiReplyView.of(...)` 를 거쳐 등록 응답·멱등 재생과 같은 `publicFailureCode` 매핑을 쓴다(FAILED 에서만, 나머지는 null).
  - **한계·재검토**: ① 진행 중 작업이 50개를 넘으면 오래된 작업은 목록에 나오지 않는다(단건으로는 조회 가능). 일일 한도 기본값 30 < 50 이라 기본 설정에서는 한 사용자의 진행 중 작업이 50개를 넘지 않지만, `bantero.ai.daily-limit` 을 50 초과로 올리거나 이전 날짜의 미종결 작업이 쌓이면 새로고침 복구가 일부 작업을 놓칠 수 있다. 프런트 폴링 PR 에서 이 상한과 복구 계약(IMPLEMENTATION §6.5)을 다시 확인한다. ② 실제 인증이 생기면 사용자 없음 응답(단건 404·목록 빈 배열)을 401 로 바꿀지 재검토한다. [개정 B0-β, CEO 결정 2026-11-23 · 미구현] 재검토 결과: B0-β 에서 401 은 서비스가 아니라 전체 로그인 벽(`stage2-api-db.md` §7 "B0-β 접근 계약")이 담당한다. B0-β 구현 시 서비스의 viewer 는 필수 값이 되고, 승인 사용자 본인 작업만 조회하며 남의 작업·없는 작업은 404 `JOB_NOT_FOUND` 를 유지한다. 이 B0-β 인증·접근 개정은 B0-α(`stage2-api-db.md` §7 "B0-α 비공개 배포 조건")에 적용되지 않으며 B0-α 는 이 개정 이전의 현행 동작(위 ②에서 재검토 대상으로 적은 사용자 없음 응답: 단건 404·목록 빈 배열)을 유지한다. 이 계약의 나머지 규칙은 B0-α 에도 그대로 적용된다. **[개정 B0-β r2, CEO 결정 2026-12-01 · 미구현]** 결론(익명 401, 본인 작업만, 남의 작업·없는 작업 404 `JOB_NOT_FOUND`)은 유지한다. "전체 로그인 벽"은 `stage2-api-db.md` §7 "B0-β 접근 계약 개정(2026-12-01)"의 공개 목록 밖 인증 요구로, "승인 사용자"는 정지되지 않은 인증 사용자로 읽는다(ADR 0014).
  - 시험(로컬, Testcontainers PostgreSQL 17.11): `AiJobApiTest` 13개 + `AiJobAnonymousTest` 1개 추가, 전체 500개 통과. RT-69·70·72·84(공개 매핑 부분)와 소유권·목록·결과 댓글·읽기 전용·전체 흐름을 포함한다. 변이 11건(단건·목록 소유권 조건, 목록 상태 필터, 정렬, limit, 내부 코드 직출, SUCCEEDED 결과 누락 무시, activeOnly 검증 제거, `false` 허용, 게시글 존재 검사, 결과 댓글 항상 null)을 모두 시험이 잡았다. 읽기 전용 위반 변이는 하지 않았다(읽기 전용 시험은 호출 전후 DB 상태 비교로만 확인).
- **D8 stub 시나리오(CEO 승인)**: 설정 `bantero.ai.stub.scenario=reply|skip|transient|permanent|delay`, `delay-ms`. 사용자 본문 마커는 쓰지 않는다(사용자 입력이 서버 동작을 바꾸므로). stub 도 슬롯을 소비해야 D3(전체 회계)와 맞는다. 한계(`[결정 필요]`): `transient` 는 전역 설정이라 "재시도 성공" 경로를 시험할 수 없다(시도 번호별 동작으로 확장할지). `delay` 는 단일 스레드 워커를 블로킹하고 `delay-ms` 가 호출 timeout 30초를 넘으면 timeout 으로 끊어야 하므로 호출을 별도 스레드에서 실행해야 한다. lease 만료·fencing 은 `delay` 로 90초를 기다릴 수 없으므로 `Clock` 조작과 claim·complete 빈 직접 호출로 시험한다(D8 만으로는 시험할 수 없다).
- **D9 일일 한도(CEO 승인)**: 기본 30회, 설정 가능. 한도 0 이하 설정은 부팅 시 거절한다(제안).

## 6. 보안·운영
- 로그 허용 항목: jobId, 상태, failureCode, attempt. 본문·프롬프트 금지. 컨텍스트·요청 record 의 `toString` 을 막는다. 스케줄러 최상단에서 예외를 잡아 클래스명과 jobId 만 남긴다.
- 실제 프롬프트 템플릿과 인젝션 방어 지시문은 6단계(= 실제 공급자 연동, 현재 명칭 4단계, 설계 초안은 §4.2·ADR 0012). stub 은 프롬프트를 쓰지 않는다.
- 컨텍스트 빌더는 삭제된 댓글 본문 제외, 최대 10개, 문자 상한이며 stub 에서도 시험한다.

## 7. 시험·변이 확인
- 회귀 시험 목록은 [`stage3-regression-test-plan.md`](stage3-regression-test-plan.md)(상태는 그 문서의 각 행이 기준이다. 2026-11-02 기준 RT-38~45·47·50·51·53~59·65·67·69·70·72 가 일부 이상 작성됐고 미작성 범위는 §5 의 ③-a·③-b 구현 결과에 있다).
- 선행: RT-23(병합됨). 이후 PR 에서 작성: 트리거 삭제↔완료 양방향 직렬화, claim 경쟁(정확히 한 번), lease 만료 재점유와 fencing, 같은 키 동시 재전송 시 작업 하나(RT-20 확장), 동시 40건·한도 30, 호출 전 취소 시 예약 해제, 같은 결과 두 번 저장해도 AI 댓글 하나.
- 변이 확인 대상: 완료의 `FOR SHARE`, fencing 조건, `SKIP LOCKED`, 예산 조건부 upsert, 한도 경계, 취소 시 해제, 예약 날짜 바인딩, AI INSERT 의 `GREATEST`, `unique(generated_by_job_id)`.
- 기존 350개 시험은 워커 비활성 기본값으로 영향이 없어야 한다(단 §2.1 의 마이그레이션이 의도적으로 갱신하는 시험 제외).

## 8. 미검증·이월
ADR 0005 전문 대조, `LocalSeeder` 의 기존 actor 재만남 동작, 프런트 응답 파서의 미지 필드 허용 여부(코드상 필요한 키만 읽어 무시하지만 시험은 구현 PR 에서), Spring Boot 4.1.2 `@Scheduled` 기본 스레드 수와 `Clock` 빈 구조, ~~새 유니크 인덱스의 락 모드 영향~~(§2.1 에서 확인됨), 스레드 20개 초과 시 AI 답글 위치(프런트 PR), §3.1 의 모든 PostgreSQL 동작(예산 upsert 의 후발자 재평가, FK 검사 생략 조건, ON CONFLICT 경로의 행 락 모드), 호출을 별도 스레드에서 실행하는 구현 비용과 단일 스레드 가정의 충돌. 비로컬 AI actor 보장, 토큰 회계는 이월.

## 9. CEO 결정 대기 (CTO 검토에서 나옴)
**갱신(2026-11-18)**: 아래 목록의 1번(정산 R), 3번(R3.5 `FAILED(BUDGET_LIMIT)`), 8번(일일 정산은 감사·보고만), 6번 중 #14(P1 최선 노력)와 `lease_until` fencing 제외는 §0.3 에서 확정됐다. 2번(`limit_calls` 스냅샷)은 2026-10-31 채택에 이어 유지가 재확인됐다. 4·5·7·9번은 이번 결정에 포함되지 않았고 이 갱신으로 승인하지 않는다(4번과 5번의 일부는 §0.2·§5 의 기존 결정을 따른다). 10번(ADR 최종 승인)은 2026-11-18 최종 승인으로 결정됐다(§0.4).
**갱신(2026-10-31)**: 아래 목록 중 2번(`limit_calls`: 채택), 5번(`mode=off` 응답 null 확정, 워커 꺼짐 조합 부팅 거절), 10번(최종 승인 시점: 보류, 조건은 PR ③④ 시험)은 §0.2 에서 결정됐다. 나머지는 이전 상태 그대로이며 일괄 승인된 것이 없다. 원문은 결정 전 기록이다.
E1·E2 결과와 CTO 비교표를 근거로 한 재제안은 `stage3-settlement-fencing-comparison.md` §6 에 있다. 일괄 승인하지 않으며 항목별로 결정한다. 아래 목록은 N1~N4 정정안 승인과 QUEUED 정리 규칙·방어층 CHECK 결정도 포함한다.
1. 정산 방식 R(권고) 대 S(§3.1.1). 2. `limit_calls` 스냅샷으로 한도를 DB CHECK 화할지, 설정 변경의 당일 적용을 우선할지(§3.1.2). 3. 한도 도달 시 rebase·재시도·복구를 FAILED(BUDGET_LIMIT)로 닫을지(§3.1.6 R3.5). 4. FAILED 코드 목록(`BUDGET_LIMIT`, `LEASE_EXPIRED`, `INVALID_OUTPUT`, `UNEXPECTED`, `BUDGET_INCONSISTENT`, transient·permanent 코드 이름). 5. `mode=off` 응답을 `aiReply=null` 로 확정할지, `mode≠off` 인데 워커가 꺼진 조합의 부팅 처리(§2, §5). 6. 복구 대 취소 우선순위(#14)와 lease 를 fencing 조건에서 제외하는 선택(§3.1.4·§3.1.5). 7. 폴링 인덱스 구성과 unique 컬럼 순서(§2). 8. 일일 정산은 감사 보고만(권고). 9. stub `transient` 를 시도별 동작으로 확장할지(§5). 10. ADR 0008 최종 승인은 위 1~3번과 §3.1.5 의 fencing 범위 확대·정정이 반영된 뒤로 미룬다(권고).
