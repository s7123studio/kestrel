package dev.kestrel.linux.ui

import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.kestrel.linux.KestrelApp
import dev.kestrel.linux.R
import dev.kestrel.linux.bridge.DoctorReport
import dev.kestrel.linux.system.KestrelUpdater
import dev.kestrel.linux.system.LinuxDesktopApp
import dev.kestrel.linux.system.UpdateCheckResult
import dev.kestrel.linux.ui.theme.KestrelColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Flagship 1st-Run Onboarding Overlay (shown only once on initial launch).
 */
@Composable
fun KestrelOnboardingOverlay(
    doctorReport: DoctorReport,
    onRequestBatteryWhitelist: () -> Unit,
    onRequestStorageMount: () -> Unit,
    onComplete: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val batteryIgnored = remember(resumeTick) {
        runCatching {
            val pm = ctx.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        }.getOrDefault(false)
    }
    val storageGranted = remember(resumeTick) { Environment.isExternalStorageManager() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_kestrel_mark),
                    contentDescription = "Kestrel",
                    tint = Color.Unspecified,
                    modifier = Modifier.size(56.dp),
                )
                Text(
                    text = "欢迎使用 Kestrel 红隼",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = KestrelColors.Titanium,
                )
                Text(
                    text = "基于 Debian 13 + KDE Plasma 6 Wayland 的安卓原生级第二操作系统。硬件探针已完成本机体检（评级 ${doctorReport.grade}）。",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = KestrelColors.Steel,
                )
                Spacer(modifier = Modifier.height(6.dp))
                PrecisionListRow(
                    title = "加入电池优化白名单",
                    subtitle = "防止系统切后台强杀 Linux 桌面与编译任务",
                    badge = if (batteryIgnored) "已开启" else "去开启",
                    badgeColor = if (batteryIgnored) KestrelColors.Mint else KestrelColors.Vermilion,
                    onClick = onRequestBatteryWhitelist,
                )
                PrecisionListRow(
                    title = "手机公共目录直通 (/mnt/android)",
                    subtitle = "在 Linux 里零拷贝读写手机 Download / Documents / Pictures",
                    badge = if (storageGranted) "已挂载" else "去授权",
                    badgeColor = if (storageGranted) KestrelColors.Mint else KestrelColors.Steel,
                    showDivider = false,
                    onClick = onRequestStorageMount,
                )
            }

            TactileActionButton(
                label = "启航进入工作站",
                iconRes = R.drawable.ic_kestrel_mark,
                primary = true,
                onClick = onComplete,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Dynamic Garcon Linux App Drawer Dialog with 1-tap Launch & Pin-to-Android-Home-Screen.
 */
@Composable
fun GarconAppDrawerDialog(
    apps: List<LinuxDesktopApp>,
    onDismiss: () -> Unit,
    onLaunchApp: (LinuxDesktopApp) -> Unit,
    onPinApp: (LinuxDesktopApp) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1015),
        title = {
            Column {
                Text("Linux 应用台 (Garcon)", color = KestrelColors.Titanium, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text("自动扫描 Debian 已安装桌面应用 · 共 ${apps.size} 个", fontSize = 11.5.sp, color = KestrelColors.Muted)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (apps.isEmpty()) {
                    Text("尚未扫描到 .desktop 应用，启动桌面后将自动同步。", fontSize = 12.5.sp, color = KestrelColors.Muted)
                } else {
                    apps.forEach { app ->
                        val iconBmp = remember(app.iconFilePath) {
                            app.iconFilePath?.let { p -> runCatching { BitmapFactory.decodeFile(p) }.getOrNull() }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF141820))
                                .border(0.5.dp, Color(0xFF232834), RoundedCornerShape(10.dp))
                                .clickable { onLaunchApp(app) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (iconBmp != null) {
                                Image(
                                    bitmap = iconBmp.asImageBitmap(),
                                    contentDescription = app.name,
                                    modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFF1E2430)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = app.name.firstOrNull()?.uppercaseChar()?.toString() ?: "L",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = KestrelColors.Titanium,
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = KestrelColors.Titanium)
                                Text("${app.category} · ${app.execCmd.take(26)}", fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Muted)
                            }
                            Text(
                                text = "固定主屏",
                                fontSize = 11.sp,
                                color = KestrelColors.Vermilion,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0x1FFF4E2A))
                                    .clickable { onPinApp(app) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = KestrelColors.Titanium) }
        },
    )
}

