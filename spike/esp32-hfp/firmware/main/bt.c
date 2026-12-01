/*
 * Bluetooth: Classic only (BLE released), HFP Hands-Free client in Voice-over-HCI mode with
 * external codec API (CVSD decoded by the controller; Wide Band Speech / mSBC disabled in sdkconfig,
 * per issue #13 the bridge is narrowband), plus an SPP server on the same ACL link.
 *
 * Based on ESP-IDF example examples/bluetooth/bluedroid/classic_bt/hfp_hf (Unlicense OR CC0-1.0).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <inttypes.h>
#include "freertos/FreeRTOS.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_bt.h"
#include "esp_bt_main.h"
#include "esp_bt_device.h"
#include "esp_gap_bt_api.h"
#include "esp_hf_client_api.h"
#include "esp_spp_api.h"
#include "app.h"

#define TAG "bt"
#define DEVICE_NAME "Robby Module (spike)"
#define SPP_NAME    "Robby spike SPP"
#define RECONNECT_EVERY_S 10

static volatile bool s_slc, s_audio, s_msbc, s_connecting;
static volatile uint16_t s_sync;
static esp_bd_addr_t s_peer;
static bool s_have_peer;
static int s_call, s_callsetup;
static char s_clip[40];
static char s_peer_str[18] = "-";
static sco_pkt_stat_t s_pkt;
static int64_t s_slc_down_us;   /* when SLC went down (0 = never up yet) */
static int64_t s_last_attempt_us;
static int s_attempt_idx;

/* SPP */
static volatile bool s_spp_open, s_spp_busy;
static uint32_t s_spp_handle;
static uint32_t s_spp_ticks;

static const char *bda2str(const uint8_t *p, char *str)
{
    sprintf(str, "%02x:%02x:%02x:%02x:%02x:%02x", p[0], p[1], p[2], p[3], p[4], p[5]);
    return str;
}

static double uptime_s(void) { return esp_timer_get_time() / 1e6; }

bool bt_slc_connected(void) { return s_slc; }
bool bt_audio_connected(void) { return s_audio; }
bool bt_spp_connected(void) { return s_spp_open; }
uint16_t bt_sync_handle(void) { return s_sync; }
const char *bt_peer_str(void) { return s_peer_str; }

const char *bt_call_str(void)
{
    static char buf[96];
    static const char *setup[] = {"none", "incoming", "dialing", "alerting"};
    snprintf(buf, sizeof(buf), "call=%d setup=%s clip=%s", s_call,
             (s_callsetup >= 0 && s_callsetup < 4) ? setup[s_callsetup] : "?", s_clip[0] ? s_clip : "-");
    return buf;
}

static void update_scan_mode(void)
{
    if (s_audio) {
        /* like the example: free air time while SCO is up */
        esp_bt_gap_set_scan_mode(ESP_BT_NON_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
    } else if (s_slc) {
        esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
    } else {
        esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_GENERAL_DISCOVERABLE);
    }
}

/* ---------------- GAP ---------------- */
static void gap_cb(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t *param)
{
    char s[18];
    switch (event) {
    case ESP_BT_GAP_AUTH_CMPL_EVT:
        if (param->auth_cmpl.stat == ESP_BT_STATUS_SUCCESS) {
            ESP_LOGI(TAG, "PAIRING: bonded with '%s' [%s]", param->auth_cmpl.device_name,
                     bda2str(param->auth_cmpl.bda, s));
        } else {
            ESP_LOGE(TAG, "PAIRING: failed, status %d", param->auth_cmpl.stat);
        }
        break;
    case ESP_BT_GAP_CFM_REQ_EVT:
        printf("PAIRING: code %06" PRIu32 " — confirm the same code on the phone (module auto-accepts)\n",
               param->cfm_req.num_val);
        esp_bt_gap_ssp_confirm_reply(param->cfm_req.bda, true);
        break;
    case ESP_BT_GAP_KEY_NOTIF_EVT:
        printf("PAIRING: passkey %06" PRIu32 "\n", param->key_notif.passkey);
        break;
    case ESP_BT_GAP_PIN_REQ_EVT: {
        /* legacy pairing fallback: PIN 0000 */
        esp_bt_pin_code_t pin = {'0', '0', '0', '0'};
        esp_bt_gap_pin_reply(param->pin_req.bda, true, 4, pin);
        ESP_LOGI(TAG, "PAIRING: legacy PIN requested, replied 0000");
        break;
    }
    case ESP_BT_GAP_ACL_CONN_CMPL_STAT_EVT:
        ESP_LOGI(TAG, "ACL connected [%s] status %d handle 0x%x", bda2str(param->acl_conn_cmpl_stat.bda, s),
                 param->acl_conn_cmpl_stat.stat, param->acl_conn_cmpl_stat.handle);
        break;
    case ESP_BT_GAP_ACL_DISCONN_CMPL_STAT_EVT:
        ESP_LOGW(TAG, "ACL disconnected [%s] reason 0x%x", bda2str(param->acl_disconn_cmpl_stat.bda, s),
                 param->acl_disconn_cmpl_stat.reason);
        break;
    case ESP_BT_GAP_MODE_CHG_EVT:
        ESP_LOGI(TAG, "link power mode %d (0=active, 2=sniff)", param->mode_chg.mode);
        break;
    default:
        ESP_LOGD(TAG, "GAP event %d", event);
        break;
    }
}

