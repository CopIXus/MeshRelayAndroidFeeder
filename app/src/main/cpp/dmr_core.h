#pragma once

/*
 * JNI-free conventional DMR core. Used by the Android JNI wrapper and by
 * tools/dmr_replay on the host.
 */

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct DmrCore DmrCore;

typedef struct DmrCoreStats {
    int64_t sync_count;
    int64_t voice_sync_count;
    int64_t data_sync_count;
    int64_t lc_hits;
    int64_t voice_errs;
    int64_t slice_rejects;
    int64_t frames_synth;
    double mean_slice_err;
    double sync_spacing_err;
    double freq_offset_hz;
    int64_t unknown_tg_voice_ms;
    float rf_db;
} DmrCoreStats;

typedef struct DmrCoreCall {
    int talkgroup;
    int timeslot;
    int radio_id;
    int encrypted;
    int sync;
    int voice_errs;
    const float* pcm;
    int pcm_samples;
} DmrCoreCall;

DmrCore* dmr_core_create(void);
void dmr_core_destroy(DmrCore* d);

/** Feed interleaved float IQ. */
void dmr_core_process(DmrCore* d, const float* iq, int floats, double sample_rate, double offset_hz);

/** Fill stats; returns 0 on success. */
int dmr_core_stats(DmrCore* d, DmrCoreStats* out);

/**
 * Collect active calls into out[0..max_calls). Returns row count.
 * PCM pointers are valid until the next process/collect/destroy.
 */
int dmr_core_collect(DmrCore* d, DmrCoreCall* out, int max_calls);

#ifdef __cplusplus
}
#endif
