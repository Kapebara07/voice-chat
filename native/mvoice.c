/* JNI-мост к двум готовым библиотекам: RNNoise (шумоподавление) и miniaudio (микрофон и динамики). */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "rnnoise.h"

#define J(name) JNICALL Java_mvoice_audio_Native_##name
#define FRAME 480

JNIEXPORT jlong J(rnCreate)(JNIEnv *e, jclass c) { return (jlong)(intptr_t)rnnoise_create(NULL); }
JNIEXPORT void J(rnDestroy)(JNIEnv *e, jclass c, jlong p) { if (p) rnnoise_destroy((DenoiseState *)(intptr_t)p); }

JNIEXPORT jfloat J(rnProcess)(JNIEnv *e, jclass c, jlong p, jshortArray buf, jint off) {
    float in[FRAME], out[FRAME];
    jshort tmp[FRAME];
    int i;
    (*e)->GetShortArrayRegion(e, buf, off, FRAME, tmp);
    if ((*e)->ExceptionCheck(e)) return 0;
    for (i = 0; i < FRAME; i++) in[i] = (float)tmp[i];
    float speech = rnnoise_process_frame((DenoiseState *)(intptr_t)p, out, in);
    for (i = 0; i < FRAME; i++) {
        float v = out[i];
        tmp[i] = (jshort)(v > 32767.f ? 32767.f : v < -32768.f ? -32768.f : v);
    }
    (*e)->SetShortArrayRegion(e, buf, off, FRAME, tmp);
    return speech;
}

#ifndef MVOICE_NO_AUDIO
#define MA_NO_DECODING
#define MA_NO_ENCODING
#define MA_NO_ENGINE
#define MA_NO_NODE_GRAPH
#define MA_NO_RESOURCE_MANAGER
#define MA_NO_GENERATION
#ifndef MVOICE_TEST
#define MA_NO_NULL /* без этого при отсутствии микрофона молча открылась бы «пустышка» */
#endif
#define MINIAUDIO_IMPLEMENTATION
#include "miniaudio.h"

typedef struct {
    ma_context ctx;
    ma_device dev;
    ma_pcm_rb rb;
} Stream;

static void copy(ma_pcm_rb *rb, void *buf, ma_uint32 frames, int into) {
    ma_uint8 *p = (ma_uint8 *)buf;
    while (frames > 0) {
        ma_uint32 n = frames;
        void *m;
        if ((into ? ma_pcm_rb_acquire_write(rb, &n, &m) : ma_pcm_rb_acquire_read(rb, &n, &m)) != MA_SUCCESS || n == 0) return;
        if (into) { memcpy(m, p, n * 2); ma_pcm_rb_commit_write(rb, n); }
        else { memcpy(p, m, n * 2); ma_pcm_rb_commit_read(rb, n); }
        p += n * 2;
        frames -= n;
    }
}

static void callback(ma_device *d, void *out, const void *in, ma_uint32 frames) {
    Stream *s = (Stream *)d->pUserData;
    if (d->type == ma_device_type_capture) copy(&s->rb, (void *)in, frames, 1);
    else copy(&s->rb, out, frames, 0); /* недостающее miniaudio уже заполнил тишиной */
}

/* Имена устройств в UTF-8 через перевод строки: из первой звуковой системы, где они нашлись. */
JNIEXPORT jbyteArray J(devices)(JNIEnv *e, jclass c, jboolean capture) {
    ma_backend all[MA_BACKEND_COUNT];
    size_t count = 0, b;
    jbyteArray res = NULL;
    ma_get_enabled_backends(all, MA_BACKEND_COUNT, &count);
    for (b = 0; b < count && !res; b++) {
        ma_context ctx;
        ma_device_info *play, *cap;
        ma_uint32 np = 0, nc = 0, i;
        if (ma_context_init(&all[b], 1, NULL, &ctx) != MA_SUCCESS) continue;
        if (ma_context_get_devices(&ctx, &play, &np, &cap, &nc) == MA_SUCCESS && (capture ? nc : np) > 0) {
            ma_device_info *d = capture ? cap : play;
            ma_uint32 n = capture ? nc : np;
            char *names = (char *)calloc(n + 1, sizeof(d->name) + 1);
            if (names) {
                for (i = 0; i < n; i++) { strcat(names, d[i].name); strcat(names, "\n"); }
                jsize len = (jsize)strlen(names);
                res = (*e)->NewByteArray(e, len);
                if (res) (*e)->SetByteArrayRegion(e, res, 0, len, (jbyte *)names);
                free(names);
            }
        }
        ma_context_uninit(&ctx);
    }
    return res;
}

