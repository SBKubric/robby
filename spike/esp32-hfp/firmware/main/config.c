/* Runtime settings kept in NVS (spike only: real module keeps Wi-Fi in RAM, see issue #9/#35). */
#include <string.h>
#include "nvs.h"
#include "esp_log.h"
#include "app.h"

#define NS "spike"

app_cfg_t g_cfg;

static void defaults(void)
{
    memset(&g_cfg, 0, sizeof(g_cfg));
    g_cfg.target_port = 40000;
    g_cfg.mode = MODE_STREAM;
    g_cfg.load_kbps = 2000;
    g_cfg.led_gpio = -1;
    g_cfg.fill = FILL_TONE;
    g_cfg.jbuf_ms = 40;
    g_cfg.autoconn = 1;
}

const char *mode_name(uint8_t m)
{
    switch (m) {
    case MODE_WIFI_OFF: return "off";
    case MODE_WIFI_IDLE: return "idle";
    case MODE_STREAM: return "stream";
    case MODE_STREAM_LOAD: return "load";
    default: return "?";
    }
}

void cfg_load(void)
{
    defaults();
    nvs_handle_t h;
    if (nvs_open(NS, NVS_READONLY, &h) != ESP_OK) {
        ESP_LOGI(APP_TAG, "no saved settings, using defaults");
        return;
    }
    size_t len = sizeof(g_cfg.wifi_ssid);
    nvs_get_str(h, "ssid", g_cfg.wifi_ssid, &len);
    len = sizeof(g_cfg.wifi_pass);
    nvs_get_str(h, "pass", g_cfg.wifi_pass, &len);
    len = sizeof(g_cfg.target_ip);
    nvs_get_str(h, "tip", g_cfg.target_ip, &len);
    nvs_get_u16(h, "tport", &g_cfg.target_port);
    nvs_get_u8(h, "mode", &g_cfg.mode);
    nvs_get_u32(h, "load", &g_cfg.load_kbps);
    nvs_get_i8(h, "led", &g_cfg.led_gpio);
    nvs_get_u8(h, "fill", &g_cfg.fill);
    nvs_get_u16(h, "jbuf", &g_cfg.jbuf_ms);
    nvs_get_u8(h, "autoconn", &g_cfg.autoconn);
    nvs_close(h);
    if (g_cfg.mode > MODE_STREAM_LOAD) {
        g_cfg.mode = MODE_STREAM;
    }
}

esp_err_t cfg_save(void)
{
    nvs_handle_t h;
    esp_err_t err = nvs_open(NS, NVS_READWRITE, &h);
    if (err != ESP_OK) {
        return err;
    }
    nvs_set_str(h, "ssid", g_cfg.wifi_ssid);
    nvs_set_str(h, "pass", g_cfg.wifi_pass);
    nvs_set_str(h, "tip", g_cfg.target_ip);
    nvs_set_u16(h, "tport", g_cfg.target_port);
    nvs_set_u8(h, "mode", g_cfg.mode);
    nvs_set_u32(h, "load", g_cfg.load_kbps);
    nvs_set_i8(h, "led", g_cfg.led_gpio);
    nvs_set_u8(h, "fill", g_cfg.fill);
    nvs_set_u16(h, "jbuf", g_cfg.jbuf_ms);
    nvs_set_u8(h, "autoconn", g_cfg.autoconn);
    err = nvs_commit(h);
    nvs_close(h);
    return err;
}
