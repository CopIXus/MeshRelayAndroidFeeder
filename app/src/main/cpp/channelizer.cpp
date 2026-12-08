#include "channelizer.h"

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <mutex>
#include <vector>

extern "C" {
#include "kiss_fft.h"
}

#define LOG_TAG "FftChannelizer"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kChannelHalfBwHz = 8000.0;
constexpr double kDeviationHz = 5000.0;

int nextPow2(int v) {
    int p = 1;
    while (p < v) p <<= 1;
    return p;
}

int chooseFftSize(double sampleRate) {
    // Target ~1–1.5 kHz bins so ±8 kHz covers several bins.
    int n = static_cast<int>(sampleRate / 1200.0);
    n = nextPow2(std::max(1024, n));
    return std::min(n, 8192);
}

struct ChannelState {
    bool active = false;
    double offsetHz = 0.0;
    double prevI = 1.0;
    double prevQ = 0.0;
    double resampleAcc = 0.0;
    double lpY = 0.0;
    std::vector<float> pcmOut;
    // Baseband IFFT workspace (fixed size once configured).
    int bbSize = 0;
    kiss_fft_cfg ifft = nullptr;
    std::vector<kiss_fft_cpx> bbIn;
    std::vector<kiss_fft_cpx> bbOut;
};

}  // namespace

struct Channelizer {
    double sampleRate = 0;
    int audioRate = 16000;
    int maxChannels = 0;
    int fftSize = 0;
    int hop = 0;
    kiss_fft_cfg fft = nullptr;
    std::vector<kiss_fft_cpx> timeBuf;
    std::vector<kiss_fft_cpx> freqBuf;
    std::vector<float> window;
    std::vector<float> iqRing;  // interleaved pending IQ
    std::vector<ChannelState> channels;
    std::vector<float*> outPtrs;
    std::vector<int> outCounts;
};

Channelizer* channelizer_create(double sampleRate, int audioRate, int maxChannels) {
    if (sampleRate < 1e3 || audioRate < 1000 || maxChannels < 1) return nullptr;
    auto* c = new Channelizer();
    c->sampleRate = sampleRate;
    c->audioRate = audioRate;
    c->maxChannels = maxChannels;
    c->fftSize = chooseFftSize(sampleRate);
    c->hop = c->fftSize / 2;
    c->fft = kiss_fft_alloc(c->fftSize, 0, nullptr, nullptr);
    c->timeBuf.resize(c->fftSize);
    c->freqBuf.resize(c->fftSize);
    c->window.resize(c->fftSize);
    for (int i = 0; i < c->fftSize; ++i) {
        c->window[i] = static_cast<float>(0.5 - 0.5 * std::cos(2.0 * kPi * i / (c->fftSize - 1)));
    }
    c->channels.resize(maxChannels);
    c->outPtrs.resize(maxChannels, nullptr);
    c->outCounts.resize(maxChannels, 0);
    // Baseband size: bins covering ±8 kHz, power of 2, at least 16.
    const double binHz = sampleRate / c->fftSize;
    int halfBins = static_cast<int>(std::ceil(kChannelHalfBwHz / binHz));
    int bb = nextPow2(std::max(16, 2 * halfBins + 1));
    for (auto& ch : c->channels) {
        ch.bbSize = bb;
        ch.ifft = kiss_fft_alloc(bb, 1, nullptr, nullptr);
        ch.bbIn.assign(bb, kiss_fft_cpx{0, 0});
        ch.bbOut.assign(bb, kiss_fft_cpx{0, 0});
    }
    ALOGI("create rate=%.0f audio=%d fft=%d hop=%d bb=%d chans=%d",
          sampleRate, audioRate, c->fftSize, c->hop, bb, maxChannels);
    return c;
}

void channelizer_destroy(Channelizer* c) {
    if (!c) return;
    if (c->fft) kiss_fft_free(c->fft);
    for (auto& ch : c->channels) {
        if (ch.ifft) kiss_fft_free(ch.ifft);
    }
    delete c;
}

void channelizer_set_channel(Channelizer* c, int index, double offsetHz) {
    if (!c || index < 0 || index >= c->maxChannels) return;
    c->channels[index].active = true;
    c->channels[index].offsetHz = offsetHz;
    c->channels[index].prevI = 1.0;
    c->channels[index].prevQ = 0.0;
    c->channels[index].resampleAcc = 0.0;
    c->channels[index].lpY = 0.0;
}

