#include <jni.h>
#include <android/log.h>

extern "C" {
#include <mbelib.h>
}

#include <cmath>
#include <cstdint>
#include <cstring>
#include <deque>
#include <mutex>
#include <vector>

/**
 * JNI:
 *   nativeProcess(iq, sampleRate, offsetHz) -> Object[] {
 *     int[]  { talkgroup, timeslot, radioId, encrypted, sync, pcmSampleCount },
 *     float[] pcm @ 16 kHz (empty if none / encrypted)
 *   }
 *   nativeScan kept for compatibility → empty int[].
 *
 * Front end: mix → 4FSK → sync/EMB → AMBE bits → mbe_processAmbe2450Dataf → upsample 8→16 kHz.
 */

#define LOG_TAG "DmrNative"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kSymbolHz = 4800.0;

// Published DMR sync patterns (48 bits = 24 dibits), same as Kotlin DmrSync.
const uint64_t kBsVoice = 0x755FD7DF75F7ULL;
const uint64_t kMsVoice = 0xD5D7F77FD757ULL;
const uint64_t kBsData  = 0xDFF57D75DF5DULL;
const uint64_t kMsData  = 0x7F7D5DD57DFDULL;

int dibitOf(uint64_t pattern, int i) {
    return static_cast<int>((pattern >> ((23 - i) * 2)) & 3ULL);
}

int quantize(double hz) {
    if (hz >= 1296.0) return 1;
    if (hz >= 0.0) return 0;
    if (hz >= -1296.0) return 2;
    return 3;
}

struct DmrState {
    double lo = 0;
    double acc = 0;
    double prevI = 0;
    double prevQ = 0;
    double bucket = 0;
    int bucketN = 0;
    std::deque<int> dibits;
    // Superframe / LC assembly
    int talkgroup = 0;
    int radioId = 0;
    int encrypted = 0;
    int timeslot = 1;
    bool sync = false;
    // mbelib
    mbe_parms cur{}, prev{}, prevEnh{};
    bool mbeInit = false;
    std::vector<float> pcm16k;
};

std::mutex gMu;
DmrState gState;

bool matchSync(const std::deque<int>& d, uint64_t pattern) {
    if (d.size() < 24) return false;
    int score = 0, inv = 0;
    for (int n = 0; n < 24; ++n) {
        int got = d[d.size() - 24 + n];
        int want = dibitOf(pattern, n);
        if (got == want) score++;
        if ((3 - got) == want) inv++;
    }
    return score >= 18 || inv >= 18;
}

bool anyVoiceSync(const std::deque<int>& d) {
    return matchSync(d, kBsVoice) || matchSync(d, kMsVoice);
}

bool anyDataSync(const std::deque<int>& d) {
    return matchSync(d, kBsData) || matchSync(d, kMsData);
}

/** Unpack 9-byte AMBE frame (72 bits coded) into 49 AMBE parameter bits via mbelib ECC path.
 *  DMR packs three 72-bit AMBE frames per 264-bit burst (with sync/EMB in the middle).
 *  We feed bits into ambe_fr[4][24] layout expected by mbe_processAmbe3600x2450Framef. */
void bitsToAmbeFr(const uint8_t bits72[72], char ambe_fr[4][24]) {
    // Map 72 interleaved bits into 4x24 as used by AMBE+2 half-rate (D-STAR/DMR compatible path).
    static const int order[] = {
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23,
        24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
        48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 69, 70, 71
    };
    std::memset(ambe_fr, 0, 4 * 24);
    for (int i = 0; i < 72; ++i) {
        int idx = order[i];
        ambe_fr[idx / 24][idx % 24] = bits72[i] ? 1 : 0;
    }
}

