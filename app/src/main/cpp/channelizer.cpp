/*
 * JNI (class us.copix.meshrelay.feeder.audio.FftChannelizer, member functions):
 *
 *   external fun nativeCreate(sampleRate: Double, audioRate: Int, maxChannels: Int): Long
 *   external fun nativeDestroy(handle: Long)
 *   external fun nativeSetChannel(handle: Long, index: Int, offsetHz: Double, mode: Int)
 *       // NaN offset = off; mode 0 = NFM, 1 = AM
 *   external fun nativeProcess(handle: Long, iq: FloatArray): Array<FloatArray>
 *       One FloatArray per slot (size maxChannels); unused/idle slots are empty arrays.
 *   external fun nativeRfLevels(handle: Long): FloatArray
 *       dB above noise floor per slot; NaN for inactive.
 */

#include "channelizer.h"

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

extern "C" {
#include "kiss_fft.h"
}

#define LOG_TAG "FftChannelizer"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kTargetBinHz = 1500.0;
constexpr double kMinBasebandRate = 32000.0;
constexpr double kPassHalfHz = 6500.0;
constexpr double kStopHalfHz = 9500.0;
constexpr double kDeviationHz = 5000.0;
constexpr double kAudioTransitionHz = 3000.0;

int nextPow2(int v) {
    int p = 1;
    while (p < v) p <<= 1;
    return p;
}

int chooseFftSize(double sampleRate) {
    int n = nextPow2(std::max(1, static_cast<int>(std::ceil(sampleRate / kTargetBinHz))));
    return std::max(1024, std::min(8192, n));
}

std::vector<float> designLowPass(double rate, double cutoffHz, double transitionHz) {
    int taps = static_cast<int>(std::ceil(3.3 * rate / transitionHz)) | 1;
    taps = std::max(15, std::min(129, taps));
    std::vector<float> h(static_cast<size_t>(taps));
    const double fc = cutoffHz / rate;
    const int mid = taps / 2;
    double sum = 0.0;
    for (int i = 0; i < taps; ++i) {
        int k = i - mid;
        double sinc = (k == 0) ? 2.0 * fc : std::sin(2.0 * kPi * fc * k) / (kPi * k);
        double w = 0.54 - 0.46 * std::cos(2.0 * kPi * i / (taps - 1));
        h[static_cast<size_t>(i)] = static_cast<float>(sinc * w);
        sum += sinc * w;
    }
    for (auto& v : h) v = static_cast<float>(v / sum);
    return h;
}

struct ChannelSlot {
    bool active = false;
    int mode = 0; // 0 NFM, 1 AM
    double offsetHz = 0.0;
    int k0 = 0;
    std::vector<int> srcBin;
    std::vector<float> weight;
    std::vector<kiss_fft_cpx> bbIn;
    std::vector<kiss_fft_cpx> bbOut;
    std::vector<kiss_fft_cpx> tail;
    bool haveTail = false;

    double fineR = 1.0, fineI = 0.0;
    double fineStepR = 1.0, fineStepI = 0.0;
    int fineRenorm = 0;

    float prevR = 1.0f, prevI = 0.0f;
    double amDc = 0.0;
    // AM RF squelch: power vs noise floor. Floor only adapts while closed so a
    // continuous carrier (ATIS) does not raise the floor into itself.
    double amPow = 0.0;
    double amFloor = 0.0;
    bool amCarrier = false;

    // Per-channel RF level: smoothed baseband power vs noise floor (dB).
    double rfPow = 0.0;
    double rfFloor = 0.0;
    float rfDb = -99.0f;

    std::vector<float> firHist;
    int firPos = 0;

    double tNext = 0.0;
    float prevY = 0.0f;

    std::vector<float> pcm;
};

}  // namespace

struct Channelizer {
    double sampleRate = 0.0;
    int audioRate = 16000;
    int maxChannels = 0;
    int fftSize = 0;
    int hop = 0;
    int bbSize = 0;
    double binHz = 0.0;
    double bbRate = 0.0;
    double resampleStep = 1.0;
    kiss_fft_cfg fwd = nullptr;
    kiss_fft_cfg inv = nullptr;
    std::vector<float> window;
    std::vector<float> synthWindow;
    std::vector<kiss_fft_cpx> input;
    size_t inputHead = 0;
    std::vector<kiss_fft_cpx> timeBuf;
    std::vector<kiss_fft_cpx> freqBuf;
    std::vector<float> audioFir;
    int64_t block = 0;
    std::vector<ChannelSlot> slots;
};

