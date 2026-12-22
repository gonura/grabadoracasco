#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "rnnoise.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define SAMPLE_RATE_HZ 48000.0f
#define HPF_CUTOFF_HZ  85.0f
#define HPF_Q          0.70710678f
#define LIMITER_KNEE   27852.0f
#define MAX_PCM_VAL    32767.0f

typedef struct {
    float b0, b1, b2;
    float a1, a2;
    float z1, z2;
} BiquadFilter;

typedef struct {
    float env;
    float attack;
    float release;
    float threshold;
    float ratio;
    float makeup;
} VoiceCompressor;

typedef struct {
    DenoiseState *rnnoise;
    int frame_size;
    float *in_buf;
    float *out_buf;
    BiquadFilter hpf;
    VoiceCompressor comp;
} CascoDspContext;

static void init_highpass(BiquadFilter *f, float sample_rate, float cutoff_hz, float q) {
    float omega = 2.0f * (float)M_PI * cutoff_hz / sample_rate;
    float cos_w = cosf(omega);
    float sin_w = sinf(omega);
    float alpha = sin_w / (2.0f * q);
    float a0 = 1.0f + alpha;

    f->b0 = ((1.0f + cos_w) * 0.5f) / a0;
    f->b1 = (-(1.0f + cos_w)) / a0;
    f->b2 = ((1.0f + cos_w) * 0.5f) / a0;
    f->a1 = (-2.0f * cos_w) / a0;
    f->a2 = (1.0f - alpha) / a0;
    f->z1 = 0.0f;
    f->z2 = 0.0f;
}

static void init_compressor(VoiceCompressor *c, float sample_rate) {
    c->env = 0.0f;
    c->attack = expf(-1.0f / (0.006f * sample_rate));
    c->release = expf(-1.0f / (0.120f * sample_rate));
    c->threshold = 0.16f; /* ~ -16 dBFS */
    c->ratio = 3.0f;
    c->makeup = 1.28f;    /* ~ +2.1 dB */
}

static inline float process_biquad(BiquadFilter *f, float x) {
    float y = f->b0 * x + f->z1;
    f->z1 = f->b1 * x - f->a1 * y + f->z2;
    f->z2 = f->b2 * x - f->a2 * y;
    return y;
}

static inline float process_compressor(VoiceCompressor *c, float sample) {
    float level = fabsf(sample) / 32768.0f;
    float coeff = (level > c->env) ? c->attack : c->release;
    c->env = coeff * c->env + (1.0f - coeff) * level;

    float gain = c->makeup;
    if (c->env > c->threshold) {
        float over_db = 20.0f * log10f(c->env / c->threshold);
        float reduced_db = over_db * (1.0f - 1.0f / c->ratio);
        gain *= powf(10.0f, -reduced_db / 20.0f);
    }
    return sample * gain;
}

static inline float soft_limit(float x) {
    float abs_x = fabsf(x);
    if (abs_x <= LIMITER_KNEE) {
        return x;
    }
    float headroom = MAX_PCM_VAL - LIMITER_KNEE;
    float over = (abs_x - LIMITER_KNEE) / headroom;
    float limited = LIMITER_KNEE + headroom * tanhf(over);
    return x >= 0.0f ? limited : -limited;
}

static void destroy_context(CascoDspContext *ctx) {
    if (!ctx) return;
    if (ctx->rnnoise) {
        rnnoise_destroy(ctx->rnnoise);
    }
    free(ctx->in_buf);
    free(ctx->out_buf);
    free(ctx);
}

JNIEXPORT jlong JNICALL
Java_com_gonura_grabadoracasco_audio_NativeAudioDsp_nativeCreate(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;

    CascoDspContext *ctx = (CascoDspContext *)calloc(1, sizeof(CascoDspContext));
    if (!ctx) return 0;

    ctx->frame_size = rnnoise_get_frame_size();
    if (ctx->frame_size <= 0) {
        destroy_context(ctx);
        return 0;
    }

    ctx->in_buf = (float *)malloc(sizeof(float) * (size_t)ctx->frame_size);
    ctx->out_buf = (float *)malloc(sizeof(float) * (size_t)ctx->frame_size);
    ctx->rnnoise = rnnoise_create(NULL);

    if (!ctx->in_buf || !ctx->out_buf || !ctx->rnnoise) {
        destroy_context(ctx);
        return 0;
    }

    init_highpass(&ctx->hpf, SAMPLE_RATE_HZ, HPF_CUTOFF_HZ, HPF_Q);
    init_compressor(&ctx->comp, SAMPLE_RATE_HZ);
    return (jlong)(intptr_t)ctx;
}

