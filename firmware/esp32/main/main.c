#include "sdkconfig.h"
#include "rtc_wdt.h"
#ifdef CONFIG_ROBBY_RFCOMM_LAB
#include "radio.h"
#include "rfcomm_lab.h"
#include "trace.h"
#include "esp_timer.h"
#include "nvs_flash.h"

void app_main(void)
{
    rtc_wdt_disable(); // Raw UART-installed diagnostic, not an OTA payload.
    trace_start();
    ESP_ERROR_CHECK(nvs_flash_init()); // Preserve the established Bluetooth bond.
    rf_lab_init();
    radio_init();
    for (;;) {
        radio_tick((uint64_t)esp_timer_get_time()/1000);
        rf_lab_step();
    }
}
#else
#include "radio.h"
#include "spp_channel.h"
#include "trace.h"
#include "esp_timer.h"
#include "nvs_flash.h"
#include "freertos/FreeRTOS.h"
#include "firmware_update_idf.h"
#include "freertos/task.h"
#ifdef ROBBY_OTA_CRASH
#include <stdlib.h>
#endif
#ifdef ROBBY_OTA_PAD
// Linked into a real flash-mapped segment and covered by the IDF image checksum/hash.
static const uint8_t fixture_payload[ROBBY_OTA_PAD] = {0x42, [ROBBY_OTA_PAD-1]=0x52};
#endif

void app_main(void)
{
#ifdef ROBBY_OTA_PAD
    __asm__ volatile("" : : "r"(fixture_payload) : "memory");
#endif
    trace_start();
    fw_idf_start();
#ifdef ROBBY_OTA_CRASH
    abort(); // Intended only for a controlled PENDING_VERIFY rollback on the stand.
#endif
    ESP_ERROR_CHECK(nvs_flash_init());
    spp_channel_init();
    radio_init();
    fw_idf_attach();
    for (;;) {
        radio_tick((uint64_t)esp_timer_get_time()/1000);
        spp_channel_step();
        fw_idf_progress();
        ulTaskNotifyTake(pdTRUE, 1);
    }
}
#endif