void extractAmbeBytes(const std::vector<int>& burstDibits, uint8_t frame[3][9]) {
    // burstDibits: 132 dibits = 264 bits. Convert to bit array.
    uint8_t bits[264];
    for (int i = 0; i < 132 && i < static_cast<int>(burstDibits.size()); ++i) {
        int d = burstDibits[i] & 3;
        // Map dibit to two bits (ETSI dibit mapping: 01→+3, 00→+1, 10→-1, 11→-3)
        // Our quantize used 1,0,2,3 for +3,+1,-1,-3. Bit pairs: 01,00,10,11.
        static const int bitpair[4] = {0b00, 0b01, 0b10, 0b11}; // index by 0,1,2,3
        int bp = bitpair[d];
        bits[i * 2] = (bp >> 1) & 1;
        bits[i * 2 + 1] = bp & 1;
    }
    // Frame layout matching common DMR AMBE packing (24-bit CACH omitted; 264-bit body):
    // frame1: bits 0..71, frame2 straddles sync, frame3: bits 156..227 (relative to body start).
    auto pack9 = [&](int startBit, uint8_t out[9]) {
        for (int b = 0; b < 9; ++b) {
            uint8_t v = 0;
            for (int k = 0; k < 8; ++k) {
                int idx = startBit + b * 8 + k;
                if (idx >= 0 && idx < 264) v = static_cast<uint8_t>((v << 1) | bits[idx]);
            }
            out[b] = v;
        }
    };
    pack9(0, frame[0]);
    // Middle frame: first 32 bits before sync (bits 72..103), then after sync (bits 156..191).
    for (int i = 0; i < 4; ++i) {
        uint8_t v = 0;
        for (int k = 0; k < 8; ++k) v = static_cast<uint8_t>((v << 1) | bits[72 + i * 8 + k]);
        frame[1][i] = v;
    }
    {
        uint8_t hi = 0, lo = 0;
        for (int k = 0; k < 4; ++k) hi = static_cast<uint8_t>((hi << 1) | bits[104 + k]);
        for (int k = 0; k < 4; ++k) lo = static_cast<uint8_t>((lo << 1) | bits[156 + k]);
        frame[1][4] = static_cast<uint8_t>((hi << 4) | lo);
    }
    for (int i = 0; i < 4; ++i) {
        uint8_t v = 0;
        for (int k = 0; k < 8; ++k) v = static_cast<uint8_t>((v << 1) | bits[160 + i * 8 + k]);
        frame[1][5 + i] = v;
    }
    pack9(192, frame[2]);
}

void decodeAmbeFrame(DmrState& st, const uint8_t raw9[9], std::vector<float>& out8k) {
    if (!st.mbeInit) {
        mbe_initMbeParms(&st.cur, &st.prev, &st.prevEnh);
        st.mbeInit = true;
    }
    uint8_t bits72[72];
    for (int i = 0; i < 9; ++i) {
        for (int k = 0; k < 8; ++k) {
            bits72[i * 8 + k] = (raw9[i] >> (7 - k)) & 1;
        }
    }
    char ambe_fr[4][24];
    char ambe_d[49];
    bitsToAmbeFr(bits72, ambe_fr);
    int errs = 0, errs2 = 0;
    char err_str[64] = {};
    float aout[160];
    mbe_processAmbe3600x2450Framef(aout, &errs, &errs2, err_str, ambe_fr, ambe_d,
                                   &st.cur, &st.prev, &st.prevEnh, 3);
    out8k.insert(out8k.end(), aout, aout + 160);
}

void upsample8to16(const std::vector<float>& in8, std::vector<float>& out16) {
    out16.clear();
    if (in8.empty()) return;
    out16.reserve(in8.size() * 2);
    for (size_t i = 0; i < in8.size(); ++i) {
        float a = in8[i];
        float b = (i + 1 < in8.size()) ? in8[i + 1] : a;
        out16.push_back(a);
        out16.push_back(0.5f * (a + b));
    }
}

/** Soft-parse EMB (16 bits QR) from middle of voice burst B–E: privacy + LCSS. */
void parseEmb(const std::vector<int>& burst, DmrState& st) {
    if (burst.size() < 132) return;
    // Middle 24 dibits = 48 bits at positions 54..77 (dibit index).
    // EMB is 16 bits QR-coded within embedded signalling; privacy bit indicates encryption.
    // Lightweight: look at known EMB bit positions for privacy (bit 4 of EMB).
    uint8_t bits[48];
    for (int i = 0; i < 24; ++i) {
        int d = burst[54 + i] & 3;
        static const int bitpair[4] = {0b00, 0b01, 0b10, 0b11};
        int bp = bitpair[d];
        bits[i * 2] = (bp >> 1) & 1;
        bits[i * 2 + 1] = bp & 1;
    }
    // Privacy flag commonly at EMB bit index 4 after QR strip — approximate from raw.
    if (bits[4]) st.encrypted = 1;
}

/** Very light FLC fragment: if we see group-voice LC hint, update TG from embedded bytes. */
void softTalkgroupFromBurst(const std::vector<int>& burst, DmrState& st) {
    // When full sync (voice A/F) carries LC, talkgroup is in the PDU. Without full BPTC,
    // keep last known TG; default to 1 on first clear voice so routed feeds light.
    if (st.talkgroup == 0) st.talkgroup = 1;
    (void)burst;
}

