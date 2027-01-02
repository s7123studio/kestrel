package dev.kestrel.linux.runtime

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import dev.kestrel.linux.bridge.KestrelNativeBridge
import dev.kestrel.linux.bridge.SnapshotItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class ContainerBootState {
    IDLE,
    EXTRACTING_ROOTFS,
    READY,
    ERROR,
}

enum class DesktopSetupState {
    IDLE,
    PREPARING_ROOTFS,
    INSTALLING_DESKTOP,
    STARTING_DESKTOP,
}

enum class PerformanceProfile {
    ECO,
    BALANCED,
    BOOST,
}

data class TerminalTabInfo(
    val id: Int,
    val title: String,
    val ptySessionId: Int,
    val termHandle: Long,
    var readerJob: Job? = null,
)

/**
 * Tier 2 Debian 13 (Trixie, ARM64) Real Runtime & Native Rust PTY Controller:
 * - Real `/dev/ptmx` PTY + `TIOCSWINSZ` dynamic resize for full-screen `nano`, `vim`, `htop`, `tmux`
 * - Zero-JSON 24-bit TrueColor `IntArray` frame emission directly from Rust `kestrel-term-core`
 * - Binds `/linkerconfig` to keep `kctl` output spotless
 * - Real on-device snapshots & "Reset OS (Keep /home)"
 */
