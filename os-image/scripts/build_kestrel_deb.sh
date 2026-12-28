#!/usr/bin/env bash
set -euo pipefail
# Builds the upgrade-safe `kestrel-os-integration_1.0.0_arm64.deb` package for APT OTA distribution.
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PKG_DIR="${ROOT_DIR}/packages/kestrel-os-integration"
OUT_DIR="${ROOT_DIR}/out"
mkdir -p "${OUT_DIR}"
dpkg-deb --build --root-owner-group "${PKG_DIR}" "${OUT_DIR}/kestrel-os-integration_1.0.0_arm64.deb"
echo "[kestrel-deb] Built ${OUT_DIR}/kestrel-os-integration_1.0.0_arm64.deb"
