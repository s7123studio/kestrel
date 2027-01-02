package dev.kestrel.linux.desktop

import android.app.ActivityOptions
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.VelocityTracker
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.kestrel.linux.KestrelApp
import dev.kestrel.linux.R
import dev.kestrel.linux.bridge.KestrelNativeBridge
import dev.kestrel.linux.system.KestrelAudioBridge
import dev.kestrel.linux.system.KestrelHostEventBridge
import dev.kestrel.linux.system.LinuxAppRegistry
import dev.kestrel.linux.ui.KestrelPureOledBootView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Zero-Occlusion Native-Integrated KDE Plasma 6 Wayland Host Activity:
 * - 100% unobstructed full-screen desktop (no permanent top bar, no permanent side rail).
 * - Subtle 38x4dp top Dynamic Handle -> gesture/tap expands a spring-animated Kestrel Control Sheet
 *   with handcrafted visual split-screen icons, lossless framebuffer screenshot, audio mute, and apps.
 * - Direct `InputConnection` on the SurfaceView itself (native Android Chinese/English IME streams
 *   straight into Linux with zero awkward paste bar + automatic Smart Viewport Pan above IME).
 * - Native touch micro-ripple + 380ms long-press linear-motor haptic right-click + pinch-zoom
 *   + pro trackpad (velocity curve, double-tap-hold drag, 2-finger scroll, 3-finger Alt+Tab / Overview).
 * - Anti-accidental-back: single back sends Esc / closes sheet; double back within 2s exits cleanly.
 */
