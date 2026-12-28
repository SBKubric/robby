#pragma once
#include "wire.h"
#include "mbedtls/sha256.h"

#define FW_MIN_SIZE 288u
#define FW_MAX_SIZE 0x1e0000u
#define FW_SLOT_SIZE 0x1f0000u
#define FW_BLOCK 512u
#define FW_SECTOR 4096u

enum fw_code { FW_CALL_BUSY=1, FW_UPDATE_BUSY, FW_SIZE, FW_IMAGE, FW_ORDER,
    FW_WRITE, FW_SHA, FW_BOOT_SELECT, FW_TIMEOUT=10 };
enum fw_selected { FW_SELECTED_CURRENT, FW_SELECTED_TARGET, FW_SELECTED_UNKNOWN };
enum fw_op { FW_NONE, FW_BEGIN, FW_DATA, FW_HASH_START, FW_HASH_READ, FW_END, FW_VERIFY, FW_DESC, FW_SELECT };
typedef struct { uint32_t size; uint8_t sha[32]; char version[32]; } fw_identity_t;
typedef struct {
    uint64_t (*clock_us)(void);
    bool (*alive)(void);
    bool (*acquire)(void); // Atomic radio-idle check and lease, no flash.
    void (*release)(void);
    uint32_t (*slot)(void); // Revalidate base; size of the *other* slot, or zero.
    bool (*begin)(void);
    bool (*write)(const uint8_t *, size_t);
    bool (*read)(uint32_t, uint8_t *, size_t);
    bool (*end)(void); // Consumes handle on every outcome.
    void (*abort)(void);
    uint32_t (*verify)(void); // Verified image_len; zero on invalid image.
    enum fw_selected (*select)(void);
} fw_effects_t;
typedef struct { enum wire_type type; size_t len; uint8_t body[69]; } fw_line_t;
typedef struct {
    const fw_effects_t *fx;
    fw_identity_t current, candidate;
    fw_line_t out;
    enum fw_op op;
    uint32_t last_id, id, next, read_at;
    size_t block_len;
    bool active, handle, retire, queried, informed, waiting, terminal;
    bool written_rearms, written_closes, close_now, timeout_after_out, out_staged;
    enum fw_selected selected;
    uint64_t total_by, progress_by, op_by, switch_at, close_at, out_by;
    mbedtls_sha256_context sha;
    uint8_t buf[FW_SECTOR]; // RX block or readback sector, never both live.
} fw_update_t;

bool fw_version(const char *, size_t);
bool fw_descriptor(const uint8_t *, size_t, char version[32]);
bool fw_size(uint32_t size, uint32_t slot_size);
void fw_init(fw_update_t *, const fw_effects_t *, const fw_identity_t *);
bool fw_query(fw_update_t *);
bool fw_request(fw_update_t *, const wire_frame_t *, uint64_t arrived_us);
void fw_step(fw_update_t *); // At most one flash operation, in the worker after releasing RX.
void fw_reset(fw_update_t *); // Channel loss; the worker retires the handle.
void fw_submitted(fw_update_t *, uint64_t);
void fw_completed(fw_update_t *, uint64_t);

#define FW_BOOT_DEADLINE_US UINT64_C(300000000)
enum fw_boot_state { FW_BOOT_UNUSUAL, FW_BOOT_VALID, FW_BOOT_PENDING, FW_BOOT_FALLBACK };
typedef struct {
    uint64_t (*clock_us)(void);
    bool (*trusted)(void);
    bool (*watchdog_start)(bool panic);
    bool (*watchdog_finish)(void);
    bool (*mark_valid)(void);
    void (*mark_invalid)(void);
    bool (*previous_valid)(void);
    enum fw_boot_state (*state)(void);
    void (*disable_rtc_watchdog)(void);
    bool (*recovery_attempted)(void);
    bool (*reserve_idle_recovery)(void); // Recheck and reserve under the radio lock.
    void (*remember_recovery)(void);
} fw_boot_effects_t;
typedef struct {
    const fw_boot_effects_t *fx;
    enum fw_boot_state state;
    bool armed, bridge, proved, invalidate_after_disconnect, recovery_attempted;
    uint64_t restart_at;
} fw_boot_t;
void fw_boot_init(fw_boot_t *, const fw_boot_effects_t *);
void fw_boot_poll(fw_boot_t *, bool authenticated_probe, bool identity);
void fw_boot_recover(fw_boot_t *); // Only after the radio has been initialized.
void fw_boot_profiles_stopped(fw_boot_t *); // Both requests issued, or neither profile started.

typedef struct {
    void (*stop_links)(void);
    bool (*profiles_open)(void);
    void (*restart)(void);
} fw_restart_effects_t;
// IDF Bluedroid idles a channel-less BR/EDR ACL for 4 s; leave 2 s for close/HCI events.
#define FW_RESTART_LINK_WAIT_US UINT64_C(6000000)
typedef struct { uint64_t grace_by, restart_by, stopped_by; bool planned, stopped; } fw_restart_t;
void fw_restart_plan(fw_restart_t *, uint64_t start, uint64_t grace, uint64_t limit);
void fw_restart_poll(fw_restart_t *, uint64_t now, bool writer_done, const fw_restart_effects_t *);
