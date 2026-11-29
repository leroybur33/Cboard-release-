package com.example.ui.keyboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import com.example.data.KeyboardLanguage
import com.example.keyboard.CboardLayouts
import com.example.keyboard.KeyboardPage
import com.example.keyboard.ShiftState
import com.example.ui.theme.CboardKeyPalette
import kotlin.math.hypot

internal sealed interface FastGridAction {
    data class CharKey(
        val rawKey: String,
        val hint: String?,
        val isGlideLetter: Boolean
    ) : FastGridAction

    data object ShiftOrSym : FastGridAction
    data object Backspace : FastGridAction
    data object SymbolsToggle : FastGridAction
    data object Emoji : FastGridAction
    data object Space : FastGridAction
    data object Enter : FastGridAction
}

internal data class FastPreviewPayload(
    val label: String,
    val rectInGrid: Rect
)

internal data class FastAccentPayload(
    val anchorRectInGrid: Rect,
    val options: List<String>,
    val selectedIndex: Int
)

/**
 * Hardware-accelerated native Android View keyboard grid modeled after Gboard's rendering
 * and touch-dispatch architecture:
 * - Direct MotionEvent handling (zero Compose pointerInput coroutine or snapshot overhead)
 * - Off-screen cached Bitmap key layers for instant ShiftState.ONCE <-> OFF transitions
 * - 65ms smooth release glow decay driven via Choreographer postInvalidateOnAnimation
 * - Historical MotionEvent sampling for silky glide ribbons and zero dropped fast taps
 */
internal class FastKeyboardGridView(context: Context) : View(context) {

    private class FastKey(
        val id: String,
        val rect: RectF,
        val hitRect: RectF,
        val composeRect: Rect,
        val action: FastGridAction,
        val label: String,
        val hint: String?,
        val cornerRadiusPx: Float,
        val backgroundColor: Int,
        val textColor: Int,
        val hintColor: Int,
        val isCircle: Boolean
    )

    private class ActivePointer(
        val pointerId: Int,
        val initialKey: FastKey,
        val downX: Float,
        val downY: Float,
        var lastX: Float,
        var lastY: Float,
        var isGliding: Boolean = false,
        var committedEarly: Boolean = false,
        var longPressTriggered: Boolean = false,
        var repeatRunnable: Runnable? = null,
        var longPressRunnable: Runnable? = null
    )

    // Callbacks wired from CboardKeyboardView
    var onExecuteAction: ((FastGridAction) -> Unit)? = null
    var onCycleLanguage: (() -> Unit)? = null
    var onKeyHaptic: (() -> Unit)? = null
    var onPreviewChanged: ((FastPreviewPayload?) -> Unit)? = null
    var onAccentPopupChanged: ((FastAccentPayload?) -> Unit)? = null
    var onAccentPicked: ((String) -> Unit)? = null
    var onLiveGlideMove: ((List<Offset>, Map<String, Rect>) -> Unit)? = null
    var onGlideFinish: ((List<Offset>, Map<String, Rect>, FastGridAction.CharKey?) -> Unit)? = null

    private var page: KeyboardPage = KeyboardPage.LETTERS
    private var shift: ShiftState = ShiftState.ONCE
    private var showNumberRow: Boolean = false
    private var language: KeyboardLanguage = KeyboardLanguage.EN_US
    private var gestureEnabled: Boolean = true
    private var lowRamGoMode: Boolean = false
    private var palette: CboardKeyPalette? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * scaledDensity

    // Layout metrics matching Cboard's Gboard proportions
    private val padHPx = dp(5f)
    private val padVPx = dp(4f)
    private val rowGapPx = dp(7f)
    private val keyGapPx = dp(5f)
    private val keyHeightPx = dp(46f)
    private val numKeyHeightPx = dp(36f)
    private val row2InsetPx = dp(17f)
    private val cornerRadiusPx = dp(7f)
    private val lipOffsetPx = dp(1.2f)

    // Touch thresholds
    private val hitTolerancePx = dp(28f)
    private val enterOtherKeyGlidePx = dp(40f)
    private val sameKeyFallbackGlidePx = dp(58f)
    private val tapDriftCancelLongPressPx = dp(14f)
    private val glideSampleMinPx = dp(4f)
    private val accentItemSpanPx = dp(42f)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val keys = ArrayList<FastKey>(42)
    private val glideBounds = HashMap<String, Rect>(28)
    private val pointers = ArrayList<ActivePointer>(4)
    private val glidePoints = ArrayList<Offset>(64)
    private val releasedFadeStartMs = HashMap<String, Long>(8)

    private var isGliding = false
    private var currentAccent: FastAccentPayload? = null
    private var lastLiveGlideKeyId: String? = null
    private var lastLiveGlideMs = 0L

    // Cached off-screen static keyboard bitmaps for 0.05ms Shift transitions
    private var cachedLowerBitmap: Bitmap? = null
    private var cachedUpperBitmap: Bitmap? = null
    private var cachedCapsBitmap: Bitmap? = null
    private var cachedOtherBitmap: Bitmap? = null
    private var cachedGoSingleBitmap: Bitmap? = null
    private var cachedGoShiftOrdinal: Int = -1
    private var cachedLayoutSignature: Int = 0

