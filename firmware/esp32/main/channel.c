#include "channel.h"
#include "setup.h"
#include "trace.h"
#include "ulaw.h"
#include <string.h>
#include "mbedtls/platform_util.h"

static bool record_shape(uint8_t type, uint16_t n)
{
    switch (type) {
    case CH_SETUP: return n == SETUP_SIZE;
    case CH_LINE: return n && n <= WIRE_LINE;
    case CH_AUDIO: return n == 200 || n == 360;
    case CH_ACK: return n == 4;
    default: return false;
    }
}

void channel_open(channel_t *c, const channel_ops_t *ops, void *ctx, uint64_t now)
{
    memset(c, 0, sizeof *c);
    c->ops = ops;
    c->ctx = ctx;
    c->state = CH_WAIT_SETUP;
    c->window = SETUP_WINDOW_DEFAULT;
    c->reader = (rec_reader_t){.check=record_shape, .body=c->rx, .capacity=WIRE_LINE};
    c->deadline = now + 8000;
    TRACE_EVENT(channel_open);
}

void channel_close(channel_t *c, enum channel_close reason)
{
    if (!c->state) return;
    const channel_ops_t *ops = c->ops;
    void *ctx = c->ctx;
    TRACE(channel_close, reason);
    mbedtls_platform_zeroize(c, sizeof *c);
    ops->closed(ctx, reason);
}

static bool submit(channel_t *c, uint8_t type, const uint8_t *body, size_t n, uint64_t now)
{
    size_t total = n ? rec_put(c->tx, sizeof c->tx, type, body, n) : 0;
    if (!total || !c->ops->write(c->ctx, c->tx, total)) {
        channel_close(c, CH_WRITE_ERROR);
        return false;
    }
    c->writing = total;
    c->write_since = now;
    c->waiting_write = false;
    return true;
}

static bool expired(channel_t *c, uint64_t now);

void channel_written(channel_t *c, bool ok, size_t len, uint64_t now)
{
    if (expired(c, now)) return;
    if (!ok || !c->writing || c->writing != len) { channel_close(c, CH_WRITE_ERROR); return; }
    uint64_t elapsed = now >= c->write_since ? now-c->write_since : 0;
    if (elapsed > c->peak_write) c->peak_write = elapsed;
    c->writing = 0;
}

#ifdef CONFIG_ROBBY_TRACE
// 5-ms bins for 0..319 ms, then 320/640/1280/2560+ ms ranges.
static void record_rtt(channel_t *c, unsigned index, uint64_t now)
{
    uint16_t bit = 1u << index;
    if (!(c->timed & bit)) return;
    c->timed &= ~bit;
    uint32_t ms = (uint32_t)now - c->sent_at[index]; // Handles the 32-bit uptime wrap.
    if (!c->rtt_n || ms < c->rtt_min) c->rtt_min = ms;
    if (ms > c->rtt_max) c->rtt_max = ms;
    ++c->rtt_bins[ms < 320 ? ms/5 : ms < 640 ? 64 : ms < 1280 ? 65 : ms < 2560 ? 66 : 67];
    ++c->rtt_n;
}

void channel_dispatched(channel_t *c, uint64_t now)
{
    if (!c->writing || c->tx[1] != CH_AUDIO) return;
    unsigned index = (c->wire.audio_tx-1) % CHANNEL_OUTSTANDING_CAP;
    c->sent_at[index] = (uint32_t)now;
    c->timed |= 1u << index;
}

void channel_report_rtt(channel_t *c)
{
    uint32_t p50 = 0;
    if (c->rtt_n) {
        uint32_t rank = (c->rtt_n+1)/2;
        unsigned i = 0;
        while (rank > c->rtt_bins[i]) rank -= c->rtt_bins[i++];
        p50 = i < 64 ? i*5+2 : 320u << (i-64);
        if (p50 < c->rtt_min) p50 = c->rtt_min;
        if (p50 > c->rtt_max) p50 = c->rtt_max;
    }
    TRACE(audio_rtt, c->rtt_min, p50, c->rtt_max, c->rtt_n);
    c->rtt_min = c->rtt_max = c->rtt_n = 0;
    memset(c->rtt_bins, 0, sizeof c->rtt_bins);
}
#endif

static bool acknowledge(channel_t *c, uint32_t ack, uint64_t now)
{
    (void)now;
    if (ack < c->peer_ack || ack > c->wire.audio_tx) return false;
    while (c->peer_ack < ack) {
        unsigned index = c->peer_ack % CHANNEL_OUTSTANDING_CAP;
        c->depth -= c->outstanding[index];
#ifdef CONFIG_ROBBY_TRACE
        record_rtt(c, index, now);
#endif
        ++c->peer_ack;
    }
    if (c->depth + c->media.frames <= c->window) c->window_closed = false;
    return true;
}