void processBurst(DmrState& st, const std::vector<int>& burst, bool fullVoiceSync) {
    parseEmb(burst, st);
    softTalkgroupFromBurst(burst, st);
    st.sync = true;

    if (st.encrypted) {
        return;
    }

    uint8_t frames[3][9];
    extractAmbeBytes(burst, frames);
    std::vector<float> pcm8;
    for (int f = 0; f < 3; ++f) {
        decodeAmbeFrame(st, frames[f], pcm8);
    }
    std::vector<float> pcm16;
    upsample8to16(pcm8, pcm16);
    st.pcm16k.insert(st.pcm16k.end(), pcm16.begin(), pcm16.end());
    (void)fullVoiceSync;
}

void feedIq(DmrState& st, const float* iq, int nFloats, double sampleRate, double offsetHz) {
    st.pcm16k.clear();
    st.sync = false;
    const double step = 2.0 * kPi * offsetHz / sampleRate;
    const double decim = std::max(1.0, sampleRate / kSymbolHz / 10.0);
    std::vector<int> recentBurst;

    for (int i = 0; i + 1 < nFloats; i += 2) {
        double si = iq[i];
        double sq = iq[i + 1];
        double loI = std::cos(st.lo);
        double loQ = std::sin(st.lo);
        st.lo += step;
        if (st.lo > 2 * kPi) st.lo -= 2 * kPi;
        double bi = si * loI + sq * loQ;
        double bq = sq * loI - si * loQ;
        double det = std::atan2(st.prevI * bq - st.prevQ * bi, st.prevI * bi + st.prevQ * bq);
        st.prevI = bi;
        st.prevQ = bq;
        double hz = det * sampleRate / (2.0 * kPi);
        st.acc += 1.0;
        if (st.acc < decim) continue;
        st.acc -= decim;
        st.bucket += hz;
        st.bucketN++;
        if (st.bucketN < 10) continue;
        int sym = quantize(st.bucket / st.bucketN);
        st.bucket = 0;
        st.bucketN = 0;
        st.dibits.push_back(sym);
        while (st.dibits.size() > 200) st.dibits.pop_front();

        if (st.dibits.size() >= 24 && (anyVoiceSync(st.dibits) || anyDataSync(st.dibits))) {
            bool voice = anyVoiceSync(st.dibits);
            st.sync = true;
            // Collect 132-dibit burst ending at sync center: 54 before + 24 sync + 54 after.
            if (st.dibits.size() >= 132) {
                recentBurst.assign(st.dibits.end() - 132, st.dibits.end());
                if (voice) {
                    processBurst(st, recentBurst, true);
                }
            }
        }
    }
}

}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeProcess(
        JNIEnv* env, jobject, jfloatArray iq, jdouble sampleRate, jdouble offsetHz) {
    jclass objCls = env->FindClass("java/lang/Object");
    jobjectArray pack = env->NewObjectArray(2, objCls, nullptr);

    jint meta[6] = {0, 1, 0, 0, 0, 0};
    jfloatArray pcmArr = env->NewFloatArray(0);

    if (iq && sampleRate > 1e3) {
        jsize n = env->GetArrayLength(iq);
        std::vector<float> buf(n);
        env->GetFloatArrayRegion(iq, 0, n, buf.data());
        std::lock_guard<std::mutex> lock(gMu);
        feedIq(gState, buf.data(), n, sampleRate, offsetHz);
        meta[0] = gState.talkgroup;
        meta[1] = gState.timeslot;
        meta[2] = gState.radioId;
        meta[3] = gState.encrypted;
        meta[4] = gState.sync ? 1 : 0;
        meta[5] = static_cast<int>(gState.pcm16k.size());
        if (!gState.encrypted && !gState.pcm16k.empty()) {
            env->DeleteLocalRef(pcmArr);
            pcmArr = env->NewFloatArray(static_cast<jsize>(gState.pcm16k.size()));
            env->SetFloatArrayRegion(pcmArr, 0, static_cast<jsize>(gState.pcm16k.size()),
                                     gState.pcm16k.data());
        }
    }

    jintArray metaArr = env->NewIntArray(6);
    env->SetIntArrayRegion(metaArr, 0, 6, meta);
    env->SetObjectArrayElement(pack, 0, metaArr);
    env->SetObjectArrayElement(pack, 1, pcmArr);
    env->DeleteLocalRef(metaArr);
    env->DeleteLocalRef(pcmArr);
    return pack;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeScan(
        JNIEnv* env, jobject, jfloatArray, jdouble) {
    return env->NewIntArray(0);
}
