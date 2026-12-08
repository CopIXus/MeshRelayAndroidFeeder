#include <jni.h>

#include <opus.h>

#include <cstdint>
#include <cstring>
#include <mutex>
#include <unordered_map>
#include <vector>

/**
 * Real libopus 20 ms frames. No OPS1 header — raw Opus packets only.
 *
 * OpusEncoder.kt calls nativeEncode(pcm, sampleRate) per channel instance.
 * We key encoder state by the Java object identity (jobject as key via NewGlobalRef
 * is heavy); instead we use a mutex-guarded map keyed by a stable id stamped on
 * first call via the jobject pointer value for the lifetime of the Kotlin object.
 *
 * Frame size = sampleRate / 50 (20 ms). Incomplete frames stay buffered.
 */

namespace {

struct EncState {
    OpusEncoder* enc = nullptr;
    int sampleRate = 0;
    int frameSamples = 0;
    std::vector<float> pending;
    std::vector<int16_t> pcm16;
};

std::mutex gMu;
// Keyed by raw jobject pointer from the Kotlin OpusEncoder instance.
std::unordered_map<jlong, EncState> gEncoders;

EncState& getState(jobject thiz, int sampleRate) {
    jlong key = reinterpret_cast<jlong>(thiz);
    auto& st = gEncoders[key];
    if (!st.enc || st.sampleRate != sampleRate) {
        if (st.enc) {
            opus_encoder_destroy(st.enc);
            st.enc = nullptr;
        }
        int err = 0;
        st.enc = opus_encoder_create(sampleRate, 1, OPUS_APPLICATION_VOIP, &err);
        if (!st.enc || err != OPUS_OK) {
            st.enc = nullptr;
            return st;
        }
        opus_encoder_ctl(st.enc, OPUS_SET_BITRATE(16000));
        opus_encoder_ctl(st.enc, OPUS_SET_COMPLEXITY(5));
        st.sampleRate = sampleRate;
        st.frameSamples = sampleRate / 50;
        if (st.frameSamples < 1) st.frameSamples = 1;
        st.pcm16.resize(st.frameSamples);
        st.pending.clear();
    }
    return st;
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeEncode(
        JNIEnv* env, jobject thiz, jfloatArray pcm, jint sampleRate) {
    if (!pcm || sampleRate < 8000) {
        return env->NewByteArray(0);
    }
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> samples(n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());

    std::lock_guard<std::mutex> lock(gMu);
    EncState& st = getState(thiz, sampleRate);
    if (!st.enc) {
        return env->NewByteArray(0);
    }

    st.pending.insert(st.pending.end(), samples.begin(), samples.end());
    std::vector<uint8_t> out;
    unsigned char packet[1275];

    while (static_cast<int>(st.pending.size()) >= st.frameSamples) {
        for (int i = 0; i < st.frameSamples; ++i) {
            float x = st.pending[i];
            if (x > 1.f) x = 1.f;
            else if (x < -1.f) x = -1.f;
            st.pcm16[i] = static_cast<int16_t>(x * 32767.f);
        }
        st.pending.erase(st.pending.begin(), st.pending.begin() + st.frameSamples);
        int nb = opus_encode(st.enc, st.pcm16.data(), st.frameSamples, packet, 1275);
        if (nb > 0) {
            out.insert(out.end(), packet, packet + nb);
        }
    }

    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
    if (!out.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()),
                                reinterpret_cast<const jbyte*>(out.data()));
    }
    return arr;
}
