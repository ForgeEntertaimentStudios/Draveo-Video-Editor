package com.forgeentertainment.draveo.timeline

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Timeline profesional de DRAVEO, dibujada en Canvas sobre el estado del motor
 * nativo ([NativeTimeline.snapshot]).
 *
 * Rediseño premium (grafito industrial + amarillo DRAVEO):
 * - Regla temporal con marcas mayores y subdivisiones adaptativas; tocar o
 *   arrastrar sobre ella mueve el cabezal (seek real).
 * - Cabezal amarillo con marcador superior, dibujado por encima de las pistas.
 * - Columna de controles por pista: expandir/contraer, bloquear y ocultar
 *   (vídeo/texto) o silenciar (audio). Todos con función real sobre los gestos.
 * - Clips de vídeo con tira fílmica anclada al source (recortar no rompe el
 *   contenido), borde de selección amarillo con asas y duración visible.
 * - Clips de audio en tonos violeta con silueta de forma de onda anclada al
 *   source, conservando las 4 formas por tipo (bisel/cápsula/angular/onda).
 * - Modo cuchilla: toque único corta el clip bajo el dedo.
 *
 * Los comandos (cortar, mover, trim) viajan como identificadores + micro-
 * segundos al modelo en C; nada pesado cruza el JNI.
 */
