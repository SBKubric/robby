/*
 * Robby ESP32 HFP spike — shared declarations.
 * Throwaway code: answers "does the original ESP32 hold HFP SCO while Wi-Fi streams it over UDP?".
 *
 * Parts are derived from the ESP-IDF example examples/bluetooth/bluedroid/classic_bt/hfp_hf
 * (Unlicense OR CC0-1.0) and ESP-IDF headers (Apache-2.0).
 */
#pragma once

#include <stdint.h>
#include <stdbool.h>
#include "esp_err.h"

#define APP_TAG "robby"

/* ---- Audio format of the bridge (see README / issue #35) ---- */
#define PCM_RATE_HZ        8000
#define FRAME_MS           20
#define FRAME_SAMPLES      (PCM_RATE_HZ * FRAME_MS / 1000) /* 160 */
#define FRAME_BYTES        (FRAME_SAMPLES * 2)             /* 320, s16le mono */

/* ---- UDP packet header (16 bytes, big-endian) ----
 *  0  2s  magic "RB"
 *  2  u8  version (1)
 *  3  u8  type   (see PKT_*)
 *  4  u32 session
 *  8  u32 seq
 * 12  u32 timestamp (audio: sample index at 8 kHz since session start; other: sender ms clock)
 */
#define PKT_HDR_LEN   16
#define PKT_VERSION   1
#define PKT_AUDIO     0  /* payload: 320 bytes s16le PCM */
#define PKT_LOAD      1  /* dummy flood payload, receiver discards */
#define PKT_PING      2  /* PC -> ESP32, ESP32 echoes as PKT_PONG with identical payload */
#define PKT_PONG      3
#define PKT_HELLO     4  /* ESP32 -> PC every 2 s in stream modes; payload: short ASCII status */

/* ---- Test modes ---- */
typedef enum {
    MODE_WIFI_OFF = 0,   /* Wi-Fi radio stopped */
    MODE_WIFI_IDLE = 1,  /* Wi-Fi connected, no traffic from the module */
    MODE_STREAM = 2,     /* call audio both ways over UDP */
    MODE_STREAM_LOAD = 3 /* MODE_STREAM + dummy UDP flood to target */
} app_mode_t;

typedef enum { FILL_SILENCE = 0, FILL_TONE = 1 } fill_mode_t;

typedef struct {
    char wifi_ssid[33];
    char wifi_pass[65];
    char target_ip[16];
    uint16_t target_port;
    uint8_t mode;          /* app_mode_t */
    uint32_t load_kbps;
    int8_t led_gpio;       /* -1 = no LED */
    uint8_t fill;          /* fill_mode_t */
    uint16_t jbuf_ms;      /* downlink (UDP -> SCO) prefill target */
    uint8_t autoconn;      /* reconnect HFP to bonded phone */
} app_cfg_t;

extern app_cfg_t g_cfg;

/* config.c */
void cfg_load(void);
esp_err_t cfg_save(void);
const char *mode_name(uint8_t m);

/* ---- Counters (written from several tasks; plain increments are good enough for a spike) ---- */
typedef struct {
    /* SCO (Bluetooth) */
    uint32_t sco_rx_pkts, sco_rx_bytes, sco_bad_frames, sco_tx_pkts, sco_tx_fail, sco_alloc_fail;
    /* uplink: SCO -> UDP */
    uint32_t up_frames, up_q_drop, udp_tx_ok, udp_tx_err, udp_tx_enomem;
    /* downlink: UDP -> SCO */
    uint32_t udp_rx_audio, udp_rx_lost, udp_rx_late, udp_rx_bad, udp_rx_other;
    uint32_t jb_underruns, jb_overruns, jb_trims, jb_fill_frames_bytes;
    uint64_t jb_level_sum_bytes; uint32_t jb_level_samples, jb_level_max_bytes;
    /* misc */
    uint32_t pings, load_pkts, load_err, hello;
    uint32_t spp_rx_bytes, spp_tx_bytes, spp_drop;
} app_counters_t;

extern volatile app_counters_t g_cnt;

typedef struct {
    bool valid;
    uint32_t rx_total, rx_correct, rx_err, rx_none, rx_lost, tx_total, tx_discarded;
} sco_pkt_stat_t;

/* bt.c */
void bt_start(void);
bool bt_slc_connected(void);
bool bt_audio_connected(void);
bool bt_spp_connected(void);
uint16_t bt_sync_handle(void);
const char *bt_peer_str(void);
const char *bt_call_str(void);
esp_err_t bt_answer(void);
esp_err_t bt_hangup(void);
esp_err_t bt_dial(const char *number);
esp_err_t bt_audio(bool on);
esp_err_t bt_forget_all(void);
void bt_request_pkt_stat(void);
void bt_get_pkt_stat(sco_pkt_stat_t *out);
void bt_spp_tick(void); /* called every second by the stats task: SPP heartbeat + HFP auto-reconnect */

/* audio.c — bridge between SCO callback and UDP */
void audio_init(void);
void audio_call_start(uint16_t frame_size);
void audio_call_stop(void);
bool audio_call_active(void);
uint32_t audio_session(void);
int64_t audio_call_start_us(void);
/* called from the HFP audio data callback (BTC task) */
void audio_on_sco_rx(const uint8_t *data, uint16_t len, bool bad, uint16_t sync_hdl);
/* called from UDP rx task */
void audio_on_udp_frame(uint32_t session, uint32_t seq, const uint8_t *pcm, uint16_t len);
/* called from the HFP audio data callback: fill one outgoing SCO packet */
void audio_fill_sco_tx(uint8_t *dst, uint16_t len);
/* uplink frame queue item */
typedef struct {
    uint32_t session, seq, ts;
    uint8_t pcm[FRAME_BYTES];
} up_frame_t;
bool audio_up_pop(up_frame_t *out, uint32_t timeout_ms);
uint32_t audio_jb_level_ms(void);

/* net.c */
void net_start(void);
void net_apply_mode(void);      /* after g_cfg.mode / wifi creds change */
void net_reconnect(void);       /* after wifi creds change */
void net_retarget(void);        /* after target change */
bool net_wifi_connected(void);
int net_wifi_rssi(int *ok);
const char *net_ip_str(void);

/* stats.c */
void stats_start(void);
void stats_print(bool full);
void stats_call_begin(void);
void stats_call_end(void);

/* console.c */
void console_start(void);

/* led.c */
void led_apply(void);