/* ---------------- HFP audio data (BTC task) ---------------- */
static void hf_audio_data_cb(esp_hf_sync_conn_hdl_t hdl, esp_hf_audio_buff_t *buf, bool is_bad_frame)
{
    if (s_msbc || !audio_call_active() || buf->data_len == 0) {
        if (is_bad_frame) {
            g_cnt.sco_bad_frames++;
        }
        esp_hf_client_audio_buff_free(buf);
        return;
    }
    audio_on_sco_rx(buf->data, buf->data_len, is_bad_frame, hdl);
    /* reuse the received buffer for the outgoing packet: same size, one packet out per packet in */
    audio_fill_sco_tx(buf->data, buf->data_len);
    if (esp_hf_client_audio_data_send(hdl, buf) != ESP_OK) {
        esp_hf_client_audio_buff_free(buf);
        g_cnt.sco_tx_fail++;
    } else {
        g_cnt.sco_tx_pkts++;
    }
}

/* ---------------- HFP control ---------------- */
static void hf_cb(esp_hf_client_cb_event_t event, esp_hf_client_cb_param_t *param)
{
    char s[18];
    switch (event) {
    case ESP_HF_CLIENT_CONNECTION_STATE_EVT: {
        static const char *st[] = {"disconnected", "connecting", "connected(RFCOMM)", "SLC connected", "disconnecting"};
        int state = param->conn_stat.state;
        ESP_LOGI(TAG, "HFP %s [%s] peer_feat 0x%" PRIx32 " chld 0x%" PRIx32, state < 5 ? st[state] : "?",
                 bda2str(param->conn_stat.remote_bda, s), param->conn_stat.peer_feat, param->conn_stat.chld_feat);
        if (state == ESP_HF_CLIENT_CONNECTION_STATE_CONNECTING) {
            s_connecting = true;
        } else if (state == ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED) {
            memcpy(s_peer, param->conn_stat.remote_bda, ESP_BD_ADDR_LEN);
            s_have_peer = true;
            bda2str(s_peer, s_peer_str);
            s_slc = true;
            s_connecting = false;
            if (s_slc_down_us) {
                printf("RECONNECT: HFP SLC back after %.1f s down (uptime %.1f s)\n",
                       (esp_timer_get_time() - s_slc_down_us) / 1e6, uptime_s());
            } else {
                printf("RECONNECT: HFP SLC up at uptime %.1f s\n", uptime_s());
            }
            esp_hf_client_send_nrec(); /* ask the phone to switch off its EC/NR (AT+NREC=0) */
            esp_hf_client_volume_update(ESP_HF_VOLUME_CONTROL_TARGET_SPK, 15);
            esp_hf_client_volume_update(ESP_HF_VOLUME_CONTROL_TARGET_MIC, 15);
            update_scan_mode();
        } else if (state == ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED) {
            if (s_slc) {
                s_slc_down_us = esp_timer_get_time();
                printf("RECONNECT: HFP SLC lost at uptime %.1f s\n", uptime_s());
            }
            s_slc = false;
            s_connecting = false;
            s_call = 0;
            s_callsetup = 0;
            update_scan_mode();
        }
        break;
    }
    case ESP_HF_CLIENT_AUDIO_STATE_EVT: {
        int st = param->audio_stat.state;
        if (st == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED || st == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED_MSBC) {
            s_msbc = (st == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED_MSBC);
            s_sync = param->audio_stat.sync_conn_handle;
            ESP_LOGI(TAG, "SCO up: codec %s, handle 0x%x, preferred frame %u bytes", s_msbc ? "mSBC" : "CVSD",
                     s_sync, param->audio_stat.preferred_frame_size);
            if (s_msbc) {
                ESP_LOGE(TAG, "mSBC negotiated although WBS is disabled in this build: audio is NOT bridged");
            }
            esp_hf_client_register_audio_data_callback(hf_audio_data_cb);
            memset(&s_pkt, 0, sizeof(s_pkt));
            s_audio = true;
            stats_call_begin();
            if (!s_msbc) {
                audio_call_start(param->audio_stat.preferred_frame_size);
            }
            update_scan_mode();
        } else if (st == ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED) {
            ESP_LOGI(TAG, "SCO down");
            if (s_audio) {
                audio_call_stop();
                s_audio = false;
                stats_call_end();
            }
            s_sync = 0;
            s_msbc = false;
            update_scan_mode();
        } else {
            ESP_LOGI(TAG, "SCO state %d", st);
        }
        break;
    }
    case ESP_HF_CLIENT_CIND_CALL_EVT:
        s_call = param->call.status;
        printf("CALL: %s (uptime %.1f s)\n", s_call ? "call in progress" : "no call", uptime_s());
        if (!s_call) {
            s_clip[0] = 0;
        }
        break;
    case ESP_HF_CLIENT_CIND_CALL_SETUP_EVT: {
        static const char *setup[] = {"none", "INCOMING", "outgoing dialing", "outgoing alerting"};
        s_callsetup = param->call_setup.status;
        printf("CALL: setup %s (uptime %.1f s)\n", s_callsetup < 4 ? setup[s_callsetup] : "?", uptime_s());
        break;
    }
    case ESP_HF_CLIENT_CIND_CALL_HELD_EVT:
        ESP_LOGI(TAG, "call held indicator %d", param->call_held.status);
        break;
    case ESP_HF_CLIENT_RING_IND_EVT:
        printf("CALL: RING\n");
        break;
    case ESP_HF_CLIENT_CLIP_EVT:
        snprintf(s_clip, sizeof(s_clip), "%s", param->clip.number ? param->clip.number : "");
        printf("CALL: +CLIP number '%s'\n", s_clip);
        break;
    case ESP_HF_CLIENT_CCWA_EVT:
        printf("CALL: waiting call '%s'\n", param->ccwa.number ? param->ccwa.number : "");
        break;
    case ESP_HF_CLIENT_CLCC_EVT:
        printf("CALL: +CLCC idx %d dir %d status %d number '%s'\n", param->clcc.idx, param->clcc.dir,
               param->clcc.status, param->clcc.number ? param->clcc.number : "");
        break;
    case ESP_HF_CLIENT_BSIR_EVT:
        ESP_LOGI(TAG, "in-band ring tone: %s", param->bsir.state ? "provided" : "not provided");
        break;
    case ESP_HF_CLIENT_VOLUME_CONTROL_EVT:
        ESP_LOGI(TAG, "volume %s %d", param->volume_control.type ? "mic" : "spk", param->volume_control.volume);
        break;
    case ESP_HF_CLIENT_AT_RESPONSE_EVT:
        ESP_LOGI(TAG, "AT response code %d cme %d", param->at_response.code, param->at_response.cme);
        break;
    case ESP_HF_CLIENT_CIND_SERVICE_AVAILABILITY_EVT:
        ESP_LOGI(TAG, "phone network service %d", param->service_availability.status);
        break;
    case ESP_HF_CLIENT_CIND_SIGNAL_STRENGTH_EVT:
        ESP_LOGD(TAG, "phone signal %d", param->signal_strength.value);
        break;
    case ESP_HF_CLIENT_CIND_BATTERY_LEVEL_EVT:
        ESP_LOGD(TAG, "phone battery %d", param->battery_level.value);
        break;
    case ESP_HF_CLIENT_COPS_CURRENT_OPERATOR_EVT:
        ESP_LOGI(TAG, "operator '%s'", param->cops.name ? param->cops.name : "");
        break;
    case ESP_HF_CLIENT_PKT_STAT_NUMS_GET_EVT:
        s_pkt.valid = true;
        s_pkt.rx_total = param->pkt_nums.rx_total;
        s_pkt.rx_correct = param->pkt_nums.rx_correct;
        s_pkt.rx_err = param->pkt_nums.rx_err;
        s_pkt.rx_none = param->pkt_nums.rx_none;
        s_pkt.rx_lost = param->pkt_nums.rx_lost;
        s_pkt.tx_total = param->pkt_nums.tx_total;
        s_pkt.tx_discarded = param->pkt_nums.tx_discarded;
        break;
    case ESP_HF_CLIENT_PROF_STATE_EVT:
        ESP_LOGI(TAG, "HFP client profile state %d", param->prof_stat.state);
        break;
    default:
        ESP_LOGD(TAG, "HFP event %d", event);
        break;
    }
}

