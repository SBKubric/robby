#pragma once
#include "rec.h"
#include "setup.h"
#include "wire.h"
#ifdef ESP_PLATFORM
#include "sdkconfig.h"
#endif

#define CHANNEL_OUTSTANDING_CAP 16

enum channel_record { CH_SETUP=1, CH_LINE=2, CH_AUDIO=0x80, CH_ACK=0x81 };
enum channel_state { CH_CLOSED, CH_WAIT_SETUP, CH_HANDSHAKE, CH_READY };
enum channel_close { CH_PEER=1, CH_PROTOCOL, CH_SETUP_TIMEOUT, CH_HANDSHAKE_TIMEOUT,
    CH_WRITE_TIMEOUT, CH_WRITE_ERROR, CH_WINDOW_TIMEOUT, CH_AUDIO_TIMEOUT,
    CH_IDLE_TIMEOUT, CH_LOCAL, CH_RX_OVERFLOW };
typedef struct { enum wire_type type; uint64_t sid; size_t len; uint8_t body[70]; } channel_line_t;
typedef struct { uint64_t sid; uint32_t generation; uint8_t frames; } channel_media_t;

typedef struct {
    void (*nonce)(void *, uint8_t out[32]);
    // Asynchronous and exclusive; bytes remain valid until completion/close.
    bool (*write)(void *, const uint8_t *, size_t);
    bool (*online)(void *);
    void (*command)(void *, const wire_frame_t *, uint64_t);
    bool (*line)(void *, channel_line_t *);
    bool (*has_line)(void *);
    channel_media_t (*media)(void *);
    // Take the oldest `frames` in order (0 drains all; out may then be NULL).
    unsigned (*take)(void *, channel_media_t, unsigned frames, uint32_t *, uint8_t out[][WIRE_PCM]);
    void (*play)(void *, channel_media_t, uint32_t, const uint8_t in[WIRE_PCM]);
    void (*closed)(void *, enum channel_close);
} channel_ops_t;

typedef struct {
    const channel_ops_t *ops;
    void *ctx;
    enum channel_state state;
    rec_reader_t reader;
    wire_t wire;
    wire_frame_t command;
    uint8_t rx[WIRE_LINE+1], tx[512], key[32], nonce[32];
    char handshake[160];
    size_t pending_line, writing;
    bool hello_sent, finish_pending, waiting_write, window_closed, ack_pending, ota, reject_command;
    enum wire_type tx_line;
    uint64_t deadline, last_rx, last_ping, write_since, window_since, ack_since, audio_at;
    uint32_t peer_ack, seen_slot;
    uint8_t outstanding[CHANNEL_OUTSTANDING_CAP], depth, window;
    channel_media_t media;
    wire_audio_t audio;
    uint32_t rx_audio, tx_audio, skip_win, skip_busy, peak_window, peak_write;
#ifdef CONFIG_ROBBY_TRACE
    uint32_t sent_at[CHANNEL_OUTSTANDING_CAP], rtt_min, rtt_max, rtt_n;
    uint16_t timed, rtt_bins[68];
#endif
} channel_t;

void channel_open(channel_t *, const channel_ops_t *, void *, uint64_t now);
void channel_close(channel_t *, enum channel_close);
// Transport arrival time of this chunk, not the time the worker processes it.
void channel_feed(channel_t *, const uint8_t *, size_t, uint64_t arrived);
void channel_step(channel_t *, uint64_t now, bool writable);
void channel_written(channel_t *, bool ok, size_t len, uint64_t now);
// Observes transport timeouts without mutating writer or closing the channel.
bool channel_live_at(const channel_t *, uint64_t now);
#ifdef CONFIG_ROBBY_TRACE
// Call at the actual transport submission, not on completion of the write.
void channel_dispatched(channel_t *, uint64_t now);
void channel_report_rtt(channel_t *);
#endif
