#!/usr/bin/env bash
#
# Turns Psiphon's signed server list into the store its client keeps, so the
# first connection need not build it: app/src/main/assets/psiphon-store.db.
# Run it again whenever psiphon-servers.txt changes.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

[ -d "$ROOT/.native-build/psiphon-quic-go" ] || "$ROOT/mobile/prepare.sh"
(cd "$ROOT/mobile" && GOTOOLCHAIN=local go build -ldflags=-checklinkname=0 -o "$WORK/mobile" .)
printf '{"config":{"PropagationChannelId":"FFFFFFFFFFFFFFFF","SponsorId":"FFFFFFFFFFFFFFFF","ClientPlatform":"freeport","ClientVersion":"1","DataRootDirectory":"%s"},"servers":"%s"}\n' \
  "$WORK" "$ASSETS/psiphon-servers.txt" | "$WORK/mobile" psiphon-store
cp "$WORK/ca.psiphon.PsiphonTunnel.tunnel-core/datastore/psiphon.boltdb" "$ASSETS/psiphon-store.db"
chmod 644 "$ASSETS/psiphon-store.db"
ls -l "$ASSETS/psiphon-store.db"
