package dev.kestrel.linux.ui

import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kestrel.linux.R
import dev.kestrel.linux.bridge.CpuCoreMetric
import dev.kestrel.linux.bridge.ReadinessGrade
import dev.kestrel.linux.ui.theme.KestrelColors

/**
 * Kestrel Industrial Craft 2.0 — Signature Components:
 * - Zero fake waveforms, zero pretentious sci-fi slogans, zero cookie-cutter stacked cards.
 * - Mechanical detent spring physics (stiffness = 520, dampingRatio = 0.82) + linear-motor haptics.
 */

@Composable
fun KestrelLiveViewport(
    previewBitmap: Bitmap?,
    isRunning: Boolean,
    isFrozen: Boolean,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
        label = "viewport_scale",
    )
    val saturation by animateFloatAsState(
        targetValue = if (isFrozen) 0.12f else 1f,
        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        label = "freeze_sat",
    )
    val frostAlpha by animateFloatAsState(
        targetValue = if (isFrozen) 0.22f else 0f,
        animationSpec = tween(durationMillis = 260),
        label = "freeze_frost",
    )

    val isPortraitPreview = previewBitmap != null && previewBitmap.height > previewBitmap.width
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (isPortraitPreview) Modifier.height(336.dp) else Modifier.aspectRatio(16f / 9f),
            )
            .scale(scale)
            .clip(shape)
            .background(Color(0xFF090B0F))
            .border(
                width = 0.75.dp,
                brush = Brush.verticalGradient(
                    listOf(Color(0x38FFFFFF), Color(0x14FFFFFF), Color(0x0AFFFFFF)),
                ),
                shape = shape,
            )
            .clickable(interactionSource = interactionSource, indication = null) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            },
    ) {
        // Subtle handcrafted Swiss-architectural vector backdrop (visible when idle or framing portrait preview)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val lineColor = Color(0x0BFFFFFF)
            val accentColor = Color(0x28FF4E2A)
            // Precision architectural diagonal wing-lines & framing ticks
            drawLine(lineColor, Offset(w * 0.14f, 0f), Offset(w * 0.14f, h), strokeWidth = 1f)
            drawLine(lineColor, Offset(w * 0.86f, 0f), Offset(w * 0.86f, h), strokeWidth = 1f)
            drawLine(lineColor, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), strokeWidth = 1f)
            drawLine(accentColor, Offset(w * 0.62f, h), Offset(w, h * 0.18f), strokeWidth = 1.2f)
            drawCircle(
                color = lineColor,
                radius = minOf(w, h) * 0.42f,
                center = Offset(w * 0.5f, h * 0.5f),
                style = Stroke(width = 1f),
            )
        }

        if (previewBitmap != null) {
            val cm = remember(saturation) { ColorMatrix().apply { setToSaturation(saturation) } }
            if (isPortraitPreview) {
                // Centered vertical phone-frame showcase for portrait Plasma 6 (zero cropping, zero distortion!)
                val aspect = (previewBitmap.width.toFloat() / previewBitmap.height.toFloat()).coerceIn(0.4f, 0.75f)
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(vertical = 14.dp)
                        .fillMaxHeight()
                        .aspectRatio(aspect)
                        .clip(RoundedCornerShape(14.dp))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp)),
                ) {
                    Image(
                        bitmap = previewBitmap.asImageBitmap(),
                        contentDescription = "Plasma 6 竖屏实时预览",
                        contentScale = ContentScale.Fit,
                        colorFilter = ColorFilter.colorMatrix(cm),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            } else {
                Image(
                    bitmap = previewBitmap.asImageBitmap(),
                    contentDescription = "Plasma 6 桌面实时预览",
                    contentScale = ContentScale.Crop,
                    colorFilter = ColorFilter.colorMatrix(cm),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            // Quiet matte obsidian deck when desktop is idle
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_kestrel_mark),
                    contentDescription = "Kestrel",
                    tint = Color.Unspecified,
                    modifier = Modifier.size(38.dp),
                )
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = KestrelColors.Steel,
                )
            }
        }

        // Cool frost phase overlay during Smart Freeze
        if (frostAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF60A5FA).copy(alpha = frostAlpha)),
            )
        }

        // Subtle bottom-right live state pill (only real state, zero marketing fluff)
        val dotColor = when {
            isFrozen -> Color(0xFF60A5FA)
            isRunning -> KestrelColors.Mint
            else -> KestrelColors.Muted
        }
        val stateLabel = when {
            isFrozen -> "已冻结"
            isRunning -> "点击进入桌面"
            else -> "点击启动桌面"
        }
        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(12.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xCC090B0E))
                .border(0.5.dp, Color(0x28FFFFFF), RoundedCornerShape(999.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = stateLabel,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = KestrelColors.Titanium,
            )
        }
    }
}

