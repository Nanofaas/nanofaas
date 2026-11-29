#!/usr/bin/env bash
# Alternated A/B with EXTERNAL functions (nginx): commonPool maintenance vs the execution-expiry thread.
set -euo pipefail
cd /home/ubuntu
summary=bench/${SUMMARY:-ext-ab.txt}; [ -n "${PAIRS:-}" ] || : > $summary
for i in ${PAIRS:-1 2 3}; do
  set -- ${ARMS:-before after}; order="$1 $2"; [ $((i % 2)) = 0 ] && order="$2 $1"
  for arm in $order; do
    label=${PREFIX:-ext-spread}-$arm-$i
    JAR=/home/ubuntu/app-cache-$arm.jar ./run-ext2.sh $label 32 ${CONNS:-64} 60 > /dev/null
    rps=$(awk '/Requests\/sec/{print $2}' bench/$label/wrk.txt)
    p50=$(awk '$1=="50%"{print $2}' bench/$label/wrk.txt)
    p99=$(awk '$1=="99%"{print $2}' bench/$label/wrk.txt)
    non2xx=$(awk '/Non-2xx/{print $NF}' bench/$label/wrk.txt)
    busy=$(grep '^Average' bench/$label/mpstat.txt | awk '$2>=0 && $2<=3 && $2!="CPU" {b+=100-$NF} END{printf "%.1f", b/100}')
    nginx=$(grep '^Average' bench/$label/mpstat.txt | awk '($2==4 || $2==5) {b+=100-$NF} END{printf "%.1f", b/100}')
    [ "${non2xx:-0}" = 0 ] || { echo "$label: $non2xx non-2xx answers, run discarded" >&2; exit 1; }
    echo "$label rps=$rps p50=$p50 p99=$p99 non2xx=${non2xx:-0} cp_cores_busy=$busy/4 nginx_cores_busy=$nginx/2" | tee -a $summary
  done
done
