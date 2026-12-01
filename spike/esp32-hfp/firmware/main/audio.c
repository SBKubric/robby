/*
 * Audio bridge: SCO (Voice-over-HCI, CVSD decoded to 8 kHz s16 PCM by the controller)
 *   uplink   SCO packets -> 20 ms frames -> queue -> UDP tx task
 *   downlink UDP frames -> small jitter buffer -> SCO packets (one outgoing packet per incoming one,
 *            so the phone's SCO clock paces both directions)
 */
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "esp_log.h"
#include "esp_hf_client_api.h"
#include "app.h"

#define BYTES_PER_MS      (PCM_RATE_HZ * 2 / 1000)  /* 16 */
#define JB_CAP            (BYTES_PER_MS * 400)      /* 400 ms ring */
#define JB_TRIM_EXTRA_MS  120                        /* drop excess above target+this (clock drift) */
#define UP_Q_DEPTH        16
#define TONE_AMPL         3000                       /* about -20 dBFS */

volatile app_counters_t g_cnt;

static portMUX_TYPE s_mux = portMUX_INITIALIZER_UNLOCKED;
static QueueHandle_t s_up_q;
static volatile bool s_active;
static uint32_t s_session;
static int64_t s_start_us;

/* uplink accumulator (only touched from the BTC task) */
static up_frame_t s_up;
static size_t s_acc_len;
static uint32_t s_up_seq, s_up_ts;

/* downlink jitter buffer (ring of s16le PCM bytes) */
static uint8_t s_jb[JB_CAP];
static size_t s_rd, s_wr, s_level;
static bool s_primed;
static volatile int64_t s_last_udp_us;
static uint32_t s_pc_session, s_exp_seq;
static bool s_have_seq;
static uint32_t s_tone_pos;

/* 400 Hz at 8 kHz = exactly 20 samples per period */
static const int16_t s_tone_tbl[20] = {
    0, 927, 1763, 2427, 2853, 3000, 2853, 2427, 1763, 927,
    0, -927, -1763, -2427, -2853, -3000, -2853, -2427, -1763, -927,
};

void audio_init(void)
{
    s_up_q = xQueueCreate(UP_Q_DEPTH, sizeof(up_frame_t));
    configASSERT(s_up_q);
}

void audio_call_start(uint16_t frame_size)
{
    portENTER_CRITICAL(&s_mux);
    s_rd = s_wr = s_level = 0;
    s_primed = false;
    s_have_seq = false;
    portEXIT_CRITICAL(&s_mux);
    s_acc_len = 0;
    s_up_seq = 0;
    s_up_ts = 0;
    s_tone_pos = 0;
    s_last_udp_us = 0;
    s_session = esp_random();
    s_start_us = esp_timer_get_time();
    xQueueReset(s_up_q);
    s_active = true;
    ESP_LOGI(APP_TAG, "audio session %08lx started (SCO preferred frame %u bytes, jbuf %u ms)",
             (unsigned long)s_session, frame_size, g_cfg.jbuf_ms);
}

void audio_call_stop(void)
{
    s_active = false;
}

bool audio_call_active(void) { return s_active; }
uint32_t audio_session(void) { return s_session; }
int64_t audio_call_start_us(void) { return s_start_us; }

uint32_t audio_jb_level_ms(void)
{
    return (uint32_t)(s_level / BYTES_PER_MS);
}

bool audio_up_pop(up_frame_t *out, uint32_t timeout_ms)
{
    return xQueueReceive(s_up_q, out, pdMS_TO_TICKS(timeout_ms)) == pdTRUE;
}

static void fill_tone(uint8_t *dst, size_t len)
{
    int16_t *s = (int16_t *)dst;
    for (size_t i = 0; i < len / 2; i++) {
        /* 0.5 s beep / 0.5 s pause so it is distinguishable from the PC's continuous 440 Hz */
        bool on = (s_tone_pos % PCM_RATE_HZ) < (PCM_RATE_HZ / 2);
        s[i] = on ? s_tone_tbl[s_tone_pos % 20] : 0;
        s_tone_pos++;
    }
}

