/*
 * SpeexDSP 回声消除（MDF 多延迟分块频域自适应滤波 + Preprocess 非线性残余回声抑制）的 JNI 包装。
 *
 * 设计要点：
 * - 固定工作在 16kHz / 单声道 / PCM16 域，每帧 320 采样（20ms），滤波器尾长默认 2400 采样（150ms）；
 * - 必须保持 preprocess 的 denoise=1 才能使残余回声抑制增益（echo_suppress / echo_suppress_active）生效，
 *   因此将通用底噪抑制设成极温和的 -8dB（主降噪交由后面的 RNNoise 负责），把残余回声单讲压到 -45dB、双讲压到 -15dB；
 * - 每次回调处理 1 个或多个 320 采样的帧块，减少 JNI 边界开销；
 * - reset() 在插话打断或停止播报时即时复位滤波器与残余噪声估计，防止旧参考尾音误消近讲人声。
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "speex/speex_echo.h"
#include "speex/speex_preprocess.h"

typedef struct {
    SpeexEchoState *echo;
    SpeexPreprocessState *prep;
    int frameSize;
    int filterLength;
    int sampleRate;
} SpeexAecCtx;

static void configure_preprocess(SpeexPreprocessState *prep, SpeexEchoState *echo) {
    int denoise = 1;
    int noiseSuppress = -8;
    int echoSuppress = -45;
    int echoSuppressActive = -15;
    speex_preprocess_ctl(prep, SPEEX_PREPROCESS_SET_ECHO_STATE, echo);
    speex_preprocess_ctl(prep, SPEEX_PREPROCESS_SET_DENOISE, &denoise);
    speex_preprocess_ctl(prep, SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, &noiseSuppress);
    speex_preprocess_ctl(prep, SPEEX_PREPROCESS_SET_ECHO_SUPPRESS, &echoSuppress);
    speex_preprocess_ctl(prep, SPEEX_PREPROCESS_SET_ECHO_SUPPRESS_ACTIVE, &echoSuppressActive);
}

JNIEXPORT jlong JNICALL
Java_com_lvyoubao_app_data_duplex_SpeexAec_nativeCreate(
        JNIEnv *env, jobject thiz, jint frameSize, jint filterLength, jint sampleRate) {
    (void) env;
    (void) thiz;
    if (frameSize <= 0 || filterLength < frameSize || sampleRate <= 0) {
        return 0L;
    }

    SpeexAecCtx *ctx = (SpeexAecCtx *) calloc(1, sizeof(SpeexAecCtx));
    if (!ctx) return 0L;

    ctx->frameSize = frameSize;
    ctx->filterLength = filterLength;
    ctx->sampleRate = sampleRate;

    ctx->echo = speex_echo_state_init(frameSize, filterLength);
    if (!ctx->echo) {
        free(ctx);
        return 0L;
    }
    int rate = sampleRate;
    speex_echo_ctl(ctx->echo, SPEEX_ECHO_SET_SAMPLING_RATE, &rate);

    ctx->prep = speex_preprocess_state_init(frameSize, sampleRate);
    if (!ctx->prep) {
        speex_echo_state_destroy(ctx->echo);
        free(ctx);
        return 0L;
    }
    configure_preprocess(ctx->prep, ctx->echo);

    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_com_lvyoubao_app_data_duplex_SpeexAec_nativeDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    SpeexAecCtx *ctx = (SpeexAecCtx *) (intptr_t) handle;
    if (!ctx) return;
    if (ctx->prep) speex_preprocess_state_destroy(ctx->prep);
    if (ctx->echo) speex_echo_state_destroy(ctx->echo);
    free(ctx);
}

JNIEXPORT void JNICALL
Java_com_lvyoubao_app_data_duplex_SpeexAec_nativeReset(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    SpeexAecCtx *ctx = (SpeexAecCtx *) (intptr_t) handle;
    if (!ctx) return;
    if (ctx->echo) {
        speex_echo_state_reset(ctx->echo);
    }
    if (ctx->prep) {
        speex_preprocess_state_destroy(ctx->prep);
        ctx->prep = speex_preprocess_state_init(ctx->frameSize, ctx->sampleRate);
        if (ctx->prep && ctx->echo) {
            configure_preprocess(ctx->prep, ctx->echo);
        }
    }
}

JNIEXPORT jint JNICALL
Java_com_lvyoubao_app_data_duplex_SpeexAec_nativeProcess(
        JNIEnv *env, jobject thiz, jlong handle,
        jshortArray micArr, jshortArray refArr, jshortArray outArr,
        jint sampleCount, jboolean enablePostFilter) {
    (void) thiz;
    SpeexAecCtx *ctx = (SpeexAecCtx *) (intptr_t) handle;
    if (!ctx || !ctx->echo || sampleCount <= 0) return -1;

    const int fs = ctx->frameSize;
    if (sampleCount % fs != 0) return -1;

    jshort *mic = (*env)->GetShortArrayElements(env, micArr, NULL);
    jshort *ref = (*env)->GetShortArrayElements(env, refArr, NULL);
    jshort *out = (*env)->GetShortArrayElements(env, outArr, NULL);
    if (!mic || !ref || !out) {
        if (mic) (*env)->ReleaseShortArrayElements(env, micArr, mic, JNI_ABORT);
        if (ref) (*env)->ReleaseShortArrayElements(env, refArr, ref, JNI_ABORT);
        if (out) (*env)->ReleaseShortArrayElements(env, outArr, out, JNI_ABORT);
        return -1;
    }

    const int blocks = sampleCount / fs;
    for (int b = 0; b < blocks; b++) {
        int off = b * fs;
        speex_echo_cancellation(ctx->echo, mic + off, ref + off, out + off);
        if (enablePostFilter && ctx->prep) {
            speex_preprocess_run(ctx->prep, out + off);
        }
    }

    (*env)->ReleaseShortArrayElements(env, micArr, mic, JNI_ABORT);
    (*env)->ReleaseShortArrayElements(env, refArr, ref, JNI_ABORT);
    (*env)->ReleaseShortArrayElements(env, outArr, out, 0);
    return 0;
}
