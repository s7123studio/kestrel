package dev.kestrel.linux.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as APath
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

enum class KestrelLogoMotion {
    /** 1. 红隼俯冲 · Stoop Launch */
    STOOP,

    /** 2. 热冻结唤醒 · Thaw Pulse */
    PULSE,

    /** 3. 极客线框构建 · CAD Blueprint */
    BLUEPRINT,

    /** 4. 气流悬停 · Wind Hover */
    HOVER,
}

private val TitaniumWhite = Color(0xFFF4F6FA)
private val VermilionRed = Color(0xFFFF4E2A)
private val CardObsidian = Color(0xFF07080B)
private val CardBorder = Color(0xFF282C35)
private val SnapEasing = CubicBezierEasing(0.19f, 1f, 0.22f, 1f)

private fun buildBladePath(): Path = Path().apply {
    moveTo(25.6f, 26.9f)
    lineTo(38.0f, 37.3f)
    lineTo(38.0f, 74.9f)
    lineTo(25.6f, 83.0f)
    close()
}

private fun buildWingsPath(): Path = Path().apply {
    moveTo(40.9f, 51.7f)
    lineTo(72.5f, 31.2f)
    lineTo(70.3f, 40.8f)
    lineTo(49.2f, 57.4f)
    lineTo(75.7f, 42.3f)
    lineTo(70.6f, 53.8f)
    lineTo(40.9f, 73.1f)
    close()
}

private fun buildTailPath(): Path = Path().apply {
    moveTo(59.2f, 64.5f)
    lineTo(82.1f, 83.0f)
    lineTo(71.5f, 83.0f)
    lineTo(57.4f, 72.7f)
    lineTo(66.6f, 83.0f)
    lineTo(57.5f, 83.0f)
    lineTo(45.9f, 73.1f)
    close()
}

private fun buildSparkPath(): Path = Path().apply {
    moveTo(82.4f, 25.0f)
    lineTo(78.7f, 34.4f)
    lineTo(73.8f, 37.4f)
    lineTo(76.4f, 28.7f)
    close()
}

private fun segProgress(t: Float, start: Float, end: Float): Float {
    if (t <= start) return 0f
    if (t >= end) return 1f
    return SnapEasing.transform((t - start) / (end - start))
}

/**
 * Native 120Hz hardware-accelerated Compose Canvas renderer for all 4 Kestrel pure-SVG kinetic marks.
 * Uses the exact 108x108 4-path brand geometry with zero WebView overhead.
 */
@Composable
fun KestrelAnimatedMark(
    motion: KestrelLogoMotion,
    modifier: Modifier = Modifier.size(64.dp),
    showCardBackground: Boolean = true,
) {
    val durationMs = when (motion) {
        KestrelLogoMotion.STOOP -> 3400
        KestrelLogoMotion.PULSE -> 2600
        KestrelLogoMotion.BLUEPRINT -> 4200
        KestrelLogoMotion.HOVER -> 3200
    }
    val infinite = rememberInfiniteTransition(label = "kestrel_mark_${motion.name}")
    val t by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMs, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )

    val blade = remember { buildBladePath() }
    val wings = remember { buildWingsPath() }
    val tail = remember { buildTailPath() }
    val spark = remember { buildSparkPath() }
    val bodyCombined = remember {
        Path().apply {
            addPath(blade)
            addPath(wings)
            addPath(tail)
        }
    }
    val pmBlade = remember { PathMeasure().apply { setPath(blade, true) } }
    val pmWings = remember { PathMeasure().apply { setPath(wings, true) } }
    val pmTail = remember { PathMeasure().apply { setPath(tail, true) } }
    val pmSpark = remember { PathMeasure().apply { setPath(spark, true) } }

    Canvas(modifier = modifier) {
        val s = minOf(size.width, size.height) / 108f
        val ox = (size.width - 108f * s) * 0.5f
        val oy = (size.height - 108f * s) * 0.5f
        withTransform({
            translate(ox, oy)
            scale(s, s, Offset.Zero)
        }) {
            if (showCardBackground) {
                drawRoundRect(
                    color = CardObsidian,
                    topLeft = Offset(4f, 4f),
                    size = Size(100f, 100f),
                    cornerRadius = CornerRadius(22f, 22f),
                )
                drawRoundRect(
                    color = CardBorder,
                    topLeft = Offset(4f, 4f),
                    size = Size(100f, 100f),
                    cornerRadius = CornerRadius(22f, 22f),
                    style = Stroke(width = 1.2f),
                )
            }

            val cardClip = Path().apply {
                addRoundRect(
                    androidx.compose.ui.geometry.RoundRect(
                        left = 4f,
                        top = 4f,
                        right = 104f,
                        bottom = 104f,
                        cornerRadius = CornerRadius(22f, 22f),
                    ),
                )
            }

            clipPath(cardClip) {
                when (motion) {
                    KestrelLogoMotion.STOOP -> drawStoop(t, blade, wings, tail, spark)
                    KestrelLogoMotion.PULSE -> drawPulse(t, blade, wings, tail, spark, bodyCombined)
                    KestrelLogoMotion.BLUEPRINT -> drawBlueprint(t, blade, wings, tail, spark, pmBlade, pmWings, pmTail, pmSpark)
                    KestrelLogoMotion.HOVER -> drawHover(t, blade, wings, tail, spark)
                }
            }
        }
    }
}