namespace {

void resetSlotState(Channelizer* c, ChannelSlot& s) {
    s.bbIn.assign(static_cast<size_t>(c->bbSize), kiss_fft_cpx{0, 0});
    s.bbOut.assign(static_cast<size_t>(c->bbSize), kiss_fft_cpx{0, 0});
    s.tail.assign(static_cast<size_t>(c->bbSize / 2), kiss_fft_cpx{0, 0});
    s.haveTail = false;
    s.fineR = 1.0;
    s.fineI = 0.0;
    s.fineRenorm = 0;
    s.prevR = 1.0f;
    s.prevI = 0.0f;
    s.amDc = 0.0;
    s.amPow = 0.0;
    s.amFloor = 0.0;
    s.amCarrier = false;
    s.rfPow = 0.0;
    s.rfFloor = 0.0;
    s.rfDb = -99.0f;
    s.firHist.assign(c->audioFir.size() * 2, 0.0f);
    s.firPos = 0;
    s.tNext = 0.0;
    s.prevY = 0.0f;
    s.pcm.clear();
}

/** Linear to +/-kKnee, then a tanh knee that never exceeds +/-1 (no flat-top clicks). */
float softLimit(float v) {
    constexpr float kKnee = 0.8f;
    constexpr float kRoom = 1.0f - kKnee;
    float a = std::fabs(v);
    if (a <= kKnee) return v;
    float out = kKnee + kRoom * std::tanh((a - kKnee) / kRoom);
    return v < 0.0f ? -out : out;
}

void emitBaseband(Channelizer* c, ChannelSlot& s, float zr, float zi) {
    // Residual shift: channel center sits between FFT bins.
    float r = static_cast<float>(zr * s.fineR - zi * s.fineI);
    float i = static_cast<float>(zr * s.fineI + zi * s.fineR);
    double nr = s.fineR * s.fineStepR - s.fineI * s.fineStepI;
    double ni = s.fineR * s.fineStepI + s.fineI * s.fineStepR;
    s.fineR = nr;
    s.fineI = ni;
    if (++s.fineRenorm >= 1024) {
        s.fineRenorm = 0;
        double mag = std::sqrt(s.fineR * s.fineR + s.fineI * s.fineI);
        if (mag > 0) {
            s.fineR /= mag;
            s.fineI /= mag;
        }
    }

    // RF power (I^2+Q^2) vs adaptive floor — same metric for NFM and AM.
    const double p = static_cast<double>(r) * r + static_cast<double>(i) * i;
    s.rfPow = s.rfPow * 0.995 + p * 0.005;
    const bool strong = s.rfFloor > 0.0 && s.rfPow > s.rfFloor * 4.0;
    if (!strong) {
        if (s.rfFloor <= 0.0) s.rfFloor = s.rfPow;
        else s.rfFloor = s.rfFloor * 0.998 + s.rfPow * 0.002;
    }
    const double floor = std::max(s.rfFloor, 1e-18);
    s.rfDb = static_cast<float>(10.0 * std::log10(std::max(s.rfPow, 1e-18) / floor));

    float audio;
    if (s.mode == 1) {
        // AM envelope normalized by carrier; mute when CNR is at the noise floor.
        float mag = std::sqrt(r * r + i * i);
        s.amDc = s.amDc * 0.995 + mag * 0.005;
        s.amPow = s.rfPow;
        s.amFloor = s.rfFloor;
        const double openAbove = s.amFloor * 6.0 + 1e-8;
        const double closeBelow = s.amFloor * 3.0 + 5e-9;
        if (s.amCarrier) {
            if (s.amPow < closeBelow) s.amCarrier = false;
        } else if (s.amPow > openAbove) {
            s.amCarrier = true;
        }
        const float carrier = static_cast<float>(std::max(s.amDc, 1e-6));
        audio = s.amCarrier ? (mag - static_cast<float>(s.amDc)) / carrier : 0.0f;
    } else {
        float dot = r * s.prevR + i * s.prevI;
        float cross = i * s.prevR - r * s.prevI;
        s.prevR = r;
        s.prevI = i;
        float det = (dot == 0.0f && cross == 0.0f) ? 0.0f : std::atan2(cross, dot);
        audio = static_cast<float>(det * c->bbRate / (2.0 * kPi) / kDeviationHz);
    }

    const int taps = static_cast<int>(c->audioFir.size());
    s.firHist[static_cast<size_t>(s.firPos)] = audio;
    s.firHist[static_cast<size_t>(s.firPos + taps)] = audio;
    s.firPos = (s.firPos + 1) % taps;
    const float* h = c->audioFir.data();
    const float* x = s.firHist.data() + s.firPos;
    float y = 0.0f;
    for (int k = 0; k < taps; ++k) y += h[k] * x[k];

    s.tNext -= 1.0;
    while (s.tNext <= 0.0) {
        float frac = static_cast<float>(1.0 + s.tNext);
        float v = s.prevY + frac * (y - s.prevY);
        s.pcm.push_back(softLimit(v));
        s.tNext += c->resampleStep;
    }
    s.prevY = y;
}

void processBlock(Channelizer* c) {
    const int N = c->fftSize;
    const int M = c->bbSize;
    const kiss_fft_cpx* in = c->input.data() + c->inputHead;
    for (int n = 0; n < N; ++n) {
        float w = c->window[static_cast<size_t>(n)];
        c->timeBuf[static_cast<size_t>(n)].r = in[n].r * w;
        c->timeBuf[static_cast<size_t>(n)].i = in[n].i * w;
    }
    kiss_fft(c->fwd, c->timeBuf.data(), c->freqBuf.data());

    const float scale = 1.0f / static_cast<float>(N);
    for (auto& s : c->slots) {
        if (!s.active) continue;
        for (int j = 0; j < M; ++j) {
            const kiss_fft_cpx& X = c->freqBuf[static_cast<size_t>(s.srcBin[static_cast<size_t>(j)])];
            float w = s.weight[static_cast<size_t>(j)];
            s.bbIn[static_cast<size_t>(j)].r = X.r * w;
            s.bbIn[static_cast<size_t>(j)].i = X.i * w;
        }
        kiss_fft(c->inv, s.bbIn.data(), s.bbOut.data());

        // Block b starts at global sample b*hop; shifting bin k0 to DC in block-local time
        // leaves a phase of exp(+j*2*pi*k0*b*hop/N) that must be removed for continuity.
        int64_t kk = ((static_cast<int64_t>(s.k0) % N) + N) % N;
        int64_t prod = (kk * (c->block % N)) % N;
        prod = (prod * c->hop) % N;
        double ang = -2.0 * kPi * static_cast<double>(prod) / N;
        float rr = static_cast<float>(std::cos(ang)) * scale;
        float ri = static_cast<float>(std::sin(ang)) * scale;

        // Synthesis half of the sqrt-Hann WOLA pair: tapers the circular-convolution wrap
        // at both block edges so overlap-add has no seam at the hop rate.
        const int half = M / 2;
        for (int m = 0; m < M; ++m) {
            kiss_fft_cpx& z = s.bbOut[static_cast<size_t>(m)];
            const float ws = c->synthWindow[static_cast<size_t>(m)];
            float zr = (z.r * rr - z.i * ri) * ws;
            float zi = (z.r * ri + z.i * rr) * ws;
            z.r = zr;
            z.i = zi;
        }
        if (s.haveTail) {
            for (int m = 0; m < half; ++m) {
                emitBaseband(c, s,
                             s.tail[static_cast<size_t>(m)].r + s.bbOut[static_cast<size_t>(m)].r,
                             s.tail[static_cast<size_t>(m)].i + s.bbOut[static_cast<size_t>(m)].i);
            }
        }
        for (int m = 0; m < half; ++m) s.tail[static_cast<size_t>(m)] = s.bbOut[static_cast<size_t>(m + half)];
        s.haveTail = true;
    }

    c->inputHead += static_cast<size_t>(c->hop);
    c->block++;
}

}  // namespace

