#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
# 사용: docs/spikes/postgres-sql 디렉터리에서 ./run-all.sh  (Docker 엔진 필요, 컨테이너 이름 pgspike, 호스트 포트 사용 없음)
set -u
cd "$(dirname "$0")"
docker rm -f pgspike >/dev/null 2>&1
docker run -d --name pgspike -e POSTGRES_PASSWORD=spike -e POSTGRES_DB=spike postgres:17.11 >/dev/null || exit 1
for i in $(seq 1 60); do docker exec pgspike pg_isready -U postgres -d spike >/dev/null 2>&1 && break; sleep 1; done
docker exec pgspike psql -U postgres -d spike -Atc "select version()"
./run.sh schema.sql >/dev/null
for t in t1.sql t1m.sql t2c.sql t5c.sql t6.sql; do echo "################ $t"; ./run.sh $t; done
# 한 번 더 초기화한 뒤, 여러 세션이 필요한 타이밍 스크립트를 순서대로 실행 (각 약 4~8초)
./run.sh schema.sql >/dev/null
for t in t2.sh t3.sh t3b.sh t4.sh t5.sh; do echo "################ $t"; ./$t; done
docker rm -f pgspike >/dev/null
