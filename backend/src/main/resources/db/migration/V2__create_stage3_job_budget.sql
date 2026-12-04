-- 3단계 AI 작업 큐·일일 예산 스키마(PR ①). 스키마만 만들고 워커·정산·등록 트리거 코드는 없다.
-- 근거: docs/contracts/stage3-api-db.md §0.2·§2·§3.1.2, CEO 승인 D4(2026-10-30)와 3단계 결정 5건(2026-10-31). V1 을 바꾸지 않고 덧붙인다.

create table ai_reply_jobs (
    id                   uuid         not null,
    agent_id             uuid         not null,
    trigger_comment_id   uuid         not null,
    status               varchar(16)  not null,
    attempt_count        integer      not null default 0,
    lease_until          timestamptz,
    next_attempt_at      timestamptz  not null,
    failure_code         varchar(40),
    model_id             varchar(80),
    prompt_version       varchar(40),
    context_comment_ids  uuid[],
    reserved_budget_date date,
    -- F4(CEO 승인 2026-10-31): 작업별 claim 예외 횟수. claim 성공 시 0 으로 리셋한다. 상한(3)은 DDL 에 넣지 않는다(설정값과 불일치 위험).
    claim_failure_count  integer      not null default 0,
    created_at           timestamptz  not null,
    updated_at           timestamptz  not null,
    constraint pk_ai_reply_jobs primary key (id),
    constraint fk_ai_reply_jobs_agent foreign key (agent_id) references actors (id),
    constraint fk_ai_reply_jobs_trigger foreign key (trigger_comment_id) references comments (id),
    -- D6 의 trigger_comment_id 단독 조회가 이 unique 인덱스를 쓰도록 trigger_comment_id 를 선행시킨다(CEO 승인 2026-10-31).
    constraint uq_ai_reply_jobs_trigger_agent unique (trigger_comment_id, agent_id),
    constraint ck_ai_reply_jobs_status check (status in ('QUEUED', 'RUNNING', 'SUCCEEDED', 'SKIPPED', 'CANCELLED', 'FAILED')),
    constraint ck_ai_reply_jobs_attempt check (attempt_count >= 0),
    -- §3.1.2 후보 3종
    constraint ck_ai_reply_jobs_reservation check ((status = 'QUEUED' and attempt_count = 0) = (reserved_budget_date is not null)),
    constraint ck_ai_reply_jobs_lease check ((status = 'RUNNING') = (lease_until is not null)),
    constraint ck_ai_reply_jobs_failure check ((status = 'FAILED') = (failure_code is not null)),
    -- F4(CEO 승인): 실패 코드는 열거 CHECK 없이 형식 CHECK 만 둔다(UPPER_SNAKE_CASE, 최대 40자).
    constraint ck_ai_reply_jobs_failure_code_format check (failure_code is null or (failure_code ~ '^[A-Z][A-Z0-9_]*$' and char_length(failure_code) <= 40)),
    constraint ck_ai_reply_jobs_claim_failures check (claim_failure_count >= 0),
    -- CEO 채택(2026-10-31): CLAIM_FAILED 로 종결된 작업은 실패 횟수가 1 이상이다. 종결 후 값은 유지한다.
    constraint ck_ai_reply_jobs_claim_failed_count check (failure_code is distinct from 'CLAIM_FAILED' or claim_failure_count >= 1)
);

-- claim 용 부분 인덱스 두 개(visible_at 은 도입하지 않음, CEO 2026-10-31). QUEUED 와 RUNNING 만료 조회를 분리해 각각 덮는다.
create index ix_ai_reply_jobs_claim_queued on ai_reply_jobs (next_attempt_at) where status = 'QUEUED';
create index ix_ai_reply_jobs_claim_running on ai_reply_jobs (lease_until) where status = 'RUNNING';

create table ai_daily_budgets (
    budget_date_utc date    not null,
    reserved_calls  integer not null default 0,
    consumed_calls  integer not null default 0,
    -- 예산 행이 처음 만들어질 때의 설정값을 복사해 같은 UTC 날짜 동안 고정한다(CEO 2026-10-31). 행 생성 전에 바뀐 설정은 최초 생성 때 반영될 수 있다.
    limit_calls     integer not null,
    constraint pk_ai_daily_budgets primary key (budget_date_utc),
    constraint ck_ai_daily_budgets_nonnegative check (reserved_calls >= 0 and consumed_calls >= 0),
    constraint ck_ai_daily_budgets_limit check (limit_calls > 0 and reserved_calls + consumed_calls <= limit_calls)
);

-- D4: 결과 댓글 연결. result_comment_id 는 두지 않는다. 삭제 UPDATE 가 바꾸는 컬럼(status, body, deleted_at)과 무관하다.
alter table comments add column generated_by_job_id uuid;
alter table comments add constraint uq_comments_generated_by_job unique (generated_by_job_id);
alter table comments add constraint fk_comments_generated_by_job foreign key (generated_by_job_id) references ai_reply_jobs (id);
