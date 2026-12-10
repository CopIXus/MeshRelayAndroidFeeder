/*
 * Conventional DMR (ETSI TS 102 361-1) voice decoder over wideband IQ, AMBE+2 via mbelib.
 *
 * JNI (class us.copix.meshrelay.feeder.digital.DmrDecoder, member functions):
 *
 *   external fun nativeProcess(iq: FloatArray, sampleRate: Double, offsetHz: Double): Array<Any>
 *       Streaming; state is kept per Kotlin DmrDecoder instance. Returns Object[1 + R]:
 *         [0]      IntArray(7 * R), row r = { talkgroup, timeslot, radioId, encrypted,
 *                                            sync, pcmSampleCount, voiceErrs }
 *         [1 + r]  FloatArray PCM for row r, 16 kHz mono, [-1, 1]
 *       One row per timeslot with an active call or undelivered audio. With no call, R = 1
 *       and the row is { 0, 0, 0, 0, sync, 0 } with empty PCM.
 *         talkgroup  group address (FLCO 0); negative = private call to unit |tg| (FLCO 3);
 *                    0 = not decoded yet (PCM is held up to 1.5 s waiting for it)
 *         timeslot   1 or 2 (MS-sourced bursts without CACH report 1)
 *         encrypted  1 when EMB PI or LC privacy is set; no PCM is synthesized then
 *         sync       1 while any DMR sync was seen in the last 300 ms
 *       PCM may be empty on a row for an active call (no new voice in this IQ block).
 *
 *   external fun nativeCreate(): Long
 *   external fun nativeProcessHandle(handle: Long, iq: FloatArray, sampleRate: Double,
 *                                    offsetHz: Double): Array<Any>     // same result
 *   external fun nativeDestroy(handle: Long)
 *   external fun nativeScan(iq: FloatArray, sampleRate: Double): IntArray
 *       Back-compat: decodes at offset 0, returns { tg, slot, radioId, encrypted, 1 } for
 *       the first active call, else an empty array.
 *
 * Signal path: NCO mix -> CIC2 decimate (~192 kHz) -> FIR low-pass decimate (~48 kHz) ->
 * FM discriminator -> resample to 48 kHz (10 samples/symbol) -> sync correlation picks
 * symbol timing and 4FSK levels -> burst slicing (+3,+1,-1,-3 -> dibits 1,0,2,3).
 */

#ifndef HOST_DMR_REPLAY
#include <jni.h>
#include <android/log.h>
#endif

#include <algorithm>
#include <array>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <vector>

extern "C" {
#include "mbelib.h"
}

#ifndef HOST_DMR_REPLAY
#include "object_registry.h"
#define LOG_TAG "DmrNative"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#else
#define ALOGI(...) ((void)0)
#endif

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr int kDemodRate = 48000;
constexpr int kSps = 10;
constexpr int kRingSize = 8192;
constexpr int kRingMask = kRingSize - 1;
constexpr int kSlotSpacing = 2880;     // same-slot burst spacing: 60 ms at 48 kHz
constexpr int kHalfSpacing = 1440;     // TS1 <-> TS2 burst spacing
constexpr int kSyncLastDibit = 77;     // burst dibit index of the last sync symbol
constexpr int kBurstAfter = (131 - kSyncLastDibit) * kSps + 2;
constexpr int64_t kCallTimeout = kDemodRate;          // 1 s without voice ends a call
constexpr int64_t kSyncHang = kDemodRate * 3 / 10;    // 300 ms
constexpr size_t kMaxHeldPcm = 16000 * 3 / 2;         // 1.5 s waiting for talkgroup
constexpr size_t kMaxHeldFrames = 18;                 // one superframe
constexpr float kAmbeGain = 7.0f / 32768.0f;          // mbelib float -> [-1, 1]
constexpr float kMaxSliceError = 0.55f;               // mean |v - level|; idle noise is higher, voice is not
constexpr int64_t kStickyTgHang = kDemodRate * 20;    // keep last TG ~20 s for conventional dispatch
constexpr float kMinSyncDev = 2200.0f;                // Hz between +3/-3; noise false-locks below this
constexpr float kMaxSyncDev = 5500.0f;

// ---------------------------------------------------------------------------
// Sync patterns (48 bits). All symbols are +3 (dibit 01) or -3 (dibit 11).
// ---------------------------------------------------------------------------
struct SyncPattern {
    uint64_t bits;
    bool voice;
    bool bs;     // base-station sourced: CACH precedes each burst
    int slot;    // fixed slot for MS / direct mode, -1 = from CACH
    int8_t sign[24];
    int nPlus;
};

SyncPattern makePattern(uint64_t bits, bool voice, bool bs, int slot) {
    SyncPattern p{bits, voice, bs, slot, {}, 0};
    for (int j = 0; j < 24; ++j) {
        int d = static_cast<int>((bits >> ((23 - j) * 2)) & 3u);
        p.sign[j] = (d == 1) ? 1 : -1;
        if (d == 1) p.nPlus++;
    }
    return p;
}

const SyncPattern kPatterns[] = {
    makePattern(0x755FD7DF75F7ULL, true, true, -1),   // BS sourced voice
    makePattern(0xDFF57D75DF5DULL, false, true, -1),  // BS sourced data
    makePattern(0x7F7D5DD57DFDULL, true, false, 0),   // MS sourced voice
    makePattern(0xD5D7F77FD757ULL, false, false, 0),  // MS sourced data
    makePattern(0x5D577F7757FFULL, true, false, 0),   // direct mode TS1 voice
    makePattern(0xF7FDD5DDFD55ULL, false, false, 0),  // direct mode TS1 data
    makePattern(0x7DFFD5F55D5FULL, true, false, 1),   // direct mode TS2 voice
    makePattern(0xD7557F5FF7F5ULL, false, false, 1),  // direct mode TS2 data
};
constexpr int kPatternCount = sizeof(kPatterns) / sizeof(kPatterns[0]);

// ---------------------------------------------------------------------------
// GF(256) / RS(12,9) for full LC (voice LC header / terminator)
// ---------------------------------------------------------------------------
uint8_t gfMul(uint8_t a, uint8_t b) {
    uint16_t r = 0;
    uint16_t x = a;
    while (b) {
        if (b & 1) r ^= x;
        x <<= 1;
        if (x & 0x100) x ^= 0x11D;
        b >>= 1;
    }
    return static_cast<uint8_t>(r);
}

/** Parity of RS(12,9), generator (x+a)(x+a^2)(x+a^3) = x^3 + 14x^2 + 56x + 64. */
void rs129Parity(const uint8_t lc[9], uint8_t out[3]) {
    uint8_t r2 = 0, r1 = 0, r0 = 0;
    for (int i = 0; i < 9; ++i) {
        uint8_t fb = lc[i] ^ r2;
        r2 = r1 ^ gfMul(fb, 14);
        r1 = r0 ^ gfMul(fb, 56);
        r0 = gfMul(fb, 64);
    }
    out[0] = r2;
    out[1] = r1;
    out[2] = r0;
}

void bitsToBytes(const uint8_t* bits, int nBytes, uint8_t* out) {
    for (int b = 0; b < nBytes; ++b) {
        uint8_t v = 0;
        for (int k = 0; k < 8; ++k) v = static_cast<uint8_t>((v << 1) | (bits[b * 8 + k] & 1));
        out[b] = v;
    }
}

int bitsToInt(const uint8_t* bits, int n) {
    int v = 0;
    for (int i = 0; i < n; ++i) v = (v << 1) | (bits[i] & 1);
    return v;
}

