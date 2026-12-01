/*
 * Wi-Fi STA + UDP: uplink audio frames to the target, downlink frames from anyone who sends
 * to UDP port 40000 (the PC receiver answers to the source address), ping echo, dummy flood.
 */
#include <string.h>
#include <stdio.h>
#include <errno.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "esp_event.h"
#include "esp_netif.h"
#include "lwip/sockets.h"
#include "lwip/inet.h"
#include "app.h"

#define TAG "net"
#define LOCAL_PORT 40000
#define NET_CORE 1          /* BT controller + Bluedroid run on core 0 */
#define LOAD_PAYLOAD 1000

static volatile bool s_started, s_connected;
static char s_ip[16] = "-";
static int s_sock = -1, s_flood_sock = -1;
static struct sockaddr_in s_target;
static volatile bool s_target_ok;

bool net_wifi_connected(void) { return s_connected; }
const char *net_ip_str(void) { return s_ip; }

int net_wifi_rssi(int *ok)
{
    wifi_ap_record_t ap;
    if (s_connected && esp_wifi_sta_get_ap_info(&ap) == ESP_OK) {
        *ok = 1;
        return ap.rssi;
    }
    *ok = 0;
    return 0;
}

static void put_hdr(uint8_t *p, uint8_t type, uint32_t session, uint32_t seq, uint32_t ts)
{
    p[0] = 'R';
    p[1] = 'B';
    p[2] = PKT_VERSION;
    p[3] = type;
    uint32_t v[3] = {htonl(session), htonl(seq), htonl(ts)};
    memcpy(p + 4, v, 12);
}

static uint32_t get_u32(const uint8_t *p)
{
    uint32_t v;
    memcpy(&v, p, 4);
    return ntohl(v);
}

static void wifi_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        if (g_cfg.wifi_ssid[0]) {
            esp_wifi_connect();
        } else {
            printf("WIFI: no SSID set — use: wifi <ssid> <password>\n");
        }
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        wifi_event_sta_disconnected_t *d = data;
        if (s_connected) {
            printf("WIFI: disconnected, reason %d (uptime %.1f s)\n", d->reason, esp_timer_get_time() / 1e6);
        }
        s_connected = false;
        strcpy(s_ip, "-");
        if (s_started && g_cfg.mode != MODE_WIFI_OFF && g_cfg.wifi_ssid[0]) {
            vTaskDelay(pdMS_TO_TICKS(1000));
            esp_wifi_connect();
        }
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *e = data;
        snprintf(s_ip, sizeof(s_ip), IPSTR, IP2STR(&e->ip_info.ip));
        s_connected = true;
        int ok, rssi = net_wifi_rssi(&ok);
        printf("WIFI: connected to '%s', ip %s, rssi %d dBm (uptime %.1f s)\n", g_cfg.wifi_ssid, s_ip, rssi,
               esp_timer_get_time() / 1e6);
    }
}

static void apply_sta_config(void)
{
    wifi_config_t wc = {0};
    strlcpy((char *)wc.sta.ssid, g_cfg.wifi_ssid, sizeof(wc.sta.ssid));
    strlcpy((char *)wc.sta.password, g_cfg.wifi_pass, sizeof(wc.sta.password));
    wc.sta.threshold.authmode = g_cfg.wifi_pass[0] ? WIFI_AUTH_WPA_PSK : WIFI_AUTH_OPEN;
    wc.sta.pmf_cfg.capable = true;
    esp_wifi_set_config(WIFI_IF_STA, &wc);
}

void net_apply_mode(void)
{
    if (g_cfg.mode == MODE_WIFI_OFF) {
        if (s_started) {
            s_started = false;
            esp_wifi_stop();
            s_connected = false;
            strcpy(s_ip, "-");
            printf("WIFI: radio stopped (mode off)\n");
        }
    } else if (!s_started) {
        apply_sta_config();
        s_started = true;
        esp_wifi_start(); /* -> STA_START -> connect */
    }
}

void net_reconnect(void)
{
    apply_sta_config();
    if (s_started) {
        esp_wifi_disconnect(); /* DISCONNECTED handler reconnects with the new settings */
        if (!s_connected) {
            esp_wifi_connect();
        }
    }
}

void net_retarget(void)
{
    memset(&s_target, 0, sizeof(s_target));
    s_target.sin_family = AF_INET;
    s_target.sin_port = htons(g_cfg.target_port);
    s_target_ok = g_cfg.target_ip[0] && inet_pton(AF_INET, g_cfg.target_ip, &s_target.sin_addr) == 1;
}

