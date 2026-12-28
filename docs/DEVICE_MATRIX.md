# Kestrel Device Compatibility Matrix (Android 15 / 16+)

Kestrel's Adaptive 3-Tier Engine automatically selects the highest-performing tier supported by each device.

| Device Family | SoC | Tier 1 (AVF / pKVM) | Tier 2 (ADB Userspace + GPU) | Tier 3 (Root Namespace) | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Google Pixel 8 / 9 / 10 Series** | Tensor G3 / G4 / G5 | Full (`virtio-gpu`/`gfxstream`) | Supported | Supported | Reference Tier 1 AVF target; 16KB page size native |
| **Xiaomi / Redmi Flagships** | Snapdragon 8 Gen 3 / 8 Elite | OEM-dependent (often locked) | Full (**Mesa Turnip + Zink**) | Full (OverlayFS + Charge Guard) | Hardware Doctor auto-disables PPK via Wireless ADB |
| **OnePlus / OPPO / Realme** | Snapdragon 8 Gen 3 / 8 Elite | OEM-dependent | Full (**Mesa Turnip + Zink**) | Full (`input_suspend` Charge Guard) | Excellent Type-C DisplayPort Alt-Mode support |
| **Samsung Galaxy S24 / S25 / S26** | Snapdragon / Exynos | Limited on non-Pixel AVF | Full (DeX / Android Desktop Mode) | Full (`batt_slate_mode` Charge Guard) | Recommended to pair with external monitor |
| **MediaTek Dimensity Flagships** | Dimensity 9300 / 9400 | OEM-dependent | Supported (VirGL / Zink) | Full (big.LITTLE affinity) | Automatic fallback to VirGL when non-Adreno |
