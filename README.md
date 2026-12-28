<p align="center">
  <img src="assets/kestrel-logo.svg" width="104" height="104" alt="Kestrel 红隼 Logo" />
</p>

<h1 align="center">Kestrel（「红隼」）</h1>

<p align="center">
  <strong>在 Android 15/16 上运行完整的 Debian 13 + KDE Plasma 6 桌面工作站</strong>
</p>

<p align="center">
  <a href="https://github.com/kestrel-linux/kestrel/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/kestrel-linux/kestrel/ci.yml?branch=main&style=flat-square&label=CI%20%26%2016KB%20Gate" alt="CI Status" /></a>
  <a href="https://github.com/kestrel-linux/kestrel/releases"><img src="https://img.shields.io/github/v/release/kestrel-linux/kestrel?style=flat-square&color=FF4E2A&label=Release" alt="Release" /></a>
  <img src="https://img.shields.io/badge/Android-15%20%2F%2016%2B-3DDC84?style=flat-square" alt="Android 15/16+" />
  <img src="https://img.shields.io/badge/Page%20Size-16KB%20Native-0A0D13?style=flat-square" alt="16KB Native" />
  <img src="https://img.shields.io/badge/OS-Debian%2013%20%2B%20Plasma%206-1D99F3?style=flat-square" alt="Debian 13 + KDE Plasma 6" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-blue?style=flat-square" alt="GPLv3 License" /></a>
</p>

---

## 为什么做 Kestrel？

现在的旗舰手机早已拥有 12GB–24GB 内存、强劲的 ARM64 算力和高刷屏，但安卓端的 Linux 体验一直比较割裂：老方案依赖卡顿的 VNC、触控和输入法体验粗糙，而官方方案又只开放给极少数机型且功能过于克制。

**Kestrel** 选择只专注打磨一套 **Debian 13 (Trixie, ARM64) + KDE Plasma 6 Wayland**，用 **Rust + Jetpack Compose** 把 Android 宿主机与 Linux 的交互、输入、显示和硬件状态真正打通——点开即用，像一台随身携带的 Linux 电脑。

---

## 核心特性

### 1. 共享内存直出画面 · ARM64 NEON 与硬件 GPU 加速
- **无 VNC 压缩**：Rust `kestrel-hostd` 通过 `ANativeWindow` + **ARM64 NEON SIMD** 直接渲染共享内存帧缓冲，静止画面自动降频省电。
- **完整图形栈**：内置 **KDE Plasma 6.3 Wayland** 与 **Chromium 156**，在骁龙 Adreno 设备上自动启用 **Turnip-KGSL Vulkan 1.4 + Zink OpenGL 4.6** 硬件加速。
- **针对触屏优化的桌面操作**：
  - 双指缩放、四向双指惯性滚动、双击吸附；
  - 三指手势（轻点中键、左右切换窗口、上滑总览、下滑显示桌面）；
  - 呼出输入法时自动浮出快捷按键条（`ESC/TAB/复制/粘贴/撤销/保存/方向键`），收起即隐藏；
  - 支持竖屏/横屏分辨率实时切换、蓝牙鼠标接管与 Type-C 外接显示器双屏模式。

### 2. Android 硬件接入 Linux 原生系统模块
无需 Root，KDE 与 Linux 原生组件即可读取宿主机状态：
- **电池与电源策略**：实时同步手机电量、充电状态和温度至 `/sys/class/power_supply/BAT0` 与 System D-Bus `org.freedesktop.UPower`，并通过 `org.freedesktop.UPower.PowerProfiles` 将 KDE 电池弹窗的省电/均衡/性能档位与 App 双向同步。
- **网络与屏幕亮度**：通过 `org.freedesktop.NetworkManager` 和 `org.kde.ScreenBrightness` 接入任务栏网络状态与亮度滑块，拖动 KDE 亮度条可直接调节手机屏幕亮度。
- **应用与文件互通**：自动扫描 `.desktop` 并支持将 Linux 应用图标直接固定到安卓主屏；手机 `Download / Documents / Pictures` 挂载至 `/mnt/android/` 并写入 Dolphin 书签；支持系统分享直传 `/home/Inbox` 以及容器内 `kctl open` / `kctl share` 调用手机应用。
- **后台进程冻结**：切后台可向容器进程树发送 `SIGSTOP`/`SIGCONT` 暂停运行以省电，切回桌面即刻继续。
- **低延迟音频与互联**：PulseAudio 低延迟音频流配合 Android `AudioFocus`，支持文本/图片双向剪贴板及桌面通知转发。