// ---------------------------------------------------------------------------
// AMBE+2 72-bit on-air frame -> mbelib ambe_fr[4][24]
//
// DMR does not use a rectangular 4x18 interleave. Each of the 36 dibits is
// placed by the dsd schedule (rW/rX = high bit, rY/rZ = low bit). A rectangular
// unpack still produces sound, but Golay sees a damaged codeword and the
// vocoder speaks errors instead of the transmission.
// ---------------------------------------------------------------------------
void deinterleaveAmbe(const uint8_t* bits72, char fr[4][24]) {
    static const int rW[36] = {
        0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1,
        0, 1, 0, 1, 0, 2, 0, 2, 0, 2, 0, 2, 0, 2, 0, 2, 0, 2,
    };
    static const int rX[36] = {
        23, 10, 22, 9, 21, 8, 20, 7, 19, 6, 18, 5, 17, 4, 16, 3, 15, 2,
        14, 1, 13, 0, 12, 10, 11, 9, 10, 8, 9, 7, 8, 6, 7, 5, 6, 4,
    };
    static const int rY[36] = {
        0, 2, 0, 2, 0, 2, 0, 2, 0, 3, 0, 3, 1, 3, 1, 3, 1, 3,
        1, 3, 1, 3, 1, 3, 1, 3, 1, 3, 1, 3, 1, 3, 1, 3, 1, 3,
    };
    static const int rZ[36] = {
        5, 3, 4, 2, 3, 1, 2, 0, 1, 13, 0, 12, 22, 11, 21, 10, 20, 9,
        19, 8, 18, 7, 17, 6, 16, 5, 15, 4, 14, 3, 13, 2, 12, 1, 11, 0,
    };
    std::memset(fr, 0, 4 * 24);
    for (int i = 0; i < 36; ++i) {
        fr[rW[i]][rX[i]] = static_cast<char>(bits72[2 * i] & 1);
        fr[rY[i]][rZ[i]] = static_cast<char>(bits72[2 * i + 1] & 1);
    }
}

// ---------------------------------------------------------------------------
// Full LC fields
// ---------------------------------------------------------------------------
struct LinkControl {
    int flco = -1;
    int talkgroup = 0;
    int source = 0;
    bool privacy = false;
};

bool parseLc(const uint8_t lc[9], LinkControl& out) {
    int flco = lc[0] & 0x3F;
    if (flco != 0 && flco != 3) return false;
    int dst = (lc[3] << 16) | (lc[4] << 8) | lc[5];
    int src = (lc[6] << 16) | (lc[7] << 8) | lc[8];
    out.flco = flco;
    out.talkgroup = (flco == 0) ? dst : -dst;
    out.source = src;
    out.privacy = (lc[2] & 0x40) != 0;
    return true;
}

/** Flip one bit of a Hamming row when the syndrome names it. Returns false if uncorrectable. */
bool fixBySyndrome(uint8_t* d, int n, const int* bitForSyndrome, int syndromes) {
    if (n == 0) return true;
    if (n < 0 || n >= syndromes) return false;
    int bit = bitForSyndrome[n];
    if (bit < 0) return false;
    d[bit] ^= 1;
    return true;
}

/** Hamming(16,11,4) syndrome; 0 means the row is already a codeword. */
int hamming16114Syndrome(const uint8_t* d) {
    uint8_t c0 = d[0] ^ d[1] ^ d[2] ^ d[3] ^ d[5] ^ d[7] ^ d[8];
    uint8_t c1 = d[1] ^ d[2] ^ d[3] ^ d[4] ^ d[6] ^ d[8] ^ d[9];
    uint8_t c2 = d[2] ^ d[3] ^ d[4] ^ d[5] ^ d[7] ^ d[9] ^ d[10];
    uint8_t c3 = d[0] ^ d[1] ^ d[2] ^ d[4] ^ d[6] ^ d[7] ^ d[10];
    uint8_t c4 = d[0] ^ d[2] ^ d[5] ^ d[6] ^ d[8] ^ d[9] ^ d[10];
    return (c0 != d[11]) | ((c1 != d[12]) << 1) | ((c2 != d[13]) << 2) |
           ((c3 != d[14]) << 3) | ((c4 != d[15]) << 4);
}

/**
 * Correct one Hamming(16,11,4) row the MMDVM / GopherTrunk way: trial-flip
 * until the syndrome clears. The old syndrome→bit table could flip the wrong
 * bit and still return success, which made every embedded LC checksum fail.
 */
bool fixHamming16114(uint8_t* d) {
    if (hamming16114Syndrome(d) == 0) return true;
    for (int bit = 0; bit < 16; ++bit) {
        d[bit] ^= 1;
        if (hamming16114Syndrome(d) == 0) return true;
        d[bit] ^= 1;
    }
    return false;
}

bool fixHamming1511(uint8_t* d) {
    uint8_t c0 = d[0] ^ d[1] ^ d[2] ^ d[3] ^ d[5] ^ d[7] ^ d[8];
    uint8_t c1 = d[1] ^ d[2] ^ d[3] ^ d[4] ^ d[6] ^ d[8] ^ d[9];
    uint8_t c2 = d[2] ^ d[3] ^ d[4] ^ d[5] ^ d[7] ^ d[9] ^ d[10];
    uint8_t c3 = d[0] ^ d[1] ^ d[2] ^ d[4] ^ d[6] ^ d[7] ^ d[10];
    int n = (c0 != d[11]) | ((c1 != d[12]) << 1) | ((c2 != d[13]) << 2) | ((c3 != d[14]) << 3);
    static const int kBit[16] = {
        -1, 11, 12, 8, 13, 5, 9, 3, 14, 0, 6, 1, 10, 7, 4, 2,
    };
    if (n == 0) return false;
    return fixBySyndrome(d, n, kBit, 16);
}

bool fixHamming139(uint8_t* d) {
    uint8_t c0 = d[0] ^ d[1] ^ d[3] ^ d[5] ^ d[6];
    uint8_t c1 = d[0] ^ d[1] ^ d[2] ^ d[4] ^ d[6] ^ d[7];
    uint8_t c2 = d[0] ^ d[1] ^ d[2] ^ d[3] ^ d[5] ^ d[7] ^ d[8];
    uint8_t c3 = d[0] ^ d[2] ^ d[4] ^ d[5] ^ d[8];
    int n = (c0 != d[9]) | ((c1 != d[10]) << 1) | ((c2 != d[11]) << 2) | ((c3 != d[12]) << 3);
    static const int kBit[16] = {
        -1, 9, 10, 6, 11, 3, 7, 1, 12, -1, 4, -1, 8, 5, 2, 0,
    };
    if (n == 0) return false;
    return fixBySyndrome(d, n, kBit, 16);
}

/** Row and column Hamming on a deinterleaved BPTC(196,96) block. */
void correctBptc(uint8_t* deint) {
    for (int pass = 0; pass < 5; ++pass) {
        bool fixing = false;
        for (int c = 0; c < 15; ++c) {
            uint8_t col[13];
            for (int r = 0; r < 13; ++r) col[r] = deint[r * 15 + c + 1] & 1;
            if (fixHamming139(col)) {
                fixing = true;
                for (int r = 0; r < 13; ++r) deint[r * 15 + c + 1] = col[r];
            }
        }
        for (int r = 0; r < 9; ++r) {
            if (fixHamming1511(deint + r * 15 + 1)) fixing = true;
        }
        if (!fixing) break;
    }
}

/**
 * Embedded LC (ETSI / MMDVM CDMREmbeddedData): deinterleave 128 on-air bits with
 * b += 16, wrap b -= 127; Hamming(16,11,4) on rows 0-6; even column parity on
 * row 7; 72 LC bits from rows 0-6 (col 10 of rows 2-6 is the 5-bit checksum).
 */
