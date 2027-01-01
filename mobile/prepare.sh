#!/usr/bin/env bash
#
# Lays out Psiphon's QUIC library with a copy of the older header codec it was written for. Xray needs the newer one,
# and one Go program can hold only one version of a module.
#
# Usage: mobile/prepare.sh   (once, before go build; scripts/build-ios.sh does it)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/.native-build/psiphon-quic-go"
PSIPHON="${PSIPHON_SRC:-$ROOT/../psiphon-tunnel-core}"
export GOTOOLCHAIN=local GOFLAGS=-modcacherw GOSUMDB=off

version() { awk -v name="$1" '$1 == name { print $2 }' "$PSIPHON/go.mod"; }
folder() { (cd "$PSIPHON" && GOFLAGS="-modcacherw -mod=mod" go mod download -json "$1@$(version "$1")") | awk -F'"' '/"Dir"/ { print $4 }'; }

QUIC="$(folder github.com/Psiphon-Labs/quic-go)"
CODEC="$(folder github.com/quic-go/qpack)"
rm -rf "$OUT" && mkdir -p "$OUT"
cp -R "$QUIC/." "$OUT"
chmod -R u+w "$OUT"
mkdir -p "$OUT/internal/oldqpack"
cp "$CODEC"/*.go "$CODEC"/LICENSE* "$OUT/internal/oldqpack"
chmod -R u+w "$OUT"
rm -f "$OUT"/internal/oldqpack/*_test.go
grep -rl '"github.com/quic-go/qpack"' "$OUT" --include='*.go' | while read -r file; do
  sed -i '' 's#"github.com/quic-go/qpack"#qpack "github.com/Psiphon-Labs/quic-go/internal/oldqpack"#' "$file"
done