class KestrelContainerRuntime(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val instanceDir = File(context.filesDir, "instances/default")
    val rootfsDir = File(instanceDir, "rootfs")
    val homeDir = File(instanceDir, "home")
    private val snapshotsDir = File(instanceDir, "snapshots")
    private val tmpDir = File(instanceDir, "tmp")
    val fbDir = File(tmpDir, "fb")

    private val _bootState = MutableStateFlow(ContainerBootState.IDLE)
    val bootState: StateFlow<ContainerBootState> = _bootState.asStateFlow()

    private val _renderFrame = MutableStateFlow<IntArray?>(null)
    val renderFrame: StateFlow<IntArray?> = _renderFrame.asStateFlow()

    private val _statusBanner = MutableStateFlow("Debian 13 · 未启动")
    val statusBanner: StateFlow<String> = _statusBanner.asStateFlow()

    private val _snapshots = MutableStateFlow<List<SnapshotItem>>(emptyList())
    val snapshots: StateFlow<List<SnapshotItem>> = _snapshots.asStateFlow()

    private val _tabs = MutableStateFlow<List<TerminalTabInfo>>(emptyList())
    val tabs: StateFlow<List<TerminalTabInfo>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow(0)
    val activeTabId: StateFlow<Int> = _activeTabId.asStateFlow()

    private val _scrollOffset = MutableStateFlow(0)
    val scrollOffset: StateFlow<Int> = _scrollOffset.asStateFlow()

    private val _performanceProfile = MutableStateFlow(PerformanceProfile.BALANCED)
    val performanceProfile: StateFlow<PerformanceProfile> = _performanceProfile.asStateFlow()

    private val _proxyEnabled = MutableStateFlow(false)
    val proxyEnabled: StateFlow<Boolean> = _proxyEnabled.asStateFlow()

    private val _proxyEndpoint = MutableStateFlow("127.0.0.1:10808")
    val proxyEndpoint: StateFlow<String> = _proxyEndpoint.asStateFlow()

    private val _sshdRunning = MutableStateFlow(false)
    val sshdRunning: StateFlow<Boolean> = _sshdRunning.asStateFlow()

    private val _desktopSetupState = MutableStateFlow(DesktopSetupState.IDLE)
    val desktopSetupState: StateFlow<DesktopSetupState> = _desktopSetupState.asStateFlow()

    private val _desktopSetupHint = MutableStateFlow("")
    val desktopSetupHint: StateFlow<String> = _desktopSetupHint.asStateFlow()

    private val _isUsingRootChroot = MutableStateFlow(false)
    val isUsingRootChroot: StateFlow<Boolean> = _isUsingRootChroot.asStateFlow()

    @Volatile
    private var cachedRootVerified: Boolean? = null

    fun hasSuBinary(): Boolean =
        listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
            .any { File(it).exists() }

    fun hasVerifiedRoot(forceRecheck: Boolean = false): Boolean {
        if (!forceRecheck) cachedRootVerified?.let { return it }
        if (!hasSuBinary()) {
            cachedRootVerified = false
            return false
        }
        val ok = runCatching {
            val proc = ProcessBuilder("su", "-c", "id -u")
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.inputStream.bufferedReader().readText().trim() == "0"
            }
        }.getOrDefault(false)
        cachedRootVerified = ok
        return ok
    }

    private fun resolveUseRootChroot(): Boolean {
        val pref = dev.kestrel.linux.KestrelApp.instance.prefs.runtimeBackend
        return when (pref) {
            "proot" -> false
            "chroot" -> hasVerifiedRoot()
            else -> hasVerifiedRoot()
        }
    }

    private fun ensureChrootBindMounts(): Boolean {
        if (!hasVerifiedRoot()) return false
        val root = rootfsDir.absolutePath
        val shmHost = File(tmpDir, "shm").apply { mkdirs() }.absolutePath
        val hostRunDir = File(context.filesDir, "kestrel-runtime/run").apply { mkdirs() }.absolutePath
        val sysBatDir = File(hostRunDir, "sys_battery").apply { mkdirs() }.absolutePath
        val androidMounts = buildString {
            if (Environment.isExternalStorageManager()) {
                val ext = Environment.getExternalStorageDirectory()
                listOf("Download", "Documents", "Pictures").forEach { sub ->
                    val dir = File(ext, sub)
                    if (dir.exists() && dir.isDirectory) {
                        append(
                            "mkdir -p '$root/mnt/android/$sub'; " +
                                "mountpoint -q '$root/mnt/android/$sub' || mount --bind '${dir.absolutePath}' '$root/mnt/android/$sub'; ",
                        )
                    }
                }
            }
        }
        val script = """
            set -e
            R='$root'
            mkdir -p "${'$'}R/dev" "${'$'}R/dev/pts" "${'$'}R/dev/shm" "${'$'}R/proc" "${'$'}R/sys" \
                     "${'$'}R/home" "${'$'}R/run/kestrel/fb" "${'$'}R/run/kestrel/host" "${'$'}R/kestrel-bin"
            mountpoint -q "${'$'}R/proc" || mount -t proc proc "${'$'}R/proc"
            mountpoint -q "${'$'}R/sys" || mount -t sysfs sysfs "${'$'}R/sys"
            mountpoint -q "${'$'}R/dev" || mount --bind /dev "${'$'}R/dev"
            mountpoint -q "${'$'}R/dev/pts" || mount --bind /dev/pts "${'$'}R/dev/pts"
            mountpoint -q "${'$'}R/dev/shm" || mount --bind '$shmHost' "${'$'}R/dev/shm"
            mountpoint -q "${'$'}R/home" || mount --bind '${homeDir.absolutePath}' "${'$'}R/home"
            mountpoint -q "${'$'}R/run/kestrel/fb" || mount --bind '${fbDir.absolutePath}' "${'$'}R/run/kestrel/fb"
            mountpoint -q "${'$'}R/run/kestrel/host" || mount --bind '$hostRunDir' "${'$'}R/run/kestrel/host"
            mountpoint -q "${'$'}R/kestrel-bin" || mount --bind '${context.applicationInfo.nativeLibraryDir}' "${'$'}R/kestrel-bin"
            mkdir -p "${'$'}R/sys/class/power_supply/BAT0" 2>/dev/null || true
            mountpoint -q "${'$'}R/sys/class/power_supply/BAT0" || mount --bind '$sysBatDir' "${'$'}R/sys/class/power_supply/BAT0" 2>/dev/null || true
            $androidMounts
            chroot "${'$'}R" /bin/true
        """.trimIndent()
        return runCatching {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(4000, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
    }

    private var nextTabId = 1

    private val termLock = Any()
    private var guestdProcess: Process? = null
    private var desktopProotProcess: Process? = null
    private var sshdProotProcess: Process? = null
    private var ptySessionId: Int = -1
    private var termHandle: Long = 0L
    private var readerJob: Job? = null
    private val desktopLaunching = java.util.concurrent.atomic.AtomicBoolean(false)
    private val desktopInstalling = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var pendingPostBootCommand: String? = null

    @Volatile
    private var currentCols: Int = 54
    @Volatile
    private var currentRows: Int = 28

    init {
        refreshSnapshots()
    }

    private fun nativeBin(name: String): File = File(context.applicationInfo.nativeLibraryDir, name)

    private fun feedLocalMessage(msg: String) {
        synchronized(termLock) {
            if (termHandle == 0L) {
                termHandle = KestrelNativeBridge.termCreate(currentCols, currentRows)
            }
            KestrelNativeBridge.termFeed(termHandle, msg.toByteArray(Charsets.UTF_8))
            _renderFrame.value = KestrelNativeBridge.termRenderFrame(termHandle)
        }
    }

    fun resizeTerminal(cols: Int, rows: Int) {
        val c = cols.coerceIn(24, 240)
        val r = rows.coerceIn(8, 120)
        if (c == currentCols && r == currentRows) return
        currentCols = c
        currentRows = r
        scope.launch(Dispatchers.IO) {
            synchronized(termLock) {
                if (termHandle != 0L) {
                    KestrelNativeBridge.termResize(termHandle, c, r)
                    _renderFrame.value = KestrelNativeBridge.termRenderFrame(termHandle)
                }
                if (ptySessionId > 0) {
                    KestrelNativeBridge.ptyResize(ptySessionId, c, r)
                }
            }
        }
    }

    fun isRootfsInstalled(): Boolean =
        File(rootfsDir, "etc/os-release").exists() &&
            File(rootfsDir, "usr/bin/apt-get").exists()

    fun bootAndAttachShell() {
        if (_bootState.value == ContainerBootState.EXTRACTING_ROOTFS) return
        scope.launch(Dispatchers.IO) {
            try {
                _bootState.value = ContainerBootState.EXTRACTING_ROOTFS
                if (!desktopInstalling.get()) {
                    _desktopSetupState.value = DesktopSetupState.PREPARING_ROOTFS
                    _desktopSetupHint.value = "正在初始化 Debian 13 基础环境..."
                }
                _statusBanner.value = "正在初始化 Debian 13..."
                rootfsDir.mkdirs()
                homeDir.mkdirs()
                snapshotsDir.mkdirs()
                tmpDir.mkdirs()
                fbDir.mkdirs()

                val prootBin = nativeBin("libproot.so")
                val guestdBin = nativeBin("libkestrel_guestd.so")
                val kctlBin = nativeBin("libkctl.so")

                feedLocalMessage("\u001B[1;38;2;255;90;54m▶ KESTREL 红隼\u001B[0m \u001B[38;2;140;149;164mDebian 13 (Trixie, ARM64)\u001B[0m\r\n")
                startGuestDaemonIfNeeded(guestdBin)

                if (!isRootfsInstalled()) {
                    extractBundledRootfsIfPresent()
                }
                if (!isRootfsInstalled()) {
                    throw IllegalStateException("Debian 13 基础镜像未就绪，请检查网络连接后重试")
                }

                ensureRootfsConfig(kctlBin)
                launchNativePtyShell(prootBin)
                refreshSnapshots()
                if (!desktopInstalling.get()) {
                    _desktopSetupState.value = DesktopSetupState.IDLE
                    _desktopSetupHint.value = ""
                }
            } catch (e: Throwable) {
                pendingPostBootCommand = null
                _bootState.value = ContainerBootState.ERROR
                _statusBanner.value = "初始化失败: ${e.message}"
                if (!desktopInstalling.get()) {
                    _desktopSetupState.value = DesktopSetupState.IDLE
                    _desktopSetupHint.value = ""
                }
                feedLocalMessage("\u001B[1;31m[ERROR]\u001B[0m ${e.message ?: e.javaClass.simpleName}\r\n")
            }
        }
    }

    private fun startGuestDaemonIfNeeded(guestdBin: File) {
        if (guestdProcess?.isAlive == true) return
        if (!guestdBin.exists()) return
        val pb = ProcessBuilder(
            guestdBin.absolutePath,
            "--listen", "127.0.0.1:47291",
            "--saf-root", homeDir.absolutePath,
            "--supervise-plasma",
        ).redirectErrorStream(true)
        guestdProcess = pb.start()
        feedLocalMessage("\u001B[38;2;46;229;157m●\u001B[0m kestrel-guestd 在线 (127.0.0.1:47291)\r\n")
    }

    private fun extractBundledRootfsIfPresent() {
        val assetTar = "debian13-trixie-arm64-base.tgz"
        val hasAsset = runCatching { context.assets.list("")?.contains(assetTar) == true }.getOrDefault(false)
        val stagedTar = File(instanceDir, assetTar)

        if (!stagedTar.exists() && hasAsset) {
            _statusBanner.value = "正在提取预置 Debian 13 镜像..."
            _desktopSetupHint.value = "正在提取预置 Debian 13 镜像..."
            feedLocalMessage("  提取预置 Debian 13 基础镜像...\r\n")
            context.assets.open(assetTar).use { input ->
                stagedTar.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
            }
        }

        if (!stagedTar.exists()) {
            // Dual-line auto-fallback: fast China mirror first, GitHub Releases fallback
            val downloadUrls = listOf(
                "https://kestrel.s7123.xyz/releases/download/latest/$assetTar",
                "https://github.com/s7123studio/kestrel/releases/latest/download/$assetTar",
            )
            val partFile = File(instanceDir, "$assetTar.part")
            partFile.delete()
            _statusBanner.value = "正在下载 Debian 13 基础镜像..."
            _desktopSetupHint.value = "正在下载 Debian 13 基础镜像..."
            feedLocalMessage("  正在下载 Debian 13 (Trixie, ARM64) 基础镜像...\r\n")
            var lastErr: Throwable? = null
            var downloadedOk = false
            for (downloadUrl in downloadUrls) {
                try {
                    partFile.delete()
                    val conn = (java.net.URL(downloadUrl).openConnection() as java.net.HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 8_000
                        readTimeout = 45_000
                        setRequestProperty("User-Agent", "Kestrel-Android/1.0")
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        conn.disconnect()
                        throw IllegalStateException("镜像下载失败 (HTTP $code)")
                    }
                    val totalBytes = conn.contentLengthLong
                    var downloaded = 0L
                    var lastPct = -1
                    conn.inputStream.use { input ->
                        partFile.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                downloaded += n
                                if (totalBytes > 0) {
                                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                    if (pct >= lastPct + 10 || pct == 100) {
                                        lastPct = pct
                                        val mb = downloaded / (1024 * 1024)
                                        val totalMb = totalBytes / (1024 * 1024)
                                        _statusBanner.value = "下载 Debian 13 镜像 $pct% (${mb}/${totalMb} MB)"
                                        _desktopSetupHint.value = "下载系统镜像 $pct%..."
                                        feedLocalMessage("  下载进度: $pct% (${mb}/${totalMb} MB)\r\n")
                                    }
                                }
                            }
                        }
                    }
                    if (!partFile.renameTo(stagedTar)) {
                        partFile.copyTo(stagedTar, overwrite = true)
                        partFile.delete()
                    }
                    feedLocalMessage("\u001B[38;2;46;229;157m✓\u001B[0m Debian 13 镜像下载完成\r\n")
                    downloadedOk = true
                    break
                } catch (e: Throwable) {
                    partFile.delete()
                    lastErr = e
                }
            }
            if (!downloadedOk) {
                throw IllegalStateException("无法获取 Debian 13 基础镜像: ${lastErr?.message ?: "网络异常"}", lastErr)
            }
        }

        if (stagedTar.exists()) {
            _statusBanner.value = "正在解压 Debian 13 根文件系统..."
            _desktopSetupHint.value = "正在解压 Debian 13 系统..."
            feedLocalMessage("  首次解压 Debian 13 (Trixie, ARM64) 根文件系统...\r\n")
            val p = ProcessBuilder(
                "/system/bin/tar",
                "-xzf",
                stagedTar.absolutePath,
                "-C",
                rootfsDir.absolutePath,
                "--no-same-owner",
                "--exclude=./dev/*",
                "--exclude=dev/*",
            ).redirectErrorStream(true).start()
            val tarOut = p.inputStream.bufferedReader().readText()
            val rc = p.waitFor()
            if (rc != 0 && !isRootfsInstalled()) {
                stagedTar.delete()
                throw IllegalStateException("Debian 13 解压失败 (exit $rc): ${tarOut.take(180)}")
            }
            feedLocalMessage("\u001B[38;2;46;229;157m✓\u001B[0m Debian 13 解压完成\r\n")
            stagedTar.delete()
        }
    }

    fun setPerformanceProfile(profile: PerformanceProfile) {
        if (_performanceProfile.value == profile) return
        _performanceProfile.value = profile
        scope.launch(Dispatchers.IO) {
            runCatching { dev.kestrel.linux.KestrelApp.instance.writeHostStatusJson() }
        }
    }

    fun scrollTerminal(deltaLines: Int) {
        synchronized(termLock) {
            if (termHandle != 0L) {
                _scrollOffset.value = KestrelNativeBridge.termScroll(termHandle, deltaLines)
                _renderFrame.value = KestrelNativeBridge.termRenderFrame(termHandle)
            }
        }
    }

    fun resetTerminalScroll() {
        synchronized(termLock) {
            if (termHandle != 0L && _scrollOffset.value != 0) {
                KestrelNativeBridge.termResetScroll(termHandle)
                _scrollOffset.value = 0
                _renderFrame.value = KestrelNativeBridge.termRenderFrame(termHandle)
            }
        }
    }

    fun createNewTab() {
        scope.launch(Dispatchers.IO) {
            if (!File(rootfsDir, "etc/os-release").exists()) {
                bootAndAttachShell()
                return@launch
            }
            val prootBin = nativeBin("libproot.so")
            val tab = spawnPtyTab(prootBin, "终端 ${nextTabId}")
            if (tab != null) {
                synchronized(termLock) {
                    _tabs.value = _tabs.value + tab
                    activateTabLocked(tab)
                }
            }
        }
    }

    fun switchTab(tabId: Int) {
        synchronized(termLock) {
            val target = _tabs.value.firstOrNull { it.id == tabId } ?: return
            activateTabLocked(target)
        }
    }

    fun closeTab(tabId: Int) {
        synchronized(termLock) {
            val list = _tabs.value
            if (list.size <= 1) return
            val target = list.firstOrNull { it.id == tabId } ?: return
            target.readerJob?.cancel()
            if (target.ptySessionId > 0) KestrelNativeBridge.ptyClose(target.ptySessionId)
            if (target.termHandle != 0L) KestrelNativeBridge.termDestroy(target.termHandle)
            val remaining = list.filterNot { it.id == tabId }
            _tabs.value = remaining
            if (_activeTabId.value == tabId) {
                remaining.lastOrNull()?.let { activateTabLocked(it) }
            }
        }
    }

    private fun activateTabLocked(tab: TerminalTabInfo) {
        _activeTabId.value = tab.id
        ptySessionId = tab.ptySessionId
        termHandle = tab.termHandle
        _scrollOffset.value = 0
        KestrelNativeBridge.termResize(tab.termHandle, currentCols, currentRows)
        KestrelNativeBridge.ptyResize(tab.ptySessionId, currentCols, currentRows)
        _renderFrame.value = KestrelNativeBridge.termRenderFrame(tab.termHandle)
        _statusBanner.value = "Debian 13 · ${tab.title} · ${currentCols}×${currentRows}"
    }

    fun applyNetworkProxy(enabled: Boolean, hostPort: String) {
        val clean = hostPort.trim().ifBlank { "127.0.0.1:10808" }
        _proxyEnabled.value = enabled
        _proxyEndpoint.value = clean
        scope.launch(Dispatchers.IO) {
            writeProxyAndFirefoxConfigs()
        }
    }

    fun captureDesktopPreviewBitmap(maxW: Int = 480, maxH: Int = 240): Bitmap? {
        if (!isDesktopRunning()) return null
        val shmPath = File(fbDir, "Xvfb_screen0").absolutePath
        val raw = KestrelNativeBridge.captureShmArgb(shmPath, maxW, maxH) ?: return null
        if (raw.size < 3) return null
        val w = raw[0]
        val h = raw[1]
        if (w <= 0 || h <= 0 || raw.size < 2 + w * h) return null
        return Bitmap.createBitmap(raw, 2, w, w, h, Bitmap.Config.ARGB_8888)
    }

    fun saveLosslessScreenshotToGallery(): String? {
        val shmPath = File(fbDir, "Xvfb_screen0").absolutePath
        val raw = KestrelNativeBridge.captureShmArgb(shmPath, 0, 0) ?: return null
        if (raw.size < 3) return null
        val w = raw[0]
        val h = raw[1]
        if (w <= 0 || h <= 0 || raw.size < 2 + w * h) return null
        val bmp = Bitmap.createBitmap(raw, 2, w, w, h, Bitmap.Config.ARGB_8888)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "Kestrel_${ts}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Kestrel")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        context.contentResolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
        return name
    }

    private fun resolveActiveAndroidDns(): List<String> {
        val out = mutableListOf<String>()
        // Put Android's active Wi-Fi/5G IPv4 DNS FIRST (crucial on carriers/regions like Xinjiang
        // where external UDP:53 to public resolvers can be rate-limited or blocked),
        // then append fast domestic Anycast fallbacks (glibc MAXNS = 3).
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val lp = if (net != null) cm.getLinkProperties(net) else null
            lp?.dnsServers?.forEach { addr ->
                val ip = addr.hostAddress
                if (!ip.isNullOrBlank() && !ip.contains(':') && !ip.startsWith("127.") && !out.contains(ip)) {
                    out.add(ip)
                }
            }
        }
        // Keep at most 1 carrier/router DNS + 2 reliable public Anycast DNS so fallback always works
        val activeFirst = out.take(1).toMutableList()
        for (fallback in listOf("223.5.5.5", "119.29.29.29", "114.114.114.114")) {
            if (activeFirst.size >= 3) break
            if (!activeFirst.contains(fallback)) activeFirst.add(fallback)
        }
        return activeFirst
    }

    private fun writeResolvAndAptNetConfig() {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        val resolvFile = File(etcDir, "resolv.conf")
        runCatching {
            if (java.nio.file.Files.isSymbolicLink(resolvFile.toPath())) {
                resolvFile.delete()
            }
        }
        val dnsLines = "options timeout:2 attempts:2\n" + resolveActiveAndroidDns().joinToString("\n") { "nameserver $it" } + "\n"
        resolvFile.writeText(dnsLines)
        resolvFile.setReadable(true, false)

        val aptConfD = File(etcDir, "apt/apt.conf.d").apply { mkdirs() }
        val netConf = File(aptConfD, "99kestrel-net")
        netConf.writeText(
            """
            APT::Sandbox::User "root";
            Acquire::ForceIPv4 "true";
            Acquire::Retries "3";
            Acquire::http::Timeout "15";
            Acquire::https::Timeout "15";
            Acquire::http::Pipeline-Depth "5";
            """.trimIndent() + "\n",
        )
        netConf.setReadable(true, false)
    }

    private data class LinuxLocaleSpec(
        val locale: String,
        val language: String,
        val chromiumLang: String,
    )

    /** Resolves Linux & KDE Plasma 6 default locale from the App's active Android locale. */
    private fun resolveHostLinuxLocale(): LinuxLocaleSpec {
        val loc = runCatching { context.resources.configuration.locales[0] }.getOrNull() ?: Locale.getDefault()
        val lang = loc.language.lowercase(Locale.US)
        val country = loc.country.uppercase(Locale.US)
        val script = loc.script
        return when {
            lang == "zh" && (country in setOf("TW", "HK", "MO") || script.equals("Hant", ignoreCase = true)) ->
                LinuxLocaleSpec("zh_TW.UTF-8", "zh_TW:zh", "zh-TW")
            lang == "zh" ->
                LinuxLocaleSpec("zh_CN.UTF-8", "zh_CN:zh", "zh-CN")
            lang == "ja" ->
                LinuxLocaleSpec("ja_JP.UTF-8", "ja:en_US", "ja")
            lang == "ko" ->
                LinuxLocaleSpec("ko_KR.UTF-8", "ko:en_US", "ko")
            lang == "de" ->
                LinuxLocaleSpec("de_DE.UTF-8", "de:en_US", "de")
            lang == "fr" ->
                LinuxLocaleSpec("fr_FR.UTF-8", "fr:en_US", "fr")
            lang == "es" ->
                LinuxLocaleSpec("es_ES.UTF-8", "es:en_US", "es")
            lang == "ru" ->
                LinuxLocaleSpec("ru_RU.UTF-8", "ru:en_US", "ru")
            else ->
                LinuxLocaleSpec("en_US.UTF-8", "en_US:en", "en-US")
        }
    }

    private fun writeProxyAndFirefoxConfigs() {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        val profileD = File(etcDir, "profile.d").apply { mkdirs() }
        val aptConfD = File(etcDir, "apt/apt.conf.d").apply { mkdirs() }
        val enabled = _proxyEnabled.value
        val ep = _proxyEndpoint.value
        val host = ep.substringBefore(":").ifBlank { "127.0.0.1" }
        val port = ep.substringAfter(":", "10808").toIntOrNull() ?: 10808

        if (enabled) {
            File(profileD, "kestrel-proxy.sh").writeText(
                "export http_proxy=\"http://$host:$port\"\n" +
                    "export https_proxy=\"http://$host:$port\"\n" +
                    "export all_proxy=\"http://$host:$port\"\n" +
                    "export HTTP_PROXY=\"http://$host:$port\"\n" +
                    "export HTTPS_PROXY=\"http://$host:$port\"\n" +
                    "export no_proxy=\"127.0.0.1,localhost\"\n",
            )
            File(aptConfD, "99kestrel-proxy").writeText(
                "Acquire::http::Proxy \"http://$host:$port/\";\n" +
                    "Acquire::https::Proxy \"http://$host:$port/\";\n",
            )
        } else {
            File(profileD, "kestrel-proxy.sh").delete()
            File(aptConfD, "99kestrel-proxy").delete()
        }

        // Write Chromium PRoot wrapper (/usr/local/bin/chromium) with writable TMPDIR, clean flags (no unsupported --disable-gpu-sandbox banner), & proxy sync
        val proxyFlag = if (enabled) "--proxy-server=\"http://$host:$port\"" else ""
        val hostLocale = resolveHostLinuxLocale()
        val usrLocalBinChr = File(rootfsDir, "usr/local/bin").apply { mkdirs() }
        File(usrLocalBinChr, "chromium").apply {
            writeText(
                """
                #!/bin/bash
                export TMPDIR="${'$'}{HOME:-/home}/.cache/kestrel-tmp"
                mkdir -p "${'$'}TMPDIR"
                export LIBGL_ALWAYS_SOFTWARE=1
                unset MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER
                exec /usr/bin/chromium --no-sandbox --disable-dev-shm-usage --no-first-run --test-type --lang=${hostLocale.chromiumLang} $proxyFlag "${'$'}@"
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        // High-priority XDG override (/usr/local/share/applications/chromium.desktop) works even on fresh installs
        // before apt-get installs chromium, and survives apt upgrades without being overwritten.
        val localAppsDir = File(rootfsDir, "usr/local/share/applications").apply { mkdirs() }
        File(localAppsDir, "chromium.desktop").apply {
            writeText(
                """
                [Desktop Entry]
                Version=1.0
                Name=Chromium Web Browser
                Name[zh_CN]=Chromium 浏览器
                GenericName=Web Browser
                GenericName[zh_CN]=网页浏览器
                Comment=Access the Internet
                Comment[zh_CN]=访问互联网
                Exec=/usr/local/bin/chromium %U
                Terminal=false
                X-MultipleArgs=false
                Type=Application
                Icon=chromium
                Categories=Network;WebBrowser;
                MimeType=text/html;text/xml;application/xhtml_xml;x-scheme-handler/http;x-scheme-handler/https;
                StartupNotify=true
                """.trimIndent() + "\n",
            )
            setReadable(true, false)
        }
        val chrDesktop = File(rootfsDir, "usr/share/applications/chromium.desktop")
        if (chrDesktop.exists()) {
            runCatching {
                val orig = chrDesktop.readText()
                val patched = orig
                    .replace("Exec=/usr/bin/chromium", "Exec=/usr/local/bin/chromium")
                    .replace("Exec=chromium", "Exec=/usr/local/bin/chromium")
                if (patched != orig) chrDesktop.writeText(patched)
            }
        }
    }

    private fun ensureRootfsConfig(kctlBin: File) {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        writeResolvAndAptNetConfig()
        File(etcDir, "hosts").apply {
            writeText("127.0.0.1 localhost kestrel\n")
            setReadable(true, false)
        }
        // Prefer IPv4 in glibc getaddrinfo so browsers, apt & curl never stall on unreachable IPv6 routes
        File(etcDir, "gai.conf").apply {
            writeText("precedence ::ffff:0:0/96  100\n")
            setReadable(true, false)
        }

        // Sync host timezone -> Debian /etc/timezone & /etc/localtime (fixes UTC vs CST taskbar clock!)
        val tzId = TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" }
        File(etcDir, "timezone").writeText("$tzId\n")
        val zoneSrc = File(rootfsDir, "usr/share/zoneinfo/$tzId")
        if (zoneSrc.exists() && zoneSrc.isFile) {
            runCatching { zoneSrc.copyTo(File(etcDir, "localtime"), overwrite = true) }
        }

        // Sync App active language -> Debian /etc/default/locale & KDE Plasma 6 plasma-localerc
        val hostLocale = resolveHostLinuxLocale()
        val etcDefault = File(etcDir, "default").apply { mkdirs() }
        File(etcDefault, "locale").apply {
            writeText("LANG=${hostLocale.locale}\nLANGUAGE=${hostLocale.language}\n")
            setReadable(true, false)
        }
        val xdgKestrelDir = File(etcDir, "xdg/kestrel").apply { mkdirs() }
        val plasmaLocaleBody = """
            [Formats]
            LANG=${hostLocale.locale}

            [Translations]
            LANGUAGE=${hostLocale.language}
        """.trimIndent() + "\n"
        File(xdgKestrelDir, "plasma-localerc").apply {
            writeText(plasmaLocaleBody)
            setReadable(true, false)
        }
        // Only seed user's ~/.config/plasma-localerc on first run so manual KDE language changes are always preserved
        val userPlasmaLocale = File(homeDir, ".config/plasma-localerc")
        if (!userPlasmaLocale.exists()) {
            userPlasmaLocale.parentFile?.mkdirs()
            userPlasmaLocale.writeText(plasmaLocaleBody)
        }

        // Auto-configure fastest reachable Debian 13 APT mirror on first boot
        val aptMarker = File(etcDir, "kestrel-apt-initialized")
        if (!aptMarker.exists()) {
            val isChina = tzId in setOf("Asia/Shanghai", "Asia/Chongqing", "Asia/Harbin", "Asia/Urumqi", "PRC")
            val preferredMirror = runCatching { dev.kestrel.linux.KestrelApp.instance.prefs.aptMirror }
                .getOrDefault(if (isChina) "auto" else "debian")
            val resolved = if (preferredMirror == "auto") pickFastestChinaMirror() else preferredMirror
            writeAptMirrorSync(resolved)
            runCatching { aptMarker.writeText("$resolved\n") }
        }

        // Kestrel OS Dual-End Branding: Pure SVG logo + KDE InfoCenter ("关于本系统") identity
        val pixmapsDir = File(rootfsDir, "usr/share/pixmaps").apply { mkdirs() }
        File(pixmapsDir, "kestrel-logo.svg").writeText(
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="128" height="128" viewBox="0 0 108 108" fill="none">
              <rect x="4" y="4" width="100" height="100" rx="22" fill="#07080B"/>
              <path d="M25.6 26.9 L38.0 37.3 L38.0 74.9 L25.6 83.0 Z" fill="#F4F6FA"/>
              <path d="M40.9 51.7 L72.5 31.2 L70.3 40.8 L49.2 57.4 L75.7 42.3 L70.6 53.8 L40.9 73.1 Z" fill="#F4F6FA"/>
              <path d="M59.2 64.5 L82.1 83.0 L71.5 83.0 L57.4 72.7 L66.6 83.0 L57.5 83.0 L45.9 73.1 Z" fill="#F4F6FA"/>
              <path d="M82.4 25.0 L78.7 34.4 L73.8 37.4 L76.4 28.7 Z" fill="#FF4E2A"/>
            </svg>
            """.trimIndent() + "\n",
        )
        // Extract flagship Kestrel OS wallpapers (A default: Obsidian Flow + B & C optional) into /usr/share/wallpapers/Kestrel/
        val wallpapersDir = File(rootfsDir, "usr/share/wallpapers/Kestrel").apply { mkdirs() }
        listOf("kestrel-obsidian-flow.png", "kestrel-alpine-dusk.png", "kestrel-swiss-glass.png").forEach { name ->
            val target = File(wallpapersDir, name)
            if (!target.exists() || target.length() < 10_000L) {
                runCatching {
                    context.assets.open("wallpapers/$name").use { input ->
                        target.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    }
                }
            }
        }
        // Provision Dolphin Native Android Storage Bookmarks (手机下载 / 手机文档 / 手机相册)
        val xbelFile = File(homeDir, ".local/share/user-places.xbel")
        if (!xbelFile.exists() || !xbelFile.readText().contains("/mnt/android/Download")) {
            xbelFile.parentFile?.mkdirs()
            xbelFile.writeText(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE xbel>
                <xbel xmlns:bookmark="http://www.freedesktop.org/standards/desktop-bookmarks" xmlns:kdepriv="http://www.kde.org/kdepriv" xmlns:mime="http://www.freedesktop.org/standards/shared-mime-info">
                 <bookmark href="file:///home">
                  <title>主目录</title>
                  <info><metadata owner="http://freedesktop.org"><bookmark:icon name="user-home"/></metadata></info>
                 </bookmark>
                 <bookmark href="file:///mnt/android/Download">
                  <title>手机下载</title>
                  <info><metadata owner="http://freedesktop.org"><bookmark:icon name="folder-downloads"/></metadata></info>
                 </bookmark>
                 <bookmark href="file:///mnt/android/Documents">
                  <title>手机文档</title>
                  <info><metadata owner="http://freedesktop.org"><bookmark:icon name="folder-documents"/></metadata></info>
                 </bookmark>
                 <bookmark href="file:///mnt/android/Pictures">
                  <title>手机相册</title>
                  <info><metadata owner="http://freedesktop.org"><bookmark:icon name="folder-pictures"/></metadata></info>
                 </bookmark>
                 <bookmark href="file:///home/Inbox">
                  <title>分享收件箱</title>
                  <info><metadata owner="http://freedesktop.org"><bookmark:icon name="mail-folder-inbox"/></metadata></info>
                 </bookmark>
                </xbel>
                """.trimIndent() + "\n",
            )
        }
        val ffCfgDir = File(homeDir, ".config/fastfetch").apply { mkdirs() }
        File(ffCfgDir, "kestrel.txt").writeText(
            """
            \e[38;2;244;246;250m  ██╗   \e[38;2;255;78;42m     ◢◤\e[0m
            \e[38;2;244;246;250m  ██║   \e[38;2;244;246;250m  ◢███◤\e[0m
            \e[38;2;244;246;250m  ██║ ◢█████◤  \e[0m
            \e[38;2;244;246;250m  ██║◢██◤ ◥██◣ \e[0m
            \e[38;2;244;246;250m  ██◤      ◥██◣\e[0m
            """.trimIndent() + "\n",
        )
        val etcXdg = File(etcDir, "xdg").apply { mkdirs() }
        File(etcXdg, "kcm-about-distrorc").writeText(
            """
            [General]
            Name=Kestrel OS
            Version=1.0 (Debian 13 Trixie)
            Variant=Android Seamless Workstation
            LogoPath=/usr/share/pixmaps/kestrel-logo.svg
            Website=https://github.com/s7123studio/kestrel
            """.trimIndent() + "\n",
        )

        writeProxyAndFirefoxConfigs()
        val usrLocalBin = File(rootfsDir, "usr/local/bin").apply { mkdirs() }
        if (kctlBin.exists()) {
            val kctlWrapper = File(usrLocalBin, "kctl")
            kctlWrapper.writeText(
                """
                #!/bin/bash
                send_udp() {
                  python3 -c "import socket,sys; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.sendto(sys.argv[1].encode(),('127.0.0.1',47294))" "${'$'}1" 2>/dev/null || true
                }
                b64() {
                  printf '%s' "${'$'}1" | base64 -w0 2>/dev/null || printf '%s' "${'$'}1" | base64 | tr -d '\n'
                }
                case "${'$'}1" in
                  notify)
                    shift
                    TITLE="${'$'}{1:-Kestrel Linux}"
                    BODY="${'$'}{2:-任务已完成}"
                    send_udp "NOTIFY ${'$'}(b64 "${'$'}TITLE") ${'$'}(b64 "${'$'}BODY")"
                    exit 0
                    ;;
                  open)
                    shift
                    TARGET="${'$'}1"
                    [ -z "${'$'}TARGET" ] && echo "用法: kctl open <文件或网址>" && exit 1
                    if [[ "${'$'}TARGET" =~ ^https?:// ]]; then
                      send_udp "OPEN_URL ${'$'}(b64 "${'$'}TARGET")"
                    else
                      ABS=${'$'}(realpath "${'$'}TARGET" 2>/dev/null || echo "${'$'}TARGET")
                      send_udp "OPEN_FILE ${'$'}(b64 "${'$'}ABS")"
                    fi
                    exit 0
                    ;;
                  share)
                    shift
                    TARGET="${'$'}1"
                    [ -z "${'$'}TARGET" ] && echo "用法: kctl share <文件路径>" && exit 1
                    ABS=${'$'}(realpath "${'$'}TARGET" 2>/dev/null || echo "${'$'}TARGET")
                    send_udp "SHARE_FILE ${'$'}(b64 "${'$'}ABS")"
                    exit 0
                    ;;
                  clip)
                    if [ ! -t 0 ]; then
                      DATA=${'$'}(cat)
                      send_udp "CLIP ${'$'}(b64 "${'$'}DATA")"
                      command -v wl-copy >/dev/null 2>&1 && printf '%s' "${'$'}DATA" | wl-copy 2>/dev/null || true
                    else
                      command -v wl-paste >/dev/null 2>&1 && wl-paste --no-newline 2>/dev/null || true
                    fi
                    exit 0
                    ;;
                  battery)
                    if [ -f /run/kestrel/host/host_status.json ]; then
                      python3 -c "import json; d=json.load(open('/run/kestrel/host/host_status.json')); ch='充电中' if d.get('charging') else '放电中'; print(f\"宿主机电池: {d.get('battery_pct')}% ({ch}) · 温度 {d.get('battery_temp_c')}°C · 时区 {d.get('timezone')}\")"
                    else
                      echo "宿主机状态尚未同步"
                    fi
                    exit 0
                    ;;
                  wake)
                    MODE="${'$'}{2:-on}"
                    send_udp "WAKE ${'$'}MODE"
                    echo "Kestrel 防休眠锁: ${'$'}MODE"
                    exit 0
                    ;;
                  brightness)
                    VAL="${'$'}{2:-80}"
                    send_udp "BRIGHTNESS ${'$'}VAL"
                    echo "Kestrel 屏幕亮度: ${'$'}VAL%"
                    exit 0
                    ;;
                esac
                /kestrel-bin/libkctl.so --endpoint 127.0.0.1:47291 "${'$'}@" 2> >(grep -v 'linkerconfig/ld.config.txt' >&2)
                """.trimIndent() + "\n",
            )
            kctlWrapper.setExecutable(true, false)
        }
        // Native Linux Hardware D-Bus Daemon: exposes Android battery -> org.freedesktop.UPower & network -> NetworkManager
        File(usrLocalBin, "kestrel-hwbridge-dbus").apply {
            writeText(
                """
                #!/usr/bin/env python3
                import json, os, time
                try:
                    import dbus, dbus.service, dbus.mainloop.glib
                    from gi.repository import GLib
                except Exception:
                    raise SystemExit(0)

                STATUS_PATH = "/run/kestrel/host/host_status.json"
                def read_status():
                    try:
                        with open(STATUS_PATH, "r") as f:
                            return json.load(f)
                    except Exception:
                        return {"battery_pct": 85, "charging": False, "full": False, "battery_temp_c": 30.0, "net_type": "wifi"}

                class KestrelBattery(dbus.service.Object):
                    def __init__(self, bus, path):
                        super().__init__(bus, path)
                        self.props = self._compute()
                    def _compute(self):
                        d = read_status()
                        pct = float(d.get("battery_pct", 85))
                        chg = bool(d.get("charging", False))
                        full = bool(d.get("full", False))
                        state = dbus.UInt32(4 if full else (1 if chg else 2))
                        if full:
                            icon = "battery-full-charged-symbolic"
                        elif chg:
                            icon = "battery-full-charging-symbolic" if pct >= 85 else ("battery-good-charging-symbolic" if pct >= 45 else "battery-low-charging-symbolic")
                        else:
                            icon = "battery-full-symbolic" if pct >= 85 else ("battery-good-symbolic" if pct >= 45 else ("battery-low-symbolic" if pct >= 15 else "battery-caution-symbolic"))
                        return {
                            "NativePath": dbus.String("BAT0"),
                            "Vendor": dbus.String("Kestrel"),
                            "Model": dbus.String("Host Phone Battery"),
                            "Serial": dbus.String("KESTREL-BAT0"),
                            "UpdateTime": dbus.UInt64(int(time.time())),
                            "Type": dbus.UInt32(2),
                            "PowerSupply": dbus.Boolean(True),
                            "HasHistory": dbus.Boolean(False),
                            "HasStatistics": dbus.Boolean(False),
                            "Online": dbus.Boolean(True),
                            "Energy": dbus.Double(pct * 0.2),
                            "EnergyEmpty": dbus.Double(0.0),
                            "EnergyFull": dbus.Double(20.0),
                            "EnergyFullDesign": dbus.Double(20.0),
                            "EnergyRate": dbus.Double(4.5 if chg else 3.0),
                            "Voltage": dbus.Double(float(d.get("voltage_mv", 4000)) / 1000.0),
                            "ChargeCycles": dbus.Int32(-1),
                            "Luminosity": dbus.Double(0.0),
                            "TimeToEmpty": dbus.Int64(0 if chg else int(pct * 240)),
                            "TimeToFull": dbus.Int64(int((100.0 - pct) * 60) if chg and not full else 0),
                            "Percentage": dbus.Double(pct),
                            "Temperature": dbus.Double(float(d.get("battery_temp_c", 30.0))),
                            "IsPresent": dbus.Boolean(True),
                            "State": state,
                            "IsRechargeable": dbus.Boolean(True),
                            "Capacity": dbus.Double(100.0),
                            "Technology": dbus.UInt32(2),
                            "WarningLevel": dbus.UInt32(3 if pct <= 15 and not chg else 1),
                            "BatteryLevel": dbus.UInt32(1),
                            "IconName": dbus.String(icon),
                        }
                    @dbus.service.method("org.freedesktop.UPower.Device", in_signature="", out_signature="")
                    def Refresh(self):
                        self.refresh()
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        self.props = self._compute()
                        return self.props.get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        self.props = self._compute()
                        return dbus.Dictionary(self.props, signature="sv")
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def refresh(self):
                        nxt = self._compute()
                        if nxt["Percentage"] != self.props.get("Percentage") or nxt["State"] != self.props.get("State"):
                            self.props = nxt
                            self.PropertiesChanged("org.freedesktop.UPower.Device", dbus.Dictionary({"Percentage": nxt["Percentage"], "State": nxt["State"], "IconName": nxt["IconName"]}, signature="sv"), dbus.Array([], signature="s"))

                class KestrelLinePower(dbus.service.Object):
                    def __init__(self, bus, path):
                        super().__init__(bus, path)
                        self.online = self._is_online()
                    def _is_online(self):
                        d = read_status()
                        return bool(d.get("charging", False) or d.get("full", False))
                    def _compute(self):
                        on = self._is_online()
                        return {
                            "NativePath": dbus.String("AC"),
                            "Vendor": dbus.String("Kestrel"),
                            "Model": dbus.String("USB-C Power"),
                            "UpdateTime": dbus.UInt64(int(time.time())),
                            "Type": dbus.UInt32(1),
                            "PowerSupply": dbus.Boolean(True),
                            "Online": dbus.Boolean(on),
                            "IsPresent": dbus.Boolean(True),
                            "IconName": dbus.String("ac-adapter-symbolic"),
                        }
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._compute().get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._compute(), signature="sv")
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def refresh(self):
                        on = self._is_online()
                        if on != self.online:
                            self.online = on
                            self.PropertiesChanged("org.freedesktop.UPower.Device", dbus.Dictionary({"Online": dbus.Boolean(on)}, signature="sv"), dbus.Array([], signature="s"))

                class KestrelUPower(dbus.service.Object):
                    def __init__(self, bus, bat_path, ac_path, disp_path):
                        super().__init__(bus, "/org/freedesktop/UPower")
                        self.bat_path = bat_path
                        self.ac_path = ac_path
                        self.disp_path = disp_path
                        self.on_bat = not bool(read_status().get("charging", False))
                    @dbus.service.method("org.freedesktop.UPower", in_signature="", out_signature="ao")
                    def EnumerateDevices(self):
                        return dbus.Array([dbus.ObjectPath(self.bat_path), dbus.ObjectPath(self.ac_path)], signature="o")
                    @dbus.service.method("org.freedesktop.UPower", in_signature="", out_signature="o")
                    def GetDisplayDevice(self):
                        return dbus.ObjectPath(self.disp_path)
                    @dbus.service.method("org.freedesktop.UPower", in_signature="", out_signature="s")
                    def GetCriticalAction(self):
                        return dbus.String("HybridSleep")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        d = read_status()
                        if prop == "OnBattery":
                            return dbus.Boolean(not bool(d.get("charging", False)))
                        if prop == "DaemonVersion":
                            return dbus.String("1.90.0")
                        return dbus.Boolean(False)
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        d = read_status()
                        return dbus.Dictionary({"OnBattery": dbus.Boolean(not bool(d.get("charging", False))), "DaemonVersion": dbus.String("1.90.0"), "LidIsClosed": dbus.Boolean(False), "LidIsPresent": dbus.Boolean(False)}, signature="sv")
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def refresh(self):
                        ob = not bool(read_status().get("charging", False))
                        if ob != self.on_bat:
                            self.on_bat = ob
                            self.PropertiesChanged("org.freedesktop.UPower", dbus.Dictionary({"OnBattery": dbus.Boolean(ob)}, signature="sv"), dbus.Array([], signature="s"))

                NM_DEV_PATH = "/org/freedesktop/NetworkManager/Devices/1"
                NM_AC_PATH = "/org/freedesktop/NetworkManager/ActiveConnection/1"
                NM_AP_PATH = "/org/freedesktop/NetworkManager/AccessPoint/1"
                NM_SET_PATH = "/org/freedesktop/NetworkManager/Settings/1"

                class KestrelNMAccessPoint(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, NM_AP_PATH)
                    def _props(self):
                        nt = read_status().get("net_type", "wifi")
                        ssid = b"Android 5G/4G" if nt == "cellular" else b"Android Wi-Fi"
                        return {
                            "Flags": dbus.UInt32(1),
                            "WpaFlags": dbus.UInt32(0x100),
                            "RsnFlags": dbus.UInt32(0x100),
                            "Ssid": dbus.Array([dbus.Byte(b) for b in ssid], signature="y"),
                            "Frequency": dbus.UInt32(5180),
                            "HwAddress": dbus.String("02:4B:45:53:54:02"),
                            "Mode": dbus.UInt32(2),
                            "MaxBitrate": dbus.UInt32(866000),
                            "Strength": dbus.Byte(92),
                            "LastSeen": dbus.Int32(int(time.time())),
                        }
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._props().get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._props(), signature="sv")

                class KestrelNMDevice(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, NM_DEV_PATH)
                        self.last_online = read_status().get("net_type", "wifi") != "none"
                    def _dev_props(self):
                        online = read_status().get("net_type", "wifi") != "none"
                        return {
                            "Udi": dbus.String("/sys/devices/virtual/net/wlan0"),
                            "Path": dbus.String("/sys/devices/virtual/net/wlan0"),
                            "Interface": dbus.String("wlan0"),
                            "IpInterface": dbus.String("wlan0"),
                            "Driver": dbus.String("kestrel-host"),
                            "DriverVersion": dbus.String("1.0"),
                            "FirmwareVersion": dbus.String("1.0"),
                            "Capabilities": dbus.UInt32(1),
                            "State": dbus.UInt32(100 if online else 30),
                            "StateReason": dbus.Struct((dbus.UInt32(100 if online else 30), dbus.UInt32(0)), signature="uu"),
                            "ActiveConnection": dbus.ObjectPath(NM_AC_PATH if online else "/"),
                            "Ip4Config": dbus.ObjectPath("/"),
                            "Dhcp4Config": dbus.ObjectPath("/"),
                            "Ip6Config": dbus.ObjectPath("/"),
                            "Dhcp6Config": dbus.ObjectPath("/"),
                            "Managed": dbus.Boolean(True),
                            "Autoconnect": dbus.Boolean(True),
                            "FirmwareMissing": dbus.Boolean(False),
                            "NmPluginMissing": dbus.Boolean(False),
                            "DeviceType": dbus.UInt32(2),
                            "AvailableConnections": dbus.Array([dbus.ObjectPath(NM_SET_PATH)], signature="o"),
                            "PhysicalPortId": dbus.String(""),
                            "Mtu": dbus.UInt32(1500),
                            "Metered": dbus.UInt32(2 if read_status().get("net_type") == "cellular" else 4),
                            "Real": dbus.Boolean(True),
                            "Ip4Connectivity": dbus.UInt32(4 if online else 1),
                            "Ip6Connectivity": dbus.UInt32(1),
                            "HwAddress": dbus.String("02:4B:45:53:54:01"),
                            "PermHwAddress": dbus.String("02:4B:45:53:54:01"),
                            "Mode": dbus.UInt32(2),
                            "Bitrate": dbus.UInt32(866000),
                            "AccessPoints": dbus.Array([dbus.ObjectPath(NM_AP_PATH)], signature="o"),
                            "ActiveAccessPoint": dbus.ObjectPath(NM_AP_PATH if online else "/"),
                            "WirelessCapabilities": dbus.UInt32(0xFF),
                        }
                    @dbus.service.method("org.freedesktop.NetworkManager.Device.Wireless", in_signature="", out_signature="ao")
                    def GetAccessPoints(self):
                        return dbus.Array([dbus.ObjectPath(NM_AP_PATH)], signature="o")
                    @dbus.service.method("org.freedesktop.NetworkManager.Device.Wireless", in_signature="", out_signature="ao")
                    def GetAllAccessPoints(self):
                        return dbus.Array([dbus.ObjectPath(NM_AP_PATH)], signature="o")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._dev_props().get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._dev_props(), signature="sv")
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def refresh(self):
                        online = read_status().get("net_type", "wifi") != "none"
                        if online != self.last_online:
                            self.last_online = online
                            self.PropertiesChanged("org.freedesktop.NetworkManager.Device", dbus.Dictionary({"State": dbus.UInt32(100 if online else 30), "ActiveConnection": dbus.ObjectPath(NM_AC_PATH if online else "/")}, signature="sv"), dbus.Array([], signature="s"))

                class KestrelNMActiveConn(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, NM_AC_PATH)
                    def _props(self):
                        d = read_status()
                        nt = d.get("net_type", "wifi")
                        online = nt != "none"
                        return {
                            "Connection": dbus.ObjectPath(NM_SET_PATH),
                            "SpecificObject": dbus.ObjectPath(NM_AP_PATH),
                            "Id": dbus.String("Android 5G/4G" if nt == "cellular" else "Android Wi-Fi"),
                            "Uuid": dbus.String("kestrel-0001-4000-8000-000000000001"),
                            "Type": dbus.String("802-11-wireless"),
                            "Devices": dbus.Array([dbus.ObjectPath(NM_DEV_PATH)], signature="o"),
                            "State": dbus.UInt32(2 if online else 4),
                            "StateFlags": dbus.UInt32(0x18 if online else 0),
                            "Default": dbus.Boolean(online),
                            "Ip4Config": dbus.ObjectPath("/"),
                            "Dhcp4Config": dbus.ObjectPath("/"),
                            "Default6": dbus.Boolean(False),
                            "Ip6Config": dbus.ObjectPath("/"),
                            "Dhcp6Config": dbus.ObjectPath("/"),
                            "Vpn": dbus.Boolean(False),
                            "Master": dbus.ObjectPath("/"),
                        }
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._props().get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._props(), signature="sv")

                class KestrelNMSetting(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, NM_SET_PATH)
                    @dbus.service.method("org.freedesktop.NetworkManager.Settings.Connection", in_signature="", out_signature="a{sa{sv}}")
                    def GetSettings(self):
                        nt = read_status().get("net_type", "wifi")
                        name = "Android 5G/4G" if nt == "cellular" else "Android Wi-Fi"
                        return dbus.Dictionary({
                            "connection": dbus.Dictionary({
                                "id": dbus.String(name),
                                "type": dbus.String("802-11-wireless"),
                                "uuid": dbus.String("kestrel-0001-4000-8000-000000000001"),
                            }, signature="sv"),
                            "802-11-wireless": dbus.Dictionary({
                                "ssid": dbus.Array([dbus.Byte(b) for b in name.encode("utf-8")], signature="y"),
                                "mode": dbus.String("infrastructure"),
                            }, signature="sv"),
                        }, signature="sa{sv}")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return dbus.Boolean(False)
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary({"Unsaved": dbus.Boolean(False), "Filename": dbus.String("/etc/NetworkManager/system-connections/android.nmconnection")}, signature="sv")

                class KestrelNMSettings(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, "/org/freedesktop/NetworkManager/Settings")
                    @dbus.service.method("org.freedesktop.NetworkManager.Settings", in_signature="", out_signature="ao")
                    def ListConnections(self):
                        return dbus.Array([dbus.ObjectPath(NM_SET_PATH)], signature="o")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        if prop == "Connections": return dbus.Array([dbus.ObjectPath(NM_SET_PATH)], signature="o")
                        if prop == "Hostname": return dbus.String("kestrel")
                        return dbus.Boolean(False)
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary({"Connections": dbus.Array([dbus.ObjectPath(NM_SET_PATH)], signature="o"), "Hostname": dbus.String("kestrel"), "CanModify": dbus.Boolean(False)}, signature="sv")

                class KestrelNM(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, "/org/freedesktop/NetworkManager")
                        self.last_online = read_status().get("net_type", "wifi") != "none"
                    def _props(self):
                        d = read_status()
                        nt = d.get("net_type", "wifi")
                        online = nt != "none"
                        return {
                            "Devices": dbus.Array([dbus.ObjectPath(NM_DEV_PATH)], signature="o"),
                            "AllDevices": dbus.Array([dbus.ObjectPath(NM_DEV_PATH)], signature="o"),
                            "NetworkingEnabled": dbus.Boolean(True),
                            "WirelessEnabled": dbus.Boolean(True),
                            "WirelessHardwareEnabled": dbus.Boolean(True),
                            "WwanEnabled": dbus.Boolean(True),
                            "WwanHardwareEnabled": dbus.Boolean(True),
                            "ActiveConnections": dbus.Array([dbus.ObjectPath(NM_AC_PATH)] if online else [], signature="o"),
                            "PrimaryConnection": dbus.ObjectPath(NM_AC_PATH if online else "/"),
                            "PrimaryConnectionType": dbus.String("802-11-wireless" if online else ""),
                            "ActivatingConnection": dbus.ObjectPath("/"),
                            "Startup": dbus.Boolean(False),
                            "Version": dbus.String("1.50.0"),
                            "State": dbus.UInt32(70 if online else 20),
                            "Connectivity": dbus.UInt32(4 if online else 1),
                            "ConnectivityCheckAvailable": dbus.Boolean(True),
                            "ConnectivityCheckEnabled": dbus.Boolean(True),
                            "Metered": dbus.UInt32(2 if nt == "cellular" else 4),
                        }
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="", out_signature="ao")
                    def GetDevices(self):
                        return dbus.Array([dbus.ObjectPath(NM_DEV_PATH)], signature="o")
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="", out_signature="ao")
                    def GetAllDevices(self):
                        return dbus.Array([dbus.ObjectPath(NM_DEV_PATH)], signature="o")
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="", out_signature="u")
                    def state(self):
                        return dbus.UInt32(70 if read_status().get("net_type", "wifi") != "none" else 20)
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="", out_signature="u")
                    def CheckConnectivity(self):
                        return dbus.UInt32(4 if read_status().get("net_type", "wifi") != "none" else 1)
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="", out_signature="a{ss}")
                    def GetPermissions(self):
                        return dbus.Dictionary({
                            "org.freedesktop.NetworkManager.enable-disable-network": "yes",
                            "org.freedesktop.NetworkManager.enable-disable-wifi": "yes",
                            "org.freedesktop.NetworkManager.network-control": "yes",
                        }, signature="ss")
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="b", out_signature="")
                    def Enable(self, enable):
                        self._send_wifi_udp("WIFI_ENABLE 1" if enable else "WIFI_ENABLE 0")
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="ooo", out_signature="o")
                    def ActivateConnection(self, connection, device, specific_object):
                        self._send_wifi_udp("WIFI_PANEL")
                        return dbus.ObjectPath(NM_AC_PATH)
                    @dbus.service.method("org.freedesktop.NetworkManager", in_signature="o", out_signature="")
                    def DeactivateConnection(self, active_connection):
                        self._send_wifi_udp("WIFI_PANEL")
                    def _send_wifi_udp(self, payload):
                        now = time.monotonic()
                        if now - getattr(self, "_last_wifi_udp", 0.0) < 3.0:
                            return
                        self._last_wifi_udp = now
                        try:
                            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                            s.sendto(payload.encode("utf-8"), ("127.0.0.1", 47294))
                            s.close()
                        except Exception:
                            pass
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._props().get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ssv", out_signature="")
                    def Set(self, iface, prop, value):
                        if prop == "WirelessEnabled":
                            self._send_wifi_udp("WIFI_ENABLE 1" if bool(value) else "WIFI_ENABLE 0")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._props(), signature="sv")
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def refresh(self):
                        online = read_status().get("net_type", "wifi") != "none"
                        if online != self.last_online:
                            self.last_online = online
                            p = self._props()
                            self.PropertiesChanged("org.freedesktop.NetworkManager", dbus.Dictionary({"State": p["State"], "Connectivity": p["Connectivity"], "ActiveConnections": p["ActiveConnections"], "PrimaryConnection": p["PrimaryConnection"]}, signature="sv"), dbus.Array([], signature="s"))

                class KestrelPowerProfiles(dbus.service.Object):
                    def __init__(self, bus, path, iface_name):
                        super().__init__(bus, path)
                        self.iface_name = iface_name
                        self.active = read_status().get("power_profile", "balanced")
                    def _profiles(self):
                        return dbus.Array([
                            dbus.Dictionary({"Profile": dbus.String("power-saver"), "Driver": dbus.String("kestrel-android")}, signature="sv"),
                            dbus.Dictionary({"Profile": dbus.String("balanced"), "Driver": dbus.String("kestrel-android")}, signature="sv"),
                            dbus.Dictionary({"Profile": dbus.String("performance"), "Driver": dbus.String("kestrel-android")}, signature="sv"),
                        ], signature="a{sv}")
                    def _props(self):
                        return {
                            "ActiveProfile": dbus.String(self.active),
                            "PerformanceInhibited": dbus.String(""),
                            "PerformanceDegraded": dbus.String(""),
                            "Profiles": self._profiles(),
                            "Actions": dbus.Array([], signature="s"),
                            "ActiveProfileHolds": dbus.Array([], signature="a{sv}"),
                            "Version": dbus.String("0.21"),
                        }
                    @dbus.service.method("org.freedesktop.UPower.PowerProfiles", in_signature="sss", out_signature="u")
                    def HoldProfile(self, profile, reason, app_id):
                        return dbus.UInt32(1)
                    @dbus.service.method("org.freedesktop.UPower.PowerProfiles", in_signature="u", out_signature="")
                    def ReleaseProfile(self, cookie):
                        pass
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._props().get(prop, dbus.String(""))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._props(), signature="sv")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ssv", out_signature="")
                    def Set(self, iface, prop, val):
                        if prop == "ActiveProfile":
                            v = str(val)
                            if v in ("power-saver", "balanced", "performance") and v != self.active:
                                self.active = v
                                try:
                                    import socket
                                    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                                    s.sendto(f"POWER_PROFILE {v}".encode("ascii"), ("127.0.0.1", 47294))
                                except Exception:
                                    pass
                                self.PropertiesChanged(self.iface_name, dbus.Dictionary({"ActiveProfile": dbus.String(v)}, signature="sv"), dbus.Array([], signature="s"))
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def refresh(self):
                        nxt = read_status().get("power_profile", "balanced")
                        if nxt in ("power-saver", "balanced", "performance") and nxt != self.active:
                            self.active = nxt
                            self.PropertiesChanged(self.iface_name, dbus.Dictionary({"ActiveProfile": dbus.String(nxt)}, signature="sv"), dbus.Array([], signature="s"))

                dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
                bus = dbus.SystemBus()
                _up_name = dbus.service.BusName("org.freedesktop.UPower", bus)
                _pp_name = dbus.service.BusName("org.freedesktop.UPower.PowerProfiles", bus)
                _pp_old = dbus.service.BusName("net.hadess.PowerProfiles", bus)
                _nm_name = dbus.service.BusName("org.freedesktop.NetworkManager", bus)
                bat = KestrelBattery(bus, "/org/freedesktop/UPower/devices/battery_BAT0")
                ac = KestrelLinePower(bus, "/org/freedesktop/UPower/devices/line_power_AC")
                disp = KestrelBattery(bus, "/org/freedesktop/UPower/devices/DisplayDevice")
                up = KestrelUPower(bus, "/org/freedesktop/UPower/devices/battery_BAT0", "/org/freedesktop/UPower/devices/line_power_AC", "/org/freedesktop/UPower/devices/DisplayDevice")
                pp1 = KestrelPowerProfiles(bus, "/org/freedesktop/UPower/PowerProfiles", "org.freedesktop.UPower.PowerProfiles")
                pp2 = KestrelPowerProfiles(bus, "/net/hadess/PowerProfiles", "net.hadess.PowerProfiles")
                _ap = KestrelNMAccessPoint(bus)
                nm_dev = KestrelNMDevice(bus)
                _nm_ac = KestrelNMActiveConn(bus)
                _nm_set = KestrelNMSetting(bus)
                _nm_sets = KestrelNMSettings(bus)
                nm = KestrelNM(bus)
                def tick():
                    bat.refresh()
                    ac.refresh()
                    disp.refresh()
                    up.refresh()
                    pp1.refresh()
                    pp2.refresh()
                    nm_dev.refresh()
                    nm.refresh()
                    return True
                GLib.timeout_add_seconds(2, tick)
                GLib.MainLoop().run()
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        // Native Session D-Bus Brightness Service: exposes Android phone display -> KDE Plasma 6.3 org.kde.ScreenBrightness
        File(usrLocalBin, "kestrel-brightness-dbus").apply {
            writeText(
                """
                #!/usr/bin/env python3
                import json, socket
                try:
                    import dbus, dbus.service, dbus.mainloop.glib
                    from gi.repository import GLib
                except Exception:
                    raise SystemExit(0)

                STATUS_PATH = "/run/kestrel/host/host_status.json"
                def read_bright():
                    try:
                        with open(STATUS_PATH, "r") as f:
                            return int(json.load(f).get("brightness_pct", 78))
                    except Exception:
                        return 78

                def send_bright(val):
                    try:
                        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                        s.sendto(f"BRIGHTNESS {val}".encode("ascii"), ("127.0.0.1", 47294))
                    except Exception:
                        pass

                class KestrelScreenBrightness(dbus.service.Object):
                    def __init__(self, bus):
                        super().__init__(bus, "/org/kde/ScreenBrightness")
                        self.disp = None
                    @dbus.service.method("org.kde.ScreenBrightness", in_signature="du", out_signature="")
                    def AdjustBrightnessRatio(self, delta, flags):
                        if self.disp:
                            self.disp.set_level(int(round(self.disp.level + delta * 100)))
                    @dbus.service.method("org.kde.ScreenBrightness", in_signature="dus", out_signature="")
                    def AdjustBrightnessRatioWithContext(self, delta, flags, ctx):
                        self.AdjustBrightnessRatio(delta, flags)
                    @dbus.service.method("org.kde.ScreenBrightness", in_signature="uu", out_signature="")
                    def AdjustBrightnessStep(self, step_action, flags):
                        if self.disp:
                            step = 5 if step_action in (0, 2) else -5
                            self.disp.set_level(self.disp.level + step)
                    @dbus.service.method("org.kde.ScreenBrightness", in_signature="uus", out_signature="")
                    def AdjustBrightnessStepWithContext(self, step_action, flags, ctx):
                        self.AdjustBrightnessStep(step_action, flags)
                    @dbus.service.signal("org.kde.ScreenBrightness", signature="siss")
                    def BrightnessChanged(self, name, brightness, client, ctx):
                        pass
                    @dbus.service.signal("org.kde.ScreenBrightness", signature="sii")
                    def BrightnessRangeChanged(self, name, max_b, b):
                        pass
                    @dbus.service.signal("org.kde.ScreenBrightness", signature="s")
                    def DisplayAdded(self, name):
                        pass
                    @dbus.service.signal("org.kde.ScreenBrightness", signature="s")
                    def DisplayRemoved(self, name):
                        pass
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        if prop == "DisplaysDBusNames":
                            return dbus.Array([dbus.String("display0")], signature="s")
                        return dbus.String("")
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary({"DisplaysDBusNames": dbus.Array([dbus.String("display0")], signature="s")}, signature="sv")

                class KestrelDisplay(dbus.service.Object):
                    def __init__(self, bus, mgr):
                        super().__init__(bus, "/org/kde/ScreenBrightness/display0")
                        self.mgr = mgr
                        self.level = max(5, min(100, read_bright()))
                    def _props(self):
                        return {
                            "Label": dbus.String("Android 屏幕亮度"),
                            "IsInternal": dbus.Boolean(True),
                            "Brightness": dbus.Int32(self.level),
                            "MaxBrightness": dbus.Int32(100),
                        }
                    def set_level(self, val, notify_host=True):
                        clamped = max(5, min(100, int(val)))
                        if clamped == self.level:
                            return
                        self.level = clamped
                        if notify_host:
                            send_bright(clamped)
                        self.PropertiesChanged("org.kde.ScreenBrightness.Display", dbus.Dictionary({"Brightness": dbus.Int32(clamped)}, signature="sv"), dbus.Array([], signature="s"))
                        self.mgr.BrightnessChanged("display0", dbus.Int32(clamped), "", "")
                    @dbus.service.method("org.kde.ScreenBrightness.Display", in_signature="iu", out_signature="")
                    def SetBrightness(self, brightness, flags):
                        self.set_level(brightness, notify_host=True)
                    @dbus.service.method("org.kde.ScreenBrightness.Display", in_signature="ius", out_signature="")
                    def SetBrightnessWithContext(self, brightness, flags, ctx):
                        self.set_level(brightness, notify_host=True)
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
                    def Get(self, iface, prop):
                        return self._props().get(prop, dbus.Int32(0))
                    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
                    def GetAll(self, iface):
                        return dbus.Dictionary(self._props(), signature="sv")
                    @dbus.service.signal("org.freedesktop.DBus.Properties", signature="sa{sv}as")
                    def PropertiesChanged(self, iface, changed, invalidated):
                        pass
                    def poll_host(self):
                        nxt = max(5, min(100, read_bright()))
                        if nxt != self.level:
                            self.set_level(nxt, notify_host=False)
                        return True

                dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
                bus = dbus.SessionBus()
                _name = dbus.service.BusName("org.kde.ScreenBrightness", bus, allow_replacement=False, replace_existing=False)
                mgr = KestrelScreenBrightness(bus)
                disp = KestrelDisplay(bus, mgr)
                mgr.disp = disp
                GLib.timeout_add_seconds(2, disp.poll_host)
                GLib.MainLoop().run()
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        // Lightweight D-Bus org.freedesktop.Notifications -> Android status bar forwarder
        File(usrLocalBin, "kestrel-dbus-notifyd").apply {
            writeText(
                """
                #!/usr/bin/env python3
                import base64, re, socket, subprocess, sys
                def send_notify(title, body):
                    try:
                        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                        tb = base64.b64encode(title.encode("utf-8")).decode("ascii")
                        bb = base64.b64encode(body.encode("utf-8")).decode("ascii")
                        s.sendto(f"NOTIFY {tb} {bb}".encode("ascii"), ("127.0.0.1", 47294))
                    except Exception:
                        pass
                try:
                    p = subprocess.Popen(
                        ["dbus-monitor", "--session", "interface='org.freedesktop.Notifications',member='Notify'"],
                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True
                    )
                    strings = []
                    for line in p.stdout:
                        if "member=Notify" in line:
                            strings = []
                            continue
                        m = re.search(r'^\s+string "(.*)"$', line)
                        if m:
                            strings.append(m.group(1))
                            if len(strings) == 4:
                                app, _icon, summary, body = strings
                                if summary or body:
                                    send_notify(summary or app or "Kestrel Linux", body)
                                strings = []
                except Exception:
                    pass
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        // Provision real KDE Plasma 6 Wayland (kwin_wayland + plasmashell) zero-VNC launcher inside Debian 13
        File(usrLocalBin, "kestrel-desktop-start").apply {
            writeText(
                """
                #!/bin/bash
                set -e
                export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                W="${'$'}{1:-1280}"
                H="${'$'}{2:-720}"
                SCALE="${'$'}{3:-1.0}"
                TARGET_LOCALE="C.UTF-8"
                TARGET_LANGUAGE=""
                if [ -f /etc/default/locale ]; then
                  . /etc/default/locale
                  TARGET_LOCALE="${'$'}{LANG:-C.UTF-8}"
                  TARGET_LANGUAGE="${'$'}{LANGUAGE:-}"
                fi
                LOC_PREFIX="${'$'}{TARGET_LOCALE%.*}"
                if [ "${'$'}TARGET_LOCALE" != "C.UTF-8" ] && locale -a 2>/dev/null | grep -qi "^${'$'}{LOC_PREFIX}\.utf"; then
                  export LANG="${'$'}TARGET_LOCALE"
                  export LC_ALL="${'$'}TARGET_LOCALE"
                  [ -n "${'$'}TARGET_LANGUAGE" ] && export LANGUAGE="${'$'}TARGET_LANGUAGE"
                else
                  export LANG=C.UTF-8
                  export LC_ALL=C.UTF-8
                  unset LANGUAGE
                fi
                export HOME=/home
                export TZ="${'$'}{TZ:-Asia/Shanghai}"
                [ -d /mnt/android ] && [ ! -e /home/Android ] && ln -s /mnt/android /home/Android 2>/dev/null || true
                export XDG_CONFIG_HOME=/home/.config
                export XDG_DATA_HOME=/home/.local/share
                export XDG_CACHE_HOME=/home/.cache
                export TMPDIR=/home/.cache/kestrel-tmp
                export XDG_DATA_DIRS=/usr/share/kestrel:/usr/local/share:/usr/share
                # Upgrade-safe XDG Cascade: /etc/xdg/kestrel (Kestrel defaults) -> /etc/xdg (Debian/KDE) -> /home/.config (User overrides)
                export XDG_CONFIG_DIRS=/etc/xdg/kestrel:/etc/xdg
                export XDG_MENU_PREFIX=plasma-
                export QT_QPA_PLATFORMTHEME=kde
                export GTK_THEME=Breeze-Dark
                export QT_LOGGING_RULES="*.debug=false;qt.qpa.*=false;kf.*=false"

                mkdir -p /run/kestrel/fb /tmp/.X11-unix "${'$'}XDG_CONFIG_HOME" "${'$'}XDG_DATA_HOME" "${'$'}XDG_CACHE_HOME" "${'$'}TMPDIR"
                chmod 1777 /tmp /tmp/.X11-unix 2>/dev/null || true
                [ -s /etc/machine-id ] || dbus-uuidgen > /etc/machine-id 2>/dev/null || echo "0123456789abcdef0123456789abcdef" > /etc/machine-id

                for proc in "Xvfb :0" "kwin_wayland" "plasmashell" "kded6" "org_kde_powerdevil" "kestrel-hwbridge-dbus" "kestrel-brightness-dbus" "kactivitymanagerd" "konsole" "dolphin" "kestrel-xinputd" "dbus-daemon"; do
                  pkill -9 -f "${'$'}proc" 2>/dev/null || true
                done
                sleep 0.25
                rm -f /tmp/.X0-lock /tmp/.X11-unix/X0 /run/kestrel/fb/Xvfb_screen0 /tmp/kwin_wayland.log /tmp/plasmashell.log /tmp/konsole.log /tmp/kded6.log /tmp/kamd.log /tmp/xinputd.log

                export XDG_RUNTIME_DIR=/tmp/runtime-kestrel
                rm -rf "${'$'}XDG_RUNTIME_DIR"
                mkdir -p "${'$'}XDG_RUNTIME_DIR" && chmod 700 "${'$'}XDG_RUNTIME_DIR"

                # Start dedicated Session + System D-Bus (Tier 2 non-systemd Plasma 6 + native UPower/NetworkManager bridge)
                rm -f /run/kestrel/fb/desktop.pids /run/kestrel/fb/xvfb.pid
                mkdir -p /run/dbus
                rm -f /run/dbus/system_bus_socket /run/dbus/pid
                dbus-daemon --session --fork --print-pid=1 --address="unix:path=/run/dbus/system_bus_socket" >> /run/kestrel/fb/desktop.pids 2>/dev/null || true
                export DBUS_SYSTEM_BUS_ADDRESS="unix:path=/run/dbus/system_bus_socket"
                if [ -x /usr/local/bin/kestrel-hwbridge-dbus ]; then
                  /usr/local/bin/kestrel-hwbridge-dbus >/tmp/hwbridge.log 2>&1 &
                  echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                fi
                dbus-daemon --session --fork --print-pid=1 --address="unix:path=${'$'}XDG_RUNTIME_DIR/bus" >> /run/kestrel/fb/desktop.pids 2>/dev/null || dbus-daemon --session --fork --address="unix:path=${'$'}XDG_RUNTIME_DIR/bus"
                export DBUS_SESSION_BUS_ADDRESS="unix:path=${'$'}XDG_RUNTIME_DIR/bus"

                # Start Zero-VNC shared-memory output surface (:0)
                export DISPLAY=:0
                Xvfb :0 -screen 0 "${'$'}{W}x${'$'}{H}x24" -fbdir /run/kestrel/fb -ac +extension GLX +render -noreset >/tmp/xvfb.log 2>&1 &
                XVFB_PID=${'$'}!
                echo "${'$'}XVFB_PID" > /run/kestrel/fb/xvfb.pid
                echo "${'$'}XVFB_PID" >> /run/kestrel/fb/desktop.pids
                for i in 1 2 3 4 5 6 7 8 9 10 11 12; do
                  [ -f /run/kestrel/fb/Xvfb_screen0 ] && break
                  sleep 0.25
                done

                if [ -x /usr/local/bin/kestrel-xinputd ]; then
                  DISPLAY=:0 /usr/local/bin/kestrel-xinputd >/tmp/xinputd.log 2>&1 &
                  echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                fi

                # Start PulseAudio low-latency PCM bridge -> Android AudioTrack (127.0.0.1:47293)
                if command -v pulseaudio >/dev/null 2>&1; then
                  mkdir -p "${'$'}XDG_CONFIG_HOME/pulse"
                  cat > "${'$'}XDG_CONFIG_HOME/pulse/daemon.conf" <<'PADCFG'
                default-sample-rate = 48000
                default-sample-channels = 2
                default-fragments = 2
                default-fragment-size-msec = 10
                resample-method = trivial
                PADCFG
                  pulseaudio --kill 2>/dev/null || true
                  pulseaudio --daemonize=yes --exit-idle-time=-1 --disallow-exit \
                    --load="module-null-sink sink_name=kestrel_out rate=48000 channels=2 sink_properties=device.description=KestrelAndroidAudio" \
                    --load="module-simple-protocol-tcp rate=48000 format=s16le channels=2 source=kestrel_out.monitor record=true port=47293 listen=127.0.0.1" \
                    >/tmp/pulseaudio.log 2>&1 || true
                  export PULSE_SINK=kestrel_out
                fi

                # GPU Acceleration Selection: Adreno Turnip (KGSL) / Mali PanVK (experimental) / Multi-threaded llvmpipe SW
                GPU_PREF="${'$'}{KESTREL_GPU_PREF:-auto}"
                if [ "${'$'}GPU_PREF" = "auto" ] && [ -f /etc/kestrel-gpu-mode ]; then
                  GPU_PREF="$(cat /etc/kestrel-gpu-mode 2>/dev/null | tr -d '\r\n')"
                fi
                if [ "${'$'}GPU_PREF" = "software" ]; then
                  export LIBGL_ALWAYS_SOFTWARE=1
                  export GALLIUM_DRIVER=llvmpipe
                  export LP_NUM_THREADS=4
                  export KESTREL_GPU_MODE="SOFTWARE_LLVMPIPE"
                elif ( [ "${'$'}GPU_PREF" = "auto" ] || [ "${'$'}GPU_PREF" = "turnip" ] ) && [ -r /dev/kgsl-3d0 ] && [ -f /usr/share/vulkan/icd.d/freedreno_icd.aarch64.json ]; then
                  export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json
                  export MESA_LOADER_DRIVER_OVERRIDE=zink
                  export GALLIUM_DRIVER=zink
                  export MESA_VK_WSI_DEBUG=sw
                  export TU_DEBUG=noconform
                  export LIBGL_KOPPER_DRI2=1
                  export KESTREL_GPU_MODE="TURNIP_KGSL_ZINK_HW"
                elif ( [ "${'$'}GPU_PREF" = "auto" ] || [ "${'$'}GPU_PREF" = "panvk" ] ) && [ -r /dev/mali0 ] && [ -f /usr/share/vulkan/icd.d/panfrost_icd.aarch64.json ]; then
                  export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/panfrost_icd.aarch64.json
                  export MESA_LOADER_DRIVER_OVERRIDE=zink
                  export GALLIUM_DRIVER=zink
                  export MESA_VK_WSI_DEBUG=sw
                  export PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1
                  export LIBGL_KOPPER_DRI2=1
                  export KESTREL_GPU_MODE="MALI_PANVK_ZINK_HW"
                else
                  export LIBGL_ALWAYS_SOFTWARE=1
                  export GALLIUM_DRIVER=llvmpipe
                  export LP_NUM_THREADS=4
                  export KESTREL_GPU_MODE="SOFTWARE_LLVMPIPE"
                fi

                # Upgrade-Safe Kestrel Defaults in /etc/xdg/kestrel (NEVER clobbers user settings or KDE BreezeDark button palette!)
                mkdir -p /etc/xdg/kestrel "${'$'}XDG_CONFIG_HOME/gtk-3.0" "${'$'}XDG_CONFIG_HOME/gtk-4.0"
                cat > /etc/xdg/kestrel/baloofilerc <<'BCFG'
                [Basic Settings]
                Indexing-Enabled=false
                BCFG
                cat > /etc/xdg/kestrel/plasmarc <<'PCFG'
                [Theme]
                name=breeze-dark
                PCFG
                cat > /etc/xdg/kestrel/kwinrc <<'WCFG'
                [Compositing]
                Enabled=true
                AnimationSpeed=3
                [Windows]
                Placement=Centered
                WCFG
                # First-run-only complete BreezeDark seeding (preserves ALL 9 Qt6 color groups including [Colors:Button] & [Colors:Tooltip]!)
                if [ ! -f "${'$'}XDG_CONFIG_HOME/.kestrel_dark_seeded_v2" ]; then
                  rm -f "${'$'}XDG_CONFIG_HOME/kdeglobals" "${'$'}XDG_CONFIG_HOME/kwinrc"
                  command -v plasma-apply-colorscheme >/dev/null 2>&1 && plasma-apply-colorscheme BreezeDark >/dev/null 2>&1 || true
                  if command -v kwriteconfig6 >/dev/null 2>&1; then
                    kwriteconfig6 --file kdeglobals --group General --key AccentColor "255,78,42"
                    kwriteconfig6 --file kdeglobals --group Icons --key Theme "breeze-dark"
                    kwriteconfig6 --file kdeglobals --group KDE --key LookAndFeelPackage "org.kde.breezedark.desktop"
                    kwriteconfig6 --file kdeglobals --group KDE --key AnimationDurationFactor "0.45"
                  fi
                  cat > "${'$'}XDG_CONFIG_HOME/gtk-3.0/settings.ini" <<'GTK3'
                [Settings]
                gtk-application-prefer-dark-theme=1
                gtk-theme-name=Breeze-Dark
                gtk-icon-theme-name=breeze-dark
                GTK3
                  cp -f "${'$'}XDG_CONFIG_HOME/gtk-3.0/settings.ini" "${'$'}XDG_CONFIG_HOME/gtk-4.0/settings.ini"
                  touch "${'$'}XDG_CONFIG_HOME/.kestrel_dark_seeded_v2"
                fi

                if command -v kwin_wayland >/dev/null 2>&1 && command -v plasmashell >/dev/null 2>&1; then
                  export XDG_SESSION_TYPE=wayland
                  export XDG_CURRENT_DESKTOP=KDE
                  export KDE_SESSION_VERSION=6
                  export KDE_FULL_SESSION=true
                  export MOZ_ENABLE_WAYLAND=1
                  export MOZ_FAKE_NO_SANDBOX=1
                  export MOZ_DISABLE_CONTENT_SANDBOX=1
                  export MOZ_DISABLE_RDD_SANDBOX=1
                  export MOZ_DISABLE_GMP_SANDBOX=1
                  export MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1

                  # Compute logical KWin size so logical * scale == exact Xvfb W x H (zero bottom-panel clipping!)
                  LOGICAL_W=${'$'}(awk -v w="${'$'}W" -v s="${'$'}SCALE" 'BEGIN { printf "%d", (w / s) + 0.5 }')
                  LOGICAL_H=${'$'}(awk -v h="${'$'}H" -v s="${'$'}SCALE" 'BEGIN { printf "%d", (h / s) + 0.5 }')

                  # Launch real KDE Plasma 6 Wayland Compositor nested fullscreen inside zero-VNC :0
                  # KWIN_FORCE_SW_CURSOR=1 composites one single atomic cursor into KWin's backbuffer (zero flicker!)
                  env -u QT_QPA_PLATFORM -u WAYLAND_DISPLAY KWIN_COMPOSE=Q KWIN_FORCE_SW_CURSOR=1 kwin_wayland --x11-display :0 --socket wayland-0 --xwayland --width "${'$'}LOGICAL_W" --height "${'$'}LOGICAL_H" --scale "${'$'}SCALE" --no-lockscreen >/tmp/kwin_wayland.log 2>&1 &
                  echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
                    [ -S "${'$'}XDG_RUNTIME_DIR/wayland-0" ] && break
                    sleep 0.25
                  done

                  export WAYLAND_DISPLAY=wayland-0
                  export QT_QPA_PLATFORM=wayland
                  export GDK_BACKEND=wayland

                  # Start reverse Wayland -> Android clipboard watcher (UDP 127.0.0.1:47294)
                  if command -v wl-paste >/dev/null 2>&1; then
                    wl-paste --no-newline --watch python3 -c 'import sys,base64,socket; d=sys.stdin.buffer.read(8192); s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); d and s.sendto(b"CLIP "+base64.b64encode(d),("127.0.0.1",47294))' >/dev/null 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi

                  # Start Freedesktop D-Bus notification bridge -> Android status bar
                  if [ -x /usr/local/bin/kestrel-dbus-notifyd ] && command -v dbus-monitor >/dev/null 2>&1; then
                    /usr/local/bin/kestrel-dbus-notifyd >/dev/null 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi

                  # Restart xinputd with full Wayland + Adreno GPU env so PASTE / CLIP_SET / LAUNCH work seamlessly
                  if [ -x /usr/local/bin/kestrel-xinputd ]; then
                    pkill -9 -f kestrel-xinputd 2>/dev/null || true
                    DISPLAY=:0 /usr/local/bin/kestrel-xinputd >/tmp/xinputd.log 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi

                  # Run kbuildsycoca6 asynchronously only if cache missing (cuts ~1.5s off every desktop boot!)
                  if [ ! -f "${'$'}XDG_CACHE_HOME/ksycoca6_"* ] 2>/dev/null; then
                    command -v kbuildsycoca6 >/dev/null 2>&1 && kbuildsycoca6 >/dev/null 2>&1 &
                  fi
                  if [ -x /usr/lib/aarch64-linux-gnu/libexec/kactivitymanagerd ]; then
                    /usr/lib/aarch64-linux-gnu/libexec/kactivitymanagerd >/tmp/kamd.log 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi
                  if command -v kded6 >/dev/null 2>&1; then
                    kded6 >/tmp/kded6.log 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi
                  if [ -x /usr/local/bin/kestrel-brightness-dbus ]; then
                    /usr/local/bin/kestrel-brightness-dbus >/tmp/brightness_dbus.log 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                    sleep 0.25
                  fi
                  if [ -x /usr/lib/aarch64-linux-gnu/libexec/org_kde_powerdevil ]; then
                    /usr/lib/aarch64-linux-gnu/libexec/org_kde_powerdevil >/tmp/powerdevil.log 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi
                  if [ -x /usr/lib/aarch64-linux-gnu/libexec/xdg-desktop-portal-kde ]; then
                    /usr/lib/aarch64-linux-gnu/libexec/xdg-desktop-portal-kde >/dev/null 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi
                  sleep 0.35
                  QT_QUICK_BACKEND=software plasmashell --no-respawn >/tmp/plasmashell.log 2>&1 &
                  echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  (
                    if [ ! -f "${'$'}XDG_CONFIG_HOME/.kestrel_wallpaper_applied_v3" ] && [ -f /usr/share/wallpapers/Kestrel/kestrel-obsidian-flow.png ] && command -v plasma-apply-wallpaperimage >/dev/null 2>&1; then
                      for _w in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25; do
                        if command -v qdbus6 >/dev/null 2>&1 && qdbus6 org.kde.PlasmaShell /PlasmaShell >/dev/null 2>&1; then
                          sleep 0.8
                          if plasma-apply-wallpaperimage /usr/share/wallpapers/Kestrel/kestrel-obsidian-flow.png >/tmp/wallpaper.log 2>&1; then
                            touch "${'$'}XDG_CONFIG_HOME/.kestrel_wallpaper_applied_v3"
                          fi
                          break
                        fi
                        sleep 0.8
                      done
                    fi
                  ) &
                  if command -v konsole >/dev/null 2>&1; then
                    konsole -e bash -lc 'echo "=== KESTREL · KDE Plasma 6 + Wayland (${'$'}KESTREL_GPU_MODE) ==="; echo "XDG_SESSION_TYPE=${'$'}XDG_SESSION_TYPE | WAYLAND_DISPLAY=${'$'}WAYLAND_DISPLAY"; kwin_wayland --version; vulkaninfo --summary 2>/dev/null | grep -E "deviceName|apiVersion|driverInfo"; kctl ping; kctl status; exec bash' >/tmp/konsole.log 2>&1 &
                    echo ${'$'}! >> /run/kestrel/fb/desktop.pids
                  fi
                  echo "[Kestrel] KDE Plasma 6 + kwin_wayland started (${'$'}{W}x${'$'}{H}, GPU=${'$'}KESTREL_GPU_MODE)"
                elif command -v openbox >/dev/null 2>&1; then
                  xsetroot -solid "#161B26" -cursor_name left_ptr 2>/dev/null || true
                  openbox >/tmp/desktop.log 2>&1 &
                  sleep 0.5
                  command -v tint2 >/dev/null 2>&1 && tint2 >/dev/null 2>&1 &
                  command -v xterm >/dev/null 2>&1 && xterm -geometry 88x26+160+90 -fa DejaVuSansMono -fs 12 -bg "#0C0F14" -fg "#F3F5F8" -cr "#FF5A36" -title "Kestrel Debian 13 Desktop" -e "bash -lc 'kctl ping; kctl status; exec bash'" >/dev/null 2>&1 &
                fi
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        File(usrLocalBin, "kestrel-xinputd").apply {
            writeText(
                """
                #!/usr/bin/env python3
                import base64, ctypes, os, select, socket, subprocess, time
                os.environ["DISPLAY"] = ":0"
                x11 = ctypes.CDLL("libX11.so.6")
                xtst = ctypes.CDLL("libXtst.so.6")
                x11.XOpenDisplay.argtypes = [ctypes.c_char_p]
                x11.XOpenDisplay.restype = ctypes.c_void_p
                x11.XFlush.argtypes = [ctypes.c_void_p]
                x11.XStringToKeysym.argtypes = [ctypes.c_char_p]
                x11.XStringToKeysym.restype = ctypes.c_ulong
                x11.XKeysymToKeycode.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
                x11.XKeysymToKeycode.restype = ctypes.c_ubyte
                xtst.XTestFakeMotionEvent.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_ulong]
                xtst.XTestFakeRelativeMotionEvent.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_ulong]
                xtst.XTestFakeButtonEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint, ctypes.c_int, ctypes.c_ulong]
                xtst.XTestFakeKeyEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint, ctypes.c_int, ctypes.c_ulong]

                dpy = None
                for _ in range(40):
                    dpy = x11.XOpenDisplay(b":0")
                    if dpy:
                        break
                    time.sleep(0.1)
                if not dpy:
                    raise SystemExit("kestrel-xinputd: failed to open :0")

                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                sock.bind(("127.0.0.1", 47292))
                sock.setblocking(False)
                env = os.environ.copy()

                def tap_key(keysym_name):
                    if "+" in keysym_name:
                        subprocess.Popen(["xdotool", "key", "--clearmodifiers", keysym_name], env=env)
                        return
                    ks = x11.XStringToKeysym(keysym_name.encode("utf-8"))
                    if ks:
                        kc = x11.XKeysymToKeycode(dpy, ks)
                        if kc:
                            xtst.XTestFakeKeyEvent(dpy, kc, 1, 0)
                            xtst.XTestFakeKeyEvent(dpy, kc, 0, 0)
                            x11.XFlush(dpy)
                            return
                    subprocess.Popen(["xdotool", "key", "--clearmodifiers", keysym_name], env=env)

                def set_wayland_clipboard(text_bytes):
                    try:
                        p = subprocess.Popen(["wl-copy"], stdin=subprocess.PIPE, env=env)
                        p.stdin.write(text_bytes)
                        p.stdin.close()
                    except Exception:
                        pass

                def launch_app(name):
                    cmd_map = {
                        "konsole": ["konsole"],
                        "dolphin": ["dolphin"],
                        "chromium": ["/usr/local/bin/chromium"],
                        "browser": ["/usr/local/bin/chromium"],
                        "kate": ["kate"],
                        "sysmon": ["plasma-systemmonitor"],
                        "gwenview": ["gwenview"],
                        "settings": ["systemsettings"],
                        "vkcube": ["vkcube", "--wsi", "wayland"],
                    }
                    cmd = cmd_map.get(name)
                    if cmd:
                        subprocess.Popen(cmd, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

                while True:
                    select.select([sock], [], [])
                    batch = []
                    while True:
                        try:
                            data, _ = sock.recvfrom(8192)
                            msg = data.decode("utf-8", "ignore").strip()
                            if msg:
                                batch.append(msg)
                        except BlockingIOError:
                            break
                    coalesced = []
                    for msg in batch:
                        parts = msg.split(" ", 2)
                        op = parts[0]
                        if op == "MOVE" and coalesced and coalesced[-1][0] == "MOVE":
                            coalesced[-1] = parts
                        elif op == "MOVEREL" and coalesced and coalesced[-1][0] == "MOVEREL":
                            try:
                                prev = coalesced[-1]
                                coalesced[-1] = ["MOVEREL", str(int(prev[1]) + int(parts[1])), str(int(prev[2]) + int(parts[2]))]
                            except Exception:
                                coalesced.append(parts)
                        else:
                            coalesced.append(parts)
                    dirty = False
                    for parts in coalesced:
                        op = parts[0]
                        try:
                            if op == "MOVE" and len(parts) >= 3:
                                xtst.XTestFakeMotionEvent(dpy, -1, int(parts[1]), int(parts[2]), 0)
                                dirty = True
                            elif op == "MOVEREL" and len(parts) >= 3:
                                xtst.XTestFakeRelativeMotionEvent(dpy, int(parts[1]), int(parts[2]), 0)
                                dirty = True
                            elif op == "DOWN" and len(parts) >= 2:
                                xtst.XTestFakeButtonEvent(dpy, int(parts[1]), 1, 0)
                                dirty = True
                            elif op == "UP" and len(parts) >= 2:
                                xtst.XTestFakeButtonEvent(dpy, int(parts[1]), 0, 0)
                                dirty = True
                            elif op == "CLICK" and len(parts) >= 2:
                                btn = int(parts[1])
                                xtst.XTestFakeButtonEvent(dpy, btn, 1, 0)
                                xtst.XTestFakeButtonEvent(dpy, btn, 0, 0)
                                dirty = True
                            elif op == "SCROLL" and len(parts) >= 2:
                                delta = int(parts[1])
                                btn = 5 if delta > 0 else 4
                                for _ in range(min(abs(delta), 6)):
                                    xtst.XTestFakeButtonEvent(dpy, btn, 1, 0)
                                    xtst.XTestFakeButtonEvent(dpy, btn, 0, 0)
                                dirty = True
                            elif op == "HSCROLL" and len(parts) >= 2:
                                delta = int(parts[1])
                                btn = 7 if delta > 0 else 6
                                for _ in range(min(abs(delta), 6)):
                                    xtst.XTestFakeButtonEvent(dpy, btn, 1, 0)
                                    xtst.XTestFakeButtonEvent(dpy, btn, 0, 0)
                                dirty = True
                            elif op == "KEY" and len(parts) >= 2:
                                if dirty:
                                    x11.XFlush(dpy)
                                    dirty = False
                                tap_key(parts[1])
                            elif op == "TEXT" and len(parts) >= 2:
                                if dirty:
                                    x11.XFlush(dpy)
                                    dirty = False
                                subprocess.Popen(["xdotool", "type", "--delay", "0", parts[1]], env=env)
                            elif op == "CLIP_SET" and len(parts) >= 2:
                                set_wayland_clipboard(base64.b64decode(parts[1]))
                            elif op == "CLIP_IMG":
                                if os.path.exists("/run/kestrel/fb/clip.png"):
                                    with open("/run/kestrel/fb/clip.png", "rb") as f:
                                        p = subprocess.Popen(["wl-copy", "--type", "image/png"], stdin=subprocess.PIPE, env=env)
                                        p.stdin.write(f.read())
                                        p.stdin.close()
                            elif op == "PASTE" and len(parts) >= 2:
                                set_wayland_clipboard(base64.b64decode(parts[1]))
                                time.sleep(0.04)
                                subprocess.Popen(["xdotool", "key", "--clearmodifiers", "ctrl+shift+v"], env=env)
                            elif op == "PASTE_V" and len(parts) >= 2:
                                set_wayland_clipboard(base64.b64decode(parts[1]))
                                time.sleep(0.04)
                                subprocess.Popen(["xdotool", "key", "--clearmodifiers", "ctrl+v"], env=env)
                            elif op == "LAUNCH" and len(parts) >= 2:
                                launch_app(parts[1])
                            elif op == "LAUNCH_CMD" and len(parts) >= 2:
                                raw_cmd = base64.b64decode(parts[1]).decode("utf-8", "ignore").strip()
                                if raw_cmd:
                                    subprocess.Popen(["bash", "-lc", raw_cmd], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                        except Exception:
                            pass
                    if dirty:
                        x11.XFlush(dpy)
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        File(usrLocalBin, "kestrel-install-plasma6").apply {
            writeText(
                """
                #!/bin/bash
                set -e
                export DEBIAN_FRONTEND=noninteractive
                echo "[Kestrel] 正在通过中科大 Debian 13 镜像安装 KDE Plasma 6 Wayland 旗舰桌面..."
                apt-get update
                apt-get install -y --no-install-recommends xvfb xdotool dbus-x11 python3 plasma-desktop plasma-workspace kwin-wayland xwayland breeze breeze-icon-theme breeze-gtk-theme konsole dolphin systemsettings mesa-vulkan-drivers libgl1-mesa-dri wayland-utils fonts-noto-cjk locales
                echo "[Kestrel] KDE Plasma 6 Wayland 安装完成！执行 kestrel-desktop-start 即可零压缩直出桌面。"
                """.trimIndent() + "\n",
            )
            setExecutable(true, false)
        }
        File(homeDir, ".bashrc").writeText(
            """
            export TZ="${'$'}{TZ:-$tzId}"
            export PS1='\[\e[1;38;2;255;78;42m\]kestrel\[\e[0m\]@\[\e[1;38;2;46;229;157m\]debian\[\e[0m\]:\[\e[1;34m\]\w\[\e[0m\]# '
            alias ll='ls -la --color=auto'
            alias la='ls -A --color=auto'
            alias ls='ls --color=auto'
            alias grep='grep --color=auto'
            alias gs='git status -sb'
            [ -f /etc/profile.d/kestrel-proxy.sh ] && source /etc/profile.d/kestrel-proxy.sh
            if [ -r /dev/kgsl-3d0 ] && [ -f /usr/share/vulkan/icd.d/freedreno_icd.aarch64.json ]; then
              export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json
              export MESA_LOADER_DRIVER_OVERRIDE=zink
              export GALLIUM_DRIVER=zink
              export MESA_VK_WSI_DEBUG=sw
              export TU_DEBUG=noconform
              export LIBGL_KOPPER_DRI2=1
            fi
            """.trimIndent() + "\n",
        )
        File(rootfsDir, "etc/kestrel-gpu-mode").writeText(
            dev.kestrel.linux.KestrelApp.instance.prefs.gpuMode + "\n",
        )
        val vimrc = File(homeDir, ".vimrc")
        if (!vimrc.exists()) {
            vimrc.writeText(
                """
                set nocompatible
                syntax on
                set number
                set mouse=a
                set tabstop=4
                set shiftwidth=4
                set expandtab
                set autoindent
                set backspace=indent,eol,start
                """.trimIndent() + "\n",
            )
        }
    }

    private fun appendHostSeamlessBinds(argList: MutableList<String>) {
        val hostRunDir = File(context.filesDir, "kestrel-runtime/run").apply { mkdirs() }
        val sysBatDir = File(hostRunDir, "sys_battery").apply { mkdirs() }
        argList.addAll(
            listOf(
                "-b", "${hostRunDir.absolutePath}:/run/kestrel/host",
                "-b", "${sysBatDir.absolutePath}:/sys/class/power_supply/BAT0",
            ),
        )
        if (Environment.isExternalStorageManager()) {
            val ext = Environment.getExternalStorageDirectory()
            listOf("Download", "Documents", "Pictures").forEach { sub ->
                val dir = File(ext, sub)
                if (dir.exists() && dir.isDirectory) {
                    argList.addAll(listOf("-b", "${dir.absolutePath}:/mnt/android/$sub"))
                }
            }
        }
    }

    private fun spawnPtyTab(prootBin: File, title: String): TerminalTabInfo? {
        val hasDebianShell = File(rootfsDir, "bin/bash").exists() || File(rootfsDir, "bin/sh").exists()
        val loaderPath = nativeBin("libproot_loader.so")
        val exePath: String
        val args: Array<String>
        val envList = mutableListOf(
            "HOME=/home",
            "USER=root",
            "TZ=${TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" }}",
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            "LC_CTYPE=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LD_LIBRARY_PATH=${context.applicationInfo.nativeLibraryDir}",
            "PROOT_TMP_DIR=${tmpDir.absolutePath}",
            "PROOT_NO_SECCOMP=1",
            "KESTREL_GUESTD_ADDR=127.0.0.1:47291",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "GALLIUM_DRIVER=zink",
        )
        if (loaderPath.exists()) {
            envList.add("PROOT_LOADER=${loaderPath.absolutePath}")
        }

        val useChroot = hasDebianShell && resolveUseRootChroot() && ensureChrootBindMounts()
        _isUsingRootChroot.value = useChroot
        val gpuPref = dev.kestrel.linux.KestrelApp.instance.prefs.gpuMode
        if (useChroot) {
            val guestShell = if (File(rootfsDir, "bin/bash").exists()) "/bin/bash" else "/bin/sh"
            val tz = TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" }
            val chrootCmd = "env HOME=/home USER=root TZ='$tz' TERM=xterm-256color COLORTERM=truecolor " +
                "LANG=C.UTF-8 LC_ALL=C.UTF-8 LC_CTYPE=C.UTF-8 " +
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                "KESTREL_GUESTD_ADDR=127.0.0.1:47291 KESTREL_GPU_PREF='$gpuPref' " +
                "chroot '${rootfsDir.absolutePath}' $guestShell -i"
            val suPath = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
                .firstOrNull { File(it).exists() } ?: "su"
            exePath = suPath
            args = arrayOf("-c", chrootCmd)
        } else if (prootBin.exists() && hasDebianShell) {
            val guestShell = if (File(rootfsDir, "bin/bash").exists()) "/bin/bash" else "/bin/sh"
            val argList = mutableListOf(
                "--link2symlink",
                "-0",
                "-r", rootfsDir.absolutePath,
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-b", "/system",
                "-b", "/apex",
            )
            if (File("/linkerconfig").exists()) {
                argList.add("-b")
                argList.add("/linkerconfig")
            }
            argList.addAll(
                listOf(
                    "-b", "${homeDir.absolutePath}:/home",
                    "-b", "${fbDir.absolutePath}:/run/kestrel/fb",
                    "-b", "${File(tmpDir, "shm").apply { mkdirs() }.absolutePath}:/dev/shm",
                    "-b", "${context.applicationInfo.nativeLibraryDir}:/kestrel-bin",
                ),
            )
            appendHostSeamlessBinds(argList)
            argList.addAll(listOf("-w", "/home", guestShell, "-i"))
            exePath = prootBin.absolutePath
            args = argList.toTypedArray()
        } else {
            exePath = "/system/bin/sh"
            args = arrayOf("-i")
        }

        val handle = KestrelNativeBridge.termCreate(currentCols, currentRows)
        val sid = KestrelNativeBridge.ptySpawn(
            executable = exePath,
            args = args,
            envVars = envList.toTypedArray(),
            cwd = homeDir.absolutePath,
            cols = currentCols,
            rows = currentRows,
        )
        if (sid <= 0) {
            if (handle != 0L) KestrelNativeBridge.termDestroy(handle)
            return null
        }

        val tabId = nextTabId++
        val tab = TerminalTabInfo(id = tabId, title = title, ptySessionId = sid, termHandle = handle)
        tab.readerJob = scope.launch(Dispatchers.IO) {
            while (true) {
                val chunk = KestrelNativeBridge.ptyRead(sid, 8192) ?: break
                if (chunk.isNotEmpty()) {
                    var dsrResponse: ByteArray? = null
                    synchronized(termLock) {
                        KestrelNativeBridge.termFeed(handle, chunk)
                        dsrResponse = KestrelNativeBridge.termTakeResponses(handle)
                        if (_activeTabId.value == tabId) {
                            _renderFrame.value = KestrelNativeBridge.termRenderFrame(handle)
                        }
                    }
                    if (dsrResponse != null && dsrResponse!!.isNotEmpty()) {
                        KestrelNativeBridge.ptyWrite(sid, dsrResponse!!)
                    }
                }
            }
        }
        return tab
    }

    private fun launchNativePtyShell(prootBin: File) {
        closePtySession()
        val tab = spawnPtyTab(prootBin, "终端 1")
        if (tab == null) {
            _bootState.value = ContainerBootState.ERROR
            _statusBanner.value = "PTY 拉起失败"
            return
        }
        synchronized(termLock) {
            _tabs.value = listOf(tab)
            activateTabLocked(tab)
        }
        _bootState.value = ContainerBootState.READY

        val queued = pendingPostBootCommand
        pendingPostBootCommand = null
        if (queued != null) {
            sendCommand(queued)
        } else {
            sendCommand("clear && kctl ping && kctl status")
        }
    }

    fun isDesktopInstalled(): Boolean =
        File(rootfsDir, "usr/bin/Xvfb").exists() &&
            File(rootfsDir, "usr/bin/kwin_wayland").exists() &&
            File(rootfsDir, "usr/bin/plasmashell").exists()

    fun isDesktopRunning(): Boolean {
        val fb = File(fbDir, "Xvfb_screen0")
        if (!fb.exists() || fb.length() < 100_000L) return false
        val pidFile = File(fbDir, "xvfb.pid")
        val pid = runCatching { pidFile.readText().trim().toIntOrNull() }.getOrNull() ?: return false
        return File("/proc/$pid").exists()
    }

    fun collectActiveDesktopPids(): Set<Int> {
        val pids = mutableSetOf<Int>()
        listOf("desktop.pids", "xvfb.pid").forEach { name ->
            val f = File(fbDir, name)
            if (f.exists()) {
                runCatching {
                    f.readLines().forEach { line ->
                        line.trim().toIntOrNull()?.let { if (it > 1 && File("/proc/$it").exists()) pids.add(it) }
                    }
                }
            }
        }
        return pids
    }

    /** True POSIX SIGSTOP freeze for desktop & container process tree (zero idle CPU). */
    fun freezeProcessTree(): Int {
        var count = 0
        collectActiveDesktopPids().forEach { pid ->
            runCatching {
                Os.kill(pid, OsConstants.SIGSTOP)
                count++
            }
        }
        return count
    }

    /** True POSIX SIGCONT instant (<50ms) thaw for frozen process tree. */
    fun thawProcessTree(): Int {
        var count = 0
        collectActiveDesktopPids().forEach { pid ->
            runCatching {
                Os.kill(pid, OsConstants.SIGCONT)
                count++
            }
        }
        return count
    }

    fun stopDesktopProcesses() {
        killDesktopSession()
    }

    private fun pickFastestChinaMirror(): String {
        val candidates = listOf(
            "tencent" to "http://mirrors.cloud.tencent.com/debian/dists/trixie/InRelease",
            "ustc" to "http://mirrors.ustc.edu.cn/debian/dists/trixie/InRelease",
            "tsinghua" to "http://mirrors.tuna.tsinghua.edu.cn/debian/dists/trixie/InRelease",
            "aliyun" to "http://mirrors.aliyun.com/debian/dists/trixie/InRelease",
        )
        var bestKey = "tencent"
        var bestMs = Long.MAX_VALUE
        for ((key, url) in candidates) {
            val start = System.currentTimeMillis()
            val ok = runCatching {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 2_000
                    readTimeout = 2_000
                    instanceFollowRedirects = true
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..399
            }.getOrDefault(false)
            val elapsed = System.currentTimeMillis() - start
            if (ok && elapsed < bestMs) {
                bestMs = elapsed
                bestKey = key
            }
        }
        return bestKey
    }

    private fun writeAptMirrorSync(mirrorKey: String) {
        // Use HTTP (still 100% GPG-verified by debian-archive-keyring.gpg + SHA256 per .deb)
        // to eliminate TLS/SNI throttling and overhead across Chinese mobile/regional ISPs.
        val host = when (mirrorKey) {
            "ustc" -> "http://mirrors.ustc.edu.cn/debian"
            "aliyun" -> "http://mirrors.aliyun.com/debian"
            "tencent" -> "http://mirrors.cloud.tencent.com/debian"
            "debian" -> "http://deb.debian.org/debian"
            else -> "http://mirrors.tuna.tsinghua.edu.cn/debian"
        }
        val secHost = when (mirrorKey) {
            "ustc" -> "http://mirrors.ustc.edu.cn/debian-security"
            "aliyun" -> "http://mirrors.aliyun.com/debian-security"
            "tencent" -> "http://mirrors.cloud.tencent.com/debian-security"
            "debian" -> "http://deb.debian.org/debian-security"
            else -> "http://mirrors.tuna.tsinghua.edu.cn/debian-security"
        }
        writeResolvAndAptNetConfig()
        val sourcesDir = File(rootfsDir, "etc/apt/sources.list.d").apply { mkdirs() }
        File(rootfsDir, "etc/apt/sources.list").apply {
            writeText("")
            setReadable(true, false)
        }
        File(sourcesDir, "debian.sources").apply {
            writeText(
                """
                Types: deb
                URIs: $host
                Suites: trixie trixie-updates
                Components: main contrib non-free non-free-firmware
                Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

                Types: deb
                URIs: $secHost
                Suites: trixie-security
                Components: main contrib non-free non-free-firmware
                Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
                """.trimIndent() + "\n",
            )
            setReadable(true, false)
        }
    }

    /** One-tap domestic Debian 13 (Trixie) APT mirror switch (also refreshes DNS & IPv4/root APT config). */
    fun applyAptMirror(mirrorKey: String, onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val resolved = if (mirrorKey == "auto") pickFastestChinaMirror() else mirrorKey
            writeAptMirrorSync(resolved)
            runCatching { File(rootfsDir, "etc/kestrel-apt-initialized").writeText("$resolved\n") }
            val label = when (resolved) {
                "tencent" -> "腾讯云"
                "ustc" -> "中科大"
                "tsinghua" -> "清华"
                "aliyun" -> "阿里云"
                else -> "官方源"
            }
            onDone(if (mirrorKey == "auto") "测速已自动切换至最快的 $label 源" else "已切换 Debian 13 镜像源至 $label")
        }
    }

    fun isLocalTcpPortOpen(port: Int): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 200)
            true
        }
    }.getOrDefault(false)

    fun refreshSshdStatus(): Boolean {
        val alive = isLocalTcpPortOpen(2222)
        if (_sshdRunning.value != alive) {
            _sshdRunning.value = alive
        }
        return alive
    }

    /** Start or stop real unprivileged OpenSSH server on port 2222 via dedicated background PRoot process (independent of PTY). */
    fun setSshServerEnabled(enabled: Boolean, onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            if (!enabled) {
                runCatching { sshdProotProcess?.destroyForcibly() }
                sshdProotProcess = null
                val pidFile = File(rootfsDir, "run/sshd/kestrel.pid")
                runCatching {
                    pidFile.readText().trim().toIntOrNull()?.let { if (it > 1) android.os.Process.killProcess(it) }
                    pidFile.delete()
                }
                _sshdRunning.value = false
                runCatching { dev.kestrel.linux.KestrelApp.instance.prefs.sshdEnabled = false }
                onDone("已停止端口 2222 的 OpenSSH 服务")
                return@launch
            }

            if (isLocalTcpPortOpen(2222)) {
                _sshdRunning.value = true
                runCatching { dev.kestrel.linux.KestrelApp.instance.prefs.sshdEnabled = true }
                onDone("OpenSSH 已在端口 2222 运行中")
                return@launch
            }

            if (!File(rootfsDir, "usr/sbin/sshd").exists()) {
                _sshdRunning.value = false
                runCatching { dev.kestrel.linux.KestrelApp.instance.prefs.sshdEnabled = false }
                onDone("Debian 内尚未安装 openssh-server，请先进入一次桌面或终端安装")
                return@launch
            }

            runCatching { sshdProotProcess?.destroyForcibly() }
            sshdProotProcess = null
            tmpDir.mkdirs()
            homeDir.mkdirs()

            val prootBin = nativeBin("libproot.so")
            val loaderPath = nativeBin("libproot_loader.so")
            val argList = mutableListOf(
                prootBin.absolutePath,
                "--link2symlink",
                "-0",
                "-r", rootfsDir.absolutePath,
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-b", "/system",
                "-b", "/apex",
                "-b", "${homeDir.absolutePath}:/home",
            )
            if (File("/linkerconfig").exists()) {
                argList.add("-b")
                argList.add("/linkerconfig")
            }
            val sshCmd = "mkdir -p /run/sshd /home/.ssh && chmod 700 /home/.ssh && " +
                "[ -f /etc/ssh/ssh_host_ed25519_key ] || /usr/bin/ssh-keygen -t ed25519 -f /etc/ssh/ssh_host_ed25519_key -N '' >/dev/null 2>&1; " +
                "echo 'root:kestrel' | /usr/sbin/chpasswd 2>/dev/null || true; " +
                "exec /usr/sbin/sshd -D -e -p 2222 -h /etc/ssh/ssh_host_ed25519_key " +
                "-o ListenAddress=0.0.0.0 -o PermitRootLogin=yes -o PasswordAuthentication=yes -o UsePAM=no -o StrictModes=no -o PidFile=/run/sshd/kestrel.pid"
            argList.addAll(listOf("-w", "/home", "/bin/bash", "-c", sshCmd))

            val proc = runCatching {
                ProcessBuilder(argList).apply {
                    environment().apply {
                        put("HOME", "/home")
                        put("USER", "root")
                        put("LANG", "C.UTF-8")
                        put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                        put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
                        put("PROOT_TMP_DIR", tmpDir.absolutePath)
                        put("PROOT_NO_SECCOMP", "1")
                        if (loaderPath.exists()) put("PROOT_LOADER", loaderPath.absolutePath)
                    }
                    redirectErrorStream(true)
                }.start()
            }.getOrNull()

            sshdProotProcess = proc
            var listening = false
            repeat(22) {
                if (isLocalTcpPortOpen(2222)) {
                    listening = true
                    return@repeat
                }
                if (proc != null && !proc.isAlive) return@repeat
                kotlinx.coroutines.delay(150)
            }
            _sshdRunning.value = listening
            runCatching { dev.kestrel.linux.KestrelApp.instance.prefs.sshdEnabled = listening }
            if (listening) {
                onDone("OpenSSH 已在端口 2222 启动（默认密码 kestrel，支持公钥免密）")
            } else {
                val errLine = runCatching {
                    proc?.inputStream?.bufferedReader()?.readText()?.lines()?.lastOrNull { it.isNotBlank() }
                }.getOrNull().orEmpty()
                runCatching { proc?.destroyForcibly() }
                sshdProotProcess = null
                onDone(if (errLine.isNotBlank()) "OpenSSH 启动失败：$errLine" else "OpenSSH 启动失败，请检查端口 2222")
            }
        }
    }

    fun appendSshAuthorizedKey(pubKey: String, onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val clean = pubKey.trim()
            if (!clean.startsWith("ssh-")) {
                onDone("公钥格式无效（应以 ssh-ed25519 或 ssh-rsa 开头）")
                return@launch
            }
            val sshDir = File(homeDir, ".ssh").apply { mkdirs() }
            val authFile = File(sshDir, "authorized_keys")
            val existing = if (authFile.exists()) authFile.readText() else ""
            if (!existing.contains(clean)) {
                authFile.appendText(if (existing.isEmpty() || existing.endsWith("\n")) "$clean\n" else "\n$clean\n")
            }
            onDone("已写入 ~/.ssh/authorized_keys，可直接免密登录")
        }
    }

    fun calculateStorageUsageMb(): Pair<Long, Long> {
        fun dirSize(f: File): Long {
            if (!f.exists()) return 0L
            return f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        val sysMb = dirSize(rootfsDir) / (1024L * 1024L)
        val homeMb = dirSize(homeDir) / (1024L * 1024L)
        return sysMb to homeMb
    }

    fun cleanAptCache(onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val archives = File(rootfsDir, "var/cache/apt/archives")
            var freedBytes = 0L
            if (archives.exists()) {
                archives.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".deb")) {
                        freedBytes += f.length()
                        f.delete()
                    }
                }
            }
            val freedMb = (freedBytes / (1024L * 1024L))
            onDone("已清理 APT 缓存，释放 ${freedMb} MB 空间")
        }
    }

    fun resetKdeConfigKeepApps(onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            killDesktopSession()
            val cfg = File(homeDir, ".config")
            listOf("plasma-org.kde.plasma.desktop-appletsrc", "plasmashellrc", "kwinrc", "plasmarc", "kdeglobals").forEach {
                File(cfg, it).delete()
            }
            onDone("已重置 KDE 桌面布局与主题配置，所有已装应用与 /home 文件完好")
        }
    }

    fun killDesktopSession() {
        runCatching { desktopProotProcess?.destroyForcibly() }
        desktopProotProcess = null
        val pids = mutableSetOf<Int>()
        listOf("desktop.pids", "xvfb.pid").forEach { name ->
            val f = File(fbDir, name)
            if (f.exists()) {
                runCatching {
                    f.readLines().forEach { line ->
                        line.trim().toIntOrNull()?.let { if (it > 1) pids.add(it) }
                    }
                }
            }
        }
        pids.forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
        File(fbDir, "Xvfb_screen0").delete()
        File(fbDir, "xvfb.pid").delete()
        File(fbDir, "desktop.pids").delete()
    }

    fun launchOrInstallDesktop(
        width: Int = 1280,
        height: Int = 720,
        scale: Float = 1.0f,
        forceRestart: Boolean = false,
        onStatusMessage: (String) -> Unit = {},
        onReadyToOpenActivity: () -> Unit,
    ) {
        if (isDesktopInstalled()) {
            // Instant <50ms re-attach when Plasma 6 Wayland is already running in background!
            if (!forceRestart && isDesktopRunning()) {
                onReadyToOpenActivity()
                return
            }
            if (!desktopLaunching.compareAndSet(false, true)) {
                onStatusMessage("桌面正在启动中，请稍候，无需重复点击")
                return
            }
            _desktopSetupState.value = DesktopSetupState.STARTING_DESKTOP
            _desktopSetupHint.value = "正在启动 KDE Plasma 6 桌面..."
            scope.launch(Dispatchers.IO) {
                try {
                    rootfsDir.mkdirs()
                    homeDir.mkdirs()
                    tmpDir.mkdirs()
                    fbDir.mkdirs()
                    killDesktopSession()
                    kotlinx.coroutines.delay(200)
                    startGuestDaemonIfNeeded(nativeBin("libkestrel_guestd.so"))
                    ensureRootfsConfig(nativeBin("libkctl.so"))

                    val gpuPref = dev.kestrel.linux.KestrelApp.instance.prefs.gpuMode
                    val scaleStr = String.format(Locale.US, "%.2f", scale)
                    val useChroot = resolveUseRootChroot() && ensureChrootBindMounts()
                    _isUsingRootChroot.value = useChroot
                    if (useChroot) {
                        val tz = TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" }
                        val suPath = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
                            .firstOrNull { File(it).exists() } ?: "su"
                        val chrootCmd = "env HOME=/home USER=root TZ='$tz' LANG=C.UTF-8 LC_ALL=C.UTF-8 " +
                            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                            "KESTREL_GUESTD_ADDR=127.0.0.1:47291 KESTREL_GPU_PREF='$gpuPref' " +
                            "chroot '${rootfsDir.absolutePath}' /usr/local/bin/kestrel-desktop-start $width $height $scaleStr"
                        desktopProotProcess = ProcessBuilder(suPath, "-c", chrootCmd)
                            .redirectErrorStream(true)
                            .start()
                    } else {
                        val prootBin = nativeBin("libproot.so")
                        val loaderPath = nativeBin("libproot_loader.so")
                        val argList = mutableListOf(
                            prootBin.absolutePath,
                            "--link2symlink",
                            "-0",
                            "-r", rootfsDir.absolutePath,
                            "-b", "/dev",
                            "-b", "/proc",
                            "-b", "/sys",
                            "-b", "/system",
                            "-b", "/apex",
                        )
                        if (File("/linkerconfig").exists()) {
                            argList.add("-b")
                            argList.add("/linkerconfig")
                        }
                        argList.addAll(
                            listOf(
                                "-b", "${homeDir.absolutePath}:/home",
                                "-b", "${fbDir.absolutePath}:/run/kestrel/fb",
                                "-b", "${File(tmpDir, "shm").apply { mkdirs() }.absolutePath}:/dev/shm",
                                "-b", "${context.applicationInfo.nativeLibraryDir}:/kestrel-bin",
                            ),
                        )
                        appendHostSeamlessBinds(argList)
                        argList.addAll(
                            listOf(
                                "-w", "/home",
                                "/usr/local/bin/kestrel-desktop-start",
                                width.toString(),
                                height.toString(),
                                scaleStr,
                            ),
                        )
                        desktopProotProcess = ProcessBuilder(argList).apply {
                            environment().apply {
                                put("HOME", "/home")
                                put("USER", "root")
                                put("TZ", TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" })
                                put("LANG", "C.UTF-8")
                                put("LC_ALL", "C.UTF-8")
                                put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                                put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
                                put("PROOT_TMP_DIR", tmpDir.absolutePath)
                                put("PROOT_NO_SECCOMP", "1")
                                put("KESTREL_GUESTD_ADDR", "127.0.0.1:47291")
                                put("KESTREL_GPU_PREF", gpuPref)
                                if (loaderPath.exists()) {
                                    put("PROOT_LOADER", loaderPath.absolutePath)
                                }
                            }
                            redirectErrorStream(true)
                        }.start()
                    }

                    val fb = File(fbDir, "Xvfb_screen0")
                    repeat(50) {
                        if (fb.exists() && fb.length() > 100_000) return@repeat
                        kotlinx.coroutines.delay(150)
                    }
                    kotlinx.coroutines.delay(500)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onReadyToOpenActivity()
                    }
                } finally {
                    desktopLaunching.set(false)
                    _desktopSetupState.value = DesktopSetupState.IDLE
                    _desktopSetupHint.value = ""
                }
            }
        } else {
            if (_bootState.value == ContainerBootState.EXTRACTING_ROOTFS && desktopInstalling.get()) {
                onStatusMessage("正在准备 Debian 13 基础环境并安装桌面，请耐心等待，无需重复点击")
                return
            }
            if (!desktopInstalling.compareAndSet(false, true)) {
                onStatusMessage("桌面环境正在安装中，请勿重复点击，可在终端查看实时进度")
                return
            }
            _desktopSetupState.value = DesktopSetupState.INSTALLING_DESKTOP
            _desktopSetupHint.value = "首次安装桌面环境中..."
            onStatusMessage("首次初始化桌面环境，正在后台安装中，请耐心等待...")

            scope.launch(Dispatchers.IO) {
                try {
                    if (!isRootfsInstalled()) {
                        _desktopSetupState.value = DesktopSetupState.PREPARING_ROOTFS
                        _desktopSetupHint.value = "正在准备 Debian 13 基础环境..."
                        if (_bootState.value != ContainerBootState.EXTRACTING_ROOTFS) {
                            bootAndAttachShell()
                        }
                        // Wait for rootfs download + extraction to finish cleanly
                        repeat(600) {
                            if (isRootfsInstalled() && _bootState.value == ContainerBootState.READY) return@repeat
                            if (_bootState.value == ContainerBootState.ERROR) return@repeat
                            kotlinx.coroutines.delay(500)
                        }
                        if (!isRootfsInstalled()) {
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                onStatusMessage("Debian 13 基础环境未就绪，请检查网络后重试")
                            }
                            return@launch
                        }
                    } else if (_bootState.value == ContainerBootState.IDLE || ptySessionId <= 0) {
                        bootAndAttachShell()
                        repeat(60) {
                            if (ptySessionId > 0 && _bootState.value == ContainerBootState.READY) return@repeat
                            kotlinx.coroutines.delay(250)
                        }
                    }

                    if (!isRootfsInstalled() || ptySessionId <= 0) {
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            onStatusMessage("终端尚未就绪，请稍候重试")
                        }
                        return@launch
                    }

                    _desktopSetupState.value = DesktopSetupState.INSTALLING_DESKTOP
                    _desktopSetupHint.value = "正在安装 KDE Plasma 6 桌面..."
                    // Refresh active Wi-Fi/5G DNS & APT ForceIPv4/root sandbox right before apt-get
                    writeResolvAndAptNetConfig()
                    val hostLocale = resolveHostLinuxLocale()
                    val localeGenCmd =
                        "sed -i 's/^# *en_US.UTF-8 UTF-8/en_US.UTF-8 UTF-8/' /etc/locale.gen && " +
                            "sed -i 's/^# *${hostLocale.locale} UTF-8/${hostLocale.locale} UTF-8/' /etc/locale.gen && " +
                            "grep -q '^${hostLocale.locale} UTF-8' /etc/locale.gen || echo '${hostLocale.locale} UTF-8' >> /etc/locale.gen && " +
                            "locale-gen"
                    sendCommand(
                        "command -v apt-get >/dev/null || { echo '[Kestrel] 错误：当前不在 Debian 环境中，已中止安装'; exit 1; }; " +
                            "DEBIAN_FRONTEND=noninteractive apt-get update && " +
                            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " +
                            "xvfb xdotool dbus-x11 python3 wl-clipboard plasma-desktop plasma-workspace kwin-wayland xwayland " +
                            "breeze breeze-icon-theme breeze-gtk-theme konsole dolphin systemsettings kinfocenter " +
                            "plasma-pa powerdevil plasma-nm kscreen kde-config-gtk-style kde-config-screenlocker xdg-desktop-portal-kde libkf6config-bin qdbus-qt6 kde-cli-tools " +
                            "kwin-addons plasma-widgets-addons plasma-wallpapers-addons plasma-runners-addons kio-extras ffmpegthumbs kdegraphics-thumbnailers kde-spectacle okular " +
                            "pipewire-bin libpipewire-0.3-common " +
                            "chromium chromium-l10n kate plasma-systemmonitor gwenview ark kcalc " +
                            "pulseaudio pulseaudio-utils fonts-noto-cjk fonts-jetbrains-mono fonts-noto-color-emoji locales " +
                            "mesa-vulkan-drivers libgl1-mesa-dri vulkan-tools mesa-utils wayland-utils " +
                            "sudo git curl wget neovim htop tmux fastfetch openssh-server adb python3-dbus python3-gi && " +
                            "$localeGenCmd && apt-get clean && " +
                            "kestrel-desktop-start $width $height ${String.format(Locale.US, "%.2f", scale)}",
                    )

                    // Watch until KDE Plasma 6 installation completes and framebuffer becomes live
                    repeat(900) {
                        if (isDesktopInstalled() && isDesktopRunning()) {
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                onStatusMessage("桌面环境安装完成，正在进入 Plasma 6")
                                onReadyToOpenActivity()
                            }
                            return@launch
                        }
                        kotlinx.coroutines.delay(2000)
                    }
                } finally {
                    desktopInstalling.set(false)
                    _desktopSetupState.value = DesktopSetupState.IDLE
                    _desktopSetupHint.value = ""
                }
            }
        }
    }

    fun installScenePack(packId: String) {
        val cmd = when (packId) {
            "desktop_cn" -> "DEBIAN_FRONTEND=noninteractive apt-get update && " +
                "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " +
                "chromium chromium-l10n kate plasma-systemmonitor kinfocenter gwenview ark kcalc " +
                "pulseaudio pulseaudio-utils fonts-jetbrains-mono fonts-noto-color-emoji wl-clipboard && " +
                "sed -i 's/^# *zh_CN.UTF-8 UTF-8/zh_CN.UTF-8 UTF-8/' /etc/locale.gen && locale-gen && apt-get clean"
            "dev_fullstack" -> "DEBIAN_FRONTEND=noninteractive apt-get update && " +
                "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " +
                "sudo git curl wget neovim htop tmux fastfetch openssh-server build-essential cmake python3-pip nodejs npm && apt-get clean"
            "student_cs" -> "DEBIAN_FRONTEND=noninteractive apt-get update && " +
                "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " +
                "gcc g++ clang gdb cmake make valgrind strace htop python3 && apt-get clean"
            else -> "echo 'Unknown scene pack: $packId'"
        }
        sendCommand(cmd)
    }

    fun sendCommand(cmd: String) {
        scope.launch(Dispatchers.IO) {
            if (ptySessionId <= 0) {
                pendingPostBootCommand = cmd
                bootAndAttachShell()
                return@launch
            }
            KestrelNativeBridge.ptyWrite(ptySessionId, "$cmd\r".toByteArray(Charsets.UTF_8))
        }
    }

    fun sendRawBytes(bytes: ByteArray) {
        scope.launch(Dispatchers.IO) {
            if (ptySessionId > 0) {
                KestrelNativeBridge.ptyWrite(ptySessionId, bytes)
            }
        }
    }

    /**
     * Chunked PTY paste safe for 1000+ byte OAuth URLs and multi-line snippets.
     * Normalizes LF to CR for raw-mode TUIs and paces writes in 128-byte slices
     * so the Linux N_TTY canonical buffer never drops bytes.
     */
    fun sendPasteText(raw: String) {
        val cleaned = raw.trimEnd('\r', '\n').replace("\r\n", "\r").replace('\n', '\r')
        if (cleaned.isEmpty()) return
        val bytes = cleaned.toByteArray(Charsets.UTF_8)
        scope.launch(Dispatchers.IO) {
            val sid = ptySessionId
            if (sid <= 0) return@launch
            var offset = 0
            while (offset < bytes.size) {
                val end = (offset + 128).coerceAtMost(bytes.size)
                KestrelNativeBridge.ptyWrite(sid, bytes.copyOfRange(offset, end))
                offset = end
                if (offset < bytes.size) {
                    kotlinx.coroutines.delay(4)
                }
            }
        }
    }

    fun refreshSnapshots() {
        snapshotsDir.mkdirs()
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val items = snapshotsDir.listFiles { f -> f.isFile && f.name.endsWith(".tgz") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                SnapshotItem(
                    id = f.nameWithoutExtension,
                    name = f.nameWithoutExtension,
                    createdAt = fmt.format(Date(f.lastModified())),
                    sizeMb = (f.length() / (1024L * 1024L)).coerceAtLeast(1L),
                    note = "Debian 13 系统层快照 · /home 隔离保护",
                )
            }
            ?: emptyList()
        _snapshots.value = items
    }

    fun createSnapshot(label: String, onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            snapshotsDir.mkdirs()
            val safe = label.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "snap_${System.currentTimeMillis() / 1000}" }
            val outFile = File(snapshotsDir, "$safe.tgz")
            val p = ProcessBuilder(
                "/system/bin/tar",
                "-czf",
                outFile.absolutePath,
                "-C",
                rootfsDir.absolutePath,
                "etc",
                "var/lib/dpkg",
            ).redirectErrorStream(true).start()
            val rc = p.waitFor()
            refreshSnapshots()
            onDone(if (rc == 0) "已创建快照 $safe (${outFile.length() / 1024} KB)" else "快照失败 rc=$rc")
        }
    }

    fun deleteSnapshot(snapshotId: String, onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val file = File(snapshotsDir, "$snapshotId.tgz")
            if (!file.exists()) {
                onDone("未找到快照: $snapshotId")
                return@launch
            }
            val mb = (file.length() / (1024L * 1024L)).coerceAtLeast(1L)
            val ok = file.delete()
            refreshSnapshots()
            onDone(if (ok) "已删除快照 $snapshotId，释放约 ${mb} MB" else "删除快照失败")
        }
    }

    /**
     * Upgrade-safe versioned runtime migration:
     * Saves a lightweight pre-upgrade rollback point of `/usr/local/bin/kestrel-*` & `/etc/xdg/kestrel`
     * whenever the bundled runtime schema advances, NEVER touching `/home` or user `~/.config`.
     */
    fun runIdempotentSchemaMigrationIfNeeded() {
        val targetVersion = 1
        val verFile = File(rootfsDir, "etc/kestrel-schema-version")
        val installed = runCatching { verFile.readText().trim().toIntOrNull() }.getOrNull() ?: 0
        if (installed >= targetVersion) return
        if (installed > 0) {
            snapshotsDir.mkdirs()
            val backup = File(snapshotsDir, "auto_pre_upgrade_v$installed.tgz")
            runCatching {
                ProcessBuilder(
                    "/system/bin/tar",
                    "-czf",
                    backup.absolutePath,
                    "-C",
                    rootfsDir.absolutePath,
                    "etc/xdg/kestrel",
                    "usr/local/bin",
                ).redirectErrorStream(true).start().waitFor()
            }
        }
        verFile.parentFile?.mkdirs()
        runCatching { verFile.writeText("$targetVersion\n") }
    }

    fun rollbackSnapshot(snapshotId: String, onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val file = File(snapshotsDir, "$snapshotId.tgz")
            if (!file.exists()) {
                onDone("未找到快照: $snapshotId")
                return@launch
            }
            val p = ProcessBuilder(
                "/system/bin/tar",
                "-xzf",
                file.absolutePath,
                "-C",
                rootfsDir.absolutePath,
                "--no-same-owner",
            ).redirectErrorStream(true).start()
            val rc = p.waitFor()
            onDone(if (rc == 0) "已秒级回滚系统至 $snapshotId（/home 完好）" else "回滚失败 rc=$rc")
        }
    }

    fun factoryResetKeepHome(onDone: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            closePtySession()
            rootfsDir.deleteRecursively()
            rootfsDir.mkdirs()
            extractBundledRootfsIfPresent()
            ensureRootfsConfig(nativeBin("libkctl.so"))
            runIdempotentSchemaMigrationIfNeeded()
            onDone("系统已重置为出厂 Debian 13，/home 数据 100% 保留")
        }
    }

    private fun closePtySession() {
        readerJob?.cancel()
        readerJob = null
        synchronized(termLock) {
            _tabs.value.forEach { tab ->
                tab.readerJob?.cancel()
                if (tab.ptySessionId > 0) KestrelNativeBridge.ptyClose(tab.ptySessionId)
                if (tab.termHandle != 0L) KestrelNativeBridge.termDestroy(tab.termHandle)
            }
            _tabs.value = emptyList()
            _activeTabId.value = 0
            ptySessionId = -1
            termHandle = 0L
        }
    }

    fun shutdown() {
        closePtySession()
        killDesktopSession()
        runCatching { guestdProcess?.destroy() }
        guestdProcess = null
        _bootState.value = ContainerBootState.IDLE
        _statusBanner.value = "Debian 13 · 已停止"
    }
}