Channelizer* channelizer_create(double sampleRate, int audioRate, int maxChannels) {
    if (!(sampleRate >= 8000.0) || audioRate < 4000 || maxChannels < 1) return nullptr;
    auto* c = new Channelizer();
    c->sampleRate = sampleRate;
    c->audioRate = audioRate;
    c->maxChannels = maxChannels;
    c->fftSize = chooseFftSize(sampleRate);
    c->hop = c->fftSize / 2;
    c->binHz = sampleRate / c->fftSize;
    c->bbSize = std::max(8, std::min(c->fftSize, nextPow2(static_cast<int>(std::ceil(kMinBasebandRate / c->binHz)))));
    c->bbRate = sampleRate * c->bbSize / c->fftSize;
    c->resampleStep = c->bbRate / audioRate;
    c->fwd = kiss_fft_alloc(c->fftSize, 0, nullptr, nullptr);
    c->inv = kiss_fft_alloc(c->bbSize, 1, nullptr, nullptr);
    // sqrt-Hann analysis x sqrt-Hann synthesis = periodic Hann, which sums to exactly 1 at
    // 50 % overlap. Synthesis samples sit on the decimated grid (n = m * N / M).
    c->window.resize(static_cast<size_t>(c->fftSize));
    for (int n = 0; n < c->fftSize; ++n) {
        c->window[static_cast<size_t>(n)] = static_cast<float>(std::sin(kPi * n / c->fftSize));
    }
    c->synthWindow.resize(static_cast<size_t>(c->bbSize));
    for (int m = 0; m < c->bbSize; ++m) {
        c->synthWindow[static_cast<size_t>(m)] = static_cast<float>(std::sin(kPi * m / c->bbSize));
    }
    c->timeBuf.resize(static_cast<size_t>(c->fftSize));
    c->freqBuf.resize(static_cast<size_t>(c->fftSize));
    double cutoff = std::min(6000.0, 0.42 * audioRate);
    c->audioFir = designLowPass(c->bbRate, cutoff, kAudioTransitionHz);
    c->slots.resize(static_cast<size_t>(maxChannels));
    for (auto& s : c->slots) resetSlotState(c, s);
    ALOGI("create fs=%.0f audio=%d fft=%d hop=%d bin=%.1fHz bb=%d bbRate=%.0f taps=%zu slots=%d",
          sampleRate, audioRate, c->fftSize, c->hop, c->binHz, c->bbSize, c->bbRate,
          c->audioFir.size(), maxChannels);
    return c;
}

