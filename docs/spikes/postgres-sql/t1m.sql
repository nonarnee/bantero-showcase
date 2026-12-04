-- SPIKE ONLY — 실험용 SQL 이며 프로덕션 마이그레이션이 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
\echo '== T1m 대안: 생성 컬럼 thread_root + unique(post_id,thread_root,id) + FK(post_id,root_comment_id,reply_to_comment_id)'
drop table if exists c2 cascade;
create table c2(
  id uuid primary key, post_id uuid not null,
  root_comment_id uuid, reply_to_comment_id uuid,
  thread_root uuid generated always as (coalesce(root_comment_id, id)) stored,
  constraint ck_both2 check ((root_comment_id is null) = (reply_to_comment_id is null)),
  constraint uq_thread unique (post_id, thread_root, id),
  constraint fk_thread foreign key (post_id, root_comment_id, reply_to_comment_id) references c2(post_id, thread_root, id)
);
insert into c2(id,post_id) values ('30000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-0000000000b1'); -- root R
insert into c2(id,post_id,root_comment_id,reply_to_comment_id) values ('30000000-0000-0000-0000-000000000002','00000000-0000-0000-0000-0000000000b1','30000000-0000-0000-0000-000000000001','30000000-0000-0000-0000-000000000001'); -- reply to root
insert into c2(id,post_id,root_comment_id,reply_to_comment_id) values ('30000000-0000-0000-0000-000000000003','00000000-0000-0000-0000-0000000000b1','30000000-0000-0000-0000-000000000001','30000000-0000-0000-0000-000000000002'); -- reply to reply, same root
select 'T1m 정상 3건 삽입 ok' r, count(*) from c2;
\echo '-- 답글을 root로 지정 (root=reply2, reply_to=reply2) : 거절되어야 함'
insert into c2(id,post_id,root_comment_id,reply_to_comment_id) values ('30000000-0000-0000-0000-000000000004','00000000-0000-0000-0000-0000000000b1','30000000-0000-0000-0000-000000000002','30000000-0000-0000-0000-000000000002');
\echo '-- root는 R인데 부모가 다른 스레드의 댓글: 거절되어야 함'
insert into c2(id,post_id) values ('30000000-0000-0000-0000-000000000010','00000000-0000-0000-0000-0000000000b1');
insert into c2(id,post_id,root_comment_id,reply_to_comment_id) values ('30000000-0000-0000-0000-000000000011','00000000-0000-0000-0000-0000000000b1','30000000-0000-0000-0000-000000000001','30000000-0000-0000-0000-000000000010');
select 'T1m 거절 후 행 수(기대 4: R,r2,r3,다른root)' r, count(*) from c2;
