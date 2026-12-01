/* Serial console (UART0, 115200): settings and test commands. */
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_console.h"
#include "esp_system.h"
#include "esp_log.h"
#include "lwip/sockets.h"
#include "lwip/inet.h"
#include "app.h"

static void saved(void)
{
    esp_err_t e = cfg_save();
    if (e != ESP_OK) {
        printf("NVS save failed: %s\n", esp_err_to_name(e));
    }
}

static void rc(const char *what, esp_err_t e)
{
    printf("%s: %s\n", what, e == ESP_OK ? "sent" : esp_err_to_name(e));
}

static int cmd_wifi(int argc, char **argv)
{
    if (argc < 2 || argc > 3) {
        printf("usage: wifi <ssid> [password]   (quote names with spaces: wifi \"My Net\" secret)\n");
        return 1;
    }
    if (strlen(argv[1]) > 32 || (argc == 3 && strlen(argv[2]) > 64)) {
        printf("ssid <= 32, password <= 64 characters\n");
        return 1;
    }
    strlcpy(g_cfg.wifi_ssid, argv[1], sizeof(g_cfg.wifi_ssid));
    strlcpy(g_cfg.wifi_pass, argc == 3 ? argv[2] : "", sizeof(g_cfg.wifi_pass));
    saved();
    printf("Wi-Fi set to '%s' (password %s), connecting...\n", g_cfg.wifi_ssid, g_cfg.wifi_pass[0] ? "set" : "empty");
    if (g_cfg.mode == MODE_WIFI_OFF) {
        printf("note: mode is 'off'; use 'mode idle' or 'mode stream'\n");
    }
    net_reconnect();
    return 0;
}

static int cmd_target(int argc, char **argv)
{
    if (argc < 2 || argc > 3) {
        printf("usage: target <pc-ip> [port]   (default port 40000)\n");
        return 1;
    }
    struct in_addr a;
    if (inet_pton(AF_INET, argv[1], &a) != 1) {
        printf("bad IPv4 address\n");
        return 1;
    }
    int port = argc == 3 ? atoi(argv[2]) : 40000;
    if (port <= 0 || port > 65535) {
        printf("bad port\n");
        return 1;
    }
    strlcpy(g_cfg.target_ip, argv[1], sizeof(g_cfg.target_ip));
    g_cfg.target_port = port;
    saved();
    net_retarget();
    printf("target %s:%d\n", g_cfg.target_ip, g_cfg.target_port);
    return 0;
}

static int cmd_mode(int argc, char **argv)
{
    if (argc != 2) {
        printf("usage: mode off|idle|stream|load   (now: %s)\n", mode_name(g_cfg.mode));
        printf("  off    - Wi-Fi radio stopped (baseline)\n  idle   - Wi-Fi connected, no traffic\n");
        printf("  stream - call audio both ways over UDP\n  load   - stream + dummy UDP flood (see 'load')\n");
        return 1;
    }
    int m = -1;
    for (int i = MODE_WIFI_OFF; i <= MODE_STREAM_LOAD; i++) {
        if (strcmp(argv[1], mode_name(i)) == 0) {
            m = i;
        }
    }
    if (m < 0) {
        printf("unknown mode '%s'\n", argv[1]);
        return 1;
    }
    g_cfg.mode = m;
    saved();
    net_apply_mode();
    printf("mode %s\n", mode_name(g_cfg.mode));
    return 0;
}

static int cmd_load(int argc, char **argv)
{
    if (argc != 2) {
        printf("usage: load <kbit/s>   (now: %lu; used in 'mode load')\n", (unsigned long)g_cfg.load_kbps);
        return 1;
    }
    long v = atol(argv[1]);
    if (v < 0 || v > 20000) {
        printf("0..20000 kbit/s\n");
        return 1;
    }
    g_cfg.load_kbps = v;
    saved();
    printf("load %ld kbit/s\n", v);
    return 0;
}

static int cmd_fill(int argc, char **argv)
{
    if (argc != 2 || (strcmp(argv[1], "silence") && strcmp(argv[1], "tone"))) {
        printf("usage: fill silence|tone   (what the phone gets when no UDP audio arrives; now: %s)\n",
               g_cfg.fill == FILL_TONE ? "tone" : "silence");
        return 1;
    }
    g_cfg.fill = strcmp(argv[1], "tone") == 0 ? FILL_TONE : FILL_SILENCE;
    saved();
    return 0;
}

static int cmd_jbuf(int argc, char **argv)
{
    if (argc != 2) {
        printf("usage: jbuf <ms>   (downlink prefill, 0..200; now: %u)\n", g_cfg.jbuf_ms);
        return 1;
    }
    int v = atoi(argv[1]);
    if (v < 0 || v > 200) {
        printf("0..200\n");
        return 1;
    }
    g_cfg.jbuf_ms = v;
    saved();
    return 0;
}

static int cmd_led(int argc, char **argv)
{
    if (argc != 2) {
        printf("usage: led <gpio>|-1   (now: %d; -1 = off)\n", g_cfg.led_gpio);
        return 1;
    }
    int v = atoi(argv[1]);
    if (v < -1 || v > 33 || (v >= 6 && v <= 11)) {
        printf("-1..33, not 6..11 (flash pins)\n");
        return 1;
    }
    g_cfg.led_gpio = v;
    saved();
    led_apply();
    return 0;
}

