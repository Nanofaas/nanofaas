#!/usr/bin/env bash
# 1) Offload on every call, JFR recording every contended lock: the three maintenance executors.
# 2) LOCAL, alternated: commonPool (before) vs a one-thread ForkJoinPool (fj1).
set -euo pipefail
cd /home/ubuntu
summary=bench/fj1-ab.txt; : > $summary
for arm in before after fj1; do
  label=off-$arm
  JAR=/home/ubuntu/app-cache-$arm.jar ./run-off.sh $label 32 64 60 > /dev/null
  echo "$label rps=$(awk '/Requests\/sec/{print $2}' bench/$label/wrk.txt) p50=$(awk '$1=="50%"{print $2}' bench/$label/wrk.txt) non2xx=$(awk '/Non-2xx/{print $NF}' bench/$label/wrk.txt)" | tee -a $summary
done
for i in 1 2; do
  for shape in spread hot; do
    funcs=32; [ $shape = hot ] && funcs=1
    order="before fj1"; [ $i = 2 ] && order="fj1 before"
    for arm in $order; do
      label=fj-$shape-$arm-$i
      JFC=default JAR=/home/ubuntu/app-cache-$arm.jar ./run.sh $label $funcs 64 60 > /dev/null
      echo "$label rps=$(awk '/Requests\/sec/{print $2}' bench/$label/wrk.txt) p50=$(awk '$1=="50%"{print $2}' bench/$label/wrk.txt) p99=$(awk '$1=="99%"{print $2}' bench/$label/wrk.txt)" | tee -a $summary
    done
  done
done
