package dev.kestrel.linux.ui.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import dev.kestrel.linux.KestrelApp
import kotlin.math.floor
import kotlin.math.max

/**
 * True direct-input, hardware-accelerated 24-bit TrueColor terminal View.
 * Renders directly from Rust `kestrel-term-core` packed `IntArray` frames with zero JSON parsing,
 * supports full-screen TUI editors (`nano`, `vim`, `neovim`, `htop`, `tmux`), dynamic `TIOCSWINSZ`
 * sizing when the soft keyboard opens/closes, and sticky CTRL/ALT modifiers.
 */
class KestrelTerminalView(context: Context) : View(context) {

    var onSendBytes: ((ByteArray) -> Unit)? = null
    var onGridResized: ((cols: Int, rows: Int) -> Unit)? = null
    var onModifiersConsumed: (() -> Unit)? = null
    var onScrollLines: ((deltaLines: Int) -> Unit)? = null
    var onFontSizeChanged: ((Float) -> Unit)? = null

    var stickyCtrl: Boolean = false
    var stickyAlt: Boolean = false
    private var touchStartY: Float = 0f
    private var lastScrollY: Float = 0f
    private var scrolledThisGesture: Boolean = false
    private var isPinchingFont: Boolean = false
    private var hadMultiTouch: Boolean = false

    private var frameData: IntArray? = null
    private var fontSizeSp: Float = runCatching { KestrelApp.instance.prefs.terminalFontSizeSp }.getOrDefault(12.5f)