static void processHop(Channelizer* c) {
    const int N = c->fftSize;
    // Load windowed IQ from ring (first 2*N floats = N complex samples).
    for (int i = 0; i < N; ++i) {
        float I = c->iqRing[i * 2];
        float Q = c->iqRing[i * 2 + 1];
        float w = c->window[i];
        c->timeBuf[i].r = I * w;
        c->timeBuf[i].i = Q * w;
    }
    kiss_fft(c->fft, c->timeBuf.data(), c->freqBuf.data());

    const double binHz = c->sampleRate / N;
    const double bbRate = c->sampleRate * (static_cast<double>(c->channels[0].bbSize) / N);
    const double audioStep = bbRate / c->audioRate;
    // One-pole LPF ~8 kHz at baseband rate.
    const double lpAlpha = 1.0 - std::exp(-2.0 * kPi * 8000.0 / bbRate);

    for (int ci = 0; ci < c->maxChannels; ++ci) {
        auto& ch = c->channels[ci];
        if (!ch.active) continue;

        // Center bin for this channel (kiss_fft: bin k = k * fs/N, negative via wrap).
        double centerBin = ch.offsetHz / binHz;
        int center = static_cast<int>(std::lround(centerBin));
        int half = ch.bbSize / 2;
        std::fill(ch.bbIn.begin(), ch.bbIn.end(), kiss_fft_cpx{0, 0});
        for (int k = -half; k < half; ++k) {
            int src = center + k;
            src %= N;
            if (src < 0) src += N;
            int dst = k < 0 ? k + ch.bbSize : k;
            ch.bbIn[dst] = c->freqBuf[src];
        }
        kiss_fft(ch.ifft, ch.bbIn.data(), ch.bbOut.data());

        // Scale IFFT (kiss inverse is unnormalized).
        const float inv = 1.0f / static_cast<float>(ch.bbSize);
        for (int i = 0; i < ch.bbSize; ++i) {
            double I = ch.bbOut[i].r * inv;
            double Q = ch.bbOut[i].i * inv;
            double det = std::atan2(ch.prevI * Q - ch.prevQ * I, ch.prevI * I + ch.prevQ * Q);
            ch.prevI = I;
            ch.prevQ = Q;
            double devHz = det * bbRate / (2.0 * kPi);
            double audio = std::max(-1.0, std::min(1.0, devHz / kDeviationHz));
            ch.lpY += lpAlpha * (audio - ch.lpY);

            ch.resampleAcc += 1.0;
            while (ch.resampleAcc >= audioStep) {
                ch.resampleAcc -= audioStep;
                ch.pcmOut.push_back(static_cast<float>(ch.lpY));
            }
        }
    }

    // Consume hop samples from ring (keep overlap).
    const int dropFloats = c->hop * 2;
    if (static_cast<int>(c->iqRing.size()) >= dropFloats) {
        c->iqRing.erase(c->iqRing.begin(), c->iqRing.begin() + dropFloats);
    }
}

int channelizer_process(Channelizer* c, const float* iqInterleaved, int iqFloatCount,
                        float** outPcmByChannel, int* outSamplesByChannel) {
    if (!c || !iqInterleaved || iqFloatCount < 2) {
        if (c) {
            for (int i = 0; i < c->maxChannels; ++i) {
                outPcmByChannel[i] = nullptr;
                outSamplesByChannel[i] = 0;
            }
        }
        return 0;
    }
    for (auto& ch : c->channels) ch.pcmOut.clear();
    c->iqRing.insert(c->iqRing.end(), iqInterleaved, iqInterleaved + iqFloatCount);
    const int need = c->fftSize * 2;
    while (static_cast<int>(c->iqRing.size()) >= need) {
        processHop(c);
    }
    for (int i = 0; i < c->maxChannels; ++i) {
        auto& ch = c->channels[i];
        if (!ch.pcmOut.empty()) {
            outPcmByChannel[i] = ch.pcmOut.data();
            outSamplesByChannel[i] = static_cast<int>(ch.pcmOut.size());
        } else {
            outPcmByChannel[i] = nullptr;
            outSamplesByChannel[i] = 0;
        }
    }
    return c->maxChannels;
}

extern "C" JNIEXPORT jlong JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeCreate(
        JNIEnv*, jobject, jdouble sampleRate, jint audioRate, jint maxChannels) {
    auto* c = channelizer_create(sampleRate, audioRate, maxChannels);
    return reinterpret_cast<jlong>(c);
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    channelizer_destroy(reinterpret_cast<Channelizer*>(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeSetChannel(
        JNIEnv*, jobject, jlong handle, jint index, jdouble offsetHz) {
    channelizer_set_channel(reinterpret_cast<Channelizer*>(handle), index, offsetHz);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_audio_FftChannelizer_nativeProcess(
        JNIEnv* env, jobject, jlong handle, jfloatArray iq) {
    auto* c = reinterpret_cast<Channelizer*>(handle);
    if (!c || !iq) return nullptr;
    jsize n = env->GetArrayLength(iq);
    std::vector<float> buf(n);
    env->GetFloatArrayRegion(iq, 0, n, buf.data());

    std::vector<float*> outs(c->maxChannels, nullptr);
    std::vector<int> counts(c->maxChannels, 0);
    channelizer_process(c, buf.data(), n, outs.data(), counts.data());

    jclass floatArrCls = env->FindClass("[F");
    jobjectArray result = env->NewObjectArray(c->maxChannels, floatArrCls, nullptr);
    for (int i = 0; i < c->maxChannels; ++i) {
        int m = counts[i];
        jfloatArray arr = env->NewFloatArray(m);
        if (m > 0 && outs[i]) {
            env->SetFloatArrayRegion(arr, 0, m, outs[i]);
        }
        env->SetObjectArrayElement(result, i, arr);
        env->DeleteLocalRef(arr);
    }
    return result;
}