class DesktopActivity : ComponentActivity(), SurfaceHolder.Callback, Choreographer.FrameCallback {
    companion object {
        const val EXTRA_LAUNCH_CMD = "dev.kestrel.linux.extra.LAUNCH_CMD"
        const val EXTRA_LAUNCH_LABEL = "dev.kestrel.linux.extra.LAUNCH_LABEL"

        fun launchOnDisplay(context: Context, displayId: Int? = null, launchCmd: String? = null) {
            val intent = Intent(context, DesktopActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!launchCmd.isNullOrBlank()) {
                    putExtra(EXTRA_LAUNCH_CMD, launchCmd)
                }
            }
            if (displayId != null) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                context.startActivity(intent, opts.toBundle())
            } else {
                context.startActivity(intent)
            }
        }

        fun findExternalDisplays(context: Context): List<Display> {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            return dm.displays.filter { it.displayId != Display.DEFAULT_DISPLAY }
        }
    }

    private lateinit var viewportContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var imeBridgeInput: android.widget.EditText
    private lateinit var touchOverlay: TouchRippleOverlay
    private lateinit var bootSplashOverlay: KestrelPureOledBootView
    private lateinit var controlSheet: LinearLayout
    private lateinit var dynamicAppRow: LinearLayout
    private lateinit var imeShortcutBar: HorizontalScrollView
    private lateinit var sheetBackdrop: View
    private lateinit var statusText: TextView
    private lateinit var directSegBtn: TextView
    private lateinit var trackpadSegBtn: TextView
    private lateinit var audioBtn: TextView
    private lateinit var keepOnBtn: TextView
    private lateinit var naturalScrollBtn: TextView
    private lateinit var cutoutBtn: TextView
    private lateinit var scaleBtn: TextView
    private lateinit var orientationBtn: TextView
    private lateinit var brightnessSeekBar: SeekBar
    private lateinit var brightnessPctText: TextView
    private lateinit var advancedDrawer: LinearLayout
    private lateinit var advancedToggleBtn: TextView
    private var advancedExpanded = false
    private lateinit var zoomResetPill: TextView
    private lateinit var scaleDetector: ScaleGestureDetector

    private var displayHandle: Long = 0L
    private var fbWidth: Int = 1600
    private var fbHeight: Int = 720
    private var pointerCaptured = false
    private var trackpadMode = false
    private var audioMuted = false
    private var sheetOpen = false
    private var portraitMode = false
    private var firstFrameRendered = false
    private var activeBlitCount = 0
    private var idleTickCount = 0
    private var lastFpsTime = System.nanoTime()
    private var lastBlitAttemptNanos = 0L

    // Inertial 2-Finger Fling Scroll Engine
    private var scrollVelocityTracker: VelocityTracker? = null
    private var flingVelocityY: Float = 0f
    private var flingAccumY: Float = 0f
    private val flingRunnable = object : Runnable {
        override fun run() {
            if (abs(flingVelocityY) < 45f) {
                flingVelocityY = 0f
                return
            }
            val dy = flingVelocityY * 0.016f
            flingAccumY += dy
            if (abs(flingAccumY) >= 24f) {
                val steps = (flingAccumY / 24f).toInt()
                flingAccumY -= steps * 24f
                val dir = if (KestrelApp.instance.prefs.naturalScroll) -steps else steps
                if (dir != 0) sendInput("SCROLL $dir")
            }
            flingVelocityY *= 0.88f
            mainHandler.postDelayed(this, 16L)
        }
    }

    // Pinch-to-Zoom Magnifier + IME Smart Viewport Pan
    private var zoomScale = 1.0f
    private var panX = 0f
    private var panY = 0f
    private var imePanY = 0f
    private var isPinching = false

    // Touch, Long-Press Right-Click & Pro Trackpad state
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownRawX = 0f
    private var touchDownRawY = 0f
    private var lastFocusedY = 0f
    private var lastTapUpTime = 0L
    private var trackpadDragging = false
    private var maxPointerCount = 1
    private var threeFingerHandled = false
    private var longPressTriggered = false
    private var directLeftPressed = false
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var lastClickTimeMs = 0L
    private var lastClickGx = -1
    private var lastClickGy = -1
    private var lastSyncedClip: String? = null
    private var lastBackPressMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inputExecutor = Executors.newSingleThreadExecutor()
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var audioBridge: KestrelAudioBridge
    private var udpSocket: DatagramSocket? = null
    private val localhostAddr by lazy { InetAddress.getByName("127.0.0.1") }

    private val longPressRunnable = Runnable {
        if (!trackpadMode && !isPinching && maxPointerCount == 1 && !directLeftPressed) {
            longPressTriggered = true
            surfaceView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            touchOverlay.triggerLongPressBurst(touchDownRawX, touchDownRawY)
            sendInput("CLICK 3")
        }
    }

    private fun shmFbPath(): String =
        File(filesDir, "instances/default/tmp/fb/Xvfb_screen0").absolutePath

    private val hasHardwareTurnip: Boolean by lazy {
        File("/dev/kgsl-3d0").canRead() &&
            File(filesDir, "instances/default/rootfs/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json").exists()
    }

    private val hasHardwareMaliPanvk: Boolean by lazy {
        File("/dev/mali0").exists() &&
            File(filesDir, "instances/default/rootfs/usr/share/vulkan/icd.d/panfrost_icd.aarch64.json").exists()
    }

    private fun resolveGpuStatusTag(): String {
        val mode = KestrelApp.instance.prefs.gpuMode
        return when (mode) {
            "software" -> "llvmpipe"
            "turnip" -> if (hasHardwareTurnip) "Adreno Turnip" else "llvmpipe"
            "panvk" -> if (hasHardwareMaliPanvk) "Mali PanVK" else "llvmpipe"
            else -> when {
                hasHardwareTurnip -> "Adreno Turnip"
                hasHardwareMaliPanvk -> "Mali PanVK"
                else -> "llvmpipe"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = KestrelApp.instance.prefs
        portraitMode = prefs.desktopPortrait
        requestedOrientation = if (portraitMode) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        // Full-bleed edge-to-edge by default on punch-hole displays; cutout avoidance is strictly user-optional
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        udpSocket = runCatching { DatagramSocket() }.getOrNull()
        audioBridge = KestrelAudioBridge(this, activityScope)
        audioBridge.start()

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050608"))
        }

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (!trackpadMode) {
                        isPinching = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        if (directLeftPressed) {
                            sendInput("UP 1")
                            directLeftPressed = false
                        }
                        return true
                    }
                    return false
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (trackpadMode) return false
                    // Ignore tiny accidental pinch jitter during 2-finger vertical scrolling
                    if (zoomScale <= 1.01f && abs(detector.scaleFactor - 1f) < 0.045f) {
                        return false
                    }
                    zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1.0f, 2.6f)
                    applyViewportTransform()
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isPinching = false
                }
            },
        )

        // Unscaled parent container receives all touch & pinch events so scaling surfaceView NEVER causes feedback jitter!
        viewportContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050608"))
            setOnTouchListener { _, event ->
                if (!trackpadMode) {
                    scaleDetector.onTouchEvent(event)
                }
                handleTouch(event)
                true
            }
        }

        surfaceView = SurfaceView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            holder.addCallback(this@DesktopActivity)
            setOnCapturedPointerListener { _, event ->
                forwardCapturedPointer(event)
                true
            }
            setOnGenericMotionListener { _, event ->
                val isMouseOrStylus = event.isFromSource(InputDevice.SOURCE_MOUSE) ||
                    event.isFromSource(InputDevice.SOURCE_STYLUS)
                if (isMouseOrStylus) {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_HOVER_MOVE -> {
                            val (gx, gy) = mapDirectTouchToFb(event.x, event.y)
                            sendInput("MOVE $gx $gy")
                            return@setOnGenericMotionListener true
                        }
                        MotionEvent.ACTION_BUTTON_PRESS -> {
                            val (gx, gy) = mapDirectTouchToFb(event.x, event.y)
                            sendInput("MOVE $gx $gy")
                            val btn = when (event.actionButton) {
                                MotionEvent.BUTTON_SECONDARY -> 3
                                MotionEvent.BUTTON_TERTIARY -> 2
                                MotionEvent.BUTTON_BACK -> 8
                                MotionEvent.BUTTON_FORWARD -> 9
                                else -> 1
                            }
                            sendInput("DOWN $btn")
                            return@setOnGenericMotionListener true
                        }
                        MotionEvent.ACTION_BUTTON_RELEASE -> {
                            val btn = when (event.actionButton) {
                                MotionEvent.BUTTON_SECONDARY -> 3
                                MotionEvent.BUTTON_TERTIARY -> 2
                                MotionEvent.BUTTON_BACK -> 8
                                MotionEvent.BUTTON_FORWARD -> 9
                                else -> 1
                            }
                            sendInput("UP $btn")
                            return@setOnGenericMotionListener true
                        }
                        MotionEvent.ACTION_SCROLL -> {
                            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                            if (abs(vScroll) > 0.01f) {
                                val dir = if (KestrelApp.instance.prefs.naturalScroll) 1f else -1f
                                val steps = (vScroll * 3f * dir).toInt().coerceIn(-6, 6)
                                if (steps != 0) sendInput("SCROLL $steps")
                            }
                            return@setOnGenericMotionListener true
                        }
                    }
                }
                false
            }
        }
        viewportContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            viewportContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Invisible native EditText IME bridge (sentinel space ensures Backspace ALWAYS works on Sogou/Baidu/OriginOS IME!)
        imeBridgeInput = object : android.widget.EditText(this) {
            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
                val base = super.onCreateInputConnection(outAttrs)
                outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_FULLSCREEN
                return object : android.view.inputmethod.InputConnectionWrapper(base, true) {
                    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                        val s = text?.toString().orEmpty()
                        if (s.isNotEmpty()) injectNativeImeText(s)
                        post {
                            if (length() < 2) {
                                setText("  ")
                                setSelection(2)
                            }
                        }
                        return true
                    }

                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                        repeat(beforeLength.coerceIn(1, 8)) { sendInput("KEY BackSpace") }
                        post {
                            setText("  ")
                            setSelection(2)
                        }
                        return true
                    }

                    override fun sendKeyEvent(event: KeyEvent): Boolean {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            when (event.keyCode) {
                                KeyEvent.KEYCODE_DEL -> {
                                    sendInput("KEY BackSpace")
                                    return true
                                }
                                KeyEvent.KEYCODE_ENTER -> {
                                    sendInput("KEY Return")
                                    return true
                                }
                            }
                        }
                        return super.sendKeyEvent(event)
                    }
                }
            }
        }.apply {
            alpha = 0f
            isSingleLine = true
            isCursorVisible = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setBackgroundColor(Color.TRANSPARENT)
            setText("  ")
            setSelection(2)
        }
        root.addView(
            imeBridgeInput,
            FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM or Gravity.START),
        )

        // Subtle 60fps Touch Micro-Ripple & Long-Press Haptic Visual Overlay
        touchOverlay = TouchRippleOverlay(this)
        root.addView(
            touchOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Pure OLED Minimalist Boot Cinema (1:1 faithful to kestrel-anim-mobile-pure.svg)
        bootSplashOverlay = KestrelPureOledBootView(this)
        root.addView(
            bootSplashOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Subtle Zoom Reset Pill (only appears when user is zoomed > 1.03x)
        zoomResetPill = TextView(this).apply {
            text = "1.0x 复原"
            visibility = View.GONE
            setTextColor(Color.parseColor("#FF5A36"))
            textSize = 11f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6101216"))
                cornerRadius = 999f
                setStroke(dp(1), Color.parseColor("#55FF5A36"))
            }
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                resetZoom()
            }
        }
        root.addView(
            zoomResetPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(10)
                rightMargin = dp(14)
            },
        )

        // Dimmed Backdrop for Control Center Sheet
        sheetBackdrop = View(this).apply {
            setBackgroundColor(Color.parseColor("#70000000"))
            visibility = View.GONE
            alpha = 0f
            setOnClickListener { closeControlSheet() }
        }
        root.addView(
            sheetBackdrop,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // Zero-Occlusion Subtle 38x4dp Top Dynamic Handle (tap or pull down to open Control Center)
        val handleHitZone = FrameLayout(this).apply {
            setPadding(dp(36), dp(4), dp(36), dp(14))
            var downY = 0f
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = ev.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (ev.rawY - downY > dp(18) && !sheetOpen) {
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            openControlSheet()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (abs(ev.rawY - downY) < dp(18)) {
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            if (sheetOpen) closeControlSheet() else openControlSheet()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        val handlePill = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#88E6EAF0"))
                cornerRadius = 999f
            }
        }
        handleHitZone.addView(
            handlePill,
            FrameLayout.LayoutParams(dp(40), dp(4), Gravity.TOP or Gravity.CENTER_HORIZONTAL),
        )
        root.addView(
            handleHitZone,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ),
        )

        // Spring-Animated Kestrel Control Center Sheet (Hierarchical HUD — zero button soup!)
        controlSheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F60B0D12"))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.parseColor("#2A303C"))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = dp(20).toFloat()
        }

        // Zone 1: Compact Status Header + Screenshot & Exit
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusText = TextView(this).apply {
            text = "● Plasma 6 · 等待帧..."
            setTextColor(Color.parseColor("#2EE59D"))
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(statusText)
        topRow.addView(
            makeSheetChip("截屏", dp(11), dp(5)) {
                closeControlSheet()
                captureLosslessScreenshot()
            },
        )
        topRow.addView(
            makeSheetChip("退出", dp(11), dp(5), accent = true) { finish() },
        )
        controlSheet.addView(
            topRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) },
        )

        // Zone 2: Primary Hero Control Deck (Segmented Input Switch + 3 High-Priority Action Tiles)
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val segContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141821"))
                cornerRadius = dp(12).toFloat()
                setStroke(1, Color.parseColor("#242B37"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f).apply {
                rightMargin = dp(8)
            }
        }
        fun styleSegButtons() {
            val activeBg = GradientDrawable().apply {
                setColor(Color.parseColor("#283040"))
                cornerRadius = dp(9).toFloat()
            }
            directSegBtn.background = if (!trackpadMode) activeBg else null
            directSegBtn.setTextColor(if (!trackpadMode) Color.parseColor("#F5F7FA") else Color.parseColor("#7D8798"))
            trackpadSegBtn.background = if (trackpadMode) activeBg else null
            trackpadSegBtn.setTextColor(if (trackpadMode) Color.parseColor("#F5F7FA") else Color.parseColor("#7D8798"))
        }
        directSegBtn = TextView(this).apply {
            text = "直触"
            gravity = Gravity.CENTER
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                trackpadMode = false
                styleSegButtons()
            }
        }
        trackpadSegBtn = TextView(this).apply {
            text = "触控板"
            gravity = Gravity.CENTER
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                trackpadMode = true
                if (zoomScale != 1.0f) resetZoom()
                styleSegButtons()
            }
        }
        styleSegButtons()
        segContainer.addView(directSegBtn)
        segContainer.addView(trackpadSegBtn)
        heroRow.addView(segContainer)

        fun makeHeroTile(label: String, weight: Float, primary: Boolean = false, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (primary) Color.parseColor("#FF6B4A") else Color.parseColor("#E6EAF0"))
                background = GradientDrawable().apply {
                    setColor(if (primary) Color.parseColor("#26FF5A36") else Color.parseColor("#161B24"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(1, if (primary) Color.parseColor("#66FF5A36") else Color.parseColor("#28303E"))
                }
                setPadding(dp(8), dp(9), dp(8), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                    leftMargin = dp(6)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
            }
        }

        heroRow.addView(
            makeHeroTile("键盘", 0.95f, primary = true) {
                closeControlSheet()
                showNativeSoftKeyboard()
            },
        )
        audioBtn = makeHeroTile("声音开", 0.95f) {
            audioMuted = !audioMuted
            if (audioMuted) audioBridge.stop() else audioBridge.start()
            audioBtn.text = if (audioMuted) "已静音" else "声音开"
            audioBtn.setTextColor(if (audioMuted) Color.parseColor("#8C95A4") else Color.parseColor("#E6EAF0"))
        }
        heroRow.addView(audioBtn)
        orientationBtn = makeHeroTile(if (portraitMode) "切横屏" else "切竖屏", 0.95f) {
            portraitMode = !portraitMode
            prefs.desktopPortrait = portraitMode
            requestedOrientation = if (portraitMode) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            orientationBtn.text = if (portraitMode) "切横屏" else "切竖屏"
            closeControlSheet()

            val dm = resources.displayMetrics
            val longSide = maxOf(dm.widthPixels, dm.heightPixels)
            val shortSide = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1)
            val shortFb = if (resources.configuration.smallestScreenWidthDp >= 600) 1080 else 720
            val longFb = (((shortFb * longSide) / shortSide) / 16) * 16
            val targetW = if (portraitMode) shortFb else longFb
            val targetH = if (portraitMode) longFb else shortFb
            firstFrameRendered = false
            bootSplashOverlay.visibility = View.VISIBLE
            bootSplashOverlay.alpha = 1f
            bootSplashOverlay.restartAnimation()
            Toast.makeText(
                this@DesktopActivity,
                if (portraitMode) "正在切换竖屏桌面 (${targetW}×${targetH})..." else "正在切换横屏桌面 (${targetW}×${targetH})...",
                Toast.LENGTH_SHORT,
            ).show()
            KestrelApp.instance.containerRuntime.launchOrInstallDesktop(
                width = targetW,
                height = targetH,
                scale = prefs.desktopScale,
                forceRestart = true,
                onReadyToOpenActivity = {},
            )
        }
        heroRow.addView(orientationBtn)
        controlSheet.addView(
            heroRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) },
        )

        // Zone 3: Quick Brightness Slider (2-way synced with Android & KDE ScreenBrightness)
        val brightRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131720"))
                cornerRadius = dp(12).toFloat()
                setStroke(1, Color.parseColor("#222834"))
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        brightRow.addView(
            TextView(this).apply {
                text = "☀ 亮度"
                setTextColor(Color.parseColor("#B5BECE"))
                textSize = 11.5f
            },
        )
        val initBright = ((KestrelHostEventBridge.requestedScreenBrightness.value ?: 0.78f) * 100f).toInt().coerceIn(5, 100)
        brightnessSeekBar = SeekBar(this).apply {
            max = 95
            progress = (initBright - 5).coerceIn(0, 95)
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF5A36"))
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F5F7FA"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val pct = (p + 5).coerceIn(5, 100)
                    brightnessPctText.text = "$pct%"
                    if (fromUser) {
                        KestrelHostEventBridge.setScreenBrightnessPercent(pct)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        brightRow.addView(brightnessSeekBar)
        brightnessPctText = TextView(this).apply {
            text = "$initBright%"
            setTextColor(Color.parseColor("#E6EAF0"))
            textSize = 11.5f
            minWidth = dp(34)
            gravity = Gravity.END
        }
        brightRow.addView(brightnessPctText)
        controlSheet.addView(
            brightRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) },
        )

        // Zone 4: Cohesive Window Tiling Bar (single grouped tray instead of scattered chips)
        val layoutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131720"))
                cornerRadius = dp(12).toFloat()
                setStroke(1, Color.parseColor("#222834"))
            }
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }
        val splitSpecs = listOf(
            Triple("左分屏", SplitIconMode.LEFT, "KEY Super_L+Left"),
            Triple("右分屏", SplitIconMode.RIGHT, "KEY Super_L+Right"),
            Triple("总览", SplitIconMode.OVERVIEW, "KEY Super_L+w"),
            Triple("切窗", SplitIconMode.SWITCH, "KEY Alt+Tab"),
        )
        splitSpecs.forEach { (label, iconMode, cmd) ->
            layoutRow.addView(
                makeVisualSplitButton(label, iconMode, dp(8)) {
                    sendInput(cmd)
                    closeControlSheet()
                }.apply {
                    background = null
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    gravity = Gravity.CENTER
                },
            )
        }
        layoutRow.addView(
            View(this).apply {
                setBackgroundColor(Color.parseColor("#28303E"))
                layoutParams = LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                }
            },
        )
        layoutRow.addView(
            TextView(this).apply {
                text = "关窗"
                gravity = Gravity.CENTER
                textSize = 11f
                setTextColor(Color.parseColor("#FF7A7C"))
                setPadding(dp(8), dp(5), dp(8), dp(5))
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    sendInput("KEY Alt+F4")
                    closeControlSheet()
                }
            },
        )
        controlSheet.addView(
            layoutRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) },
        )

        // Zone 5: Pinned Linux Apps Icon Rail (real PNG icons + clean 1-line labels)
        dynamicAppRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val appScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(dynamicAppRow)
        }
        controlSheet.addView(
            appScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) },
        )
        populateDynamicAppLauncher(dp(10), dp(6))

        // Zone 6: Collapsible "更多显示与系统选项" Drawer (hidden by default to keep HUD ultra-clean!)
        advancedToggleBtn = TextView(this).apply {
            text = "显示与系统偏好 ▾"
            gravity = Gravity.CENTER
            textSize = 11f
            setTextColor(Color.parseColor("#8C95A4"))
            setPadding(0, dp(4), 0, dp(2))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                advancedExpanded = !advancedExpanded
                advancedDrawer.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
                text = if (advancedExpanded) "收起偏好选项 ▴" else "显示与系统偏好 ▾"
            }
        }
        controlSheet.addView(advancedToggleBtn)

        advancedDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val advRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        keepOnBtn = makeSheetChip(if (prefs.keepScreenOn) "常亮开" else "常亮关", dp(10), dp(5)) {
            val next = !prefs.keepScreenOn
            prefs.keepScreenOn = next
            if (next) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            keepOnBtn.text = if (next) "常亮开" else "常亮关"
        }
        advRow1.addView(keepOnBtn)

        naturalScrollBtn = makeSheetChip(if (prefs.naturalScroll) "自然滚动" else "传统滚动", dp(10), dp(5)) {
            val next = !prefs.naturalScroll
            prefs.naturalScroll = next
            naturalScrollBtn.text = if (next) "自然滚动" else "传统滚动"
        }
        advRow1.addView(naturalScrollBtn)

        cutoutBtn = makeSheetChip(if (prefs.avoidCutout) "避让挖孔" else "全屏铺满", dp(10), dp(5)) {
            val next = !prefs.avoidCutout
            prefs.avoidCutout = next
            cutoutBtn.text = if (next) "避让挖孔" else "全屏铺满"
            ViewCompat.requestApplyInsets(root)
        }
        advRow1.addView(cutoutBtn)

        scaleBtn = makeSheetChip("${String.format(Locale.US, "%.2f", prefs.desktopScale)}x 缩放", dp(10), dp(5)) {
            val nextScale = when {
                prefs.desktopScale < 1.15f -> 1.25f
                prefs.desktopScale < 1.40f -> 1.50f
                else -> 1.00f
            }
            prefs.desktopScale = nextScale
            scaleBtn.text = "${String.format(Locale.US, "%.2f", nextScale)}x 缩放"
            closeControlSheet()
            Toast.makeText(this@DesktopActivity, "正在切换桌面缩放至 ${nextScale}x...", Toast.LENGTH_SHORT).show()
            KestrelApp.instance.containerRuntime.launchOrInstallDesktop(
                width = fbWidth,
                height = fbHeight,
                scale = nextScale,
                forceRestart = true,
                onReadyToOpenActivity = {},
            )
        }
        advRow1.addView(scaleBtn)
        advancedDrawer.addView(
            advRow1,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            },
        )

        val advRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        advRow2.addView(
            makeSheetChip("无损重启桌面壳", dp(10), dp(5)) {
                closeControlSheet()
                Toast.makeText(this@DesktopActivity, "正在重启桌面界面...", Toast.LENGTH_SHORT).show()
                KestrelApp.instance.containerRuntime.launchOrInstallDesktop(
                    width = fbWidth,
                    height = fbHeight,
                    scale = prefs.desktopScale,
                    forceRestart = true,
                    onReadyToOpenActivity = {},
                )
            },
        )
        advRow2.addView(
            makeSheetChip("指针捕获", dp(10), dp(5)) {
                closeControlSheet()
                if (!pointerCaptured) {
                    surfaceView.requestFocus()
                    surfaceView.requestPointerCapture()
                    pointerCaptured = true
                    Toast.makeText(
                        this@DesktopActivity,
                        "已开启相对指针捕获 · 按 Ctrl+Alt+Shift+Q 释放",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    surfaceView.releasePointerCapture()
                    pointerCaptured = false
                    Toast.makeText(this@DesktopActivity, "已释放指针捕获", Toast.LENGTH_SHORT).show()
                }
            },
        )
        advRow2.addView(
            makeSheetChip("3D GPU 演示", dp(10), dp(5), accent = true) {
                sendInput("LAUNCH vkcube")
                closeControlSheet()
            },
        )
        advancedDrawer.addView(advRow2)
        controlSheet.addView(advancedDrawer)

        val sheetMaxW = minOf(resources.displayMetrics.widthPixels - dp(32), dp(468))
        root.addView(
            controlSheet,
            FrameLayout.LayoutParams(
                sheetMaxW,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(14) },
        )

        // Auto-Floating Geek Shortcut Bar directly above Android Soft Keyboard (0% occlusion when IME is hidden)
        val imeBarInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        val imeShortcutSpecs = listOf(
            "ESC" to { sendInput("KEY Escape") },
            "TAB" to { sendInput("KEY Tab") },
            "复制" to { sendInput("KEY ctrl+c") },
            "粘贴" to { pasteAndroidClipboardIntoFocusedWindow() },
            "撤销" to { sendInput("KEY ctrl+z") },
            "保存" to { sendInput("KEY ctrl+s") },
            "全选" to { sendInput("KEY ctrl+a") },
            "↑" to { sendInput("KEY Up") },
            "↓" to { sendInput("KEY Down") },
            "←" to { sendInput("KEY Left") },
            "→" to { sendInput("KEY Right") },
            "收起" to { hideNativeSoftKeyboard() },
        )
        imeShortcutSpecs.forEach { (label, action) ->
            imeBarInner.addView(
                makeSheetChip(label, dp(9), dp(4), accent = label == "粘贴" || label == "收起") {
                    action()
                },
            )
        }
        imeShortcutBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#F20A0C10"))
            elevation = dp(12).toFloat()
            addView(imeBarInner)
        }
        root.addView(
            imeShortcutBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )

        // Smart Viewport Pan (IME) + Floating IME Shortcut Bar + Optional DisplayCutout Safe Area
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val lp = viewportContainer.layoutParams as FrameLayout.LayoutParams
            val targetL: Int
            val targetR: Int
            val targetT: Int
            if (prefs.avoidCutout) {
                val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                targetL = cutout.left
                targetR = cutout.right
                targetT = cutout.top
            } else {
                targetL = 0
                targetR = 0
                targetT = 0
            }
            if (lp.leftMargin != targetL || lp.rightMargin != targetR || lp.topMargin != targetT) {
                lp.leftMargin = targetL
                lp.rightMargin = targetR
                lp.topMargin = targetT
                viewportContainer.layoutParams = lp
            }
            val imeHeight = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val barLp = imeShortcutBar.layoutParams as FrameLayout.LayoutParams
            if (imeHeight > 0) {
                barLp.bottomMargin = imeHeight
                imeShortcutBar.layoutParams = barLp
                imeShortcutBar.visibility = View.VISIBLE
            } else {
                imeShortcutBar.visibility = View.GONE
            }
            val h = v.height.toFloat().coerceAtLeast(1f)
            val targetPan = if (imeHeight > 0 && lastFocusedY > h - imeHeight - dp(96)) {
                -((imeHeight * 0.65f + dp(36)).coerceAtMost(h * 0.48f))
            } else {
                0f
            }
            if (abs(targetPan - imePanY) > 1f) {
                imePanY = targetPan
                surfaceView.animate()
                    .translationY(panY + imePanY)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            insets
        }

        // Anti-Accidental-Back Gesture Handling
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (sheetOpen) {
                        closeControlSheet()
                        return
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs < 1800L) {
                        finish()
                    } else {
                        lastBackPressMs = now
                        sendInput("KEY Escape")
                        Toast.makeText(this@DesktopActivity, "已发送 Esc · 2 秒内再滑一次退出桌面", Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )

        setContentView(root)
        enterImmersiveDesktopMode()
        // Live Brightness Bridge: Linux `kctl brightness` or KDE brightness applet adjusts phone screen brightness smoothly
        activityScope.launch {
            KestrelHostEventBridge.requestedScreenBrightness.collect { level ->
                if (level != null) {
                    window.attributes = window.attributes.apply {
                        screenBrightness = level
                    }
                    val pct = (level * 100f).toInt().coerceIn(5, 100)
                    brightnessSeekBar.progress = (pct - 5).coerceIn(0, 95)
                    brightnessPctText.text = "$pct%"
                }
            }
        }
        // Exclude bottom-left corner (KDE Kickoff launcher) from Android edge back-swipe
        surfaceView.post {
            val h = surfaceView.height
            if (h > 0) {
                val exSize = dp(96)
                ViewCompat.setSystemGestureExclusionRects(
                    surfaceView,
                    listOf(android.graphics.Rect(0, (h - exSize).coerceAtLeast(0), exSize, h)),
                )
            }
        }
        handlePendingAppLaunchIntent(intent)
    }

    private fun hideNativeSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(imeBridgeInput.windowToken, 0)
        window.insetsController?.hide(WindowInsets.Type.ime())
        imeBridgeInput.clearFocus()
    }

    private fun pasteAndroidClipboardIntoFocusedWindow() {
        runCatching {
            val fbDir = KestrelApp.instance.containerRuntime.fbDir
            if (KestrelHostEventBridge.exportAndroidClipboardImageToGuest(this, fbDir)) {
                sendInput("CLIP_IMG")
                mainHandler.postDelayed({ sendInput("KEY ctrl+v") }, 50L)
                return
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isNotEmpty()) {
                val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                sendInput("PASTE_V $b64")
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePendingAppLaunchIntent(intent)
    }

    private fun handlePendingAppLaunchIntent(intent: Intent?) {
        val cmd = intent?.getStringExtra(EXTRA_LAUNCH_CMD) ?: return
        if (cmd.isBlank()) return
        val label = intent.getStringExtra(EXTRA_LAUNCH_LABEL) ?: cmd
        mainHandler.postDelayed(
            {
                val b64 = Base64.encodeToString(cmd.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                sendInput("LAUNCH_CMD $b64")
                Toast.makeText(this, "正在拉起 $label", Toast.LENGTH_SHORT).show()
            },
            700L,
        )
    }

    private fun populateDynamicAppLauncher(padH: Int, padV: Int) {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        activityScope.launch(Dispatchers.IO) {
            val rt = KestrelApp.instance.containerRuntime
            val discovered = LinuxAppRegistry.scanInstalledApps(rt.rootfsDir, rt.homeDir).take(8)
            val iconMap = discovered.associate { app ->
                app.id to app.iconFilePath?.let { p -> runCatching { BitmapFactory.decodeFile(p) }.getOrNull() }
            }
            withContext(Dispatchers.Main) {
                dynamicAppRow.removeAllViews()
                fun makeAppTile(label: String, bmp: Bitmap?, onClick: () -> Unit): LinearLayout {
                    return LinearLayout(this@DesktopActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#131720"))
                            cornerRadius = dp(12).toFloat()
                            setStroke(1, Color.parseColor("#222834"))
                        }
                        setPadding(dp(8), dp(7), dp(8), dp(6))
                        layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            rightMargin = dp(7)
                        }
                        if (bmp != null) {
                            addView(
                                ImageView(this@DesktopActivity).apply {
                                    setImageBitmap(bmp)
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                },
                                LinearLayout.LayoutParams(dp(24), dp(24)).apply { bottomMargin = dp(4) },
                            )
                        } else {
                            addView(
                                TextView(this@DesktopActivity).apply {
                                    text = label.take(1).uppercase()
                                    gravity = Gravity.CENTER
                                    textSize = 11f
                                    setTextColor(Color.parseColor("#FF6B4A"))
                                    background = GradientDrawable().apply {
                                        setColor(Color.parseColor("#20FF5A36"))
                                        cornerRadius = dp(7).toFloat()
                                    }
                                },
                                LinearLayout.LayoutParams(dp(24), dp(24)).apply { bottomMargin = dp(4) },
                            )
                        }
                        addView(
                            TextView(this@DesktopActivity).apply {
                                text = label
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                                textSize = 10f
                                setTextColor(Color.parseColor("#D5DCE6"))
                                gravity = Gravity.CENTER
                            },
                        )
                        setOnClickListener {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onClick()
                        }
                    }
                }
                if (discovered.isEmpty()) {
                    listOf(
                        "Chromium" to "chromium",
                        "Konsole" to "konsole",
                        "Dolphin" to "dolphin",
                        "Kate" to "kate",
                        "设置" to "settings",
                    ).forEach { (label, id) ->
                        dynamicAppRow.addView(
                            makeAppTile(label, null) {
                                sendInput("LAUNCH $id")
                                closeControlSheet()
                            },
                        )
                    }
                } else {
                    discovered.forEach { app ->
                        dynamicAppRow.addView(
                            makeAppTile(app.name, iconMap[app.id]) {
                                val b64 = Base64.encodeToString(app.execCmd.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                                sendInput("LAUNCH_CMD $b64")
                                closeControlSheet()
                            },
                        )
                    }
                }
            }
        }
    }

    private fun openControlSheet() {
        sheetOpen = true
        sheetBackdrop.visibility = View.VISIBLE
        sheetBackdrop.animate().alpha(1f).setDuration(180L).start()
        controlSheet.visibility = View.VISIBLE
        controlSheet.alpha = 0f
        controlSheet.translationY = -40f
        controlSheet.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .start()
    }

    private fun closeControlSheet() {
        if (!sheetOpen) return
        sheetOpen = false
        sheetBackdrop.animate().alpha(0f).setDuration(160L).withEndAction {
            sheetBackdrop.visibility = View.GONE
        }.start()
        controlSheet.animate()
            .alpha(0f)
            .translationY(-32f)
            .setDuration(160L)
            .withEndAction { controlSheet.visibility = View.GONE }
            .start()
    }

    private fun showNativeSoftKeyboard() {
        imeBridgeInput.requestFocus()
        imeBridgeInput.postDelayed(
            {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                @Suppress("DEPRECATION")
                imm?.showSoftInput(imeBridgeInput, InputMethodManager.SHOW_FORCED)
                window.insetsController?.show(WindowInsets.Type.ime())
            },
            140L,
        )
    }

    private fun injectNativeImeText(text: String) {
        if (text.isEmpty()) return
        val isPureAscii = text.all { it.code in 32..126 }
        if (isPureAscii && text.length <= 4) {
            sendInput("TEXT $text")
        } else {
            val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            sendInput("PASTE_V $b64")
        }
    }

    private fun captureLosslessScreenshot() {
        activityScope.launch(Dispatchers.IO) {
            val raw = KestrelNativeBridge.captureShmArgb(shmFbPath(), 0, 0)
            val savedName = if (raw != null && raw.size >= 3) {
                val w = raw[0]
                val h = raw[1]
                if (w > 0 && h > 0 && raw.size >= 2 + w * h) {
                    val bmp = Bitmap.createBitmap(raw, 2, w, w, h, Bitmap.Config.ARGB_8888)
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val fileName = "Kestrel_${ts}.png"
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Kestrel")
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    }
                    bmp.recycle()
                    if (uri != null) fileName else null
                } else null
            } else null

            withContext(Dispatchers.Main) {
                val msg = if (savedName != null) "已保存无损截屏至相册 Pictures/Kestrel/$savedName" else "截屏失败：等待桌面帧"
                Toast.makeText(this@DesktopActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Auto-thaw if user enters Desktop directly while Smart Frozen
        if (dev.kestrel.linux.service.KestrelEngineService.runMode.value == dev.kestrel.linux.service.ServiceRunMode.SMART_FROZEN) {
            dev.kestrel.linux.service.KestrelEngineService.dispatch(
                this,
                dev.kestrel.linux.service.KestrelEngineService.ACTION_THAW,
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            syncAndroidClipboardToWayland()
        }
    }

    private fun syncAndroidClipboardToWayland() {
        runCatching {
            val fbDir = KestrelApp.instance.containerRuntime.fbDir
            if (KestrelHostEventBridge.exportAndroidClipboardImageToGuest(this, fbDir)) {
                sendInput("CLIP_IMG")
                return
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
            if (text.isNotEmpty() && text != lastSyncedClip && text != KestrelHostEventBridge.lastFromLinuxClip && text.length <= 4096) {
                lastSyncedClip = text
                val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                sendInput("CLIP_SET $b64")
            }
        }
    }

    private fun applyViewportTransform() {
        val w = surfaceView.width.toFloat().coerceAtLeast(1f)
        val h = surfaceView.height.toFloat().coerceAtLeast(1f)
        val maxPanX = (w * (zoomScale - 1f)) / 2f
        val maxPanY = (h * (zoomScale - 1f)) / 2f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
        surfaceView.scaleX = zoomScale
        surfaceView.scaleY = zoomScale
        surfaceView.translationX = panX
        surfaceView.translationY = panY + imePanY
        zoomResetPill.visibility = if (zoomScale > 1.03f) View.VISIBLE else View.GONE
        if (zoomScale > 1.03f) {
            zoomResetPill.text = "${String.format(Locale.US, "%.1f", zoomScale)}x 复原"
        }
    }

    private fun resetZoom() {
        zoomScale = 1.0f
        panX = 0f
        panY = 0f
        applyViewportTransform()
    }

    private enum class SplitIconMode { LEFT, RIGHT, OVERVIEW, SWITCH }

    private fun makeVisualSplitButton(label: String, mode: SplitIconMode, pad: Int, onClick: () -> Unit): LinearLayout {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#18FFFFFF"))
                cornerRadius = dp(10).toFloat()
                setStroke(1, Color.parseColor("#2AFFFFFF"))
            }
            setPadding(pad, dp(5), pad, dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
            addView(
                SplitIconView(this@DesktopActivity, mode),
                LinearLayout.LayoutParams(dp(16), dp(12)).apply { rightMargin = dp(5) },
            )
            addView(
                TextView(this@DesktopActivity).apply {
                    text = label
                    setTextColor(Color.parseColor("#E6EAF0"))
                    textSize = 11f
                },
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }
    }

    private class SplitIconView(context: Context, private val mode: SplitIconMode) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9BA3B2")
            style = Paint.Style.STROKE
            strokeWidth = 2.2f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF5A36")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = 1.5f
            canvas.drawRoundRect(RectF(pad, pad, w - pad, h - pad), 3f, 3f, strokePaint)
            when (mode) {
                SplitIconMode.LEFT -> canvas.drawRoundRect(RectF(pad + 2f, pad + 2f, w * 0.48f, h - pad - 2f), 2f, 2f, fillPaint)
                SplitIconMode.RIGHT -> canvas.drawRoundRect(RectF(w * 0.52f, pad + 2f, w - pad - 2f, h - pad - 2f), 2f, 2f, fillPaint)
                SplitIconMode.OVERVIEW -> {
                    val mx = w * 0.5f
                    val my = h * 0.5f
                    canvas.drawRect(pad + 2f, pad + 2f, mx - 1.5f, my - 1.5f, fillPaint)
                    canvas.drawRect(mx + 1.5f, pad + 2f, w - pad - 2f, my - 1.5f, fillPaint)
                    canvas.drawRect(pad + 2f, my + 1.5f, mx - 1.5f, h - pad - 2f, fillPaint)
                    canvas.drawRect(mx + 1.5f, my + 1.5f, w - pad - 2f, h - pad - 2f, fillPaint)
                }
                SplitIconMode.SWITCH -> {
                    canvas.drawRect(pad + 2f, pad + 2f, w * 0.62f, h * 0.72f, fillPaint)
                    canvas.drawRect(w * 0.38f, h * 0.30f, w - pad - 2f, h - pad - 2f, strokePaint)
                }
            }
        }
    }

    private fun makeSheetChip(
        label: String,
        padH: Int,
        padV: Int,
        accent: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(if (accent) Color.parseColor("#FF5A36") else Color.parseColor("#E6EAF0"))
            background = GradientDrawable().apply {
                setColor(if (accent) Color.parseColor("#24FF5A36") else Color.parseColor("#16FFFFFF"))
                cornerRadius = 999f
                setStroke(1, if (accent) Color.parseColor("#66FF5A36") else Color.parseColor("#28FFFFFF"))
            }
            textSize = 11f
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = (padH * 0.6f).toInt() }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }
    }

    private fun enterImmersiveDesktopMode() {
        window.insetsController?.let { ctrl ->
            ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun sendInput(cmd: String) {
        inputExecutor.execute {
            runCatching {
                val bytes = cmd.toByteArray(Charsets.UTF_8)
                udpSocket?.send(DatagramPacket(bytes, bytes.size, localhostAddr, 47292))
            }
        }
    }

    private fun mapDirectTouchToFb(eventX: Float, eventY: Float): Pair<Int, Int> {
        // Transform unscaled viewportContainer coordinates into zoomed/panned surfaceView framebuffer coordinates
        val w = viewportContainer.width.toFloat().coerceAtLeast(1f)
        val h = viewportContainer.height.toFloat().coerceAtLeast(1f)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val localX = (eventX - panX - cx) / zoomScale + cx
        val localY = (eventY - (panY + imePanY) - cy) / zoomScale + cy
        val gx = ((localX / w) * fbWidth).toInt().coerceIn(0, fbWidth - 1)
        val gy = ((localY / h) * fbHeight).toInt().coerceIn(0, fbHeight - 1)
        return gx to gy
    }

    private fun handleTouch(event: MotionEvent) {
        if (isPinching) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                touchDownRawX = event.rawX
                touchDownRawY = event.rawY
                lastTouchX = event.x
                lastTouchY = event.y
                lastFocusedY = event.rawY
                maxPointerCount = 1
                threeFingerHandled = false
                longPressTriggered = false
                directLeftPressed = false
                scrollAccumX = 0f
                scrollAccumY = 0f
                flingVelocityY = 0f
                mainHandler.removeCallbacks(flingRunnable)
                scrollVelocityTracker?.recycle()
                scrollVelocityTracker = VelocityTracker.obtain()
                scrollVelocityTracker?.addMovement(event)

                if (trackpadMode) {
                    val now = System.currentTimeMillis()
                    if (now - lastTapUpTime < 260L) {
                        trackpadDragging = true
                        sendInput("DOWN 1")
                    }
                } else {
                    touchOverlay.triggerTapRipple(event.rawX, event.rawY)
                    val (gx, gy) = mapDirectTouchToFb(event.x, event.y)
                    // Defer DOWN 1 until drag slop or quick-tap UP so 380ms long-press sends PURE right-click (never an accidental left-click!)
                    sendInput("MOVE $gx $gy")
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, 380L)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointerCount = maxOf(maxPointerCount, event.pointerCount)
                mainHandler.removeCallbacks(longPressRunnable)
                if (!trackpadMode && event.pointerCount >= 2 && directLeftPressed) {
                    sendInput("UP 1")
                    directLeftPressed = false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y

                if (!trackpadMode && maxPointerCount == 1 && event.pointerCount == 1 && !longPressTriggered) {
                    val movedDist = hypot((event.x - touchDownX).toDouble(), (event.y - touchDownY).toDouble())
                    if (movedDist > 14.0) {
                        mainHandler.removeCallbacks(longPressRunnable)
                        if (!directLeftPressed) {
                            val (sx, sy) = mapDirectTouchToFb(touchDownX, touchDownY)
                            sendInput("MOVE $sx $sy")
                            sendInput("DOWN 1")
                            directLeftPressed = true
                        }
                    }
                }
                if (longPressTriggered) return

                if (event.pointerCount >= 3 && !threeFingerHandled) {
                    val totalDx = event.x - touchDownX
                    val totalDy = event.y - touchDownY
                    if (abs(totalDx) > 85f) {
                        threeFingerHandled = true
                        surfaceView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        sendInput("KEY Alt+Tab")
                    } else if (totalDy < -85f) {
                        threeFingerHandled = true
                        surfaceView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        sendInput("KEY Super_L+w")
                    } else if (totalDy > 85f) {
                        threeFingerHandled = true
                        surfaceView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        sendInput("KEY Super_L+d")
                    }
                    return
                }

                if (trackpadMode) {
                    if (event.pointerCount == 2) {
                        scrollVelocityTracker?.addMovement(event)
                        if (abs(dx) > abs(dy) * 1.25f) {
                            scrollAccumX += dx
                            if (abs(scrollAccumX) >= 24f) {
                                val steps = (scrollAccumX / 24f).toInt()
                                scrollAccumX -= steps * 24f
                                val dir = if (KestrelApp.instance.prefs.naturalScroll) -steps else steps
                                if (dir != 0) sendInput("HSCROLL $dir")
                            }
                        } else {
                            scrollAccumY += dy
                            if (abs(scrollAccumY) >= 24f) {
                                val steps = (scrollAccumY / 24f).toInt()
                                scrollAccumY -= steps * 24f
                                val dir = if (KestrelApp.instance.prefs.naturalScroll) -steps else steps
                                if (dir != 0) sendInput("SCROLL $dir")
                            }
                        }
                    } else if (event.pointerCount == 1) {
                        val sens = KestrelApp.instance.prefs.touchpadSensitivity
                        val speed = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        val accel = when {
                            speed < 4f -> 0.85f * sens
                            speed < 18f -> 1.45f * sens
                            else -> 2.35f * sens
                        }
                        val mx = (dx * accel).toInt()
                        val my = (dy * accel).toInt()
                        if (mx != 0 || my != 0) sendInput("MOVEREL $mx $my")
                    }
                } else {
                    if (event.pointerCount == 2) {
                        if (zoomScale > 1.03f) {
                            panX += dx * zoomScale
                            panY += dy * zoomScale
                            applyViewportTransform()
                        } else {
                            scrollVelocityTracker?.addMovement(event)
                            if (abs(dx) > abs(dy) * 1.25f) {
                                scrollAccumX += dx
                                if (abs(scrollAccumX) >= 26f) {
                                    val steps = (scrollAccumX / 26f).toInt()
                                    scrollAccumX -= steps * 26f
                                    val dir = if (KestrelApp.instance.prefs.naturalScroll) -steps else steps
                                    if (dir != 0) sendInput("HSCROLL $dir")
                                }
                            } else {
                                scrollAccumY += dy
                                if (abs(scrollAccumY) >= 26f) {
                                    val steps = (scrollAccumY / 26f).toInt()
                                    scrollAccumY -= steps * 26f
                                    val dir = if (KestrelApp.instance.prefs.naturalScroll) -steps else steps
                                    if (dir != 0) sendInput("SCROLL $dir")
                                }
                            }
                        }
                    } else if (maxPointerCount == 1 && event.pointerCount == 1) {
                        val (gx, gy) = mapDirectTouchToFb(event.x, event.y)
                        sendInput("MOVE $gx $gy")
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (maxPointerCount == 2 && zoomScale <= 1.03f) {
                    scrollVelocityTracker?.computeCurrentVelocity(1000, 4200f)
                    val vy = scrollVelocityTracker?.yVelocity ?: 0f
                    if (abs(vy) > 180f) {
                        flingVelocityY = vy
                        flingAccumY = 0f
                        mainHandler.postDelayed(flingRunnable, 16L)
                    }
                }
                scrollVelocityTracker?.recycle()
                scrollVelocityTracker = null
                if (longPressTriggered) {
                    longPressTriggered = false
                    return
                }
                if (trackpadMode) {
                    if (trackpadDragging) {
                        sendInput("UP 1")
                        trackpadDragging = false
                        lastTapUpTime = 0L
                    } else {
                        val moved = abs(event.x - touchDownX) + abs(event.y - touchDownY)
                        if (moved < 20f && !threeFingerHandled) {
                            when {
                                maxPointerCount >= 3 -> {
                                    surfaceView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    sendInput("CLICK 2") // 3-finger tap = Middle Click
                                }
                                maxPointerCount == 2 -> {
                                    surfaceView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    sendInput("CLICK 3") // 2-finger tap = Right Click
                                }
                                else -> {
                                    sendInput("CLICK 1")
                                    lastTapUpTime = System.currentTimeMillis()
                                }
                            }
                        }
                    }
                } else {
                    val moved = abs(event.x - touchDownX) + abs(event.y - touchDownY)
                    if (maxPointerCount >= 3 && moved < 26f && !threeFingerHandled && event.actionMasked == MotionEvent.ACTION_UP) {
                        surfaceView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        sendInput("CLICK 2") // 3-finger tap = Middle Click (close tab / open link in background)
                    } else if (maxPointerCount == 1) {
                        if (directLeftPressed) {
                            sendInput("UP 1")
                            directLeftPressed = false
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            val now = System.currentTimeMillis()
                            val (gx, gy) = mapDirectTouchToFb(event.x, event.y)
                            // Smart Double-Tap Snapping: snaps 2nd tap within 320ms & 28px to exact 1st tap coordinate
                            if (now - lastClickTimeMs < 320L && lastClickGx >= 0 &&
                                hypot((gx - lastClickGx).toDouble(), (gy - lastClickGy).toDouble()) <= 28.0
                            ) {
                                sendInput("MOVE $lastClickGx $lastClickGy")
                                sendInput("CLICK 1")
                                lastClickTimeMs = 0L
                            } else {
                                sendInput("MOVE $gx $gy")
                                sendInput("CLICK 1")
                                lastClickTimeMs = now
                                lastClickGx = gx
                                lastClickGy = gy
                            }
                        }
                    }
                }
            }
        }
    }

    private fun forwardCapturedPointer(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val sens = KestrelApp.instance.prefs.touchpadSensitivity
                sendInput("MOVEREL ${(event.x * sens).toInt()} ${(event.y * sens).toInt()}")
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                val btn = when (event.actionButton) {
                    MotionEvent.BUTTON_SECONDARY -> 3
                    MotionEvent.BUTTON_TERTIARY -> 2
                    MotionEvent.BUTTON_BACK -> 8
                    MotionEvent.BUTTON_FORWARD -> 9
                    else -> 1
                }
                sendInput("DOWN $btn")
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val btn = when (event.actionButton) {
                    MotionEvent.BUTTON_SECONDARY -> 3
                    MotionEvent.BUTTON_TERTIARY -> 2
                    MotionEvent.BUTTON_BACK -> 8
                    MotionEvent.BUTTON_FORWARD -> 9
                    else -> 1
                }
                sendInput("UP $btn")
            }
            MotionEvent.ACTION_SCROLL -> {
                val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (abs(vScroll) > 0.01f) {
                    val steps = (vScroll * 3f).toInt().coerceIn(-6, 6)
                    if (steps != 0) sendInput("SCROLL ${-steps}")
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.isCtrlPressed && event.isAltPressed && event.isShiftPressed && event.keyCode == KeyEvent.KEYCODE_Q) {
                surfaceView.releasePointerCapture()
                pointerCaptured = false
                return true
            }
            val xKey = when (event.keyCode) {
                KeyEvent.KEYCODE_ESCAPE -> "Escape"
                KeyEvent.KEYCODE_TAB -> when {
                    event.isMetaPressed -> "Super_L+Tab"
                    event.isAltPressed -> "Alt+Tab"
                    event.isShiftPressed -> "ISO_Left_Tab"
                    else -> "Tab"
                }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "Return"
                KeyEvent.KEYCODE_DEL -> "BackSpace"
                KeyEvent.KEYCODE_FORWARD_DEL -> "Delete"
                KeyEvent.KEYCODE_INSERT -> "Insert"
                KeyEvent.KEYCODE_MOVE_HOME -> "Home"
                KeyEvent.KEYCODE_MOVE_END -> "End"
                KeyEvent.KEYCODE_PAGE_UP -> "Prior"
                KeyEvent.KEYCODE_PAGE_DOWN -> "Next"
                KeyEvent.KEYCODE_SPACE -> if (event.isCtrlPressed) "ctrl+space" else "space"
                KeyEvent.KEYCODE_DPAD_UP -> if (event.isMetaPressed) "Super_L+Up" else "Up"
                KeyEvent.KEYCODE_DPAD_DOWN -> if (event.isMetaPressed) "Super_L+Down" else "Down"
                KeyEvent.KEYCODE_DPAD_LEFT -> when {
                    event.isMetaPressed -> "Super_L+Left"
                    event.isAltPressed -> "Alt+Left"
                    else -> "Left"
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> when {
                    event.isMetaPressed -> "Super_L+Right"
                    event.isAltPressed -> "Alt+Right"
                    else -> "Right"
                }
                KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> "Super_L"
                KeyEvent.KEYCODE_F1 -> "F1"
                KeyEvent.KEYCODE_F2 -> "F2"
                KeyEvent.KEYCODE_F3 -> "F3"
                KeyEvent.KEYCODE_F4 -> if (event.isAltPressed) "Alt+F4" else "F4"
                KeyEvent.KEYCODE_F5 -> "F5"
                KeyEvent.KEYCODE_F6 -> "F6"
                KeyEvent.KEYCODE_F7 -> "F7"
                KeyEvent.KEYCODE_F8 -> "F8"
                KeyEvent.KEYCODE_F9 -> "F9"
                KeyEvent.KEYCODE_F10 -> "F10"
                KeyEvent.KEYCODE_F11 -> "F11"
                KeyEvent.KEYCODE_F12 -> "F12"
                else -> null
            }
            if (xKey != null) {
                sendInput("KEY $xKey")
                return true
            }
            val uni = event.unicodeChar
            if (uni > 0) {
                val ch = uni.toChar()
                when {
                    event.isCtrlPressed && event.isShiftPressed -> sendInput("KEY ctrl+shift+${ch.lowercaseChar()}")
                    event.isCtrlPressed && event.isAltPressed -> sendInput("KEY ctrl+alt+${ch.lowercaseChar()}")
                    event.isCtrlPressed -> sendInput("KEY ctrl+${ch.lowercaseChar()}")
                    event.isAltPressed -> sendInput("KEY alt+${ch.lowercaseChar()}")
                    event.isMetaPressed -> sendInput("KEY Super_L+${ch.lowercaseChar()}")
                    else -> sendInput("TEXT $ch")
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (displayHandle != 0L) {
            KestrelNativeBridge.displayDetach(displayHandle)
        }
        displayHandle = KestrelNativeBridge.displayAttach(holder.surface, shmFbPath())
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (displayHandle == 0L) return
        // Smooth 60Hz pacing gate on 120Hz displays: avoids redundant 120Hz main-thread SHM hashing while matching Xvfb/KWin 60fps
        if (frameTimeNanos - lastBlitAttemptNanos < 15_500_000L) {
            Choreographer.getInstance().postFrameCallback(this)
            return
        }
        lastBlitAttemptNanos = frameTimeNanos
        val rc = KestrelNativeBridge.displayBlit(displayHandle)
        if (rc == 1) activeBlitCount++ else if (rc == 2) idleTickCount++
        if (rc == 1 || rc == 2) {
            if (!firstFrameRendered) {
                firstFrameRendered = true
                bootSplashOverlay.animate()
                    .alpha(0f)
                    .setDuration(220L)
                    .withEndAction { bootSplashOverlay.visibility = View.GONE }
                    .start()
            }
            val (w, h) = KestrelNativeBridge.displayDimensions(displayHandle)
            if (w > 0 && h > 0) {
                fbWidth = w
                fbHeight = h
            }
            val elapsed = frameTimeNanos - lastFpsTime
            if (elapsed >= 1_000_000_000L) {
                val gpuTag = resolveGpuStatusTag()
                val engineTag = if (KestrelApp.instance.containerRuntime.isUsingRootChroot.value) "Chroot" else "PRoot"
                val fpsLabel = if (activeBlitCount == 0 && idleTickCount > 0) "省电静帧" else "${activeBlitCount}Hz"
                val batt = runCatching {
                    val st = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val lv = st?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                    val sc = st?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
                    if (lv >= 0) " · ${lv * 100 / sc}%" else ""
                }.getOrDefault("")
                statusText.text = "● Plasma 6 ($engineTag) · $gpuTag · ${fbWidth}×${fbHeight} · $fpsLabel$batt"
                activeBlitCount = 0
                idleTickCount = 0
                lastFpsTime = frameTimeNanos
            }
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Choreographer.getInstance().removeFrameCallback(this)
        if (displayHandle != 0L) {
            KestrelNativeBridge.displayDetach(displayHandle)
            displayHandle = 0L
        }
        if (pointerCaptured) {
            surfaceView.releasePointerCapture()
            pointerCaptured = false
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        Choreographer.getInstance().removeFrameCallback(this)
        if (displayHandle != 0L) {
            KestrelNativeBridge.displayDetach(displayHandle)
            displayHandle = 0L
        }
        if (::audioBridge.isInitialized) audioBridge.stop()
        activityScope.cancel()
        udpSocket?.close()
        inputExecutor.shutdownNow()
        super.onDestroy()
    }
}

/**
 * Lightweight 60fps tactile ripple overlay for direct touch & 380ms long-press right-click feedback.
 */
private class TouchRippleOverlay(context: Context) : View(context) {
    private var rippleX = 0f
    private var rippleY = 0f
    private var startMs = 0L
    private var isLongPress = false
    private val durationMs = 220L

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    fun triggerTapRipple(x: Float, y: Float) {
        rippleX = x
        rippleY = y
        isLongPress = false
        startMs = System.currentTimeMillis()
        postInvalidateOnAnimation()
    }

    fun triggerLongPressBurst(x: Float, y: Float) {
        rippleX = x
        rippleY = y
        isLongPress = true
        startMs = System.currentTimeMillis()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        if (startMs == 0L) return
        val elapsed = System.currentTimeMillis() - startMs
        if (elapsed >= durationMs) {
            startMs = 0L
            return
        }
        val t = elapsed.toFloat() / durationMs.toFloat()
        val alpha = ((1f - t) * 210).toInt().coerceIn(0, 255)
        ringPaint.color = if (isLongPress) Color.argb(alpha, 255, 90, 54) else Color.argb(alpha, 243, 245, 248)
        val radius = if (isLongPress) (36f * (1f - t * 0.4f) + 12f) else (10f + 34f * t)
        canvas.drawCircle(rippleX, rippleY, radius, ringPaint)
        postInvalidateOnAnimation()
    }
}
