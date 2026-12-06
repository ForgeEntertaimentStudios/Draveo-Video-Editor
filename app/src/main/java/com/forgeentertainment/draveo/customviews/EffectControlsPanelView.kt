package com.forgeentertainment.draveo.customviews

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * EffectControlsPanelView — motion graphics panel inspired by After Effects' Effect Controls,
 * adapted to Android (Draveo Video Editor).
 *
 * Layout (top to bottom):
 *   ┌──────────────────────────────────────────────┐
 *   │ CONTROLES DE EFECTO   capa          ✕       │  header
 *   ├──────────────────────────────────────────────┤
 *   │ Posición         50, 50 %        ◀   ◆   ▶  │  property row
 *   │ Opacidad         100 %  (⏱)     ◀   ◆   ▶  │  ...
 *   ├──────────────────────────────────────────────┤
 *   │ ▸ keyframe lane: ◆──◆────◆  |playhead|       │  lane
 *   └──────────────────────────────────────────────┘
 *
 * - Row tap selects the property (AE: click property name).
 * - ◆ adds/removes a keyframe at the playhead (AE: add/remove keyframe diamond).
 * - ◀ / ▶ jump to previous/next keyframe.
 * - Value zone drags horizontally to scrub the value (AE: blue scrubbing values).
 * - Lane tap/drag seeks within the clip; diamonds show keyframe times.
 *
 * The view is fully stateless regarding editing data: [propertiesProvider] is queried on every
 * measure/draw pass, so it always reflects the current ViewModel state.
 */
class EffectControlsPanelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** One animatable property row, snapshot built by the host activity. */
    data class EffectProperty(
        val label: String,                 // display name, e.g. "Posición"
        val internalName: String,          // editing key, e.g. "Position"
        val hasKeyframes: Boolean,
        val keyframeTimesMs: List<Long>,   // relative to clip start
        val hasKeyframeAtPlayhead: Boolean,
        val valueText: String,
        val isValueScrubbbable: Boolean
    )

    // ── Public state / callbacks ───────────────────────────────────────────────
    var layerName: String = ""
    var selectedProperty: String = "Position"
    var playheadFraction: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f) }
    var clipDurationMs: Long = 10_000L

    var propertiesProvider: (() -> List<EffectProperty>)? = null
    var onPropertySelected: ((String) -> Unit)? = null
    var onToggleKeyframe: (() -> Unit)? = null
    var onPrevKeyframe: (() -> Unit)? = null
    var onNextKeyframe: (() -> Unit)? = null
    var onValueScrub: ((deltaPx: Float) -> Unit)? = null
    var onSeekFraction: ((fraction: Float) -> Unit)? = null
    var onClose: (() -> Unit)? = null

    /** Presets de motion de un toque (comodidad tipo Alight Motion). */
    var onPreset: ((name: String) -> Unit)? = null
    val presets = listOf("Desvanecer", "Fundido", "Deslizar", "Elevar")

    // ── Geometry (dp) ──────────────────────────────────────────────────────────
    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private val headerH = dp(40f)
    private val rowH = dp(42f)
    private val laneH = dp(46f)
    private val presetRowH = dp(36f)
    private val pad = dp(12f)
    private val ctrlZone = dp(120f) // right zone holding ◀ ◆ ▶
    private val laneTop get() = headerH + rows.size * rowH

    // ── Colors ─────────────────────────────────────────────────────────────────
    private val cRowSelected: Int
    private val cAccent: Int
    private val cText: Int
    private val cDim: Int
    private val cSeparator: Int
    private val cLaneBg = Color.parseColor("#161616")

    init {
        val appContext = context.applicationContext
        val res = appContext.resources
        val appTheme = appContext.theme
        fun appCol(name: String, fallback: Int): Int = try {
            res.getColor(res.getIdentifier(name, "color", appContext.packageName), appTheme)
        } catch (e: Exception) {
            fallback
        }
        cRowSelected = appCol("activeToolBackground", Color.parseColor("#2A2408"))
        cAccent = appCol("colorPrimary", Color.parseColor("#FFD600"))
        cText = appCol("textColor", Color.parseColor("#F2F2F2"))
        cDim = appCol("iconSecondary", Color.parseColor("#8A8A93"))
        cSeparator = appCol("outlineVariant", Color.parseColor("#2B2B2B"))
    }

    // ── Paints ─────────────────────────────────────────────────────────────────
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cDim; textSize = dp(10f); isFakeBoldText = true
    }
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText; textSize = dp(13f); isFakeBoldText = true
    }
    private val propPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText; textSize = dp(14f)
    }
    private val propSelectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cAccent; textSize = dp(14f); isFakeBoldText = true
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText; textSize = dp(12f)
    }
    private val valueScrubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cAccent; textSize = dp(12f); isFakeBoldText = true
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cDim }
    private val accentFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cAccent }
    private val dimStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cDim; style = Paint.Style.STROKE; strokeWidth = dp(1.4f)
    }
    private val accentStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cAccent; style = Paint.Style.STROKE; strokeWidth = dp(1.6f)
    }
    private val sepPaint = Paint().apply { color = cSeparator; strokeWidth = dp(1f) }
    private val selRowPaint = Paint().apply { color = cRowSelected }
    private val laneBgPaint = Paint().apply { color = cLaneBg }
    private val closePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cDim; style = Paint.Style.STROKE; strokeWidth = dp(2f); strokeCap = Paint.Cap.ROUND
    }
    private val stopwatchPath = Path()
    private val diamondPath = Path()
    private val arrowPath = Path()
    private val presetChipBg = Paint().apply { color = Color.parseColor("#262626") }
    private val presetChipStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cSeparator; style = Paint.Style.STROKE; strokeWidth = dp(1f)
    }
    private val presetText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cAccent; textSize = dp(10f); isFakeBoldText = true
    }
    private val chipRect = RectF()

    // ── State ──────────────────────────────────────────────────────────────────
    private var rows: List<EffectProperty> = emptyList()
    private var scrubLastX = 0f
    private var scrubAccum = 0f
    private var isScrubbing = false
    private var isLaneScrubbing = false

    /** Hit targets rebuilt on every draw. */
    private class Hit(val id: Int, val l: Float, val t: Float, val r: Float, val b: Float, val data: String = "")
    private val hits = ArrayList<Hit>(32)

    private companion object {
        const val HIT_CLOSE = 1
        const val HIT_ROW = 2
        const val HIT_TOGGLE = 3
        const val HIT_PREV = 4
        const val HIT_NEXT = 5
        const val HIT_VALUE = 6
        const val HIT_LANE = 7
        const val HIT_PRESET = 8
    }

    // ── Measure ────────────────────────────────────────────────────────────────
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        rows = propertiesProvider?.invoke() ?: emptyList()
        val desired = (headerH + rows.size * rowH + laneH + presetRowH + dp(2f)).toInt()
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val height = when (hMode) {
            MeasureSpec.EXACTLY -> min(desired, hSize)
            MeasureSpec.AT_MOST -> min(desired, hSize)
            else -> desired
        }
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            max(height, (headerH + rowH + laneH + presetRowH).toInt())
        )
    }

    // ── Draw ───────────────────────────────────────────────────────────────────
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        hits.clear()
        val w = width.toFloat()

        // Header
        canvas.drawText("CONTROLES DE EFECTO", pad, dp(17f), titlePaint)
        if (layerName.isNotEmpty()) {
            canvas.drawText(layerName, pad, dp(33f), layerPaint)
        }
        // Close ✕ (top-right)
        val cx = w - pad - dp(9f)
        val cy = dp(20f)
        val r = dp(7f)
        closePaint.strokeWidth = dp(2f)
        canvas.drawLine(cx - r, cy - r, cx + r, cy + r, closePaint)
        canvas.drawLine(cx - r, cy + r, cx + r, cy - r, closePaint)
        hits.add(Hit(HIT_CLOSE, cx - dp(16f), 0f, w, headerH))
        canvas.drawLine(0f, headerH, w, headerH, sepPaint)

        // Property rows
        rows.forEachIndexed { i, p ->
            val top = headerH + i * rowH
            val bottom = top + rowH
            val midY = top + rowH / 2f
            val selected = p.internalName == selectedProperty

            if (selected) {
                selRowPaint.color = cRowSelected
                canvas.drawRect(0f, top, w, bottom, selRowPaint)
                accentFill.color = cAccent
                canvas.drawRect(0f, top, dp(3f), bottom, accentFill)
            }
            canvas.drawLine(0f, bottom, w, bottom, sepPaint)

            // Property name
            canvas.drawText(p.label, pad + dp(4f), midY + dp(5f), if (selected) propSelectedPaint else propPaint)
            hits.add(Hit(HIT_ROW, 0f, top, w - ctrlZone, bottom, p.internalName))

            // Value (AE scrubbing value)
            if (p.valueText.isNotEmpty()) {
                val vp = if (p.isValueScrubbbable) valueScrubPaint else valuePaint
                val vw = vp.measureText(p.valueText)
                val valueRight = w - ctrlZone - dp(10f)
                canvas.drawText(p.valueText, valueRight - vw, midY + dp(5f), vp)
                if (p.isValueScrubbbable) {
                    hits.add(Hit(HIT_VALUE, valueRight - vw - dp(10f), top, valueRight + dp(6f), bottom, p.internalName))
                }
            }

            // Stopwatch (keyframing enabled = has keyframes)
            val swX = w - ctrlZone + dp(10f)
            val swR = dp(6f)
            if (p.hasKeyframes) {
                accentFill.color = cAccent
                canvas.drawCircle(swX, midY, swR, accentFill)
            } else {
                canvas.drawCircle(swX, midY, swR, dimStroke)
            }
            // stopwatch stem
            canvas.drawLine(swX, midY - swR, swX, midY - swR - dp(4f), if (p.hasKeyframes) accentStroke else dimStroke)

            // Prev ◀
            val prevX = swX + dp(26f)
            drawArrow(canvas, prevX, midY, dp(5f), left = true, enabled = p.hasKeyframes)
            hits.add(Hit(HIT_PREV, prevX - dp(14f), top, prevX + dp(14f), bottom, p.internalName))

            // Diamond ◆ (add/remove keyframe at playhead)
            val diaX = prevX + dp(28f)
            drawDiamond(canvas, diaX, midY, dp(6.5f), filled = p.hasKeyframeAtPlayhead, enabled = true)
            hits.add(Hit(HIT_TOGGLE, diaX - dp(16f), top, diaX + dp(16f), bottom, p.internalName))

            // Next ▶
            val nextX = diaX + dp(28f)
            drawArrow(canvas, nextX, midY, dp(5f), left = false, enabled = p.hasKeyframes)
            hits.add(Hit(HIT_NEXT, nextX - dp(14f), top, nextX + dp(14f), bottom, p.internalName))
        }

        // Keyframe lane
        val laneTopY = laneTop
        val laneBotY = laneTopY + laneH
        if (laneBotY <= height) {
            canvas.drawRect(0f, laneTopY, w, laneBotY, laneBgPaint)
            canvas.drawLine(0f, laneTopY, w, laneTopY, sepPaint)

            val laneLeft = pad
            val laneRight = w - pad
            val laneW = laneRight - laneLeft
            val laneMid = laneTopY + laneH / 2f

            // time labels
            val small = dimPaint
            val total = clipDurationMs.coerceAtLeast(1L)
            canvas.drawText("0s", laneLeft, laneBotY - dp(4f), small)
            val endLabel = formatSeconds(total)
            val endW = small.measureText(endLabel)
            canvas.drawText(endLabel, laneRight - endW, laneBotY - dp(4f), small)

            // diamonds for the selected property
            val sel = rows.firstOrNull { it.internalName == selectedProperty }
            sel?.keyframeTimesMs?.forEach { t ->
                val fx = laneLeft + laneW * (t.toFloat() / total).coerceIn(0f, 1f)
                drawDiamond(canvas, fx, laneMid - dp(6f), dp(5f), filled = true, enabled = true)
            }

            // playhead
            val phX = laneLeft + laneW * playheadFraction
            accentFill.color = cAccent
            canvas.drawRect(phX - dp(1f), laneTopY + dp(4f), phX + dp(1f), laneBotY - dp(10f), accentFill)
            drawDiamond(canvas, phX, laneTopY + dp(6f), dp(4.5f), filled = true, enabled = true)

            hits.add(Hit(HIT_LANE, 0f, laneTopY, w, laneBotY))

            // ── Fila de presets (motion de un toque) ──
            val presetTop = laneBotY
            if (presetTop + presetRowH <= height) {
                val gap = dp(6f)
                val chipW = (w - pad * 2 - gap * (presets.size - 1)) / presets.size
                val chipH = presetRowH - dp(8f)
                val cy = presetTop + dp(4f)
                presets.forEachIndexed { i, name ->
                    val cx = pad + i * (chipW + gap)
                    chipRect.set(cx, cy, cx + chipW, cy + chipH)
                    canvas.drawRoundRect(chipRect, dp(6f), dp(6f), presetChipBg)
                    canvas.drawRoundRect(chipRect, dp(6f), dp(6f), presetChipStroke)
                    val tw = presetText.measureText(name)
                    canvas.drawText(name, cx + (chipW - tw) / 2f, cy + chipH / 2f + dp(3.5f), presetText)
                    hits.add(Hit(HIT_PRESET, cx, presetTop, cx + chipW, presetTop + presetRowH, name))
                }
            }
        }

        // Keep the playhead live during playback (loop stops automatically when GONE).
        if (visibility == VISIBLE && isAttachedToWindow) {
            postInvalidateDelayed(100)
        }
    }

    private fun formatSeconds(ms: Long): String {
        val s = ms / 1000.0
        return if (s >= 60f) {
            val m = (s / 60f).toInt()
            val rem = s - m * 60f
            "${m}m ${"%.0f".format(rem)}s"
        } else {
            "%.1fs".format(s)
        }
    }

    private fun drawDiamond(canvas: Canvas, cx: Float, cy: Float, r: Float, filled: Boolean, enabled: Boolean) {
        diamondPath.reset()
        diamondPath.moveTo(cx, cy - r)
        diamondPath.lineTo(cx + r, cy)
        diamondPath.lineTo(cx, cy + r)
        diamondPath.lineTo(cx - r, cy)
        diamondPath.close()
        if (filled && enabled) {
            accentFill.color = cAccent
            canvas.drawPath(diamondPath, accentFill)
        } else {
            canvas.drawPath(diamondPath, if (enabled) accentStroke else dimStroke)
        }
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, r: Float, left: Boolean, enabled: Boolean) {
        arrowPath.reset()
        if (left) {
            arrowPath.moveTo(cx + r * 0.6f, cy - r)
            arrowPath.lineTo(cx - r * 0.6f, cy)
            arrowPath.lineTo(cx + r * 0.6f, cy + r)
        } else {
            arrowPath.moveTo(cx - r * 0.6f, cy - r)
            arrowPath.lineTo(cx + r * 0.6f, cy)
            arrowPath.lineTo(cx - r * 0.6f, cy + r)
        }
        arrowPath.close()
        if (enabled) {
            accentFill.color = cAccent
            canvas.drawPath(arrowPath, accentFill)
        } else {
            dimPaint.color = cDim
            canvas.drawPath(arrowPath, dimPaint)
        }
    }

    // ── Touch ──────────────────────────────────────────────────────────────────
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitAt(event.x, event.y)
                parent?.requestDisallowInterceptTouchEvent(true)
                when (hit?.id) {
                    HIT_CLOSE -> { onClose?.invoke(); performHaptic() }
                    HIT_ROW -> {
                        if (hit.data != selectedProperty) {
                            selectedProperty = hit.data
                            onPropertySelected?.invoke(hit.data)
                            performHaptic()
                        }
                    }
                    HIT_TOGGLE -> { onToggleKeyframe?.invoke(); performHaptic(HapticFeedbackConstants.VIRTUAL_KEY) }
                    HIT_PREV -> { onPrevKeyframe?.invoke(); performHaptic() }
                    HIT_NEXT -> { onNextKeyframe?.invoke(); performHaptic() }
                    HIT_VALUE -> {
                        isScrubbing = true
                        scrubLastX = event.x
                        scrubAccum = 0f
                    }
                    HIT_LANE -> {
                        isLaneScrubbing = true
                        seekLane(event.x)
                    }
                    HIT_PRESET -> {
                        onPreset?.invoke(hit.data)
                        performHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isScrubbing) {
                    val dx = event.x - scrubLastX
                    scrubLastX = event.x
                    scrubAccum += dx
                    if (abs(scrubAccum) >= dp(6f)) {
                        onValueScrub?.invoke(scrubAccum)
                        scrubAccum = 0f
                    }
                } else if (isLaneScrubbing) {
                    seekLane(event.x)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isScrubbing = false
                isLaneScrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun seekLane(x: Float) {
        val laneLeft = pad
        val laneW = (width - pad - pad).coerceAtLeast(1f)
        val frac = ((x - laneLeft) / laneW).coerceIn(0f, 1f)
        playheadFraction = frac
        onSeekFraction?.invoke(frac)
        invalidate()
    }

    private fun hitAt(x: Float, y: Float): Hit? {
        // last drawn (topmost) wins
        for (i in hits.indices.reversed()) {
            val h = hits[i]
            if (x >= h.l && x <= h.r && y >= h.t && y <= h.b) return h
        }
        return null
    }

    private fun performHaptic(constant: Int = HapticFeedbackConstants.CLOCK_TICK) {
        try {
            performHapticFeedback(constant)
        } catch (e: Exception) {
            // haptics are best-effort
        }
    }

    /** Refresh data snapshot and repaint (call after edits from the host). */
    fun refresh() {
        rows = propertiesProvider?.invoke() ?: rows
        invalidate()
    }
}