/* Take len bytes for the phone. Returns number of bytes that came from the network. */
static size_t jb_read(uint8_t *dst, size_t len)
{
    size_t n = 0;
    size_t target = (size_t)g_cfg.jbuf_ms * BYTES_PER_MS;
    portENTER_CRITICAL(&s_mux);
    g_cnt.jb_level_sum_bytes += s_level;
    g_cnt.jb_level_samples++;
    if (s_level > g_cnt.jb_level_max_bytes) {
        g_cnt.jb_level_max_bytes = s_level;
    }
    if (!s_primed && s_level >= target && s_level > 0) {
        s_primed = true;
    }
    if (s_primed) {
        n = len < s_level ? len : s_level;
        size_t first = JB_CAP - s_rd;
        if (first > n) {
            first = n;
        }
        memcpy(dst, s_jb + s_rd, first);
        memcpy(dst + first, s_jb, n - first);
        s_rd = (s_rd + n) % JB_CAP;
        s_level -= n;
        if (n < len) {
            g_cnt.jb_underruns++;
            s_primed = false; /* re-prime to target */
        }
    }
    portEXIT_CRITICAL(&s_mux);

    if (n < len) {
        g_cnt.jb_fill_frames_bytes += len - n;
        int64_t last = s_last_udp_us;
        bool net_silent = last == 0 || (esp_timer_get_time() - last) > 500000;
        if (g_cfg.fill == FILL_TONE && net_silent) {
            fill_tone(dst + n, len - n);
        } else {
            memset(dst + n, 0, len - n);
        }
    }
    return n;
}

void audio_on_sco_rx(const uint8_t *data, uint16_t len, bool bad, uint16_t sync_hdl)
{
    (void)sync_hdl;
    if (!s_active) {
        return;
    }
    g_cnt.sco_rx_pkts++;
    g_cnt.sco_rx_bytes += len;
    if (bad) {
        g_cnt.sco_bad_frames++;
    }
    size_t off = 0;
    while (off < len) {
        size_t n = FRAME_BYTES - s_acc_len;
        if (n > (size_t)(len - off)) {
            n = len - off;
        }
        if (bad) {
            memset(s_up.pcm + s_acc_len, 0, n); /* bad frame -> silence */
        } else {
            memcpy(s_up.pcm + s_acc_len, data + off, n);
        }
        s_acc_len += n;
        off += n;
        if (s_acc_len == FRAME_BYTES) {
            s_up.session = s_session;
            s_up.seq = s_up_seq++;
            s_up.ts = s_up_ts;
            s_up_ts += FRAME_SAMPLES;
            g_cnt.up_frames++;
            if (g_cfg.mode >= MODE_STREAM && net_wifi_connected()) {
                if (xQueueSend(s_up_q, &s_up, 0) != pdTRUE) {
                    g_cnt.up_q_drop++;
                }
            }
            s_acc_len = 0;
        }
    }
}

/* Fill an outgoing SCO buffer (len bytes) from the downlink jitter buffer. */
void audio_fill_sco_tx(uint8_t *dst, uint16_t len)
{
    jb_read(dst, len);
}

void audio_on_udp_frame(uint32_t session, uint32_t seq, const uint8_t *pcm, uint16_t len)
{
    if (!s_active || g_cfg.mode < MODE_STREAM) {
        g_cnt.udp_rx_other++;
        return;
    }
    g_cnt.udp_rx_audio++;
    if (!s_have_seq || session != s_pc_session) {
        s_pc_session = session;
        s_exp_seq = seq;
        s_have_seq = true;
    }
    int32_t d = (int32_t)(seq - s_exp_seq);
    if (d < 0) {
        g_cnt.udp_rx_late++; /* reordered/late: dropped (it was already counted as lost) */
        return;
    }
    if (d > 0) {
        if (d < 3000) {
            g_cnt.udp_rx_lost += (uint32_t)d;
        }
    }
    s_exp_seq = seq + 1;
    s_last_udp_us = esp_timer_get_time();

    size_t target = (size_t)g_cfg.jbuf_ms * BYTES_PER_MS;
    portENTER_CRITICAL(&s_mux);
    if (s_level + len > JB_CAP) {
        size_t drop = s_level + len - JB_CAP;
        s_rd = (s_rd + drop) % JB_CAP;
        s_level -= drop;
        g_cnt.jb_overruns++;
    }
    size_t first = JB_CAP - s_wr;
    if (first > len) {
        first = len;
    }
    memcpy(s_jb + s_wr, pcm, first);
    memcpy(s_jb, pcm + first, len - first);
    s_wr = (s_wr + len) % JB_CAP;
    s_level += len;
    if (s_level > target + JB_TRIM_EXTRA_MS * BYTES_PER_MS) {
        /* sender clock runs faster than the SCO clock: drop oldest to come back to target */
        size_t drop = s_level - target;
        s_rd = (s_rd + drop) % JB_CAP;
        s_level -= drop;
        g_cnt.jb_trims++;
    }
    portEXIT_CRITICAL(&s_mux);
}
