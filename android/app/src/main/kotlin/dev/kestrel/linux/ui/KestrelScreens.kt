package dev.kestrel.linux.ui

import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.kestrel.linux.R
import dev.kestrel.linux.bridge.CheckSeverity
import dev.kestrel.linux.bridge.DoctorReport
import dev.kestrel.linux.bridge.LiveSystemMetrics
import dev.kestrel.linux.bridge.SnapshotItem
import dev.kestrel.linux.bridge.UsbAttachedDevice
import dev.kestrel.linux.runtime.ContainerBootState
import dev.kestrel.linux.runtime.DesktopSetupState
import dev.kestrel.linux.runtime.PerformanceProfile
import dev.kestrel.linux.runtime.TerminalTabInfo
import dev.kestrel.linux.service.ServiceRunMode
import dev.kestrel.linux.ui.terminal.KestrelTerminalView
import dev.kestrel.linux.ui.theme.KestrelColors
import java.io.File
import java.util.Locale

@Composable
fun CockpitScreen(
    runMode: ServiceRunMode,
    doctorReport: DoctorReport,
    liveMetrics: LiveSystemMetrics?,
    desktopPreview: Bitmap?,
    desktopRunning: Boolean,
    desktopSetupState: DesktopSetupState = DesktopSetupState.IDLE,
    desktopSetupHint: String = "",
    externalDisplayCount: Int,
    snapshots: List<SnapshotItem>,
    listeningPorts: List<Int>,
    sshdRunning: Boolean,
    lanIp: String,
    performanceProfile: PerformanceProfile,
    proxyEnabled: Boolean,
    proxyEndpoint: String,
    homeDir: File,
    onEnterTerminal: () -> Unit,
    onLaunchExternalDesktop: () -> Unit,
    onStartHeadless: () -> Unit,
    keepAliveActive: Boolean = false,
    onToggleKeepAlive: () -> Unit = {},
    onToggleFreeze: () -> Unit,
    onStop: () -> Unit,
    onSelectPerformanceProfile: (PerformanceProfile) -> Unit,
    onApplyProxy: (Boolean, String) -> Unit,
    onToggleSshd: (Boolean) -> Unit,
    onCreateSnapshot: () -> Unit,
    onRollbackSnapshot: (String) -> Unit,
    onDeleteSnapshot: (String) -> Unit = {},
    onFactoryResetKeepHome: () -> Unit,
    onCopyText: (String, String) -> Unit,
    onExportHomeFile: (File) -> Unit,
    onOpenCommandPod: () -> Unit,
    onOpenAppDrawer: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val localized = remember(doctorReport) { DoctorLocalizer.localizeReport(doctorReport) }
    var showSnapshots by remember { mutableStateOf(false) }
    var showPortsDialog by remember { mutableStateOf(false) }
    var showProxyDialog by remember { mutableStateOf(false) }
    var showHomeBrowser by remember { mutableStateOf(false) }
    var confirmAction by remember { mutableStateOf<Triple<String, String, () -> Unit>?>(null) }

    val (statusLabel, statusColor, pulsing) = when (runMode) {
        ServiceRunMode.STOPPED -> Triple("未启动", KestrelColors.Muted, false)
        ServiceRunMode.DESKTOP_RUNNING -> Triple("运行中", KestrelColors.Mint, true)
        ServiceRunMode.HEADLESS_SERVER -> Triple("服务器", KestrelColors.Vermilion, true)
        ServiceRunMode.SMART_FROZEN -> Triple("已冻结", Color(0xFF60A5FA), false)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // Minimal Swiss Top Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_kestrel_mark),
                    contentDescription = "Kestrel",
                    tint = Color.Unspecified,
                    modifier = Modifier.size(26.dp),
                )
                Text(
                    text = "Kestrel",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp,
                    color = KestrelColors.Titanium,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "⌘",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = KestrelColors.Titanium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF12151C))
                        .border(0.5.dp, Color(0xFF262C38), RoundedCornerShape(10.dp))
                        .clickable { onOpenCommandPod() }
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF12151C))
                        .border(0.5.dp, Color(0xFF262C38), RoundedCornerShape(10.dp))
                        .clickable { onOpenSettings() },
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_row_settings),
                        contentDescription = "系统设置",
                        tint = KestrelColors.Titanium,
                        modifier = Modifier.size(16.dp),
                    )
                }
                LiveStatusBadge(label = statusLabel, color = statusColor, pulsing = pulsing)
            }
        }

        // Hero Live Plasma 6 Viewport (real framebuffer preview + thermal freeze phase transition)
        KestrelLiveViewport(
            previewBitmap = desktopPreview,
            isRunning = desktopRunning || runMode == ServiceRunMode.DESKTOP_RUNNING,
            isFrozen = runMode == ServiceRunMode.SMART_FROZEN,
            subtitle = "Debian 13 · KDE Plasma 6 · ${DoctorLocalizer.tierLabel(localized.recommendedTier)}",
            onClick = onLaunchExternalDesktop,
        )

        // Frameless 3-Column Tabular Telemetry Strip (pure high-signal numbers, zero fluff)
        val memUsedGb = (liveMetrics?.memUsedBytes ?: 0L) / (1024f * 1024f * 1024f)
        val memTotalGb = (liveMetrics?.memTotalBytes ?: 0L) / (1024f * 1024f * 1024f)
        val primeGhz = ((liveMetrics?.cpuCores?.maxOfOrNull { it.currentKhz } ?: 0) / 1_000_000f)
        val coreCount = liveMetrics?.cpuCores?.size ?: 8
        val tempC = liveMetrics?.thermals?.firstOrNull()?.tempCelsius ?: 0f

        Column {
            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF1A1E26)))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("处理器", fontSize = 11.sp, color = KestrelColors.Muted)
                    Spacer(modifier = Modifier.height(2.dp))
                    NumericTickerText(
                        text = if (primeGhz > 0.1f) "${coreCount}C · %.2fGHz".format(Locale.US, primeGhz) else "${coreCount} 核",
                        fontSize = 13.5.sp,
                    )
                }
                Box(modifier = Modifier.width(0.5.dp).height(26.dp).background(Color(0xFF1E232D)))
                Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                    Text("内存", fontSize = 11.sp, color = KestrelColors.Muted)
                    Spacer(modifier = Modifier.height(2.dp))
                    NumericTickerText(
                        text = if (memTotalGb > 0f) "%.1f/%.1fG".format(Locale.US, memUsedGb, memTotalGb) else "--",
                        color = KestrelColors.Mint,
                        fontSize = 13.5.sp,
                    )
                }
                Box(modifier = Modifier.width(0.5.dp).height(26.dp).background(Color(0xFF1E232D)))
                Column(modifier = Modifier.weight(0.75f).padding(start = 12.dp)) {
                    Text("温度", fontSize = 11.sp, color = KestrelColors.Muted)
                    Spacer(modifier = Modifier.height(2.dp))
                    NumericTickerText(
                        text = if (tempC > 0f) "%.1f°C".format(Locale.US, tempC) else "--",
                        color = if (tempC >= 45f) KestrelColors.Vermilion else KestrelColors.Titanium,
                        fontSize = 13.5.sp,
                    )
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF1A1E26)))
        }

        // Clean Primary Dual Action Row
        val desktopBtnLabel = when (desktopSetupState) {
            DesktopSetupState.PREPARING_ROOTFS -> "准备系统中..."
            DesktopSetupState.INSTALLING_DESKTOP -> "安装桌面中..."
            DesktopSetupState.STARTING_DESKTOP -> "启动桌面中..."
            DesktopSetupState.IDLE -> if (externalDisplayCount > 0) "外接屏桌面 ($externalDisplayCount)" else "进入桌面"
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TactileActionButton(
                label = desktopBtnLabel,
                iconRes = R.drawable.ic_nav_cockpit,
                primary = true,
                onClick = onLaunchExternalDesktop,
                modifier = Modifier.weight(1.35f),
            )
            TactileActionButton(
                label = "全屏终端",
                iconRes = R.drawable.ic_nav_terminal,
                onClick = onEnterTerminal,
                modifier = Modifier.weight(1f),
            )
        }

        if (desktopSetupState != DesktopSetupState.IDLE) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF151922))
                    .border(0.75.dp, KestrelColors.Vermilion.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onEnterTerminal)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(KestrelColors.Vermilion),
                )
                Text(
                    text = desktopSetupHint.ifBlank { "正在后台准备桌面环境，点击可查看终端实时进度" },
                    fontSize = 12.sp,
                    color = KestrelColors.Titanium,
                    maxLines = 2,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "看进度 →",
                    fontSize = 11.5.sp,
                    color = KestrelColors.Vermilion,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Machined 3-Detent Performance Switch (静音 / 均衡 / 性能)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("性能档位", fontSize = 12.sp, color = KestrelColors.Steel, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (keepAliveActive) "● 挂机保活" else "挂机保活",
                        fontSize = 11.5.sp,
                        color = if (keepAliveActive) KestrelColors.Mint else KestrelColors.Steel,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (keepAliveActive) Color(0x1E2EE59D) else Color(0xFF12151C))
                            .clickable { onToggleKeepAlive() }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Text(
                        text = if (runMode == ServiceRunMode.HEADLESS_SERVER) "无头中" else "无头模式",
                        fontSize = 11.5.sp,
                        color = if (runMode == ServiceRunMode.HEADLESS_SERVER) KestrelColors.Vermilion else KestrelColors.Steel,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (runMode == ServiceRunMode.HEADLESS_SERVER) Color(0x22FF4E2A) else Color(0xFF12151C))
                            .clickable { onStartHeadless() }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Text(
                        text = if (runMode == ServiceRunMode.SMART_FROZEN) "恢复" else "热冻结",
                        fontSize = 11.5.sp,
                        color = if (runMode == ServiceRunMode.SMART_FROZEN) Color(0xFF60A5FA) else KestrelColors.Steel,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFF12151C))
                            .clickable { onToggleFreeze() }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    if (runMode != ServiceRunMode.STOPPED) {
                        Text(
                            text = "停止",
                            fontSize = 11.5.sp,
                            color = Color(0xFFFF6B6D),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x1AFF4D4F))
                                .clickable {
                                    confirmAction = Triple(
                                        "确认停止 Kestrel 运行？",
                                        "将关闭当前桌面界面、终端会话与后台服务，未保存的窗口内容会丢失。",
                                        onStop,
                                    )
                                }
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
            MechanicalDetentSwitch(
                options = listOf("省电", "均衡", "性能"),
                selectedIndex = when (performanceProfile) {
                    PerformanceProfile.ECO -> 0
                    PerformanceProfile.BALANCED -> 1
                    PerformanceProfile.BOOST -> 2
                },
                onSelect = { idx ->
                    onSelectPerformanceProfile(
                        when (idx) {
                            0 -> PerformanceProfile.ECO
                            2 -> PerformanceProfile.BOOST
                            else -> PerformanceProfile.BALANCED
                        },
                    )
                },
            )
        }

        // Flagship 2x2 Quick Action Grid (large thumb targets, instant visual scan, zero 7-row text soup)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CockpitQuickTile(
                    title = "应用台",
                    status = "Linux 应用与快捷方式",
                    iconRes = R.drawable.ic_row_apps,
                    accentColor = KestrelColors.Mint,
                    onClick = onOpenAppDrawer,
                    modifier = Modifier.weight(1f),
                )
                CockpitQuickTile(
                    title = "/home 文件",
                    status = "浏览、导出与收件箱",
                    iconRes = R.drawable.ic_row_folder,
                    onClick = { showHomeBrowser = true },
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val sshActive = sshdRunning || listeningPorts.contains(2222)
                CockpitQuickTile(
                    title = "远程 SSH",
                    status = if (sshActive) "2222 运行中 · $lanIp" else "未开启 · 点击启用",
                    iconRes = R.drawable.ic_row_ssh,
                    accentColor = if (sshActive) KestrelColors.Mint else null,
                    onClick = { showPortsDialog = true },
                    modifier = Modifier.weight(1f),
                )
                CockpitQuickTile(
                    title = "网络代理",
                    status = if (proxyEnabled) proxyEndpoint else "直连 · 同步 DNS",
                    iconRes = R.drawable.ic_row_network,
                    accentColor = if (proxyEnabled) KestrelColors.Vermilion else null,
                    onClick = { showProxyDialog = true },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Dedicated Standalone Snapshots Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF0B0E14))
                .border(0.5.dp, Color(0xFF1E2430), RoundedCornerShape(16.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_snapshot_layers),
                        contentDescription = null,
                        tint = KestrelColors.Titanium,
                        modifier = Modifier.size(18.dp),
                    )
                    Column {
                        Text("系统快照", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                        Text(
                            text = if (snapshots.isEmpty()) "独立 /home 卷保护，可随时回滚系统层" else "已有 ${snapshots.size} 份系统快照",
                            fontSize = 11.5.sp,
                            color = KestrelColors.Muted,
                        )
                    }
                }
                Text(
                    text = "+ 新建",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF07080A),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFF4F6FA))
                        .clickable { onCreateSnapshot() }
                        .padding(horizontal = 11.dp, vertical = 5.dp),
                )
            }

            if (snapshots.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    snapshots.forEach { snap ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF11151E))
                                .border(0.5.dp, Color(0xFF222836), RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(snap.name, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Titanium)
                                Text("${snap.createdAt} · ${snap.sizeMb} MB", fontSize = 11.sp, color = KestrelColors.Muted)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "恢复",
                                    fontSize = 12.sp,
                                    color = KestrelColors.Vermilion,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clickable {
                                            confirmAction = Triple(
                                                "确认恢复快照「${snap.name}」？",
                                                "将用该快照覆盖当前系统层（/etc 与软件包记录），/home 中的个人文件保持不变。",
                                                { onRollbackSnapshot(snap.id) },
                                            )
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                                Text(
                                    text = "删除",
                                    fontSize = 12.sp,
                                    color = Color(0xFFFF6B6D),
                                    modifier = Modifier
                                        .clickable {
                                            confirmAction = Triple(
                                                "确认删除快照「${snap.name}」？",
                                                "删除后无法撤销，将释放约 ${snap.sizeMb} MB 存储空间。",
                                                { onDeleteSnapshot(snap.id) },
                                            )
                                        }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (showSnapshots) "收起重置选项" else "需要重装系统层？",
                    fontSize = 11.5.sp,
                    color = KestrelColors.Muted,
                    modifier = Modifier.clickable { showSnapshots = !showSnapshots },
                )
                AnimatedVisibility(visible = showSnapshots) {
                    Text(
                        text = "保留 /home 重置系统",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFFF6B6D),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x1AFF4D4F))
                            .clickable {
                                confirmAction = Triple(
                                    "确认重置 Debian 13 系统层？",
                                    "此操作将还原所有系统配置与通过 apt 安装的软件，/home 用户目录中的全部个人数据将被 100% 保留。",
                                    onFactoryResetKeepHome,
                                )
                            }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(108.dp))
    }

    // Modal 1: LAN Ports & Real Live OpenSSH Control Dialog
    if (showPortsDialog) {
        val sshActive = sshdRunning || listeningPorts.contains(2222)
        val sshCmd = "ssh root@$lanIp -p 2222"
        AlertDialog(
            onDismissRequest = { showPortsDialog = false },
            containerColor = Color(0xFF0E1015),
            title = { Text("远程 SSH 与监听端口", color = KestrelColors.Titanium, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF141821))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("OpenSSH 服务 (端口 2222)", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = KestrelColors.Titanium)
                            Text(
                                text = if (sshActive) "正在监听 · 默认密码 kestrel" else "当前未开启监听",
                                fontSize = 11.5.sp,
                                color = if (sshActive) KestrelColors.Mint else KestrelColors.Muted,
                            )
                        }
                        Switch(
                            checked = sshActive,
                            onCheckedChange = { onToggleSshd(it) },
                            colors = SwitchDefaults.colors(checkedTrackColor = KestrelColors.Vermilion),
                        )
                    }

                    if (sshActive) {
                        LanEndpointMatrixCanvas(payload = sshCmd)
                        Text(sshCmd, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, color = KestrelColors.Mint)
                    } else {
                        Text(
                            text = "打开上方开关后，系统将在 Debian 中启动真实 OpenSSH 监听端口 2222，届时可扫码或复制命令直连。",
                            fontSize = 12.sp,
                            color = KestrelColors.Steel,
                            lineHeight = 18.sp,
                        )
                    }

                    if (listeningPorts.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            listeningPorts.forEach { port ->
                                val url = if (port == 2222) sshCmd else "http://$lanIp:$port"
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF151821))
                                        .clickable { onCopyText("端口地址", url) }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(":$port", fontFamily = FontFamily.Monospace, color = KestrelColors.Vermilion, fontWeight = FontWeight.Bold)
                                    Text(url, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, color = KestrelColors.Titanium)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (sshActive) {
                    TextButton(onClick = { onCopyText("SSH 命令", sshCmd); showPortsDialog = false }) {
                        Text("复制 SSH 命令", color = KestrelColors.Vermilion)
                    }
                } else {
                    TextButton(onClick = { onToggleSshd(true) }) {
                        Text("立即开启 SSH", color = KestrelColors.Vermilion)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showPortsDialog = false }) { Text("关闭", color = KestrelColors.Steel) }
            },
        )
    }

    // Modal 2: Network Proxy Bridge Dialog
    if (showProxyDialog) {
        var enabledState by remember(proxyEnabled) { mutableStateOf(proxyEnabled) }
        var endpointState by remember(proxyEndpoint) { mutableStateOf(proxyEndpoint) }
        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            containerColor = Color(0xFF0E1015),
            title = { Text("网络代理桥接", color = KestrelColors.Titanium, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("启用 HTTP/HTTPS 代理同步", color = KestrelColors.Titanium, fontSize = 13.5.sp)
                        Switch(
                            checked = enabledState,
                            onCheckedChange = { enabledState = it },
                            colors = SwitchDefaults.colors(checkedTrackColor = KestrelColors.Vermilion),
                        )
                    }
                    OutlinedTextField(
                        value = endpointState,
                        onValueChange = { endpointState = it },
                        label = { Text("代理地址 (如 127.0.0.1:10808)") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = KestrelColors.Vermilion,
                            unfocusedBorderColor = Color(0xFF282E3A),
                            focusedTextColor = KestrelColors.Titanium,
                            unfocusedTextColor = KestrelColors.Titanium,
                        ),
                    )
                    Text("自动同步至终端、apt 与 Chromium。", fontSize = 11.5.sp, color = KestrelColors.Muted)
                }
            },
            confirmButton = {
                TextButton(onClick = { onApplyProxy(enabledState, endpointState); showProxyDialog = false }) {
                    Text("应用配置", color = KestrelColors.Vermilion)
                }
            },
            dismissButton = {
                TextButton(onClick = { showProxyDialog = false }) { Text("取消", color = KestrelColors.Steel) }
            },
        )
    }

    // Full-Screen Native /home File Explorer
    if (showHomeBrowser) {
        KestrelHomeFilesOverlay(
            homeDir = homeDir,
            onDismiss = { showHomeBrowser = false },
            onExportHomeFile = onExportHomeFile,
            onCopyPath = onCopyText,
        )
    }

    // Unified Destructive Action Confirmation Dialog
    val pending = confirmAction
    if (pending != null) {
        KestrelConfirmDialog(
            title = pending.first,
            message = pending.second,
            confirmLabel = "确认执行",
            danger = true,
            onConfirm = {
                confirmAction = null
                pending.third()
            },
            onDismiss = { confirmAction = null },
        )
    }
}