esp_err_t bt_answer(void) { return esp_hf_client_answer_call(); }
esp_err_t bt_hangup(void) { return esp_hf_client_reject_call(); }
esp_err_t bt_dial(const char *number) { return esp_hf_client_dial(number); }

esp_err_t bt_audio(bool on)
{
    if (!s_have_peer) {
        return ESP_ERR_INVALID_STATE;
    }
    return on ? esp_hf_client_connect_audio(s_peer) : esp_hf_client_disconnect_audio(s_peer);
}

esp_err_t bt_forget_all(void)
{
    int n = esp_bt_gap_get_bond_device_num();
    if (n <= 0) {
        return ESP_OK;
    }
    esp_bd_addr_t *list = calloc(n, sizeof(esp_bd_addr_t));
    if (!list) {
        return ESP_ERR_NO_MEM;
    }
    esp_bt_gap_get_bond_device_list(&n, list);
    for (int i = 0; i < n; i++) {
        esp_bt_gap_remove_bond_device(list[i]);
    }
    free(list);
    return ESP_OK;
}

void bt_request_pkt_stat(void)
{
    if (s_audio && s_sync) {
        esp_hf_client_pkt_stat_nums_get(s_sync);
    }
}

void bt_get_pkt_stat(sco_pkt_stat_t *out) { *out = s_pkt; }

