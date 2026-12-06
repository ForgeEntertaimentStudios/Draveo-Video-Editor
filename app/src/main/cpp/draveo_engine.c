/*
 * Draveo Video Editor — motor de timeline nativo (C puro).
 *
 * Modelo de secuencia en C++/C separado del hilo de UI (arquitectura tipo NLE):
 *  - Precisión temporal en MICROSEGUNDOS (int64).
 *  - Árbol de pistas V1..Vn (video) y A1..An (audio) + clips con in/out.
 *  - Keyframes por clip (propiedades flotantes en el tiempo) y marcadores.
 *  - Comandos ligeros: cut, move, trim, seek. Nada de frames por JNI.
 *  - Mutex: seguro para llamar desde el hilo de UI y el de audio/render.
 */
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#define MAX_TRACKS 8
#define MAX_CLIPS 512
#define MAX_KEYFRAMES 64
#define MAX_MARKERS 128

typedef enum { TRACK_VIDEO = 0, TRACK_AUDIO = 1 } TrackKind;

typedef struct {
    int64_t timeUs;      /* tiempo relativo al inicio del clip */
    float value;
    int prop;            /* 0=opacity 1=scale 2=rotation 3=volume... */
} Keyframe;

typedef struct {
    int64_t id;
    int trackIndex;      /* índice global de pista */
    int kind;            /* 0=video 1=imagen 2=texto 3=audio */
    int64_t timelineStartUs;
    int64_t sourceInUs;
    int64_t sourceOutUs; /* out > in */
    int speedPermille;   /* 1000 = 1.0x */
    int keyframeCount;
    Keyframe keyframes[MAX_KEYFRAMES];
} Clip;

typedef struct {
    int64_t timeUs;
    int type;            /* 0=marcador 1=corte recomendado */
} Marker;

typedef struct {
    int kind;            /* TrackKind */
    char name[8];        /* "V1", "A2"... */
} Track;

typedef struct {
    pthread_mutex_t lock;
    Track tracks[MAX_TRACKS];
    int trackCount;
    Clip clips[MAX_CLIPS];
    int clipCount;
    Marker markers[MAX_MARKERS];
    int markerCount;
    int64_t playheadUs;
    int64_t durationUs;  /* 0 = automático */
} Sequence;

static Clip *findClip(Sequence *s, int64_t id) {
    for (int i = 0; i < s->clipCount; i++)
        if (s->clips[i].id == id) return &s->clips[i];
    return NULL;
}

static int64_t clipTimelineEnd(const Clip *c) {
    int64_t len = c->sourceOutUs - c->sourceInUs;
    if (c->speedPermille > 0) len = len * 1000 / c->speedPermille;
    return c->timelineStartUs + (len > 0 ? len : 0);
}

static void sortTracksInit(Sequence *s) {
    s->trackCount = 6;
    const char *names[6] = {"V2", "V1", "T1", "A1", "A2", "M1"};
    TrackKind kinds[6] = {TRACK_VIDEO, TRACK_VIDEO, TRACK_VIDEO, TRACK_AUDIO, TRACK_AUDIO, TRACK_AUDIO};
    for (int i = 0; i < 6; i++) {
        s->tracks[i].kind = kinds[i];
        strncpy(s->tracks[i].name, names[i], sizeof(s->tracks[i].name) - 1);
    }
}

/* ── Ciclo de vida ───────────────────────────────────────────────────────── */

JNIEXPORT jlong JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeCreate(JNIEnv *env, jclass clazz) {
    Sequence *s = (Sequence *) calloc(1, sizeof(Sequence));
    if (!s) return 0;
    pthread_mutex_init(&s->lock, NULL);
    sortTracksInit(s);
    return (jlong) (intptr_t) s;
}

JNIEXPORT void JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return;
    pthread_mutex_destroy(&s->lock);
    free(s);
}

JNIEXPORT void JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeClear(JNIEnv *env, jclass clazz, jlong handle) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return;
    pthread_mutex_lock(&s->lock);
    s->clipCount = 0;
    s->markerCount = 0;
    pthread_mutex_unlock(&s->lock);
}

/* ── Clips ───────────────────────────────────────────────────────────────── */

JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeAddClip(
        JNIEnv *env, jclass clazz, jlong handle,
        jlong id, jint trackIndex, jint kind,
        jlong timelineStartUs, jlong sourceInUs, jlong sourceOutUs, jint speedPermille) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s || trackIndex < 0 || trackIndex >= s->trackCount) return JNI_FALSE;
    if (sourceOutUs <= sourceInUs) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    if (s->clipCount >= MAX_CLIPS) { pthread_mutex_unlock(&s->lock); return JNI_FALSE; }
    /* Si pisa otro clip de la misma pista, se hace hueco empujando (comportamiento overwrite). */
    for (int i = 0; i < s->clipCount; i++) {
        Clip *c = &s->clips[i];
        if (c->trackIndex == trackIndex) {
            int64_t end = clipTimelineEnd(c);
            if (timelineStartUs < end && end > c->timelineStartUs && timelineStartUs < end &&
                timelineStartUs + (sourceOutUs - sourceInUs) > c->timelineStartUs) {
                int64_t newLen = sourceOutUs - sourceInUs;
                if (c->timelineStartUs >= timelineStartUs &&
                    c->timelineStartUs < timelineStartUs + newLen) {
                    /* clip existente empieza dentro del nuevo: se elimina */
                    s->clips[i] = s->clips[s->clipCount - 1];
                    s->clipCount--;
                    i--;
                }
            }
        }
    }
    Clip *c = &s->clips[s->clipCount++];
    memset(c, 0, sizeof(Clip));
    c->id = id;
    c->trackIndex = trackIndex;
    c->kind = kind;
    c->timelineStartUs = timelineStartUs;
    c->sourceInUs = sourceInUs;
    c->sourceOutUs = sourceOutUs;
    c->speedPermille = speedPermille > 0 ? speedPermille : 1000;
    pthread_mutex_unlock(&s->lock);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeRemoveClip(
        JNIEnv *env, jclass clazz, jlong handle, jlong id) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    for (int i = 0; i < s->clipCount; i++) {
        if (s->clips[i].id == id) {
            s->clips[i] = s->clips[s->clipCount - 1];
            s->clipCount--;
            pthread_mutex_unlock(&s->lock);
            return JNI_TRUE;
        }
    }
    pthread_mutex_unlock(&s->lock);
    return JNI_FALSE;
}

/* Corte estilo cuchilla: divide el clip que cruza posUs en esa pista. */
JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeCut(
        JNIEnv *env, jclass clazz, jlong handle, jint trackIndex, jlong posUs) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s || trackIndex < 0 || trackIndex >= s->trackCount) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    jboolean ok = JNI_FALSE;
    for (int i = 0; i < s->clipCount && s->clipCount < MAX_CLIPS; i++) {
        Clip *c = &s->clips[i];
        if (c->trackIndex != trackIndex) continue;
        int64_t end = clipTimelineEnd(c);
        if (posUs > c->timelineStartUs + 1000 && posUs < end - 1000) {
            int64_t offset = posUs - c->timelineStartUs;
            if (c->speedPermille <= 0) c->speedPermille = 1000;
            int64_t srcOffset = offset * c->speedPermille / 1000;
            Clip right = *c;
            right.id = c->id * 1000 + 1;
            right.timelineStartUs = posUs;
            right.sourceInUs = c->sourceInUs + srcOffset;
            c->sourceOutUs = c->sourceInUs + srcOffset;
            s->clips[s->clipCount++] = right;
            ok = JNI_TRUE;
            break;
        }
    }
    pthread_mutex_unlock(&s->lock);
    return ok;
}

JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeMoveClip(
        JNIEnv *env, jclass clazz, jlong handle, jlong id, jint newTrack, jlong newStartUs) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s || newTrack < 0 || newTrack >= s->trackCount) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    Clip *c = findClip(s, id);
    if (!c) { pthread_mutex_unlock(&s->lock); return JNI_FALSE; }
    c->trackIndex = newTrack;
    c->timelineStartUs = newStartUs < 0 ? 0 : newStartUs;
    pthread_mutex_unlock(&s->lock);
    return JNI_TRUE;
}

/* Trim estilo Premiere: edge 0 = inicio, 1 = fin. newEdgeUs en tiempo de timeline. */
JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeTrim(
        JNIEnv *env, jclass clazz, jlong handle, jlong id, jint edge, jlong newEdgeUs) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    Clip *c = findClip(s, id);
    if (!c || c->speedPermille <= 0) { pthread_mutex_unlock(&s->lock); return JNI_FALSE; }
    jboolean ok = JNI_TRUE;
    if (edge == 0) {
        int64_t delta = newEdgeUs - c->timelineStartUs;
        if (delta < 0) delta = 0;
        int64_t maxDelta = (c->sourceOutUs - c->sourceInUs) * 1000 / c->speedPermille - 1000;
        if (delta > maxDelta) { delta = maxDelta; ok = JNI_FALSE; }
        c->sourceInUs += delta * c->speedPermille / 1000;
        c->timelineStartUs += delta;
    } else {
        int64_t len = (c->sourceOutUs - c->sourceInUs) * 1000 / c->speedPermille;
        int64_t newLen = newEdgeUs - c->timelineStartUs;
        if (newLen < 1000) { newLen = 1000; ok = JNI_FALSE; }
        c->sourceOutUs = c->sourceInUs + newLen * c->speedPermille / 1000;
    }
    pthread_mutex_unlock(&s->lock);
    return ok;
}

/* ── Keyframes y marcadores ──────────────────────────────────────────────── */

JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeToggleKeyframe(
        JNIEnv *env, jclass clazz, jlong handle, jlong id, jlong relTimeUs, jint prop, jfloat value) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    Clip *c = findClip(s, id);
    if (!c) { pthread_mutex_unlock(&s->lock); return JNI_FALSE; }
    int found = -1;
    for (int i = 0; i < c->keyframeCount; i++)
        if (c->keyframes[i].prop == prop && c->keyframes[i].timeUs == relTimeUs) { found = i; break; }
    if (found >= 0) {
        c->keyframes[found] = c->keyframes[c->keyframeCount - 1];
        c->keyframeCount--;
    } else if (c->keyframeCount < MAX_KEYFRAMES) {
        c->keyframes[c->keyframeCount].timeUs = relTimeUs;
        c->keyframes[c->keyframeCount].value = value;
        c->keyframes[c->keyframeCount].prop = prop;
        c->keyframeCount++;
    }
    pthread_mutex_unlock(&s->lock);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeAddMarker(
        JNIEnv *env, jclass clazz, jlong handle, jlong timeUs, jint type) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s || s->markerCount >= MAX_MARKERS) return JNI_FALSE;
    pthread_mutex_lock(&s->lock);
    s->markers[s->markerCount].timeUs = timeUs;
    s->markers[s->markerCount].type = type;
    s->markerCount++;
    pthread_mutex_unlock(&s->lock);
    return JNI_TRUE;
}

/* ── Playhead y snapshot ─────────────────────────────────────────────────── */

JNIEXPORT void JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeSetPlayhead(
        JNIEnv *env, jclass clazz, jlong handle, jlong playheadUs) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return;
    pthread_mutex_lock(&s->lock);
    s->playheadUs = playheadUs;
    pthread_mutex_unlock(&s->lock);
}

JNIEXPORT jlong JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeGetDuration(
        JNIEnv *env, jclass clazz, jlong handle) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return 0;
    pthread_mutex_lock(&s->lock);
    int64_t maxEnd = 0;
    for (int i = 0; i < s->clipCount; i++) {
        int64_t e = clipTimelineEnd(&s->clips[i]);
        if (e > maxEnd) maxEnd = e;
    }
    if (s->playheadUs > maxEnd) maxEnd = s->playheadUs;
    if (s->durationUs > maxEnd) maxEnd = s->durationUs;
    pthread_mutex_unlock(&s->lock);
    return maxEnd;
}

/*
 * Snapshot plano y ligero (sin objetos JNI pesados):
 * [0]=playheadUs [1]=trackCount [2]=clipCount [3]=markerCount
 * por clip: id, trackIndex, kind, timelineStartUs, sourceInUs, sourceOutUs, speedPermille, keyframeCount
 * por keyframe: timeUs(rel), prop, valueFloat(->bits)
 * por marcador: timeUs, type
 */
JNIEXPORT jlongArray JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeGetSnapshot(
        JNIEnv *env, jclass clazz, jlong handle) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return NULL;
    pthread_mutex_lock(&s->lock);
    int kfTotal = 0;
    for (int i = 0; i < s->clipCount; i++) kfTotal += s->clips[i].keyframeCount;
    jsize n = 4 + s->clipCount * 8 + kfTotal * 3 + s->markerCount * 2;
    jlong *buf = (jlong *) malloc(sizeof(jlong) * (n > 0 ? n : 1));
    if (!buf) { pthread_mutex_unlock(&s->lock); return NULL; }
    int p = 0;
    buf[p++] = s->playheadUs;
    buf[p++] = s->trackCount;
    buf[p++] = s->clipCount;
    buf[p++] = s->markerCount;
    for (int i = 0; i < s->clipCount; i++) {
        Clip *c = &s->clips[i];
        buf[p++] = c->id;
        buf[p++] = c->trackIndex;
        buf[p++] = c->kind;
        buf[p++] = c->timelineStartUs;
        buf[p++] = c->sourceInUs;
        buf[p++] = c->sourceOutUs;
        buf[p++] = c->speedPermille;
        buf[p++] = c->keyframeCount;
        for (int k = 0; k < c->keyframeCount; k++) {
            buf[p++] = c->keyframes[k].timeUs;
            buf[p++] = c->keyframes[k].prop;
            union { float f; int64_t i; } u;
            u.f = c->keyframes[k].value;
            buf[p++] = u.i;
        }
    }
    for (int i = 0; i < s->markerCount; i++) {
        buf[p++] = s->markers[i].timeUs;
        buf[p++] = s->markers[i].type;
    }
    pthread_mutex_unlock(&s->lock);
    jlongArray result = (*env)->NewLongArray(env, n);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, n, buf);
    free(buf);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_forgeentertainment_draveo_timeline_NativeTimeline_nativeGetTrackNames(
        JNIEnv *env, jclass clazz, jlong handle) {
    Sequence *s = (Sequence *) (intptr_t) handle;
    if (!s) return NULL;
    pthread_mutex_lock(&s->lock);
    char buf[MAX_TRACKS * 8 + 8];
    int p = 0;
    for (int i = 0; i < s->trackCount; i++) {
        if (i > 0) buf[p++] = '|';
        const char *nm = s->tracks[i].name;
        while (*nm && p < (int) sizeof(buf) - 1) buf[p++] = *nm++;
    }
    buf[p] = '\0';
    pthread_mutex_unlock(&s->lock);
    return (*env)->NewStringUTF(env, buf);
}
