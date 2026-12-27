#pragma once
#include "wire.h"
// Six frames in the sender window plus one; initial reserve is unchanged.
#define PCM_DEPTH 7

typedef struct {
    uint8_t input[2][WIRE_PCM], draft[WIRE_PCM], out[WIRE_PCM];
    struct { bool used; uint32_t slot; uint8_t bytes[WIRE_PCM]; } slots[PCM_DEPTH];
    size_t input_count, draft_len, take_at;
    uint32_t input_slot[2], silence, resyncs, late, overflow, trims;
    uint64_t input_since, input_empty_at;
    uint64_t next, produced, played_bytes, prime_until;
    unsigned depth, empty_run, low_run, high_run, pad_bytes;
    uint8_t late_history;
    bool started, anchored, input_armed, paired, pair_first, pair_low;
} pcm_t;
void pcm_clear(pcm_t *p);
// Monotonic milliseconds, independent of the SCO sample clock.
void pcm_sco(pcm_t *p, uint8_t *bytes, size_t n, bool bad, uint64_t now);
unsigned pcm_take(pcm_t *p, unsigned frames, uint32_t *slot, uint8_t out[][WIRE_PCM], uint64_t now);
void pcm_put(pcm_t *p, uint32_t slot, const uint8_t frame[WIRE_PCM]);