/**
 * Tabular-numerals mechanical counter text (`tnum`) with 180ms vertical micro-roll.
 */
@Composable
fun NumericTickerText(
    text: String,
    color: Color = KestrelColors.Titanium,
    fontSize: TextUnit = 15.sp,
    fontWeight: FontWeight = FontWeight.SemiBold,
    modifier: Modifier = Modifier,
) {
    AnimatedContent(
        targetState = text,
        transitionSpec = {
            (slideInVertically(tween(180)) { it / 3 } + fadeIn(tween(160))) togetherWith
                (slideOutVertically(tween(150)) { -it / 3 } + fadeOut(tween(120)))
        },
        label = "numeric_ticker",
        modifier = modifier,
    ) { value ->
        Text(
            text = value,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontFeatureSettings = "tnum",
                fontSize = fontSize,
                fontWeight = fontWeight,
                color = color,
            ),
        )
    }
}

/**
 * Machined 3-Detent Performance Switch (静音 / 均衡 / 性能):
 * Supports direct horizontal drag or tap, with inverted-contrast active pill and crisp haptic detents.
 */
@Composable
fun MechanicalDetentSwitch(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val count = options.size.coerceAtLeast(1)
    var dragAccum by remember { mutableFloatStateOf(0f) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0C0E12))
            .border(0.75.dp, Color(0xFF1F242E), RoundedCornerShape(12.dp))
            .padding(3.dp)
            .pointerInput(selectedIndex, count) {
                detectHorizontalDragGestures(
                    onDragStart = { dragAccum = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        dragAccum += dragAmount
                        val threshold = size.width.toFloat() / (count * 1.4f)
                        if (dragAccum > threshold && selectedIndex < count - 1) {
                            dragAccum = 0f
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(selectedIndex + 1)
                        } else if (dragAccum < -threshold && selectedIndex > 0) {
                            dragAccum = 0f
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(selectedIndex - 1)
                        }
                    },
                )
            },
    ) {
        val segWidth = maxWidth / count
        val pillOffset by animateDpAsState(
            targetValue = segWidth * selectedIndex,
            animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
            label = "detent_offset",
        )

        // High-contrast inverted machined slider pill
        Box(
            modifier = Modifier
                .offset(x = pillOffset)
                .width(segWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(9.dp))
                .background(Color(0xFFECEFF4))
                .border(0.5.dp, Color.White, RoundedCornerShape(9.dp)),
        )

        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { idx, label ->
                val active = idx == selectedIndex
                val txtColor by animateColorAsState(
                    targetValue = if (active) Color(0xFF07080A) else KestrelColors.Steel,
                    animationSpec = tween(140),
                    label = "detent_txt",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (idx != selectedIndex) {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                onSelect(idx)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        fontSize = 12.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = txtColor,
                    )
                }
            }
        }
    }
}

/**
 * Linear-style hairline-separated functional list row (zero bloated card nesting).
 */
