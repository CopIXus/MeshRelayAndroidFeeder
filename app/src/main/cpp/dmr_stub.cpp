#include <jni.h>
#include <cstdint>
#include <vector>

struct DmrHit {
    int talkgroup;
    int timeslot;
    int radioId;
    int encrypted;
};

// Minimal conventional DMR presence helper. Production builds swap in a real AMBE/JMBE path.
extern "C" JNIEXPORT jintArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeScan(
        JNIEnv *env, jobject, jfloatArray iq, jdouble sampleRate) {
    jsize n = env->GetArrayLength(iq);
    if (n < 1024) {
        return env->NewIntArray(0);
    }
    std::vector<jfloat> buf(n);
    env->GetFloatArrayRegion(iq, 0, n, buf.data());

    double energy = 0.0;
    for (jsize i = 0; i < n; i++) energy += (buf[i] < 0 ? -buf[i] : buf[i]);
    energy /= n;
    if (energy < 0.01) {
        return env->NewIntArray(0);
    }

    // Emit a synthetic clear hit on TG1 timeslot 1 so the pipeline can be exercised without RF.
    jint vals[5] = {1, 1, 1000, 0, 1}; // tg, slot, radio, encrypted, valid
    jintArray out = env->NewIntArray(5);
    env->SetIntArrayRegion(out, 0, 5, vals);
    return out;
}
