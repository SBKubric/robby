/* Periodic measurements (every 5 s), `stats` command, per-call summary, LED, SPP heartbeat tick. */
#include <stdio.h>
#include <string.h>
#include <inttypes.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_timer.h"
#include "esp_heap_caps.h"
#include "esp_system.h"
#include "driver/gpio.h"
#include "app.h"

#define REPORT_EVERY_MS 5000

static app_counters_t s_prev, s_call0;
static int64_t s_prev_us, s_call_begin_us, s_call_end_us;
static volatile bool s_call_end_pending;
static uint8_t s_call_mode;
static int s_rssi_min, s_rssi_sum, s_rssi_n;
static uint32_t s_idle_prev[2];
static int64_t s_idle_prev_us;
static int s_cpu[2] = {-1, -1};
static int s_led_gpio_cfg = -1;

static void snap(app_counters_t *dst)
{
    memcpy(dst, (const void *)&g_cnt, sizeof(*dst));
}

static void cpu_sample(void)
{
#if CONFIG_FREERTOS_GENERATE_RUN_TIME_STATS && !CONFIG_FREERTOS_UNICORE
    int64_t now = esp_timer_get_time();
    uint32_t idle[2] = {(uint32_t)ulTaskGetIdleRunTimeCounterForCore(0), (uint32_t)ulTaskGetIdleRunTimeCounterForCore(1)};
    if (s_idle_prev_us) {
        uint32_t wall = (uint32_t)(now - s_idle_prev_us);
        for (int c = 0; c < 2; c++) {
            uint32_t d = idle[c] - s_idle_prev[c];
            int load = 100 - (int)((uint64_t)d * 100 / (wall ? wall : 1));
            s_cpu[c] = load < 0 ? 0 : (load > 100 ? 100 : load);
        }
    }
    s_idle_prev[0] = idle[0];
    s_idle_prev[1] = idle[1];
    s_idle_prev_us = now;
#endif
}

#define D(f) (cur.f - base->f)

static void print_block(const char *title, const app_counters_t *base, double secs, bool with_pkt)
{
    app_counters_t cur;
    snap(&cur);
    int ok, rssi = net_wifi_rssi(&ok);
    uint32_t sco = D(sco_rx_pkts), bad = D(sco_bad_frames);
    uint32_t lvl_n = D(jb_level_samples);
    uint64_t lvl_sum = cur.jb_level_sum_bytes - base->jb_level_sum_bytes;

    char rssi_s[12];
    if (ok) {
        snprintf(rssi_s, sizeof(rssi_s), "%d", rssi);
    } else {
        strcpy(rssi_s, "n/a");
    }
    printf("%s t=%.1fs span=%.1fs mode=%s wifi=%s rssi=%s ip=%s slc=%d sco=%d spp=%d %s\n", title,
           esp_timer_get_time() / 1e6, secs, mode_name(g_cfg.mode), net_wifi_connected() ? "up" : "down", rssi_s,
           net_ip_str(), bt_slc_connected(), bt_audio_connected(), bt_spp_connected(), bt_call_str());
    printf("  SCO rx=%" PRIu32 " bad=%" PRIu32 " (%.2f%%) tx=%" PRIu32 " tx_fail=%" PRIu32, sco, bad,
           sco ? 100.0 * bad / sco : 0.0, D(sco_tx_pkts), D(sco_tx_fail));
    if (with_pkt) {
        sco_pkt_stat_t p;
        bt_get_pkt_stat(&p);
        if (p.valid) {
            printf(" | ctrl(total since SCO up) rx_total=%" PRIu32 " correct=%" PRIu32 " err=%" PRIu32 " none=%" PRIu32
                   " lost=%" PRIu32 " tx_total=%" PRIu32 " tx_discarded=%" PRIu32,
                   p.rx_total, p.rx_correct, p.rx_err, p.rx_none, p.rx_lost, p.tx_total, p.tx_discarded);
        }
    }
    printf("\n");
    printf("  UDP up: frames=%" PRIu32 " sent=%" PRIu32 " err=%" PRIu32 " (enomem %" PRIu32 ") qdrop=%" PRIu32
           " | down: rx=%" PRIu32 " lost=%" PRIu32 " late=%" PRIu32 " bad=%" PRIu32 " ignored=%" PRIu32 "\n",
           D(up_frames), D(udp_tx_ok), D(udp_tx_err), D(udp_tx_enomem), D(up_q_drop), D(udp_rx_audio),
           D(udp_rx_lost), D(udp_rx_late), D(udp_rx_bad), D(udp_rx_other));
    printf("  JBUF target=%ums avg=%" PRIu32 "ms max=%" PRIu32 "ms now=%" PRIu32 "ms underruns=%" PRIu32
           " overruns=%" PRIu32 " trims=%" PRIu32 " filled=%" PRIu32 "ms\n",
           g_cfg.jbuf_ms, lvl_n ? (uint32_t)(lvl_sum / lvl_n / 16) : 0, cur.jb_level_max_bytes / 16,
           audio_jb_level_ms(), D(jb_underruns), D(jb_overruns), D(jb_trims), D(jb_fill_frames_bytes) / 16);
    printf("  SYS heap=%u internal=%u min_internal=%u psram=%u cpu0=%d%% cpu1=%d%% pings=%" PRIu32
           " load_pkts=%" PRIu32 " (err %" PRIu32 ") spp rx=%" PRIu32 "B tx=%" PRIu32 "B drop=%" PRIu32 "\n",
           (unsigned)esp_get_free_heap_size(), (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL),
           (unsigned)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL),
           (unsigned)heap_caps_get_free_size(MALLOC_CAP_SPIRAM), s_cpu[0], s_cpu[1], D(pings), D(load_pkts),
           D(load_err), D(spp_rx_bytes), D(spp_tx_bytes), D(spp_drop));
}