bool decodeEmbeddedLc(const uint8_t raw[128], LinkControl& out) {
    uint8_t data[128];
    int b = 0;
    for (int a = 0; a < 128; ++a) {
        data[b] = raw[a] & 1;
        b += 16;
        if (b > 127) b -= 127;
    }

    for (int r = 0; r < 7; ++r) {
        if (!fixHamming16114(data + r * 16)) return false;
    }
    for (int c = 0; c < 16; ++c) {
        uint8_t par = 0;
        for (int r = 0; r < 8; ++r) par ^= data[c + r * 16];
        if (par != 0) return false;
    }

    // Same ranges as MMDVM embLCRanges: rows 0-1 cols 0-10, rows 2-6 cols 0-9.
    static const int kRanges[7][2] = {
        {0, 11}, {16, 27}, {32, 42}, {48, 58}, {64, 74}, {80, 90}, {96, 106},
    };
    uint8_t bits[72];
    int p = 0;
    for (const auto& rg : kRanges) {
        for (int a = rg[0]; a < rg[1]; ++a) bits[p++] = data[a];
    }
    uint8_t lc[9];
    bitsToBytes(bits, 9, lc);
    int cs = (data[42] << 4) | (data[58] << 3) | (data[74] << 2) | (data[90] << 1) | data[106];
    int sum = 0;
    for (int i = 0; i < 9; ++i) sum += lc[i];
    if ((sum % 31) != cs) return false;
    return parseLc(lc, out);
}

/** BPTC(196,96) data bits of a full-LC data burst -> LC bytes, verified by RS(12,9). */
bool decodeFullLcBurst(const uint8_t bits[264], uint8_t crcMask, LinkControl& out) {
    uint8_t raw[196];
    std::memcpy(raw, bits, 98);
    std::memcpy(raw + 98, bits + 166, 98);
    uint8_t deint[196];
    for (int i = 0; i < 196; ++i) deint[i] = raw[(i * 181) % 196];
    correctBptc(deint);

    uint8_t info[96];
    int p = 0;
    for (int a = 4; a <= 11; ++a) info[p++] = deint[a];
    for (int row = 1; row < 9; ++row) {
        int start = 1 + row * 15;
        for (int a = start; a < start + 11; ++a) info[p++] = deint[a];
    }
    uint8_t bytes[12];
    bitsToBytes(info, 12, bytes);
    uint8_t parity[3];
    rs129Parity(bytes, parity);
    for (int i = 0; i < 3; ++i) {
        if (static_cast<uint8_t>(bytes[9 + i] ^ crcMask) != parity[i]) return false;
    }
    return parseLc(bytes, out);
}

// ---------------------------------------------------------------------------
// RF front end: IQ at fs -> FM discriminator Hz at exactly 48 kHz
// ---------------------------------------------------------------------------
class FrontEnd {
public:
    void configure(double fs, double offsetHz) {
        fs_ = fs;
        offset_ = offsetHz;
        double ang = -2.0 * kPi * offsetHz / fs;
        stepR_ = std::cos(ang);
        stepI_ = std::sin(ang);
        phR_ = 1.0;
        phI_ = 0.0;
        renorm_ = 0;

        d1_ = std::max(1, static_cast<int>(fs / 192000.0));
        boxR_.assign(static_cast<size_t>(d1_), 0.0f);
        boxI_.assign(static_cast<size_t>(d1_), 0.0f);
        boxPos_ = 0;
        sR_ = sI_ = 0.0;
        accR_ = accI_ = 0.0;
        accN_ = 0;
        resync_ = 0;
        const double r1 = fs / d1_;

        d2_ = std::max(1, static_cast<int>(r1 / kDemodRate));
        r2_ = r1 / d2_;
        // Wide enough for an RTL that is tens of ppm off. Paty is 135 kHz from
        // the stick center; a 6.5 kHz filter was dropping that signal before
        // the sync detector ever saw it. AFC below removes the residual.
        int taps = static_cast<int>(std::ceil(3.3 * r1 / 2800.0)) | 1;
        taps = std::max(21, std::min(161, taps));
        taps_.resize(static_cast<size_t>(taps));
        const double fPass = 15000.0 / r1;
        const double fStop = 20000.0 / r1;
        const int mid = taps / 2;
        double sum = 0.0;
        for (int i = 0; i < taps; ++i) {
            int k = i - mid;
            double fc = 0.5 * (fPass + fStop);
            double s = (k == 0) ? 2.0 * fc : std::sin(2.0 * kPi * fc * k) / (kPi * k);
            // Raised-cosine taper across the transition band.
            double w = 0.54 - 0.46 * std::cos(2.0 * kPi * i / (taps - 1));
            taps_[static_cast<size_t>(i)] = static_cast<float>(s * w);
            sum += s * w;
        }
        for (auto& t : taps_) t = static_cast<float>(t / sum);
        histR_.assign(static_cast<size_t>(taps * 2), 0.0f);
        histI_.assign(static_cast<size_t>(taps * 2), 0.0f);
        histPos_ = 0;
        decim_ = 0;

        prevR_ = 1.0f;
        prevI_ = 0.0f;
        step48_ = r2_ / kDemodRate;
        tNext_ = 0.0;
        prevHz_ = 0.0f;
        dcHz_ = 0.0;
        afcArmed_ = false;
        ALOGI("front end fs=%.0f off=%.0f d1=%d d2=%d r2=%.1f taps=%d", fs, offsetHz, d1_, d2_, r2_, taps);
    }

    bool matches(double fs, double offsetHz) const {
        return fs == fs_ && std::fabs(offsetHz - offset_) < 0.5;
    }

    template <typename Sink>
    void process(const float* iq, int pairs, Sink&& sink) {
        const float norm = 1.0f / static_cast<float>(d1_) / static_cast<float>(d1_);
        for (int n = 0; n < pairs; ++n) {
            float xr = iq[2 * n];
            float xi = iq[2 * n + 1];
            float mr = static_cast<float>(xr * phR_ - xi * phI_);
            float mi = static_cast<float>(xr * phI_ + xi * phR_);
            double nr = phR_ * stepR_ - phI_ * stepI_;
            double ni = phR_ * stepI_ + phI_ * stepR_;
            phR_ = nr;
            phI_ = ni;
            if (++renorm_ >= 4096) {
                renorm_ = 0;
                double mag = std::sqrt(phR_ * phR_ + phI_ * phI_);
                phR_ /= mag;
                phI_ /= mag;
            }

            // CIC2 = running boxcar(d1) followed by block sum over d1.
            sR_ += mr - boxR_[static_cast<size_t>(boxPos_)];
            sI_ += mi - boxI_[static_cast<size_t>(boxPos_)];
            boxR_[static_cast<size_t>(boxPos_)] = mr;
            boxI_[static_cast<size_t>(boxPos_)] = mi;
            if (++boxPos_ == d1_) boxPos_ = 0;
            if (++resync_ >= (1 << 20)) {
                resync_ = 0;
                double r = 0, i = 0;
                for (int k = 0; k < d1_; ++k) {
                    r += boxR_[static_cast<size_t>(k)];
                    i += boxI_[static_cast<size_t>(k)];
                }
                sR_ = r;
                sI_ = i;
            }
            accR_ += sR_;
            accI_ += sI_;
            if (++accN_ < d1_) continue;
            accN_ = 0;
            float cr = static_cast<float>(accR_) * norm;
            float ci = static_cast<float>(accI_) * norm;
            accR_ = accI_ = 0.0;
            stage2(cr, ci, sink);
        }
    }

private:
    template <typename Sink>
    void stage2(float xr, float xi, Sink& sink) {
        const int taps = static_cast<int>(taps_.size());
        histR_[static_cast<size_t>(histPos_)] = xr;
        histR_[static_cast<size_t>(histPos_ + taps)] = xr;
        histI_[static_cast<size_t>(histPos_)] = xi;
        histI_[static_cast<size_t>(histPos_ + taps)] = xi;
        histPos_ = (histPos_ + 1) % taps;
        if (++decim_ < d2_) return;
        decim_ = 0;
        const float* hr = histR_.data() + histPos_;
        const float* hi = histI_.data() + histPos_;
        const float* h = taps_.data();
        float yr = 0.0f, yi = 0.0f;
        for (int k = 0; k < taps; ++k) {
            yr += h[k] * hr[k];
            yi += h[k] * hi[k];
        }
        float dot = yr * prevR_ + yi * prevI_;
        float cross = yi * prevR_ - yr * prevI_;
        prevR_ = yr;
        prevI_ = yi;
        float det = (dot == 0.0f && cross == 0.0f) ? 0.0f : std::atan2(cross, dot);
        float hz = static_cast<float>(det * r2_ / (2.0 * kPi));
        // AFC stays off until the first sync. Before that, noise walks dcHz_
        // and the 4FSK signs never match.
        if (afcArmed_ && rfFloor_ > 0.0 && rfPow_ > rfFloor_ * 4.0) {
            dcHz_ += (static_cast<double>(hz) - dcHz_) * 7e-5;
        }
        if (afcArmed_) hz -= static_cast<float>(dcHz_);

        const double p = static_cast<double>(yr) * yr + static_cast<double>(yi) * yi;
        rfPow_ = rfPow_ * 0.995 + p * 0.005;
        const bool strong = rfFloor_ > 0.0 && rfPow_ > rfFloor_ * 4.0;
        if (!strong) {
            if (rfFloor_ <= 0.0) rfFloor_ = rfPow_;
            else rfFloor_ = rfFloor_ * 0.998 + rfPow_ * 0.002;
        }
        rfDb_ = static_cast<float>(
            10.0 * std::log10(std::max(rfPow_, 1e-18) / std::max(rfFloor_, 1e-18)));

        tNext_ -= 1.0;
        while (tNext_ <= 0.0) {
            float frac = static_cast<float>(1.0 + tNext_);
            sink(prevHz_ + frac * (hz - prevHz_));
            tNext_ += step48_;
        }
        prevHz_ = hz;
    }

