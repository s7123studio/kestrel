# 更新日志 (Changelog)

本日志遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 规范，版本号遵循语义化版本（SemVer）。

---

## [1.0.0] - 2026-12-28

Kestrel（「红隼」）首个完整里程碑版本！从零搭建并在 Android 16 旗舰真机上完整跑通了“手机里的第二套原生 Linux 操作系统”。

### 新增特性 (Added)
- **三层自适应引擎与 16KB 内存页原生支持**
  - Rust 8-Crate 核心工作区（`hostd` / `guestd` / `kctl` / `term-core` / `runtime` / `proto` / `display-bridge` / `usbip`），全部 7 个 ARM64 `.so` 严格通过 Android 15/16 `16KB ELF PT_LOAD` 对齐门禁。
  - 完整支持 Adreno Turnip-KGSL 硬件 GPU 加速（Vulkan 1.4 + Zink OpenGL 4.6 / ES 3.2）。
- **零 VNC 共享内存桌面（ARM64 NEON SIMD 加速）**
  - 深度定制 Debian 13 (Trixie, ARM64) + KDE Plasma 6.3 Wayland 完整桌面 + Chromium 156（免沙箱防崩包装）+ 全套 KDE 扩展组件。
  - Rust `display_surface` 采用 ARM64 NEON 4像素/周期指令直出 `ANativeWindow`，静帧自动零拷贝省电。
  - 专为手机触屏打磨：零抖动双指捏合缩放、四向双指物理惯性滚轮、智能双击吸附、三指手势（中键/切窗/总览/显示桌面）、软键盘上方自动浮出极客快捷键条、真竖屏/横屏分辨率动态切换、外接鼠标自动 `PointerCapture` 与外接显示器双屏联动。
- **Android ↔ Linux 底层原生硬件融合**
  - 全局常驻引擎 + 真实 POSIX `SIGSTOP`/`SIGCONT` 毫秒热冻结（关闭页面不杀后台）。
  - **原生电池 & 网络**：宿主机实时电量/充电态注入 `/sys/class/power_supply/BAT0` 与 System D-Bus `org.freedesktop.UPower`（KDE 任务栏长出原生电池图标），同步提供 `org.freedesktop.NetworkManager` 在线态与屏幕亮度桥接。
  - **Garcon 应用生态**：动态扫描 `.desktop` 并把 Linux 真实应用图标直接穿透固定到手机主屏直启。
  - **`kctl` 全家桶与双向协同**：`kctl open/share/clip/notify/battery/wake/brightness`、`/mnt/android` 手机目录直挂与 Dolphin 原生书签、文本/图片双向剪贴板、D-Bus 桌面通知透传、`<30ms` 防积压音频（含来电 `AudioFocus` 闪避）。
- **大厂级产品体验与全自动工程流水线**
  - 100% 纯 SVG 极简红隼品牌图标（含 Android 15/16 莫奈单色图标与零白屏原生 SplashScreen）+ 原创「曜石流光」高定桌面壁纸。
  - 独立「关于 Kestrel」页面、完整 GitHub Releases 检查更新/下载/安装闭环、免切页通知栏无线调试真配对、国内 APT 高速镜像源、SSHD 2222 + 公钥管理、一键导出诊断 `.zip`。
  - 全套 GitHub Actions 自动化流水线（CI 测试与 16KB 门禁、Debian 13 ARM64 镜像自动构建、Tag 自动发版 APK）。