JNIEXPORT jint JNICALL
Java_com_gonura_grabadoracasco_audio_NativeAudioDsp_nativeGetFrameSize(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)rnnoise_get_frame_size();
}

JNIEXPORT jfloat JNICALL
Java_com_gonura_grabadoracasco_audio_NativeAudioDsp_nativeProcess(
        JNIEnv *env,
        jclass clazz,
        jlong handle,
        jshortArray pcm_array,
        jint sample_count,
        jboolean enable_hpf,
        jboolean enable_rnnoise,
        jboolean enable_compressor,
        jfloat gain_db
) {
    (void)clazz;
    CascoDspContext *ctx = (CascoDspContext *)(intptr_t)handle;
    if (!ctx || !pcm_array || sample_count <= 0) {
        return 0.0f;
    }

    jsize array_len = (*env)->GetArrayLength(env, pcm_array);
    if (sample_count > array_len) {
        sample_count = array_len;
    }

    jshort *samples = (*env)->GetShortArrayElements(env, pcm_array, NULL);
    if (!samples) {
        return 0.0f;
    }

    float linear_gain = (fabsf(gain_db) < 0.01f) ? 1.0f : powf(10.0f, gain_db / 20.0f);
    float vad_sum = 0.0f;
    int vad_frames = 0;

    int offset = 0;
    while (offset < sample_count) {
        int block = sample_count - offset;
        if (block > ctx->frame_size) {
            block = ctx->frame_size;
        }

        for (int i = 0; i < block; i++) {
            float s = (float)samples[offset + i];
            if (enable_hpf) {
                s = process_biquad(&ctx->hpf, s);
            }
            ctx->in_buf[i] = s;
        }
        for (int i = block; i < ctx->frame_size; i++) {
            ctx->in_buf[i] = 0.0f;
        }

        float *stage_out = ctx->in_buf;
        if (enable_rnnoise) {
            float vad = rnnoise_process_frame(ctx->rnnoise, ctx->out_buf, ctx->in_buf);
            if (isfinite(vad)) {
                vad_sum += vad;
                vad_frames++;
            }
            stage_out = ctx->out_buf;
        }

        for (int i = 0; i < block; i++) {
            float s = stage_out[i];
            if (!isfinite(s)) {
                s = 0.0f;
            }
            if (enable_compressor) {
                s = process_compressor(&ctx->comp, s);
            }
            s = soft_limit(s * linear_gain);
            if (s > MAX_PCM_VAL) s = MAX_PCM_VAL;
            if (s < -32768.0f) s = -32768.0f;
            samples[offset + i] = (jshort)lrintf(s);
        }

        offset += block;
    }

    (*env)->ReleaseShortArrayElements(env, pcm_array, samples, 0);
    return vad_frames > 0 ? (vad_sum / (float)vad_frames) : 0.0f;
}

JNIEXPORT void JNICALL
Java_com_gonura_grabadoracasco_audio_NativeAudioDsp_nativeReset(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    CascoDspContext *ctx = (CascoDspContext *)(intptr_t)handle;
    if (!ctx) return;

    if (ctx->rnnoise) {
        rnnoise_destroy(ctx->rnnoise);
        ctx->rnnoise = rnnoise_create(NULL);
    }
    ctx->hpf.z1 = 0.0f;
    ctx->hpf.z2 = 0.0f;
    ctx->comp.env = 0.0f;
}

JNIEXPORT void JNICALL
Java_com_gonura_grabadoracasco_audio_NativeAudioDsp_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    CascoDspContext *ctx = (CascoDspContext *)(intptr_t)handle;
    destroy_context(ctx);
}
