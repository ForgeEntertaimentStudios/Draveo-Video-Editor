package com.forgeentertainment.draveo.timeline

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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

/**
 * Timeline profesional estilo Premiere Pro, dibujada en Canvas sobre el estado
 * del motor nativo ([NativeTimeline.snapshot]).
 *
 * - Regla de tiempo adaptable al zoom + cabezal amarillo.
 * - Pistas V2/V1/T1 (video y títulos) y A1/A2 (audio) con clips coloreados.
 * - Gestos: pinza = zoom, arrastre = desplazar, arrastrar clip = mover entre
 *   pistas, asas = trim, doble toque en clip = corte a cuchilla.
 * - Los comandos (cortar, mover, trim) viajan como identificadores + micro-
 *   segundos al modelo en C; nada pesado cruza el JNI.
 */
class TimelineProView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var engine: NativeTimeline? = null
    private var snap: TimelineSnapshot = TimelineSnapshot(0, listOf("V2", "V1", "T1", "A1", "A2", "M1"), emptyList(), emptyList())

    // Zoom / scroll (unidades: µs por píxel inverso)
    private var pxPerSecond = 60f
    private var scrollUs = 0L
    private val minPxPerSecond = 8f
    private val maxPxPerSecond = 400f

    private var selectedClipId = -1L
    private var dragging = false
    private var dragMode = DRAG_NONE
    private var dragStartX = 0f
    private var dragStartScrollUs = 0L
    private var dragClipStartUs = 0L
    private var dragLastTrack = -1

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private val rulerH = dp(20f)
    private val laneVideoH = dp(26f)
    private val laneAudioH = dp(22f)
    private val labelW = dp(26f)

    // ── Paints ────────────────────────────────────────────────────────────────
    private val bgPaint = Paint().apply { color = Color.parseColor("#141414") }
    private val lanePaint = Paint().apply { color = Color.parseColor("#101010") }
    private val laneAltPaint = Paint().apply { color = Color.parseColor("#181818") }
    private val rulerBg = Paint().apply { color = Color.parseColor("#1D1D1D") }
    private val tickPaint = Paint().apply {
        color = Color.parseColor("#3E3E3E"); strokeWidth = dp(1f)
    }
    private val tickMajor = Paint().apply {
        color = Color.parseColor("#6A6A6E"); strokeWidth = dp(1.2f)
    }
    private val rulerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9A9A9E")
        textSize = dp(8f)
        typeface = Typeface.MONOSPACE
    }
    private val laneLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C8C8CC")
        textSize = dp(9f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val laneLabelBg = Paint().apply { color = Color.parseColor("#262626") }
    private val videoClipPaint = Paint().apply { color = Color.parseColor("#6E5FA0") }
    private val imageClipPaint = Paint().apply { color = Color.parseColor("#5A6EA0") }
    private val textClipPaint = Paint().apply { color = Color.parseColor("#A08A3C") }
    private val audioClipPaint = Paint().apply { color = Color.parseColor("#2F7A6B") }
    // Estilos de audio: Música (verde), Voz (azul), Efectos (amarillo), Ambiente (morado)
    private val audioMusicPaint = Paint().apply { color = Color.parseColor("#3FA34D") }
    private val audioVoicePaint = Paint().apply { color = Color.parseColor("#3D7BE0") }
    private val audioSfxPaint = Paint().apply { color = Color.parseColor("#FFD600") }
    private val audioAmbientPaint = Paint().apply { color = Color.parseColor("#8B5CF6") }
    private val clipBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00000066")
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val selectedBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val playheadPaint = Paint().apply {
        color = Color.parseColor("#FFD600")
        strokeWidth = dp(1.6f)
    }
    private val playheadHead = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD600") }
    private val markerPaint = Paint().apply {
        color = Color.parseColor("#E0A83C")
        strokeWidth = dp(1.2f)
    }
    private val kfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD600") }
    private val waveformPaint = Paint().apply {
        color = Color.parseColor("#00000055")
        strokeWidth = dp(1f)
    }
    private val filmSepPaint = Paint().apply {
        color = Color.parseColor("#00000040")
        strokeWidth = dp(1f)
    }
    private val clipHeaderPaint = Paint().apply { color = Color.parseColor("#FFFFFF26") }
    private val clipText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EDEDEF")
        textSize = dp(8f)
    }
    private val headPath = Path()
    private val kfPath = Path()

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
        if (px < 0 || px > width * 0.92f) {
            val backUs = ((width * 0.15f) * usPerPx()).toLong()
            scrollUs = (s.playheadUs - backUs).coerceAtLeast(0L)
        }
        invalidate()
    }

    fun zoomBy(factor: Float, focusX: Float) {
        val before = scrollUs + (focusX * usPerPx()).toLong()
        pxPerSecond = (pxPerSecond * factor).coerceIn(minPxPerSecond, maxPxPerSecond)
        scrollUs = max(0L, before - (focusX * usPerPx()).toLong())
        invalidate()
    }

    // ── Geometría ─────────────────────────────────────────────────────────────
    private fun usPerPx(): Float = 1_000_000f / pxPerSecond
    private fun usToPx(us: Long): Float = (us - scrollUs) / usPerPx()
    private fun pxToUs(px: Float): Long = scrollUs + (px * usPerPx()).toLong()

    private fun laneTop(index: Int): Float {
        var y = rulerH
        for (i in 0 until index) {
            y += if (i < 3) laneVideoH else laneAudioH
        }
        return y
    }

    private fun laneHeight(index: Int): Float = if (index < 3) laneVideoH else laneAudioH

    private fun trackAt(y: Float): Int {
        for (i in 0 until snap.trackNames.size) {
            val t = laneTop(i)
            if (y >= t && y < t + laneHeight(i)) return i
        }
        return -1
    }

    // ── Draw ──────────────────────────────────────────────────────────────────
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // ── Regla ──
        canvas.drawRect(0f, 0f, w, rulerH, rulerBg)
        val upp = usPerPx()
        val stepCandidates = longArrayOf(
            100_000L, 250_000L, 500_000L, 1_000_000L, 2_000_000L,
            5_000_000L, 10_000_000L, 30_000_000L, 60_000_000L, 300_000_000L
        )
        var step = stepCandidates.last()
        for (c in stepCandidates) {
            if (c / upp >= dp(64f)) { step = c; break }
        }
        var t = (scrollUs / step) * step
        while (t < scrollUs + w * upp) {
            val x = usToPx(t)
            if (x >= labelW) {
                val major = t % (step * 2) == 0L
                canvas.drawLine(x, if (major) dp(6f) else dp(13f), x, rulerH, if (major) tickMajor else tickPaint)
                canvas.drawText(formatTc(t), x + dp(3f), dp(9f), rulerText)
            }
            t += step
        }

        // ── Pistas ──
        snap.trackNames.forEachIndexed { i, name ->
            val top = laneTop(i)
            val bottom = top + laneHeight(i)
            canvas.drawRect(0f, top, w, bottom, if (i % 2 == 0) lanePaint else laneAltPaint)
        }

        // ── Clips ──
        snap.clips.forEach { c ->
            if (c.trackIndex >= snap.trackNames.size) return@forEach
            val top = laneTop(c.trackIndex)
            val bottom = top + laneHeight(c.trackIndex)
            val left = usToPx(c.startUs)
            val right = usToPx(c.startUs + clipLenUs(c))
            if (right < labelW || left > w) return@forEach
            val l = max(left, labelW)
            val r = min(right, w)
            val isAudio = c.kind >= 3
            if (isAudio) {
                // Audio con identidad propia por tipo (Música/Voz/Efectos/Ambiente)
                val clipL = l
                val clipT = top + dp(2f)
                val clipR = r
                val clipB = bottom - dp(2f)
                val shape = audioShapePath(c, clipL, clipT, clipR, clipB)
                canvas.drawPath(shape, audioPaintFor(c.kind))
                if (clipR - clipL > dp(10f)) {
                    var wx = clipL + dp(4f)
                    var k = 0
                    while (wx < clipR - dp(4f)) {
                        val amp = (0.25f + 0.55f * abs(((k * 37) % 100) / 100f)) * laneHeight(c.trackIndex) * 0.4f
                        canvas.drawLine(wx, (clipT + clipB) / 2f - amp, wx, (clipT + clipB) / 2f + amp, waveformPaint)
                        wx += dp(3f); k++
                    }
                }
                canvas.drawPath(shape, if (c.id == selectedClipId) selectedBorder else clipBorder)
            } else {
                val paint = when (c.kind) {
                    1 -> imageClipPaint
                    2 -> textClipPaint
                    else -> videoClipPaint
                }
                canvas.drawRect(l, top + dp(2f), r, bottom - dp(2f), paint)
                // Tira de fotogramas (estilo Premiere) en clips de video/imagen:
                // separadores verticales + cabecera más clara, para que el clip no
                // se vea como una barra estirada sin contenido.
                if (c.kind == 0 || c.kind == 1) {
                    canvas.drawRect(l, top + dp(2f), r, top + dp(8f), clipHeaderPaint)
                    var fx = l + dp(14f)
                    while (fx < r - dp(2f)) {
                        canvas.drawLine(fx, top + dp(9f), fx, bottom - dp(3f), filmSepPaint)
                        fx += dp(14f)
                    }
                }
                canvas.drawRect(l, top + dp(2f), r, bottom - dp(2f), if (c.id == selectedClipId) selectedBorder else clipBorder)
            }
            // nombre/id pequeño
            if (r - l > dp(24f)) {
                canvas.drawText(clipLabel(c), l + dp(3f), bottom - dp(4f), clipText)
            }
            // keyframes (diamantes diminutos)
            c.keyframes.forEach { kf ->
                val kx = usToPx(c.startUs + kf.relTimeUs)
                if (kx in l..r) {
                    val ky = top + dp(4f)
                    kfPath.reset()
                    kfPath.moveTo(kx, ky - dp(2.6f))
                    kfPath.lineTo(kx + dp(2.6f), ky)
                    kfPath.lineTo(kx, ky + dp(2.6f))
                    kfPath.lineTo(kx - dp(2.6f), ky)
                    kfPath.close()
                    canvas.drawPath(kfPath, kfPaint)
                }
            }
            if (c.id == selectedClipId) {
                canvas.drawRect(l, top + dp(2f), r, bottom - dp(2f), selectedBorder)
            } else {
                canvas.drawRect(l, top + dp(2f), r, bottom - dp(2f), clipBorder)
            }
        }

        // ── Marcadores ──
        snap.markers.forEach { (us, _) ->
            val x = usToPx(us)
            if (x >= labelW && x <= w) canvas.drawLine(x, rulerH, x, h, markerPaint)
        }

        // ── Etiquetas de pista (encima, estilo Premiere) ──
        snap.trackNames.forEachIndexed { i, name ->
            val top = laneTop(i)
            canvas.drawRect(0f, top + dp(1f), labelW - dp(2f), top + laneHeight(i) - dp(1f), laneLabelBg)
            canvas.drawText(name, dp(4f), top + laneHeight(i) / 2f + dp(3.5f), laneLabel)
        }
        // separador de columnas
        canvas.drawLine(labelW - dp(1f), 0f, labelW - dp(1f), h, tickPaint)

        // ── Cabezal ──
        val px = usToPx(snap.playheadUs)
        if (px >= labelW && px <= w) {
            canvas.drawLine(px, 0f, px, h, playheadPaint)
            headPath.reset()
            headPath.moveTo(px - dp(4f), 0f)
            headPath.lineTo(px + dp(4f), 0f)
            headPath.lineTo(px, dp(7f))
            headPath.close()
            canvas.drawPath(headPath, playheadHead)
        }

        if (visibility == VISIBLE && isAttachedToWindow) postInvalidateDelayed(100)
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

    private fun audioPaintFor(kind: Int): Paint = when (kind) {
        4 -> audioVoicePaint
        5 -> audioSfxPaint
        6 -> audioAmbientPaint
        else -> audioMusicPaint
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
        val h = b - t
        when (c.kind) {
            4 -> p.addRoundRect(l, t, r, b, h / 2f, h / 2f, Path.Direction.CW)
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

    private fun formatTc(us: Long): String {
        val totalSec = us / 1_000_000.0
        val m = (totalSec / 60).toInt()
        val s = totalSec - m * 60
        return String.format(Locale.US, "%02d:%04.1f", m, s)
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

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val engine = engine ?: return true
                val track = trackAt(e.y)
                val posUs = pxToUs(e.x)
                // cuchilla: corta el clip de esa pista bajo el dedo
                val target = snap.clips.firstOrNull {
                    it.trackIndex == track && posUs > it.startUs + 1_000L &&
                        posUs < it.startUs + clipLenUs(it) - 1_000L
                }
                if (target != null) {
                    engine.cut(track, posUs)
                    performHaptic()
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float
            ): Boolean {
                return true
            }
        }
    )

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
                dragging = true
                dragMode = DRAG_NONE
                dragStartX = event.x
                dragStartScrollUs = scrollUs
                val sel = snap.clips.firstOrNull { it.id == selectedClipId }
                if (sel != null) {
                    val top = laneTop(sel.trackIndex)
                    val left = usToPx(sel.startUs)
                    val right = usToPx(sel.startUs + clipLenUs(sel))
                    when {
                        abs(event.x - left) <= dp(10f) -> dragMode = DRAG_TRIM_START
                        abs(event.x - right) <= dp(10f) -> dragMode = DRAG_TRIM_END
                        event.x > left && event.x < right &&
                            event.y >= top && event.y <= top + laneHeight(sel.trackIndex) -> dragMode = DRAG_MOVE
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
                    val posUs = pxToUs(event.x)
                    val hit = snap.clips.lastOrNull {
                        it.trackIndex == track && posUs >= it.startUs && posUs <= it.startUs + clipLenUs(it)
                    }
                    selectedClipId = hit?.id ?: -1L
                    invalidate()
                }
                dragging = false
                dragMode = DRAG_NONE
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
    }
}