    double fs_ = 0.0, offset_ = 0.0;
    double phR_ = 1.0, phI_ = 0.0, stepR_ = 1.0, stepI_ = 0.0;
    int renorm_ = 0;
    int d1_ = 1;
    std::vector<float> boxR_, boxI_;
    int boxPos_ = 0;
    double sR_ = 0.0, sI_ = 0.0;
    double accR_ = 0.0, accI_ = 0.0;
    int accN_ = 0;
    int resync_ = 0;
    int d2_ = 1;
    double r2_ = kDemodRate;
    std::vector<float> taps_;
    std::vector<float> histR_, histI_;
    int histPos_ = 0;
    int decim_ = 0;
    float prevR_ = 1.0f, prevI_ = 0.0f;
    double step48_ = 1.0;
    double tNext_ = 0.0;
    float prevHz_ = 0.0f;
    double dcHz_ = 0.0;
    bool afcArmed_ = false;
    double rfPow_ = 0.0;
    double rfFloor_ = 0.0;
    float rfDb_ = -99.0f;

public:
    float rfDb() const { return rfDb_; }
    void armAfc() { afcArmed_ = true; }
};

// ---------------------------------------------------------------------------
// Decoder
// ---------------------------------------------------------------------------
struct CallRow {
    int talkgroup = 0;
    int timeslot = 0;
    int radioId = 0;
    int encrypted = 0;
    int sync = 0;
    int voiceErrs = 0;
    std::vector<float> pcm;
};

enum class Crypto { Unknown, Clear, Encrypted };

struct SlotState {
    float mid = 0.0f;
    float half = 1944.0f;

    bool callActive = false;
    int64_t lastVoiceRef = -1;
    int talkgroup = 0;
    int radioId = 0;
    bool lcKnown = false;
    bool lcPrivacy = false;
    int piSet = 0, piClear = 0;
    int rawPiSet = 0, rawPiClear = 0;
    int cc = -1;

    uint8_t emb[128] = {};
    int embBits = 0;

    std::vector<std::array<uint8_t, 72>> heldFrames;
    mbe_parms cur{}, prev{}, prevEnh{};
    float lastSample = 0.0f;
    std::vector<float> pcm;
    int voiceErrs = 0;

    // Conventional sites (Elizabethton) often reuse the same TG for minutes; when EMB
    // checksums fail under marginal SNR, keep the last good LC so voice is not discarded.
    int stickyTg = 0;
    int stickySrc = 0;
    bool stickyPrivacy = false;
    int64_t stickyAt = -1;

    Crypto crypto() const {
        // A decoded link-control privacy bit wins. A single flipped EMB PI bit
        // must not silence a clear call (Elizabethton PD/Fire are clear).
        if (lcKnown) return lcPrivacy ? Crypto::Encrypted : Crypto::Clear;
        if (piSet + piClear >= 2 && piSet != piClear) {
            return piSet > piClear ? Crypto::Encrypted : Crypto::Clear;
        }
        // After a few voice bursts with no decisive PI, assume clear so AMBE is not
        // thrown away while EMB is still assembling / retrying.
        if (heldFrames.size() >= 6 && piSet <= piClear) return Crypto::Clear;
        return Crypto::Unknown;
    }

    void seedSticky(int64_t now) {
        if (stickyTg == 0 || stickyAt < 0 || now - stickyAt > kStickyTgHang) return;
        if (lcKnown) return;
        talkgroup = stickyTg;
        radioId = stickySrc;
        lcKnown = true;
        lcPrivacy = stickyPrivacy;
    }
};

struct BurstEvent {
    int64_t ref;      // sample index of burst dibit 77 (last sync symbol)
    int slot;
    int burst;        // -1 data burst, 0 = voice A (sync), 1..5 = voice B..F (predicted)
    float mid, half;  // levels for sync bursts; predicted bursts use the slot's levels
};

class DmrDecoder {
public:
    std::mutex mu;
    int64_t syncCount = 0;
    int64_t voiceSyncCount = 0;
    int64_t dataSyncCount = 0;
    int64_t lcHits = 0;
    int64_t voiceErrsTotal = 0;
    int64_t sliceRejects = 0;
    int64_t framesSynth = 0;
    double sliceErrAccum = 0.0;
    int64_t sliceErrN = 0;
    double syncSpacingErrAccum = 0.0;
    int64_t syncSpacingN = 0;
    double freqOffsetHz = 0.0;
    int64_t unknownTgVoiceSamples = 0;
    double rfPow = 0.0;
    double rfFloor = 0.0;
    float rfDb = -99.0f;

    void process(const float* iq, int floats, double fs, double offsetHz) {
        if (!(fs > 0.0)) return;
        if (!configured_ || !fe_.matches(fs, offsetHz)) reset(fs, offsetHz);
        fe_.process(iq, floats / 2, [this](float hz) { onSample(hz); });
        rfDb = fe_.rfDb();
        rfPow = 0.0;
        rfFloor = 0.0;
    }

    std::vector<CallRow> lastRows_;

    void collect(std::vector<CallRow>& rows) {
        rows.clear();
        int sync = (lastSync_ >= 0 && n_ - lastSync_ < kSyncHang) ? 1 : 0;
        for (int s = 0; s < 2; ++s) {
            SlotState& st = slots_[s];
            if (st.callActive && n_ - st.lastVoiceRef > kCallTimeout) endCall(st);
            if (!st.callActive && st.pcm.empty()) continue;
            CallRow row;
            row.talkgroup = st.talkgroup;
            row.timeslot = s + 1;
            row.radioId = st.radioId;
            row.encrypted = st.crypto() == Crypto::Encrypted ? 1 : 0;
            row.sync = sync;
            row.voiceErrs = st.voiceErrs;
            st.voiceErrs = 0;
            bool release = st.talkgroup != 0 || !st.callActive || st.pcm.size() >= kMaxHeldPcm;
            if (release && !st.pcm.empty()) {
                if (st.talkgroup == 0) unknownTgVoiceSamples += static_cast<int64_t>(st.pcm.size());
                row.pcm.swap(st.pcm);
                st.pcm.clear();
            }
            rows.push_back(std::move(row));
        }
        if (rows.empty()) {
            CallRow idle;
            idle.sync = sync;
            rows.push_back(std::move(idle));
        }
        lastRows_ = rows; // keep PCM alive for dmr_core_collect pointers
    }

private:
    void reset(double fs, double offsetHz) {
        fe_.configure(fs, offsetHz);
        configured_ = true;
        n_ = 0;
        lastSync_ = -1;
        candValid_ = false;
        holdoff_ = 0;
        events_.clear();
        bsRefValid_ = false;
        bsVote_ = 0;
        flywheelValid_ = false;
        flywheelMisses_ = 0;
        rrcReady_ = false;
        rrc_.clear();
        rrcHist_.clear();
        rrcPos_ = 0;
        for (auto& s : slots_) s = SlotState();
        std::memset(ring_, 0, sizeof(ring_));
    }

