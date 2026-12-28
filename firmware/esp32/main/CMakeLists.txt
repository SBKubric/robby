idf_component_register(SRCS "main.c" "rec.c" "wire.c" "policy.c" "pcm.c" "radio.c"
                       INCLUDE_DIRS "."
                       PRIV_REQUIRES bt esp_timer esp_driver_gpio esp_driver_uart nvs_flash mbedtls
                                     app_update bootloader_support esp_partition spi_flash)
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
    target_sources(${COMPONENT_LIB} PRIVATE "channel.c" "setup.c" "spp_channel.c" "ulaw.c"
        "firmware_update.c" "firmware_update_idf.c" "reverse_call.c")
    if(ROBBY_OTA_FIXTURE)
        if(ROBBY_OTA_FIXTURE STREQUAL "NO_HFP" OR ROBBY_OTA_FIXTURE STREQUAL "NO_WIRE" OR ROBBY_OTA_FIXTURE STREQUAL "CRASH")
            target_compile_definitions(${COMPONENT_LIB} PRIVATE "ROBBY_OTA_${ROBBY_OTA_FIXTURE}")
        elseif(ROBBY_OTA_FIXTURE STREQUAL "NEAR_CAP")
            if(NOT ROBBY_OTA_FIXTURE_PAD MATCHES "^[1-9][0-9]+$")
                message(FATAL_ERROR "NEAR_CAP requires ROBBY_OTA_FIXTURE_PAD in bytes")
            endif()
            target_compile_definitions(${COMPONENT_LIB} PRIVATE "ROBBY_OTA_PAD=${ROBBY_OTA_FIXTURE_PAD}")
        else()
            message(FATAL_ERROR "Unknown ROBBY_OTA_FIXTURE (NO_HFP, NO_WIRE, CRASH, NEAR_CAP)")
        endif()
    endif()
endif()