/* ---------------- SPP (echo + heartbeat, only to prove coexistence on the same ACL) ---------------- */
static void spp_send(const void *data, int len)
{
    if (!s_spp_open || s_spp_busy) {
        g_cnt.spp_drop++;
        return;
    }
    s_spp_busy = true;
    if (esp_spp_write(s_spp_handle, len, (uint8_t *)data) != ESP_OK) {
        s_spp_busy = false;
        g_cnt.spp_drop++;
    }
}

static void spp_cb(esp_spp_cb_event_t event, esp_spp_cb_param_t *param)
{
    switch (event) {
    case ESP_SPP_INIT_EVT:
        if (param->init.status == ESP_SPP_SUCCESS) {
            esp_spp_start_srv(ESP_SPP_SEC_AUTHENTICATE, ESP_SPP_ROLE_SLAVE, 0, SPP_NAME);
        } else {
            ESP_LOGE(TAG, "SPP init failed %d", param->init.status);
        }
        break;
    case ESP_SPP_START_EVT:
        ESP_LOGI(TAG, "SPP server '%s' on RFCOMM channel %d", SPP_NAME, param->start.scn);
        break;
    case ESP_SPP_SRV_OPEN_EVT: {
        char s[18];
        s_spp_handle = param->srv_open.handle;
        s_spp_open = true;
        s_spp_busy = false;
        printf("SPP: opened by [%s] (uptime %.1f s)\n", bda2str(param->srv_open.rem_bda, s), uptime_s());
        static const char hello[] = "robby-spike: SPP echo. Type 'ping' or anything.\r\n";
        spp_send(hello, sizeof(hello) - 1);
        break;
    }
    case ESP_SPP_CLOSE_EVT:
        if (s_spp_open) {
            printf("SPP: closed (uptime %.1f s)\n", uptime_s());
        }
        s_spp_open = false;
        s_spp_busy = false;
        break;
    case ESP_SPP_DATA_IND_EVT: {
        g_cnt.spp_rx_bytes += param->data_ind.len;
        if (param->data_ind.len >= 4 && memcmp(param->data_ind.data, "ping", 4) == 0) {
            char buf[64];
            int n = snprintf(buf, sizeof(buf), "pong %.3f\r\n", uptime_s());
            spp_send(buf, n);
        } else {
            spp_send(param->data_ind.data, param->data_ind.len);
        }
        break;
    }
    case ESP_SPP_WRITE_EVT:
        if (param->write.status == ESP_SPP_SUCCESS) {
            g_cnt.spp_tx_bytes += param->write.len;
        }
        s_spp_busy = param->write.cong;
        break;
    case ESP_SPP_CONG_EVT:
        if (!param->cong.cong) {
            s_spp_busy = false;
        }
        break;
    default:
        break;
    }
}

