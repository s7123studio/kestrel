package dev.kestrel.linux.desktop

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.kestrel.linux.bridge.KestrelNativeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Dual-Screen External Monitor Companion Activity ("Kestrel Control Pad"):
 * Launches automatically on the phone's built-in display when an external Type-C monitor is driving
 * KDE Plasma 6 Wayland, turning the phone into a 120Hz Glass Multi-Touch Trackpad + Geek Macro Deck
 * + Live Snapdragon Silicon Telemetry Strip.
 */
class ExternalControlPadActivity : ComponentActivity() {
    companion object {
        fun launch(context: Context) {
            context.startActivity(
                Intent(context, ExternalControlPadActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val inputExecutor = Executors.newSingleThreadExecutor()
    private var udpSocket: DatagramSocket? = null
    private val localhostAddr by lazy { InetAddress.getByName("127.0.0.1") }

    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastTapUp = 0L
    private var dragging = false
    private var maxPointers = 1
    private var swipeHandled = false
    private var scrollAccum = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        udpSocket = runCatching { DatagramSocket() }.getOrNull()

        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#07080A"))
            setPadding(dp(16), dp(36), dp(16), dp(20))
        }

        // Top Live Telemetry Strip
        val telemetryText = TextView(this).apply {
            text = "● KESTREL 外接双屏控制台 · 正在采集芯片遥测..."
            setTextColor(Color.parseColor("#2EE59D"))
            textSize = 12f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#101216"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#232832"))
            }
        }
        root.addView(
            telemetryText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) },
        )

        // Geek Macro Row
        val macroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val macros = listOf(
            "Super" to "KEY Super_L",
            "总览" to "KEY Super_L+w",
            "左分屏" to "KEY Super_L+Left",
            "右分屏" to "KEY Super_L+Right",
            "终端" to "LAUNCH konsole",
            "退出" to "EXIT",
        )
        macros.forEach { (label, cmd) ->
            macroRow.addView(
                TextView(this).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(if (cmd == "EXIT") Color.parseColor("#FF5A36") else Color.parseColor("#F3F5F8"))
                    textSize = 11.5f
                    setPadding(dp(6), dp(10), dp(6), dp(10))
                    background = GradientDrawable().apply {
                        setColor(if (cmd == "EXIT") Color.parseColor("#24FF5A36") else Color.parseColor("#151922"))
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(1), Color.parseColor("#252B37"))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = dp(6)
                    }
                    setOnClickListener {
                        if (cmd == "EXIT") finish() else sendInput(cmd)
                    }
                },
            )
        }
        root.addView(
            macroRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) },
        )

        // Giant 120Hz Glass Multi-Touch Trackpad
        val trackpad = TextView(this).apply {
            text = "KESTREL 120Hz 玻璃触控板\n\n单指移动 · 轻点左键 · 双击按住拖动\n双指轻点右键 · 双指滚动 · 三指横滑 Alt+Tab"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#586274"))
            textSize = 13f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D1015"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#262C38"))
            }
            setOnTouchListener { _, ev ->
                handleTrackpad(ev)
                true
            }
        }
        root.addView(
            trackpad,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        setContentView(root)

        scope.launch {
            while (isActive) {
                val m = withContext(Dispatchers.IO) {
                    runCatching { KestrelNativeBridge.collectLiveMetrics(false) }.getOrNull()
                }
                if (m != null) {
                    val maxMhz = (m.cpuCores.maxOfOrNull { it.currentKhz } ?: 0) / 1000
                    val temp = m.thermals.firstOrNull()?.tempCelsius ?: 0f
                    val gb = 1024.0 * 1024.0 * 1024.0
                    telemetryText.text = String.format(
                        "● 外接屏 Plasma 6 · %dC %dMHz · %.1f/%.1fG · %.1f°C",
                        m.cpuCores.size,
                        maxMhz,
                        m.memUsedBytes / gb,
                        m.memTotalBytes / gb,
                        temp,
                    )
                }
                delay(1500L)
            }
        }
    }

    private fun handleTrackpad(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                maxPointers = 1
                swipeHandled = false
                scrollAccum = 0f
                if (System.currentTimeMillis() - lastTapUp < 260L) {
                    dragging = true
                    sendInput("DOWN 1")
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> maxPointers = maxOf(maxPointers, ev.pointerCount)
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - lastX
                val dy = ev.y - lastY
                lastX = ev.x
                lastY = ev.y
                if (ev.pointerCount >= 3 && !swipeHandled) {
                    if (abs(ev.x - downX) > 90f) {
                        swipeHandled = true
                        sendInput("KEY Alt+Tab")
                    }
                } else if (ev.pointerCount == 2) {
                    scrollAccum += dy
                    if (abs(scrollAccum) >= 24f) {
                        val steps = (scrollAccum / 24f).toInt()
                        scrollAccum -= steps * 24f
                        sendInput("SCROLL ${-steps}")
                    }
                } else if (ev.pointerCount == 1) {
                    val speed = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    val accel = if (speed < 4f) 0.9f else if (speed < 18f) 1.6f else 2.5f
                    val mx = (dx * accel).toInt()
                    val my = (dy * accel).toInt()
                    if (mx != 0 || my != 0) sendInput("MOVEREL $mx $my")
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    sendInput("UP 1")
                    dragging = false
                } else {
                    val moved = abs(ev.x - downX) + abs(ev.y - downY)
                    if (moved < 20f && !swipeHandled) {
                        if (maxPointers >= 2) {
                            sendInput("CLICK 3")
                        } else {
                            sendInput("CLICK 1")
                            lastTapUp = System.currentTimeMillis()
                        }
                    }
                }
            }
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

    override fun onDestroy() {
        scope.cancel()
        udpSocket?.close()
        inputExecutor.shutdownNow()
        super.onDestroy()
    }
}
