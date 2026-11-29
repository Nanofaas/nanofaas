#!/usr/bin/env bash
# Usage: run.sh <label> <functions> <connections> <seconds>
set -euo pipefail
label=$1; funcs=$2; conns=$3; secs=$4
J=/opt/jdk/bin
out=/home/ubuntu/bench/$label; mkdir -p "$out"; rm -f "$out"/*
pkill -f app.jar || true; sleep 1
rm -rf /home/ubuntu/bench/catalog
taskset -c 0-5 $J/java -Xms2g -Xmx4g -XX:+UseG1GC \
  -Dnanofaas.registry.path=/home/ubuntu/bench/catalog/functions.json \
  -Dlogging.level.root=WARN \
  -jar "${JAR:-/home/ubuntu/app.jar}" > "$out/server.log" 2>&1 &
pid=$!
for i in $(seq 1 60); do curl -sf localhost:8081/actuator/health >/dev/null && break; sleep 1; done
for i in $(seq 0 $((funcs - 1))); do
  curl -sf -o /dev/null -X POST localhost:8080/v1/functions -H 'Content-Type: application/json' \
    -d "{\"name\":\"fn-$i\",\"image\":\"local\",\"executionMode\":\"LOCAL\",\"concurrency\":64,\"queueSize\":1000,\"maxRetries\":0}"
done
FUNCS=$funcs taskset -c 6,7 wrk -t2 -c"$conns" -d20s -s /home/ubuntu/invoke.lua http://localhost:8080 > "$out/warmup.txt"
(sleep 5; mpstat -P ALL 20 2 > "$out/mpstat.txt") &
$J/jcmd $pid JFR.start name=bench settings=/home/ubuntu/lock.jfc filename="$out/run.jfr" > /dev/null
FUNCS=$funcs taskset -c 6,7 wrk -t2 -c"$conns" -d"${secs}s" --latency -s /home/ubuntu/invoke.lua http://localhost:8080 > "$out/wrk.txt"
$J/jcmd $pid JFR.stop name=bench > /dev/null
kill $pid; wait $pid 2>/dev/null || true
grep -E "Requests/sec|Non-2xx|Latency|50%|99%" "$out/wrk.txt"
