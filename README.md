<p align="center">
  <img src="assets/kestrel-logo.svg" width="104" height="104" alt="Kestrel 红隼 Logo" />
</p>

<h1 align="center">Kestrel（「红隼」）</h1>

<p align="center">
  <strong>让手机里的 Debian 13 + KDE Plasma 6，真正成为你的第二套原生操作系统</strong>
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

现在的旗舰手机早已拥有 12GB–24GB 内存、比肩轻薄本的 ARM64 算力和顶级高刷屏，但安卓端的 Linux 体验一直停留在“割裂感极强”的尴尬境地：老派方案卡在卡顿的 VNC 和难用的输入操控里，官方方案又极其克制且强绑少数机型。

**Kestrel（「红隼」）** 不想只做又一个“能敲命令的容器壳”。我们选择只深度打磨一套 **Debian 13 (Trixie, ARM64) + KDE Plasma 6 Wayland**，用 **Rust + Jetpack Compose** 把宿主机与 Linux 之间的每一条接缝都焊平——从你点开图标的第 1 毫秒，到 KDE 任务栏右下角亮起的手机真实电量图标，它都应该像一台装在口袋里的原生 Linux 工作站。

---

## 核心亮点

### 1. 零 VNC 共享内存直出 · ARM64 NEON 加速 + 硬件 GPU
- **告别卡顿压缩**：Rust `kestrel-hostd` 通过 `ANativeWindow` + **ARM64 NEON SIMD（4 像素/周期）** 零拷贝直出桌面，画面静止时自动跳过绘制进入省电静帧。
- **满血图形栈**：完整 **KDE Plasma 6.3 Wayland** + **Chromium 156**（针对 PRoot 深度防崩优化），在骁龙 Adreno 设备上自动启用 **Turnip-KGSL Vulkan 1.4 + Zink OpenGL 4.6** 硬件加速。
- **全手势触屏工作站**：
  - 零抖动双指捏合缩放、四向双指物理惯性滚轮、智能双击吸附（Dolphin/Kate 双击百发百中）；
  - 完整三指手势（轻点=中键、左右滑=`Alt+Tab`、上滑=窗口总览、下滑=显示桌面）；
  - 呼出手机键盘时正上方自动浮出 **极客快捷键条**（`ESC/TAB/复制/粘贴/撤销/保存/方向键`），收起键盘即 0% 遮挡；
  - 一键切换**真竖屏/横屏分辨率**，接上蓝牙鼠标自动 `PointerCapture` 隐藏双光标，插上 Type-C 扩展坞开启外接屏双屏联动。

### 2. 把 Android 真实硬件喂给 Linux 原生模块
> 无需 Root，Linux 和 KDE 自带的原生系统组件全部亮灯工作：
- **🔋 原生电池与能源**：Android 实时电量、充电状态与温度直通 `/sys/class/power_supply/BAT0` 与 System D-Bus `org.freedesktop.UPower`，KDE 任务栏右下角直接长出原生电池图标，`fastfetch` / `btop` 原生可读。
- **📶 原生网络与亮度**：System D-Bus `org.freedesktop.NetworkManager` 实时同步在线状态；支持通过 `kctl brightness` 与桌面亮度桥接直调手机屏幕亮度。
- **📱 应用与文件零隔阂**：动态扫描 `.desktop` 并把 **Linux 真实应用图标直接穿透固定到手机主屏**；手机 `Download / Documents / Pictures` 零拷贝直挂 `/mnt/android/` 并自动注入 Dolphin 左侧原生书签；支持从微信/相册一键分享文件到 `/home/Inbox`，也支持容器内 `kctl open` / `kctl share` 反向调用手机 App 打开 Linux 文件。
- **🧊 真 POSIX 热冻结**：引擎全局常驻后台，切回桌面不断线；点击热冻结或状态栏磁贴直接向进程树发送 `SIGSTOP`/`SIGCONT`，后台耗电趋近于 0，`<300ms` 无损恢复现场。
- **🔊 `<30ms` 防积压音频 + 双向互联**：PulseAudio 低延迟流配合 Android `AudioFocus`（来电/听语音自动闪避），文本/图片双向剪贴板，Freedesktop D-Bus 桌面通知直通手机状态栏。

### 3. 为国内与极客用户打磨的日常细节
- **三层自适应路线**：ADB 无线调试优先（免切页通知栏直接输 6 位码执行真 `adb pair` 握手，兼顾 Shizuku），不强制 Root；同时为支持 AVF/pKVM 或已 Root 的极客保留满血上限。
- **开箱即用不折腾**：一键切换清华/中科大/阿里云 Debian 13 镜像源、局域网 SSHD 2222 开关与公钥写入、独立 `/home` 数据卷快照与秒级回滚、一键清理 APT 缓存、一键导出脱敏诊断 `.zip`、应用内检查更新与下载安装闭环。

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
- Kestrel 站在无数伟大开源项目的肩膀之上：致敬 **Debian GNU/Linux**、**KDE Plasma**、**Mesa 3D (Turnip / Zink)**、**Chromium**、**PRoot**、**PulseAudio**、**Rust** 与 **Jetpack Compose** 社区。

---

## 开源协议与隐私声明

- 本项目以 **GNU General Public License v3.0 ([LICENSE](LICENSE))** 完全开源。
- **零遥测、零广告、零云端上传**——详细隐私边界与漏洞反馈通道请见 [SECURITY.md](SECURITY.md)。