private fun DrawScope.drawStoop(t: Float, blade: Path, wings: Path, tail: Path, spark: Path) {
    val exitAlpha = if (t > 0.86f) (1f - ((t - 0.86f) / 0.10f).coerceIn(0f, 1f)) else 1f
    val exitShift = if (t > 0.86f) ((t - 0.86f) / 0.10f).coerceIn(0f, 1f) * 12f else 0f

    // Subtle aerodynamic wind streak (top-right -> bottom-left)
    if (t < 0.36f) {
        val p = (t / 0.36f).coerceIn(0f, 1f)
        val x1 = 98f - p * 88f
        val y1 = 14f + p * 82f
        val alpha = sin(p * PI).toFloat() * 0.55f
        drawLine(
            color = VermilionRed.copy(alpha = alpha),
            start = Offset(x1 + 14f, y1 - 13f),
            end = Offset(x1 - 10f, y1 + 9f),
            strokeWidth = 1.3f,
            cap = StrokeCap.Round,
        )
    }

    val pBlade = segProgress(t, 0.00f, 0.22f)
    withTransform({
        translate((1f - pBlade) * 18f - exitShift, -(1f - pBlade) * 16f + exitShift)
    }) {
        drawPath(blade, TitaniumWhite.copy(alpha = pBlade * exitAlpha))
    }

    val pWings = segProgress(t, 0.05f, 0.28f)
    withTransform({
        translate((1f - pWings) * 22f - exitShift, -(1f - pWings) * 18f + exitShift)
        rotate((1f - pWings) * 5f, Offset(58f, 52f))
    }) {
        drawPath(wings, TitaniumWhite.copy(alpha = pWings * exitAlpha))
    }

    val pTail = segProgress(t, 0.10f, 0.34f)
    withTransform({
        translate((1f - pTail) * 16f - exitShift, -(1f - pTail) * 14f + exitShift)
    }) {
        drawPath(tail, TitaniumWhite.copy(alpha = pTail * exitAlpha))
    }

    val pSpark = segProgress(t, 0.18f, 0.38f)
    val sScale = if (pSpark < 0.8f) 0.4f + pSpark * 0.9f else 1.12f - (pSpark - 0.8f) * 0.6f
    withTransform({
        translate((1f - pSpark) * 10f - exitShift * 0.6f, -(1f - pSpark) * 10f + exitShift * 0.6f)
        scale(sScale, sScale, Offset(78f, 31f))
    }) {
        drawPath(spark, VermilionRed.copy(alpha = pSpark * exitAlpha))
    }
}

