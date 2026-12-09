/*
 * Host DMR capture replay: reads a stereo float/PCM WAV of channel IQ (I=L, Q=R)
 * produced by GET /api/capture?channel=..., runs the JNI-free DMR core, prints counters.
 *
 *   dmr_replay capture.wav [sample_rate_hz]
 *
 * Build via tools/dmr_replay/Dockerfile (gcc container).
 */

#include "dmr_core.h"

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {

bool readWav(const char* path, std::vector<float>& iq, int& rate, int& chans) {
    FILE* f = std::fopen(path, "rb");
    if (!f) return false;
    char riff[12];
    if (std::fread(riff, 1, 12, f) != 12 || std::memcmp(riff, "RIFF", 4) != 0) {
        std::fclose(f);
        return false;
    }
    rate = 48000;
    chans = 2;
    uint16_t fmt = 1;
    uint16_t bits = 16;
    while (true) {
        char id[4];
        uint32_t sz = 0;
        if (std::fread(id, 1, 4, f) != 4 || std::fread(&sz, 4, 1, f) != 1) {
            std::fclose(f);
            return false;
        }
        if (std::memcmp(id, "fmt ", 4) == 0) {
            uint16_t audioFormat = 0, channels = 0, blockAlign = 0, bitsPer = 0;
            uint32_t sampleRate = 0, byteRate = 0;
            std::fread(&audioFormat, 2, 1, f);
            std::fread(&channels, 2, 1, f);
            std::fread(&sampleRate, 4, 1, f);
            std::fread(&byteRate, 4, 1, f);
            std::fread(&blockAlign, 2, 1, f);
            std::fread(&bitsPer, 2, 1, f);
            if (sz > 16) std::fseek(f, static_cast<long>(sz - 16), SEEK_CUR);
            fmt = audioFormat;
            bits = bitsPer;
            rate = static_cast<int>(sampleRate);
            chans = channels;
        } else if (std::memcmp(id, "data", 4) == 0) {
            std::vector<uint8_t> raw(sz);
            if (sz && std::fread(raw.data(), 1, sz, f) != sz) {
                std::fclose(f);
                return false;
            }
            std::fclose(f);
            if (fmt == 3 && bits == 32) {
                const float* p = reinterpret_cast<const float*>(raw.data());
                iq.assign(p, p + sz / 4);
            } else if (fmt == 1 && bits == 16) {
                const int16_t* p = reinterpret_cast<const int16_t*>(raw.data());
                const size_t n = sz / 2;
                iq.resize(n);
                for (size_t i = 0; i < n; ++i) iq[i] = p[i] / 32768.0f;
            } else {
                return false;
            }
            return true;
        } else {
            std::fseek(f, static_cast<long>(sz), SEEK_CUR);
        }
    }
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s capture.wav [sample_rate]\n", argv[0]);
        return 2;
    }
    std::vector<float> iq;
    int rate = 48000, chans = 2;
    if (!readWav(argv[1], iq, rate, chans)) {
        std::fprintf(stderr, "failed to read wav: %s\n", argv[1]);
        return 1;
    }
    if (argc >= 3) rate = std::atoi(argv[2]);
    if (chans == 1) {
        // Mono discriminator capture: synthesize tiny Q=0 IQ (not ideal).
        std::vector<float> stereo(iq.size() * 2);
        for (size_t i = 0; i < iq.size(); ++i) {
            stereo[2 * i] = iq[i];
            stereo[2 * i + 1] = 0.0f;
        }
        iq.swap(stereo);
    }
    DmrCore* core = dmr_core_create();
    const int chunk = rate * 2 / 10; // ~100 ms of interleaved IQ floats
    for (size_t i = 0; i + 4 <= iq.size();) {
        int n = static_cast<int>(std::min(iq.size() - i, static_cast<size_t>(chunk)));
        if (n & 1) n--;
        dmr_core_process(core, iq.data() + i, n, static_cast<double>(rate), 0.0);
        DmrCoreCall calls[4];
        int nc = dmr_core_collect(core, calls, 4);
        for (int c = 0; c < nc; ++c) {
            if (calls[c].talkgroup != 0 || calls[c].pcm_samples > 0) {
                std::printf("call tg=%d slot=%d radio=%d enc=%d pcm=%d errs=%d\n",
                            calls[c].talkgroup, calls[c].timeslot, calls[c].radio_id,
                            calls[c].encrypted, calls[c].pcm_samples, calls[c].voice_errs);
            }
        }
        i += static_cast<size_t>(n);
    }
    DmrCoreStats st{};
    dmr_core_stats(core, &st);
    std::printf(
        "stats sync=%lld voice_sync=%lld data_sync=%lld lc=%lld voice_errs=%lld "
        "slice_rejects=%lld frames=%lld mean_slice_err=%.4f spacing_err=%.2f "
        "freq_off=%.1f unknown_tg_ms=%lld rf_db=%.1f\n",
        static_cast<long long>(st.sync_count), static_cast<long long>(st.voice_sync_count),
        static_cast<long long>(st.data_sync_count), static_cast<long long>(st.lc_hits),
        static_cast<long long>(st.voice_errs), static_cast<long long>(st.slice_rejects),
        static_cast<long long>(st.frames_synth), st.mean_slice_err, st.sync_spacing_err,
        st.freq_offset_hz, static_cast<long long>(st.unknown_tg_voice_ms), st.rf_db);
    dmr_core_destroy(core);
    return 0;
}