/**
 * Full-Screen Immersive Direct-Input TrueColor Terminal with Multi-Tab & 2000-line Scrollback.
 */
@Composable
fun ImmersiveTerminalScreen(
    bootState: ContainerBootState,
    statusBanner: String,
    renderFrame: IntArray?,
    tabs: List<TerminalTabInfo>,
    activeTabId: Int,
    scrollOffset: Int,
    onBackToCockpit: () -> Unit,
    onBootOrRestart: () -> Unit,
    onCreateTab: () -> Unit,
    onSwitchTab: (Int) -> Unit,
    onCloseTab: (Int) -> Unit,
    onScrollLines: (Int) -> Unit,
    onResetScroll: () -> Unit,
    onPasteClipboard: () -> Unit,
    onCopyScreenText: (String) -> Unit = {},
    onOpenUrl: (String) -> Unit = {},
    onResizeGrid: (cols: Int, rows: Int) -> Unit,
    onSendRawBytes: (ByteArray) -> Unit,
) {
    var stickyCtrl by remember { mutableStateOf(false) }
    var stickyAlt by remember { mutableStateOf(false) }
    var fontSizeSp by remember { mutableStateOf(runCatching { dev.kestrel.linux.KestrelApp.instance.prefs.terminalFontSizeSp }.getOrDefault(12.5f)) }
    var termViewRef by remember { mutableStateOf<KestrelTerminalView?>(null) }
    var showUrlPicker by remember { mutableStateOf<List<String>>(emptyList()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // Slim Top Multi-Tab & Control Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0A0C10))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TermMiniChip("←", accent = false) {
                termViewRef?.hideKeyboard()
                onBackToCockpit()
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (tabs.isEmpty()) {
                    Text(statusBanner, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = KestrelColors.Steel)
                } else {
                    tabs.forEach { tab ->
                        val active = tab.id == activeTabId
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (active) Color(0xFFECEFF4) else Color(0xFF151922))
                                .clickable { onSwitchTab(tab.id) }
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = tab.title,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) Color(0xFF07080A) else KestrelColors.Steel,
                            )
                            if (tabs.size > 1) {
                                Text(
                                    text = "×",
                                    fontSize = 11.sp,
                                    color = if (active) Color(0xFF07080A) else KestrelColors.Muted,
                                    modifier = Modifier.clickable { onCloseTab(tab.id) },
                                )
                            }
                        }
                    }
                    TermMiniChip("+") { onCreateTab() }
                }
            }
            TermMiniChip("复") {
                val txt = KestrelTerminalView.extractVisibleScreenText(renderFrame)
                if (txt.isNotEmpty()) onCopyScreenText(txt)
            }
            TermMiniChip("链") {
                val urls = KestrelTerminalView.extractVisibleUrls(renderFrame)
                if (urls.size == 1) {
                    onOpenUrl(urls.first())
                } else if (urls.size > 1) {
                    showUrlPicker = urls
                }
            }
            TermMiniChip("粘") { onPasteClipboard() }
            TermMiniChip("清") { onSendRawBytes(byteArrayOf(0x0C)) }
            TermMiniChip("⌨") { termViewRef?.showKeyboard() }
            if (bootState == ContainerBootState.IDLE || bootState == ContainerBootState.ERROR) {
                TermMiniChip("↻", accent = true) { onBootOrRestart() }
            }
        }

        Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF1B1F27)))

        val scrollCb = onScrollLines
        // True Full-Screen Direct-Input TrueColor Canvas with Touch Scrollback & Floating Scroll-to-Bottom Pill
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            AndroidView(
                factory = { ctx ->
                    KestrelTerminalView(ctx).apply {
                        applyFontSize(fontSizeSp)
                        onGridResized = { c, r -> onResizeGrid(c, r) }
                        onSendBytes = { bytes ->
                            onResetScroll()
                            onSendRawBytes(bytes)
                        }
                        this.onScrollLines = { delta -> scrollCb(delta) }
                        onFontSizeChanged = { sp -> fontSizeSp = sp }
                        onModifiersConsumed = {
                            stickyCtrl = false
                            stickyAlt = false
                        }
                        termViewRef = this
                    }
                },
                update = { view ->
                    view.stickyCtrl = stickyCtrl
                    view.stickyAlt = stickyAlt
                    view.updateFrame(renderFrame)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds(),
            )
            if (scrollOffset > 0) {
                Text(
                    text = "↓ 回到底部",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF07080A),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(14.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(KestrelColors.Vermilion)
                        .clickable { onResetScroll() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        if (showUrlPicker.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { showUrlPicker = emptyList() },
                containerColor = Color(0xFF0E1015),
                title = { Text("打开终端中的链接", color = KestrelColors.Titanium, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        showUrlPicker.forEach { url ->
                            Text(
                                text = url,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = KestrelColors.Mint,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF151922))
                                    .clickable {
                                        showUrlPicker = emptyList()
                                        onOpenUrl(url)
                                    }
                                    .padding(10.dp),
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showUrlPicker = emptyList() }) { Text("关闭", color = KestrelColors.Steel) }
                },
            )
        }

        // Compact Geek Extra-Key Bar directly above IME
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B0D12))
                .border(0.5.dp, Color(0xFF1E222B))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TermKeyCap("ESC") { onSendRawBytes(byteArrayOf(0x1B)) }
            TermKeyCap("TAB") { onSendRawBytes(byteArrayOf(0x09)) }
            TermKeyCap("CTRL", active = stickyCtrl) { stickyCtrl = !stickyCtrl }
            TermKeyCap("ALT", active = stickyAlt) { stickyAlt = !stickyAlt }
            TermKeyCap("↑") { onSendRawBytes("\u001B[A".toByteArray()) }
            TermKeyCap("↓") { onSendRawBytes("\u001B[B".toByteArray()) }
            TermKeyCap("↵") { onSendRawBytes(byteArrayOf(0x0D)) }
            TermKeyCap("←") { onSendRawBytes("\u001B[D".toByteArray()) }
            TermKeyCap("→") { onSendRawBytes("\u001B[C".toByteArray()) }
            TermKeyCap("/") { onSendRawBytes("/".toByteArray()) }
            TermKeyCap("-") { onSendRawBytes("-".toByteArray()) }
            TermKeyCap("_") { onSendRawBytes("_".toByteArray()) }
            TermKeyCap("|") { onSendRawBytes("|".toByteArray()) }
            TermKeyCap("~") { onSendRawBytes("~".toByteArray()) }
            TermKeyCap("HOME") { onSendRawBytes("\u001B[H".toByteArray()) }
            TermKeyCap("END") { onSendRawBytes("\u001B[F".toByteArray()) }
            TermKeyCap("PGUP") { onSendRawBytes("\u001B[5~".toByteArray()) }
            TermKeyCap("PGDN") { onSendRawBytes("\u001B[6~".toByteArray()) }
        }
    }
}

