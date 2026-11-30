#!/usr/bin/env bash
# Usage: bench.sh <binary>  — startup x5, then LOCAL-invoke throughput and server CPU per request.
set -uo pipefail
bin=$1; dir=$(mktemp -d); args=(--server.port=18080 --management.server.port=18081
  --logging.level.root=WARN --nanofaas.registry.path="$dir/functions.json")
start() { "$bin" "${args[@]}" > "$dir/server.log" 2>&1 & pid=$!
  until curl -sf localhost:18081/actuator/health >/dev/null; do perl -e 'select(undef,undef,undef,0.02)'; done; }
stop() { kill $pid; wait $pid 2>/dev/null; }
cpu() { ps -o cputime= -p $pid | awk -F'[:.]' '{print ($1*60+$2)+("0."$3)}'; }
rss() { ps -o rss= -p $pid | awk '{printf "%.0f", $1/1024}'; }

for i in 1 2 3 4 5; do
  t0=$(perl -MTime::HiRes=time -e 'printf "%.3f", time'); start
  t1=$(perl -MTime::HiRes=time -e 'printf "%.3f", time')
  echo "startup run=$i ready_s=$(echo "$t1 - $t0" | bc) rss_mb=$(rss)"; stop
done

start
curl -sf -o /dev/null -X POST localhost:18080/v1/functions -H 'Content-Type: application/json' \
  -d '{"name":"fn","image":"local","executionMode":"LOCAL","concurrency":64,"queueSize":1000,"maxRetries":0}'
echo '{"input":"hello"}' > "$dir/body.json"
url='http://localhost:18080/v1/functions/fn:invoke'
ab -q -k -n 30000 -c 32 -p "$dir/body.json" -T application/json "$url" > /dev/null 2>&1
c0=$(cpu)
ab -q -k -n 100000 -c 32 -p "$dir/body.json" -T application/json "$url" > "$dir/ab.txt" 2>&1
c1=$(cpu)
grep -E "Requests per second|Failed requests|Non-2xx|^  50%|^  99%" "$dir/ab.txt"
echo "server_cpu_s_per_100k=$(echo "$c1 - $c0" | bc) rss_after_load_mb=$(rss)"
stop; rm -rf "$dir"
