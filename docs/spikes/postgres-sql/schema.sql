-- SPIKE ONLY — 실험용 SQL 이며 프로덕션 마이그레이션이 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
drop table if exists idempotency_requests, comments, posts, actors cascade;
create table actors(id uuid primary key default gen_random_uuid(), kind varchar not null check (kind in ('HUMAN','AI')), display_name text not null, avatar_url text, seed_key varchar unique);
create table posts(id uuid primary key default gen_random_uuid(), author_id uuid not null references actors(id), title text not null, category text not null, body text not null, source_label text, source_summary text, is_sample boolean not null default false, created_at timestamptz not null default clock_timestamp(), seed_key varchar unique);
create table comments(
  id uuid primary key default gen_random_uuid(),
  post_id uuid not null references posts(id),
  author_id uuid not null references actors(id),
  root_comment_id uuid, reply_to_comment_id uuid,
  body text, status varchar not null default 'ACTIVE',
  created_at timestamptz not null default clock_timestamp(),
  deleted_at timestamptz, seed_key varchar unique,
  constraint uq_post_id unique (post_id, id),
  constraint fk_reply foreign key (post_id, reply_to_comment_id) references comments(post_id, id),
  constraint fk_root foreign key (post_id, root_comment_id) references comments(post_id, id),
  constraint ck_both check ((root_comment_id is null) = (reply_to_comment_id is null)),
  constraint ck_self_reply check (reply_to_comment_id <> id),
  constraint ck_self_root check (root_comment_id <> id),
  constraint ck_status check (status in ('ACTIVE','DELETED')),
  constraint ck_state check ((status='ACTIVE' and body is not null and deleted_at is null) or (status='DELETED' and body is null and deleted_at is not null)),
  constraint ck_len check (body is null or char_length(body) between 1 and 1000)
);
create table idempotency_requests(actor_id uuid not null references actors(id), key uuid not null, request_hash bytea not null, comment_id uuid not null, created_at timestamptz not null default clock_timestamp(), primary key (actor_id,key), constraint fk_idem_comment foreign key (comment_id) references comments(id) deferrable initially deferred);
insert into actors(id,kind,display_name) values ('00000000-0000-0000-0000-0000000000a1','HUMAN','주말감자'),('00000000-0000-0000-0000-0000000000a2','AI','나사');
insert into posts(id,author_id,title,category,body) values ('00000000-0000-0000-0000-0000000000b1','00000000-0000-0000-0000-0000000000a1','t','c','b'),('00000000-0000-0000-0000-0000000000b2','00000000-0000-0000-0000-0000000000a1','t2','c','b');