void channelizer_destroy(Channelizer* c) {
    if (!c) return;
    kiss_fft_free(c->fwd);
    kiss_fft_free(c->inv);
    delete c;
}

void channelizer_set_channel(Channelizer* c, int index, double offsetHz, int mode) {
    if (!c || index < 0 || index >= c->maxChannels) return;
    ChannelSlot& s = c->slots[static_cast<size_t>(index)];
    const int useMode = (mode == 1) ? 1 : 0;
    if (std::isnan(offsetHz) || std::fabs(offsetHz) + kStopHalfHz >= c->sampleRate / 2.0) {
        s.active = false;
        s.pcm.clear();
        return;
    }
    if (s.active && s.offsetHz == offsetHz && s.mode == useMode) return;

    const int N = c->fftSize;
    const int M = c->bbSize;
    s.mode = useMode;
    s.offsetHz = offsetHz;
    s.k0 = static_cast<int>(std::lround(offsetHz / c->binHz));
    s.srcBin.assign(static_cast<size_t>(M), 0);
    s.weight.assign(static_cast<size_t>(M), 0.0f);
    for (int j = 0; j < M; ++j) {
        int rel = j < M / 2 ? j : j - M;
        int bin = ((s.k0 + rel) % N + N) % N;
        double fRel = std::fabs((s.k0 + rel) * c->binHz - offsetHz);
        double w = 0.0;
        if (fRel <= kPassHalfHz) {
            w = 1.0;
        } else if (fRel < kStopHalfHz) {
            w = 0.5 + 0.5 * std::cos(kPi * (fRel - kPassHalfHz) / (kStopHalfHz - kPassHalfHz));
        }
        s.srcBin[static_cast<size_t>(j)] = bin;
        s.weight[static_cast<size_t>(j)] = static_cast<float>(w);
    }
    double residualHz = offsetHz - s.k0 * c->binHz;
    double step = -2.0 * kPi * residualHz / c->bbRate;
    s.fineStepR = std::cos(step);
    s.fineStepI = std::sin(step);
    resetSlotState(c, s);
    s.active = true;
}

