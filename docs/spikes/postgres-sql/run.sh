#!/bin/bash
# SPIKE ONLY — 실험용 스크립트이며 프로덕션 코드가 아니다. 결과와 한계는 docs/spikes/RESULTS.md 를 본다.
# usage: run.sh file.sql
docker exec -i pgspike psql -U postgres -d spike -X -q < "$1" 2>&1
