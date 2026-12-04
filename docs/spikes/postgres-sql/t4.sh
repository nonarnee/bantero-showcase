#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
Q="docker exec -i pgspike psql -U postgres -d spike -X -q -At"
P1=00000000-0000-0000-0000-0000000000b1; A=00000000-0000-0000-0000-0000000000a1
now() { python3 -c 'import time;print(round(time.time(),2))'; }
reset() { $Q -c "delete from comments where id::text like 'a%'" >/dev/null
  $Q -c "insert into comments(id,post_id,author_id,body) values ('a0000000-0000-0000-0000-000000000001','$P1','$A','parent')" >/dev/null; }
echo "== T4a FK 검사만으로(FOR SHARE 없이) 자식 삽입 중 부모 삭제가 막히는가"
reset
( $Q <<SQL
begin;
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body) values ('a0000000-0000-0000-0000-000000000002','$P1','$A','a0000000-0000-0000-0000-000000000001','a0000000-0000-0000-0000-000000000001','child');
select pg_sleep(3);
commit;
SQL
) &
sleep 1; S=$(now)
$Q -c "update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id='a0000000-0000-0000-0000-000000000001' and status='ACTIVE'" >/dev/null
echo "삭제 UPDATE 소요: $(python3 -c "print(round($(now)-$S,2))")s (≈0이면 FK가 막지 못함)"
wait
$Q -c "select '부모 status='||p.status||', 자식 존재='||(select count(*) from comments where reply_to_comment_id=p.id) from comments p where p.id='a0000000-0000-0000-0000-000000000001'"

echo; echo "== T4b 부모 SELECT … WHERE status='ACTIVE' FOR SHARE 후 자식 삽입 중 삭제 시도"
reset
( $Q <<SQL
begin;
select 'A locked '||id from comments where id='a0000000-0000-0000-0000-000000000001' and status='ACTIVE' for share;
select pg_sleep(3);
insert into comments(id,post_id,author_id,root_comment_id,reply_to_comment_id,body) values ('a0000000-0000-0000-0000-000000000002','$P1','$A','a0000000-0000-0000-0000-000000000001','a0000000-0000-0000-0000-000000000001','child');
commit;
SQL
) &
sleep 1; S=$(now)
$Q -c "update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id='a0000000-0000-0000-0000-000000000001' and status='ACTIVE'" >/dev/null
echo "삭제 UPDATE 소요: $(python3 -c "print(round($(now)-$S,2))")s (≈2~3이면 FOR SHARE가 삭제를 대기시킴)"
wait
$Q -c "select '부모 status='||p.status||', 자식 존재='||(select count(*) from comments where reply_to_comment_id=p.id) from comments p where p.id='a0000000-0000-0000-0000-000000000001'"

echo; echo "== T4c 삭제 트랜잭션이 먼저 진행 중(미커밋)일 때 FOR SHARE … WHERE status='ACTIVE'는?"
reset
( $Q <<SQL
begin;
update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id='a0000000-0000-0000-0000-000000000001' and status='ACTIVE';
select pg_sleep(3);
commit;
SQL
) &
sleep 1; S=$(now)
R=$($Q -c "select id from comments where id='a0000000-0000-0000-0000-000000000001' and status='ACTIVE' for share" | wc -l | tr -d ' ')
echo "FOR SHARE 결과 행 수: $R (0이면 삭제 커밋 후 ACTIVE 조건 재평가로 제외됨, 소요 $(python3 -c "print(round($(now)-$S,2))")s)"
wait
