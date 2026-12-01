/*
 * Robby ESP32 HFP spike — entry point.
 * THROWAWAY: measures HFP (SCO) quality while Wi-Fi streams the call audio over UDP.
 */
#include <stdio.h>
#include "nvs_flash.h"
#include "esp_log.h"
#include "esp_chip_info.h"
#include "esp_psram.h"
#include "esp_heap_caps.h"
#include "app.h"

void app_main(void)
{
    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES || ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ret = nvs_flash_init();
    }
    ESP_ERROR_CHECK(ret);

    esp_chip_info_t chip;
    esp_chip_info(&chip);
    printf("\n=== Robby ESP32 HFP spike (build %s %s) ===\n", __DATE__, __TIME__);
    printf("chip rev v%d.%d, %d cores, PSRAM %s (%u bytes free)\n", chip.revision / 100, chip.revision % 100,
           chip.cores, esp_psram_is_initialized() ? "found" : "not found",
           (unsigned)heap_caps_get_free_size(MALLOC_CAP_SPIRAM));

    cfg_load();
    audio_init();
    bt_start();   /* BT controller + Bluedroid on core 0 */
    net_start();  /* Wi-Fi task + UDP tasks on core 1 */
    stats_start();

    printf("Type 'help'. First run: wifi <ssid> <pass>; target <pc-ip> 40000; pair 'Robby Module (spike)' from the phone.\n");
    console_start();
}