@Composable
private fun TermMiniChip(label: String, accent: Boolean = false, onClick: () -> Unit) {
    Text(
        text = label,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        color = if (accent) KestrelColors.Vermilion else KestrelColors.Titanium,
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (accent) Color(0x22FF5A36) else Color(0xFF151922))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun TermKeyCap(label: String, active: Boolean = false, onClick: () -> Unit) {
    val view = LocalView.current
    Text(
        text = label,
        fontSize = 11.5.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        color = if (active) Color(0xFF07080A) else KestrelColors.Titanium,
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (active) Color(0xFFECEFF4) else Color(0xFF151922))
            .border(0.5.dp, if (active) Color.White else Color(0xFF252A36), RoundedCornerShape(7.dp))
            .clickable {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/**
 * Hardware Doctor Screen with Zero-Leave Notification Direct-Reply Wireless Pairing (Shizuku pattern).
 */
@Composable
fun DoctorScreen(
    report: DoctorReport,
    hasShizuku: Boolean,
    onRefreshDoctor: () -> Unit,
    onStartNotificationPairing: () -> Unit,
    onApplyFix: (String) -> Unit,
) {
    val localized = remember(report) { DoctorLocalizer.localizeReport(report) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KestrelAnimatedMark(
                    motion = KestrelLogoMotion.BLUEPRINT,
                    modifier = Modifier.size(34.dp),
                )
                Text("硬件体检", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = KestrelColors.Titanium)
            }
            Text(
                text = "重新检测",
                fontSize = 12.sp,
                color = KestrelColors.Mint,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x1A2EE59D))
                    .clickable { onRefreshDoctor() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }

        // Grade Summary Strip
        InstrumentPlate {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                DoctorGradeArc(grade = localized.grade)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = DoctorLocalizer.tierLabel(localized.recommendedTier),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = KestrelColors.Titanium,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = localized.summary,
                        fontSize = 12.sp,
                        color = KestrelColors.Steel,
                    )
                }
            }
        }

        // Zero-Leave Notification Direct-Reply Wireless Debugging Pairing (shows Paired state once completed!)
        val alreadyPaired = remember(report) {
            runCatching {
                dev.kestrel.linux.KestrelApp.instance.prefs.wirelessAdbPaired ||
                    java.io.File(dev.kestrel.linux.KestrelApp.instance.containerRuntime.homeDir, ".android/adbkey").exists()
            }.getOrDefault(false)
        }
        InstrumentPlate {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("无线调试配对", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                if (alreadyPaired) {
                    Text(
                        text = "✓ 已配对",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = KestrelColors.Mint,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x1A2EE59D))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (alreadyPaired) {
                    "本机已完成无线调试配对，无需重复操作。若系统重置过授权，可点击下方重新配对。"
                } else {
                    "Android 切离设置弹窗会使配对码立即失效。点击下方按钮后，Kestrel 将在后台监听配对端口，你在系统设置打开配对码弹窗时，直接下拉通知栏输入 6 位配对码即可完成握手。"
                },
                fontSize = 12.sp,
                color = KestrelColors.Steel,
                lineHeight = 18.sp,
            )
            Spacer(modifier = Modifier.height(12.dp))
            TactileActionButton(
                label = when {
                    alreadyPaired -> "重新配对无线调试"
                    hasShizuku -> "检测到 Shizuku · 也可走通知栏无线配对"
                    else -> "开启通知栏无线配对并跳转设置"
                },
                primary = !alreadyPaired,
                onClick = onStartNotificationPairing,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Clean Diagnostic List
        Column(modifier = Modifier.fillMaxWidth()) {
            localized.checks.forEachIndexed { idx, check ->
                val sevColor = when (check.severity) {
                    CheckSeverity.Pass -> KestrelColors.Mint
                    CheckSeverity.Warning -> KestrelColors.Amber
                    CheckSeverity.Fail -> Color(0xFFFF4D4F)
                    CheckSeverity.Info -> KestrelColors.Steel
                }
                val sevBadge = when (check.severity) {
                    CheckSeverity.Pass -> "通过"
                    CheckSeverity.Warning -> "待优化"
                    CheckSeverity.Fail -> "异常"
                    CheckSeverity.Info -> "信息"
                }
                PrecisionListRow(
                    title = check.title,
                    subtitle = check.detail,
                    badge = if (check.autoFixAction != null) "修复" else sevBadge,
                    badgeColor = if (check.autoFixAction != null) KestrelColors.Vermilion else sevColor,
                    showDivider = idx < localized.checks.lastIndex,
                    onClick = { check.autoFixAction?.let { onApplyFix(it) } },
                )
            }
        }

        Spacer(modifier = Modifier.height(92.dp))
    }
}

