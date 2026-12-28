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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
 * MD3 ModalBottomSheet Garcon Linux App Drawer with live search, real Linux icons & 1-tap Home Screen Pinning.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GarconAppDrawerDialog(
    apps: List<LinuxDesktopApp>,
    onDismiss: () -> Unit,
    onLaunchApp: (LinuxDesktopApp) -> Unit,
    onPinApp: (LinuxDesktopApp) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps else apps.filter { it.name.lowercase().contains(q) || it.execCmd.lowercase().contains(q) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF0C0E13),
        contentColor = KestrelColors.Titanium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Linux 应用台", color = KestrelColors.Titanium, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text("自动同步 Debian 已安装应用 · 共 ${apps.size} 个", fontSize = 12.sp, color = KestrelColors.Muted)
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索应用名称或命令...", fontSize = 13.sp, color = KestrelColors.Muted) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = KestrelColors.Vermilion,
                    unfocusedBorderColor = Color(0xFF232936),
                    focusedTextColor = KestrelColors.Titanium,
                    unfocusedTextColor = KestrelColors.Titanium,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (filtered.isEmpty()) {
                    Text("未找到匹配的 Linux 应用。", fontSize = 13.sp, color = KestrelColors.Muted, modifier = Modifier.padding(top = 12.dp))
                } else {
                    filtered.forEach { app ->
                        val iconBmp = remember(app.iconFilePath) {
                            app.iconFilePath?.let { p -> runCatching { BitmapFactory.decodeFile(p) }.getOrNull() }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF12161E))
                                .border(0.5.dp, Color(0xFF222734), RoundedCornerShape(12.dp))
                                .clickable { onLaunchApp(app) }
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (iconBmp != null) {
                                Image(
                                    bitmap = iconBmp.asImageBitmap(),
                                    contentDescription = app.name,
                                    modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF1D2330)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = app.name.firstOrNull()?.uppercaseChar()?.toString() ?: "L",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = KestrelColors.Titanium,
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.name, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = KestrelColors.Titanium)
                                Text("${app.category} · ${app.execCmd.take(26)}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Muted)
                            }
                            Text(
                                text = "固定主屏",
                                fontSize = 11.5.sp,
                                color = KestrelColors.Vermilion,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0x1FFF4E2A))
                                    .clickable { onPinApp(app) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Full-Screen MD3 Structured Settings Screen (replaces cramped modal dialog with calm grouped cards).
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
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Calm MD3 Top Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "← 返回",
                    fontSize = 14.sp,
                    color = KestrelColors.Steel,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onDismiss() }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
                Text("系统设置", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                Spacer(modifier = Modifier.size(44.dp))
            }

            // Group 1: Host Seamless Integration
            SettingsSectionCard(title = "宿主机无缝融合") {
                PrecisionListRow(
                    title = "电池优化白名单",
                    subtitle = if (batteryIgnored) "已豁免电池限制，后台稳定常驻" else "建议开启，防止息屏杀进程",
                    badge = if (batteryIgnored) "已开启" else "去开启",
                    badgeColor = if (batteryIgnored) KestrelColors.Mint else KestrelColors.Vermilion,
                    onClick = onRequestBatteryWhitelist,
                )
                PrecisionListRow(
                    title = "手机目录直通 (/mnt/android)",
                    subtitle = if (storageGranted) "已挂载 Download / Documents / Pictures" else "授权后可在 Linux 与 Dolphin 直接访问",
                    badge = if (storageGranted) "已挂载" else "去授权",
                    badgeColor = if (storageGranted) KestrelColors.Mint else KestrelColors.Steel,
                    showDivider = false,
                    onClick = onRequestStorageMount,
                )
            }

            // Group 2: Software Mirror & Remote SSH
            SettingsSectionCard(title = "软件源加速与远程 SSH") {
                Text("Debian 13 镜像源", fontSize = 12.sp, color = KestrelColors.Steel)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf("tsinghua" to "清华", "ustc" to "中科大", "aliyun" to "阿里云", "debian" to "官方").forEach { (key, label) ->
                        val active = selectedMirror == key
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) Color(0xFFF4F6FA) else Color(0xFF151922))
                                .clickable {
                                    selectedMirror = key
                                    prefs.aptMirror = key
                                    onSelectAptMirror(key)
                                }
                                .padding(vertical = 8.dp),
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) Color(0xFF07080A) else KestrelColors.Titanium,
                            )
                        }
                    }
                }
                Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF1D222D)))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("局域网 OpenSSH 服务 (2222)", fontSize = 13.5.sp, color = KestrelColors.Titanium)
                        Text("ssh root@$lanIp -p 2222", fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Mint)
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
                    label = { Text("粘贴电脑 SSH 公钥以开启免密登录", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = KestrelColors.Vermilion,
                        unfocusedBorderColor = Color(0xFF252B38),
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
            }

            // Group 3: Desktop Ergonomics
            SettingsSectionCard(title = "桌面操控与显示偏好") {
                SettingToggleRow("桌面全屏常亮防息屏", keepOn) { keepOn = it; prefs.keepScreenOn = it }
                SettingToggleRow("双指自然滚动方向", naturalScroll) { naturalScroll = it; prefs.naturalScroll = it }
                SettingToggleRow("避让屏幕挖孔/刘海安全区", avoidCutout) { avoidCutout = it; prefs.avoidCutout = it }
                Column {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("触控板 / 鼠标灵敏度", fontSize = 13.sp, color = KestrelColors.Titanium)
                        Text("${String.format(Locale.US, "%.2f", sensitivity)}x", fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Mint)
                    }
                    Slider(
                        value = sensitivity,
                        onValueChange = { sensitivity = it; prefs.touchpadSensitivity = it },
                        valueRange = 0.6f..2.5f,
                        colors = SliderDefaults.colors(thumbColor = KestrelColors.Vermilion, activeTrackColor = KestrelColors.Vermilion),
                    )
                }
            }

            // Group 4: Storage, Diagnostics & Safe Recovery
            SettingsSectionCard(title = "存储空间、诊断与安全恢复") {
                Text(storageText, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Steel)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TactileActionButton(label = "清理 APT 缓存", onClick = onCleanAptCache, modifier = Modifier.weight(1f))
                    TactileActionButton(label = "导出诊断包", onClick = onExportDiagnostics, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TactileActionButton(label = "重置 KDE 布局", onClick = onResetKdeConfig, modifier = Modifier.weight(1f))
                    TactileActionButton(label = "恢复出厂(保/home)", danger = true, onClick = onFactoryResetKeepHome, modifier = Modifier.weight(1f))
                }
            }

            // Group 5: About & OTA Update
            SettingsSectionCard(title = "关于与更新") {
                PrecisionListRow(
                    title = "关于 Kestrel 与检查更新",
                    subtitle = "v${KestrelUpdater.CURRENT_VERSION} · 开源致谢 · 检查与下载新版 APK",
                    badge = "v${KestrelUpdater.CURRENT_VERSION}",
                    badgeColor = KestrelColors.Mint,
                    showDivider = false,
                    onClick = {
                        onDismiss()
                        onOpenAbout()
                    },
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = KestrelColors.Vermilion,
            modifier = Modifier.padding(start = 4.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF0B0D12))
                .border(0.5.dp, Color(0xFF1D222D), RoundedCornerShape(16.dp))
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content()
        }
    }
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