/* Открывает устройство в одной звуковой системе. */
static ma_result start(Stream *s, ma_backend backend, ma_device_config cfg, const char *want) {
    ma_device_info *play, *cap;
    ma_uint32 np = 0, nc = 0, i;
    ma_result r = ma_context_init(&backend, 1, NULL, &s->ctx);
    if (r != MA_SUCCESS) return r;
    if (want[0] && ma_context_get_devices(&s->ctx, &play, &np, &cap, &nc) == MA_SUCCESS) {
        int capture = cfg.deviceType == ma_device_type_capture;
        ma_device_info *d = capture ? cap : play;
        for (i = 0; i < (capture ? nc : np); i++) if (strcmp(d[i].name, want) == 0) {
            if (capture) cfg.capture.pDeviceID = &d[i].id;
            else cfg.playback.pDeviceID = &d[i].id;
            break;
        }
    }
    r = ma_device_init(&s->ctx, &cfg, &s->dev);
    if (r == MA_SUCCESS) {
        r = ma_device_start(&s->dev);
        if (r == MA_SUCCESS) return r;
        ma_device_uninit(&s->dev);
    }
    ma_context_uninit(&s->ctx);
    return r;
}

/* name — имя устройства, пустое или пропавшее означает устройство по умолчанию.
   Возвращает указатель либо отрицательный код ошибки miniaudio. */
JNIEXPORT jlong J(open)(JNIEnv *e, jclass c, jboolean capture, jbyteArray name) {
    Stream *s = (Stream *)calloc(1, sizeof(Stream));
    if (!s) return MA_OUT_OF_MEMORY;
    ma_result r = ma_pcm_rb_init(ma_format_s16, 1, 48000 / 2, NULL, NULL, &s->rb);
    if (r != MA_SUCCESS) { free(s); return r; }
    ma_device_config cfg = ma_device_config_init(capture ? ma_device_type_capture : ma_device_type_playback);
    cfg.capture.format = cfg.playback.format = ma_format_s16;
    cfg.capture.channels = cfg.playback.channels = 1;
    cfg.sampleRate = 48000;
    cfg.periodSizeInMilliseconds = 10;
    cfg.dataCallback = callback;
    cfg.pUserData = s;
    char want[256] = {0};
    jsize len = (*e)->GetArrayLength(e, name);
    (*e)->GetByteArrayRegion(e, name, 0, len > 255 ? 255 : len, (jbyte *)want);
    ma_backend all[MA_BACKEND_COUNT];
    size_t count = 0, b;
    ma_result first = MA_NO_BACKEND;
    ma_get_enabled_backends(all, MA_BACKEND_COUNT, &count);
    r = MA_NO_BACKEND;
    for (b = 0; b < count; b++) {
        r = start(s, all[b], cfg, want);
        if (r == MA_SUCCESS) break;
        if (first == MA_NO_BACKEND) first = r; /* причина из основной системы понятнее */
    }
    if (r != MA_SUCCESS) { ma_pcm_rb_uninit(&s->rb); free(s); return first; }
    return (jlong)(intptr_t)s;
}

JNIEXPORT jstring J(describe)(JNIEnv *e, jclass c, jint code) {
    return (*e)->NewStringUTF(e, ma_result_description((ma_result)code));
}

/* Читает ровно n сэмплов или ничего. */
JNIEXPORT jboolean J(read)(JNIEnv *e, jclass c, jlong p, jshortArray buf, jint n) {
    Stream *s = (Stream *)(intptr_t)p;
    jshort tmp[2048];
    if (n > 2048 || (jint)ma_pcm_rb_available_read(&s->rb) < n) return JNI_FALSE;
    copy(&s->rb, tmp, n, 0);
    (*e)->SetShortArrayRegion(e, buf, 0, n, tmp);
    return JNI_TRUE;
}

JNIEXPORT void J(write)(JNIEnv *e, jclass c, jlong p, jshortArray buf, jint n) {
    Stream *s = (Stream *)(intptr_t)p;
    jshort tmp[2048];
    if (n > 2048) return;
    (*e)->GetShortArrayRegion(e, buf, 0, n, tmp);
    if (!(*e)->ExceptionCheck(e)) copy(&s->rb, tmp, n, 1);
}

JNIEXPORT jint J(queued)(JNIEnv *e, jclass c, jlong p) { return (jint)ma_pcm_rb_available_read(&((Stream *)(intptr_t)p)->rb); }
JNIEXPORT jboolean J(alive)(JNIEnv *e, jclass c, jlong p) { return ma_device_is_started(&((Stream *)(intptr_t)p)->dev) ? JNI_TRUE : JNI_FALSE; }

JNIEXPORT void J(close)(JNIEnv *e, jclass c, jlong p) {
    Stream *s = (Stream *)(intptr_t)p;
    if (!s) return;
    ma_device_uninit(&s->dev);
    ma_context_uninit(&s->ctx);
    ma_pcm_rb_uninit(&s->rb);
    free(s);
}
#endif