int channelizer_process(Channelizer* c, const float* iqInterleaved, int iqFloatCount,
                        float** outPcmByChannel, int* outSamplesByChannel) {
    if (!c) return 0;
    for (auto& s : c->slots) s.pcm.clear();
    if (iqInterleaved && iqFloatCount >= 2) {
        const int pairs = iqFloatCount / 2;
        c->input.reserve(c->input.size() + static_cast<size_t>(pairs));
        for (int n = 0; n < pairs; ++n) {
            c->input.push_back(kiss_fft_cpx{iqInterleaved[2 * n], iqInterleaved[2 * n + 1]});
        }
        while (c->input.size() - c->inputHead >= static_cast<size_t>(c->fftSize)) {
            processBlock(c);
        }
        if (c->inputHead > 0) {
            c->input.erase(c->input.begin(), c->input.begin() + static_cast<long>(c->inputHead));
            c->inputHead = 0;
        }
    }
    for (int i = 0; i < c->maxChannels; ++i) {
        ChannelSlot& s = c->slots[static_cast<size_t>(i)];
        bool has = s.active && !s.pcm.empty();
        if (outPcmByChannel) outPcmByChannel[i] = has ? s.pcm.data() : nullptr;
        if (outSamplesByChannel) outSamplesByChannel[i] = has ? static_cast<int>(s.pcm.size()) : 0;
    }
    return c->maxChannels;
}

int channelizer_rf_levels(Channelizer* c, float* rfDbOverFloor) {
    if (!c || !rfDbOverFloor) return 0;
    for (int i = 0; i < c->maxChannels; ++i) {
        ChannelSlot& s = c->slots[static_cast<size_t>(i)];
        rfDbOverFloor[i] = s.active ? s.rfDb : NAN;
    }
    return c->maxChannels;
}

extern "C" JNIEXPORT jlong JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeCreate(
        JNIEnv*, jobject, jdouble sampleRate, jint audioRate, jint maxChannels) {
    return reinterpret_cast<jlong>(channelizer_create(sampleRate, audioRate, maxChannels));
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    channelizer_destroy(reinterpret_cast<Channelizer*>(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeSetChannel(
        JNIEnv*, jobject, jlong handle, jint index, jdouble offsetHz, jint mode) {
    channelizer_set_channel(reinterpret_cast<Channelizer*>(handle), index, offsetHz, mode);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeProcess(
        JNIEnv* env, jobject, jlong handle, jfloatArray iq) {
    jclass floatArrCls = env->FindClass("[F");
    auto* c = reinterpret_cast<Channelizer*>(handle);
    if (!c) return env->NewObjectArray(0, floatArrCls, nullptr);

    std::vector<float*> outs(static_cast<size_t>(c->maxChannels), nullptr);
    std::vector<int> counts(static_cast<size_t>(c->maxChannels), 0);
    jsize n = iq ? env->GetArrayLength(iq) : 0;
    float* src = n > 0 ? static_cast<float*>(env->GetPrimitiveArrayCritical(iq, nullptr)) : nullptr;
    channelizer_process(c, src, src ? static_cast<int>(n) : 0, outs.data(), counts.data());
    if (src) env->ReleasePrimitiveArrayCritical(iq, src, JNI_ABORT);

    jobjectArray result = env->NewObjectArray(c->maxChannels, floatArrCls, nullptr);
    for (int i = 0; i < c->maxChannels; ++i) {
        int m = counts[static_cast<size_t>(i)];
        jfloatArray arr = env->NewFloatArray(m);
        if (m > 0) env->SetFloatArrayRegion(arr, 0, m, outs[static_cast<size_t>(i)]);
        env->SetObjectArrayElement(result, i, arr);
        env->DeleteLocalRef(arr);
    }
    return result;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeRfLevels(
        JNIEnv* env, jobject, jlong handle) {
    auto* c = reinterpret_cast<Channelizer*>(handle);
    if (!c) return env->NewFloatArray(0);
    std::vector<float> levels(static_cast<size_t>(c->maxChannels), NAN);
    channelizer_rf_levels(c, levels.data());
    jfloatArray arr = env->NewFloatArray(c->maxChannels);
    env->SetFloatArrayRegion(arr, 0, c->maxChannels, levels.data());
    return arr;
}
