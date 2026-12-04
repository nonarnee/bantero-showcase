-- SPIKE ONLY — 실험용 SQL 이며 프로덕션 마이그레이션이 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
\set A '00000000-0000-0000-0000-0000000000a1'
\set P1 '00000000-0000-0000-0000-0000000000b1'
delete from comments where id::text like '6%' or id::text like '7%';
\echo '== T2c 동률: 부모와 자식의 created_at이 같고 자식 id < 부모 id 이면 (created_at,id) 정렬에서 자식이 앞서는가'
insert into comments(id,post_id,author_id,body,created_at) values ('60000000-0000-0000-0000-00000000000f',:'P1',:'A','parent-tie','2026-01-01 00:00:00.000001+00');
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at) values ('60000000-0000-0000-0000-000000000001',:'P1',:'A','60000000-0000-0000-0000-00000000000f','60000000-0000-0000-0000-00000000000f','child-tie','2026-01-01 00:00:00.000001+00');
select body from comments where id::text like '60%' order by created_at, id;
\echo '== T2d 후보 (a): 부모 FOR SHARE + GREATEST(clock_timestamp(), parent.created_at + 1µs). 부모 시각이 미래(+1h)여도 자식이 엄격히 큰지'
insert into comments(id,post_id,author_id,body,created_at) values ('70000000-0000-0000-0000-00000000000f',:'P1',:'A','parent-future', clock_timestamp() + interval '1 hour');
with p as (select id, post_id, created_at from comments where id='70000000-0000-0000-0000-00000000000f' and status='ACTIVE' for share)
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at)
select '70000000-0000-0000-0000-000000000001', p.post_id, :'A', p.id, p.id, 'child-greatest',
       greatest(clock_timestamp(), p.created_at + interval '1 microsecond') from p;
select c.created_at - p.created_at as diff, c.created_at > p.created_at as strictly_greater from comments c join comments p on p.id=c.reply_to_comment_id where c.id='70000000-0000-0000-0000-000000000001';
\echo '== T2e 부모가 삭제되었으면 같은 문장이 0행을 삽입하는가(409 판단 근거)'
update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id='70000000-0000-0000-0000-00000000000f';
with p as (select id, post_id, created_at from comments where id='70000000-0000-0000-0000-00000000000f' and status='ACTIVE' for share)
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at)
select '70000000-0000-0000-0000-000000000002', p.post_id, :'A', p.id, p.id, 'child-after-delete', greatest(clock_timestamp(), p.created_at + interval '1 microsecond') from p;
select 'inserted rows (삭제된 부모)' r, count(*) from comments where id='70000000-0000-0000-0000-000000000002';
\echo '== T2f 정밀도: timestamptz는 마이크로초 6자리'
select '2026-01-01 00:00:00.1234567+00'::timestamptz as rounded_from_7_digits, to_char('2026-01-01 00:00:00.123456+00'::timestamptz,'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') as us;
