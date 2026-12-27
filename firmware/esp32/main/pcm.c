#include "pcm.h"
#include <string.h>
#include "mbedtls/platform_util.h"

#define SCO_EMPTY_GRACE_MS 8
#define CAPTURE_BACKLOG_MS 1000
#define TRIM_DEPTH 3
#define TRIM_PERIODS (10000 / 20)  // 10 s of 20-ms SCO playout frames.

void pcm_clear(pcm_t *p) { mbedtls_platform_zeroize(p, sizeof *p); }

static void reset_playout(pcm_t *p)
{
    ++p->resyncs;
    p->started = p->anchored = false;
    p->depth = p->empty_run = p->low_run = p->high_run = p->late_history = 0;
    p->pair_first = false;
    for (unsigned i=0; i<PCM_DEPTH; ++i) p->slots[i].used = false;
    // Leave the partially played frame and the independent capture queue alone.
}

static void trim_playout(pcm_t *p)
{
    if (p->depth < TRIM_DEPTH) { p->high_run = 0; return; }
    if (++p->high_run < TRIM_PERIODS) return;
    p->high_run = 0;
    unsigned oldest = PCM_DEPTH;
    for (unsigned i=0; i<PCM_DEPTH; ++i)
        if (p->slots[i].used && (oldest == PCM_DEPTH || p->slots[i].slot < p->slots[oldest].slot)) oldest = i;
    p->next = (uint64_t)p->slots[oldest].slot + 1;
    p->slots[oldest].used = false;
    --p->depth;
    ++p->trims;
}

static void slew_playout(pcm_t *p)
{
    bool low = !p->depth;
    if (p->paired) {
        // The two depths may be 1 then 0 on every pair. Use their minimum
        // instead of letting the first sample of every pair reset low_run.
        p->pair_first = !p->pair_first;
        if (p->pair_first) { p->pair_low = low; return; }
        low |= p->pair_low;
    }
    if (!low) p->low_run = 0;
    else if (++p->low_run == 8) { p->pad_bytes = 2; p->low_run = 0; }
}

static void frame_for_sco(pcm_t *p)
{
    memset(p->out, 0, sizeof p->out);
    p->take_at = 0;
    p->pad_bytes = 0;
    if (!p->started && (p->depth < 2 || p->played_bytes < p->prime_until)) {
        ++p->silence;
        return;
    }
    p->started = true;
    uint64_t slot = p->next++;
    for (unsigned i=0; i<PCM_DEPTH; ++i) {
        if (p->slots[i].used && p->slots[i].slot == slot) {
            memcpy(p->out, p->slots[i].bytes, WIRE_PCM);
            p->slots[i].used = false;
            --p->depth;
            p->empty_run = 0;
            // Correct slow clock skew before the 7.5-ms SCO packetisation
            // turns a vanishing reserve into a periodic underrun. At low
            // water only, hold one sample every eight frames (or pairs).
            // No slot moves or fills a hole; this only slews the sample clock.
            slew_playout(p);
            trim_playout(p);
            return;
        }
    }
    ++p->silence;
    p->high_run = 0;
    if (p->paired) { p->pair_first = false; p->low_run = 0; }
    if (p->depth) p->empty_run = 0; // A hole before buffered audio, not an empty queue.
    else if (++p->empty_run == 3) reset_playout(p);
    else p->pad_bytes = 40; // 2.5 ms of silence helps rebuild timing reserve after a delay step.
}

static void pop_capture(pcm_t *p, unsigned frames)
{
    p->input_count -= frames;
    if (p->input_count) {
        memcpy(p->input[0],p->input[1],WIRE_PCM);
        p->input_slot[0] = p->input_slot[1];
    }
}

static void expire_capture(pcm_t *p, uint64_t now)
{
    if (p->input_count && now - p->input_since >= CAPTURE_BACKLOG_MS) {
        // Only one frame per continuous second, even after a worker stall.
        // Its capture slot was already assigned; no Wire seq has been used.
        pop_capture(p,1);
        p->input_since = now;
        if (!p->input_count) p->input_empty_at = now;
    }
}

