#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
Q="docker exec -i pgspike psql -U postgres -d spike -X -q -At"
P1=00000000-0000-0000-0000-0000000000b1; A=00000000-0000-0000-0000-0000000000a1
$Q -c "delete from comments where id::text like '8%'" >/dev/null
echo "== T3 문제 B: 커밋이 늦은 행이 키셋 커서 뒤로 밀려 건너뛰어지는가"
# 세션 A: 부모 P를 먼저 삽입(시각 t1)하지만 4초 뒤에 커밋
( $Q <<SQL
begin;
insert into comments(id,post_id,author_id,body,created_at) values ('80000000-0000-0000-0000-0000000000a1','$P1','$A','P-parent', clock_timestamp());
select pg_sleep(4);
commit;
SQL
) &
sleep 1
# 세션 B: 무관한 원댓글 X (시각 t2 > t1)를 즉시 커밋
$Q -c "insert into comments(id,post_id,author_id,body,created_at) values ('80000000-0000-0000-0000-0000000000b1','$P1','$A','X-other', clock_timestamp())" >/dev/null
# 독자: 1페이지(limit 1) 조회 후 커서 저장
CUR=$($Q -c "select created_at||'|'||id from comments where post_id='$P1' and id::text like '8%' order by created_at,id limit 1")
echo "page1 rows: $($Q -c "select body from comments where post_id='$P1' and id::text like '8%' order by created_at,id limit 1")  cursor=$CUR"
wait   # 세션 A 커밋 완료
# 부모가 커밋된 뒤에 자식 C 작성 (시각 t3 > t2)
$Q -c "insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body,created_at) select '80000000-0000-0000-0000-0000000000c1',post_id,'$A',id,id,'C-child', greatest(clock_timestamp(), created_at + interval '1 microsecond') from comments where id='80000000-0000-0000-0000-0000000000a1'" >/dev/null
TS=${CUR%%|*}; ID=${CUR##*|}
echo "page2 (cursor 이후) rows:"
$Q -c "select body from comments where post_id='$P1' and id::text like '8%' and (created_at,id) > ('$TS'::timestamptz,'$ID'::uuid) order by created_at,id"
echo "전체(참고, 시각순):"
$Q -c "select body||' @'||created_at from comments where id::text like '8%' order by created_at,id"