static void refresh_media(channel_t *c)
{
    channel_media_t m = c->ops->media(c->ctx);
    if (c->media.generation != m.generation || c->media.sid != m.sid) {
        c->media = m;
        c->seen_slot = 0;
        c->audio_at = 0;
        c->window_closed = false;
#ifdef CONFIG_ROBBY_TRACE
        c->timed = 0;
        c->rtt_min = c->rtt_max = c->rtt_n = 0;
        memset(c->rtt_bins, 0, sizeof c->rtt_bins);
#endif
    }
}

static bool receive(channel_t *c, rec_view_t r, uint64_t now)
{
    if (c->state == CH_WAIT_SETUP) {
        if (r.type != CH_SETUP || !(c->window = setup_read(r.body, r.len, c->key))) return false;
        c->ota = (r.body[5] & 0x80) != 0;
        TRACE(channel_setup, c->window);
        c->ops->nonce(c->ctx, c->nonce);
        c->pending_line = wire_hello(c->nonce, c->handshake, sizeof c->handshake);
        c->state = CH_HANDSHAKE;
        c->deadline = now + 5000;
        return c->pending_line != 0;
    }
    if (r.type == CH_LINE) {
        if (r.body[r.len-1] != '\n' || memchr(r.body, '\n', r.len-1) || memchr(r.body, 0, r.len)) return false;
        c->rx[r.len] = 0;
        if (c->state == CH_HANDSHAKE) {
            if (!c->hello_sent || c->finish_pending) return false;
#ifdef ROBBY_OTA_NO_WIRE
            return false; // Stand fixture: HFP and HELLO work, FINISH never sent.
#endif
            c->pending_line = wire_finish(&c->wire, c->key, c->nonce, (const char *)r.body,
                                         c->handshake, sizeof c->handshake);
            mbedtls_platform_zeroize(c->key, sizeof c->key);
            mbedtls_platform_zeroize(c->nonce, sizeof c->nonce);
            c->finish_pending = true;
            return c->pending_line != 0;
        }
        if (!wire_read_mode(&c->wire, (const char *)r.body, &c->command, c->ota)) return false;
        c->last_rx = now; // A validated LINE can itself renew the live transport for its consumer.
        c->ops->command(c->ctx, &c->command, now);
        mbedtls_platform_zeroize(&c->command, sizeof c->command);
        if (c->reject_command) return false;
        refresh_media(c);
        return true;
    }
    if (c->state != CH_READY) return false;
    if (r.type == CH_ACK) return acknowledge(c, rec_u32(r.body), now);
    if (r.type != CH_AUDIO) return false;
    wire_audio_t audio;
    if (!wire_audio_read(&c->wire, r.body, r.len, &audio) || !acknowledge(c, audio.ack, now)) return false;
    if (!c->ack_pending) { c->ack_since = now; c->ack_pending = true; }
    ++c->rx_audio;
    if (c->media.sid == audio.sid) {
        if (audio.frames != c->media.frames) return false;
        uint8_t pcm[WIRE_PCM];
        for (unsigned i = 0; i < audio.frames; ++i) {
            ulaw_decode_frame(audio.ulaw + i*WIRE_ULAW, pcm);
            c->ops->play(c->ctx, c->media, audio.slot+i, pcm);
        }
    }
    return true;
}

static enum channel_close expiry(const channel_t *c, uint64_t now)
{
    if ((c->writing || c->waiting_write) && now >= c->write_since+2000) return CH_WRITE_TIMEOUT;
    if (c->state == CH_WAIT_SETUP && now >= c->deadline) return CH_SETUP_TIMEOUT;
    if (c->state == CH_HANDSHAKE && now >= c->deadline) return CH_HANDSHAKE_TIMEOUT;
    if (c->state == CH_READY && c->window_closed && now >= c->window_since+2000) return CH_WINDOW_TIMEOUT;
    if (c->state == CH_READY && now >= c->last_rx+(c->media.sid ? 3000u : 15000u))
        return c->media.sid ? CH_AUDIO_TIMEOUT : CH_IDLE_TIMEOUT;
    return 0;
}

bool channel_live_at(const channel_t *c, uint64_t now) { return c->state != CH_CLOSED && !expiry(c,now); }

static bool expired(channel_t *c, uint64_t now)
{
    if (c->state == CH_CLOSED) return true;
    enum channel_close reason = expiry(c,now);
    if (reason) channel_close(c,reason);
    return reason != 0;
}

void channel_feed(channel_t *c, const uint8_t *data, size_t n, uint64_t now)
{
    if (expired(c, now)) return;
    if (c->state == CH_READY) refresh_media(c);
    while (n) {
        rec_view_t r;
        rec_result_t result = rec_feed(&c->reader, &data, &n, &r);
        if (result == REC_MORE) return;
        if (result == REC_ERROR || !receive(c, r, now)) { channel_close(c, CH_PROTOCOL); return; }
        mbedtls_platform_zeroize(c->rx, r.len);
        c->last_rx = now;
    }
}

