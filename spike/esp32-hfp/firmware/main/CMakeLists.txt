idf_component_register(SRCS "main.c" "config.c" "audio.c" "bt.c" "net.c" "stats.c" "console.c"
                       INCLUDE_DIRS "."
                       PRIV_REQUIRES bt nvs_flash esp_wifi esp_netif esp_event console esp_timer
                                     esp_driver_gpio esp_psram lwip)
