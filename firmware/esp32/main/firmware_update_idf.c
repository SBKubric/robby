#include "firmware_update_idf.h"
#include "firmware_update.h"
#include "radio.h"
#include "spp_channel.h"
#include "esp_app_desc.h"
#include "esp_app_format.h"
#include "esp_attr.h"
#include "esp_flash.h"
#include "esp_image_format.h"
#include "esp_ota_ops.h"
#include "esp_partition.h"
#include "esp_system.h"
#include "esp_task_wdt.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "rtc_wdt.h"
#include "trace.h"
#include <string.h>

_Static_assert(sizeof(esp_image_header_t) == 24 && offsetof(esp_image_header_t,chip_id) == 12 &&
    sizeof(esp_image_segment_header_t) == 8 && sizeof(esp_app_desc_t) == 256 &&
    offsetof(esp_app_desc_t,version) == 16 && offsetof(esp_app_desc_t,project_name) == 48,
    "Update descriptor reader must match ESP-IDF image format");
_Static_assert(ESP_IMAGE_HEADER_MAGIC == 0xe9 && ESP_APP_DESC_MAGIC_WORD == 0xabcd5432 &&
    ESP_CHIP_ID_ESP32 == 0, "Update descriptor constants must match ESP32 image format");

static fw_update_t transfer;
static fw_boot_t trial;
static const esp_partition_t *running, *other;
static esp_ota_handle_t ota;
static bool watchdog_armed;

#define RECOVERY_MAGIC UINT32_C(0x52425952)
static RTC_NOINIT_ATTR volatile struct { uint32_t magic, inverted; } recovery_marker;

static bool recovery_attempted(void)
{
    return recovery_marker.magic == RECOVERY_MAGIC && recovery_marker.inverted == ~RECOVERY_MAGIC;
}

static void remember_recovery(void)
{
    recovery_marker.inverted = ~RECOVERY_MAGIC;
    recovery_marker.magic = RECOVERY_MAGIC;
}

static uint64_t clock_us(void) { return (uint64_t)esp_timer_get_time(); }

static bool slot_layout(void)
{
    const esp_partition_t *a=esp_partition_find_first(ESP_PARTITION_TYPE_APP,ESP_PARTITION_SUBTYPE_APP_OTA_0,"ota_0");
    const esp_partition_t *b=esp_partition_find_first(ESP_PARTITION_TYPE_APP,ESP_PARTITION_SUBTYPE_APP_OTA_1,"ota_1");
    const esp_partition_t *meta=esp_partition_find_first(ESP_PARTITION_TYPE_DATA,ESP_PARTITION_SUBTYPE_DATA_OTA,"otadata");
    uint32_t flash_size=0;
    if (!a || !b || !meta || a->address!=0x20000 || b->address!=0x210000 ||
        a->size!=FW_SLOT_SIZE || b->size!=FW_SLOT_SIZE || meta->address!=0x10000 || meta->size!=0x2000 ||
        a->encrypted || b->encrypted || meta->encrypted ||
        esp_flash_get_size(NULL,&flash_size)!=ESP_OK || flash_size!=0x400000) return false;
    running=esp_ota_get_running_partition();
    other=running==a ? b : running==b ? a : NULL;
    return other!=NULL;
}

static enum fw_boot_state boot_state(void)
{
    esp_ota_img_states_t state;
    if (!other || esp_ota_get_state_partition(running,&state)!=ESP_OK) return FW_BOOT_UNUSUAL;
    const esp_partition_t *selected=esp_ota_get_boot_partition();
    if (selected!=running)
        return selected==other && state==ESP_OTA_IMG_VALID ? FW_BOOT_FALLBACK : FW_BOOT_UNUSUAL;
    if (state==ESP_OTA_IMG_VALID) return FW_BOOT_VALID;
    if (state==ESP_OTA_IMG_PENDING_VERIFY) return FW_BOOT_PENDING;
    return FW_BOOT_UNUSUAL;
}

static uint32_t image_size(const esp_partition_t *part)
{
    esp_partition_pos_t pos={.offset=part->address, .size=part->size};
    esp_image_metadata_t meta;
    if (esp_image_verify(ESP_IMAGE_VERIFY,&pos,&meta)!=ESP_OK || !fw_size(meta.image_len,part->size)) return 0;
    return meta.image_len;
}

