/*
 * Airspy raw stream -> complex baseband, equivalent to libairspy's iqconverter_float.
 *
 * The Airspy does not send IQ. With packing off, each USB word is one unsigned 12-bit
 * REAL ADC sample at twice the IQ rate (20 MSPS for "10 MSPS"), with the tuner IF at
 * fs_adc / 4. libairspy removes DC, translates by fs/4 (sign pattern -,-,+,+), half-band
 * filters one branch and delays the other, then emits even/odd samples as I/Q.
 *
 * JNI (class us.copix.meshrelay.feeder.sdr.AirspyIqConverter, member functions):
 *   external fun nativeCreate(): Long
 *   external fun nativeDestroy(handle: Long)
 *   external fun nativeConvert(handle: Long, raw: ByteBuffer, bytes: Int, out: FloatArray): Int
 *       raw is a direct buffer of little-endian uint16 samples. Writes interleaved I,Q
 *       floats (bytes / 2 floats) and returns the count written.
 */

#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace {

constexpr double kPi = 3.14159265358979323846;
// 47-tap half-band low-pass (fs_adc/4 cutoff). Its even taps form the 24-tap I-branch
// half-sample interpolator; its centre tap becomes a 12-sample delay on Q.
constexpr int kHalfBandTaps = 47;
constexpr int kBranchTaps = (kHalfBandTaps + 1) / 2;
constexpr int kQDelay = kBranchTaps / 2;
constexpr float kDcAlpha = 1e-3f;

struct AirspyIq {
    float taps[kBranchTaps];
    float iHist[kBranchTaps * 2];
    int iPos = 0;
    float qHist[kQDelay];
    int qPos = 0;
    float dc = 0.0f;
    uint32_t n = 0;

    AirspyIq() {
        const int mid = kHalfBandTaps / 2;
        double sum = 0.0;
        double g[kBranchTaps];
        for (int u = 0; u < kBranchTaps; ++u) {
            int t = 2 * u;
            double x = (t - mid) / 2.0;
            double sinc = std::sin(kPi * x) / (kPi * x);
            double w = 0.42 - 0.5 * std::cos(2.0 * kPi * t / (kHalfBandTaps - 1)) +
                       0.08 * std::cos(4.0 * kPi * t / (kHalfBandTaps - 1));
            g[u] = sinc * w;
            sum += g[u];
        }
        for (int u = 0; u < kBranchTaps; ++u) taps[u] = static_cast<float>(g[u] / sum);
        std::memset(iHist, 0, sizeof(iHist));
        std::memset(qHist, 0, sizeof(qHist));
    }

    int convert(const uint8_t* raw, int bytes, float* out) {
        const int pairs = bytes / 4;
        float dcLocal = dc;
        for (int p = 0; p < pairs; ++p) {
            const uint8_t* b = raw + p * 4;
            float xe = (static_cast<int>(b[0] | (b[1] << 8)) - 2048) * (1.0f / 2048.0f);
            float xo = (static_cast<int>(b[2] | (b[3] << 8)) - 2048) * (1.0f / 2048.0f);
            xe -= dcLocal;
            dcLocal += kDcAlpha * xe;
            xo -= dcLocal;
            dcLocal += kDcAlpha * xo;

            const float sign = (n & 1u) ? 1.0f : -1.0f;
            ++n;
            const float iv = xe * sign;
            const float qv = xo * sign;

            iHist[iPos] = iv;
            iHist[iPos + kBranchTaps] = iv;
            iPos = (iPos + 1 == kBranchTaps) ? 0 : iPos + 1;
            const float* h = iHist + iPos;
            float acc = 0.0f;
            for (int k = 0; k < kBranchTaps; ++k) acc += taps[k] * h[k];

            const float qd = qHist[qPos];
            qHist[qPos] = qv;
            qPos = (qPos + 1 == kQDelay) ? 0 : qPos + 1;

            out[2 * p] = acc;
            out[2 * p + 1] = qd;
        }
        dc = dcLocal;
        return pairs * 2;
    }
};

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_us_copix_meshrelay_feeder_sdr_AirspyIqConverter_nativeCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new AirspyIq());
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_sdr_AirspyIqConverter_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<AirspyIq*>(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_us_copix_meshrelay_feeder_sdr_AirspyIqConverter_nativeConvert(
        JNIEnv* env, jobject, jlong handle, jobject raw, jint bytes, jfloatArray out) {
    auto* cv = reinterpret_cast<AirspyIq*>(handle);
    if (!cv || !raw || !out || bytes < 4) return 0;
    auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(raw));
    if (!src) return 0;
    jlong cap = env->GetDirectBufferCapacity(raw);
    int usable = static_cast<int>(std::min<jlong>(bytes, cap)) & ~3;
    jsize outLen = env->GetArrayLength(out);
    usable = std::min(usable, static_cast<int>(outLen) * 2) & ~3;
    if (usable < 4) return 0;
    auto* dst = static_cast<float*>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (!dst) return 0;
    int written = cv->convert(src, usable, dst);
    env->ReleasePrimitiveArrayCritical(out, dst, 0);
    return written;
}
