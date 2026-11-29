#!/usr/bin/env bash
# Usage: JAR=... run-off.sh <label> <functions> <connections> <seconds>
# Functions offloaded on every call ("always") to the nginx echo, which answers /v1/ too; JFR records every contended lock.
# EXTERNAL functions over HTTP to nginx on 127.0.0.1:9000 (cores 4-5), control plane on 0-3,
# wrk on 6-7. JFR with the default settings (per-thread CPU, light sampling) and mpstat.
set -euo pipefail
label=$1; funcs=$2; conns=$3; secs=$4
J=/opt/jdk/bin
out=/home/ubuntu/bench/$label; mkdir -p "$out"; rm -f "$out"/*
pkill -f 'bin/java .*-jar' || true; sleep 1
# The echo endpoint, not just any nginx: the VM's own nginx service listens on :80 only.
if ! curl -sf -m1 -o /dev/null -X POST http://127.0.0.1:9000/invoke; then
  sudo systemctl stop nginx || true
  sudo nginx -c /home/ubuntu/nginx-echo.conf < /dev/null > /dev/null 2>&1
fi
curl -sf -m1 -o /dev/null -X POST http://127.0.0.1:9000/invoke || { echo "echo endpoint down" >&2; exit 1; }
rm -rf /home/ubuntu/bench/catalog
taskset -c 0-3 $J/java -Xms2g -Xmx4g -XX:+UseG1GC \
  -Dnanofaas.registry.path=/home/ubuntu/bench/catalog/functions.json \
  -Dlogging.level.root=WARN \
  -jar "$JAR" > "$out/server.log" 2>&1 &
pid=$!
for i in $(seq 1 60); do curl -sf localhost:8081/actuator/health >/dev/null && break; sleep 1; done
for i in $(seq 0 $((funcs - 1))); do
  curl -sf -o /dev/null -X POST localhost:8080/v1/functions -H 'Content-Type: application/json' \
    -d "{\"name\":\"fn-$i\",\"image\":\"external\",\"executionMode\":\"EXTERNAL\",\"endpointUrl\":\"http://127.0.0.1:9000/invoke\",\"offload\":{\"enabled\":true,\"targetUrl\":\"http://127.0.0.1:9000\",\"mode\":\"always\"},\"concurrency\":64,\"queueSize\":1000,\"maxRetries\":0}"
done
FUNCS=$funcs taskset -c 6,7 wrk -t2 -c"$conns" -d20s -s /home/ubuntu/invoke.lua http://localhost:8080 > "$out/warmup.txt"
(sleep 5; mpstat -P ALL 20 2 > "$out/mpstat.txt") &
$J/jcmd $pid JFR.start name=bench settings=/home/ubuntu/lock.jfc filename="$out/run.jfr" > /dev/null
FUNCS=$funcs taskset -c 6,7 wrk -t2 -c"$conns" -d"${secs}s" --latency -s /home/ubuntu/invoke.lua http://localhost:8080 > "$out/wrk.txt"
$J/jcmd $pid JFR.stop name=bench > /dev/null
kill $pid; wait $pid 2>/dev/null || true
grep -E "Requests/sec|Non-2xx|50%|99%" "$out/wrk.txt"