private fun DrawScope.drawPulse(
    t: Float,
    blade: Path,
    wings: Path,
    tail: Path,
    spark: Path,
    bodyCombined: Path,
) {
    val breathe = 0.86f + 0.14f * sin(t * 2f * PI).toFloat()
    drawPath(blade, TitaniumWhite.copy(alpha = breathe))
    drawPath(wings, TitaniumWhite.copy(alpha = breathe))
    drawPath(tail, TitaniumWhite.copy(alpha = breathe))

    // Diagonal cool-to-white energy sheen clipped strictly to logo geometry
    if (t < 0.68f) {
        val p = t / 0.68f
        val offset = -50f + p * 165f
        clipPath(bodyCombined) {
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, Color(0x7060A5FA), Color(0xCCFFFFFF), Color.Transparent),
                    start = Offset(offset - 22f, offset - 22f),
                    end = Offset(offset + 22f, offset + 22f),
                ),
                topLeft = Offset(0f, 0f),
                size = Size(108f, 108f),
            )
        }
    }

    // Expanding precision radar ring around vermilion spark
    val ringP = (t / 0.72f).coerceIn(0f, 1f)
    if (ringP < 1f) {
        drawCircle(
            color = VermilionRed.copy(alpha = (1f - ringP) * 0.75f),
            radius = 3.5f + ringP * 16f,
            center = Offset(78f, 31f),
            style = Stroke(width = 1.4f * (1f - ringP * 0.75f)),
        )
    }

    val spScale = 0.96f + 0.14f * sin(t * 2f * PI).toFloat()
    withTransform({ scale(spScale, spScale, Offset(78f, 31f)) }) {
        drawPath(spark, VermilionRed)
    }
}

private fun DrawScope.drawBlueprint(
    t: Float,
    blade: Path,
    wings: Path,
    tail: Path,
    spark: Path,
    pmBlade: PathMeasure,
    pmWings: PathMeasure,
    pmTail: PathMeasure,
    pmSpark: PathMeasure,
) {
    val gridAlpha = if (t < 0.45f) 0.22f else 0.08f
    val gridColor = Color(0xFF6E788A).copy(alpha = gridAlpha)
    drawLine(gridColor, Offset(25.6f, 14f), Offset(25.6f, 94f), strokeWidth = 0.45f)
    drawLine(gridColor, Offset(82.4f, 14f), Offset(82.4f, 94f), strokeWidth = 0.45f)
    drawLine(gridColor, Offset(14f, 25f), Offset(94f, 25f), strokeWidth = 0.45f)
    drawLine(gridColor, Offset(14f, 83f), Offset(94f, 83f), strokeWidth = 0.45f)

    val fadeOut = if (t > 0.86f) (1f - ((t - 0.86f) / 0.10f).coerceIn(0f, 1f)) else 1f
    val fillBodyAlpha = segProgress(t, 0.34f, 0.48f) * fadeOut
    val fillSparkAlpha = segProgress(t, 0.40f, 0.52f) * fadeOut

    if (fillBodyAlpha > 0.01f) {
        drawPath(blade, TitaniumWhite.copy(alpha = fillBodyAlpha))
        drawPath(wings, TitaniumWhite.copy(alpha = fillBodyAlpha))
        drawPath(tail, TitaniumWhite.copy(alpha = fillBodyAlpha))
    }
    if (fillSparkAlpha > 0.01f) {
        drawPath(spark, VermilionRed.copy(alpha = fillSparkAlpha))
    }

    fun drawPartial(pm: PathMeasure, progress: Float, color: Color, width: Float) {
        if (progress <= 0.01f) return
        val dst = Path()
        pm.getSegment(0f, pm.length * progress, dst, true)
        drawPath(dst, color, style = Stroke(width = width, join = StrokeJoin.Miter))
    }

    val wireAlpha = (if (t > 0.48f) 0.25f else 0.95f) * fadeOut
    drawPartial(pmBlade, segProgress(t, 0.00f, 0.28f), TitaniumWhite.copy(alpha = wireAlpha), 1.1f)
    drawPartial(pmWings, segProgress(t, 0.08f, 0.36f), TitaniumWhite.copy(alpha = wireAlpha), 1.1f)
    drawPartial(pmTail, segProgress(t, 0.16f, 0.42f), TitaniumWhite.copy(alpha = wireAlpha), 1.1f)
    drawPartial(pmSpark, segProgress(t, 0.26f, 0.46f), VermilionRed.copy(alpha = fadeOut), 1.3f)
}

private fun DrawScope.drawHover(t: Float, blade: Path, wings: Path, tail: Path, spark: Path) {
    val wave = sin(t * 2f * PI).toFloat()
    // Head stabilization: blade stays almost completely locked
    withTransform({ translate(-0.3f * wave, 0.3f * wave) }) {
        drawPath(blade, TitaniumWhite)
    }
    // Wings gently feather in the wind
    withTransform({
        translate(0.75f * wave, -0.95f * wave)
        rotate(-2.1f * wave, Offset(41f, 62f))
    }) {
        drawPath(wings, TitaniumWhite)
    }
    // Tail trims subtly in counter-phase
    withTransform({
        translate(0.55f * wave, 0.75f * wave)
        rotate(2.2f * wave, Offset(54f, 70f))
    }) {
        drawPath(tail, TitaniumWhite)
    }
    // Vermilion spark floats cleanly
    withTransform({
        translate(1.6f * wave, -1.6f * wave)
        scale(1f + 0.08f * wave, 1f + 0.08f * wave, Offset(78f, 31f))
    }) {
        drawPath(spark, VermilionRed)
    }
}

