#pragma once

/*
 * FFT channelizer: one shared sqrt-Hann-windowed FFT (50 % overlap) of the wideband IQ,
 * per-channel bin selection + small IFFT to complex baseband, sqrt-Hann synthesis
 * weighted overlap-add, then NFM discriminator or AM envelope, audio low-pass and
 * resampling to audioRate.
 *
 * mode: 0 = NFM (default), 1 = AM (aviation / airband).
 * NFM PCM scaling matches NfmDemod.kt: +/-5 kHz deviation -> +/-1.0, soft-limited.
 * AM mutes PCM when RF power is at the noise floor so idle Tower/CTAF is silent.
 * Not thread-safe: one caller thread per Channelizer.
 */

struct Channelizer;

Channelizer* channelizer_create(double sampleRate, int audioRate, int maxChannels);
void channelizer_destroy(Channelizer* c);

/** offsetHz is relative to the tuner center. NaN (or out of band) disables the slot. */
void channelizer_set_channel(Channelizer* c, int index, double offsetHz, int mode);

/**
 * Feeds interleaved float I,Q (any length; partial blocks are buffered).
 * On return outPcmByChannel[i] / outSamplesByChannel[i] describe the PCM produced for
 * slot i during this call (nullptr / 0 when none). Buffers are owned by the Channelizer
 * and stay valid until the next process or destroy call. Returns maxChannels.
 */
int channelizer_process(Channelizer* c, const float* iqInterleaved, int iqFloatCount,
                        float** outPcmByChannel, int* outSamplesByChannel);

/**
 * Fills rfDbOverFloor[0..maxChannels) with each active slot's RF level in dB above the
 * noise floor (negative when below). Inactive slots get NaN. Returns maxChannels.
 */
int channelizer_rf_levels(Channelizer* c, float* rfDbOverFloor);
