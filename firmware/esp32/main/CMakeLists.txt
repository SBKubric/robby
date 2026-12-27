idf_component_register(SRCS "main.c" "rec.c" "wire.c" "policy.c" "pcm.c" "radio.c"
                       INCLUDE_DIRS "."
                       PRIV_REQUIRES bt esp_timer esp_driver_gpio esp_driver_uart nvs_flash mbedtls)
if(CONFIG_ROBBY_TRACE)
    target_sources(${COMPONENT_LIB} PRIVATE "trace.c")
endif()
if(CONFIG_ROBBY_RFCOMM_LAB)
    target_sources(${COMPONENT_LIB} PRIVATE "rfcomm_lab.c" "acl_btu.c")
    # Private Bluedroid ABI used only by the laboratory image (IDF 5.5.6).
    idf_component_get_property(bt_dir bt COMPONENT_DIR)
    set_source_files_properties(acl_btu.c PROPERTIES INCLUDE_DIRECTORIES
        "${bt_dir}/host/bluedroid/stack/include;${bt_dir}/host/bluedroid/common/include;${bt_dir}/host/bluedroid/common/include/common;${bt_dir}/common/include;${bt_dir}/common/osi/include")
else()
    target_sources(${COMPONENT_LIB} PRIVATE "channel.c" "setup.c" "spp_channel.c" "ulaw.c")
endif()