/**
 * Flagship Full-Screen Pure OLED Minimalist Boot Overlay (1:1 faithful to `kestrel-anim-mobile-pure.svg`):
 * True #000000 OLED black, 85% confident negative space, razor-sharp geometric shutter cuts in 0.95s,
 * quiet stillness, then clean dissolve into the app.
 */
@Composable
fun KestrelPureOledSplashOverlay(
    onFinished: () -> Unit,
) {
    val progress = remember { Animatable(0f) }
    val overlayAlpha = remember { Animatable(1f) }
    val blade = remember { buildBladePath() }
    val wings = remember { buildWingsPath() }
    val tail = remember { buildTailPath() }
    val spark = remember { buildSparkPath() }

    LaunchedEffect(Unit) {
        progress.animateTo(1f, animationSpec = tween(durationMillis = 1050, easing = LinearEasing))
        delay(360L)
        overlayAlpha.animateTo(0f, animationSpec = tween(durationMillis = 280, easing = LinearEasing))
        onFinished()
    }

    val t = progress.value
    val pSpark = segProgress(t, 0.05f, 0.24f)
    val pWings = segProgress(t, 0.16f, 0.56f)
    val pBlade = segProgress(t, 0.24f, 0.64f)
    val pTail = segProgress(t, 0.32f, 0.72f)
    val pWord = segProgress(t, 0.46f, 0.88f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = overlayAlpha.value }
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(164.dp)) {
            val s = size.width / 108f
            withTransform({
                scale(s, s, Offset.Zero)
                translate(0f, -18f)
            }) {
                // Blade vertical mechanical shutter cut
                clipRect(
                    left = 24f,
                    top = 25f - (1f - pBlade) * 62f,
                    right = 40f,
                    bottom = 85f - (1f - pBlade) * 62f,
                ) {
                    withTransform({ translate(0f, -(1f - pBlade) * 9f) }) {
                        drawPath(blade, TitaniumWhite.copy(alpha = if (pBlade > 0.02f) 1f else 0f))
                    }
                }
                // Wings diagonal slice from spark
                clipRect(
                    left = 38f + (1f - pWings) * 38f,
                    top = 28f - (1f - pWings) * 25f,
                    right = 80f + (1f - pWings) * 38f,
                    bottom = 76f - (1f - pWings) * 25f,
                ) {
                    withTransform({ translate((1f - pWings) * 9f, -(1f - pWings) * 6f) }) {
                        drawPath(wings, TitaniumWhite.copy(alpha = if (pWings > 0.02f) 1f else 0f))
                    }
                }
                // Tail unfolding beneath wing crease
                clipRect(
                    left = 44f - (1f - pTail) * 24f,
                    top = 62f - (1f - pTail) * 18f,
                    right = 84f - (1f - pTail) * 24f,
                    bottom = 86f - (1f - pTail) * 18f,
                ) {
                    withTransform({ translate(-(1f - pTail) * 6f, -(1f - pTail) * 5f) }) {
                        drawPath(tail, TitaniumWhite.copy(alpha = if (pTail > 0.02f) 1f else 0f))
                    }
                }
                // Beat 1: Razor-sharp vermilion spark
                if (pSpark > 0.01f) {
                    withTransform({ scale(pSpark, pSpark, Offset(78.1f, 31.2f)) }) {
                        drawPath(spark, VermilionRed)
                    }
                }
            }
        }

        // Quiet baseline-revealed wordmark
        Text(
            text = "KESTREL",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 6.5.sp,
            color = Color(0xFFEAECEF),
            modifier = Modifier.graphicsLayer {
                translationY = 82.dp.toPx() + (1f - pWord) * 16.dp.toPx()
                alpha = pWord
            },
        )
    }
}

/**
 * Native Android View version of the Pure OLED Minimalist Boot Cinema for `DesktopActivity` cold-boot overlay.
 */