/**
 * Flagship Settings, Mirror Switcher, SSHD, Storage Cleaner, Diagnostics & About Dialog.
 */
@Composable
fun KestrelSettingsDialog(
    lanIp: String,
    onDismiss: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
    onRequestStorageMount: () -> Unit,
    onSelectAptMirror: (String) -> Unit,
    onToggleSshd: (Boolean) -> Unit,
    onAddSshPubKey: (String) -> Unit,
    onCleanAptCache: () -> Unit,
    onExportDiagnostics: () -> Unit,
    onResetKdeConfig: () -> Unit,
    onFactoryResetKeepHome: () -> Unit,
    onOpenAbout: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val prefs = remember { KestrelApp.instance.prefs }
    var keepOn by remember { mutableStateOf(prefs.keepScreenOn) }
    var naturalScroll by remember { mutableStateOf(prefs.naturalScroll) }
    var avoidCutout by remember { mutableStateOf(prefs.avoidCutout) }
    var sensitivity by remember { mutableFloatStateOf(prefs.touchpadSensitivity) }
    var selectedMirror by remember { mutableStateOf(prefs.aptMirror) }
    var sshdOn by remember { mutableStateOf(prefs.sshdEnabled) }
    var pubKeyInput by remember { mutableStateOf("") }
    var storageText by remember { mutableStateOf("正在计算空间...") }

    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val batteryIgnored = remember(resumeTick) {
        runCatching {
            ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        }.getOrDefault(false)
    }
    val storageGranted = remember(resumeTick) { Environment.isExternalStorageManager() }

    LaunchedEffect(Unit) {
        val (sysMb, homeMb) = withContext(Dispatchers.IO) {
            KestrelApp.instance.containerRuntime.calculateStorageUsageMb()
        }
        storageText = "系统层 ${sysMb} MB · /home 用户卷 ${homeMb} MB"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1015),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_kestrel_mark),
                    contentDescription = null,
                    tint = Color.Unspecified,
                    modifier = Modifier.size(22.dp),
                )
                Text("系统设置与关于", color = KestrelColors.Titanium, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Keep-alive & Storage Seamless Mount
                Text("系统无缝衔接", fontSize = 11.5.sp, color = KestrelColors.Vermilion, fontWeight = FontWeight.SemiBold)
                PrecisionListRow(
                    title = "电池优化白名单（防杀后台）",
                    subtitle = if (batteryIgnored) "已豁免电池限制" else "强烈建议开启，避免息屏杀进程",
                    badge = if (batteryIgnored) "已开启" else "开启",
                    badgeColor = if (batteryIgnored) KestrelColors.Mint else KestrelColors.Vermilion,
                    onClick = onRequestBatteryWhitelist,
                )
                PrecisionListRow(
                    title = "手机目录直通 /mnt/android",
                    subtitle = if (storageGranted) "已挂载 Download / Documents / Pictures" else "授权后可在 Linux 直接访问手机文件",
                    badge = if (storageGranted) "已挂载" else "授权",
                    badgeColor = if (storageGranted) KestrelColors.Mint else KestrelColors.Steel,
                    showDivider = false,
                    onClick = onRequestStorageMount,
                )

                // 2. Domestic APT Mirror Switcher
                Text("Debian 13 软件源加速", fontSize = 11.5.sp, color = KestrelColors.Vermilion, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf("tsinghua" to "清华", "ustc" to "中科大", "aliyun" to "阿里云", "debian" to "官方").forEach { (key, label) ->
                        val active = selectedMirror == key
                        Text(
                            text = label,
                            fontSize = 11.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            color = if (active) Color(0xFF07080A) else KestrelColors.Titanium,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) Color(0xFFF4F6FA) else Color(0xFF161A22))
                                .clickable {
                                    selectedMirror = key
                                    prefs.aptMirror = key
                                    onSelectAptMirror(key)
                                }
                                .padding(vertical = 7.dp),
                        )
                    }
                }

                // 3. SSH Server & Authorized Keys
                Text("局域网 SSH 服务 (端口 2222)", fontSize = 11.5.sp, color = KestrelColors.Vermilion, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启动 OpenSSH 服务", fontSize = 13.sp, color = KestrelColors.Titanium)
                        Text("ssh root@$lanIp -p 2222", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Mint)
                    }
                    Switch(
                        checked = sshdOn,
                        onCheckedChange = {
                            sshdOn = it
                            prefs.sshdEnabled = it
                            onToggleSshd(it)
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = KestrelColors.Vermilion),
                    )
                }
                OutlinedTextField(
                    value = pubKeyInput,
                    onValueChange = { pubKeyInput = it },
                    label = { Text("粘贴电脑 SSH 公钥 (ssh-ed25519 ...)", fontSize = 11.5.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = KestrelColors.Vermilion,
                        unfocusedBorderColor = Color(0xFF282E3A),
                        focusedTextColor = KestrelColors.Titanium,
                        unfocusedTextColor = KestrelColors.Titanium,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (pubKeyInput.isNotBlank()) {
                    TactileActionButton(
                        label = "写入 ~/.ssh/authorized_keys",
                        onClick = {
                            onAddSshPubKey(pubKeyInput)
                            pubKeyInput = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // 4. Desktop Ergonomics
                Text("桌面操控偏好", fontSize = 11.5.sp, color = KestrelColors.Vermilion, fontWeight = FontWeight.SemiBold)
                SettingToggleRow("桌面全屏常亮防息屏", keepOn) { keepOn = it; prefs.keepScreenOn = it }
                SettingToggleRow("双指自然滚动方向", naturalScroll) { naturalScroll = it; prefs.naturalScroll = it }
                SettingToggleRow("自动避让屏幕挖孔/刘海", avoidCutout) { avoidCutout = it; prefs.avoidCutout = it }
                Column {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("触控板 / 鼠标灵敏度", fontSize = 12.5.sp, color = KestrelColors.Titanium)
                        Text("${String.format(Locale.US, "%.2f", sensitivity)}x", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Mint)
                    }
                    Slider(
                        value = sensitivity,
                        onValueChange = { sensitivity = it; prefs.touchpadSensitivity = it },
                        valueRange = 0.6f..2.5f,
                        colors = SliderDefaults.colors(thumbColor = KestrelColors.Vermilion, activeTrackColor = KestrelColors.Vermilion),
                    )
                }

                // 5. Storage, Diagnostics & Safe Recovery
                Text("存储、诊断与安全恢复", fontSize = 11.5.sp, color = KestrelColors.Vermilion, fontWeight = FontWeight.SemiBold)
                Text(storageText, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Steel)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TactileActionButton(label = "清理 APT 缓存", onClick = onCleanAptCache, modifier = Modifier.weight(1f))
                    TactileActionButton(label = "导出诊断包", onClick = onExportDiagnostics, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TactileActionButton(label = "重置 KDE 布局", onClick = onResetKdeConfig, modifier = Modifier.weight(1f))
                    TactileActionButton(label = "出厂恢复(保/home)", danger = true, onClick = onFactoryResetKeepHome, modifier = Modifier.weight(1f))
                }

                // 6. Dedicated About & OTA Update Entry
                Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF1E232D)))
                PrecisionListRow(
                    title = "关于 Kestrel 与检查更新",
                    subtitle = "v${KestrelUpdater.CURRENT_VERSION} · 开源致谢 · 检查/下载新版 APK",
                    badge = "关于",
                    badgeColor = KestrelColors.Mint,
                    showDivider = false,
                    onClick = {
                        onDismiss()
                        onOpenAbout()
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = KestrelColors.Titanium) }
        },
    )
}