    float at(int64_t idx) const { return ring_[idx & kRingMask]; }

    void onSample(float hz) {
        // Root-raised-cosine matched filter (α=0.2, 6-symbol span) at 10 sps.
        // Replaces the old 3-tap average for SDRTrunk SoftSymbolProcessor parity.
        float y = rrcFilter(hz);
        ring_[n_ & kRingMask] = y;
        const int64_t c = n_;
        n_++;

        if (c >= 23 * kSps + 900 && c >= holdoff_) searchSync(c);
        if (candValid_ && c - cand_.ref > 4) {
            candValid_ = false;
            holdoff_ = cand_.ref + 20 * kSps;
            onSync(cand_.ref, cand_.pattern, cand_.hi, cand_.lo);
        }
        // Coast through one missed voice-A sync: if a call is active and the next
        // expected A burst is overdue without a sync, schedule from the flywheel.
        maybeFlywheel(c);
        if (!events_.empty()) runDueEvents();
    }

    float rrcFilter(float x) {
        if (!rrcReady_) {
            // 61 taps = 6 symbols * 10 sps + 1; α = 0.2.
            const int taps = 61;
            const int mid = taps / 2;
            const double alpha = 0.2;
            const double T = kSps;
            rrc_.assign(static_cast<size_t>(taps), 0.0f);
            double sum = 0.0;
            for (int i = 0; i < taps; ++i) {
                double t = (i - mid) / T;
                double h;
                if (std::fabs(t) < 1e-9) {
                    h = (1.0 + alpha * (4.0 / kPi - 1.0));
                } else if (std::fabs(std::fabs(t) - 1.0 / (4.0 * alpha)) < 1e-9) {
                    const double a = alpha;
                    h = (a / std::sqrt(2.0)) *
                        ((1.0 + 2.0 / kPi) * std::sin(kPi / (4.0 * a)) +
                         (1.0 - 2.0 / kPi) * std::cos(kPi / (4.0 * a)));
                } else {
                    const double num = std::sin(kPi * t * (1.0 - alpha)) +
                                       4.0 * alpha * t * std::cos(kPi * t * (1.0 + alpha));
                    const double den = kPi * t * (1.0 - (4.0 * alpha * t) * (4.0 * alpha * t));
                    h = num / den;
                }
                rrc_[static_cast<size_t>(i)] = static_cast<float>(h);
                sum += h;
            }
            for (auto& v : rrc_) v = static_cast<float>(v / sum);
            rrcHist_.assign(static_cast<size_t>(taps * 2), 0.0f);
            rrcPos_ = 0;
            rrcReady_ = true;
        }
        const int taps = static_cast<int>(rrc_.size());
        rrcHist_[static_cast<size_t>(rrcPos_)] = x;
        rrcHist_[static_cast<size_t>(rrcPos_ + taps)] = x;
        rrcPos_ = (rrcPos_ + 1) % taps;
        const float* h = rrc_.data();
        const float* s = rrcHist_.data() + rrcPos_;
        float y = 0.0f;
        for (int k = 0; k < taps; ++k) y += h[k] * s[k];
        return y;
    }

    void maybeFlywheel(int64_t c) {
        if (!flywheelValid_) return;
        // Expected next voice-A sync ~360 ms after previous A (6 bursts * 60 ms).
        const int64_t due = flywheelRef_ + 6LL * kSlotSpacing;
        if (c < due + kBurstAfter) return;
        if (lastSync_ >= flywheelRef_) {
            // A real sync arrived; advance flywheel from it.
            if (lastSync_ >= due - kHalfSpacing) {
                flywheelRef_ = lastSync_;
            }
            return;
        }
        // Missed voice-A: coast one superframe using last levels.
        flywheelMisses_++;
        if (flywheelMisses_ > 1) {
            flywheelValid_ = false;
            return;
        }
        onSync(due, flywheelPattern_, flywheelHi_, flywheelLo_);
        flywheelRef_ = due;
    }

    struct Candidate {
        int64_t ref;
        int pattern;
        float hi, lo, score;
    };

    void searchSync(int64_t c) {
        float v[24];
        float total = 0.0f;
        for (int j = 0; j < 24; ++j) {
            v[j] = at(c - static_cast<int64_t>(kSps) * (23 - j));
            total += v[j];
        }
        for (int p = 0; p < kPatternCount; ++p) {
            const SyncPattern& pat = kPatterns[p];
            // Elizabethton / Erwin are repeater (BS) conventional. MS/direct patterns
            // false-lock on discriminator noise and inflate sync while LC never lands.
            if (!pat.bs) continue;
            float sumPlus = 0.0f;
            for (int j = 0; j < 24; ++j) {
                if (pat.sign[j] > 0) sumPlus += v[j];
            }
            float hi = sumPlus / pat.nPlus;
            float lo = (total - sumPlus) / (24 - pat.nPlus);
            float d = hi - lo;
            if (d < kMinSyncDev || d > kMaxSyncDev) continue;
            float mid = 0.5f * (hi + lo);
            float margin = 0.28f * d;
            int violations = 0;
            float err = 0.0f;
            for (int j = 0; j < 24; ++j) {
                float rel = (v[j] - mid) * pat.sign[j];
                if (rel < margin) violations++;
                float e = v[j] - (pat.sign[j] > 0 ? hi : lo);
                err += e * e;
            }
            // Accepted sync must be sliceable: zero violations and tight sigma.
            if (violations > 0) continue;
            float sigma = std::sqrt(err / 24.0f);
            if (sigma > 0.12f * d) continue;
            // Sub-sample timing: try ±1 sample around the candidate for better score.
            int64_t bestRef = c;
            float bestScore = d / (sigma + 1.0f);
            float bestHi = hi, bestLo = lo;
            for (int dOff = -1; dOff <= 1; dOff += 2) {
                float vv[24];
                float tot = 0.0f;
                for (int j = 0; j < 24; ++j) {
                    vv[j] = at(c + dOff - static_cast<int64_t>(kSps) * (23 - j));
                    tot += vv[j];
                }
                float sp = 0.0f;
                for (int j = 0; j < 24; ++j) if (pat.sign[j] > 0) sp += vv[j];
                float h2 = sp / pat.nPlus;
                float l2 = (tot - sp) / (24 - pat.nPlus);
                float d2 = h2 - l2;
                if (d2 < kMinSyncDev || d2 > kMaxSyncDev) continue;
                float mid2 = 0.5f * (h2 + l2);
                float margin2 = 0.28f * d2;
                int viol2 = 0;
                float err2 = 0.0f;
                for (int j = 0; j < 24; ++j) {
                    if ((vv[j] - mid2) * pat.sign[j] < margin2) viol2++;
                    float e = vv[j] - (pat.sign[j] > 0 ? h2 : l2);
                    err2 += e * e;
                }
                if (viol2 > 0) continue;
                float sig2 = std::sqrt(err2 / 24.0f);
                if (sig2 > 0.12f * d2) continue;
                float sc = d2 / (sig2 + 1.0f);
                if (sc > bestScore) {
                    bestScore = sc;
                    bestRef = c + dOff;
                    bestHi = h2;
                    bestLo = l2;
                }
            }
            if (!candValid_ || bestScore > cand_.score) {
                cand_ = Candidate{bestRef, p, bestHi, bestLo, bestScore};
                candValid_ = true;
            }
        }
    }

