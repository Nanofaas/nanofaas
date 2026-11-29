#!/usr/bin/env bash
# Alternated A/B: commonPool maintenance (before) vs the execution-expiry thread (after).
set -euo pipefail
cd /home/ubuntu
sed -i 's#settings=/home/ubuntu/lock.jfc#settings=${JFC:-/home/ubuntu/lock.jfc}#' run.sh
summary=bench/cache-ab.txt; : > $summary
for i in 1 2 3; do
  for shape in spread hot; do
    funcs=32; [ $shape = hot ] && funcs=1
    order="before after"; [ $((i % 2)) = 0 ] && order="after before"
    for arm in $order; do
      label=cache-$shape-$arm-$i
      JFC=default JAR=/home/ubuntu/app-cache-$arm.jar ./run.sh $label $funcs 64 60 > /dev/null
      rps=$(awk '/Requests\/sec/{print $2}' bench/$label/wrk.txt)
      p50=$(awk '$1=="50%"{print $2}' bench/$label/wrk.txt)
      p99=$(awk '$1=="99%"{print $2}' bench/$label/wrk.txt)
      busy=$(grep '^Average' bench/$label/mpstat.txt | awk '$2>=0 && $2<=5 && $2!="CPU" {b+=100-$NF} END{printf "%.1f", b/100}')
      echo "$label rps=$rps p50=$p50 p99=$p99 cores_busy=$busy" | tee -a $summary
    done
  done
done