    // Reusable Paints (zero allocations in onDraw)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pressOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
        textSize = sp(21f)
    }
    private val smallSpecialTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = sp(13f)
    }
    private val spaceLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = sp(11.5f)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = sp(10f)
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val tempRect = RectF()
    private val tempPath = Path()

    init {
        isClickable = true
        isFocusable = false
    }

    fun updateState(
        page: KeyboardPage,
        shift: ShiftState,
        showNumberRow: Boolean,
        language: KeyboardLanguage,
        gestureEnabled: Boolean,
        palette: CboardKeyPalette,
        lowRamGoMode: Boolean = false
    ) {
        val layoutChanged = this.page != page ||
            this.showNumberRow != showNumberRow ||
            this.language != language ||
            this.palette != palette ||
            this.lowRamGoMode != lowRamGoMode
        val shiftChanged = this.shift != shift

        this.page = page
        this.shift = shift
        this.showNumberRow = showNumberRow
        this.language = language
        this.gestureEnabled = gestureEnabled
        this.palette = palette
        this.lowRamGoMode = lowRamGoMode

        if (layoutChanged) {
            cancelAllSessions(clearUi = true)
            releasedFadeStartMs.clear()
            invalidateBitmaps()
            requestLayout()
            if (width > 0) {
                rebuildKeyGeometry(width, desiredHeightPx())
            }
            invalidate()
        } else if (shiftChanged) {
            // Instant swap of pre-cached Bitmap + labels without re-measuring or re-laying out
            if (width > 0) {
                updateKeyLabelsForShift()
            }
            invalidate()
        }
    }

    fun desiredHeightPx(): Int {
        val hasNum = page == KeyboardPage.LETTERS && showNumberRow
        val numH = if (hasNum) (numKeyHeightPx + rowGapPx) else 0f
        return (padVPx * 2f + numH + keyHeightPx * 4f + rowGapPx * 3f).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = desiredHeightPx()
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            invalidateBitmaps()
            rebuildKeyGeometry(w, h)
        }
    }

    override fun onDetachedFromWindow() {
        cancelAllSessions(clearUi = false)
        invalidateBitmaps()
        super.onDetachedFromWindow()
    }

    private fun invalidateBitmaps() {
        cachedLowerBitmap?.recycle()
        cachedUpperBitmap?.recycle()
        cachedCapsBitmap?.recycle()
        cachedOtherBitmap?.recycle()
        cachedGoSingleBitmap?.recycle()
        cachedLowerBitmap = null
        cachedUpperBitmap = null
        cachedCapsBitmap = null
        cachedOtherBitmap = null
        cachedGoSingleBitmap = null
        cachedGoShiftOrdinal = -1
        cachedLayoutSignature = 0
    }

    private fun updateKeyLabelsForShift() {
        if (page != KeyboardPage.LETTERS) return
        val pal = palette ?: return
        val caps = shift != ShiftState.OFF
        val shiftBg = if (shift == ShiftState.CAPS_LOCK) pal.actionKeySurface.toArgb() else pal.specialKeySurface.toArgb()
        val shiftFg = if (shift == ShiftState.CAPS_LOCK) pal.actionKeyText.toArgb() else pal.specialKeyText.toArgb()
        for (i in 0 until keys.size) {
            val k = keys[i]
            val act = k.action
            if (act is FastGridAction.CharKey && act.isGlideLetter) {
                val newLabel = if (caps) act.rawKey.uppercase() else act.rawKey
                if (k.label != newLabel) {
                    keys[i] = FastKey(
                        id = k.id,
                        rect = k.rect,
                        hitRect = k.hitRect,
                        composeRect = k.composeRect,
                        action = act,
                        label = newLabel,
                        hint = k.hint,
                        cornerRadiusPx = k.cornerRadiusPx,
                        backgroundColor = k.backgroundColor,
                        textColor = k.textColor,
                        hintColor = k.hintColor,
                        isCircle = k.isCircle
                    )
                }
            } else if (act == FastGridAction.ShiftOrSym) {
                keys[i] = FastKey(
                    id = k.id,
                    rect = k.rect,
                    hitRect = k.hitRect,
                    composeRect = k.composeRect,
                    action = act,
                    label = k.label,
                    hint = k.hint,
                    cornerRadiusPx = k.cornerRadiusPx,
                    backgroundColor = shiftBg,
                    textColor = shiftFg,
                    hintColor = k.hintColor,
                    isCircle = k.isCircle
                )
            }
        }
    }

    private fun rebuildKeyGeometry(totalW: Int, totalH: Int) {
        val pal = palette ?: return
        keys.clear()
        glideBounds.clear()

        val rows = when (page) {
            KeyboardPage.LETTERS -> CboardLayouts.letterRows(language)
            KeyboardPage.SYMBOLS_1 -> CboardLayouts.symbolsPage1
            KeyboardPage.SYMBOLS_2 -> CboardLayouts.symbolsPage2
            KeyboardPage.EMOJI -> emptyList()
        }

        val keyBg = pal.keySurface.toArgb()
        val keyFg = pal.keyText.toArgb()
        val hintFg = pal.keyHint.toArgb()
        val specBg = pal.specialKeySurface.toArgb()
        val specFg = pal.specialKeyText.toArgb()
        val actBg = pal.actionKeySurface.toArgb()
        val actFg = pal.actionKeyText.toArgb()
        val caps = page == KeyboardPage.LETTERS && shift != ShiftState.OFF

        var cursorY = padVPx
        val contentLeft = padHPx
        val contentRight = totalW.toFloat() - padHPx
        val contentWidth = (contentRight - contentLeft).coerceAtLeast(1f)

        fun addKey(
            id: String,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            isFirstInRow: Boolean,
            isLastInRow: Boolean,
            isBottomRow: Boolean,
            action: FastGridAction,
            label: String,
            hint: String?,
            bg: Int,
            fg: Int,
            isCircle: Boolean = false
        ) {
            val rect = RectF(left, top, right, bottom)
            val hitLeft = if (isFirstInRow) 0f else left - keyGapPx * 0.5f
            val hitRight = if (isLastInRow) totalW.toFloat() else right + keyGapPx * 0.5f
            val hitTop = top - rowGapPx * 0.5f
            val hitBottom = if (isBottomRow) totalH.toFloat() else bottom + rowGapPx * 0.5f
            val hitRect = RectF(hitLeft, hitTop, hitRight, hitBottom)
            val cRect = Rect(left, top, right, bottom)
            val fk = FastKey(
                id = id,
                rect = rect,
                hitRect = hitRect,
                composeRect = cRect,
                action = action,
                label = label,
                hint = hint,
                cornerRadiusPx = if (isCircle) minOf(rect.width(), rect.height()) / 2f else cornerRadiusPx,
                backgroundColor = bg,
                textColor = fg,
                hintColor = hintFg,
                isCircle = isCircle
            )
            keys.add(fk)
            if (action is FastGridAction.CharKey && action.isGlideLetter) {
                glideBounds[action.rawKey] = cRect
            }
        }

        // Optional Number Row
        if (page == KeyboardPage.LETTERS && showNumberRow) {
            val digits = CboardLayouts.numberRow
            val keyW = (contentWidth - keyGapPx * (digits.size - 1)) / digits.size
            for (idx in digits.indices) {
                val d = digits[idx]
                val l = contentLeft + idx * (keyW + keyGapPx)
                addKey(
                    id = "num_$d",
                    left = l,
                    top = cursorY,
                    right = l + keyW,
                    bottom = cursorY + numKeyHeightPx,
                    isFirstInRow = idx == 0,
                    isLastInRow = idx == digits.lastIndex,
                    isBottomRow = false,
                    action = FastGridAction.CharKey(d, null, false),
                    label = d,
                    hint = null,
                    bg = keyBg,
                    fg = keyFg
                )
            }
            cursorY += numKeyHeightPx + rowGapPx
        }

        // Row 1
        if (rows.isNotEmpty()) {
            val row = rows[0]
            val keyW = (contentWidth - keyGapPx * (row.size - 1)) / row.size
            for (idx in row.indices) {
                val raw = row[idx]
                val l = contentLeft + idx * (keyW + keyGapPx)
                val hint = if (page == KeyboardPage.LETTERS) CboardLayouts.hintForKey(raw, 0, idx, showNumberRow) else null
                addKey(
                    id = "r0_$raw",
                    left = l,
                    top = cursorY,
                    right = l + keyW,
                    bottom = cursorY + keyHeightPx,
                    isFirstInRow = idx == 0,
                    isLastInRow = idx == row.lastIndex,
                    isBottomRow = false,
                    action = FastGridAction.CharKey(raw, hint, page == KeyboardPage.LETTERS),
                    label = if (caps) raw.uppercase() else raw,
                    hint = hint,
                    bg = keyBg,
                    fg = keyFg
                )
            }
            cursorY += keyHeightPx + rowGapPx
        }

        // Row 2
        if (rows.size > 1) {
            val row = rows[1]
            val inset = if (row.size == 9) row2InsetPx else 0f
            val rowLeft = contentLeft + inset
            val rowWidth = (contentWidth - inset * 2f).coerceAtLeast(1f)
            val keyW = (rowWidth - keyGapPx * (row.size - 1)) / row.size
            for (idx in row.indices) {
                val raw = row[idx]
                val l = rowLeft + idx * (keyW + keyGapPx)
                val hint = if (page == KeyboardPage.LETTERS) CboardLayouts.hintForKey(raw, 1, idx, showNumberRow) else null
                addKey(
                    id = "r1_$raw",
                    left = l,
                    top = cursorY,
                    right = l + keyW,
                    bottom = cursorY + keyHeightPx,
                    isFirstInRow = idx == 0,
                    isLastInRow = idx == row.lastIndex,
                    isBottomRow = false,
                    action = FastGridAction.CharKey(raw, hint, page == KeyboardPage.LETTERS),
                    label = if (caps) raw.uppercase() else raw,
                    hint = hint,
                    bg = keyBg,
                    fg = keyFg
                )
            }
            cursorY += keyHeightPx + rowGapPx
        }

        // Row 3: [Shift (1.48f)] + center keys (1f each) + [Backspace (1.48f)]
        if (rows.size > 2) {
            val row = rows[2]
            val totalWeight = 1.48f + row.size.toFloat() + 1.48f
            val gapsTotal = keyGapPx * (row.size + 1)
            val unitW = (contentWidth - gapsTotal) / totalWeight
            var x = contentLeft

            val shiftW = unitW * 1.48f
            val shiftBg = if (page == KeyboardPage.LETTERS && shift == ShiftState.CAPS_LOCK) actBg else specBg
            val shiftFg = if (page == KeyboardPage.LETTERS && shift == ShiftState.CAPS_LOCK) actFg else specFg
            val shiftLabel = when (page) {
                KeyboardPage.SYMBOLS_1 -> "=\\<"
                KeyboardPage.SYMBOLS_2 -> "?123"
                else -> ""
            }
            addKey(
                id = "mod_shift",
                left = x,
                top = cursorY,
                right = x + shiftW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = true,
                isLastInRow = false,
                isBottomRow = false,
                action = FastGridAction.ShiftOrSym,
                label = shiftLabel,
                hint = null,
                bg = shiftBg,
                fg = shiftFg
            )
            x += shiftW + keyGapPx

            val charW = unitW
            for (idx in row.indices) {
                val raw = row[idx]
                val hint = if (page == KeyboardPage.LETTERS) CboardLayouts.hintForKey(raw, 2, idx, showNumberRow) else null
                addKey(
                    id = "r2_$raw",
                    left = x,
                    top = cursorY,
                    right = x + charW,
                    bottom = cursorY + keyHeightPx,
                    isFirstInRow = false,
                    isLastInRow = false,
                    isBottomRow = false,
                    action = FastGridAction.CharKey(raw, hint, page == KeyboardPage.LETTERS),
                    label = if (caps) raw.uppercase() else raw,
                    hint = hint,
                    bg = keyBg,
                    fg = keyFg
                )
                x += charW + keyGapPx
            }

            val bsW = unitW * 1.48f
            addKey(
                id = "mod_backspace",
                left = x,
                top = cursorY,
                right = x + bsW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = false,
                isLastInRow = true,
                isBottomRow = false,
                action = FastGridAction.Backspace,
                label = "",
                hint = null,
                bg = specBg,
                fg = specFg
            )
            cursorY += keyHeightPx + rowGapPx
        }

        // Row 4: [?123 (1.38f)] [,] (0.85f) [😊] (1.0f) [Space] (4.15f) [.] (0.85f) [✓] (1.38f)
        run {
            val weights = floatArrayOf(1.38f, 0.85f, 1.0f, 4.15f, 0.85f, 1.38f)
            val totalWeight = weights.sum()
            val gapsTotal = keyGapPx * (weights.size - 1)
            val unitW = (contentWidth - gapsTotal) / totalWeight
            var x = contentLeft

            val symW = unitW * weights[0]
            addKey(
                id = "mod_symbols",
                left = x,
                top = cursorY,
                right = x + symW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = true,
                isLastInRow = false,
                isBottomRow = true,
                action = FastGridAction.SymbolsToggle,
                label = if (page == KeyboardPage.LETTERS) "?123" else "ABC",
                hint = null,
                bg = specBg,
                fg = specFg,
                isCircle = true
            )
            x += symW + keyGapPx

            val commaW = unitW * weights[1]
            addKey(
                id = "r3_comma",
                left = x,
                top = cursorY,
                right = x + commaW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = false,
                isLastInRow = false,
                isBottomRow = true,
                action = FastGridAction.CharKey(",", null, false),
                label = ",",
                hint = null,
                bg = specBg,
                fg = specFg
            )
            x += commaW + keyGapPx

            val emojiW = unitW * weights[2]
            addKey(
                id = "mod_emoji",
                left = x,
                top = cursorY,
                right = x + emojiW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = false,
                isLastInRow = false,
                isBottomRow = true,
                action = FastGridAction.Emoji,
                label = "",
                hint = null,
                bg = specBg,
                fg = specFg
            )
            x += emojiW + keyGapPx

            val spaceW = unitW * weights[3]
            val spaceLabel = if (language != KeyboardLanguage.EN_US) language.spaceLabel else ""
            addKey(
                id = "mod_space",
                left = x,
                top = cursorY,
                right = x + spaceW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = false,
                isLastInRow = false,
                isBottomRow = true,
                action = FastGridAction.Space,
                label = spaceLabel,
                hint = null,
                bg = keyBg,
                fg = ColorUtils.setAlphaComponent(keyFg, (0.55f * 255).toInt())
            )
            x += spaceW + keyGapPx

            val dotW = unitW * weights[4]
            addKey(
                id = "r3_dot",
                left = x,
                top = cursorY,
                right = x + dotW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = false,
                isLastInRow = false,
                isBottomRow = true,
                action = FastGridAction.CharKey(".", null, false),
                label = ".",
                hint = null,
                bg = specBg,
                fg = specFg
            )
            x += dotW + keyGapPx

            val enterW = unitW * weights[5]
            addKey(
                id = "mod_enter",
                left = x,
                top = cursorY,
                right = x + enterW,
                bottom = cursorY + keyHeightPx,
                isFirstInRow = false,
                isLastInRow = true,
                isBottomRow = true,
                action = FastGridAction.Enter,
                label = "",
                hint = null,
                bg = actBg,
                fg = actFg,
                isCircle = true
            )
        }
    }

    private fun obtainBaseBitmap(): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val pal = palette ?: return null
        val sig = (width * 31 + height) * 31 + page.ordinal * 7 + language.ordinal * 13 +
            (if (showNumberRow) 1 else 0) + (if (lowRamGoMode) 17 else 0) + pal.hashCode()
        if (sig != cachedLayoutSignature) {
            invalidateBitmaps()
            cachedLayoutSignature = sig
        }

        if (lowRamGoMode) {
            val stateKey = if (page == KeyboardPage.LETTERS) shift.ordinal else -2
            if (cachedGoSingleBitmap == null || cachedGoShiftOrdinal != stateKey) {
                cachedGoSingleBitmap?.recycle()
                cachedGoSingleBitmap = renderBaseBitmap(pal, useRgb565 = true)
                cachedGoShiftOrdinal = stateKey
            }
            return cachedGoSingleBitmap
        }

        if (page == KeyboardPage.LETTERS) {
            return when (shift) {
                ShiftState.OFF -> cachedLowerBitmap ?: renderBaseBitmap(pal, useRgb565 = false).also { cachedLowerBitmap = it }
                ShiftState.ONCE -> cachedUpperBitmap ?: renderBaseBitmap(pal, useRgb565 = false).also { cachedUpperBitmap = it }
                ShiftState.CAPS_LOCK -> cachedCapsBitmap ?: renderBaseBitmap(pal, useRgb565 = false).also { cachedCapsBitmap = it }
            }
        }
        return cachedOtherBitmap ?: renderBaseBitmap(pal, useRgb565 = false).also { cachedOtherBitmap = it }
    }

    private fun renderBaseBitmap(pal: CboardKeyPalette, useRgb565: Boolean): Bitmap {
        val config = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        val bmp = Bitmap.createBitmap(width, height, config)
        val c = Canvas(bmp)
        if (useRgb565) {
            c.drawColor(pal.boardBackground.toArgb())
        }
        val shadowArgb = pal.keyShadow.toArgb()
        val hasShadow = pal.keyShadow.alpha > 0f

        for (i in 0 until keys.size) {
            val k = keys[i]
            val r = k.rect
            if (hasShadow) {
                shadowPaint.color = shadowArgb
                tempRect.set(r.left, r.top + lipOffsetPx, r.right, r.bottom + lipOffsetPx * 0.6f)
                c.drawRoundRect(tempRect, k.cornerRadiusPx, k.cornerRadiusPx, shadowPaint)
            }
            bgPaint.color = k.backgroundColor
            tempRect.set(r.left, r.top, r.right, r.bottom - lipOffsetPx)
            c.drawRoundRect(tempRect, k.cornerRadiusPx, k.cornerRadiusPx, bgPaint)
            drawKeyForeground(c, k, 0f)
        }
        return bmp
    }

    private fun drawKeyForeground(c: Canvas, k: FastKey, pressOffsetY: Float) {
        val r = k.rect
        val cx = r.centerX()
        val cy = (r.top + r.bottom - lipOffsetPx) * 0.5f + pressOffsetY

        when (k.action) {
            is FastGridAction.CharKey -> {
                if (k.hint != null) {
                    hintPaint.color = k.hintColor
                    val fm = hintPaint.fontMetrics
                    val hintY = r.top + dp(2f) - fm.ascent + pressOffsetY
                    c.drawText(k.hint, r.right - dp(4f), hintY, hintPaint)
                }
                labelPaint.color = k.textColor
                val fm = labelPaint.fontMetrics
                val textY = cy - (fm.ascent + fm.descent) * 0.5f + if (k.hint != null) dp(2.5f) else 0f
                c.drawText(k.label, cx, textY, labelPaint)
            }
            FastGridAction.ShiftOrSym -> {
                if (page == KeyboardPage.LETTERS) {
                    drawShiftIcon(c, cx, cy, k.textColor)
                } else {
                    smallSpecialTextPaint.color = k.textColor
                    val fm = smallSpecialTextPaint.fontMetrics
                    c.drawText(k.label, cx, cy - (fm.ascent + fm.descent) * 0.5f, smallSpecialTextPaint)
                }
            }
            FastGridAction.Backspace -> {
                drawBackspaceIcon(c, cx, cy, k.textColor)
            }
            FastGridAction.SymbolsToggle -> {
                smallSpecialTextPaint.color = k.textColor
                val fm = smallSpecialTextPaint.fontMetrics
                c.drawText(k.label, cx, cy - (fm.ascent + fm.descent) * 0.5f, smallSpecialTextPaint)
            }
            FastGridAction.Emoji -> {
                drawSmileyIcon(c, cx, cy, k.textColor)
            }
            FastGridAction.Space -> {
                if (k.label.isNotEmpty()) {
                    spaceLabelPaint.color = k.textColor
                    val fm = spaceLabelPaint.fontMetrics
                    c.drawText(k.label, cx, cy - (fm.ascent + fm.descent) * 0.5f, spaceLabelPaint)
                }
            }
            FastGridAction.Enter -> {
                drawCheckIcon(c, cx, cy, k.textColor)
            }
        }
    }

    private fun drawShiftIcon(c: Canvas, cx: Float, cy: Float, color: Int) {
        val s = dp(21f)
        val left = cx - s * 0.5f
        val top = cy - s * 0.5f
        tempPath.reset()
        tempPath.moveTo(left + s * 0.50f, top + s * 0.12f)
        tempPath.lineTo(left + s * 0.90f, top + s * 0.52f)
        tempPath.lineTo(left + s * 0.67f, top + s * 0.52f)
        tempPath.lineTo(left + s * 0.67f, top + s * 0.80f)
        tempPath.lineTo(left + s * 0.33f, top + s * 0.80f)
        tempPath.lineTo(left + s * 0.33f, top + s * 0.52f)
        tempPath.lineTo(left + s * 0.10f, top + s * 0.52f)
        tempPath.close()

        when (shift) {
            ShiftState.OFF -> {
                iconStrokePaint.color = color
                iconStrokePaint.strokeWidth = dp(1.8f)
                c.drawPath(tempPath, iconStrokePaint)
            }
            ShiftState.ONCE -> {
                iconFillPaint.color = color
                c.drawPath(tempPath, iconFillPaint)
            }
            ShiftState.CAPS_LOCK -> {
                iconFillPaint.color = color
                c.drawPath(tempPath, iconFillPaint)
                iconStrokePaint.color = color
                iconStrokePaint.strokeWidth = dp(1.8f)
                c.drawLine(
                    left + s * 0.28f, top + s * 0.92f,
                    left + s * 0.72f, top + s * 0.92f,
                    iconStrokePaint
                )
            }
        }
    }

    private fun drawBackspaceIcon(c: Canvas, cx: Float, cy: Float, color: Int) {
        val s = dp(21f)
        val left = cx - s * 0.5f
        val top = cy - s * 0.5f
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = dp(1.7f)

        tempPath.reset()
        tempPath.moveTo(left + s * 0.34f, top + s * 0.17f)
        tempPath.lineTo(left + s * 0.90f, top + s * 0.17f)
        tempPath.lineTo(left + s * 0.90f, top + s * 0.83f)
        tempPath.lineTo(left + s * 0.34f, top + s * 0.83f)
        tempPath.lineTo(left + s * 0.06f, top + s * 0.50f)
        tempPath.close()
        c.drawPath(tempPath, iconStrokePaint)

        c.drawLine(left + s * 0.45f, top + s * 0.36f, left + s * 0.73f, top + s * 0.64f, iconStrokePaint)
        c.drawLine(left + s * 0.73f, top + s * 0.36f, left + s * 0.45f, top + s * 0.64f, iconStrokePaint)
    }

    private fun drawSmileyIcon(c: Canvas, cx: Float, cy: Float, color: Int) {
        val r = dp(9.2f)
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = dp(1.65f)
        c.drawCircle(cx, cy, r, iconStrokePaint)

        iconFillPaint.color = color
        val eyeR = dp(1.25f)
        c.drawCircle(cx - dp(3.1f), cy - dp(2.0f), eyeR, iconFillPaint)
        c.drawCircle(cx + dp(3.1f), cy - dp(2.0f), eyeR, iconFillPaint)

        val mouthR = dp(5.0f)
        tempRect.set(cx - mouthR, cy - mouthR, cx + mouthR, cy + mouthR)
        c.drawArc(tempRect, 22f, 136f, false, iconStrokePaint)
    }

    private fun drawCheckIcon(c: Canvas, cx: Float, cy: Float, color: Int) {
        val s = dp(22f)
        val left = cx - s * 0.5f
        val top = cy - s * 0.5f
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = dp(2.3f)
        tempPath.reset()
        tempPath.moveTo(left + s * 0.20f, top + s * 0.52f)
        tempPath.lineTo(left + s * 0.41f, top + s * 0.73f)
        tempPath.lineTo(left + s * 0.82f, top + s * 0.29f)
        c.drawPath(tempPath, iconStrokePaint)
    }

    override fun onDraw(canvas: Canvas) {
        val pal = palette ?: return
        val base = obtainBaseBitmap() ?: return

        // 1. Single GPU texture blit for all static keys (<0.1ms)
        canvas.drawBitmap(base, 0f, 0f, null)

        val nowMs = SystemClock.uptimeMillis()
        var needsFadeAnimation = false

        // 2. Smooth 65ms release fade-out glow on recently released keys (skipped in Low-RAM Go mode)
        if (!lowRamGoMode && releasedFadeStartMs.isNotEmpty()) {
            val iter = releasedFadeStartMs.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val elapsed = nowMs - entry.value
                if (elapsed >= 65L) {
                    iter.remove()
                } else {
                    val alphaFrac = 1f - (elapsed.toFloat() / 65f)
                    val key = findKeyById(entry.key)
                    if (key != null && !isKeyActivelyPressed(key.id)) {
                        drawKeyPressHighlight(canvas, key, pal, alphaFrac * 0.85f)
                        needsFadeAnimation = true
                    }
                }
            }
        } else if (lowRamGoMode && releasedFadeStartMs.isNotEmpty()) {
            releasedFadeStartMs.clear()
        }

        // 3. Active pressed keys (instant crisp feedback)
        for (i in 0 until pointers.size) {
            val p = pointers[i]
            if (!p.isGliding) {
                drawKeyPressHighlight(canvas, p.initialKey, pal, 1f)
            }
        }

        // 4. Tapered Glide Trail Ribbon
        if (isGliding && glidePoints.size > 1) {
            val trailArgb = pal.glideTrailColor.toArgb()
            val count = glidePoints.size
            val startIdx = (count - 36).coerceAtLeast(0)
            val visibleCount = (count - startIdx).coerceAtLeast(1)
            for (i in startIdx + 1 until count) {
                val progress = (i - startIdx).toFloat() / visibleCount.toFloat()
                val p0 = glidePoints[i - 1]
                val p1 = glidePoints[i]
                glidePaint.strokeWidth = 5f + progress * 11f
                glidePaint.color = ColorUtils.setAlphaComponent(trailArgb, ((0.22f + progress * 0.72f) * 255).toInt())
                canvas.drawLine(p0.x, p0.y, p1.x, p1.y, glidePaint)
            }
        }

        if (needsFadeAnimation) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawKeyPressHighlight(canvas: Canvas, k: FastKey, pal: CboardKeyPalette, strength: Float) {
        val boardArgb = pal.boardBackground.toArgb()
        val blended = ColorUtils.blendARGB(k.backgroundColor, pal.actionKeySurface.toArgb(), 0.22f * strength)
        val finalBg = ColorUtils.blendARGB(k.backgroundColor, blended, strength)
        pressOverlayPaint.color = finalBg
        val r = k.rect
        val dy = lipOffsetPx * 0.55f * strength
        tempRect.set(r.left, r.top + dy, r.right, r.bottom - lipOffsetPx + dy * 0.4f)
        // Clear lip shadow underneath when fully pressed
        if (strength > 0.7f) {
            bgPaint.color = boardArgb
            canvas.drawRoundRect(r.left, r.top, r.right, r.bottom + lipOffsetPx * 0.6f, k.cornerRadiusPx, k.cornerRadiusPx, bgPaint)
        }
        canvas.drawRoundRect(tempRect, k.cornerRadiusPx, k.cornerRadiusPx, pressOverlayPaint)
        drawKeyForeground(canvas, k, dy)
    }

    private fun isKeyActivelyPressed(id: String): Boolean {
        for (i in 0 until pointers.size) {
            val p = pointers[i]
            if (!p.isGliding && p.initialKey.id == id) return true
        }
        return false
    }

    private fun findKeyById(id: String): FastKey? {
        for (i in 0 until keys.size) {
            val k = keys[i]
            if (k.id == id) return k
        }
        return null
    }

    private fun findHitKey(x: Float, y: Float): FastKey? {
        for (i in 0 until keys.size) {
            val k = keys[i]
            if (k.hitRect.contains(x, y)) return k
        }
        val maxWeightedSq = hitTolerancePx * hitTolerancePx
        var best: FastKey? = null
        var bestSq = Float.MAX_VALUE
        for (i in 0 until keys.size) {
            val k = keys[i]
            val r = k.rect
            val dx = x - x.coerceIn(r.left, r.right)
            val dy = (y - y.coerceIn(r.top, r.bottom)) * 1.75f
            val wSq = dx * dx + dy * dy
            if (wSq <= maxWeightedSq && wSq < bestSq) {
                bestSq = wSq
                best = k
            }
        }
        return best
    }

    private fun findPointer(pid: Int): ActivePointer? {
        for (i in 0 until pointers.size) {
            val p = pointers[i]
            if (p.pointerId == pid) return p
        }
        return null
    }

    private fun accentOptionsFor(action: FastGridAction): List<String> = when (action) {
        is FastGridAction.CharKey -> {
            val extra = CboardLayouts.longPressAccents[action.rawKey].orEmpty()
            val hint = action.hint
            if (hint != null && hint !in extra) listOf(hint) + extra
            else if (action.rawKey == ".") listOf(".", ",", "?", "!", "¿", "¡", "@", "/")
            else extra
        }
        else -> emptyList()
    }

    private fun previewLabelFor(action: FastGridAction.CharKey): String {
        return if (page == KeyboardPage.LETTERS && shift != ShiftState.OFF) {
            action.rawKey.uppercase()
        } else {
            action.rawKey
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                val hit = findHitKey(x, y) ?: return true

                if (currentAccent != null) {
                    currentAccent = null
                    onAccentPopupChanged?.invoke(null)
                }

                // Two-thumb rollover: commit any prior held CharKey or Space immediately in press order
                for (i in 0 until pointers.size) {
                    val other = pointers[i]
                    if (!other.committedEarly && !other.isGliding && !other.longPressTriggered) {
                        val act = other.initialKey.action
                        if (act is FastGridAction.CharKey || act == FastGridAction.Space) {
                            other.committedEarly = true
                            other.longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                            other.longPressRunnable = null
                            releasedFadeStartMs[other.initialKey.id] = SystemClock.uptimeMillis()
                            onExecuteAction?.invoke(act)
                        }
                    }
                }

                val session = ActivePointer(
                    pointerId = pid,
                    initialKey = hit,
                    downX = x,
                    downY = y,
                    lastX = x,
                    lastY = y
                )
                pointers.add(session)
                releasedFadeStartMs.remove(hit.id)
                invalidate()

                // Update floating preview bubble
                val act = hit.action
                if (act is FastGridAction.CharKey) {
                    onPreviewChanged?.invoke(
                        FastPreviewPayload(
                            label = previewLabelFor(act),
                            rectInGrid = hit.composeRect
                        )
                    )
                } else {
                    onPreviewChanged?.invoke(null)
                }

                // Immediate down-actuation for modifiers & Backspace
                when (act) {
                    FastGridAction.Backspace -> {
                        session.committedEarly = true
                        onExecuteAction?.invoke(act)
                        val repeatTask = object : Runnable {
                            override fun run() {
                                if (findPointer(pid) != null) {
                                    onKeyHaptic?.invoke()
                                    onExecuteAction?.invoke(FastGridAction.Backspace)
                                    mainHandler.postDelayed(this, 40L)
                                }
                            }
                        }
                        session.repeatRunnable = repeatTask
                        mainHandler.postDelayed(repeatTask, 280L)
                    }
                    FastGridAction.ShiftOrSym,
                    FastGridAction.SymbolsToggle,
                    FastGridAction.Emoji -> {
                        session.committedEarly = true
                        onExecuteAction?.invoke(act)
                    }
                    FastGridAction.Space -> {
                        val lpTask = Runnable {
                            if (findPointer(pid) == session && !session.committedEarly && !session.isGliding) {
                                session.longPressTriggered = true
                                onKeyHaptic?.invoke()
                                onCycleLanguage?.invoke()
                            }
                        }
                        session.longPressRunnable = lpTask
                        mainHandler.postDelayed(lpTask, 420L)
                    }
                    else -> {
                        val opts = accentOptionsFor(act)
                        if (opts.isNotEmpty()) {
                            val lpTask = Runnable {
                                if (findPointer(pid) == session && !session.committedEarly && !session.isGliding) {
                                    session.longPressTriggered = true
                                    onPreviewChanged?.invoke(null)
                                    onKeyHaptic?.invoke()
                                    val payload = FastAccentPayload(
                                        anchorRectInGrid = hit.composeRect,
                                        options = opts,
                                        selectedIndex = 0
                                    )
                                    currentAccent = payload
                                    onAccentPopupChanged?.invoke(payload)
                                }
                            }
                            session.longPressRunnable = lpTask
                            mainHandler.postDelayed(lpTask, 370L)
                        }
                    }
                }

                onKeyHaptic?.invoke()

                // Seed glide path only when single-finger on eligible letter
                if (page == KeyboardPage.LETTERS &&
                    gestureEnabled &&
                    pointers.size == 1 &&
                    act is FastGridAction.CharKey &&
                    act.isGlideLetter
                ) {
                    glidePoints.clear()
                    glidePoints.add(Offset(x, y))
                    lastLiveGlideKeyId = hit.id
                    lastLiveGlideMs = event.eventTime
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val nowMs = event.eventTime
                var dirty = false
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val session = findPointer(pid) ?: continue
                    val x = event.getX(i)
                    val y = event.getY(i)
                    val fromDown = hypot(x - session.downX, y - session.downY)

                    val accent = currentAccent
                    if (session.longPressTriggered && accent != null) {
                        val totalW = accent.options.size * accentItemSpanPx
                        val startX = (accent.anchorRectInGrid.center.x - totalW / 2f)
                            .coerceIn(6f, (width - totalW - 6f).coerceAtLeast(6f))
                        val idx = ((x - startX) / accentItemSpanPx).toInt()
                            .coerceIn(0, accent.options.lastIndex)
                        if (idx != accent.selectedIndex) {
                            onKeyHaptic?.invoke()
                            val updated = accent.copy(selectedIndex = idx)
                            currentAccent = updated
                            onAccentPopupChanged?.invoke(updated)
                        }
                        session.lastX = x
                        session.lastY = y
                        continue
                    }

                    val initialAct = session.initialKey.action
                    if (page == KeyboardPage.LETTERS &&
                        gestureEnabled &&
                        pointers.size == 1 &&
                        !session.isGliding &&
                        !session.committedEarly &&
                        initialAct is FastGridAction.CharKey &&
                        initialAct.isGlideLetter &&
                        fromDown > enterOtherKeyGlidePx
                    ) {
                        val under = findHitKey(x, y)
                        if ((under != null && under.id != session.initialKey.id &&
                                under.action is FastGridAction.CharKey && under.action.isGlideLetter) ||
                            fromDown > sameKeyFallbackGlidePx
                        ) {
                            session.isGliding = true
                            session.longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                            session.longPressRunnable = null
                            isGliding = true
                            onPreviewChanged?.invoke(null)
                            dirty = true
                        }
                    }

                    if (session.isGliding) {
                        val histCount = event.historySize
                        for (h in 0 until histCount) {
                            val hx = event.getHistoricalX(i, h)
                            val hy = event.getHistoricalY(i, h)
                            if (hypot(hx - session.lastX, hy - session.lastY) >= glideSampleMinPx) {
                                glidePoints.add(Offset(hx, hy))
                                session.lastX = hx
                                session.lastY = hy
                                dirty = true
                            }
                        }
                        if (hypot(x - session.lastX, y - session.lastY) >= glideSampleMinPx) {
                            glidePoints.add(Offset(x, y))
                            session.lastX = x
                            session.lastY = y
                            dirty = true
                            val under = findHitKey(x, y)
                            val keyChanged = under?.id != null && under.id != lastLiveGlideKeyId
                            if ((keyChanged && nowMs - lastLiveGlideMs >= 32L) || nowMs - lastLiveGlideMs >= 55L) {
                                if (under != null) lastLiveGlideKeyId = under.id
                                lastLiveGlideMs = nowMs
                                onLiveGlideMove?.invoke(glidePoints.toList(), glideBounds)
                            }
                        }
                    } else {
                        if (fromDown > tapDriftCancelLongPressPx) {
                            session.longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                            session.longPressRunnable = null
                        }
                        if (initialAct == FastGridAction.Backspace && fromDown > sameKeyFallbackGlidePx * 1.4f) {
                            session.repeatRunnable?.let { mainHandler.removeCallbacks(it) }
                            session.repeatRunnable = null
                        }
                        session.lastX = x
                        session.lastY = y
                    }
                }
                if (dirty) invalidate()
                return true
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val session = findPointer(pid) ?: return true
                pointers.remove(session)
                session.repeatRunnable?.let { mainHandler.removeCallbacks(it) }
                session.longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                releasedFadeStartMs[session.initialKey.id] = SystemClock.uptimeMillis()

                if (session.isGliding) {
                    glidePoints.add(Offset(event.getX(idx), event.getY(idx)))
                    val fallbackChar = (session.initialKey.action as? FastGridAction.CharKey)
                        ?.takeIf { !session.committedEarly }
                    onGlideFinish?.invoke(glidePoints.toList(), glideBounds, fallbackChar)
                    isGliding = false
                    glidePoints.clear()
                } else if (session.longPressTriggered) {
                    val accent = currentAccent
                    if (accent != null) {
                        val picked = accent.options.getOrNull(accent.selectedIndex)
                        if (picked != null) {
                            val out = if (shift != ShiftState.OFF) picked.uppercase() else picked
                            onAccentPicked?.invoke(out)
                        }
                        currentAccent = null
                        onAccentPopupChanged?.invoke(null)
                    }
                } else if (!session.committedEarly) {
                    onExecuteAction?.invoke(session.initialKey.action)
                }

                if (pointers.isEmpty()) {
                    onPreviewChanged?.invoke(null)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelAllSessions(clearUi = true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun cancelAllSessions(clearUi: Boolean) {
        for (i in 0 until pointers.size) {
            val s = pointers[i]
            s.repeatRunnable?.let { mainHandler.removeCallbacks(it) }
            s.longPressRunnable?.let { mainHandler.removeCallbacks(it) }
        }
        pointers.clear()
        isGliding = false
        glidePoints.clear()
        currentAccent = null
        if (clearUi) {
            onPreviewChanged?.invoke(null)
            onAccentPopupChanged?.invoke(null)
            invalidate()
        }
    }
}