/* Called every second from the stats task: SPP heartbeat + HFP auto-reconnect. */
void bt_spp_tick(void)
{
    if (s_spp_open) {
        char buf[96];
        int n = snprintf(buf, sizeof(buf), "tick %" PRIu32 " up=%.0fs call=%d sco_bad=%" PRIu32 "\r\n", ++s_spp_ticks,
                         uptime_s(), s_audio ? 1 : 0, g_cnt.sco_bad_frames);
        spp_send(buf, n);
    }

    if (!g_cfg.autoconn || s_slc || s_connecting) {
        return;
    }
    int64_t now = esp_timer_get_time();
    if (now - s_last_attempt_us < RECONNECT_EVERY_S * 1000000LL) {
        return;
    }
    s_last_attempt_us = now;
    int n = esp_bt_gap_get_bond_device_num();
    if (n <= 0) {
        return;
    }
    esp_bd_addr_t *list = calloc(n, sizeof(esp_bd_addr_t));
    if (!list) {
        return;
    }
    esp_bt_gap_get_bond_device_list(&n, list);
    if (n > 0) {
        char s[18];
        int i = s_attempt_idx++ % n;
        ESP_LOGI(TAG, "auto-reconnect: HFP connect to bonded [%s]", bda2str(list[i], s));
        esp_hf_client_connect(list[i]);
    }
    free(list);
}

void bt_start(void)
{
    esp_err_t err;
    char s[18];
    ESP_ERROR_CHECK(esp_bt_controller_mem_release(ESP_BT_MODE_BLE));
    esp_bt_controller_config_t bt_cfg = BT_CONTROLLER_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_bt_controller_init(&bt_cfg));
    ESP_ERROR_CHECK(esp_bt_controller_enable(ESP_BT_MODE_CLASSIC_BT));
    esp_bluedroid_config_t bd_cfg = BT_BLUEDROID_INIT_CONFIG_DEFAULT();
    bd_cfg.ssp_en = true;
    ESP_ERROR_CHECK(esp_bluedroid_init_with_cfg(&bd_cfg));
    ESP_ERROR_CHECK(esp_bluedroid_enable());

    ESP_LOGI(TAG, "own BT address [%s], name '%s'", bda2str(esp_bt_dev_get_address(), s), DEVICE_NAME);
    esp_bt_gap_set_device_name(DEVICE_NAME);
    esp_bt_gap_register_callback(gap_cb);

    esp_bt_io_cap_t iocap = ESP_BT_IO_CAP_IO; /* numeric comparison; module auto-confirms */
    esp_bt_gap_set_security_param(ESP_BT_SP_IOCAP_MODE, &iocap, sizeof(iocap));
    esp_bt_pin_code_t pin = {'0', '0', '0', '0'};
    esp_bt_gap_set_pin(ESP_BT_PIN_TYPE_FIXED, 4, pin);

    esp_hf_client_register_callback(hf_cb);
    if ((err = esp_hf_client_init()) != ESP_OK) {
        ESP_LOGE(TAG, "HFP client init: %s", esp_err_to_name(err));
    }

    esp_spp_register_callback(spp_cb);
    esp_spp_cfg_t spp_cfg = BT_SPP_DEFAULT_CONFIG();
    spp_cfg.mode = ESP_SPP_MODE_CB;
    if ((err = esp_spp_enhanced_init(&spp_cfg)) != ESP_OK) {
        ESP_LOGE(TAG, "SPP init: %s", esp_err_to_name(err));
    }

    update_scan_mode();
    int bonded = esp_bt_gap_get_bond_device_num();
    ESP_LOGI(TAG, "bonded devices: %d%s", bonded, bonded ? " (will try to reconnect HFP)" : " — pair from the phone");
}
