#pragma once

#include <cstddef>

struct Channelizer;

Channelizer* channelizer_create(double sampleRate, int audioRate, int maxChannels);
void channelizer_destroy(Channelizer* c);
void channelizer_set_channel(Channelizer* c, int index, double offsetHz);
/** Process interleaved float IQ. Fills outPcmByChannel[i] buffers (caller-owned pointers
 *  updated to heap arrays owned by Channelizer until next process/destroy). */
int channelizer_process(Channelizer* c, const float* iqInterleaved, int iqFloatCount,
                        float** outPcmByChannel, int* outSamplesByChannel);