    int sliceDibit(int64_t idx, float mid, float half) const {
        float v = (at(idx) - mid) / half;
        if (v >= 2.0f / 3.0f) return 1;
        if (v >= 0.0f) return 0;
        if (v >= -2.0f / 3.0f) return 2;
        return 3;
    }

    void onSync(int64_t ref, int patternIdx, float hi, float lo) {
        const SyncPattern& pat = kPatterns[patternIdx];
        syncCount++;
        fe_.armAfc();
        if (pat.voice) voiceSyncCount++;
        else dataSyncCount++;
        if (lastSync_ >= 0) {
            double spacing = static_cast<double>(ref - lastSync_);
            // Expected BS alternation is half-slot (30 ms); same-slot is 60 ms.
            double nearest = (std::fabs(spacing - kHalfSpacing) < std::fabs(spacing - kSlotSpacing))
                                 ? static_cast<double>(kHalfSpacing)
                                 : static_cast<double>(kSlotSpacing);
            syncSpacingErrAccum += spacing - nearest;
            syncSpacingN++;
        }
        lastSync_ = ref;
        float mid = 0.5f * (hi + lo);
        float half = 0.5f * (hi - lo);
        freqOffsetHz = mid; // discriminator mid ≈ residual carrier offset

        int slot = pat.slot;
        if (pat.bs) {
            // CACH (12 dibits) precedes the burst; TACT TC bit = MSB of CACH dibit 2.
            int64_t cachDibit2 = ref + static_cast<int64_t>(kSps) * (-12 + 2 - kSyncLastDibit);
            int tc = (sliceDibit(cachDibit2, mid, half) >> 1) & 1;
            slot = tc;
            if (bsRefValid_ && ref - bsRef_ < 10LL * kDemodRate) {
                double k = static_cast<double>(ref - bsRef_) / kHalfSpacing;
                long kr = std::lround(k);
                if (std::fabs(k - kr) * kHalfSpacing < 60.0) {
                    int pred = bsRefSlot_ ^ static_cast<int>(kr & 1);
                    const bool bothLive = slots_[0].callActive && slots_[1].callActive;
                    if (bothLive && pred != tc) {
                        // Police and Fire up together. A guessed slot pours one
                        // call's AMBE into the other's vocoder and both sound garbled.
                        // Drop this burst instead of crossing them.
                        return;
                    }
                    if (pred == tc) {
                        bsVote_ = std::min(bsVote_ + 1, 8);
                        slot = pred;
                    } else if (--bsVote_ < -3) {
                        bsVote_ = 0;
                        slot = tc;
                    } else {
                        slot = pred;
                    }
                }
            }
            bsRef_ = ref;
            bsRefSlot_ = slot;
            bsRefValid_ = true;
        }

        SlotState& st = slots_[slot];
        st.mid = mid;
        st.half = half;

        events_.erase(std::remove_if(events_.begin(), events_.end(), [&](const BurstEvent& e) {
                          return e.slot == slot && e.burst > 0 && e.ref > ref - kHalfSpacing;
                      }),
                      events_.end());
        events_.push_back(BurstEvent{ref, slot, pat.voice ? 0 : -1, mid, half});
        if (pat.voice) {
            for (int k = 1; k <= 5; ++k) {
                // Predicted B-F bursts: refine timing ±2 samples around nominal spacing
                // instead of blind 60 ms (SDRTrunk SoftSymbolProcessor style).
                int64_t nominal = ref + static_cast<int64_t>(kSlotSpacing) * k;
                int64_t best = nominal;
                float bestPower = 0.0f;
                for (int off = -2; off <= 2; ++off) {
                    int64_t idx = nominal + off;
                    float v = std::fabs(at(idx) - mid);
                    if (v > bestPower) {
                        bestPower = v;
                        best = idx;
                    }
                }
                events_.push_back(BurstEvent{best, slot, k, mid, half});
            }
            flywheelRef_ = ref;
            flywheelPattern_ = patternIdx;
            flywheelHi_ = hi;
            flywheelLo_ = lo;
            flywheelMisses_ = 0;
            flywheelValid_ = true;
        }
    }

    void runDueEvents() {
        const int64_t newest = n_ - 1;
        for (size_t i = 0; i < events_.size();) {
            if (newest >= events_[i].ref + kBurstAfter) {
                BurstEvent ev = events_[i];
                events_.erase(events_.begin() + static_cast<long>(i));
                decodeBurst(ev);
            } else {
                ++i;
            }
        }
    }

    void decodeBurst(const BurstEvent& ev) {
        SlotState& st = slots_[ev.slot];
        // Levels captured with this burst. A later sync rewrites st.mid, and
        // slicing voice with those levels garbles AMBE.
        float mid = ev.mid;
        float half = ev.half;
        if (half < 100.0f) return;
        uint8_t bits[264];
        float errSum = 0.0f;
        for (int k = 0; k < 132; ++k) {
            int64_t idx = ev.ref + static_cast<int64_t>(kSps) * (k - kSyncLastDibit);
            int d = sliceDibit(idx, mid, half);
            bits[2 * k] = static_cast<uint8_t>((d >> 1) & 1);
            bits[2 * k + 1] = static_cast<uint8_t>(d & 1);
            static const float kLevel[4] = {1.0f / 3.0f, 1.0f, -1.0f / 3.0f, -1.0f};
            errSum += std::fabs((at(idx) - mid) / half - kLevel[d]);
        }
        const float meanErr = errSum / 132.0f;
        sliceErrAccum += meanErr;
        sliceErrN++;
        // Predicted bursts are scheduled blind; noise after an unkey slices with large error.
        if (ev.burst > 0 && meanErr > kMaxSliceError) {
            sliceRejects++;
            return;
        }
        if (ev.burst < 0) {
            handleData(st, bits, ev.ref);
        } else {
            handleVoice(st, ev.burst, bits, ev.ref);
        }
    }

    void startCall(SlotState& st) {
        st.callActive = true;
        st.talkgroup = 0;
        st.radioId = 0;
        st.lcKnown = false;
        st.lcPrivacy = false;
        st.piSet = st.piClear = 0;
        st.rawPiSet = st.rawPiClear = 0;
        st.embBits = 0;
        st.heldFrames.clear();
        st.lastSample = 0.0f;
        st.voiceErrs = 0;
        mbe_initMbeParms(&st.cur, &st.prev, &st.prevEnh);
        st.seedSticky(n_);
    }

    void endCall(SlotState& st) {
        // Don't drop trailing AMBE when EMB never completed — synthesize if clear.
        if (!st.heldFrames.empty() && st.crypto() != Crypto::Encrypted) {
            if (!st.lcKnown) {
                st.seedSticky(n_);
                if (!st.lcKnown) {
                    st.lcKnown = true;
                    st.lcPrivacy = false;
                }
            }
            flushHeld(st);
        }
        st.callActive = false;
        st.heldFrames.clear();
        st.embBits = 0;
    }

    void applyLc(SlotState& st, const LinkControl& lc) {
        st.talkgroup = lc.talkgroup;
        st.radioId = lc.source;
        st.lcKnown = true;
        st.lcPrivacy = lc.privacy;
        st.stickyTg = lc.talkgroup;
        st.stickySrc = lc.source;
        st.stickyPrivacy = lc.privacy;
        st.stickyAt = n_;
        lcHits++;
    }

    void handleData(SlotState& st, const uint8_t bits[264], int64_t ref) {
        LinkControl lc;
        // The Reed-Solomon mask identifies the burst. A raw data-type nibble
        // is unprotected and was dropping voice headers on the first bit error.
        if (decodeFullLcBurst(bits, 0x96, lc)) {
            bool sameCall = st.callActive && st.lcKnown && st.talkgroup == lc.talkgroup &&
                            st.radioId == lc.source && ref - st.lastVoiceRef < kCallTimeout;
            if (!sameCall) startCall(st);
            applyLc(st, lc);
            st.lastVoiceRef = ref;
            flushHeld(st);
        } else if (decodeFullLcBurst(bits, 0x99, lc)) {
            if (st.callActive) {
                applyLc(st, lc);
                flushHeld(st);
                endCall(st);
            }
        }
    }

