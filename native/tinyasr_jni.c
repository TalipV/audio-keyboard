/* The bridge between dev.yazin.keyboard.engine.voice.TinyAsrNative and tinyasr's C API (tools/build_tinyasr.sh). */
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

#define JNI_FN(name) JNICALL Java_dev_yazin_keyboard_engine_voice_TinyAsrNative_##name

static void fail(JNIEnv *env, const char *why) {
    jclass c = (*env)->FindClass(env, "java/io/IOException");
    if (c != NULL) (*env)->ThrowNew(env, c, why);
}

/* A UTF-8 byte array as a C string (JNI's own strings are modified UTF-8); the caller frees it. NULL: out of memory. */
static char *utf8(JNIEnv *env, jbyteArray a) {
    jsize n = (*env)->GetArrayLength(env, a);
    char *s = malloc((size_t)n + 1);
    if (s == NULL) return NULL;
    (*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)s);
    s[n] = 0;
    return s;
}

/* From tinyasr.h: pins this thread to the phone's fast cores, whose number it returns (0: unknown, nothing pinned). */
static int pin_to_big_cores(void) {
#ifdef __ANDROID__
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++)
        if (max > 0 && cap[i] * 10 >= max * 9) { CPU_SET(i, &set); big++; }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
#else
    return 0;
#endif
}

JNIEXPORT jlong JNI_FN(load)(JNIEnv *env, jclass c, jbyteArray asr, jbyteArray vad) {
    (void)c;
    char err[512] = "out of memory";
    char *a = utf8(env, asr), *v = utf8(env, vad);
    tinyasr_models *m = a != NULL && v != NULL ? tinyasr_load_file(a, v, err, sizeof err) : NULL;
    free(a);
    free(v);
    if (m == NULL) {
        fail(env, err);
        return 0;
    }
    int big = pin_to_big_cores();
    tinyasr_set_threads(m, big > 0 ? (uint32_t)big : 1);
    return (jlong)(intptr_t)m;
}

/* The recognized pieces, one JSON array of words per line. */
JNIEXPORT jbyteArray JNI_FN(transcribe)(JNIEnv *env, jclass c, jlong models, jbyteArray lang, jshortArray pcm, jbyteArray hints) {
    (void)c;
    char err[512] = "out of memory";
    jsize n = (*env)->GetArrayLength(env, pcm);
    char *l = utf8(env, lang), *h = utf8(env, hints);
    jshort *s = malloc(((size_t)n + 1) * sizeof *s);
    float *x = malloc(((size_t)n + 1) * sizeof *x);
    tinyasr_file *f = NULL;
    if (l != NULL && h != NULL && s != NULL && x != NULL) {
        (*env)->GetShortArrayRegion(env, pcm, 0, n, s);
        for (jsize i = 0; i < n; i++) x[i] = (float)s[i] / 32768.0f;
        f = tinyasr_file_new((const tinyasr_models *)(intptr_t)models, l, 0, err, sizeof err);
    }
    char *out = NULL;
    size_t len = 0;
    int ok = f != NULL;
    if (ok) {
        if (h[0] != 0) tinyasr_file_set_context(f, NULL, h, NULL, 0);
        tinyasr_file_push(f, x, (size_t)n);
        tinyasr_file_finish(f);
        const char *piece;
        while (ok && (piece = tinyasr_file_next(f)) != NULL) {
            size_t k = strlen(piece);
            char *more = realloc(out, len + k + 1);
            if (more == NULL) {
                ok = 0;
                break;
            }
            out = more;
            memcpy(out + len, piece, k);
            out[len + k] = '\n';
            len += k + 1;
        }
    }
    tinyasr_file_free(f);
    free(l);
    free(h);
    free(s);
    free(x);
    jbyteArray r = NULL;
    if (!ok) fail(env, err);
    else if ((r = (*env)->NewByteArray(env, (jsize)len)) != NULL && len > 0)
        (*env)->SetByteArrayRegion(env, r, 0, (jsize)len, (const jbyte *)out);
    free(out);
    return r;
}

JNIEXPORT void JNI_FN(free)(JNIEnv *env, jclass c, jlong models) {
    (void)env;
    (void)c;
    tinyasr_free((tinyasr_models *)(intptr_t)models);
}
