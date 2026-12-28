# 一起共建 Kestrel（「红隼」）

首先，感谢你点开这份文档！不管你是想修一个让你难受了很久的小 Bug、帮自己的机型补一条硬件适配记录、优化一段 Rust NEON 指令，还是只是帮我们改顺一句文档里的措辞，**你都是 Kestrel 社区非常重要的一份子**。

---

## 仓库目录速览

```text
kestrel/
├── android/          # Android 15/16+ 宿主 App（Kotlin + Jetpack Compose）
│   ├── app/          # 主界面、DesktopActivity、服务、无缝硬件桥接与壁纸资产
│   ├── core-avf/     # Android 15/16 AVF / pKVM 探测与虚拟化层
│   ├── core-adb/     # 无线调试 mDNS 发现与免切页配对
│   ├── core-saf/     # Android SAF DocumentsProvider（将 /home 暴露给系统文件管理）
│   └── core-bridge/  # Rust JNI 强类型桥接与断点续传下载器
├── rust/             # 8 个 Rust Crates（hostd / guestd / kctl / term-core / IPC / USB-IP）
├── os-image/         # Debian 13 (Trixie, ARM64) + KDE Plasma 6 可复现镜像构建脚本与配置
├── scripts/          # 16KB ELF 对齐门禁校验与本地原生交叉编译脚本
├── assets/           # 纯 SVG 品牌视觉资产
└── docs/             # 通信协议规范、机型兼容矩阵
```

---

## 本地开发环境准备

1. **Android 端**：JDK 17、Android SDK (API 35/36)、Android NDK r28+
2. **Rust 端**：Rust stable + `rustup target add aarch64-linux-android` + `cargo-ndk`
3. **Linux 镜像构建（可选，需 Linux / WSL2）**：`mmdebstrap`、`qemu-user-static`、`zstd`

### 常用本地命令

```bash
# 1. 跑通全部 Rust 单元测试与集成测试
cargo test --manifest-path rust/Cargo.toml --workspace

# 2. 校验所有 ARM64 原生 .so 的 16KB 内存页对齐（Android 15/16 必过）
python3 scripts/verify_16kb_alignment.py android/app/src/main/jniLibs/arm64-v8a

# 3. 编译 Android Debug APK
cd android && ./gradlew :app:assembleDebug
```

---

## 提交与代码风格的小约定

- **提交信息（Commit Message）**：推荐遵循简洁的 Conventional Commits，比如：
  - `feat: 为桌面控制中心新增实时电量显示`
  - `fix: 修复直触模式下长按右键误触发左键单击`
  - `docs: 补充小米 15 Ultra 实测兼容记录`
- **设计克制原则**：Kestrel 坚持“瑞士工业克制美学”与“原生级第二系统体验”——拒绝堆砌无意义的赛博装饰动画、拒绝塞入让普通用户懵逼的 DIY 杂乱按钮，尽量把底层复杂性消化在代码里，把丝滑留给用户。
- **PR 越聚焦越好**：一个 PR 尽量只解决一件事，附上一两张真机截图会让我们审阅得飞快！

拿不准实现方向？随时先去 [Discussions](https://github.com/kestrel-linux/kestrel/discussions) 喊一嗓子，大家一起聊透再写代码，绝不白费功夫。