static void udp_tx_task(void *arg)
{
    static up_frame_t f;
    static uint8_t pkt[PKT_HDR_LEN + FRAME_BYTES];
    int64_t last_hello = 0;
    for (;;) {
        if (audio_up_pop(&f, 200)) {
            if (s_connected && s_target_ok && s_sock >= 0) {
                put_hdr(pkt, PKT_AUDIO, f.session, f.seq, f.ts);
                memcpy(pkt + PKT_HDR_LEN, f.pcm, FRAME_BYTES);
                int r = sendto(s_sock, pkt, sizeof(pkt), 0, (struct sockaddr *)&s_target, sizeof(s_target));
                if (r == sizeof(pkt)) {
                    g_cnt.udp_tx_ok++;
                } else {
                    g_cnt.udp_tx_err++;
                    if (errno == ENOMEM) {
                        g_cnt.udp_tx_enomem++;
                    }
                }
            }
        }
        int64_t now = esp_timer_get_time();
        if (g_cfg.mode >= MODE_STREAM && s_connected && s_target_ok && s_sock >= 0 && now - last_hello > 2000000) {
            last_hello = now;
            uint8_t h[PKT_HDR_LEN + 48];
            put_hdr(h, PKT_HELLO, audio_session(), g_cnt.hello++, (uint32_t)(now / 1000));
            int n = snprintf((char *)h + PKT_HDR_LEN, 48, "robby-spike mode=%s call=%d", mode_name(g_cfg.mode),
                             audio_call_active() ? 1 : 0);
            sendto(s_sock, h, PKT_HDR_LEN + n, 0, (struct sockaddr *)&s_target, sizeof(s_target));
        }
    }
}

static void udp_rx_task(void *arg)
{
    static uint8_t buf[1600];
    for (;;) {
        struct sockaddr_in src;
        socklen_t sl = sizeof(src);
        int n = recvfrom(s_sock, buf, sizeof(buf), 0, (struct sockaddr *)&src, &sl);
        if (n < 0) {
            continue; /* timeout */
        }
        if (n < PKT_HDR_LEN || buf[0] != 'R' || buf[1] != 'B' || buf[2] != PKT_VERSION) {
            g_cnt.udp_rx_bad++;
            continue;
        }
        switch (buf[3]) {
        case PKT_AUDIO:
            if (n - PKT_HDR_LEN == FRAME_BYTES) {
                audio_on_udp_frame(get_u32(buf + 4), get_u32(buf + 8), buf + PKT_HDR_LEN, FRAME_BYTES);
            } else {
                g_cnt.udp_rx_bad++;
            }
            break;
        case PKT_PING:
            g_cnt.pings++;
            buf[3] = PKT_PONG;
            sendto(s_sock, buf, n, 0, (struct sockaddr *)&src, sl);
            break;
        default:
            g_cnt.udp_rx_other++;
            break;
        }
    }
}

static void flood_task(void *arg)
{
    static uint8_t pkt[PKT_HDR_LEN + LOAD_PAYLOAD];
    memset(pkt, 0x55, sizeof(pkt));
    int64_t budget = 0;
    uint32_t seq = 0;
    for (;;) {
        if (g_cfg.mode != MODE_STREAM_LOAD || !s_connected || !s_target_ok || g_cfg.load_kbps == 0) {
            budget = 0;
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        /* budget per 10 ms in bytes */
        budget += (int64_t)g_cfg.load_kbps * 1000 / 8 / 100;
        if (budget > 4 * (int64_t)sizeof(pkt) + (int64_t)g_cfg.load_kbps * 1000 / 8 / 100) {
            budget = (int64_t)g_cfg.load_kbps * 1000 / 8 / 100; /* do not burst after stalls */
        }
        while (budget >= (int64_t)sizeof(pkt)) {
            put_hdr(pkt, PKT_LOAD, 0, seq++, 0);
            if (sendto(s_flood_sock, pkt, sizeof(pkt), 0, (struct sockaddr *)&s_target, sizeof(s_target)) ==
                sizeof(pkt)) {
                g_cnt.load_pkts++;
            } else {
                g_cnt.load_err++;
            }
            budget -= sizeof(pkt);
        }
        vTaskDelay(pdMS_TO_TICKS(10));
    }
}

void net_start(void)
{
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_create_default_wifi_sta();
    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&cfg));
    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM)); /* our own NVS keys hold the spike settings */
    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, wifi_event, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, wifi_event, NULL));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    net_retarget();

    s_sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    struct sockaddr_in local = {.sin_family = AF_INET, .sin_port = htons(LOCAL_PORT), .sin_addr.s_addr = htonl(INADDR_ANY)};
    if (bind(s_sock, (struct sockaddr *)&local, sizeof(local)) != 0) {
        ESP_LOGE(TAG, "bind UDP %d failed: errno %d", LOCAL_PORT, errno);
    }
    struct timeval tv = {.tv_sec = 1, .tv_usec = 0};
    setsockopt(s_sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    s_flood_sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);

    xTaskCreatePinnedToCore(udp_tx_task, "udp_tx", 4096, NULL, 12, NULL, NET_CORE);
    xTaskCreatePinnedToCore(udp_rx_task, "udp_rx", 4096, NULL, 12, NULL, NET_CORE);
    xTaskCreatePinnedToCore(flood_task, "udp_load", 3072, NULL, 4, NULL, NET_CORE);

    net_apply_mode();
}
