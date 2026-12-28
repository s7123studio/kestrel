<p align="center">
  <img src="assets/kestrel-logo.svg" width="96" height="96" alt="Kestrel Logo" />
</p>

<h1 align="center">Kestrel（「红隼」）</h1>

<p align="center">
  <strong>Android 15/16+ 原生级第二操作系统 · Debian 13 (Trixie, ARM64) + KDE Plasma 6 Wayland</strong>
</p>

<p align="center">
  16KB Page Size Native · ARM64 NEON Zero-VNC · Adreno Turnip Vulkan 1.4 · Rust + Jetpack Compose · GPLv3
</p>

---

## 核心特性

- **三层自适应引擎（ADB 优先 · 免 Root 起飞 · Root 解锁上限）**
  - **Tier 1**：Android 15/16 AVF（`pKVM + crosvm + virtio-gpu`）真内核虚拟化路径
  - **Tier 2**：免 Root 深度调优容器 + Adreno Turnip-KGSL 硬件加速（Vulkan 1.4 / Zink OpenGL 4.6）
  - **Tier 3**：Root 原生 Linux Namespace / cgroups / 旁路充电保护
- **零 VNC 共享内存桌面（ARM64 NEON SIMD 加速）**
  - Rust `kestrel-hostd` 通过 `ANativeWindow` + ARM64 NEON 4像素/周期指令直出画面，静帧自动零拷贝省电
  - 完整 KDE Plasma 6.3 Wayland 桌面 + Chromium 156（免沙箱防崩包装）+ 外接显示器双屏联动
  - 专为触屏打磨：零抖动双指捏合缩放、四向双指惯性滚轮、智能双击吸附、三指手势（中键/切窗/总览/显示桌面）、软键盘浮动极客快捷键条、真竖屏/横屏分辨率实时切换
- **Android ↔ Linux 真正无缝融合（Second OS）**
  - **常驻服务 + 真 POSIX `SIGSTOP`/`SIGCONT` 毫秒热冻结**：关闭页面不杀后台，息屏真省电
  - **Garcon 应用生态**：动态扫描 `.desktop`，支持将 Linux 真实应用图标直接穿透固定到手机主屏
  - **`kctl` 全家桶**：`kctl open` / `kctl share` / `kctl clip` / `kctl notify` / `kctl battery` / `kctl wake`
  - **原生硬件驱动级融合**：Android 实时电量/充电状态原生注入 Linux `/sys/class/power_supply/BAT0` 与 `org.freedesktop.UPower`（KDE 任务栏长出原生电池图标）、`org.freedesktop.NetworkManager` 网络在线态、屏幕亮度控制与 Dolphin 左侧「手机下载/文档/相册」原生书签
  - **双向互通**：手机 `Download/Documents/Pictures` 直挂 `/mnt/android/`、文本/图片双向剪贴板、D-Bus 桌面通知透传、`<30ms` 低延迟防积压音频（含来电 `AudioFocus` 自动闪避）
- **大厂级产品体验**
  - 零白屏原生 Android 12–16 SplashScreen、纯 SVG 安全区图标 + Material You 莫奈单色图标、原创 Kestrel 曜石流光高定壁纸
  - 独立「关于 Kestrel」页面与完整 GitHub Releases 检查更新 / 进度下载 / 调起安装闭环
  - 一键防杀后台白名单、国内高速 APT 镜像源（清华/中科大/阿里云）、局域网 SSHD 2222 + 公钥管理、一键导出诊断 `.zip`、分级安全恢复与独立 `/home` 卷快照

## 工程结构

```text
kestrel/
├── android/
│   ├── app/          # Jetpack Compose Swiss-Industrial UI、DesktopActivity、服务与系统集成
│   ├── core-avf/     # Android 15/16 AVF/pKVM 虚拟化能力层
│   ├── core-adb/     # 无线调试 mDNS 发现与免切页配对
│   ├── core-saf/     # Android SAF DocumentsProvider (/home 挂载)
│   └── core-bridge/  # Rust JNI 强类型桥接层
├── rust/             # 8 个 Rust Crates (hostd / guestd / kctl / term-core / IPC / 16KB 对齐)
├── assets/           # 纯 SVG 品牌视觉资产
└── scripts/          # 16KB ELF 对齐校验与镜像构建脚本
```

## 快速构建

```bash
# 1. 验证全部 ARM64 原生 .so 16KB 内存页对齐
python scripts/verify_16kb_alignment.py android/app/src/main/jniLibs/arm64-v8a

# 2. 编译 Android Debug APK
cd android && ./gradlew :app:assembleDebug
```

## 开源协议

本项目基于 **GNU General Public License v3.0 (GPLv3)** 开源。
