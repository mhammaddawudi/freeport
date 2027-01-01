#!/usr/bin/env bash
#
# Builds Freeport's DNS tunnel client (dns/) for this machine into
# desktop/engine/assets.
#
# Usage: desktop/scripts/build-dns.sh <rust target triple>
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TARGET="${1:?pass the rust target triple}"
ASSETS="$ROOT/desktop/engine/assets"

case "$TARGET" in
  aarch64-apple-darwin) GOOS=darwin; GOARCH=arm64; EXT="" ;;
  x86_64-apple-darwin) GOOS=darwin; GOARCH=amd64; EXT="" ;;
  x86_64-pc-windows-msvc) GOOS=windows; GOARCH=amd64; EXT=".exe" ;;
  *) echo "no dns tunnel build for $TARGET" >&2; exit 1 ;;
esac
mkdir -p "$ASSETS"

export GOTOOLCHAIN=local
(cd "$ROOT/dns" && CGO_ENABLED=0 GOOS=$GOOS GOARCH=$GOARCH \
  go build -trimpath -buildvcs=false -ldflags="-s -w -buildid=" \
  -o "$ASSETS/freeportdns-$GOOS-$GOARCH$EXT" ./cmd/freeport-dns)
echo "   $(du -h "$ASSETS/freeportdns-$GOOS-$GOARCH$EXT" | cut -f1)  freeportdns-$GOOS-$GOARCH$EXT"
