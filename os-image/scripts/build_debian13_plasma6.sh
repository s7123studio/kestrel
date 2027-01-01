#!/usr/bin/env bash
set -euo pipefail

# Kestrel Debian 13 (Trixie, ARM64) Reproducible OS Image Builder
# Supports:
#   KESTREL_IMAGE_VARIANT=base  -> minimal rootfs tarball (debian13-trixie-arm64-base.tgz)
#   KESTREL_IMAGE_VARIANT=full  -> complete KDE Plasma 6.3 Wayland + Chromium 156 + Hardware Bridges (.tar.zst)
# Requires: mmdebstrap, qemu-user-static, zstd (run on Linux / WSL2 / GitHub Actions)

ARCH="arm64"
SUITE="trixie"
VERSION="${KESTREL_IMAGE_VERSION:-1.0.0}"
VARIANT="${KESTREL_IMAGE_VARIANT:-full}"
MIRROR="${KESTREL_DEBIAN_MIRROR:-http://deb.debian.org/debian}"
OUT_DIR="$(cd "$(dirname "$0")/.." && pwd)/out"
MANIFEST="${OUT_DIR}/manifest.json"

mkdir -p "${OUT_DIR}"

BASE_PACKAGES=(
  ca-certificates curl wget gnupg sudo locales tzdata
  iproute2 iputils-ping net-tools procps htop tmux git neovim
  openssh-server adb python3 python3-dbus python3-gi fastfetch
)

PLASMA6_PACKAGES=(
  xvfb xdotool dbus-x11 wl-clipboard
  plasma-desktop plasma-workspace kwin-wayland xwayland
  breeze breeze-icon-theme breeze-gtk-theme
  konsole dolphin systemsettings kinfocenter
  plasma-pa powerdevil plasma-nm kscreen kde-config-gtk-style kde-config-screenlocker
  xdg-desktop-portal-kde libkf6config-bin qdbus-qt6 kde-cli-tools
  kwin-addons plasma-widgets-addons plasma-wallpapers-addons plasma-runners-addons
  kio-extras ffmpegthumbs kdegraphics-thumbnailers kde-spectacle okular
  chromium chromium-l10n kate plasma-systemmonitor gwenview ark kcalc
  pulseaudio pulseaudio-utils libpipewire-0.3-common
  mesa-vulkan-drivers libgl1-mesa-dri vulkan-tools mesa-utils wayland-utils
  fonts-noto-cjk fonts-jetbrains-mono fonts-noto-color-emoji
)

if [ "${VARIANT}" = "base" ]; then
  INCLUDE_CSV="$(IFS=,; echo "${BASE_PACKAGES[*]}")"
  OUT_FILE="${OUT_DIR}/debian13-trixie-arm64-base.tgz"
else
  INCLUDE_CSV="$(IFS=,; echo "${BASE_PACKAGES[*]},${PLASMA6_PACKAGES[*]}")"
  OUT_FILE="${OUT_DIR}/kestrel-debian13-plasma6-${VERSION}-${ARCH}.tar.zst"
fi

KEYRING_ARGS=()
if [ -f /usr/share/keyrings/debian-archive-keyring.gpg ]; then
  KEYRING_ARGS=(--keyring=/usr/share/keyrings/debian-archive-keyring.gpg)
fi

echo "[kestrel-os] Building Debian ${SUITE} (${ARCH}) variant=${VARIANT} version=${VERSION}..."
mmdebstrap \
  --architectures="${ARCH}" \
  --variant=minbase \
  "${KEYRING_ARGS[@]}" \
  --include="${INCLUDE_CSV}" \
  --customize-hook='echo "kestrel" > "$1/etc/hostname"' \
  --customize-hook='mkdir -p "$1/etc/kestrel" "$1/run/kestrel" "$1/mnt/android"' \
  --customize-hook='printf "KESTREL_OS_VERSION=%s\nKESTREL_VARIANT=%s\nKESTREL_DESKTOP=plasma6-wayland\n" "'"${VERSION}"'" "'"${VARIANT}"'" > "$1/etc/kestrel/release"' \
  --customize-hook='sed -i "s/^# *zh_CN.UTF-8 UTF-8/zh_CN.UTF-8 UTF-8/" "$1/etc/locale.gen" || true' \
  --customize-hook='chroot "$1" locale-gen || true' \
  "${SUITE}" \
  "${OUT_FILE}" \
  "${MIRROR}"

SHA256="$(sha256sum "${OUT_FILE}" | awk '{print $1}')"
SIZE_BYTES="$(stat -c%s "${OUT_FILE}")"
OUT_BASENAME="$(basename "${OUT_FILE}")"

cat > "${MANIFEST}" <<EOF
{
  "distro": "Debian",
  "release": "13 (Trixie)",
  "arch": "${ARCH}",
  "variant": "${VARIANT}",
  "version": "${VERSION}",
  "desktop_env": "KDE Plasma 6 Wayland",
  "browser": "Chromium",
  "page_size_aligned_kb": 16,
  "filename": "${OUT_BASENAME}",
  "rootfs_sha256": "${SHA256}",
  "rootfs_size_bytes": ${SIZE_BYTES},
  "mirrors": [
    {
      "name": "GitHub Releases",
      "region": "global",
      "url": "https://github.com/s7123studio/kestrel/releases/download/os-v${VERSION}/${OUT_BASENAME}"
    }
  ]
}
EOF

echo "[kestrel-os] Built ${OUT_FILE} (sha256=${SHA256}, size=${SIZE_BYTES} bytes)"
echo "[kestrel-os] Manifest written to ${MANIFEST}"