/**
 * Dedicated Full-Screen "About Kestrel & OTA Update" Page.
 */
@Composable
fun KestrelAboutOverlay(
    doctorReport: DoctorReport,
    onClose: () -> Unit,
    onCopyEnvSummary: (String) -> Unit,
    onToast: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var downloadProgress by remember { mutableFloatStateOf(-1f) }

    val envSummary = remember(doctorReport) {
        "Kestrel v${KestrelUpdater.CURRENT_VERSION} (16KB Native)\n" +
            "Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android SDK ${Build.VERSION.SDK_INT})\n" +
            "ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}\n" +
            "Doctor Grade: ${doctorReport.grade} | Tier: ${doctorReport.recommendedTier}\n" +
            "OS: Debian 13 (Trixie, ARM64) + KDE Plasma 6.3 Wayland + Chromium 156"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "← 返回",
                    fontSize = 13.5.sp,
                    color = KestrelColors.Steel,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onClose() }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
                Text("关于 Kestrel", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                Spacer(modifier = Modifier.size(44.dp))
            }

            // Brand Hero
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_kestrel_mark),
                    contentDescription = "Kestrel",
                    tint = Color.Unspecified,
                    modifier = Modifier.size(64.dp),
                )
                Text("Kestrel 红隼", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = KestrelColors.Titanium)
                Text(
                    text = "v${KestrelUpdater.CURRENT_VERSION} · ARM64 16KB Native · GPLv3",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = KestrelColors.Mint,
                )
            }

            // Complete OTA Update Module
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0C0E13))
                    .border(0.5.dp, Color(0xFF1F2430), RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("版本更新", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                        Text(
                            text = when (val r = updateResult) {
                                null -> "当前版本 v${KestrelUpdater.CURRENT_VERSION}"
                                is UpdateCheckResult.UpToDate -> "已是最新版本 (v${r.currentVersion})"
                                is UpdateCheckResult.Available -> "发现新版本 v${r.latestVersion} (${(r.sizeBytes / (1024 * 1024)).coerceAtLeast(1)} MB)"
                                is UpdateCheckResult.Failed -> r.reason
                            },
                            fontSize = 11.5.sp,
                            color = if (updateResult is UpdateCheckResult.Available) KestrelColors.Vermilion else KestrelColors.Muted,
                        )
                    }
                    TactileActionButton(
                        label = if (checking) "检查中..." else "检查更新",
                        onClick = {
                            if (!checking) {
                                checking = true
                                scope.launch {
                                    updateResult = KestrelUpdater.checkLatestRelease()
                                    checking = false
                                }
                            }
                        },
                    )
                }

                val avail = updateResult as? UpdateCheckResult.Available
                if (avail != null) {
                    Text(
                        text = avail.releaseNotes.take(240),
                        fontSize = 11.5.sp,
                        color = KestrelColors.Steel,
                        lineHeight = 16.sp,
                    )
                    if (downloadProgress >= 0f) {
                        LinearProgressIndicator(
                            progress = { downloadProgress },
                            color = KestrelColors.Vermilion,
                            trackColor = Color(0xFF1C212C),
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                        )
                    }
                    TactileActionButton(
                        label = if (downloadProgress >= 0f) "正在下载 ${(downloadProgress * 100).toInt()}%" else "下载并安装 v${avail.latestVersion}",
                        primary = true,
                        onClick = {
                            if (downloadProgress < 0f) {
                                downloadProgress = 0f
                                scope.launch {
                                    val (_, msg) = KestrelUpdater.downloadAndInstallApk(ctx, avail.downloadUrl) { p ->
                                        downloadProgress = p
                                    }
                                    downloadProgress = -1f
                                    onToast(msg)
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Runtime & Environment Info
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0C0E13))
                    .border(0.5.dp, Color(0xFF1F2430), RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("运行环境摘要", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                Text(envSummary, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Steel, lineHeight = 16.sp)
                TactileActionButton(
                    label = "复制环境信息（便于反馈 Issue）",
                    onClick = { onCopyEnvSummary(envSummary) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Open Source Attributions
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0C0E13))
                    .border(0.5.dp, Color(0xFF1F2430), RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("开源协议与致谢", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                Text(
                    text = "Kestrel 以 GNU GPLv3 协议完全开源，致敬并基于以下伟大开源项目：\n" +
                        "• Debian GNU/Linux 13 (Trixie, ARM64)\n" +
                        "• KDE Plasma 6.3 Wayland & KWin\n" +
                        "• Mesa 3D (Freedreno Turnip Vulkan 1.4 / Zink)\n" +
                        "• Chromium · PulseAudio · PRoot · Rust · Jetpack Compose",
                    fontSize = 11.5.sp,
                    color = KestrelColors.Muted,
                    lineHeight = 18.sp,
                )
            }
        }
    }
}

@Composable
private fun SettingToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 12.5.sp, color = KestrelColors.Titanium)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = KestrelColors.Vermilion),
        )
    }
}
