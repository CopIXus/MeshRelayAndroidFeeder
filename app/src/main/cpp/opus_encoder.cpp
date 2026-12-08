/*
 * libopus voice encoder for MRS1 feeds. Output is raw Opus packets (no OPS1 header).
 *
 * Settings: mono, OPUS_APPLICATION_VOIP, 16 kbit/s, complexity 5, 20 ms frames
 * (frameSamples = sampleRate / 50). Valid sample rates: 8000, 12000, 16000, 24000, 48000.
 * Incoming PCM is buffered; only complete 20 ms frames are encoded, the remainder waits.
 *
 * JNI (class us.copix.meshrelay.feeder.audio.OpusEncoder, member functions):
 *
 *   external fun nativeEncode(pcm: FloatArray, sampleRate: Int): ByteArray
 *       Legacy API used by OpusEncoder.kt today. Encoder state is per Kotlin OpusEncoder
 *       instance (identity via JNI weak ref), so each channel keeps its own residual PCM.
 *       Returns ONE decodable Opus packet: a single 20 ms packet, or when several frames
 *       are ready, those frames merged with the Opus repacketizer into one multi-frame
 *       packet (max 120 ms = 6 frames; any extra stays queued for the next call).
 *       Returns an empty array when less than one frame is buffered.
 *
 *   external fun nativeEncodeEach(pcm: FloatArray, sampleRate: Int): Array<ByteArray>
 *       Same per-instance state as nativeEncode, but returns every complete 20 ms frame as
 *       its own packet (what the Linux feeder sends: one AUDIO_OPUS per 20 ms).
 *
 *   external fun nativeCreate(sampleRate: Int, bitrate: Int, complexity: Int): Long
 *   external fun nativeEncodeFrames(handle: Long, pcm: FloatArray): Array<ByteArray>
 *       One 20 ms Opus packet per element (empty array when no complete frame).
 *   external fun nativeDestroy(handle: Long)
 */

#include <jni.h>
#include <android/log.h>
#include <opus.h>

#include <algorithm>
#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

#include "object_registry.h"

#define LOG_TAG "MeshRelayOpus"
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kMaxPacketBytes = 1275;
constexpr int kMaxFramesPerPacket = 6;

bool validOpusRate(int rate) {
    return rate == 8000 || rate == 12000 || rate == 16000 || rate == 24000 || rate == 48000;
}

class VoiceEncoder {
public:
    ~VoiceEncoder() { release(); }