static bool read_identity(fw_identity_t *out)
{
    if (!other) return false;
    const esp_app_desc_t *app=esp_app_get_description();
    const char *end=memchr(app->version,0,sizeof app->version);
    if (memcmp(app->project_name,"robby_module",13) || !end || !fw_version(app->version,end-app->version)) return false;
    uint32_t size=image_size(running);
    if (!size) return false;
    mbedtls_sha256_context sha;
    mbedtls_sha256_init(&sha);
    bool ok=mbedtls_sha256_starts(&sha,0)==0;
    for (uint32_t off=0;ok && off<size;) {
        uint32_t n=size-off;
        if (n>sizeof transfer.buf) n=sizeof transfer.buf;
        ok=esp_partition_read(running,off,transfer.buf,n)==ESP_OK && mbedtls_sha256_update(&sha,transfer.buf,n)==0;
        off+=n;
        fw_boot_poll(&trial,false,false);
        if (trial.restart_at) break;
        fw_idf_progress();
        vTaskDelay(1);
    }
    ok=ok && !trial.restart_at && mbedtls_sha256_finish(&sha,out->sha)==0;
    mbedtls_sha256_free(&sha);
    if (ok) {
        out->size=size;
        memcpy(out->version,app->version,end-app->version);
    }
    return ok;
}

static uint32_t slot(void) { return slot_layout() && boot_state()==FW_BOOT_VALID ? other->size : 0; }
static bool begin(void) { return esp_ota_begin(other,OTA_WITH_SEQUENTIAL_WRITES,&ota)==ESP_OK; }
static bool write_block(const uint8_t *p, size_t n) { return esp_ota_write(ota,p,n)==ESP_OK; }
static bool read_block(uint32_t off, uint8_t *p, size_t n) { return esp_partition_read(other,off,p,n)==ESP_OK; }
static bool finish(void) { return esp_ota_end(ota)==ESP_OK; }
static void abort_image(void) { (void)esp_ota_abort(ota); }
static uint32_t verify(void) { return image_size(other); }
static enum fw_selected select_slot(void)
{
    if (esp_ota_set_boot_partition(other)==ESP_OK) return FW_SELECTED_TARGET;
    const esp_partition_t *selected=esp_ota_get_boot_partition();
    if (selected==other) return FW_SELECTED_TARGET;
    if (selected==running && boot_state()==FW_BOOT_VALID) return FW_SELECTED_CURRENT;
    return FW_SELECTED_UNKNOWN;
}
static const fw_effects_t flash_ops={clock_us,spp_firmware_alive,spp_firmware_acquire,radio_fw_release,
    slot,begin,write_block,read_block,finish,abort_image,verify,select_slot};

static bool watchdog_config(bool panic)
{
    const esp_task_wdt_config_t cfg={.timeout_ms=5000, .idle_core_mask=0
#ifdef CONFIG_ESP_TASK_WDT_CHECK_IDLE_TASK_CPU0
        | 1u
#endif
#ifdef CONFIG_ESP_TASK_WDT_CHECK_IDLE_TASK_CPU1
        | 2u
#endif
        , .trigger_panic=panic};
    return esp_task_wdt_reconfigure(&cfg)==ESP_OK;
}
static bool watchdog_start(bool panic)
{
    watchdog_armed=esp_task_wdt_add(NULL)==ESP_OK;
    return watchdog_armed && (!panic || watchdog_config(true));
}
static bool watchdog_finish(void) { return watchdog_config(false); }
static bool mark_valid(void) { return esp_ota_mark_app_valid_cancel_rollback()==ESP_OK; }
static void mark_invalid(void)
{
    esp_err_t result=esp_ota_mark_app_invalid_rollback();
    TRACE(ota_boot, 6, result==ESP_OK);
    (void)result;
}
static bool previous_valid(void)
{
    esp_ota_img_states_t state;
    char version[32];
    return other && esp_ota_get_boot_partition()==running && esp_ota_get_state_partition(other,&state)==ESP_OK &&
        state==ESP_OTA_IMG_VALID && image_size(other)!=0 &&
        esp_partition_read(other,0,transfer.buf,FW_MIN_SIZE)==ESP_OK && fw_descriptor(transfer.buf,FW_MIN_SIZE,version);
}
static const fw_boot_effects_t boot_ops={clock_us,spp_firmware_alive,watchdog_start,watchdog_finish,
    mark_valid,mark_invalid,previous_valid,boot_state,rtc_wdt_disable,recovery_attempted,
    radio_fw_reserve_recovery,remember_recovery};

static void restart_before_radio(void)
{
    if (!trial.restart_at) return;
    fw_boot_profiles_stopped(&trial); // No profile has been started yet.
    esp_restart();
}

void fw_idf_start(void)
{
    (void)slot_layout();
    fw_boot_init(&trial,&boot_ops);
    if (trial.state==FW_BOOT_VALID || trial.state==FW_BOOT_PENDING) {
        recovery_marker.magic=0;
        recovery_marker.inverted=0;
    }
    restart_before_radio();
    fw_identity_t current={0};
    (void)read_identity(&current);
    restart_before_radio();
    fw_init(&transfer,&flash_ops,&current);
}

void fw_idf_attach(void) { spp_channel_firmware(&transfer,&trial,esp_restart); }
void fw_idf_progress(void) { if (watchdog_armed) (void)esp_task_wdt_reset(); }
