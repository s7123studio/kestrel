#!/usr/bin/env bash
set -euo pipefail

# Kestrel Debian 13 (Trixie, ARM64) Reproducible OS Image Builder
# Requires: mmdebstrap, qemu-user-static, zstd, qemu-img (run on Linux/WSL2/GitHub Actions)

ARCH="arm64"
SUITE="trixie"
VERSION="${KESTREL_IMAGE_VERSION:-1.0.0-alpha.1}"
OUT_DIR="$(cd "$(dirname "$0")/.." && pwd)/out"
ROOTFS_TAR="${OUT_DIR}/kestrel-debian13-plasma6-${VERSION}-${ARCH}.tar.zst"
QCOW2_IMG="${OUT_DIR}/kestrel-debian13-plasma6-${VERSION}-${ARCH}.qcow2"
MANIFEST="${OUT_DIR}/manifest.json"

mkdir -p "${OUT_DIR}"

BASE_PACKAGES=(
  systemd systemd-sysv dbus dbus-user-session sudo ca-certificates curl wget gnupg
  openssh-server avahi-daemon iproute2 iputils-ping net-tools procps htop tmux git vim neovim
  zsh bash-completion locales tzdata fonts-noto-cjk fonts-noto-color-emoji fonts-jetbrains-mono
)

PLASMA6_PACKAGES=(
  plasma-desktop plasma-workspace kwin-wayland xwayland breeze breeze-icon-theme breeze-gtk-theme
  konsole dolphin systemsettings fcitx5 fcitx5-chinese-addons pipewire pipewire-pulse wireplumber
  mesa-vulkan-drivers libgl1-mesa-dri vulkan-tools wayland-utils
)

INCLUDE_CSV="$(IFS=,; echo "${BASE_PACKAGES[*]},${PLASMA6_PACKAGES[*]}")"

echo "[kestrel-os] Building Debian ${SUITE} (${ARCH}) + KDE Plasma 6 Wayland..."
mmdebstrap \
  --architectures="${ARCH}" \
  --variant=minbase \
  --include="${INCLUDE_CSV}" \
  --customize-hook='chroot "$1" useradd -m -s /bin/zsh -G sudo,video,render,audio,plugdev kestrel || true' \
  --customize-hook='echo "kestrel ALL=(ALL) NOPASSWD:ALL" > "$1/etc/sudoers.d/kestrel"' \
  --customize-hook='chmod 0440 "$1/etc/sudoers.d/kestrel"' \
  --customize-hook='echo "kestrel" > "$1/etc/hostname"' \
  --customize-hook='mkdir -p "$1/etc/kestrel" "$1/run/kestrel"' \
  --customize-hook='printf "KESTREL_OS_VERSION=%s\nKESTREL_DESKTOP=plasma6-wayland\n" "'"${VERSION}"'" > "$1/etc/kestrel/release"' \
  --customize-hook='chroot "$1" systemctl disable baloo_file.service || true' \
  "${SUITE}" \
  "${ROOTFS_TAR}" \
  "http://deb.debian.org/debian"

SHA256="$(sha256sum "${ROOTFS_TAR}" | awk '{print $1}')"
SIZE_BYTES="$(stat -c%s "${ROOTFS_TAR}")"

cat > "${MANIFEST}" <<EOF
{
  "distro": "Debian",
  "release": "13 (Trixie)",
  "arch": "arm64",
  "version": "${VERSION}",
  "desktop_env": "KDE Plasma 6 Wayland",
  "page_size_aligned_kb": 16,
  "rootfs_sha256": "${SHA256}",
  "rootfs_size_bytes": ${SIZE_BYTES},
  "apt_repo_url": "https://apt.kestrel.dev/debian",
  "mirrors": [
    {
      "name": "Cloudflare R2 Global",
      "region": "global",
      "url": "https://dl.kestrel.dev/images/kestrel-debian13-plasma6-${VERSION}-${ARCH}.tar.zst"
    },
    {
      "name": "GitHub Releases",
      "region": "global",
      "url": "https://github.com/kestrel-linux/kestrel/releases/download/v${VERSION}/kestrel-debian13-plasma6-${VERSION}-${ARCH}.tar.zst"
    }
  ]
}
EOF

echo "[kestrel-os] Built ${ROOTFS_TAR} (sha256=${SHA256})"
echo "[kestrel-os] Manifest written to ${MANIFEST}"
