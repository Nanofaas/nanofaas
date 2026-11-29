#!/usr/bin/env bash
# Usage: cal.sh <runs per tree>. Alternates the two trees; each run is the calibration test alone,
# pinned to two CPUs, without a Gradle daemon (docs/architecture/adr-238-engine-boundaries.md).
set -u
export JAVA_HOME=/opt/jdk PATH=/opt/jdk/bin:$PATH
mkdir -p ~/cal
for i in $(seq 1 "$1"); do
  order="nf-control nf-boot42"; [ $((i % 2)) = 0 ] && order="nf-boot42 nf-control"
  for tree in $order; do
    cd ~/$tree
    out=~/cal/$tree; mkdir -p $out
    start=$(date +%s)
    taskset -c 0,1 ./gradlew --no-daemon -q -PcontainerdMavenLocal=true -Dmaven.repo.local=$HOME/$tree/.gradle/containerd-m2 \
      :control-plane:cleanTest :control-plane:test --tests "*P07ConfiguredHttpCalibrationTest" > $out/run-$i.log 2>&1
    rc=$?
    cp platform/control-plane/build/test-results/test/TEST-*P07ConfiguredHttpCalibrationTest.xml $out/run-$i.xml 2>/dev/null
    fails=$(grep -o "failures=\"[0-9]*\" errors=\"[0-9]*\"" $out/run-$i.xml 2>/dev/null | head -1)
    echo "$tree run $i rc=$rc $(( $(date +%s) - start ))s $fails" | tee -a ~/cal/summary.txt
  done
done
