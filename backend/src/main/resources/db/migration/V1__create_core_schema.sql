-- 2단계 코어 스키마: actors, posts, comments, idempotency_requests
-- 계약: docs/contracts/stage2-api-db.md §5. 제약 이름은 테스트가 단언하므로 바꾸지 않는다.
-- AI 작업·예산 테이블, comments.generated_by_job_id, like_count 는 3단계 이후이며 여기에 두지 않는다.

create table actors (
    id           uuid         not null default gen_random_uuid(),
    kind         varchar      not null,
    display_name text         not null,
    avatar_url   text,
    seed_key     varchar,
    constraint pk_actors primary key (id),
    constraint ck_actors_kind check (kind in ('HUMAN', 'AI')),
    constraint uq_actors_seed_key unique (seed_key)
);

create table posts (
    id             uuid        not null default gen_random_uuid(),
    author_id      uuid        not null,
    title          text        not null,
    category       text        not null,
    body           text        not null,
    source_label   text,
    source_summary text,
    is_sample      boolean     not null default false,
    -- 시각은 삽입 경로가 항상 명시한다(기본값 없음).
    created_at     timestamptz not null,
    seed_key       varchar,
    constraint pk_posts primary key (id),
    constraint fk_posts_author foreign key (author_id) references actors (id),
    constraint uq_posts_seed_key unique (seed_key)
);

create table comments (
    id                  uuid        not null default gen_random_uuid(),
    post_id             uuid        not null,
    author_id           uuid        not null,
    root_comment_id     uuid,
    reply_to_comment_id uuid,
    body                text,
    status              varchar     not null,
    -- 답글의 시각은 부모보다 엄격히 커야 한다(ADR 0005). DB 가 막지 못하므로 기본값을 두지 않고 삽입 경로가 명시한다.
    created_at          timestamptz not null,
    deleted_at          timestamptz,
    seed_key            varchar,
    -- 원댓글은 자기 id, 답글은 root_comment_id. 복합 FK 가 "같은 게시글·같은 스레드의 부모, 실제 원댓글인 루트"를 강제한다(RT-07).
    -- 엔티티는 이 컬럼을 매핑하지 않는다(생성 컬럼은 INSERT 에 값을 줄 수 없다).
    thread_root         uuid generated always as (coalesce(root_comment_id, id)) stored,
    constraint pk_comments primary key (id),
    constraint uq_comments_post_id_id unique (post_id, id),
    constraint uq_comments_thread unique (post_id, thread_root, id),
    constraint uq_comments_seed_key unique (seed_key),
    constraint fk_comments_post foreign key (post_id) references posts (id),
    constraint fk_comments_author foreign key (author_id) references actors (id),
    constraint fk_comments_thread foreign key (post_id, root_comment_id, reply_to_comment_id)
        references comments (post_id, thread_root, id),
    constraint ck_comments_root_reply_both_or_neither check ((root_comment_id is null) = (reply_to_comment_id is null)),
    constraint ck_comments_reply_not_self check (reply_to_comment_id <> id),
    constraint ck_comments_root_not_self check (root_comment_id <> id),
    constraint ck_comments_status check (status in ('ACTIVE', 'DELETED')),
    constraint ck_comments_state check (
        (status = 'ACTIVE' and body is not null and deleted_at is null)
        or (status = 'DELETED' and body is null and deleted_at is not null)
    ),
    constraint ck_comments_body_length check (body is null or char_length(body) between 1 and 1000)
);

-- 원댓글 목록 키셋 (post_id 고정, created_at/id 순)
create index ix_comments_roots on comments (post_id, created_at, id) where root_comment_id is null;
-- 스레드 답글 목록 키셋
create index ix_comments_replies on comments (root_comment_id, created_at, id);

create table idempotency_requests (
    actor_id     uuid        not null,
    key          uuid        not null,
    request_hash bytea       not null,
    comment_id   uuid        not null,
    created_at   timestamptz not null default clock_timestamp(),
    constraint pk_idempotency_requests primary key (actor_id, key),
    -- 요청 하나는 댓글 하나를 만든다. 한 댓글이 여러 요청에 연결되면 재생 응답이 모호해진다(ADR 0003).
    constraint uq_idempotency_requests_comment unique (comment_id),
    -- 해시는 SHA-256 이다(ADR 0003).
    constraint ck_idempotency_requests_hash_length check (octet_length(request_hash) = 32),
    constraint fk_idempotency_requests_actor foreign key (actor_id) references actors (id),
    -- 요청 행을 먼저, 댓글을 나중에 같은 트랜잭션에서 삽입할 수 있도록 커밋 시점에 검사한다.
    constraint fk_idempotency_requests_comment foreign key (comment_id) references comments (id)
        deferrable initially deferred
);