void pcm_sco(pcm_t *p, uint8_t *b, size_t n, bool bad, uint64_t now)
{
    expire_capture(p,now);
    size_t off = 0;
    while (off < n) {
        size_t k = WIRE_PCM - p->draft_len;
        if (k > n-off) k = n-off;
        if (bad) memset(p->draft + p->draft_len, 0, k);
        else memcpy(p->draft + p->draft_len, b + off, k);
        p->draft_len += k;
        off += k;
        if (p->draft_len == WIRE_PCM) {
            if (p->input_count == 2) pop_capture(p,1);
            if (p->produced <= UINT32_MAX) {
                if (!p->input_count) {
                    // A sub-packet gap is not evidence that the sender caught
                    // up: the next nominally due frame may be split across SCO
                    // packets. Normal paced capture empties for longer than this.
                    if (!p->input_armed || now - p->input_empty_at >= SCO_EMPTY_GRACE_MS)
                        p->input_since = now;
                    p->input_armed = true;
                }
                p->input_slot[p->input_count] = p->produced++;
                memcpy(p->input[p->input_count++], p->draft, WIRE_PCM);
            }
            p->draft_len = 0;
        }
    }
    for (off = 0; off < n;) {
        if (p->take_at == WIRE_PCM + p->pad_bytes || (!p->started && !p->take_at)) frame_for_sco(p);
        size_t k = p->take_at < WIRE_PCM ? WIRE_PCM - p->take_at : WIRE_PCM + p->pad_bytes - p->take_at;
        if (k > n-off) k = n-off;
        if (p->take_at < WIRE_PCM) memcpy(b+off, p->out+p->take_at, k);
        else if (p->pad_bytes == 2) memcpy(b+off, p->out+p->take_at-2, k);
        else memset(b+off,0,k);
        p->take_at += k;
        p->played_bytes += k;
        off += k;
    }
}

unsigned pcm_take(pcm_t *p, unsigned frames, uint32_t *slot, uint8_t out[][WIRE_PCM], uint64_t now)
{
    expire_capture(p,now);
    if (!frames) {
        frames = p->input_count;
        p->input_armed = false;
    }
    if (!frames || frames > p->input_count) return 0;
    *slot = p->input_slot[0];
    if (out) memcpy(out, p->input[0], frames*WIRE_PCM);
    pop_capture(p,frames);
    if (!p->input_count) p->input_empty_at = now;
    return frames;
}

void pcm_put(pcm_t *p, uint32_t slot, const uint8_t frame[WIRE_PCM])
{
    bool late = p->anchored && slot < p->next;
    p->late_history = (uint8_t)((p->late_history << 1) | late);
    if (late) {
        ++p->late;
        // At least three set bits in the last eight arrivals.
        unsigned rest = p->late_history & (p->late_history-1u);
        if (!(rest & (rest-1u))) return;
        reset_playout(p); // Keep the frame that triggered the resync.
    }
    unsigned free_slot = PCM_DEPTH;
    unsigned oldest = 0;
    for (unsigned i=0; i<PCM_DEPTH; ++i) {
        if (p->slots[i].used && p->slots[i].slot == slot) return;
        if (!p->slots[i].used) free_slot = i;
        if (p->slots[i].slot < p->slots[oldest].slot) oldest = i;
    }
    if (free_slot == PCM_DEPTH) {
        ++p->overflow;
        if (slot < p->slots[oldest].slot) {
            // The incoming frame is the oldest, e.g. after a hole.
            p->next = (uint64_t)slot + 1;
            return;
        }
        // Skip through the evicted slot, but retain any holes after it.
        p->next = (uint64_t)p->slots[oldest].slot + 1;
        free_slot = oldest;
        --p->depth;
    }
    if (!p->anchored) {
        p->anchored = true;
        p->next = slot;
        // A burst of two records is not 40 ms of clock reserve. Let two
        // PCM periods elapse before starting the new slot timeline.
        p->prime_until = p->played_bytes + 2*WIRE_PCM;
    }
    p->slots[free_slot].used = true;
    p->slots[free_slot].slot = slot;
    memcpy(p->slots[free_slot].bytes, frame, WIRE_PCM);
    ++p->depth;
}