class KestrelPureOledBootView(context: Context) : View(context) {
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AColor.parseColor("#F4F6FA")
        style = Paint.Style.FILL
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AColor.parseColor("#FF4E2A")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AColor.parseColor("#EAECEF")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.42f
    }
    private val bladePath = APath().apply {
        moveTo(25.6f, 26.9f); lineTo(38.0f, 37.3f); lineTo(38.0f, 74.9f); lineTo(25.6f, 83.0f); close()
    }
    private val wingsPath = APath().apply {
        moveTo(40.9f, 51.7f); lineTo(72.5f, 31.2f); lineTo(70.3f, 40.8f); lineTo(49.2f, 57.4f)
        lineTo(75.7f, 42.3f); lineTo(70.6f, 53.8f); lineTo(40.9f, 73.1f); close()
    }
    private val tailPath = APath().apply {
        moveTo(59.2f, 64.5f); lineTo(82.1f, 83.0f); lineTo(71.5f, 83.0f); lineTo(57.4f, 72.7f)
        lineTo(66.6f, 83.0f); lineTo(57.5f, 83.0f); lineTo(45.9f, 73.1f); close()
    }
    private val sparkPath = APath().apply {
        moveTo(82.4f, 25.0f); lineTo(78.7f, 34.4f); lineTo(73.8f, 37.4f); lineTo(76.4f, 28.7f); close()
    }
    private var startMs = System.currentTimeMillis()

    init {
        setBackgroundColor(AColor.BLACK)
    }

    fun restartAnimation() {
        startMs = System.currentTimeMillis()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val t = (elapsed / 1050f).coerceIn(0f, 1f)

        val pSpark = segProgress(t, 0.05f, 0.24f)
        val pWings = segProgress(t, 0.16f, 0.56f)
        val pBlade = segProgress(t, 0.24f, 0.64f)
        val pTail = segProgress(t, 0.32f, 0.72f)
        val pWord = segProgress(t, 0.46f, 0.88f)

        val d = resources.displayMetrics.density
        val markPx = 128f * d
        val scale = markPx / 108f
        val cx = width * 0.5f
        val cy = height * 0.46f

        canvas.save()
        canvas.translate(cx - markPx * 0.5f, cy - markPx * 0.5f)
        canvas.scale(scale, scale)

        // Blade shutter cut
        if (pBlade > 0.01f) {
            canvas.save()
            canvas.clipRect(24f, 25f - (1f - pBlade) * 62f, 40f, 85f - (1f - pBlade) * 62f)
            canvas.translate(0f, -(1f - pBlade) * 9f)
            canvas.drawPath(bladePath, whitePaint)
            canvas.restore()
        }
        // Wings diagonal slice
        if (pWings > 0.01f) {
            canvas.save()
            canvas.clipRect(38f + (1f - pWings) * 38f, 28f - (1f - pWings) * 25f, 80f + (1f - pWings) * 38f, 76f - (1f - pWings) * 25f)
            canvas.translate((1f - pWings) * 9f, -(1f - pWings) * 6f)
            canvas.drawPath(wingsPath, whitePaint)
            canvas.restore()
        }
        // Tail unfold
        if (pTail > 0.01f) {
            canvas.save()
            canvas.clipRect(44f - (1f - pTail) * 24f, 62f - (1f - pTail) * 18f, 84f - (1f - pTail) * 24f, 86f - (1f - pTail) * 18f)
            canvas.translate(-(1f - pTail) * 6f, -(1f - pTail) * 5f)
            canvas.drawPath(tailPath, whitePaint)
            canvas.restore()
        }
        // Vermilion spark
        if (pSpark > 0.01f) {
            canvas.save()
            canvas.scale(pSpark, pSpark, 78.1f, 31.2f)
            canvas.drawPath(sparkPath, sparkPaint)
            canvas.restore()
        }
        canvas.restore()

        // Quiet wordmark
        if (pWord > 0.01f) {
            textPaint.textSize = 14f * d
            textPaint.alpha = (pWord * 255).toInt().coerceIn(0, 255)
            val baseY = cy + markPx * 0.68f
            canvas.save()
            canvas.clipRect(cx - 140f * d, baseY - 22f * d, cx + 140f * d, baseY + 10f * d)
            canvas.drawText("KESTREL", cx, baseY + (1f - pWord) * 16f * d, textPaint)
            canvas.restore()
        }

        if (t < 1f && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
