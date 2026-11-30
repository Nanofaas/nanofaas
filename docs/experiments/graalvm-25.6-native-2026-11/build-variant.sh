#!/usr/bin/env bash
# Usage: GRAALVM_HOME=<graalvm> build-variant.sh <label> [gradle args...]   (run from the repository root)
# Builds the control plane natively without forecasting-wasm, keeps the binary as
# control-plane-<label>, prints native-image's stages and benches the binary 3 times.
# NATIVE_IMAGE_OPTIONS (e.g. -H:-UsePriorityInlining) passes through to native-image.
set -uo pipefail
label=$1; shift
here=$(cd "$(dirname "$0")" && pwd)
export JAVA_HOME=$GRAALVM_HOME PATH=$GRAALVM_HOME/bin:$PATH
# --rerun: NATIVE_IMAGE_OPTIONS is not a task input, so Gradle would call the old binary up to date.
./gradlew --no-daemon "$@" \
  -PcontrolPlaneModules=async-queue,autoscaler,build-metadata,concurrency-control,forecasting,k8s-deployment-provider,offload,p2p-discovery,runtime-config,sync-queue \
  -PnativeBuildMemory=11g :control-plane:nativeCompile --rerun > "native-$label.log" 2>&1 || { echo "build failed"; exit 1; }
cp platform/control-plane/build/native/nativeCompile/control-plane "control-plane-$label"
sed -E 's/\x1b\[[0-9;]*m//g; s/ {3,}/ /g' "native-$label.log" \
  | grep -E "NATIVE_IMAGE_OPTIONS|\[[0-9]/8\]|code area|in total image size|Peak RSS|BUILD"
for r in 1 2 3; do
  echo "--- round $r"
  "$here/bench.sh" "./control-plane-$label" | grep -E "^startup run=5|Requests per second|99%|server_cpu"
done