    bool configure(int sampleRate, int bitrate, int complexity) {
        if (enc_ && sampleRate == sampleRate_ && bitrate == bitrate_ && complexity == complexity_) {
            return true;
        }
        release();
        if (!validOpusRate(sampleRate)) {
            ALOGW("unsupported opus sample rate %d", sampleRate);
            return false;
        }
        int err = OPUS_OK;
        enc_ = opus_encoder_create(sampleRate, 1, OPUS_APPLICATION_VOIP, &err);
        if (!enc_ || err != OPUS_OK) {
            ALOGW("opus_encoder_create failed: %s", opus_strerror(err));
            enc_ = nullptr;
            return false;
        }
        opus_encoder_ctl(enc_, OPUS_SET_BITRATE(bitrate));
        opus_encoder_ctl(enc_, OPUS_SET_COMPLEXITY(complexity));
        opus_encoder_ctl(enc_, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
        sampleRate_ = sampleRate;
        bitrate_ = bitrate;
        complexity_ = complexity;
        frameSamples_ = sampleRate / 50;
        pending_.clear();
        head_ = 0;
        queued_.clear();
        return true;
    }

    /** Appends PCM and encodes every complete frame into the packet queue. */
    void push(const float* pcm, int n) {
        if (!enc_) return;
        pending_.insert(pending_.end(), pcm, pcm + n);
        std::vector<float> frame(frameSamples_);
        unsigned char packet[kMaxPacketBytes];
        while (static_cast<int>(pending_.size() - head_) >= frameSamples_) {
            for (int i = 0; i < frameSamples_; ++i) {
                frame[i] = std::max(-1.0f, std::min(1.0f, pending_[head_ + i]));
            }
            head_ += frameSamples_;
            int nb = opus_encode_float(enc_, frame.data(), frameSamples_, packet, kMaxPacketBytes);
            if (nb > 0) {
                queued_.emplace_back(packet, packet + nb);
            } else if (nb < 0) {
                ALOGW("opus_encode_float failed: %s", opus_strerror(nb));
            }
        }
        if (head_ > 0 && head_ * 2 >= pending_.size()) {
            pending_.erase(pending_.begin(), pending_.begin() + static_cast<long>(head_));
            head_ = 0;
        }
    }

    std::vector<std::vector<uint8_t>> takeAllPackets() {
        std::vector<std::vector<uint8_t>> out(queued_.begin(), queued_.end());
        queued_.clear();
        return out;
    }

    /** Pops up to six queued frames merged into a single valid Opus packet. */
    std::vector<uint8_t> takeMergedPacket() {
        if (queued_.empty()) return {};
        if (queued_.size() == 1) {
            std::vector<uint8_t> one = std::move(queued_.front());
            queued_.pop_front();
            return one;
        }
        OpusRepacketizer* rp = opus_repacketizer_create();
        if (!rp) {
            std::vector<uint8_t> one = std::move(queued_.front());
            queued_.pop_front();
            return one;
        }
        size_t used = 0;
        while (used < queued_.size() && used < static_cast<size_t>(kMaxFramesPerPacket)) {
            const auto& p = queued_[used];
            if (opus_repacketizer_cat(rp, p.data(), static_cast<opus_int32>(p.size())) != OPUS_OK) {
                break;
            }
            ++used;
        }
        std::vector<uint8_t> merged;
        if (used == 0) {
            merged = std::move(queued_.front());
            used = 1;
        } else {
            merged.resize(kMaxFramesPerPacket * (kMaxPacketBytes + 2) + 8);
            opus_int32 nb = opus_repacketizer_out(rp, merged.data(), static_cast<opus_int32>(merged.size()));
            if (nb > 0) {
                merged.resize(static_cast<size_t>(nb));
            } else {
                merged = std::move(queued_.front());
                used = 1;
            }
        }
        opus_repacketizer_destroy(rp);
        queued_.erase(queued_.begin(), queued_.begin() + static_cast<long>(used));
        return merged;
    }

    std::mutex mu;

private:
    void release() {
        if (enc_) opus_encoder_destroy(enc_);
        enc_ = nullptr;
    }

    OpusEncoder* enc_ = nullptr;
    int sampleRate_ = 0;
    int bitrate_ = 0;
    int complexity_ = 0;
    int frameSamples_ = 0;
    std::vector<float> pending_;
    size_t head_ = 0;
    std::deque<std::vector<uint8_t>> queued_;
};

constexpr int kDefaultBitrate = 16000;
constexpr int kDefaultComplexity = 5;

ObjectRegistry<VoiceEncoder> gLegacyEncoders;

std::vector<float> readFloats(JNIEnv* env, jfloatArray arr) {
    std::vector<float> v;
    if (!arr) return v;
    jsize n = env->GetArrayLength(arr);
    v.resize(static_cast<size_t>(n));
    if (n > 0) env->GetFloatArrayRegion(arr, 0, n, v.data());
    return v;
}

jbyteArray toByteArray(JNIEnv* env, const std::vector<uint8_t>& bytes) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (arr && !bytes.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(bytes.size()),
                                reinterpret_cast<const jbyte*>(bytes.data()));
    }
    return arr;
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeEncode(
        JNIEnv* env, jobject thiz, jfloatArray pcm, jint sampleRate) {
    VoiceEncoder* enc = gLegacyEncoders.get(env, thiz);
    if (!enc) return env->NewByteArray(0);
    std::vector<float> samples = readFloats(env, pcm);
    std::vector<uint8_t> packet;
    {
        std::lock_guard<std::mutex> lock(enc->mu);
        if (!enc->configure(sampleRate, kDefaultBitrate, kDefaultComplexity)) {
            return env->NewByteArray(0);
        }
        enc->push(samples.data(), static_cast<int>(samples.size()));
        packet = enc->takeMergedPacket();
    }
    return toByteArray(env, packet);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeEncodeEach(
        JNIEnv* env, jobject thiz, jfloatArray pcm, jint sampleRate) {
    jclass byteArrCls = env->FindClass("[B");
    VoiceEncoder* enc = gLegacyEncoders.get(env, thiz);
    if (!enc) return env->NewObjectArray(0, byteArrCls, nullptr);
    std::vector<float> samples = readFloats(env, pcm);
    std::vector<std::vector<uint8_t>> packets;
    {
        std::lock_guard<std::mutex> lock(enc->mu);
        if (!enc->configure(sampleRate, kDefaultBitrate, kDefaultComplexity)) {
            return env->NewObjectArray(0, byteArrCls, nullptr);
        }
        enc->push(samples.data(), static_cast<int>(samples.size()));
        packets = enc->takeAllPackets();
    }
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(packets.size()), byteArrCls, nullptr);
    for (size_t i = 0; i < packets.size(); ++i) {
        jbyteArray b = toByteArray(env, packets[i]);
        env->SetObjectArrayElement(out, static_cast<jsize>(i), b);
        env->DeleteLocalRef(b);
    }
    return out;
}

extern "C" JNIEXPORT jlong JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeCreate(
        JNIEnv*, jobject, jint sampleRate, jint bitrate, jint complexity) {
    auto* enc = new VoiceEncoder();
    int br = bitrate > 0 ? bitrate : kDefaultBitrate;
    int cx = (complexity >= 0 && complexity <= 10) ? complexity : kDefaultComplexity;
    if (!enc->configure(sampleRate, br, cx)) {
        delete enc;
        return 0;
    }
    return reinterpret_cast<jlong>(enc);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeEncodeFrames(
        JNIEnv* env, jobject, jlong handle, jfloatArray pcm) {
    jclass byteArrCls = env->FindClass("[B");
    auto* enc = reinterpret_cast<VoiceEncoder*>(handle);
    if (!enc) return env->NewObjectArray(0, byteArrCls, nullptr);
    std::vector<float> samples = readFloats(env, pcm);
    std::vector<std::vector<uint8_t>> packets;
    {
        std::lock_guard<std::mutex> lock(enc->mu);
        enc->push(samples.data(), static_cast<int>(samples.size()));
        packets = enc->takeAllPackets();
    }
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(packets.size()), byteArrCls, nullptr);
    for (size_t i = 0; i < packets.size(); ++i) {
        jbyteArray b = toByteArray(env, packets[i]);
        env->SetObjectArrayElement(out, static_cast<jsize>(i), b);
        env->DeleteLocalRef(b);
    }
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_us_copix_meshrelay_feeder_audio_OpusEncoder_nativeDestroy(
        JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<VoiceEncoder*>(handle);
}