### 3. 日常实用细节
- **ADB 优先，不强制 Root**：支持通知栏直接输入 6 位码完成无线调试配对（兼容 Shizuku），同时为支持 AVF/pKVM 或已 Root 的设备保留更高性能选项。
- **开箱即用**：内置清华/中科大/阿里云 Debian 13 镜像源切换、局域网 SSHD 2222 开关与公钥写入、独立 `/home` 数据卷快照与恢复、APT 缓存清理、脱敏诊断包导出及应用内更新检查。

---

## 工程架构与自动化流水线

```text
kestrel/
├── android/          # Kotlin + Jetpack Compose 宿主 App（app / core-avf / core-adb / core-saf / core-bridge）
├── rust/             # 8 个 Rust Crates（hostd / guestd / kctl / term-core / runtime / proto / display-bridge / usbip）
├── os-image/         # Debian 13 (Trixie, ARM64) + KDE Plasma 6 可复现镜像构建流
├── scripts/          # 16KB ELF 对齐门禁脚本与本地原生编译脚本
├── assets/           # 纯 SVG 品牌视觉主源
├── docs/             # 协议规范 (PROTOCOL_SPEC.md) 与真机兼容矩阵 (DEVICE_MATRIX.md)
└── .github/          # 全自动 CI / Debian 13 镜像构建 / Release 签名发版 / Dependabot
```

本仓库内置 3 条完整的 GitHub Actions 自动化流水线：
1. **`CI · Rust, 16KB Gate & Android`**：每次 Push/PR 自动运行 Rust 测试 + Clippy + 强制校验全部 `.so` 的 Android 15/16 **16KB 内存页对齐** + 编译 Debug APK 预览包。
2. **`Build Debian 13 ARM64 OS Image`**：支持手动或每月定时在云端用 `mmdebstrap` + `qemu-user-static` 全自动构建可复现的 Debian 13 ARM64 基础/完整桌面系统镜像并生成 `manifest.json` 与 `SHA256SUMS.txt`。
3. **`Release · Build & Publish Kestrel APK`**：推送 `v*.*.*` 标签自动编译 16KB 原生库、签名打包并发布 GitHub Release，直接对接 App 内置更新器。

---

## 快速本地构建

```bash
# 1. 运行 Rust 工作区测试
cargo test --manifest-path rust/Cargo.toml --workspace

# 2. 校验全部 ARM64 原生库 16KB 对齐
python3 scripts/verify_16kb_alignment.py android/app/src/main/jniLibs/arm64-v8a

# 3. 编译 Android Debug APK
cd android && ./gradlew :app:assembleDebug
```

想自己定制或本地打包 Debian 13 ARM64 镜像？在任意 Linux 或 WSL2 下运行：
```bash
sudo KESTREL_IMAGE_VARIANT=full KESTREL_IMAGE_VERSION=1.0.0 os-image/scripts/build_debian13_plasma6.sh
```

---

## 参与贡献与致谢

- 遇到 Bug、有好点子、或者想把自己的机型实测结果写进兼容榜？欢迎直接去 [Issues](https://github.com/kestrel-linux/kestrel/issues) 或 [Discussions](https://github.com/kestrel-linux/kestrel/discussions) 聊聊。
- 准备提交代码前，推荐先花两分钟读一下 [CONTRIBUTING.md](CONTRIBUTING.md)。
- Kestrel 站在无数伟大开源项目的肩膀之上：致敬并基于 **Debian GNU/Linux**、**KDE Plasma**、**Mesa 3D (Turnip / Zink)**、**Chromium**、**PRoot**、**PulseAudio**、**Rust** 与 **Jetpack Compose** 社区。

---

## 开源协议与隐私声明

- 本项目以 **GNU General Public License v3.0 ([LICENSE](LICENSE))** 完全开源。
- **零遥测、零广告、零云端上传**——详细隐私边界与漏洞反馈通道请见 [SECURITY.md](SECURITY.md)。
