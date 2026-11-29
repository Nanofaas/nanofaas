#!/bin/sh
# Installs the GraalVM used to compile native images, from either distribution.
#
# Community is the default and carries the GPL terms the rest of this project
# assumes. Oracle GraalVM exists here for one measured reason: its Native Image
# ships G1, and Community ships only a serial collector. On a sustained WebFlux
# load the serial collector spent 32% of wall-clock time in stop-the-world
# collection, with complete collections averaging 883ms and a tail reaching
# 1.9s, against 0.9% and ~50ms for the same code on HotSpot. No heap size
# avoided it: a 512MB heap merely traded 23 long pauses for 81 shorter ones.
#
# Oracle GraalVM is distributed under the GFTC licence, which is not GPL. Choosing
# it is a licensing decision, which is why it is opt-in rather than the default.
set -eu

architecture="${1:-}"
release="${2:-}"
java_version="${3:-}"
distribution="${4:-community}"

# GraalVM 25.6.5.1 and 25.0.5.1 both use JDK 25.0.5.1, but only the innovation
# distribution matches Truffle 25.6.5.1. Pin the Graal release as well as the JDK.
case "$distribution:$release:$java_version:$architecture" in
    community:25.6.5.1:25.0.5.1:amd64)
        archive="graalvm-community-jdk-25i6-25.0.5.1_linux-x64_bin.tar.gz"
        checksum="d792848db26f1602f0a5cf2cd9279d9a652d32ab450d891ce616c9ca67e359d0"
        url="https://github.com/graalvm/graalvm-ce-builds/releases/download/graal-$release/$archive"
        ;;
    community:25.6.5.1:25.0.5.1:arm64)
        archive="graalvm-community-jdk-25i6-25.0.5.1_linux-aarch64_bin.tar.gz"
        checksum="d8e6edf0009bb5d70c6a670eb030d36aa804795427306434c0f7f63c01435307"
        url="https://github.com/graalvm/graalvm-ce-builds/releases/download/graal-$release/$archive"
        ;;
    oracle:25.6.5.1:25.0.5.1:amd64)
        archive="graalvm-jdk-25i6-25.0.5.1_linux-x64_bin.tar.gz"
        checksum="c258365739c022ee2189bc83dac72c3627f34cb0b02668e4bd3969380ed54b69"
        url="https://gds.oracle.com/download/graal/25i6/archive/$archive"
        ;;
    oracle:25.6.5.1:25.0.5.1:arm64)
        archive="graalvm-jdk-25i6-25.0.5.1_linux-aarch64_bin.tar.gz"
        checksum="aa02942ba8a8860e330737919d5b77c28489fc56661d500bdb1436ab96d11799"
        url="https://gds.oracle.com/download/graal/25i6/archive/$archive"
        ;;
    *)
        echo "Unsupported GraalVM: ${distribution:-unset}/${release:-unset}/${java_version:-unset}/${architecture:-unset}" >&2
        exit 1
        ;;
esac

curl -fsSL "$url" -o /tmp/graalvm.tar.gz
echo "$checksum  /tmp/graalvm.tar.gz" | sha256sum -c -
mkdir -p /opt/graalvm
tar -xzf /tmp/graalvm.tar.gz -C /opt/graalvm --strip-components=1
rm /tmp/graalvm.tar.gz