static void wait_write(channel_t *c, uint64_t now)
{
    if (!c->writing && !c->waiting_write) { c->waiting_write = true; c->write_since = now; }
}

static bool send_control(channel_t *c, uint64_t now, bool can_write)
{
    if (c->ack_pending && now >= c->ack_since+100) {
        if (!can_write) wait_write(c, now);
        else {
            uint8_t ack[4]; rec_put_u32(ack, c->wire.audio_rx);
            c->ack_pending = false;
            submit(c, CH_ACK, ack, sizeof ack, now);
        }
        return true;
    }
    // Pull at most one control record. If busy, leave it in the radio queue;
    // its bound includes all records not handed to the writer.
    if (can_write) {
        channel_line_t msg;
        if (c->ops->line(c->ctx, &msg)) {
            if ((wire_firmware(msg.type) || wire_reverse(msg.type)) && !c->ota) {
                channel_close(c, CH_PROTOCOL); return true;
            }
            char *line = (char *)c->tx+REC_HEADER;
            size_t n = wire_write(&c->wire, msg.type, msg.sid, msg.body, msg.len, line, sizeof c->tx-REC_HEADER);
            if (submit(c, CH_LINE, (uint8_t *)line, n, now)) c->tx_line = msg.type;
            return true;
        }
    } else if (c->ops->has_line(c->ctx)) {
        wait_write(c, now);
        return true;
    }
    if (!c->media.sid && now-c->last_ping >= 5000) {
        if (!can_write) wait_write(c, now);
        else {
            char *line = (char *)c->tx+REC_HEADER;
            size_t n = wire_write(&c->wire, W_PING, 0, NULL, 0, line, sizeof c->tx-REC_HEADER);
            c->last_ping = now;
            submit(c, CH_LINE, (uint8_t *)line, n, now);
        }
        return true;
    }
    return false;
}

static void send_audio(channel_t *c, uint64_t now, bool can_write)
{
    unsigned frames = c->media.frames;
    bool full = c->depth + frames > c->window;
    if (full && !c->window_closed) { c->window_since = now; c->window_closed = true; }
    if (!can_write) return; // Capture retains up to two ready, unencrypted frames.
    uint32_t slot;
    uint8_t pcm[2][WIRE_PCM];
    if (full) {
        unsigned n = c->ops->take(c->ctx,c->media,0,&slot,NULL);
        if (n) {
            c->skip_busy += slot-c->seen_slot;
            c->seen_slot = slot+n;
            c->skip_win += n;
        }
        return;
    }
    if (now < c->audio_at || c->ops->take(c->ctx,c->media,frames,&slot,pcm) != frames) return;
    c->skip_busy += slot-c->seen_slot;
    c->seen_slot = slot+frames;
    for (unsigned i = 0; i < frames; ++i) ulaw_encode_frame(pcm[i],c->audio.ulaw+i*WIRE_ULAW);
    c->audio.slot = slot;
    c->audio.sid = c->media.sid;
    c->audio.frames = frames;
    c->audio.ack = c->wire.audio_rx;
    uint32_t seq = c->wire.audio_tx;
    uint8_t *body = c->tx+REC_HEADER;
    size_t n = wire_audio_write(&c->wire, &c->audio, body);
    if (!submit(c, CH_AUDIO, body, n, now)) return;
    c->outstanding[seq%CHANNEL_OUTSTANDING_CAP] = frames;
    c->depth += frames;
    if (c->depth > c->peak_window) c->peak_window = c->depth;
    if (c->depth + frames > c->window) { c->window_closed = true; c->window_since = now; }
    c->ack_pending = false;
    ++c->tx_audio;
    // Advance on the planned grid; a missed period is not another send turn.
    unsigned period = 20*frames;
    uint64_t due = c->audio_at ? c->audio_at : now;
    c->audio_at = due + ((now-due)/period+1)*period;
}

void channel_step(channel_t *c, uint64_t now, bool writable)
{
    if (expired(c, now)) return;
    if (c->state == CH_READY) {
        refresh_media(c);
        if (expired(c, now)) return;
    }
    bool can_write = writable && !c->writing;
    if (c->state == CH_HANDSHAKE && c->pending_line) {
        if (!can_write) { wait_write(c, now); return; }
        if (!submit(c, CH_LINE, (const uint8_t *)c->handshake, c->pending_line, now)) return;
        c->pending_line = 0;
        if (c->finish_pending) {
            if (!c->ops->online(c->ctx)) { channel_close(c, CH_LOCAL); return; }
            c->state = CH_READY;
            c->last_ping = now;
            TRACE_EVENT(channel_ready);
        } else {
            c->hello_sent = true;
            TRACE_EVENT(channel_handshake);
        }
    } else if (c->state == CH_READY) {
        bool sent_control = send_control(c, now, can_write);
        if (c->state && c->media.sid) send_audio(c, now, can_write && !sent_control);
    }
}