void stats_print(bool full)
{
    if (full) {
        /* totals since boot */
        static const app_counters_t zero;
        print_block("STATS(total)", &zero, esp_timer_get_time() / 1e6, true);
        if (bt_audio_connected()) {
            print_block("STATS(call)", &s_call0, (esp_timer_get_time() - s_call_begin_us) / 1e6, true);
        }
    } else {
        int64_t now = esp_timer_get_time();
        print_block("STATS", &s_prev, s_prev_us ? (now - s_prev_us) / 1e6 : 0, bt_audio_connected());
        snap(&s_prev);
        s_prev_us = now;
    }
}

void stats_call_begin(void)
{
    snap(&s_call0);
    s_call0.jb_level_max_bytes = 0;
    g_cnt.jb_level_max_bytes = 0;
    s_call_begin_us = esp_timer_get_time();
    s_call_mode = g_cfg.mode;
    s_rssi_min = 0;
    s_rssi_sum = 0;
    s_rssi_n = 0;
    printf("CALLSTAT: SCO started, mode=%s\n", mode_name(g_cfg.mode));
}

void stats_call_end(void)
{
    s_call_end_us = esp_timer_get_time();
    s_call_end_pending = true; /* printed by the stats task (BTC task stack is small) */
}

static void print_call_summary(void)
{
    printf("==================== CALL SUMMARY ====================\n");
    printf("duration=%.1fs mode_at_start=%s mode_now=%s rssi_min=%d rssi_avg=%d (n=%d)\n",
           (s_call_end_us - s_call_begin_us) / 1e6, mode_name(s_call_mode), mode_name(g_cfg.mode), s_rssi_min,
           s_rssi_n ? s_rssi_sum / s_rssi_n : 0, s_rssi_n);
    print_block("CALLSUM", &s_call0, (s_call_end_us - s_call_begin_us) / 1e6, true);
    printf("======================================================\n");
}

static void led_tick(uint32_t ms)
{
    if (g_cfg.led_gpio != s_led_gpio_cfg) {
        if (s_led_gpio_cfg >= 0) {
            gpio_reset_pin(s_led_gpio_cfg);
        }
        s_led_gpio_cfg = g_cfg.led_gpio;
        if (s_led_gpio_cfg >= 0) {
            gpio_reset_pin(s_led_gpio_cfg);
            gpio_set_direction(s_led_gpio_cfg, GPIO_MODE_OUTPUT);
        }
    }
    if (s_led_gpio_cfg < 0) {
        return;
    }
    int on;
    if (bt_audio_connected()) {
        on = 1;                            /* call audio: solid */
    } else if (bt_slc_connected()) {
        on = (ms % 1000) < 500;            /* connected: 1 Hz */
    } else {
        on = (ms % 2000) < 100;            /* not connected: short blink */
    }
    gpio_set_level(s_led_gpio_cfg, on);
}

void led_apply(void) { /* picked up by led_tick */ }

static void stats_task(void *arg)
{
    uint32_t ms = 0;
    snap(&s_prev);
    s_prev_us = esp_timer_get_time();
    cpu_sample();
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(100));
        ms += 100;
        led_tick(ms);
        if (s_call_end_pending) {
            s_call_end_pending = false;
            print_call_summary();
        }
        if (ms % 1000 == 0) {
            bt_spp_tick();
        }
        if (ms % REPORT_EVERY_MS == REPORT_EVERY_MS - 300) {
            bt_request_pkt_stat(); /* answer arrives as an HFP event before we print */
        }
        if (ms % REPORT_EVERY_MS == 0) {
            cpu_sample();
            if (bt_audio_connected()) {
                int ok, rssi = net_wifi_rssi(&ok);
                if (ok) {
                    s_rssi_min = s_rssi_n ? (rssi < s_rssi_min ? rssi : s_rssi_min) : rssi;
                    s_rssi_sum += rssi;
                    s_rssi_n++;
                }
            }
            if (bt_audio_connected()) {
                stats_print(false); /* full block every 5 s during a call */
            } else {
                snap(&s_prev);
                s_prev_us = esp_timer_get_time();
                if (ms % 30000 == 0) {
                    int ok, rssi = net_wifi_rssi(&ok);
                    printf("IDLE t=%.0fs mode=%s wifi=%s rssi=%d slc=%d spp=%d heap=%u min_internal=%u cpu0=%d%% "
                           "cpu1=%d%% pings=%" PRIu32 "\n",
                           esp_timer_get_time() / 1e6, mode_name(g_cfg.mode), net_wifi_connected() ? "up" : "down",
                           ok ? rssi : 0, bt_slc_connected(), bt_spp_connected(), (unsigned)esp_get_free_heap_size(),
                           (unsigned)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL), s_cpu[0], s_cpu[1],
                           g_cnt.pings);
                }
            }
        }
    }
}

void stats_start(void)
{
    xTaskCreatePinnedToCore(stats_task, "stats", 4096, NULL, 3, NULL, 1);
}
