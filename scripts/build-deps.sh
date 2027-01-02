#!/usr/bin/env bash
# Build the native helper and the two mihomo binaries from source.
# Requirements: Go 1.22+, network access for go mod download.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GO="${GO:-go}"
VERSION="v1.19.36"

mkdir -p "$ROOT/assets" "$ROOT/build-tools"

echo "[1/3] Building mihomo for the VpnService tunnel (android + cmfa + with_gvisor)"
( cd "$ROOT/third_party/mihomo"
  GOOS=android GOARCH=arm64 CGO_ENABLED=0 "$GO" build \
    -tags "android cmfa with_gvisor" -trimpath \
    -ldflags="-s -w -X github.com/metacubex/mihomo/constant.Version=$VERSION" \
    -o "$ROOT/build-tools/libmihomo.so" .
)

echo "[2/3] Building mihomo for Root mode (android + with_gvisor; mixed stack needs gVisor on some devices)"
( cd "$ROOT/third_party/mihomo"
  GOOS=android GOARCH=arm64 CGO_ENABLED=0 "$GO" build \
    -tags "android with_gvisor" -trimpath \
    -ldflags="-s -w -X github.com/metacubex/mihomo/constant.Version=$VERSION" \
    -o "$ROOT/assets/mihomo.bin" .
)

echo "[3/3] Building the tun-fd helper"
( cd "$ROOT/vpnhelper"
  GOOS=android GOARCH=arm64 CGO_ENABLED=0 "$GO" build \
    -trimpath -ldflags="-s -w" \
    -o "$ROOT/build-tools/libvpnhelper.so" .
)

echo "Deps ready:"
ls -lh "$ROOT/assets/mihomo.bin" "$ROOT/build-tools/libmihomo.so" "$ROOT/build-tools/libvpnhelper.so"
