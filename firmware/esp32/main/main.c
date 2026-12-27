#include "sdkconfig.h"
#ifdef CONFIG_ROBBY_RFCOMM_LAB
#include "radio.h"
#include "rfcomm_lab.h"
#include "trace.h"
#include "esp_timer.h"
#include "nvs_flash.h"

void app_main(void)
{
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
#include "freertos/task.h"

void app_main(void)
{
    trace_start();
    ESP_ERROR_CHECK(nvs_flash_init());
    spp_channel_init();
    radio_init();
    for (;;) {
        radio_tick((uint64_t)esp_timer_get_time()/1000);
        spp_channel_step();
        ulTaskNotifyTake(pdTRUE, 1);
    }
}
#endif
