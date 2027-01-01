#!/usr/bin/env bash
#
# Builds Freeport's DNS tunnel client (dns/) for every ABI the app ships, as
# libfreeportdns.so: an executable named like a library so Android extracts it
# where it may be run.
#
# Usage:
#   ANDROID_NDK_HOME=/path/to/ndk scripts/build-dns.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
API="${ANDROID_API:-26}"
JNILIBS="$ROOT/app/src/main/jniLibs"

: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an Android NDK (r26 or newer)}"
HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64"
NDK="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
[ -d "$NDK" ] || { echo "no NDK toolchain at $NDK" >&2; exit 1; }
REMAP="-ffile-prefix-map=$HOME=/build -fdebug-prefix-map=$HOME=/build"

export GOTOOLCHAIN=local
for spec in ${DNS_SPECS:-arm64:arm64-v8a:aarch64-linux-android arm:armeabi-v7a:armv7a-linux-androideabi amd64:x86_64:x86_64-linux-android}; do
  IFS=: read -r arch abi cc <<<"$spec"
  echo "==> dns tunnel for $abi"
  mkdir -p "$JNILIBS/$abi"
  (cd "$ROOT/dns" && env $([ "$arch" = arm ] && echo GOARM=7) CGO_ENABLED=1 GOOS=android GOARCH="$arch" \
    CC="$NDK/$cc$API-clang" CGO_CFLAGS="$REMAP" \
    go build -trimpath -buildvcs=false -buildmode=pie \
      -ldflags="-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384" \
      -o "$JNILIBS/$abi/libfreeportdns.so" ./cmd/freeport-dns)
done
