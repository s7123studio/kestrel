package dev.kestrel.linux

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dev.kestrel.linux.adb.WirelessAdbManager
import dev.kestrel.linux.bridge.KestrelNativeBridge
import dev.kestrel.linux.bridge.LiveSystemMetrics
import dev.kestrel.linux.desktop.DesktopActivity
import dev.kestrel.linux.desktop.ExternalControlPadActivity
import dev.kestrel.linux.runtime.ContainerBootState
import dev.kestrel.linux.runtime.DesktopSetupState
import dev.kestrel.linux.runtime.KestrelContainerRuntime
import dev.kestrel.linux.service.KestrelEngineService
import dev.kestrel.linux.service.ServiceRunMode
import dev.kestrel.linux.system.DiagnosticsExporter
import dev.kestrel.linux.system.HardwareProbeCollector
import dev.kestrel.linux.system.LinuxAppRegistry
import dev.kestrel.linux.system.LinuxDesktopApp
import dev.kestrel.linux.system.UsbOtgBridgeManager
import dev.kestrel.linux.system.WirelessPairingReceiver
import dev.kestrel.linux.ui.CockpitScreen
import dev.kestrel.linux.ui.DockDestination
import dev.kestrel.linux.ui.DoctorScreen
import dev.kestrel.linux.ui.GarconAppDrawerDialog
import dev.kestrel.linux.ui.ImmersiveTerminalScreen
import dev.kestrel.linux.ui.KestrelAboutOverlay
import dev.kestrel.linux.ui.KestrelCompatReportDialog
import dev.kestrel.linux.ui.KestrelOnboardingOverlay
import dev.kestrel.linux.ui.KestrelPureOledSplashOverlay
import dev.kestrel.linux.ui.KestrelSettingsDialog
import dev.kestrel.linux.ui.MorphingGlassDock
import dev.kestrel.linux.ui.TelemetryAndUsbScreen
import dev.kestrel.linux.ui.theme.KestrelColors
import dev.kestrel.linux.ui.theme.KestrelTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : ComponentActivity() {
    private lateinit var wirelessAdbManager: WirelessAdbManager
    private lateinit var usbBridgeManager: UsbOtgBridgeManager
    private val containerRuntime: KestrelContainerRuntime
        get() = KestrelApp.instance.containerRuntime

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )

        wirelessAdbManager = WirelessAdbManager(this)
        usbBridgeManager = UsbOtgBridgeManager(this)
        KestrelApp.instance.writeHostStatusJson()

        val hasShizuku = wirelessAdbManager.detectShizukuInstalled()
        val extDisplays = DesktopActivity.findExternalDisplays(this)
        val initialShortcutAction = intent?.action

        // When Android broadcasts _adb-tls-pairing._tcp while user is inside Settings,
        // immediately fire the Notification Direct-Reply RemoteInput so user never leaves Settings!
        lifecycleScope.launch {
            wirelessAdbManager.pairingEndpoint.collect { ep ->
                if (ep != null) {
                    WirelessPairingReceiver.showPairingInputNotification(this@MainActivity, ep)
                }
            }
        }

        setContent {
            KestrelTheme {
                var selectedTab by remember { mutableIntStateOf(0) }
                var showFullScreenTerminal by remember {
                    mutableStateOf(initialShortcutAction == "dev.kestrel.linux.action.SHORTCUT_TERMINAL")
                }
                var liveMetrics by remember { mutableStateOf<LiveSystemMetrics?>(null) }
                var desktopPreview by remember { mutableStateOf<Bitmap?>(null) }
                var desktopRunning by remember { mutableStateOf(false) }
                var listeningPorts by remember { mutableStateOf<List<Int>>(emptyList()) }
                var lanIp by remember { mutableStateOf(resolveLanIpv4()) }
                var chargeLimitEnabled by remember { mutableStateOf(true) }
                var showCommandPod by remember { mutableStateOf(false) }
                var showSettingsDialog by remember { mutableStateOf(false) }
                var showAboutPage by remember { mutableStateOf(false) }
                var showAppDrawerDialog by remember { mutableStateOf(false) }
                var discoveredApps by remember { mutableStateOf<List<LinuxDesktopApp>>(emptyList()) }
                var showOnboarding by remember { mutableStateOf(!KestrelApp.instance.prefs.onboardingCompleted) }
                var showPureSplash by remember { mutableStateOf(true) }
                var showCompatDialog by remember { mutableStateOf(false) }
                var doctorReport by remember {
                    mutableStateOf(
                        KestrelNativeBridge.evaluateDoctor(
                            HardwareProbeCollector.collect(this@MainActivity),
                        ),
                    )
                }

                val runMode by KestrelEngineService.runMode.collectAsState()
                val keepAliveActive by KestrelEngineService.keepAliveActive.collectAsState()
                val bootState by containerRuntime.bootState.collectAsState()
                val desktopSetupState by containerRuntime.desktopSetupState.collectAsState()
                val desktopSetupHint by containerRuntime.desktopSetupHint.collectAsState()
                val renderFrame by containerRuntime.renderFrame.collectAsState()
                val statusBanner by containerRuntime.statusBanner.collectAsState()
                val snapshots by containerRuntime.snapshots.collectAsState()
                val tabs by containerRuntime.tabs.collectAsState()
                val activeTabId by containerRuntime.activeTabId.collectAsState()
                val scrollOffset by containerRuntime.scrollOffset.collectAsState()
                val performanceProfile by containerRuntime.performanceProfile.collectAsState()
                val proxyEnabled by containerRuntime.proxyEnabled.collectAsState()
                val proxyEndpoint by containerRuntime.proxyEndpoint.collectAsState()
                val sshdRunning by containerRuntime.sshdRunning.collectAsState()

                // Auto-refresh Hardware Doctor on returning from Settings (e.g. after notification wireless pairing)
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val obs = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            doctorReport = KestrelNativeBridge.evaluateDoctor(
                                HardwareProbeCollector.collect(this@MainActivity),
                            )
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(obs)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
                }

                // Live telemetry, listening ports & real Plasma 6 framebuffer thumbnail sampler
                LaunchedEffect(selectedTab, runMode) {
                    while (true) {
                        if (selectedTab == 0 || selectedTab == 2) {
                            liveMetrics = withContext(Dispatchers.IO) {
                                KestrelNativeBridge.collectLiveMetrics(runMode == ServiceRunMode.HEADLESS_SERVER)
                            }
                        }
                        if (selectedTab == 0) {
                            val running = withContext(Dispatchers.IO) { containerRuntime.isDesktopRunning() }
                            desktopRunning = running
                            if (running && !KestrelApp.instance.prefs.compatReportPrompted && !showOnboarding && !showPureSplash) {
                                showCompatDialog = true
                            }
                            if (running) {
                                // Crisp 960px balanced preview (4x sharper than 480x270; preserves portrait & landscape aspect!)
                                val bmp = withContext(Dispatchers.IO) {
                                    containerRuntime.captureDesktopPreviewBitmap(960, 960)
                                }
                                if (bmp != null) desktopPreview = bmp
                            } else {
                                desktopPreview = null
                            }
                            listeningPorts = withContext(Dispatchers.IO) {
                                val base = KestrelNativeBridge.listListeningPorts().toMutableSet()
                                if (containerRuntime.refreshSshdStatus()) base.add(2222)
                                base.sorted()
                            }
                            lanIp = resolveLanIpv4()
                        }
                        delay(2200L)
                    }
                }

                // Auto-boot Debian 13 PTY on opening Full-Screen Terminal
                LaunchedEffect(showFullScreenTerminal) {
                    if (showFullScreenTerminal && bootState == ContainerBootState.IDLE) {
                        KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_START_DESKTOP)
                        containerRuntime.bootAndAttachShell()
                    }
                }

                BackHandler(enabled = showFullScreenTerminal) {
                    showFullScreenTerminal = false
                }

                val dockItems = listOf(
                    DockDestination(stringResource(R.string.nav_workstation), R.drawable.ic_nav_cockpit),
                    DockDestination(stringResource(R.string.nav_doctor), R.drawable.ic_nav_doctor),
                    DockDestination(stringResource(R.string.nav_power_usb), R.drawable.ic_nav_telemetry),
                )

                val launchDesktopAction: () -> Unit = {
                    val currentSetup = containerRuntime.desktopSetupState.value
                    if (currentSetup != DesktopSetupState.IDLE) {
                        val msg = containerRuntime.desktopSetupHint.value.ifBlank {
                            when (currentSetup) {
                                DesktopSetupState.PREPARING_ROOTFS -> "正在准备 Debian 13 基础环境，请稍候..."
                                DesktopSetupState.INSTALLING_DESKTOP -> "桌面环境正在安装中，请勿重复点击，可在终端查看进度"
                                DesktopSetupState.STARTING_DESKTOP -> "桌面正在启动中，请稍候..."
                                DesktopSetupState.IDLE -> ""
                            }
                        }
                        if (msg.isNotBlank()) {
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                        if (currentSetup == DesktopSetupState.PREPARING_ROOTFS ||
                            currentSetup == DesktopSetupState.INSTALLING_DESKTOP
                        ) {
                            showFullScreenTerminal = true
                        }
                    } else {
                        val targetDisplay = extDisplays.firstOrNull()?.displayId
                        val dm = resources.displayMetrics
                        val longSide = maxOf(dm.widthPixels, dm.heightPixels)
                        val shortSide = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1)
                        val isTablet = resources.configuration.smallestScreenWidthDp >= 600
                        val shortFb = if (isTablet) 1080 else 720
                        val longFb = (((shortFb * longSide) / shortSide) / 16) * 16
                        val isPortrait = targetDisplay == null && KestrelApp.instance.prefs.desktopPortrait
                        val desktopW = when {
                            targetDisplay != null -> 1920
                            isPortrait -> shortFb
                            else -> longFb
                        }
                        val desktopH = when {
                            targetDisplay != null -> 1080
                            isPortrait -> longFb
                            else -> shortFb
                        }
                        val desktopScale = if (targetDisplay != null) 1.0f else KestrelApp.instance.prefs.desktopScale
                        KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_START_DESKTOP)
                        val installed = containerRuntime.isDesktopInstalled()
                        if (!installed) {
                            showFullScreenTerminal = true
                        }
                        containerRuntime.launchOrInstallDesktop(
                            width = desktopW,
                            height = desktopH,
                            scale = desktopScale,
                            onStatusMessage = { msg ->
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                            },
                        ) {
                            DesktopActivity.launchOnDisplay(this@MainActivity, targetDisplay)
                            if (targetDisplay != null) {
                                ExternalControlPadActivity.launch(this@MainActivity)
                            }
                        }
                    }
                }

                // Handle Android Launcher Long-Press Static Shortcuts
                LaunchedEffect(initialShortcutAction) {
                    when (initialShortcutAction) {
                        "dev.kestrel.linux.action.SHORTCUT_DESKTOP" -> launchDesktopAction()
                        "dev.kestrel.linux.action.SHORTCUT_FREEZE" -> {
                            val act = if (KestrelEngineService.runMode.value == ServiceRunMode.SMART_FROZEN) {
                                KestrelEngineService.ACTION_THAW
                            } else {
                                KestrelEngineService.ACTION_FREEZE
                            }
                            KestrelEngineService.dispatch(this@MainActivity, act)
                            Toast.makeText(this@MainActivity, "已切换热冻结状态", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF050608)),
                ) {
                    AnimatedContent(
                        targetState = selectedTab,
                        transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                        label = "tab_content",
                    ) { tab ->
                        when (tab) {
                            0 -> CockpitScreen(
                                runMode = runMode,
                                doctorReport = doctorReport,
                                liveMetrics = liveMetrics,
                                desktopPreview = desktopPreview,
                                desktopRunning = desktopRunning,
                                desktopSetupState = desktopSetupState,
                                desktopSetupHint = desktopSetupHint,
                                externalDisplayCount = extDisplays.size,
                                snapshots = snapshots,
                                listeningPorts = listeningPorts,
                                sshdRunning = sshdRunning,
                                lanIp = lanIp,
                                performanceProfile = performanceProfile,
                                proxyEnabled = proxyEnabled,
                                proxyEndpoint = proxyEndpoint,
                                homeDir = containerRuntime.homeDir.apply { mkdirs() },
                                onEnterTerminal = {
                                    KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_START_DESKTOP)
                                    if (bootState == ContainerBootState.IDLE) containerRuntime.bootAndAttachShell()
                                    showFullScreenTerminal = true
                                },
                                onLaunchExternalDesktop = launchDesktopAction,
                                onStartHeadless = {
                                    KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_START_HEADLESS)
                                    containerRuntime.bootAndAttachShell()
                                    containerRuntime.sendCommand("kctl mode headless")
                                    Toast.makeText(this@MainActivity, "已切换为无头服务器模式（已自动开启挂机保活）", Toast.LENGTH_SHORT).show()
                                },
                                keepAliveActive = keepAliveActive,
                                onToggleKeepAlive = {
                                    val willEnable = !KestrelApp.instance.prefs.backgroundKeepAlive
                                    KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_TOGGLE_KEEP_ALIVE)
                                    Toast.makeText(
                                        this@MainActivity,
                                        if (willEnable) "已开启挂机保活（息屏/后台继续运行）" else "已关闭挂机保活（恢复省电调度）",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                onToggleFreeze = {
                                    val action = if (runMode == ServiceRunMode.SMART_FROZEN) {
                                        KestrelEngineService.ACTION_THAW
                                    } else {
                                        KestrelEngineService.ACTION_FREEZE
                                    }
                                    KestrelEngineService.dispatch(this@MainActivity, action)
                                },
                                onStop = {
                                    containerRuntime.shutdown()
                                    KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_STOP)
                                },
                                onSelectPerformanceProfile = { profile ->
                                    containerRuntime.setPerformanceProfile(profile)
                                },
                                onApplyProxy = { enabled, ep ->
                                    containerRuntime.applyNetworkProxy(enabled, ep)
                                    Toast.makeText(
                                        this@MainActivity,
                                        if (enabled) "已同步代理 $ep 至 Debian 与 Chromium" else "已切回直连模式",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                onToggleSshd = { enabled ->
                                    if (enabled) {
                                        KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_SYNC_KEEP_ALIVE)
                                    }
                                    containerRuntime.setSshServerEnabled(enabled) { msg ->
                                        runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                    }
                                },
                                onCreateSnapshot = {
                                    val tag = "snap_${System.currentTimeMillis() / 1000}"
                                    containerRuntime.createSnapshot(tag) { msg ->
                                        runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                    }
                                },
                                onRollbackSnapshot = { id ->
                                    containerRuntime.rollbackSnapshot(id) { msg ->
                                        runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                    }
                                },
                                onDeleteSnapshot = { id ->
                                    containerRuntime.deleteSnapshot(id) { msg ->
                                        runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                    }
                                },
                                onFactoryResetKeepHome = {
                                    containerRuntime.factoryResetKeepHome { msg ->
                                        runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
                                    }
                                },
                                onCopyText = { label, value ->
                                    copyToClipboard(label, value)
                                },
                                onExportHomeFile = { file ->
                                    exportFileToDownloads(file)
                                },
                                onOpenCommandPod = { showCommandPod = true },
                                onOpenAppDrawer = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val list = LinuxAppRegistry.scanInstalledApps(containerRuntime.rootfsDir, containerRuntime.homeDir)
                                        withContext(Dispatchers.Main) {
                                            discoveredApps = list
                                            showAppDrawerDialog = true
                                        }
                                    }
                                },
                                onOpenSettings = { showSettingsDialog = true },
                            )

                            1 -> DoctorScreen(
                                report = doctorReport,
                                hasShizuku = hasShizuku,
                                onRefreshDoctor = {
                                    doctorReport = KestrelNativeBridge.evaluateDoctor(
                                        HardwareProbeCollector.collect(this@MainActivity),
                                    )
                                    Toast.makeText(this@MainActivity, "已完成实时硬件重新体检", Toast.LENGTH_SHORT).show()
                                },
                                onStartNotificationPairing = {
                                    startZeroLeaveWirelessPairing()
                                },
                                onApplyFix = { action ->
                                    handleDoctorFix(action) {
                                        doctorReport = KestrelNativeBridge.evaluateDoctor(
                                            HardwareProbeCollector.collect(this@MainActivity),
                                        )
                                    }
                                },
                            )

                            2 -> TelemetryAndUsbScreen(
                                liveMetrics = liveMetrics,
                                usbDevices = usbBridgeManager.listDevices(guestHasVhciHcd = false),
                                chargeLimitEnabled = chargeLimitEnabled,
                                onToggleChargeLimit = { enabled ->
                                    chargeLimitEnabled = enabled
                                    Toast.makeText(
                                        this@MainActivity,
                                        if (enabled) "已开启 80% 停充保护策略" else "已关闭停充保护",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                onRequestUsbPermission = { dev ->
                                    requestUsbDevicePermission(dev.busId)
                                },
                            )
                        }
                    }

                    // Consistent 3-Tab Morphing Obsidian Glass Dock (always visible on main pages)
                    MorphingGlassDock(
                        items = dockItems,
                        selectedIndex = selectedTab,
                        onSelect = { selectedTab = it },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding(),
                    )

                    // Dedicated Full-Screen Terminal Workspace (independent of bottom nav!)
                    if (showFullScreenTerminal) {
                        ImmersiveTerminalScreen(
                            bootState = bootState,
                            statusBanner = statusBanner,
                            renderFrame = renderFrame,
                            tabs = tabs,
                            activeTabId = activeTabId,
                            scrollOffset = scrollOffset,
                            onBackToCockpit = { showFullScreenTerminal = false },
                            onBootOrRestart = {
                                KestrelEngineService.dispatch(this@MainActivity, KestrelEngineService.ACTION_START_DESKTOP)
                                containerRuntime.bootAndAttachShell()
                            },
                            onCreateTab = { containerRuntime.createNewTab() },
                            onSwitchTab = { containerRuntime.switchTab(it) },
                            onCloseTab = { containerRuntime.closeTab(it) },
                            onScrollLines = { containerRuntime.scrollTerminal(it) },
                            onResetScroll = { containerRuntime.resetTerminalScroll() },
                            onPasteClipboard = {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val txt = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()
                                if (!txt.isNullOrEmpty()) {
                                    containerRuntime.sendRawBytes(txt.toByteArray(Charsets.UTF_8))
                                }
                            },
                            onCopyScreenText = { txt -> copyToClipboard("终端输出", txt) },
                            onOpenUrl = { url ->
                                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    .onFailure { Toast.makeText(this@MainActivity, "无法打开链接: $url", Toast.LENGTH_SHORT).show() }
                            },
                            onResizeGrid = { cols, rows -> containerRuntime.resizeTerminal(cols, rows) },
                            onSendRawBytes = { bytes -> containerRuntime.sendRawBytes(bytes) },
                        )
                    }

                    // Garcon Dynamic Linux App Drawer
                    if (showAppDrawerDialog) {
                        GarconAppDrawerDialog(
                            apps = discoveredApps,
                            onDismiss = { showAppDrawerDialog = false },
                            onLaunchApp = { app ->
                                showAppDrawerDialog = false
                                val targetDisplay = extDisplays.firstOrNull()?.displayId
                                val dm = resources.displayMetrics
                                val longSide = maxOf(dm.widthPixels, dm.heightPixels)
                                val shortSide = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1)
                                val isTablet = resources.configuration.smallestScreenWidthDp >= 600
                                val desktopH = if (targetDisplay != null || isTablet) 1080 else 720
                                val desktopW = if (targetDisplay != null) 1920 else (((desktopH * longSide) / shortSide) / 16) * 16
                                containerRuntime.launchOrInstallDesktop(desktopW, desktopH, scale = KestrelApp.instance.prefs.desktopScale) {
                                    DesktopActivity.launchOnDisplay(this@MainActivity, targetDisplay, launchCmd = app.execCmd)
                                }
                            },
                            onPinApp = { app ->
                                val ok = LinuxAppRegistry.pinAppToAndroidHomeScreen(this@MainActivity, app)
                                Toast.makeText(
                                    this@MainActivity,
                                    if (ok) "已请求将「${app.name}」固定到手机主屏" else "当前桌面不支持固定快捷方式",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        )
                    }

                    // Flagship Settings, Mirror Switcher, SSHD, Diagnostics & About
                    if (showSettingsDialog) {
                        KestrelSettingsDialog(
                            lanIp = lanIp,
                            sshdActive = sshdRunning || listeningPorts.contains(2222),
                            onDismiss = { showSettingsDialog = false },
                            onRequestBatteryWhitelist = { handleDoctorFix("request_ignore_battery_opt") },
                            onRequestStorageMount = { requestManageExternalStorage() },
                            onSelectAptMirror = { mirror ->
                                containerRuntime.applyAptMirror(mirror) { msg ->
                                    runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                }
                            },
                            onToggleSshd = { enabled ->
                                containerRuntime.setSshServerEnabled(enabled) { msg ->
                                    runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                }
                            },
                            onAddSshPubKey = { key ->
                                containerRuntime.appendSshAuthorizedKey(key) { msg ->
                                    runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                }
                            },
                            onCleanAptCache = {
                                containerRuntime.cleanAptCache { msg ->
                                    runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
                                }
                            },
                            onExportDiagnostics = {
                                val ok = DiagnosticsExporter.exportAndShare(this@MainActivity, containerRuntime.rootfsDir)
                                if (!ok) Toast.makeText(this@MainActivity, "导出诊断包失败", Toast.LENGTH_SHORT).show()
                            },
                            onResetKdeConfig = {
                                containerRuntime.resetKdeConfigKeepApps { msg ->
                                    runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
                                }
                            },
                            onFactoryResetKeepHome = {
                                containerRuntime.factoryResetKeepHome { msg ->
                                    runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() }
                                }
                            },
                            onOpenAbout = { showAboutPage = true },
                        )
                    }

                    // Dedicated Full-Screen About Kestrel & OTA Update Page
                    if (showAboutPage) {
                        KestrelAboutOverlay(
                            doctorReport = doctorReport,
                            onClose = { showAboutPage = false },
                            onCopyEnvSummary = { summary -> copyToClipboard("环境摘要", summary) },
                            onToast = { msg -> Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show() },
                        )
                    }

                    // 1st-Run Flagship Onboarding Overlay
                    if (showOnboarding) {
                        KestrelOnboardingOverlay(
                            doctorReport = doctorReport,
                            onRequestBatteryWhitelist = { handleDoctorFix("request_ignore_battery_opt") },
                            onRequestStorageMount = { requestManageExternalStorage() },
                            onComplete = {
                                KestrelApp.instance.prefs.onboardingCompleted = true
                                showOnboarding = false
                            },
                        )
                    }

                    // Raycast-Style Global Command Pod
                    if (showCommandPod) {
                        AlertDialog(
                            onDismissRequest = { showCommandPod = false },
                            containerColor = Color(0xFF0E1015),
                            title = { Text("快捷指令台", color = KestrelColors.Titanium, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val actions = listOf(
                                        "进入 Plasma 6 桌面" to { launchDesktopAction() },
                                        "新建终端标签页" to {
                                            showFullScreenTerminal = true
                                            if (tabs.isEmpty()) containerRuntime.bootAndAttachShell() else containerRuntime.createNewTab()
                                        },
                                        "无损截屏桌面到相册" to {
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                val saved = containerRuntime.saveLosslessScreenshotToGallery()
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        if (saved != null) "已保存至 Pictures/Kestrel/$saved" else "桌面未运行，无法截屏",
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                }
                                            }
                                            Unit
                                        },
                                        "复制 Remote-SSH 连接命令" to { copyToClipboard("SSH", "ssh root@$lanIp -p 2222") },
                                        "开启通知栏无线调试配对" to { startZeroLeaveWirelessPairing() },
                                    )
                                    actions.forEach { (label, fn) ->
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color(0xFF151922))
                                                .clickable {
                                                    showCommandPod = false
                                                    fn()
                                                }
                                                .padding(horizontal = 14.dp, vertical = 12.dp),
                                        ) {
                                            Text(label, fontSize = 13.5.sp, color = KestrelColors.Titanium)
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { showCommandPod = false }) { Text("关闭", color = KestrelColors.Steel) }
                            },
                        )
                    }

                    if (showCompatDialog) {
                        val preview = remember(doctorReport) {
                            dev.kestrel.linux.system.KestrelCompatReporter.buildPreview(this@MainActivity, doctorReport)
                        }
                        KestrelCompatReportDialog(
                            preview = preview,
                            onAccept = {
                                lifecycleScope.launch {
                                    val (ok, msg) = dev.kestrel.linux.system.KestrelCompatReporter.submit(preview)
                                    if (ok) {
                                        KestrelApp.instance.prefs.compatReportPrompted = true
                                    }
                                    showCompatDialog = false
                                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                }
                            },
                            onDecline = {
                                KestrelApp.instance.prefs.compatReportPrompted = true
                                showCompatDialog = false
                            },
                            onDismissLater = {
                                showCompatDialog = false
                            },
                        )
                    }

                    if (showPureSplash) {
                        KestrelPureOledSplashOverlay(
                            onFinished = { showPureSplash = false },
                        )
                    }
                }
            }
        }
    }

    private fun startZeroLeaveWirelessPairing() {
        wirelessAdbManager.startDiscovery()
        WirelessPairingReceiver.showSearchingNotification(this)
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }.onFailure {
            Toast.makeText(this, "请打开系统「开发者选项 → 无线调试 → 使用配对码配对设备」", Toast.LENGTH_LONG).show()
        }
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "已复制 $label", Toast.LENGTH_SHORT).show()
    }

    private fun exportFileToDownloads(file: File) {
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Kestrel")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
                contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
                }
                true
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "已导出至 Download/Kestrel/${file.name}" else "导出失败",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun requestUsbDevicePermission(busId: String) {
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val device = mgr.deviceList.values.firstOrNull { it.deviceName == busId } ?: return
        if (mgr.hasPermission(device)) {
            Toast.makeText(this, "外设已授权，可桥接至 Debian 13", Toast.LENGTH_SHORT).show()
        } else {
            val pi = PendingIntent.getBroadcast(
                this,
                0,
                Intent("dev.kestrel.linux.USB_PERMISSION"),
                PendingIntent.FLAG_IMMUTABLE,
            )
            mgr.requestPermission(device, pi)
        }
    }

    private fun resolveLanIpv4(): String {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress ?: "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }

    private fun handleDoctorFix(action: String, onDoneRefresh: () -> Unit = {}) {
        when (action) {
            "request_ignore_battery_opt" -> {
                runCatching {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
            "open_wireless_adb_wizard" -> {
                startZeroLeaveWirelessPairing()
            }
            "disable_phantom_process_killer", "grant_avf_via_adb" -> {
                val alreadyPaired = KestrelApp.instance.prefs.wirelessAdbPaired ||
                    File(containerRuntime.homeDir, ".android/adbkey").exists()
                if (!alreadyPaired) {
                    startZeroLeaveWirelessPairing()
                    return
                }
                val cmds = if (action == "grant_avf_via_adb") {
                    WirelessAdbManager.avfGrantCommands(packageName)
                } else {
                    listOf(
                        "device_config set_sync_disabled_for_tests persistent",
                        "device_config put activity_manager max_phantom_processes 2147483647",
                        "settings put global settings_enable_monitor_phantom_procs 0",
                    )
                }
                val label = if (action == "grant_avf_via_adb") "AVF 虚拟机权限" else "后台子进程限制（PPK）"
                Toast.makeText(this, "正在通过已配对的无线 ADB 解除 $label...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch(Dispatchers.IO) {
                    if (wirelessAdbManager.connectEndpoint.value == null) {
                        wirelessAdbManager.startDiscovery()
                        repeat(20) {
                            if (wirelessAdbManager.connectEndpoint.value != null) return@repeat
                            delay(150L)
                        }
                    }
                    val ep = wirelessAdbManager.connectEndpoint.value
                    if (ep == null) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@MainActivity,
                                "未发现无线调试连接端口：请先在「开发者选项」开启「无线调试」开关后再点修复",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        return@launch
                    }
                    val (ok, msg) = runWirelessAdbShellCommands(ep.host, ep.port, cmds, label)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        if (ok) onDoneRefresh()
                    }
                }
            }
            else -> Toast.makeText(this, "正在执行修复: $action", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runWirelessAdbShellCommands(
        host: String,
        port: Int,
        shellCommands: List<String>,
        label: String,
    ): Pair<Boolean, String> {
        val adbInGuest = File(containerRuntime.rootfsDir, "usr/bin/adb")
        if (!adbInGuest.exists()) {
            return false to "容器内尚未安装 adb 工具"
        }
        val prootBin = File(applicationInfo.nativeLibraryDir, "libproot.so")
        val loaderPath = File(applicationInfo.nativeLibraryDir, "libproot_loader.so")
        val tmpDir = File(filesDir, "instances/default/tmp").apply { mkdirs() }
        val joined = shellCommands.joinToString("; ")
        val script = "/usr/bin/adb connect $host:$port && /usr/bin/adb -s $host:$port shell \"$joined\""
        val args = mutableListOf(
            prootBin.absolutePath,
            "--link2symlink",
            "-0",
            "-r", containerRuntime.rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/system",
            "-b", "/apex",
            "-b", "${containerRuntime.homeDir.absolutePath}:/home",
            "-w", "/home",
            "/bin/bash",
            "-c",
            script,
        )
        return runCatching {
            val proc = ProcessBuilder(args).apply {
                environment().apply {
                    put("HOME", "/home")
                    put("USER", "root")
                    put("PATH", "/usr/local/bin:/usr/bin:/bin")
                    put("LD_LIBRARY_PATH", applicationInfo.nativeLibraryDir)
                    put("PROOT_TMP_DIR", tmpDir.absolutePath)
                    put("PROOT_NO_SECCOMP", "1")
                    put("ANDROID_ADB_SERVER_PORT", "5038")
                    if (loaderPath.exists()) put("PROOT_LOADER", loaderPath.absolutePath)
                }
                redirectErrorStream(true)
            }.start()
            runCatching { proc.outputStream.close() }
            val finished = proc.waitFor(18, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                return false to "无线 ADB 连接超时，请确认无线调试已开启"
            }
            val out = runCatching { proc.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
            val rc = proc.exitValue()
            if (rc == 0 && !out.contains("failed to connect", ignoreCase = true)) {
                true to "✓ 已成功修复 $label"
            } else {
                false to (out.lineSequence().lastOrNull { it.isNotBlank() }?.take(80) ?: "执行失败 (rc=$rc)")
            }
        }.getOrElse { e ->
            false to "无线 ADB 执行异常: ${e.message}"
        }
    }

    private fun requestManageExternalStorage() {
        runCatching {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    override fun onDestroy() {
        // Container runtime & host event bridge live in KestrelApp singleton — never killed on Activity destroy!
        wirelessAdbManager.stopDiscovery()
        super.onDestroy()
    }
}
