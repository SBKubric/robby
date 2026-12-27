#pragma once
#include "esp_spp_api.h"

void spp_channel_init(void);
void spp_channel_event(esp_spp_cb_event_t event, const esp_spp_cb_param_t *p);
void spp_channel_step(void);