class TimelineProView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        /** Un clip fue seleccionado (o deseleccionado con null). */
        fun onClipSelected(clip: NativeClip?)
        /** El usuario tocó o arrastró la regla: pedir seek a ms. */
        fun onSeekRequested(ms: Long)
    }

    private var engine: NativeTimeline? = null
    private var snap: TimelineSnapshot = TimelineSnapshot(0, listOf("V2", "V1", "T1", "A1", "A2", "M1"), emptyList(), emptyList())
    var listener: Listener? = null

    /** Modo cuchilla: un toque corta el clip bajo el dedo. */
    var razorMode = false
        set(value) {
            field = value
            if (!value) razorHintUs = -1L
            invalidate()
        }
    private var razorHintUs = -1L

    // ── Estado de pistas (por nombre, sobrevive a re-seeds) ──────────────────
    private val lockedTracks = HashSet<String>()
    private val hiddenTracks = HashSet<String>()   // vídeo/texto: ocultar
    private val mutedTracks = HashSet<String>()    // audio: silenciar
    private val expandedTracks = HashSet<String>() // altura expandida

    // Zoom / scroll (unidades: µs por píxel inverso)
    private var pxPerSecond = 60f
    private var scrollUs = 0L
    private val minPxPerSecond = 8f
    private val maxPxPerSecond = 400f

    private var selectedClipId = -1L
    private var dragging = false
    private var dragMode = DRAG_NONE
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragStartScrollUs = 0L
    private var dragClipStartUs = 0L
    private var dragLastTrack = -1
    private var scrubbing = false
    private var rulerStepUs = 1_000_000L

    /** Movimiento de clip armado por pulsación larga (evita arrastres accidentales). */
    private var moveArmed = false

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    // ── Geometría premium ─────────────────────────────────────────────────────
    private val rulerH = dp(26f)
    private val laneVideoH = dp(36f)
    private val laneAudioH = dp(30f)
    private val laneMarkerH = dp(18f)
    private val controlsW = dp(58f)

    private fun trackNameAt(i: Int): String = snap.trackNames.getOrElse(i) { "?" }
    private fun isAudioLane(i: Int): Boolean = i >= 3
    private fun isMarkerLane(i: Int): Boolean = i >= 5

    private fun laneHeightAt(i: Int): Float {
        val base = when {
            isMarkerLane(i) -> laneMarkerH
            isAudioLane(i) -> laneAudioH
            else -> laneVideoH
        }
        return if (expandedTracks.contains(trackNameAt(i))) base * 1.45f else base
    }

    private fun laneTop(index: Int): Float {
        var y = rulerH
        for (i in 0 until index) y += laneHeightAt(i)
        return y
    }

    private fun laneHeight(index: Int): Float = laneHeightAt(index)

    private fun trackAt(y: Float): Int {
        for (i in snap.trackNames.indices) {
            val t = laneTop(i)
            if (y >= t && y < t + laneHeightAt(i)) return i
        }
        return -1
    }

    private fun usPerPx(): Float = 1_000_000f / pxPerSecond
    private fun usToPx(us: Long): Float = (us - scrollUs) / usPerPx()
    private fun pxToUs(px: Float): Long = scrollUs + (px * usPerPx()).toLong()

    // ── Paleta grafito industrial ─────────────────────────────────────────────
    private val bgPaint = Paint().apply { color = Color.parseColor("#0B0C0F") }
    private val lanePaint = Paint().apply { color = Color.parseColor("#101216") }
    private val laneAltPaint = Paint().apply { color = Color.parseColor("#0D0F13") }
    private val laneEdgePaint = Paint().apply { color = Color.parseColor("#1C2026"); strokeWidth = dp(1f) }
    private val rulerBg = Paint().apply { color = Color.parseColor("#0D0F13") }
    private val rulerBaseline = Paint().apply { color = Color.parseColor("#2A2F36"); strokeWidth = dp(1f) }
    private val tickPaint = Paint().apply { color = Color.parseColor("#333A44"); strokeWidth = dp(1f) }
    private val tickMajor = Paint().apply { color = Color.parseColor("#5A6270"); strokeWidth = dp(1.2f) }
    private val rulerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A6ADBA")
        textSize = dp(9f)
        typeface = Typeface.MONOSPACE
    }
    private val controlsBg = Paint().apply { color = Color.parseColor("#14171C") }
    private val controlsEdge = Paint().apply { color = Color.parseColor("#262B33"); strokeWidth = dp(1f) }
    private val controlCellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1B1F26") }
    private val controlCellSelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600"); style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
    }
    private val controlIconOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600"); style = Paint.Style.STROKE; strokeWidth = dp(1.6f); strokeCap = Paint.Cap.ROUND
    }
    private val controlIconOff = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6B7280"); style = Paint.Style.STROKE; strokeWidth = dp(1.6f); strokeCap = Paint.Cap.ROUND
    }
    private val controlIconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#6B7280") }
    private val laneLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C9CFD8")
        textSize = dp(9f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val laneLabelSel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600")
        textSize = dp(9f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    // Bases de clip (vídeo/overlay) + franja de identificación
    private val videoBase = Paint().apply { color = Color.parseColor("#1F242B") }
    private val videoStripe = Paint().apply { color = Color.parseColor("#4A5568") }
    private val filmSep = Paint().apply { color = Color.parseColor("#12151A"); strokeWidth = dp(1f) }
    private val filmAlt = Paint().apply { color = Color.parseColor("#FFFFFF08") }
    private val imageBase = Paint().apply { color = Color.parseColor("#14262B") }
    private val imageStripe = Paint().apply { color = Color.parseColor("#2E8FA3") }
    private val textBase = Paint().apply { color = Color.parseColor("#2A2114") }
    private val textStripe = Paint().apply { color = Color.parseColor("#C79A3A") }
    private val overlayDiag = Paint().apply { color = Color.parseColor("#FFFFFF0A"); strokeWidth = dp(1f) }

    // Audio: familia violeta (música/voz/efectos/ambiente) + forma de onda
    private val audioMusicBase = Paint().apply { color = Color.parseColor("#241A40") }
    private val audioMusicStripe = Paint().apply { color = Color.parseColor("#6D28D9") }
    private val audioVoiceBase = Paint().apply { color = Color.parseColor("#1B1D3E") }
    private val audioVoiceStripe = Paint().apply { color = Color.parseColor("#4F46E5") }
    private val audioSfxBase = Paint().apply { color = Color.parseColor("#251C44") }
    private val audioSfxStripe = Paint().apply { color = Color.parseColor("#8B5CF6") }
    private val audioAmbientBase = Paint().apply { color = Color.parseColor("#2A2148") }
    private val audioAmbientStripe = Paint().apply { color = Color.parseColor("#A78BFA") }
    private val wavePaint = Paint().apply { color = Color.parseColor("#C4B5FD"); strokeWidth = dp(1.4f) }

    private val clipBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00000088")
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val clipEdgeHi = Paint().apply { color = Color.parseColor("#FFFFFF14"); strokeWidth = dp(1f) }
    private val selectedBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD600") }
    private val lockedOverlay = Paint().apply { color = Color.parseColor("#0B0C0F99") }
    private val playheadPaint = Paint().apply {
        color = Color.parseColor("#FFD600")
        strokeWidth = dp(1.8f)
    }
    private val playheadHead = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600")
    }
    private val markerPaint = Paint().apply {
        color = Color.parseColor("#E0A83C")
        strokeWidth = dp(1.2f)
    }
    private val markerTick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD600") }
    private val kfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD600") }
    private val clipStripe = Paint()
    private val clipText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E8EAEE")
        textSize = dp(8f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val clipDurText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B9BFC9")
        textSize = dp(7.5f)
        typeface = Typeface.MONOSPACE
    }
    private val razorLine = Paint().apply {
        color = Color.parseColor("#80FFD600")
        strokeWidth = dp(1f)
    }
    private val headPath = Path()
    private val kfPath = Path()
    private val tmpRect = RectF()

    // ── API ───────────────────────────────────────────────────────────────────
    fun bind(engine: NativeTimeline) {
        this.engine = engine
        onSnapshot(engine.snapshot.value)
        if (visibility == VISIBLE) postInvalidateDelayed(80)
    }

    /** Actualiza el estado dibujado (llamar cuando cambie el snapshot nativo). */
    fun onSnapshot(s: TimelineSnapshot) {
        snap = s
        // seguimiento del cabezal: auto-scroll cuando sale del área visible
        val px = usToPx(s.playheadUs)
        if (px < controlsW || px > width * 0.92f) {
            val backUs = ((width * 0.15f) * usPerPx()).toLong()
            scrollUs = (s.playheadUs - backUs).coerceAtLeast(0L)
        }
        invalidate()
    }

    fun zoomBy(factor: Float, focusX: Float) {
        val before = scrollUs + (max(0f, focusX - controlsW) * usPerPx()).toLong()
        pxPerSecond = (pxPerSecond * factor).coerceIn(minPxPerSecond, maxPxPerSecond)
        scrollUs = max(0L, before - (max(0f, focusX - controlsW) * usPerPx()).toLong())
        invalidate()
    }

    /** Ajusta el zoom para que la secuencia completa quepa en el área visible. */
    fun fitZoom(durationUs: Long) {
        val availPx = (width - controlsW).coerceAtLeast(dp(60f))
        val secs = (durationUs.coerceAtLeast(1L)) / 1_000_000f
        pxPerSecond = (availPx / secs).coerceIn(minPxPerSecond, maxPxPerSecond)
        scrollUs = 0L
        invalidate()
    }

    fun getSelectedClip(): NativeClip? = snap.clips.firstOrNull { it.id == selectedClipId }

    fun clearSelection() {
        val had = selectedClipId != -1L
        selectedClipId = -1L
        invalidate()
        if (had) listener?.onClipSelected(null)
    }

    /**
     * Ondulación nativa: cierra el hueco desplazando a la izquierda los clips
     * de la pista que empiezan en o después de [fromUs].
     */
    fun closeGap(trackIndex: Int, fromUs: Long, gapUs: Long) {
        val e = engine ?: return
        if (gapUs <= 0L) return
        snap.clips
            .filter { it.trackIndex == trackIndex && it.startUs >= fromUs }
            .sortedBy { it.startUs }
            .forEach { e.moveClip(it.id, it.trackIndex, max(0L, it.startUs - gapUs)) }
        invalidate()
    }

    // ── Draw ──────────────────────────────────────────────────────────────────
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // ── Carriles ──
        snap.trackNames.forEachIndexed { i, _ ->
            val top = laneTop(i)
            val bottom = top + laneHeightAt(i)
            canvas.drawRect(controlsW, top, w, bottom, if (i % 2 == 0) lanePaint else laneAltPaint)
            canvas.drawLine(controlsW, top, w, top, laneEdgePaint)
        }
        canvas.drawLine(controlsW, h - dp(1f), w, h - dp(1f), laneEdgePaint)

        // ── Regla ──
        drawRuler(canvas, w, h)

        // ── Clips ──
        snap.clips.forEach { c ->
            if (hiddenTracks.contains(trackNameAt(c.trackIndex))) return@forEach
            drawClip(canvas, c)
        }

        // ── Marcadores (línea tenue + tick amarillo en el carril M1) ──
        val lastIdx = snap.trackNames.size - 1
        val markerTop = laneTop(lastIdx)
        val markerBottom = markerTop + laneHeightAt(lastIdx)
        snap.markers.forEach { (us, _) ->
            val x = usToPx(us)
            if (x >= controlsW && x <= w) {
                canvas.drawLine(x, rulerH, x, h, markerPaint)
                canvas.drawRect(x - dp(1.5f), markerTop + dp(2f), x + dp(1.5f), markerBottom - dp(2f), markerTick)
            }
        }

        // ── Columna de controles de pista ──
        drawControlsColumn(canvas, h)

        // ── Guía del modo cuchilla ──
        if (razorMode && razorHintUs >= 0) {
            val x = usToPx(razorHintUs)
            if (x >= controlsW && x <= w) {
                canvas.drawLine(x, rulerH, x, h, razorLine)
            }
        }

        // ── Cabezal (por encima de todo) ──
        val px = usToPx(snap.playheadUs)
        if (px >= controlsW - dp(2f) && px <= w) {
            headPath.reset()
            val flagW = dp(5f)
            val flagH = dp(9f)
            headPath.moveTo(px - flagW, 0f)
            headPath.lineTo(px + flagW, 0f)
            headPath.lineTo(px + flagW, flagH * 0.45f)
            headPath.lineTo(px, flagH)
            headPath.lineTo(px - flagW, flagH * 0.45f)
            headPath.close()
            canvas.drawPath(headPath, playheadHead)
            canvas.drawLine(px, flagH * 0.8f, px, h, playheadPaint)
        }

        if (visibility == VISIBLE && isAttachedToWindow) postInvalidateDelayed(100)
    }

    private fun drawRuler(canvas: Canvas, w: Float, h: Float) {
        canvas.drawRect(0f, 0f, w, rulerH, rulerBg)
        val upp = usPerPx()
        val steps = longArrayOf(
            100_000L, 250_000L, 500_000L, 1_000_000L, 2_000_000L,
            5_000_000L, 10_000_000L, 15_000_000L, 30_000_000L, 60_000_000L, 120_000_000L, 300_000_000L
        )
        var step = steps.last()
        for (cand in steps) {
            if (cand / upp >= dp(64f)) { step = cand; break }
        }
        rulerStepUs = step
        val minorStep = step / 4L
        val showMinor = minorStep / upp >= dp(7f)

        // baseline
        canvas.drawLine(controlsW, rulerH - dp(0.5f), w, rulerH - dp(0.5f), rulerBaseline)

        var t = (scrollUs / minorStep) * minorStep
        if (t < 0) t = 0
        while (t <= scrollUs + w * upp) {
            val x = usToPx(t)
            if (x >= controlsW) {
                val major = t % step == 0L
                if (major) {
                    canvas.drawLine(x, rulerH - dp(11f), x, rulerH - dp(1f), tickMajor)
                    canvas.drawText(formatRuler(t), x + dp(4f), rulerH - dp(13f), rulerText)
                } else if (showMinor) {
                    canvas.drawLine(x, rulerH - dp(5f), x, rulerH - dp(1f), tickPaint)
                }
            }
            t += minorStep
        }
        // separador con la zona de controles
        canvas.drawLine(controlsW - dp(0.5f), 0f, controlsW - dp(0.5f), h, controlsEdge)
    }

    private fun formatRuler(us: Long): String {
        val totalSec = us / 1_000_000L
        val s = totalSec % 60
        val m = totalSec / 60 % 60
        val hh = totalSec / 3600
        return if (hh > 0) String.format(Locale.US, "%d:%02d:%02d", hh, m, s)
        else if (rulerStepUs < 1_000_000L) {
            val frac = (us % 1_000_000L) / 100_000L
            String.format(Locale.US, "%d:%02d.%d", m, s, frac)
        } else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun drawControlsColumn(canvas: Canvas, h: Float) {
        canvas.drawRect(0f, 0f, controlsW, h, controlsBg)
        snap.trackNames.forEachIndexed { i, name ->
            val top = laneTop(i)
            val bottom = top + laneHeightAt(i)
            val isSel = snap.clips.any { it.id == selectedClipId && it.trackIndex == i }
            val nameRight = dp(26f)

            // celda del nombre (tap = expandir/contraer)
            tmpRect.set(dp(3f), top + dp(2f), nameRight, bottom - dp(2f))
            canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), controlCellPaint)
            if (isSel) canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), controlCellSelStroke)
            val labelPaint = if (isSel) laneLabelSel else laneLabel
            val shown = if (hiddenTracks.contains(name)) "$name·" else name
            canvas.drawText(shown, dp(5.5f), (top + bottom) / 2f + dp(3f), labelPaint)
            // chevron de expansión
            val chX = nameRight - dp(4.5f)
            val chY = (top + bottom) / 2f
            val chev = Paint(controlIconOff)
            chev.strokeWidth = dp(1.4f)
            if (expandedTracks.contains(name)) {
                canvas.drawLine(chX - dp(2.2f), chY + dp(1.5f), chX, chY - dp(1.5f), chev)
                canvas.drawLine(chX, chY - dp(1.5f), chX + dp(2.2f), chY + dp(1.5f), chev)
            } else {
                canvas.drawLine(chX - dp(2.2f), chY - dp(1.5f), chX, chY + dp(1.5f), chev)
                canvas.drawLine(chX, chY + dp(1.5f), chX + dp(2.2f), chY - dp(1.5f), chev)
            }

            if (!isMarkerLane(i)) {
                val midY = (top + bottom) / 2f
                // candado
                drawLockIcon(canvas, dp(33f), midY, lockedTracks.contains(name))
                // ojo (vídeo/texto) o altavoz (audio)
                if (isAudioLane(i)) {
                    drawSpeakerIcon(canvas, dp(48f), midY, mutedTracks.contains(name))
                } else {
                    drawEyeIcon(canvas, dp(48f), midY, hiddenTracks.contains(name))
                }
            }
        }
        canvas.drawLine(controlsW - dp(0.5f), 0f, controlsW - dp(0.5f), h, controlsEdge)
    }

    private fun drawLockIcon(canvas: Canvas, cx: Float, cy: Float, locked: Boolean) {
        val p = if (locked) controlIconOn else controlIconOff
        val bodyW = dp(7f)
        val bodyH = dp(5.5f)
        tmpRect.set(cx - bodyW / 2f, cy, cx + bodyW / 2f, cy + bodyH)
        canvas.drawRoundRect(tmpRect, dp(1.2f), dp(1.2f), p)
        if (locked) {
            canvas.drawArc(cx - dp(2.6f), cy - dp(5.4f), cx + dp(2.6f), cy + dp(0.8f), 180f, 180f, false, p)
        } else {
            canvas.drawArc(cx - dp(2.6f), cy - dp(5.4f), cx + dp(2.6f), cy + dp(0.8f), 250f, 130f, false, p)
        }
    }

    private fun drawEyeIcon(canvas: Canvas, cx: Float, cy: Float, hidden: Boolean) {
        val p = if (hidden) controlIconOn else controlIconOff
        canvas.drawArc(cx - dp(4.6f), cy - dp(3.4f), cx + dp(4.6f), cy + dp(3.4f), 0f, 180f, false, p)
        canvas.drawArc(cx - dp(4.6f), cy - dp(3.4f), cx + dp(4.6f), cy + dp(3.4f), 180f, 180f, false, p)
        if (hidden) {
            canvas.drawCircle(cx, cy, dp(1.1f), controlIconFill)
            canvas.drawLine(cx - dp(4.4f), cy + dp(3.2f), cx + dp(4.4f), cy - dp(3.2f), p)
        } else {
            canvas.drawCircle(cx, cy, dp(1.3f), controlIconFill)
        }
    }

    private fun drawSpeakerIcon(canvas: Canvas, cx: Float, cy: Float, muted: Boolean) {
        val p = if (muted) controlIconOn else controlIconOff
        val sp = Path()
        sp.moveTo(cx - dp(4.6f), cy - dp(1.8f))
        sp.lineTo(cx - dp(2f), cy - dp(1.8f))
        sp.lineTo(cx + dp(0.6f), cy - dp(4.2f))
        sp.lineTo(cx + dp(0.6f), cy + dp(4.2f))
        sp.lineTo(cx - dp(2f), cy + dp(1.8f))
        sp.lineTo(cx - dp(4.6f), cy + dp(1.8f))
        sp.close()
        if (muted) {
            canvas.drawPath(sp, controlIconFill)
            canvas.drawLine(cx + dp(2.2f), cy - dp(2.4f), cx + dp(5.4f), cy + dp(2.4f), p)
            canvas.drawLine(cx + dp(5.4f), cy - dp(2.4f), cx + dp(2.2f), cy + dp(2.4f), p)
        } else {
            canvas.drawPath(sp, p)
            canvas.drawArc(cx + dp(1.4f), cy - dp(2.6f), cx + dp(4.6f), cy + dp(2.6f), -55f, 110f, false, p)
        }
    }

    private fun clipBase(c: NativeClip): Paint = when (c.kind) {
        1 -> imageBase
        2 -> textBase
        3 -> audioMusicBase
        4 -> audioVoiceBase
        5 -> audioSfxBase
        6 -> audioAmbientBase
        else -> videoBase
    }

    private fun stripeColorFor(c: NativeClip): Int = when (c.kind) {
        1 -> imageStripe.color
        2 -> textStripe.color
        3 -> audioMusicStripe.color
        4 -> audioVoiceStripe.color
        5 -> audioSfxStripe.color
        6 -> audioAmbientStripe.color
        else -> videoStripe.color
    }

    private fun clipLenUs(c: NativeClip): Long {
        val len = c.outUs - c.inUs
        return if (c.speedPermille > 0) len * 1000 / c.speedPermille else len
    }

    private fun clipLabel(c: NativeClip): String = when (c.kind) {
        1 -> "Imagen"
        2 -> "Texto"
        3 -> "Música"
        4 -> "Voz"
        5 -> "Efecto"
        6 -> "Ambiente"
        else -> "Video"
    }

    private fun formatDur(us: Long): String {
        val totalSec = us / 1_000_000L
        val frac = (us % 1_000_000L) / 100_000L
        return if (totalSec < 60 && rulerStepUs < 5_000_000L) {
            String.format(Locale.US, "%d.%ds", totalSec, frac)
        } else {
            val s = totalSec % 60
            val m = totalSec / 60
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    /**
     * Silueta del clip de audio según su tipo:
     * - Música (3): bordes biselados, esquinas diagonales.
     * - Voz (4): cápsula redondeada.
     * - Efectos (5): corte angular agresivo.
     * - Ambiente (6): bordes curvos y ondulados.
     */
    private fun audioShapePath(c: NativeClip, l: Float, t: Float, r: Float, b: Float): Path {
        val p = Path()
        val hgt = b - t
        when (c.kind) {
            4 -> p.addRoundRect(l, t, r, b, hgt / 2f, hgt / 2f, Path.Direction.CW)
            5 -> {
                val ch = dp(13f)
                p.moveTo(l + ch, t)
                p.lineTo(r, t)
                p.lineTo(r, b)
                p.lineTo(l + ch, b)
                p.close()
            }
            6 -> {
                val mid = (t + b) / 2f
                val waves = 5
                val step = (r - l) / waves
                p.moveTo(l, mid)
                var x = l
                var up = true
                while (x < r) {
                    val nx = min(r, x + step)
                    if (up) p.quadTo((x + nx) / 2f, t, nx, mid)
                    else p.quadTo((x + nx) / 2f, b, nx, mid)
                    up = !up
                    x = nx
                }
                p.close()
            }
            else -> {
                val ch = dp(7f)
                p.moveTo(l + ch, t)
                p.lineTo(r - ch, t)
                p.lineTo(r, t + ch)
                p.lineTo(r, b - ch)
                p.lineTo(r - ch, b)
                p.lineTo(l + ch, b)
                p.lineTo(l, b - ch)
                p.lineTo(l, t + ch)
                p.close()
            }
        }
        return p
    }

    private fun drawClip(canvas: Canvas, c: NativeClip) {
        val track = c.trackIndex
        if (track < 0 || track >= snap.trackNames.size) return
        val top = laneTop(track) + dp(2.5f)
        val bottom = laneTop(track) + laneHeightAt(track) - dp(2.5f)
        var l = usToPx(c.startUs)
        val r = usToPx(c.startUs + clipLenUs(c))
        if (r < controlsW || l > width) return
        if (l < controlsW) l = controlsW
        val wpx = r - l
        if (wpx < dp(2f)) return
        val muted = isAudioLane(track) && mutedTracks.contains(trackNameAt(track))

        val isAudio = c.kind >= 3
        val shape: Path? = if (isAudio) audioShapePath(c, l, top, r, bottom) else null

        // base
        if (isAudio) {
            canvas.drawPath(shape!!, clipBase(c))
            canvas.save()
            canvas.clipPath(shape)
        } else {
            tmpRect.set(l, top, r, bottom)
            canvas.drawRoundRect(tmpRect, dp(3.5f), dp(3.5f), clipBase(c))
            canvas.save()
            canvas.clipRect(l, top, r, bottom)
        }

        // Contenido anclado al source: recortar desliza, no rompe.
        if (c.kind == 0) {
            // tira fílmica: marcos de 0.5s anclados al in del source
            val frameUs = 500_000L
            val frameW = max(dp(12f), frameUs / usPerPx())
            var fx = l - ((c.inUs % frameUs) / usPerPx().toFloat()) % frameW
            var idx = 0
            while (fx < r) {
                if (fx > l) canvas.drawLine(fx, top, fx, bottom, filmSep)
                if (idx % 2 == 0 && fx + frameW > l) {
                    val fl = max(l, fx)
                    val fr = min(r, fx + frameW)
                    canvas.drawRect(fl, top, fr, bottom, filmAlt)
                }
                idx++
                fx += frameW
            }
        } else if (isAudio) {
            // forma de onda anclada al source
            var x = l + dp(1.5f)
            val cy = (top + bottom) / 2f
            while (x < r - dp(1f)) {
                val srcUs = c.inUs + ((x - l) * usPerPx()).toLong()
                val amp = waveAmp(srcUs, c.id)
                val half = (bottom - top) * 0.38f * amp
                canvas.drawLine(x, cy - half, x, cy + half, wavePaint)
                x += dp(3f)
            }
        } else {
            // imagen/texto: textura diagonal sutil anclada al source
            val anchor = (c.inUs / usPerPx()) % dp(10f)
            var x = l - anchor
            while (x < r) {
                canvas.drawLine(x, bottom, x + (bottom - top), top, overlayDiag)
                x += dp(10f)
            }
        }
        canvas.restore()

        // franja de identificación (arriba)
        clipStripe.color = stripeColorFor(c)
        if (isAudio) {
            canvas.save()
            canvas.clipPath(shape!!)
            canvas.drawRect(l, top, r, top + dp(3.5f), clipStripe)
            canvas.restore()
        } else {
            canvas.save()
            canvas.clipRect(l, top, r, bottom)
            canvas.drawRect(l, top, r, top + dp(3.5f), clipStripe)
            canvas.restore()
        }

        // contorno
        if (isAudio) {
            canvas.drawPath(shape!!, clipBorder)
        } else {
            tmpRect.set(l, top, r, bottom)
            canvas.drawRoundRect(tmpRect, dp(3.5f), dp(3.5f), clipBorder)
            canvas.drawLine(l + dp(2f), top + dp(0.5f), r - dp(2f), top + dp(0.5f), clipEdgeHi)
        }

        // etiqueta + duración
        if (wpx > dp(34f)) {
            val ty = top + dp(3.5f) + dp(8.5f)
            canvas.drawText(clipLabel(c), l + dp(3.5f), ty, clipText)
            if (wpx > dp(62f)) {
                val dur = formatDur(clipLenUs(c))
                val tw = clipDurText.measureText(dur)
                if (l + wpx - dp(3f) - tw > l + dp(30f)) {
                    canvas.drawText(dur, l + wpx - dp(3f) - tw, ty, clipDurText)
                }
            }
        }

        // keyframes
        c.keyframes.forEach { kf ->
            val kx = usToPx(c.startUs + kf.relTimeUs)
            if (kx >= l && kx <= r) {
                val ky = bottom - dp(4.5f)
                kfPath.reset()
                kfPath.moveTo(kx, ky - dp(2.6f))
                kfPath.lineTo(kx + dp(2.6f), ky)
                kfPath.lineTo(kx, ky + dp(2.6f))
                kfPath.lineTo(kx - dp(2.6f), ky)
                kfPath.close()
                canvas.drawPath(kfPath, kfPaint)
            }
        }

        // silenciado / bloqueado
        val locked = lockedTracks.contains(trackNameAt(track))
        if (muted || locked) {
            if (isAudio) {
                canvas.save()
                canvas.clipPath(shape!!)
                canvas.drawRect(l, top, r, bottom, lockedOverlay)
                canvas.restore()
            } else {
                canvas.drawRect(l, top, r, bottom, lockedOverlay)
            }
            if (muted) canvas.drawText("M", l + dp(3.5f), bottom - dp(3f), kfPaint)
        }

        // selección
        if (c.id == selectedClipId) {
            tmpRect.set(l + dp(1f), top + dp(1f), r - dp(1f), bottom - dp(1f))
            if (isAudio) canvas.drawPath(shape!!, selectedBorder)
            else canvas.drawRoundRect(tmpRect, dp(3.5f), dp(3.5f), selectedBorder)
            // asas de recorte
            val hs = dp(3.5f)
            val cy = (top + bottom) / 2f
            canvas.drawRect(l + dp(0.5f), cy - hs, l + dp(0.5f) + hs, cy + hs, handlePaint)
            canvas.drawRect(r - dp(0.5f) - hs, cy - hs, r - dp(0.5f), cy + hs, handlePaint)
        }
    }

    /** Ruido determinista anclado al source para la silueta de onda. */
    private fun waveAmp(srcUs: Long, id: Long): Float {
        var x = srcUs / 24_000L + id * 31L
        x = x * -7_034_646_901_234_567_891L + 2_849_305_044_321_567L
        val r = ((x ushr 33).toInt() and 0xFFFF) / 65535f
        val slow = abs(sin(srcUs / 850_000.0 + id.toDouble() * 0.7)).toFloat()
        return 0.22f + 0.78f * r * (0.45f + 0.55f * slow)
    }

    // ── Gestos ────────────────────────────────────────────────────────────────
    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomBy(detector.scaleFactor, detector.focusX)
                return true
            }
        }
    )

    private fun cutAt(track: Int, posUs: Long): Boolean {
        val e = engine ?: return false
        if (track < 0) return false
        val tn = trackNameAt(track)
        if (lockedTracks.contains(tn) || hiddenTracks.contains(tn)) return false
        val target = snap.clips.lastOrNull {
            it.trackIndex == track && posUs >= it.startUs && posUs <= it.startUs + clipLenUs(it)
        } ?: return false
        // no cortar en los extremos
        if (posUs <= target.startUs + 20_000L || posUs >= target.startUs + clipLenUs(target) - 20_000L) return false
        val ok = e.cut(track, posUs)
        if (ok) {
            razorHintUs = posUs
            performHaptic()
            invalidate()
        }
        return ok
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (razorMode && e.x >= controlsW && e.y >= rulerH) {
                    cutAt(trackAt(e.y), pxToUs(e.x))
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                // doble toque = corte a cuchilla en ese punto (comportamiento original)
                if (e.x >= controlsW && e.y >= rulerH) {
                    cutAt(trackAt(e.y), pxToUs(e.x))
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                // pulsación larga sobre un clip: armar su movimiento
                if (e.x < controlsW || e.y < rulerH) return
                val track = trackAt(e.y)
                if (track < 0) return
                val tn = trackNameAt(track)
                if (lockedTracks.contains(tn) || hiddenTracks.contains(tn)) return
                val posUs = pxToUs(e.x)
                val hit = snap.clips.lastOrNull {
                    it.trackIndex == track && posUs >= it.startUs && posUs <= it.startUs + clipLenUs(it)
                } ?: return
                selectedClipId = hit.id
                moveArmed = true
                dragStartX = e.x
                dragStartY = e.y
                dragClipStartUs = hit.startUs
                dragLastTrack = hit.trackIndex
                try {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } catch (t: Throwable) {
                    // best effort
                }
                listener?.onClipSelected(hit)
                invalidate()
            }

            override fun onScroll(
                e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float
            ): Boolean {
                return true
            }
        }
    )

    /** true si el toque cae en la columna de controles (siempre consumido). */
    private fun handleControlsTap(x: Float, y: Float): Boolean {
        val lane = trackAt(y)
        if (lane < 0 || lane >= snap.trackNames.size) return true
        val name = trackNameAt(lane)
        if (x <= dp(26f)) {
            // expandir / contraer pista
            if (expandedTracks.contains(name)) expandedTracks.remove(name) else expandedTracks.add(name)
            performHaptic()
            invalidate()
            return true
        }
        if (isMarkerLane(lane)) return true
        if (x <= dp(40f)) {
            // bloquear / desbloquear
            if (lockedTracks.contains(name)) lockedTracks.remove(name) else lockedTracks.add(name)
            performHaptic()
            invalidate()
            return true
        }
        // ojo (vídeo/texto) o altavoz (audio)
        if (isAudioLane(lane)) {
            if (mutedTracks.contains(name)) mutedTracks.remove(name) else mutedTracks.add(name)
        } else {
            if (hiddenTracks.contains(name)) {
                hiddenTracks.remove(name)
            } else {
                hiddenTracks.add(name)
                // clips ocultos no pueden seguir seleccionados
                if (snap.clips.any { it.id == selectedClipId && it.trackIndex == lane }) {
                    clearSelection()
                }
            }
        }
        performHaptic()
        invalidate()
        return true
    }

    private fun performHaptic() {
        try {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } catch (t: Throwable) {
            // best effort
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) {
            dragging = false
            return true
        }
        val engine = engine
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 1) columna de controles
                if (event.x < controlsW) {
                    handleControlsTap(event.x, event.y)
                    return true
                }
                // 2) regla = scrub de cabezal (seek real)
                if (event.y < rulerH) {
                    scrubbing = true
                    dragging = true
                    dragMode = DRAG_SCRUB
                    parent?.requestDisallowInterceptTouchEvent(true)
                    listener?.onSeekRequested((pxToUs(event.x) / 1000L).coerceAtLeast(0L))
                    return true
                }
                dragging = true
                dragMode = DRAG_NONE
                dragStartX = event.x
                dragStartY = event.y
                dragStartScrollUs = scrollUs
                // Solo las asas de los extremos recortan; el cuerpo queda para
                // paneo (mover un clip = pulsación larga, estilo CapCut).
                val sel = snap.clips.firstOrNull { it.id == selectedClipId }
                if (sel != null && !lockedTracks.contains(trackNameAt(sel.trackIndex)) && !moveArmed) {
                    val left = usToPx(sel.startUs)
                    val right = usToPx(sel.startUs + clipLenUs(sel))
                    when {
                        abs(event.x - left) <= dp(10f) -> dragMode = DRAG_TRIM_START
                        abs(event.x - right) <= dp(10f) -> dragMode = DRAG_TRIM_END
                    }
                    if (dragMode != DRAG_NONE) {
                        dragClipStartUs = sel.startUs
                        dragLastTrack = sel.trackIndex
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return true
                if (dragMode == DRAG_SCRUB) {
                    listener?.onSeekRequested((pxToUs(event.x) / 1000L).coerceAtLeast(0L))
                    return true
                }
                if (dragMode == DRAG_NONE && moveArmed && engine != null &&
                    selectedClipId != -1L && abs(event.x - dragStartX) > dp(2f)
                ) {
                    dragMode = DRAG_MOVE
                }
                if (dragMode == DRAG_NONE) {
                    // paneo horizontal
                    val dx = event.x - dragStartX
                    scrollUs = max(0L, dragStartScrollUs - (dx * usPerPx()).toLong())
                    invalidate()
                } else if (engine != null && selectedClipId != -1L) {
                    val deltaUs = ((event.x - dragStartX) * usPerPx()).toLong()
                    when (dragMode) {
                        DRAG_MOVE -> {
                            var newTrack = trackAt(event.y)
                            if (newTrack == -1) newTrack = dragLastTrack
                            // rechazar mover a una pista bloqueada u oculta
                            val tn = trackNameAt(newTrack)
                            if (lockedTracks.contains(tn) || hiddenTracks.contains(tn)) {
                                newTrack = dragLastTrack
                            }
                            val newStart = max(0L, dragClipStartUs + deltaUs)
                            if (newTrack != dragLastTrack || abs(deltaUs) > 1_000L) {
                                engine.moveClip(selectedClipId, newTrack, newStart)
                                dragLastTrack = newTrack
                            }
                        }
                        DRAG_TRIM_START -> engine.trim(selectedClipId, 0, max(0L, dragClipStartUs + deltaUs))
                        DRAG_TRIM_END -> engine.trim(selectedClipId, 1, dragClipStartUs + deltaUs)
                    }
                    performHaptic()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode == DRAG_NONE && event.actionMasked == MotionEvent.ACTION_UP) {
                    // toque simple: seleccionar clip
                    val track = trackAt(event.y)
                    var hit: NativeClip? = null
                    if (track >= 0) {
                        val tn = trackNameAt(track)
                        if (!lockedTracks.contains(tn) && !hiddenTracks.contains(tn)) {
                            val posUs = pxToUs(event.x)
                            hit = snap.clips.lastOrNull {
                                it.trackIndex == track && posUs >= it.startUs && posUs <= it.startUs + clipLenUs(it)
                            }
                        }
                    }
                    selectedClipId = hit?.id ?: -1L
                    invalidate()
                    listener?.onClipSelected(hit)
                }
                scrubbing = false
                dragging = false
                dragMode = DRAG_NONE
                moveArmed = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private companion object {
        const val DRAG_NONE = 0
        const val DRAG_MOVE = 1
        const val DRAG_TRIM_START = 2
        const val DRAG_TRIM_END = 3
        const val DRAG_SCRUB = 4
    }
}
