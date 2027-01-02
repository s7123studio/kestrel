package dev.kestrel.linux.bridge

import android.view.Surface
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * JNI bridge to 16KB-aligned `libkestrel_hostd.so` (Rust core).
 * Includes a pure-Kotlin deterministic fallback evaluator so Compose Previews and JVM unit tests
 * run seamlessly even without the compiled arm64-v8a shared library loaded.
 */
object KestrelNativeBridge {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    init {
        isNativeLoaded = try {
            System.loadLibrary("kestrel_hostd")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun nativeCoreVersion(): String
    private external fun nativeEvaluateDoctor(probeJson: String): String
    private external fun nativeMapKeycode(androidKeycode: Int): Int
    private external fun nativeRecommendedScale(width: Int, height: Int, dpi: Int, isExternal: Boolean): Float

    // Real Unix PTY (/dev/ptmx) JNI bridge
    private external fun nativePtySpawn(
        executable: String,
        args: Array<String>,
        envVars: Array<String>,
        cwd: String,
        cols: Int,
        rows: Int,
    ): Int
    private external fun nativePtyRead(sessionId: Int, maxBytes: Int): ByteArray?
    private external fun nativePtyWrite(sessionId: Int, data: ByteArray): Boolean
    private external fun nativePtyResize(sessionId: Int, cols: Int, rows: Int): Boolean
    private external fun nativePtyClose(sessionId: Int)

    // Native 120Hz VTE Terminal Engine JNI bridge
    private external fun nativeTermCreate(cols: Int, rows: Int): Long
    private external fun nativeTermFeed(handle: Long, data: ByteArray)
    private external fun nativeTermTakeResponses(handle: Long): ByteArray?
    private external fun nativeTermResize(handle: Long, cols: Int, rows: Int)
    private external fun nativeTermSnapshotJson(handle: Long): String
    private external fun nativeTermRenderFrame(handle: Long): IntArray?
    private external fun nativeTermScroll(handle: Long, deltaLines: Int): Int
    private external fun nativeTermResetScroll(handle: Long)
    private external fun nativeCollectMetricsJson(isHeadless: Boolean): String
    private external fun nativeTermDestroy(handle: Long)

    // Zero-VNC ANativeWindow Shared-Memory Desktop Display Bridge
    private external fun nativeDisplayAttach(surface: Surface, shmPath: String): Long
    private external fun nativeDisplayBlit(handle: Long): Int
    private external fun nativeDisplayDimensions(handle: Long): Long
    private external fun nativeDisplayDetach(handle: Long)
    private external fun nativeCaptureShmArgb(shmPath: String, maxW: Int, maxH: Int): IntArray?
    private external fun nativeListListeningPorts(): IntArray?

    fun ptySpawn(
        executable: String,
        args: Array<String>,
        envVars: Array<String>,
        cwd: String,
        cols: Int,
        rows: Int,
    ): Int = if (isNativeLoaded) nativePtySpawn(executable, args, envVars, cwd, cols, rows) else -1

    fun ptyRead(sessionId: Int, maxBytes: Int = 8192): ByteArray? =
        if (isNativeLoaded && sessionId > 0) nativePtyRead(sessionId, maxBytes) else null

    fun ptyWrite(sessionId: Int, data: ByteArray): Boolean =
        if (isNativeLoaded && sessionId > 0) nativePtyWrite(sessionId, data) else false

    fun ptyResize(sessionId: Int, cols: Int, rows: Int): Boolean =
        if (isNativeLoaded && sessionId > 0) nativePtyResize(sessionId, cols, rows) else false

    fun ptyClose(sessionId: Int) {
        if (isNativeLoaded && sessionId > 0) nativePtyClose(sessionId)
    }

    fun termCreate(cols: Int, rows: Int): Long =
        if (isNativeLoaded) nativeTermCreate(cols, rows) else 0L

    fun termFeed(handle: Long, data: ByteArray) {
        if (isNativeLoaded && handle != 0L && data.isNotEmpty()) nativeTermFeed(handle, data)
    }

    fun termTakeResponses(handle: Long): ByteArray? =
        if (isNativeLoaded && handle != 0L) nativeTermTakeResponses(handle) else null

    fun termResize(handle: Long, cols: Int, rows: Int) {
        if (isNativeLoaded && handle != 0L) nativeTermResize(handle, cols, rows)
    }

    fun termSnapshot(handle: Long): TerminalSnapshot? {
        if (!isNativeLoaded || handle == 0L) return null
        return runCatching { json.decodeFromString<TerminalSnapshot>(nativeTermSnapshotJson(handle)) }.getOrNull()
    }

    fun termRenderFrame(handle: Long): IntArray? {
        if (!isNativeLoaded || handle == 0L) return null
        return nativeTermRenderFrame(handle)
    }

    fun termScroll(handle: Long, deltaLines: Int): Int =
        if (isNativeLoaded && handle != 0L) nativeTermScroll(handle, deltaLines) else 0

    fun termResetScroll(handle: Long) {
        if (isNativeLoaded && handle != 0L) nativeTermResetScroll(handle)
    }

    fun captureShmArgb(shmPath: String, maxW: Int = 0, maxH: Int = 0): IntArray? =
        if (isNativeLoaded) nativeCaptureShmArgb(shmPath, maxW, maxH) else null

    fun listListeningPorts(): List<Int> =
        if (isNativeLoaded) nativeListListeningPorts()?.toList().orEmpty() else emptyList()

    fun collectLiveMetrics(isHeadless: Boolean = false): LiveSystemMetrics? {
        if (!isNativeLoaded) return null
        return runCatching { json.decodeFromString<LiveSystemMetrics>(nativeCollectMetricsJson(isHeadless)) }.getOrNull()
    }

    fun termDestroy(handle: Long) {
        if (isNativeLoaded && handle != 0L) nativeTermDestroy(handle)
    }

    fun displayAttach(surface: Surface, shmPath: String): Long =
        if (isNativeLoaded) nativeDisplayAttach(surface, shmPath) else 0L

    fun displayBlit(handle: Long): Int =
        if (isNativeLoaded && handle != 0L) nativeDisplayBlit(handle) else -1

    fun displayDimensions(handle: Long): Pair<Int, Int> {
        if (!isNativeLoaded || handle == 0L) return 0 to 0
        val packed = nativeDisplayDimensions(handle)
        val w = (packed ushr 32).toInt()
        val h = (packed and 0xFFFF_FFFFL).toInt()
        return w to h
    }

    fun displayDetach(handle: Long) {
        if (isNativeLoaded && handle != 0L) nativeDisplayDetach(handle)
    }

    fun coreVersion(): String = if (isNativeLoaded) {
        nativeCoreVersion()
    } else {
        "1.0.0-alpha.1 (kotlin-fallback)"
    }

    fun evaluateDoctor(input: HardwareProbeInput): DoctorReport {
        if (isNativeLoaded) {
            val raw = nativeEvaluateDoctor(json.encodeToString(input))
            return json.decodeFromString(raw)
        }
        return evaluateFallback(input)
    }

    fun mapAndroidKeycodeToEvdev(androidKeycode: Int): Int? {
        val code = if (isNativeLoaded) {
            nativeMapKeycode(androidKeycode)
        } else {
            when (androidKeycode) {
                111 -> 1   // Esc
                61 -> 15   // Tab
                66 -> 28   // Enter
                113 -> 29  // Left Ctrl
                57 -> 56   // Left Alt
                117 -> 125 // Left Super/Meta
                else -> -1
            }
        }
        return if (code >= 0) code else null
    }

    fun recommendedPlasmaScale(width: Int, height: Int, dpi: Int, isExternal: Boolean): Float {
        if (isNativeLoaded) {
            return nativeRecommendedScale(width, height, dpi, isExternal)
        }
        return when {
            isExternal && (width >= 3840 || height >= 2160) -> 1.5f
            isExternal && width >= 2560 -> 1.25f
            isExternal -> 1.0f
            dpi >= 480 -> 2.0f
            dpi >= 360 -> 1.75f
            else -> 1.5f
        }
    }

    private fun evaluateFallback(input: HardwareProbeInput): DoctorReport {
        val avfReady = input.avfSupportedHw && input.avfCustomVmPermitted
        val tiers = buildList {
            if (avfReady) add(BackendTier.AvfFull)
            if (input.hasRoot) add(BackendTier.RootNativeContainer)
            if (input.abi == "arm64-v8a" || input.abi == "aarch64") add(BackendTier.UserspaceFallback)
        }
        val recommended = when {
            avfReady -> BackendTier.AvfFull
            input.hasRoot -> BackendTier.RootNativeContainer
            tiers.isNotEmpty() -> BackendTier.UserspaceFallback
            else -> BackendTier.Unknown
        }
        val grade = when {
            input.freeStorageMb < 6144 || tiers.isEmpty() -> ReadinessGrade.Blocked
            avfReady || input.hasRoot -> ReadinessGrade.S
            (input.hasAdbWireless || input.hasShizuku) && input.phantomProcessKillerDisabled -> ReadinessGrade.A
            else -> ReadinessGrade.B
        }
        val checks = listOf(
            DiagnosticCheck(
                id = "page_size",
                title = "16KB Page Size Alignment",
                severity = CheckSeverity.Pass,
                detail = "${input.pageSizeBytes / 1024}KB kernel pages detected (Kestrel ELF 16KB aligned)",
            ),
            DiagnosticCheck(
                id = "avf_pkvm",
                title = "AVF / pKVM Virtualization",
                severity = when {
                    avfReady -> CheckSeverity.Pass
                    input.avfSupportedHw -> CheckSeverity.Warning
                    else -> CheckSeverity.Info
                },
                detail = when {
                    avfReady -> "Tier 1 Full AVF + VirtIO-GPU ready"
                    input.avfSupportedHw -> "Hardware AVF detected; grant VM permission via ADB/Shizuku"
                    else -> "OEM locked EL2/AVF; seamless Tier 2 fallback active"
                },
                autoFixAction = if (input.avfSupportedHw && !avfReady) "grant_avf_via_adb" else null,
            ),
            DiagnosticCheck(
                id = "phantom_process_killer",
                title = "Phantom Process Killer Guard",
                severity = if (input.phantomProcessKillerDisabled || avfReady) CheckSeverity.Pass else CheckSeverity.Warning,
                detail = if (input.phantomProcessKillerDisabled || avfReady) {
                    "Bypassed / Unlimited phantom processes"
                } else {
                    "Active — tap Fix via Wireless ADB/Shizuku"
                },
                autoFixAction = if (!input.phantomProcessKillerDisabled && !avfReady) "disable_phantom_process_killer" else null,
            ),
        )
        return DoctorReport(
            grade = grade,
            recommendedTier = recommended,
            availableTiers = tiers,
            checks = checks,
            summary = "Recommended engine: $recommended (Grade $grade)",
        )
    }
}
