#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define WIRE_LINE 4096
#define WIRE_BODY 2048
#define WIRE_PCM 320
#define WIRE_ULAW 160
#define WIRE_AUDIO_OVERHEAD 40
#define WIRE_AUDIO_MAX 360

enum wire_type { W_HFP=1, W_CALL, W_ACK, W_ERROR, W_ANSWER, W_HANGUP,
                 W_AUDIO_START, W_AUDIO_STOP, W_PING, W_CHECK,
                 W_FW_QUERY, W_FW_INFO, W_FW_BEGIN, W_FW_DATA, W_FW_END, W_FW_STATUS,
                 W_DIAL, W_DIAL_CANCEL, W_DIAL_STATE };
#define WIRE_OUT_SID (UINT64_C(1)<<62)
static inline bool wire_outgoing_sid(uint64_t sid) { return sid > WIRE_OUT_SID && sid <= INT64_MAX; }
static inline bool wire_firmware(enum wire_type t) { return t >= W_FW_QUERY && t <= W_FW_STATUS; }
static inline bool wire_reverse(enum wire_type t) { return t >= W_DIAL && t <= W_DIAL_STATE; }
typedef struct {
    enum wire_type type;
    uint64_t sid;
    size_t len;
    uint8_t body[WIRE_BODY];
} wire_frame_t;
typedef struct {
    bool ready;
    uint8_t keys[4][16];
    uint64_t tcp_tx, tcp_rx, audio_tx, audio_rx;
} wire_t;

void wire_clear(wire_t *w);
size_t wire_hello(const uint8_t c[32], char *out, size_t cap);
size_t wire_finish(wire_t *w, const uint8_t key[32], const uint8_t c[32],
                   const char *challenge, char *out, size_t cap);
size_t wire_write(wire_t *w, enum wire_type type, uint64_t sid,
                  const uint8_t *body, size_t len, char *out, size_t cap);
bool wire_read(wire_t *w, const char *line, wire_frame_t *frame);
bool wire_read_mode(wire_t *w, const char *line, wire_frame_t *frame, bool ota);
typedef struct {
    uint64_t sid;
    uint32_t slot, ack;
    uint8_t frames, ulaw[2 * WIRE_ULAW];
} wire_audio_t;
size_t wire_audio_write(wire_t *w, const wire_audio_t *frame, uint8_t out[WIRE_AUDIO_MAX]);
bool wire_audio_read(wire_t *w, const uint8_t *in, size_t len, wire_audio_t *frame);
uint64_t wire_get(const uint8_t *bytes, size_t n);
void wire_put(uint8_t *bytes, size_t n, uint64_t x);