    void handleVoice(SlotState& st, int burst, const uint8_t bits[264], int64_t ref) {
        if (burst == 0) {
            if (!st.callActive || ref - st.lastVoiceRef > kCallTimeout) startCall(st);
        } else if (!st.callActive) {
            return;
        }
        st.lastVoiceRef = ref;
        if (burst > 0) parseEmb(st, burst, bits);

        std::array<std::array<uint8_t, 72>, 3> frames;
        std::memcpy(frames[0].data(), bits, 72);
        std::memcpy(frames[1].data(), bits + 72, 36);
        std::memcpy(frames[1].data() + 36, bits + 156, 36);
        std::memcpy(frames[2].data(), bits + 192, 72);

        Crypto crypto = st.crypto();
        if (crypto == Crypto::Encrypted) {
            st.heldFrames.clear();
            return;
        }
        if (crypto == Crypto::Unknown) {
            for (auto& f : frames) st.heldFrames.push_back(f);
            if (st.heldFrames.size() > kMaxHeldFrames) {
                st.heldFrames.erase(st.heldFrames.begin(),
                                    st.heldFrames.begin() + static_cast<long>(st.heldFrames.size() - kMaxHeldFrames));
            }
            st.seedSticky(n_);
            if (st.crypto() == Crypto::Clear) {
                flushHeld(st);
                return;
            }
            return;
        }
        flushHeld(st);
        for (auto& f : frames) synthesize(st, f.data());
    }

    void flushHeld(SlotState& st) {
        if (st.crypto() != Crypto::Clear) {
            st.heldFrames.clear();
            return;
        }
        for (auto& f : st.heldFrames) synthesize(st, f.data());
        st.heldFrames.clear();
    }

    void parseEmb(SlotState& st, int burst, const uint8_t bits[264]) {
        const uint8_t* e0 = bits + 108;
        int cc = bitsToInt(e0, 4);
        int pi = e0[4] & 1;
        int lcss = bitsToInt(e0 + 5, 2);
        const uint8_t* frag = bits + 116;

        static const int kExpectedLcss[6] = {-1, 1, 3, 3, 2, -1};
        int expected = kExpectedLcss[burst];
        bool lcssOk = expected < 0 || lcss == expected;
        // One flipped LCSS bit used to wipe the whole EMB assembly. Once the
        // voice burst train is scheduled from sync, trust the burst index and
        // keep collecting fragments; still prefer a matching LCSS when present.
        bool inTrain = burst >= 1 && burst <= 4;

        if (pi) st.rawPiSet++; else st.rawPiClear++;
        if (lcssOk || (inTrain && st.cc >= 0 && cc == st.cc)) {
            st.cc = cc;
            if (pi) st.piSet++; else st.piClear++;
        } else if (inTrain && st.cc < 0) {
            st.cc = cc;
            if (pi) st.piSet++; else st.piClear++;
        }

        if (burst == 1 && (lcss == 1 || lcssOk || inTrain)) {
            std::memcpy(st.emb, frag, 32);
            st.embBits = 32;
        } else if (burst >= 2 && burst <= 3 && st.embBits == 32 * (burst - 1)) {
            std::memcpy(st.emb + st.embBits, frag, 32);
            st.embBits += 32;
        } else if (burst == 4 && st.embBits >= 96) {
            if (st.embBits == 96) std::memcpy(st.emb + 96, frag, 32);
            st.embBits = 0;
            LinkControl lc;
            if (decodeEmbeddedLc(st.emb, lc)) {
                applyLc(st, lc);
                flushHeld(st);
            } else {
                // Keep sticky / soft-clear path so voice continues even when checksum fails.
                st.seedSticky(n_);
                if (st.crypto() == Crypto::Clear) flushHeld(st);
            }
        } else if (burst == 1) {
            // Late/odd B: restart rather than append onto a stale fragment.
            std::memcpy(st.emb, frag, 32);
            st.embBits = 32;
        }
    }

    void synthesize(SlotState& st, const uint8_t* bits72) {
        framesSynth++;
        char fr[4][24];
        char ambeD[49];
        char errStr[64];
        float out8k[160];
        int errs = 0, errs2 = 0;
        deinterleaveAmbe(bits72, fr);
        mbe_processAmbe3600x2450Framef(out8k, &errs, &errs2, errStr, fr, ambeD,
                                       &st.cur, &st.prev, &st.prevEnh, 3);
        st.voiceErrs += errs2;
        voiceErrsTotal += errs2;
        // mbelib writes exact silence after repeated bad frames. That mute is
        // the chop. Replay the last voiced 20 ms instead of a hole.
        float energy = 0.0f;
        for (int i = 0; i < 160; ++i) energy += out8k[i] * out8k[i];
        if (energy == 0.0f && st.pcm.size() >= 320) {
            st.pcm.insert(st.pcm.end(), st.pcm.end() - 320, st.pcm.end());
            return;
        }
        st.pcm.reserve(st.pcm.size() + 320);
        float last = st.lastSample;
        for (int i = 0; i < 160; ++i) {
            float s = std::max(-1.0f, std::min(1.0f, out8k[i] * kAmbeGain));
            st.pcm.push_back(0.5f * (last + s));
            st.pcm.push_back(s);
            last = s;
        }
        st.lastSample = last;
        if (st.pcm.size() > kMaxHeldPcm * 2) {
            st.pcm.erase(st.pcm.begin(), st.pcm.begin() + static_cast<long>(st.pcm.size() - kMaxHeldPcm * 2));
        }
    }

    FrontEnd fe_;
    bool configured_ = false;
    float ring_[kRingSize] = {};
    std::vector<float> rrc_;
    std::vector<float> rrcHist_;
    int rrcPos_ = 0;
    bool rrcReady_ = false;
    int64_t n_ = 0;
    int64_t lastSync_ = -1;
    Candidate cand_{};
    bool candValid_ = false;
    int64_t holdoff_ = 0;
    std::vector<BurstEvent> events_;
    bool flywheelValid_ = false;
    int64_t flywheelRef_ = 0;
    int flywheelPattern_ = 0;
    float flywheelHi_ = 0.0f, flywheelLo_ = 0.0f;
    int flywheelMisses_ = 0;
    bool bsRefValid_ = false;
    int64_t bsRef_ = 0;
    int bsRefSlot_ = 0;
    int bsVote_ = 0;
    SlotState slots_[2];
};

#ifndef HOST_DMR_REPLAY
ObjectRegistry<DmrDecoder> gDecoders;

jobjectArray runDecoder(JNIEnv* env, DmrDecoder* dec, jfloatArray iq, double fs, double offsetHz) {
    std::vector<float> buf;
    if (iq) {
        jsize n = env->GetArrayLength(iq);
        buf.resize(static_cast<size_t>(n));
        if (n > 0) env->GetFloatArrayRegion(iq, 0, n, buf.data());
    }
    std::vector<CallRow> rows;
    if (dec) {
        std::lock_guard<std::mutex> lock(dec->mu);
        dec->process(buf.data(), static_cast<int>(buf.size()), fs, offsetHz);
        dec->collect(rows);
    } else {
        rows.emplace_back();
    }

    jclass objCls = env->FindClass("java/lang/Object");
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(1 + rows.size()), objCls, nullptr);
    std::vector<jint> meta;
    meta.reserve(rows.size() * 6);
    for (const auto& r : rows) {
        meta.push_back(r.talkgroup);
        meta.push_back(r.timeslot);
        meta.push_back(r.radioId);
        meta.push_back(r.encrypted);
        meta.push_back(r.sync);
        meta.push_back(static_cast<jint>(r.pcm.size()));
        meta.push_back(r.voiceErrs);
    }
    jintArray metaArr = env->NewIntArray(static_cast<jsize>(meta.size()));
    env->SetIntArrayRegion(metaArr, 0, static_cast<jsize>(meta.size()), meta.data());
    env->SetObjectArrayElement(out, 0, metaArr);
    env->DeleteLocalRef(metaArr);
    for (size_t i = 0; i < rows.size(); ++i) {
        jfloatArray pcm = env->NewFloatArray(static_cast<jsize>(rows[i].pcm.size()));
        if (!rows[i].pcm.empty()) {
            env->SetFloatArrayRegion(pcm, 0, static_cast<jsize>(rows[i].pcm.size()), rows[i].pcm.data());
        }
        env->SetObjectArrayElement(out, static_cast<jsize>(1 + i), pcm);
        env->DeleteLocalRef(pcm);
    }
    return out;
}
#endif  // !HOST_DMR_REPLAY

}  // namespace