@Composable
fun PrecisionListRow(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    badgeColor: Color = KestrelColors.Steel,
    @DrawableRes iconRes: Int? = null,
    showDivider: Boolean = true,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
                .padding(vertical = 13.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (iconRes != null) {
                Box(
                    modifier = Modifier
                        .padding(end = 12.dp)
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF11141B))
                        .border(0.5.dp, Color(0xFF1F2532), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = KestrelColors.Titanium,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = title,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = KestrelColors.Titanium,
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        fontSize = 11.5.sp,
                        color = KestrelColors.Muted,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!badge.isNullOrBlank()) {
                    Text(
                        text = badge,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = badgeColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeColor.copy(alpha = 0.12f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Text(
                    text = "›",
                    fontSize = 17.sp,
                    color = KestrelColors.Muted,
                )
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(Color(0xFF1A1E26)),
            )
        }
    }
}

/**
 * Compact Obsidian Morphing Dock: active tab expands smoothly to show its short Chinese label;
 * inactive tabs remain clean 20dp linear SVG icons.
 */
data class DockDestination(
    val label: String,
    @param:DrawableRes val iconRes: Int,
)

@Composable
fun MorphingGlassDock(
    items: List<DockDestination>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    Row(
        modifier = modifier
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xEE0B0D11))
            .border(
                width = 0.75.dp,
                brush = Brush.verticalGradient(listOf(Color(0x32FFFFFF), Color(0x10FFFFFF))),
                shape = RoundedCornerShape(999.dp),
            )
            .padding(horizontal = 6.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { idx, item ->
            val selected = idx == selectedIndex
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed) 0.90f else 1f,
                animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
                label = "dock_scale",
            )
            val bg by animateColorAsState(
                targetValue = if (selected) Color(0xFFECEFF4) else Color.Transparent,
                animationSpec = tween(160),
                label = "dock_bg",
            )
            val tint by animateColorAsState(
                targetValue = if (selected) Color(0xFF07080A) else KestrelColors.Steel,
                animationSpec = tween(160),
                label = "dock_tint",
            )
            Row(
                modifier = Modifier
                    .scale(scale)
                    .clip(RoundedCornerShape(999.dp))
                    .background(bg)
                    .clickable(interactionSource = interactionSource, indication = null) {
                        if (!selected) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSelect(idx)
                        }
                    }
                    .padding(horizontal = if (selected) 16.dp else 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painter = painterResource(item.iconRes),
                    contentDescription = item.label,
                    tint = tint,
                    modifier = Modifier.size(18.dp),
                )
                AnimatedVisibility(
                    visible = selected,
                    enter = expandHorizontally(spring(dampingRatio = 0.82f, stiffness = 520f)) + fadeIn(tween(140)),
                    exit = shrinkHorizontally(tween(120)) + fadeOut(tween(100)),
                ) {
                    Text(
                        text = item.label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = tint,
                    )
                }
            }
        }
    }
}

/**
 * Deterministic visual connection matrix / QR-style code for LAN SSH & Web endpoints.
 */
@Composable
fun LanEndpointMatrixCanvas(
    payload: String,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .size(148.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .padding(10.dp),
    ) {
        val cells = 21
        val cellSize = size.width / cells
        val bytes = payload.toByteArray(Charsets.UTF_8)

        fun drawFinder(cx: Int, cy: Int) {
            for (dy in 0..6) {
                for (dx in 0..6) {
                    val border = dx == 0 || dx == 6 || dy == 0 || dy == 6
                    val inner = dx in 2..4 && dy in 2..4
                    if (border || inner) {
                        drawRect(
                            color = Color(0xFF07080A),
                            topLeft = Offset((cx + dx) * cellSize, (cy + dy) * cellSize),
                            size = Size(cellSize + 0.5f, cellSize + 0.5f),
                        )
                    }
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(cells - 7, 0)
        drawFinder(0, cells - 7)

        var seed = 2166136261u
        for (b in bytes) {
            seed = (seed xor b.toUInt()) * 16777619u
        }
        for (y in 0 until cells) {
            for (x in 0 until cells) {
                val inFinder = (x < 8 && y < 8) || (x >= cells - 8 && y < 8) || (x < 8 && y >= cells - 8)
                if (inFinder) continue
                seed = seed * 1664525u + 1013904223u + (x.toUInt() * 31u) + (y.toUInt() * 17u)
                if ((seed shr 24) and 1u == 1u) {
                    drawRect(
                        color = Color(0xFF07080A),
                        topLeft = Offset(x * cellSize, y * cellSize),
                        size = Size(cellSize + 0.5f, cellSize + 0.5f),
                    )
                }
            }
        }
    }
}

@Composable
fun InstrumentPlate(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 16.dp,
    accentGlow: Color? = null,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF0C0E12))
            .border(
                width = 0.75.dp,
                color = accentGlow?.copy(alpha = 0.30f) ?: Color(0xFF1D222B),
                shape = shape,
            )
            .padding(padding),
        content = content,
    )
}

