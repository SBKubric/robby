#pragma once
#include "esp_spp_api.h"
#include "firmware_update.h"

void spp_channel_firmware(fw_update_t *, fw_boot_t *, void (*restart)(void));
bool spp_firmware_alive(void);
bool spp_firmware_acquire(void);

void spp_channel_init(void);
void spp_channel_event(esp_spp_cb_event_t event, const esp_spp_cb_param_t *p);
void spp_channel_step(void);