#include "dmr_core.h"

extern "C" DmrCore* dmr_core_create(void) {
    return reinterpret_cast<DmrCore*>(new DmrDecoder());
}

extern "C" void dmr_core_destroy(DmrCore* d) {
    delete reinterpret_cast<DmrDecoder*>(d);
}

extern "C" void dmr_core_process(DmrCore* d, const float* iq, int floats, double sample_rate,
                                 double offset_hz) {
    auto* dec = reinterpret_cast<DmrDecoder*>(d);
    if (!dec || !iq || floats < 2) return;
    std::lock_guard<std::mutex> lock(dec->mu);
    dec->process(iq, floats, sample_rate, offset_hz);
}

extern "C" int dmr_core_stats(DmrCore* d, DmrCoreStats* out) {
    if (!d || !out) return -1;
    auto* dec = reinterpret_cast<DmrDecoder*>(d);
    std::lock_guard<std::mutex> lock(dec->mu);
    out->sync_count = dec->syncCount;
    out->voice_sync_count = dec->voiceSyncCount;
    out->data_sync_count = dec->dataSyncCount;
    out->lc_hits = dec->lcHits;
    out->voice_errs = dec->voiceErrsTotal;
    out->slice_rejects = dec->sliceRejects;
    out->frames_synth = dec->framesSynth;
    out->mean_slice_err = dec->sliceErrN > 0 ? dec->sliceErrAccum / dec->sliceErrN : 0.0;
    out->sync_spacing_err =
        dec->syncSpacingN > 0 ? dec->syncSpacingErrAccum / dec->syncSpacingN : 0.0;
    out->freq_offset_hz = dec->freqOffsetHz;
    out->unknown_tg_voice_ms = dec->unknownTgVoiceSamples * 1000 / 16000;
    out->rf_db = dec->rfDb;
    return 0;
}

extern "C" int dmr_core_collect(DmrCore* d, DmrCoreCall* out, int max_calls) {
    if (!d || !out || max_calls < 1) return 0;
    auto* dec = reinterpret_cast<DmrDecoder*>(d);
    {
        std::lock_guard<std::mutex> lock(dec->mu);
        std::vector<CallRow> rows;
        dec->collect(rows);
    }
    const auto& rows = dec->lastRows_;
    int n = static_cast<int>(std::min(rows.size(), static_cast<size_t>(max_calls)));
    for (int i = 0; i < n; ++i) {
        out[i].talkgroup = rows[static_cast<size_t>(i)].talkgroup;
        out[i].timeslot = rows[static_cast<size_t>(i)].timeslot;
        out[i].radio_id = rows[static_cast<size_t>(i)].radioId;
        out[i].encrypted = rows[static_cast<size_t>(i)].encrypted;
        out[i].sync = rows[static_cast<size_t>(i)].sync;
        out[i].voice_errs = rows[static_cast<size_t>(i)].voiceErrs;
        out[i].pcm = rows[static_cast<size_t>(i)].pcm.data();
        out[i].pcm_samples = static_cast<int>(rows[static_cast<size_t>(i)].pcm.size());
    }
    return n;
}

#ifndef HOST_DMR_REPLAY
extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeProcess(
        JNIEnv* env, jobject thiz, jfloatArray iq, jdouble sampleRate, jdouble offsetHz) {
    return runDecoder(env, gDecoders.get(env, thiz), iq, sampleRate, offsetHz);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeStats(JNIEnv* env, jobject thiz) {
    DmrDecoder* dec = gDecoders.get(env, thiz);
    // [0] sync [1] lcHits [2] voiceErrs [3] sliceRejects
    // [4] voiceSync [5] dataSync [6] framesSynth
    // [7] meanSliceErr*1000 [8] syncSpacingErr*100 [9] freqOffsetHz
    // [10] unknownTgVoiceMs [11] rfDb*10
    jint vals[12] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -990};
    if (dec) {
        std::lock_guard<std::mutex> lock(dec->mu);
        vals[0] = static_cast<jint>(std::min<int64_t>(dec->syncCount, INT32_MAX));
        vals[1] = static_cast<jint>(std::min<int64_t>(dec->lcHits, INT32_MAX));
        vals[2] = static_cast<jint>(std::min<int64_t>(dec->voiceErrsTotal, INT32_MAX));
        vals[3] = static_cast<jint>(std::min<int64_t>(dec->sliceRejects, INT32_MAX));
        vals[4] = static_cast<jint>(std::min<int64_t>(dec->voiceSyncCount, INT32_MAX));
        vals[5] = static_cast<jint>(std::min<int64_t>(dec->dataSyncCount, INT32_MAX));
        vals[6] = static_cast<jint>(std::min<int64_t>(dec->framesSynth, INT32_MAX));
        vals[7] = dec->sliceErrN > 0
                      ? static_cast<jint>(std::lround(dec->sliceErrAccum / dec->sliceErrN * 1000.0))
                      : 0;
        vals[8] = dec->syncSpacingN > 0
                      ? static_cast<jint>(std::lround(dec->syncSpacingErrAccum / dec->syncSpacingN * 100.0))
                      : 0;
        vals[9] = static_cast<jint>(std::lround(dec->freqOffsetHz));
        vals[10] = static_cast<jint>(
            std::min<int64_t>(dec->unknownTgVoiceSamples * 1000 / 16000, INT32_MAX));
        vals[11] = static_cast<jint>(std::lround(dec->rfDb * 10.0f));
    }
    jintArray out = env->NewIntArray(12);
    env->SetIntArrayRegion(out, 0, 12, vals);
    return out;
}

extern "C" JNIEXPORT jlong JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new DmrDecoder());
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeProcessHandle(
        JNIEnv* env, jobject, jlong handle, jfloatArray iq, jdouble sampleRate, jdouble offsetHz) {
    return runDecoder(env, reinterpret_cast<DmrDecoder*>(handle), iq, sampleRate, offsetHz);
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<DmrDecoder*>(handle);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_us_copix_meshrelay_feeder_digital_DmrDecoder_nativeScan(
        JNIEnv* env, jobject thiz, jfloatArray iq, jdouble sampleRate) {
    DmrDecoder* dec = gDecoders.get(env, thiz);
    std::vector<CallRow> rows;
    if (dec && iq && sampleRate > 0.0) {
        jsize n = env->GetArrayLength(iq);
        std::vector<float> buf(static_cast<size_t>(n));
        if (n > 0) env->GetFloatArrayRegion(iq, 0, n, buf.data());
        std::lock_guard<std::mutex> lock(dec->mu);
        dec->process(buf.data(), static_cast<int>(n), sampleRate, 0.0);
        dec->collect(rows);
    }
    for (const auto& r : rows) {
        if (r.timeslot > 0) {
            jint vals[5] = {r.talkgroup, r.timeslot, r.radioId, r.encrypted, 1};
            jintArray out = env->NewIntArray(5);
            env->SetIntArrayRegion(out, 0, 5, vals);
            return out;
        }
    }
    return env->NewIntArray(0);
}
#endif  // !HOST_DMR_REPLAY