    private val fontScaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isPinchingFont = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val next = (fontSizeSp * detector.scaleFactor).coerceIn(8.5f, 24f)
                if (kotlin.math.abs(next - fontSizeSp) >= 0.15f) {
                    applyFontSize(next)
                    runCatching { KestrelApp.instance.prefs.terminalFontSizeSp = fontSizeSp }
                    onFontSizeChanged?.invoke(fontSizeSp)
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinchingFont = false
            }
        },
    )

    companion object {
        private val urlRegex = Regex("""https?://[^\s"'<>\]\)]+""")

        fun extractVisibleScreenText(data: IntArray?): String {
            if (data == null || data.size < 6) return ""
            val cols = data[0]
            val rows = data[1]
            if (cols <= 0 || rows <= 0 || data.size < 6 + cols * rows * 4) return ""
            val sb = StringBuilder()
            var idx = 6
            for (r in 0 until rows) {
                val line = StringBuilder(cols)
                for (c in 0 until cols) {
                    val cp = data[idx]
                    val flags = data[idx + 3]
                    idx += 4
                    // Skip WIDE_CONT continuation cells so CJK text copies cleanly without extra spaces
                    if ((flags and 0x0080) != 0 || cp == 0) continue
                    if (cp in 32..0x10FFFF) {
                        line.append(Character.toChars(cp))
                    } else {
                        line.append(' ')
                    }
                }
                val trimmed = line.toString().trimEnd()
                if (trimmed.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(trimmed)
                }
            }
            return sb.toString()
        }

        fun extractVisibleUrls(data: IntArray?): List<String> {
            val text = extractVisibleScreenText(data)
            if (text.isEmpty()) return emptyList()
            return urlRegex.findAll(text).map { it.value.trimEnd('.', ',', ';', ':') }.distinct().toList()
        }
    }
    private var cursorBlinkOn: Boolean = true
    private var lastCols: Int = 0
    private var lastRows: Int = 0
    private val composingBuffer = StringBuilder()
    private var isStrictMonospace: Boolean = true

    /**
     * Resolve a genuine fixed-width monospace typeface.
     * Some OEM ROMs (HyperOS / OriginOS / HarmonyOS with custom system fonts) override
     * `Typeface.MONOSPACE` with a proportional font, causing severe letter-spacing gaps.
     */
    private val baseMonoTypeface: Typeface = run {
        val candidates = listOf(
            "/system/fonts/DroidSansMono.ttf",
            "/system/fonts/RobotoMono-Regular.ttf",
            "/system/fonts/CutiveMono.ttf",
        )
        var picked: Typeface? = null
        val probe = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 32f }
        for (path in candidates) {
            val f = java.io.File(path)
            if (f.exists() && f.canRead()) {
                val tf = runCatching { Typeface.createFromFile(f) }.getOrNull() ?: continue
                probe.typeface = tf
                if (kotlin.math.abs(probe.measureText("M") - probe.measureText("i")) < 0.5f) {
                    picked = tf
                    break
                }
            }
        }
        picked ?: Typeface.MONOSPACE
    }

    private val bgPaint = Paint().apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = baseMonoTypeface
        textAlign = Paint.Align.LEFT
    }
    private val composingBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEE1C212B.toInt()
    }
    private val composingBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        color = 0xFFFF5A36.toInt()
    }
    private val boldTypeface = Typeface.create(baseMonoTypeface, Typeface.BOLD)
    private val italicTypeface = Typeface.create(baseMonoTypeface, Typeface.ITALIC)
    private val boldItalicTypeface = Typeface.create(baseMonoTypeface, Typeface.BOLD_ITALIC)

    private var cellWidth: Float = 18f
    private var cellHeight: Float = 36f
    private var baselineOffset: Float = 26f

    private val padX: Float = 10f * resources.displayMetrics.density
    private val padY: Float = 8f * resources.displayMetrics.density

    private val defaultBgArgb: Int = 0xFF07080A.toInt()
    private val cursorArgb: Int = 0xFFFF5A36.toInt() // Kestrel Signal Vermilion

    private val blinkRunnable = object : Runnable {
        override fun run() {
            cursorBlinkOn = !cursorBlinkOn
            invalidate()
            postDelayed(this, 560L)
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        applyFontSize(fontSizeSp)
        setOnClickListener { showKeyboard() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(blinkRunnable)
        postDelayed(blinkRunnable, 560L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blinkRunnable)
        super.onDetachedFromWindow()
    }

    fun applyFontSize(dp: Float) {
        fontSizeSp = dp.coerceIn(8.5f, 22f)
        // Use COMPLEX_UNIT_DIP (not SP) so Android system font-scale settings never blow up
        // terminal column density across different devices. Users can pinch-to-zoom anytime.
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, fontSizeSp, resources.displayMetrics)
        textPaint.typeface = baseMonoTypeface
        textPaint.textSize = px
        textPaint.textScaleX = 1f
        val fm = textPaint.fontMetrics
        val wM = textPaint.measureText("M")
        val wI = textPaint.measureText("i")
        val w0 = textPaint.measureText("0")
        isStrictMonospace = kotlin.math.abs(wM - wI) < 0.6f
        cellWidth = max(6f, if (isStrictMonospace) w0 else (w0 * 0.65f + wM * 0.35f))
        cellHeight = max(12f, (fm.descent - fm.ascent) * 1.18f)
        baselineOffset = -fm.ascent + (cellHeight - (fm.descent - fm.ascent)) * 0.5f
        recomputeGridSize()
        invalidate()
    }

    fun updateFrame(packed: IntArray?) {
        frameData = packed
        cursorBlinkOn = true
        postInvalidateOnAnimation()
    }

    fun showKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeGridSize()
    }

    private fun recomputeGridSize() {
        if (width <= 0 || height <= 0) return
        val usableW = max(1f, width - padX * 2f)
        val usableH = max(1f, height - padY * 2f)
        val cols = max(24, floor(usableW / cellWidth).toInt())
        val rows = max(8, floor(usableH / cellHeight).toInt())
        if (cols != lastCols || rows != lastRows) {
            lastCols = cols
            lastRows = rows
            onGridResized?.invoke(cols, rows)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        fontScaleDetector.onTouchEvent(event)
        if (event.pointerCount >= 2 || isPinchingFont) {
            hadMultiTouch = true
            scrolledThisGesture = true
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hadMultiTouch = false
                touchStartY = event.y
                lastScrollY = event.y
                scrolledThisGesture = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (hadMultiTouch) return true
                val dy = event.y - lastScrollY
                if (kotlin.math.abs(dy) >= cellHeight * 0.85f) {
                    val lines = (dy / cellHeight).toInt()
                    if (lines != 0) {
                        scrolledThisGesture = true
                        lastScrollY = event.y
                        onScrollLines?.invoke(lines)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!scrolledThisGesture && !hadMultiTouch && event.actionMasked == MotionEvent.ACTION_UP) {
                    performClick()
                }
                hadMultiTouch = false
            }
        }
        return true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Never use TYPE_TEXT_VARIATION_VISIBLE_PASSWORD (triggers OriginOS/MIUI secure password keyboard!)
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
                if (composingBuffer.isNotEmpty()) {
                    val take = n.coerceAtMost(composingBuffer.length)
                    return composingBuffer.substring(composingBuffer.length - take)
                }
                // Provide virtual non-empty text so Chinese/OEM IMEs always send deleteSurroundingText on Backspace
                return if (n > 0) " " else ""
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                composingBuffer.clear()
                if (!text.isNullOrEmpty()) {
                    composingBuffer.append(text)
                }
                invalidate()
                return true
            }

            override fun finishComposingText(): Boolean {
                // Sogou/Baidu 9-key IMEs frequently call finishComposingText() right before commitText()
                // or when hiding the keyboard; clear the visual composing pill without leaking raw Pinyin.
                if (composingBuffer.isNotEmpty()) {
                    composingBuffer.clear()
                    invalidate()
                }
                return true
            }

            override fun replaceText(
                start: Int,
                end: Int,
                text: CharSequence,
                newCursorPosition: Int,
                textAttribute: android.view.inputmethod.TextAttribute?,
            ): Boolean {
                if (composingBuffer.isNotEmpty()) {
                    composingBuffer.clear()
                    invalidate()
                }
                if (text.isNotEmpty()) {
                    dispatchCommittedText(text.toString())
                }
                return true
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (composingBuffer.isNotEmpty()) {
                    composingBuffer.clear()
                    invalidate()
                }
                if (!text.isNullOrEmpty()) {
                    dispatchCommittedText(text.toString())
                }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (composingBuffer.isNotEmpty()) {
                    val del = beforeLength.coerceAtMost(composingBuffer.length)
                    if (del > 0) {
                        composingBuffer.delete(composingBuffer.length - del, composingBuffer.length)
                        invalidate()
                    }
                    return true
                }
                repeat(beforeLength.coerceIn(1, 8)) {
                    onSendBytes?.invoke(byteArrayOf(0x7F))
                }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (composingBuffer.isNotEmpty()) {
                    var remaining = beforeLength
                    while (remaining > 0 && composingBuffer.isNotEmpty()) {
                        val lastIdx = composingBuffer.length - 1
                        if (lastIdx > 0 && Character.isLowSurrogate(composingBuffer[lastIdx]) &&
                            Character.isHighSurrogate(composingBuffer[lastIdx - 1])
                        ) {
                            composingBuffer.delete(lastIdx - 1, composingBuffer.length)
                        } else {
                            composingBuffer.deleteCharAt(lastIdx)
                        }
                        remaining--
                    }
                    invalidate()
                    return true
                }
                repeat(beforeLength.coerceIn(1, 8)) {
                    onSendBytes?.invoke(byteArrayOf(0x7F))
                }
                return true
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                if (composingBuffer.isNotEmpty()) {
                    val committed = composingBuffer.toString()
                    composingBuffer.clear()
                    dispatchCommittedText(committed)
                    invalidate()
                }
                onSendBytes?.invoke(byteArrayOf('\r'.code.toByte()))
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.keyCode == KeyEvent.KEYCODE_DEL && composingBuffer.isNotEmpty()) {
                        composingBuffer.deleteCharAt(composingBuffer.length - 1)
                        invalidate()
                        return true
                    }
                    if ((event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                        composingBuffer.isNotEmpty()
                    ) {
                        val committed = composingBuffer.toString()
                        composingBuffer.clear()
                        dispatchCommittedText(committed)
                        invalidate()
                    }
                    if (handleKeyDown(event)) return true
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleKeyDown(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun dispatchCommittedText(rawText: String) {
        // Raw-mode TUI apps (Codex CLI, vim, nano, htop, tmux) expect CR (0x0D) for Enter,
        // whereas many Android soft keyboards commit LF ("\n", 0x0A) via commitText().
        val text = rawText.replace("\r\n", "\r").replace('\n', '\r')
        if (!stickyCtrl && !stickyAlt) {
            // Fast & UTF-16 surrogate-safe path (Chinese, Emoji, supplementary Unicode)
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.isNotEmpty()) {
                onSendBytes?.invoke(bytes)
            }
            return
        }
        val out = ArrayList<Byte>(text.length * 2)
        var consumedMod = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val str = text.substring(i, i + charCount)
            i += charCount
            if (stickyCtrl && charCount == 1) {
                val ctrlByte = toControlByte(str[0])
                if (ctrlByte != null) {
                    if (stickyAlt) out.add(0x1B)
                    out.add(ctrlByte)
                    consumedMod = true
                    continue
                }
            }
            if (stickyAlt) {
                out.add(0x1B)
                consumedMod = true
            }
            for (b in str.toByteArray(Charsets.UTF_8)) {
                out.add(b)
            }
        }
        if (out.isNotEmpty()) {
            onSendBytes?.invoke(out.toByteArray())
        }
        if (consumedMod) {
            stickyCtrl = false
            stickyAlt = false
            onModifiersConsumed?.invoke()
        }
    }

    private fun toControlByte(ch: Char): Byte? {
        return when (ch) {
            in 'a'..'z' -> (ch.code - 'a'.code + 1).toByte()
            in 'A'..'Z' -> (ch.code - 'A'.code + 1).toByte()
            '@' -> 0x00
            '[' -> 0x1B
            '\\' -> 0x1C
            ']' -> 0x1D
            '^' -> 0x1E
            '_' -> 0x1F
            ' ' -> 0x00
            else -> null
        }
    }

    private fun handleKeyDown(event: KeyEvent): Boolean {
        val bytes: ByteArray? = when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> byteArrayOf('\r'.code.toByte())
            KeyEvent.KEYCODE_DEL -> byteArrayOf(0x7F)
            KeyEvent.KEYCODE_FORWARD_DEL -> "\u001B[3~".toByteArray()
            KeyEvent.KEYCODE_ESCAPE -> byteArrayOf(0x1B)
            KeyEvent.KEYCODE_TAB -> byteArrayOf('\t'.code.toByte())
            KeyEvent.KEYCODE_DPAD_UP -> "\u001B[A".toByteArray()
            KeyEvent.KEYCODE_DPAD_DOWN -> "\u001B[B".toByteArray()
            KeyEvent.KEYCODE_DPAD_RIGHT -> "\u001B[C".toByteArray()
            KeyEvent.KEYCODE_DPAD_LEFT -> "\u001B[D".toByteArray()
            KeyEvent.KEYCODE_MOVE_HOME -> "\u001B[H".toByteArray()
            KeyEvent.KEYCODE_MOVE_END -> "\u001B[F".toByteArray()
            KeyEvent.KEYCODE_PAGE_UP -> "\u001B[5~".toByteArray()
            KeyEvent.KEYCODE_PAGE_DOWN -> "\u001B[6~".toByteArray()
            else -> {
                val uni = event.unicodeChar
                if (uni > 0) {
                    val ch = uni.toChar()
                    if (event.isCtrlPressed || stickyCtrl) {
                        val ctrl = toControlByte(ch)
                        if (ctrl != null) {
                            if (stickyCtrl || stickyAlt) {
                                stickyCtrl = false
                                stickyAlt = false
                                onModifiersConsumed?.invoke()
                            }
                            byteArrayOf(ctrl)
                        } else null
                    } else if (event.isAltPressed || stickyAlt) {
                        if (stickyAlt) {
                            stickyAlt = false
                            onModifiersConsumed?.invoke()
                        }
                        byteArrayOf(0x1B) + ch.toString().toByteArray(Charsets.UTF_8)
                    } else {
                        ch.toString().toByteArray(Charsets.UTF_8)
                    }
                } else null
            }
        }
        if (bytes != null) {
            onSendBytes?.invoke(bytes)
            return true
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        bgPaint.color = defaultBgArgb
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        val data = frameData ?: return
        if (data.size < 6) return

        val cols = data[0]
        val rows = data[1]
        val cursorCol = data[2]
        val cursorRow = data[3]
        val cursorVisible = data[4] != 0
        if (data.size < 6 + cols * rows * 4) return

        var idx = 6
        val chBuf = CharArray(2)
        for (r in 0 until rows) {
            val top = padY + r * cellHeight
            val bottom = top + cellHeight
            val baseline = top + baselineOffset
            for (c in 0 until cols) {
                val cp = data[idx]
                val fg = data[idx + 1]
                val bg = data[idx + 2]
                val flags = data[idx + 3]
                idx += 4

                val isWideCont = (flags and 0x0080) != 0
                if (isWideCont) continue
                val isWide = (flags and 0x0040) != 0
                val spanW = if (isWide && c + 1 < cols) cellWidth * 2f else cellWidth

                val left = padX + c * cellWidth
                val right = left + spanW

                if (bg != defaultBgArgb) {
                    bgPaint.color = bg
                    canvas.drawRect(left, top, right + 0.5f, bottom + 0.5f, bgPaint)
                }

                val isCursorHere = cursorVisible && cursorBlinkOn && r == cursorRow && c == cursorCol
                if (isCursorHere) {
                    bgPaint.color = cursorArgb
                    canvas.drawRect(left, top, right, bottom, bgPaint)
                }

                if (cp != 32 && cp != 0) {
                    val bold = (flags and 0x0001) != 0
                    val italic = (flags and 0x0002) != 0
                    val underline = (flags and 0x0004) != 0
                    textPaint.typeface = when {
                        bold && italic -> boldItalicTypeface
                        bold -> boldTypeface
                        italic -> italicTypeface
                        else -> baseMonoTypeface
                    }
                    textPaint.color = if (isCursorHere) 0xFF0A0605.toInt() else fg
                    val count = Character.toChars(cp, chBuf, 0)
                    val glyphW = textPaint.measureText(chBuf, 0, count)
                    if (glyphW > spanW * 1.02f) {
                        textPaint.textScaleX = (spanW / glyphW).coerceIn(0.62f, 1f)
                        canvas.drawText(chBuf, 0, count, left, baseline, textPaint)
                        textPaint.textScaleX = 1f
                    } else {
                        val drawX = if (!isStrictMonospace && !isWide && glyphW < spanW * 0.85f) {
                            left + (spanW - glyphW) * 0.5f
                        } else {
                            left
                        }
                        canvas.drawText(chBuf, 0, count, drawX, baseline, textPaint)
                    }
                    if (underline) {
                        bgPaint.color = fg
                        canvas.drawRect(left, bottom - 2.5f, right, bottom - 1f, bgPaint)
                    }
                }
            }
        }

        // Floating Pinyin / IME composing preview pill right at the terminal cursor
        if (composingBuffer.isNotEmpty()) {
            val preview = composingBuffer.toString()
            textPaint.typeface = baseMonoTypeface
            textPaint.textScaleX = 1f
            textPaint.color = 0xFFF8FAFC.toInt()
            val textW = textPaint.measureText(preview)
            val pillPadX = 6f * resources.displayMetrics.density
            val pillW = textW + pillPadX * 2f
            val pillH = cellHeight + 4f * resources.displayMetrics.density
            val rawX = padX + cursorCol.coerceIn(0, (cols - 1).coerceAtLeast(0)) * cellWidth
            val pillLeft = rawX.coerceIn(padX, (width - pillW - padX).coerceAtLeast(padX))
            val pillTop = (padY + cursorRow.coerceIn(0, (rows - 1).coerceAtLeast(0)) * cellHeight - 2f * resources.displayMetrics.density)
                .coerceIn(padY, (height - pillH - padY).coerceAtLeast(padY))
            val radius = 5f * resources.displayMetrics.density
            canvas.drawRoundRect(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH, radius, radius, composingBgPaint)
            canvas.drawRoundRect(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH, radius, radius, composingBorderPaint)
            canvas.drawText(preview, pillLeft + pillPadX, pillTop + baselineOffset + 2f * resources.displayMetrics.density, textPaint)
        }
    }
}