/**
 * Hardware Telemetry, USB OTG Real Permission & Pocket Server Battery Guard Screen.
 */
@Composable
fun TelemetryAndUsbScreen(
    liveMetrics: LiveSystemMetrics?,
    usbDevices: List<UsbAttachedDevice>,
    chargeLimitEnabled: Boolean,
    onToggleChargeLimit: (Boolean) -> Unit,
    onRequestUsbPermission: (UsbAttachedDevice) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050608))
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Text("性能与外设", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = KestrelColors.Titanium)

        InstrumentPlate {
            if (liveMetrics != null && liveMetrics.cpuCores.isNotEmpty()) {
                SiliconCoreEqualizer(cores = liveMetrics.cpuCores)
            } else {
                Text("正在读取核心频率...", fontSize = 12.5.sp, color = KestrelColors.Muted)
            }
            if (liveMetrics != null) {
                Spacer(modifier = Modifier.height(14.dp))
                Box(modifier = Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF1A1E26)))
                Spacer(modifier = Modifier.height(12.dp))
                val gb = 1024f * 1024f * 1024f
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("物理内存", fontSize = 11.sp, color = KestrelColors.Muted)
                        NumericTickerText(
                            text = "%.2f / %.2f GB".format(Locale.US, liveMetrics.memUsedBytes / gb, liveMetrics.memTotalBytes / gb),
                            color = KestrelColors.Mint,
                            fontSize = 13.5.sp,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("ZRAM / Swap", fontSize = 11.sp, color = KestrelColors.Muted)
                        NumericTickerText(
                            text = "%.2f / %.2f GB".format(Locale.US, liveMetrics.swapUsedBytes / gb, liveMetrics.swapTotalBytes / gb),
                            color = KestrelColors.Titanium,
                            fontSize = 13.5.sp,
                        )
                    }
                }
            }
        }

        // Pocket Server Charging Protection
        InstrumentPlate {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("充电保护", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Titanium)
                    Spacer(modifier = Modifier.height(3.dp))
                    Text("长时间插电运行编译或 SSH 时将电量限制在 80%（需 Root 支持）", fontSize = 11.5.sp, color = KestrelColors.Steel)
                }
                Switch(
                    checked = chargeLimitEnabled,
                    onCheckedChange = onToggleChargeLimit,
                    colors = SwitchDefaults.colors(checkedTrackColor = KestrelColors.Vermilion),
                )
            }
        }

        // USB OTG Peripherals Bridge
        Column(modifier = Modifier.fillMaxWidth()) {
            Text("USB OTG 外设桥接", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = KestrelColors.Steel)
            Spacer(modifier = Modifier.height(8.dp))
            if (usbDevices.isEmpty()) {
                InstrumentPlate {
                    Text(
                        "未检测到 USB OTG 外设。插入 CH340 / CP210x 串口调试器、ST-Link 或外置设备后，可在此一键授权并直通至 Debian 13。",
                        fontSize = 12.sp,
                        color = KestrelColors.Muted,
                        lineHeight = 18.sp,
                    )
                }
            } else {
                usbDevices.forEachIndexed { idx, dev ->
                    PrecisionListRow(
                        title = dev.name,
                        subtitle = "${dev.busId} · ${dev.transportMode}",
                        badge = if (dev.attached) "已授权" else "授权桥接",
                        badgeColor = if (dev.attached) KestrelColors.Mint else KestrelColors.Vermilion,
                        showDivider = idx < usbDevices.lastIndex,
                        onClick = { onRequestUsbPermission(dev) },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(92.dp))
    }
}

@Composable
private fun CockpitQuickTile(
    title: String,
    status: String,
    iconRes: Int,
    accentColor: Color? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0B0E14))
            .border(0.5.dp, Color(0xFF1E2430), RoundedCornerShape(16.dp))
            .clickable {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF131823)),
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = title,
                    tint = accentColor ?: KestrelColors.Titanium,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (accentColor != null) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = KestrelColors.Titanium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = status,
                fontSize = 11.5.sp,
                color = KestrelColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