@Composable
fun LiveStatusBadge(
    label: String,
    color: Color,
    pulsing: Boolean = false,
) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by transition.animateFloat(
        initialValue = if (pulsing) 0.35f else 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulse_alpha",
    )
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.12f))
            .border(0.5.dp, color.copy(alpha = 0.32f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = pulseAlpha)),
        )
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
    }
}

@Composable
fun TactileActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes iconRes: Int? = null,
    primary: Boolean = false,
    danger: Boolean = false,
) {
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.965f else 1f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
        label = "btn_scale",
    )

    val shape = RoundedCornerShape(12.dp)
    val bgColor = when {
        primary -> Color(0xFFECEFF4)
        danger -> Color(0x1EFF4D4F)
        else -> Color(0xFF12151C)
    }
    val borderColor = when {
        primary -> Color.White
        danger -> Color(0x4DFF4D4F)
        else -> Color(0xFF232834)
    }
    val contentColor = when {
        primary -> Color(0xFF07080A)
        danger -> Color(0xFFFF6B6D)
        else -> KestrelColors.Titanium
    }

    Row(
        modifier = modifier
            .scale(scale)
            .clip(shape)
            .background(bgColor)
            .border(0.75.dp, borderColor, shape)
            .clickable(interactionSource = interactionSource, indication = null) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(7.dp))
        }
        Text(
            text = label,
            fontSize = 13.5.sp,
            fontWeight = if (primary) FontWeight.Bold else FontWeight.Medium,
            color = contentColor,
        )
    }
}

@Composable
fun SiliconCoreEqualizer(
    cores: List<CpuCoreMetric>,
    modifier: Modifier = Modifier,
) {
    if (cores.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("各核心实时频率", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = KestrelColors.Steel)
            Text(
                "${cores.size} 核心",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = KestrelColors.Muted,
            )
        }
        Canvas(modifier = Modifier.fillMaxWidth().height(84.dp)) {
            val n = cores.size
            val gap = 7.dp.toPx()
            val barW = ((size.width - gap * (n - 1)) / n).coerceAtLeast(8f)
            val maxBarH = size.height - 4.dp.toPx()

            cores.forEachIndexed { idx, core ->
                val x = idx * (barW + gap)
                val ratio = if (core.maxKhz > 0) (core.currentKhz.toFloat() / core.maxKhz.toFloat()).coerceIn(0.08f, 1f) else 0.2f
                val fillH = maxBarH * ratio
                val barColor = when (core.cluster) {
                    "prime" -> KestrelColors.Vermilion
                    "big" -> Color(0xFFECEFF4)
                    else -> KestrelColors.Mint
                }
                drawRoundRect(
                    color = Color(0xFF141820),
                    topLeft = Offset(x, 0f),
                    size = Size(barW, maxBarH),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                )
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(x, maxBarH - fillH),
                    size = Size(barW, fillH),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            cores.forEach { core ->
                Text(
                    text = "C${core.coreId}",
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (core.cluster == "prime") KestrelColors.Vermilion else KestrelColors.Muted,
                )
            }
        }
    }
}

@Composable
fun DoctorGradeArc(
    grade: ReadinessGrade,
    modifier: Modifier = Modifier,
) {
    val (sweep, color, label) = when (grade) {
        ReadinessGrade.S -> Triple(270f, KestrelColors.Mint, "S")
        ReadinessGrade.A -> Triple(225f, Color(0xFFECEFF4), "A")
        ReadinessGrade.B -> Triple(175f, KestrelColors.Amber, "B")
        ReadinessGrade.Blocked -> Triple(80f, Color(0xFFFF4D4F), "!")
    }
    val animatedSweep by animateFloatAsState(
        targetValue = sweep,
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "doctor_arc",
    )

    Box(modifier = modifier.size(72.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize().padding(4.dp)) {
            val stroke = 5.dp.toPx()
            drawArc(
                color = Color(0xFF1A1E26),
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            drawArc(
                color = color,
                startAngle = 135f,
                sweepAngle = animatedSweep,
                useCenter = false,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
        Text(
            text = label,
            fontSize = 24.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            color = color,
        )
    }
}
