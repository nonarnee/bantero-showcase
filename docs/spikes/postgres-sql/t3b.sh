#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
Q="docker exec -i pgspike psql -U postgres -d spike -X -q -At"
P1=00000000-0000-0000-0000-0000000000b1; A=00000000-0000-0000-0000-0000000000a1
$Q -c "delete from comments where id::text like '9%'" >/dev/null
SAFE="(xmin::text::bigint) < ((pg_snapshot_xmin(pg_current_snapshot())::text::bigint) & 4294967295)"
echo "== T3b 완화 후보(실험): 진행 중 트랜잭션보다 오래된 xmin 행만 노출"
( $Q <<SQL
begin;
insert into comments(id,post_id,author_id,body,created_at) values ('90000000-0000-0000-0000-0000000000a1','$P1','$A','P-parent', clock_timestamp());
select pg_sleep(4);
commit;
SQL
) &
sleep 1
$Q -c "insert into comments(id,post_id,author_id,body,created_at) values ('90000000-0000-0000-0000-0000000000b1','$P1','$A','X-other', clock_timestamp())" >/dev/null
echo "A 진행 중 page1 (필터 적용): [$($Q -c "select body from comments where post_id='$P1' and id::text like '9%' and $SAFE order by created_at,id limit 1")]  (빈 값이면 X 숨김)"
echo "A 진행 중 page1 (필터 없음): [$($Q -c "select body from comments where post_id='$P1' and id::text like '9%' order by created_at,id limit 1")]"
wait
echo "A 커밋 후 page1 (필터 적용), limit 2: $($Q -c "select string_agg(body,',' order by created_at,id) from (select body,created_at,id from comments where post_id='$P1' and id::text like '9%' and $SAFE order by created_at,id limit 2) s")"
