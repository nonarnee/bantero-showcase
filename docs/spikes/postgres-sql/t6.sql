-- SPIKE ONLY — 실험용 SQL 이며 프로덕션 마이그레이션이 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
\set A '00000000-0000-0000-0000-0000000000a1'
\set P1 '00000000-0000-0000-0000-0000000000b1'
delete from idempotency_requests; delete from comments where seed_key like 'perf-%' or id::text like 'f%';
create index if not exists ix_roots on comments (post_id, created_at, id) where root_comment_id is null;
create index if not exists ix_replies on comments (root_comment_id, created_at, id);
\echo '== T6 준비: 원댓글 20000개 + 원댓글 1개에 답글 5000개'
insert into comments(post_id,author_id,body,created_at,seed_key)
select :'P1',:'A','r'||g, timestamptz '2026-02-01 00:00:00+00' + g * interval '1 second', 'perf-r'||g from generate_series(1,20000) g;
insert into comments(id,post_id,author_id,body,created_at,seed_key) values ('f0000000-0000-0000-0000-000000000001',:'P1',:'A','bigroot','2026-03-01 00:00:00+00','perf-bigroot');
insert into comments(post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at,seed_key)
select :'P1',:'A','f0000000-0000-0000-0000-000000000001','f0000000-0000-0000-0000-000000000001','x'||g, timestamptz '2026-03-02 00:00:00+00' + g * interval '1 second','perf-x'||g from generate_series(1,5000) g;
analyze comments;
\echo '== T6a 원댓글 목록 키셋 (행 값 비교 + 부분 인덱스) EXPLAIN'
explain (analyze, costs off, timing off, summary off)
select id from comments where post_id=:'P1' and root_comment_id is null and (created_at,id) > ('2026-02-01 03:00:00+00'::timestamptz,'00000000-0000-0000-0000-000000000000'::uuid) order by created_at,id limit 20;
\echo '== T6b 답글 목록 키셋 EXPLAIN'
explain (analyze, costs off, timing off, summary off)
select id from comments where root_comment_id='f0000000-0000-0000-0000-000000000001' and (created_at,id) > ('2026-03-02 00:30:00+00'::timestamptz,'00000000-0000-0000-0000-000000000000'::uuid) order by created_at,id limit 20;
\echo '== T6c 필터(원댓글 작성자 종류) 포함 EXPLAIN'
explain (analyze, costs off, timing off, summary off)
select c.id from comments c join actors a on a.id=c.author_id where c.post_id=:'P1' and c.root_comment_id is null and a.kind='AI' and (c.created_at,c.id) > ('2026-02-01 03:00:00+00'::timestamptz,'00000000-0000-0000-0000-000000000000'::uuid) order by c.created_at,c.id limit 20;
\echo '== T6d 커서를 밀리초로 인코딩하면: 같은 밀리초의 서로 다른 마이크로초 행'
insert into comments(id,post_id,author_id,body,created_at) values
 ('f0000000-0000-0000-0000-0000000000a1',:'P1',:'A','us-1','2030-01-01 00:00:00.123401+00'),
 ('f0000000-0000-0000-0000-0000000000a2',:'P1',:'A','us-2','2030-01-01 00:00:00.123402+00');
\echo '-- 1페이지: us-1까지 읽고, 커서를 (a) 마이크로초 (b) 밀리초 절단으로 인코딩해 2페이지 조회'
select '(a) µs 커서 -> ' || coalesce(string_agg(body,','),'(none)') from comments where post_id=:'P1' and id::text like 'f0000000-0000-0000-0000-0000000000a%' and (created_at,id) > ('2030-01-01 00:00:00.123401+00'::timestamptz,'f0000000-0000-0000-0000-0000000000a1'::uuid);
select '(b) ms 커서 -> ' || coalesce(string_agg(body,',' order by created_at,id),'(none)') from comments where post_id=:'P1' and id::text like 'f0000000-0000-0000-0000-0000000000a%' and (created_at,id) > ('2030-01-01 00:00:00.123+00'::timestamptz,'f0000000-0000-0000-0000-0000000000a1'::uuid);
