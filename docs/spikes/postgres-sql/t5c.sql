-- SPIKE ONLY — 실험용 SQL 이며 프로덕션 마이그레이션이 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
\set A '00000000-0000-0000-0000-0000000000a1'
\set P1 '00000000-0000-0000-0000-0000000000b1'
delete from idempotency_requests; delete from comments where id::text like 'e%';
\echo '== T5c DEFERRABLE FK: 같은 트랜잭션에서 요청 행을 먼저, 댓글을 나중에 삽입 후 커밋'
begin;
insert into idempotency_requests(actor_id,key,request_hash,comment_id) values (:'A','e0000000-0000-0000-0000-0000000000a1','\x01','e0000000-0000-0000-0000-0000000000c1');
insert into comments(id,post_id,author_id,body) values ('e0000000-0000-0000-0000-0000000000c1',:'P1',:'A','later');
commit;
select 'T5c commit ok' r, count(*) from idempotency_requests;
\echo '== T5d 댓글을 만들지 않고 커밋하면 (FK 지연 검사가 커밋에서 실패하는가)'
begin;
insert into idempotency_requests(actor_id,key,request_hash,comment_id) values (:'A','e0000000-0000-0000-0000-0000000000a2','\x01','e0000000-0000-0000-0000-0000000000c9');
commit;
select 'T5d 요청 행 수(기대 1: a2 미생성)' r, count(*) from idempotency_requests;