static int cmd_autoconn(int argc, char **argv)
{
    if (argc != 2 || (strcmp(argv[1], "on") && strcmp(argv[1], "off"))) {
        printf("usage: autoconn on|off   (module reconnects HFP to the bonded phone every 10 s; now: %s)\n",
               g_cfg.autoconn ? "on" : "off");
        return 1;
    }
    g_cfg.autoconn = strcmp(argv[1], "on") == 0;
    saved();
    return 0;
}

static int cmd_stats(int argc, char **argv)
{
    bt_request_pkt_stat();
    vTaskDelay(pdMS_TO_TICKS(200));
    stats_print(true);
    return 0;
}

static int cmd_status(int argc, char **argv)
{
    printf("wifi ssid='%s' password=%s | target=%s:%u | mode=%s load=%lukbps fill=%s jbuf=%ums led=%d autoconn=%d\n",
           g_cfg.wifi_ssid, g_cfg.wifi_pass[0] ? "***" : "(empty)", g_cfg.target_ip[0] ? g_cfg.target_ip : "-",
           g_cfg.target_port, mode_name(g_cfg.mode), (unsigned long)g_cfg.load_kbps,
           g_cfg.fill == FILL_TONE ? "tone" : "silence", g_cfg.jbuf_ms, g_cfg.led_gpio, g_cfg.autoconn);
    printf("wifi=%s ip=%s | phone=%s slc=%d sco=%d spp=%d %s\n", net_wifi_connected() ? "up" : "down", net_ip_str(),
           bt_peer_str(), bt_slc_connected(), bt_audio_connected(), bt_spp_connected(), bt_call_str());
    return 0;
}

static int cmd_answer(int argc, char **argv) { rc("ATA", bt_answer()); return 0; }
static int cmd_hangup(int argc, char **argv) { rc("AT+CHUP", bt_hangup()); return 0; }

static int cmd_dial(int argc, char **argv)
{
    if (argc != 2) {
        printf("usage: dial <number>\n");
        return 1;
    }
    rc("ATD", bt_dial(argv[1]));
    return 0;
}

static int cmd_audio(int argc, char **argv)
{
    if (argc != 2 || (strcmp(argv[1], "on") && strcmp(argv[1], "off"))) {
        printf("usage: audio on|off   (ask the phone to open/close the SCO link manually)\n");
        return 1;
    }
    rc("audio", bt_audio(strcmp(argv[1], "on") == 0));
    return 0;
}

static int cmd_forget(int argc, char **argv)
{
    rc("forget all bonds", bt_forget_all());
    printf("also remove 'Robby Module (spike)' from the phone's Bluetooth list before pairing again\n");
    return 0;
}

static int cmd_restart(int argc, char **argv)
{
    esp_restart();
    return 0;
}

static int cmd_log(int argc, char **argv)
{
    if (argc != 2) {
        printf("usage: log quiet|normal|verbose\n");
        return 1;
    }
    esp_log_level_t l = strcmp(argv[1], "quiet") == 0 ? ESP_LOG_WARN
                        : strcmp(argv[1], "verbose") == 0 ? ESP_LOG_DEBUG : ESP_LOG_INFO;
    esp_log_level_set("*", l);
    return 0;
}

static void reg(const char *name, const char *help, esp_console_cmd_func_t fn)
{
    const esp_console_cmd_t c = {.command = name, .help = help, .func = fn};
    ESP_ERROR_CHECK(esp_console_cmd_register(&c));
}

void console_start(void)
{
    esp_console_repl_t *repl = NULL;
    esp_console_repl_config_t rcfg = ESP_CONSOLE_REPL_CONFIG_DEFAULT();
    rcfg.prompt = "robby>";
    rcfg.max_cmdline_length = 160;
    esp_console_dev_uart_config_t ucfg = ESP_CONSOLE_DEV_UART_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_console_new_repl_uart(&ucfg, &rcfg, &repl));
    esp_console_register_help_command();

    reg("wifi", "wifi <ssid> [password] — set home Wi-Fi (saved in NVS)", cmd_wifi);
    reg("target", "target <pc-ip> [port] — where to send call audio (default port 40000)", cmd_target);
    reg("mode", "mode off|idle|stream|load — test mode", cmd_mode);
    reg("load", "load <kbit/s> — dummy UDP flood rate for 'mode load' (default 2000)", cmd_load);
    reg("fill", "fill silence|tone — what the phone hears when no UDP audio arrives", cmd_fill);
    reg("jbuf", "jbuf <ms> — downlink jitter buffer prefill (default 40)", cmd_jbuf);
    reg("stats", "print totals since boot and for the current call", cmd_stats);
    reg("status", "print settings and connection state", cmd_status);
    reg("answer", "answer the incoming call on the phone (ATA)", cmd_answer);
    reg("hangup", "reject / end the call (AT+CHUP)", cmd_hangup);
    reg("dial", "dial <number> — start a call from the phone (ATD)", cmd_dial);
    reg("audio", "audio on|off — open/close SCO manually", cmd_audio);
    reg("forget", "remove all Bluetooth bonds", cmd_forget);
    reg("autoconn", "autoconn on|off — reconnect HFP to the bonded phone", cmd_autoconn);
    reg("led", "led <gpio>|-1 — status LED pin (default -1 = none)", cmd_led);
    reg("log", "log quiet|normal|verbose", cmd_log);
    reg("restart", "reboot the module", cmd_restart);

    ESP_ERROR_CHECK(esp_console_start_repl(repl));
}
