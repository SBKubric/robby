#pragma once
#include "wire.h"
#ifdef ESP_PLATFORM
#include "sdkconfig.h"
#endif

typedef struct {
    enum wire_type type;
    uint64_t sid;
    size_t len;
    uint8_t body[70];
} radio_record_t;
typedef struct { uint64_t sid; uint8_t frames; uint32_t generation; } media_t;

void radio_init(void);
void radio_tick(uint64_t now);
uint32_t radio_peer(void);
uint32_t radio_attach(uint32_t handle, const uint8_t *peer);
// Nonblocking BTC-side revocation; handle 0 invalidates any active channel.
void radio_channel_revoke(uint32_t handle);
bool radio_online(uint32_t epoch);
void radio_down(uint32_t epoch);
bool radio_healthy(uint32_t epoch);
bool radio_fw_acquire(uint32_t epoch);
void radio_fw_release(void);
void radio_fw_inhibit(bool inhibit);
void radio_fw_notify_idle(uint32_t epoch);
bool radio_fw_reserve_recovery(void);
void radio_fw_disconnect(void);
bool radio_fw_links_open(void); // HFP or the owner's underlying ACL.
bool radio_record(uint32_t epoch, radio_record_t *out);
bool radio_has_record(uint32_t epoch);
void radio_command(uint32_t epoch, const wire_frame_t *f, uint64_t now);
bool radio_reverse_command(uint32_t epoch, const wire_frame_t *f, uint64_t arrived);
media_t radio_media(uint32_t epoch);
unsigned radio_pcm_out(uint32_t epoch, media_t m, unsigned frames, uint32_t *slot, uint8_t out[][WIRE_PCM]);
void radio_pcm_in(uint32_t epoch, media_t m, uint32_t slot, const uint8_t in[WIRE_PCM]);

#ifdef CONFIG_ROBBY_TRACE
typedef struct { uint32_t silence, resyncs, late, overflow, trims; } radio_playout_t;
bool radio_pcm_counts(uint32_t generation, radio_playout_t *out);
void radio_sco_counts(uint32_t *rx, uint32_t *tx);
#endif
