#!/bin/bash
# Test branch only: the messages for later of relay-yc/index.py on real local databases of YDB.
# Three databases, so that the parts of the test run side by side.
cd "$(dirname "$0")/.."
python3 -m pip install -q --break-system-packages -r relay-yc/requirements.txt 2>&1 | tail -1
# the server before the messages for later
git fetch -q --depth 1 origin fb003aa1290fde4bf704679268a97eb4f369b8e8 && git show FETCH_HEAD:relay-yc/index.py > /tmp/index_before_later.py || exit 1
export OLD_INDEX=/tmp/index_before_later.py
docker pull -q ydbplatform/local-ydb:latest || exit 1
PARTS=("crash basic again unknown" "between lastsecond stranger limits timer wakes" "orders many back life threads cost")
for i in 0 1 2; do
  docker run -d --name ydb$i --hostname localhost -p 213$i:213$i -e GRPC_PORT=213$i -e MON_PORT=876$i -e YDB_USE_IN_MEMORY_PDISKS=true ydbplatform/local-ydb:latest > /dev/null || exit 1
done
echo "== databases started $(date +%T)"
for i in 0 1 2; do
  YDB=grpc://localhost:213$i timeout 1200 python3 -u -X utf8 e2e/test_later.py ${PARTS[$i]} > /tmp/later$i.log 2>&1 &
  PIDS[$i]=$!
done
CODE=0
for i in 0 1 2; do
  wait ${PIDS[$i]} || CODE=1
  echo "== database $i: ${PARTS[$i]}"; tail -c 9000 /tmp/later$i.log
  # every part has to say that it is done
  [ "$(grep -c '^== [a-z]*: ok' /tmp/later$i.log)" = "$(wc -w <<< "${PARTS[$i]}")" ] || { echo "== database $i: not all parts were done"; CODE=1; }
done
[ $CODE = 0 ] || docker logs --tail 5 ydb0 | cut -c1-300
echo "== done $(date +%T), code $CODE"
exit $CODE
