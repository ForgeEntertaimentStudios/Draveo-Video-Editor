package com.forgeentertainment.draveo.timeline

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Timeline profesional nativo (C) — puente JNI ligero.
 *
 * - Modelo de secuencia en C con precisión de MICROSEGUNDOS, fuera del hilo de UI.
 * - Solo viajan identificadores y timestamps por JNI; nunca frames pesados.
 * - [snapshot] expone el estado como StateFlow para UI (Canvas/Compose).
 */
data class NativeClip(
    val id: Long,
    val trackIndex: Int,
    val kind: Int,          // 0=video 1=imagen 2=texto 3=audio
    val startUs: Long,      // posición en la timeline
    val inUs: Long,         // in del source
    val outUs: Long,        // out del source
    val speedPermille: Int, // 1000 = 1.0x
    val keyframes: List<KeyframeNative> = emptyList()
)

data class KeyframeNative(val relTimeUs: Long, val prop: Int, val value: Float)

data class TimelineSnapshot(
    val playheadUs: Long,
    val trackNames: List<String>,
    val clips: List<NativeClip>,
    val markers: List<Pair<Long, Int>>
)

class NativeTimeline {

    companion object {
        const val PROP_OPACITY = 0
        const val PROP_SCALE = 1
        const val PROP_ROTATION = 2
        const val PROP_VOLUME = 3
        private const val TAG = "NativeTimeline"
        init {
            try {
                System.loadLibrary("draveo_engine")
            } catch (t: Throwable) {
                Log.e(TAG, "libdraveo_engine no disponible; timeline nativo desactivado", t)
            }
        }
    }

    private var handle: Long = 0L
    val available: Boolean get() = handle != 0L

    private val defaultTracks = listOf("V2", "V1", "T1", "A1", "A2", "M1")
    private var trackNames: List<String> = defaultTracks

    private val _snapshot = MutableStateFlow(
        TimelineSnapshot(0L, defaultTracks, emptyList(), emptyList())
    )
    val snapshot: StateFlow<TimelineSnapshot> = _snapshot

    init {
        handle = try {
            nativeCreate()
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo crear la secuencia nativa", t)
            0L
        }
        refresh()
    }

    fun clear() {
        if (handle == 0L) return
        nativeClear()
        refresh()
    }

    fun addClip(
        id: Long, trackIndex: Int, kind: Int,
        startUs: Long, inUs: Long, outUs: Long,
        speedPermille: Int = 1000
    ) {
        if (handle == 0L) return
        nativeAddClip(id, trackIndex, kind, startUs, inUs, outUs, speedPermille)
        refresh()
    }

    fun removeClip(id: Long) {
        if (handle == 0L) return
        nativeRemoveClip(id)
        refresh()
    }

    /** Cuchilla: corta el clip de la pista en posUs. */
    fun cut(trackIndex: Int, posUs: Long): Boolean {
        if (handle == 0L) return false
        val ok = nativeCut(trackIndex, posUs)
        refresh()
        return ok
    }

    fun moveClip(id: Long, newTrackIndex: Int, newStartUs: Long): Boolean {
        if (handle == 0L) return false
        val ok = nativeMoveClip(id, newTrackIndex, newStartUs)
        refresh()
        return ok
    }

    /** Trim estilo Premiere: edge 0 = asa izquierda, 1 = asa derecha. */
    fun trim(id: Long, edge: Int, newEdgeUs: Long): Boolean {
        if (handle == 0L) return false
        val ok = nativeTrim(id, edge, newEdgeUs)
        refresh()
        return ok
    }

    fun toggleKeyframe(clipId: Long, relTimeUs: Long, prop: Int, value: Float): Boolean {
        if (handle == 0L) return false
        val ok = nativeToggleKeyframe(clipId, relTimeUs, prop, value)
        refresh()
        return ok
    }

    fun addMarker(timeUs: Long, type: Int = 0): Boolean {
        if (handle == 0L) return false
        val ok = nativeAddMarker(timeUs, type)
        refresh()
        return ok
    }

    fun setPlayhead(us: Long) {
        if (handle == 0L) return
        nativeSetPlayhead(us)
        refresh()
    }

    fun durationUs(): Long = if (handle == 0L) 0L else nativeGetDuration()

    fun refresh() {
        if (handle == 0L) return
        val arr = nativeGetSnapshot() ?: return
        if (arr.size < 4) return
        var p = 0
        val playhead = arr[p++]
        val trackCount = arr[p++].toInt()
        val clipCount = arr[p++].toInt()
        val markerCount = arr[p++].toInt()
        if (trackNames.size != trackCount) {
            trackNames = try {
                nativeGetTrackNames()?.split("|") ?: defaultTracks
            } catch (t: Throwable) {
                defaultTracks
            }
        }
        val clips = ArrayList<NativeClip>(clipCount)
        repeat(clipCount) {
            if (p + 8 > arr.size) return@repeat
            val id = arr[p]; val track = arr[p + 1].toInt(); val kind = arr[p + 2].toInt()
            val start = arr[p + 3]; val i = arr[p + 4]; val o = arr[p + 5]
            val speed = arr[p + 6].toInt(); val kfCount = arr[p + 7].toInt()
            p += 8
            val kfs = ArrayList<KeyframeNative>(kfCount)
            repeat(kfCount) {
                if (p + 3 <= arr.size) {
                    val rel = arr[p]; val prop = arr[p + 1].toInt()
                    val value = Float.fromBits(arr[p + 2].toInt())
                    kfs.add(KeyframeNative(rel, prop, value))
                    p += 3
                }
            }
            clips.add(NativeClip(id, track, kind, start, i, o, speed, kfs))
        }
        val markers = ArrayList<Pair<Long, Int>>(markerCount)
        repeat(markerCount) {
            if (p + 2 <= arr.size) {
                markers.add(arr[p] to arr[p + 1].toInt())
                p += 2
            }
        }
        _snapshot.value = TimelineSnapshot(playhead, trackNames, clips, markers)
    }

    // ── JNI ──────────────────────────────────────────────────────────────────
    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeClear()
    private external fun nativeAddClip(
        id: Long, trackIndex: Int, kind: Int,
        timelineStartUs: Long, sourceInUs: Long, sourceOutUs: Long, speedPermille: Int
    ): Boolean
    private external fun nativeRemoveClip(id: Long): Boolean
    private external fun nativeCut(trackIndex: Int, posUs: Long): Boolean
    private external fun nativeMoveClip(id: Long, newTrackIndex: Int, newStartUs: Long): Boolean
    private external fun nativeTrim(id: Long, edge: Int, newEdgeUs: Long): Boolean
    private external fun nativeToggleKeyframe(
        id: Long, relTimeUs: Long, prop: Int, value: Float
    ): Boolean
    private external fun nativeAddMarker(timeUs: Long, type: Int): Boolean
    private external fun nativeSetPlayhead(playheadUs: Long)
    private external fun nativeGetDuration(): Long
    private external fun nativeGetSnapshot(): LongArray?
    private external fun nativeGetTrackNames(): String?

    protected fun finalize() {
        if (handle != 0L) {
            try {
                nativeDestroy(handle)
            } catch (t: Throwable) {
                // best effort
            }
            handle = 0L
        }
    }
}
