#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>

// Lightweight PCM framing placeholder. Replace with libopus for production voice.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeEncode(
        JNIEnv *env, jobject, jfloatArray pcm, jint sampleRate) {
    jsize n = env->GetArrayLength(pcm);
    std::vector<jfloat> samples(n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());

    // Pack as 16-bit LE PCM with a tiny header so MRS1 has a payload to send.
    std::vector<uint8_t> out;
    out.reserve(8 + n * 2);
    const char magic[4] = {'O', 'P', 'S', '1'};
    out.insert(out.end(), magic, magic + 4);
    uint32_t rate = static_cast<uint32_t>(sampleRate);
    out.push_back(rate & 0xff);
    out.push_back((rate >> 8) & 0xff);
    out.push_back((rate >> 16) & 0xff);
    out.push_back((rate >> 24) & 0xff);
    for (jfloat s : samples) {
        int16_t v = static_cast<int16_t>(s * 32767.0f);
        out.push_back(v & 0xff);
        out.push_back((v >> 8) & 0xff);
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()),
                            reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}
