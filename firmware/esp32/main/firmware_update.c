#include "firmware_update.h"
#include <string.h>
#include "trace.h"

#define STEP_US UINT64_C(10000000)
#define END_US UINT64_C(30000000)
#define TOTAL_US UINT64_C(900000000)
#define CLOSE_US UINT64_C(2000000)

static bool number(const char **s, const char *end, unsigned max_digits)
{
    const char *p = *s;
    if (p == end || *p < '0' || *p > '9') return false;
    bool zero = *p == '0';
    ++p;
    unsigned n = 1;
    while (p != end && *p >= '0' && *p <= '9') { ++p; ++n; }
    if (n > max_digits || (zero && n != 1)) return false;
    *s = p;
    return true;
}

bool fw_version(const char *s, size_t n)
{
    if (!n || n > 31 || (n >= 5 && !memcmp(s,"0.0.0",5) && (n==5 || s[5]=='-'))) return false;
    const char *end = s+n;
    if (!number(&s,end,4) || s==end || *s++!='.' ||
        !number(&s,end,2) || s==end || *s++!='.' || !number(&s,end,2)) return false;
    if (s==end) return true;
    if (end-s < 4 || memcmp(s,"-rc",3)) return false;
    s += 3;
    return *s != '0' && !(end-s==2 && !memcmp(s,"99",2)) && number(&s,end,2) && s==end;
}

bool fw_size(uint32_t size, uint32_t slot_size)
{
    return size >= FW_MIN_SIZE && size <= FW_MAX_SIZE &&
        ((size+FW_SECTOR-1)&~(FW_SECTOR-1)) <= slot_size;
}

bool fw_descriptor(const uint8_t *p, size_t n, char version[32])
{
    // ESP32 image header (24), first segment header (8), app descriptor (256).
    // See static assertions against ESP-IDF types in firmware_update_idf.c.
    if (n < FW_MIN_SIZE || p[0] != 0xe9 || !p[1] || p[1] > 16 || p[12] || p[13] || p[23]>1 ||
        (!p[29] && !p[30] && !p[31]) || memcmp(p+32,"\x32\x54\xcd\xab",4) ||
        memcmp(p+80,"robby_module",13)) return false;
    const char *ver = (const char *)p+48, *z = memchr(ver,0,32);
    if (!z || !fw_version(ver,z-ver)) return false;
    memset(version,0,32);
    memcpy(version,ver,z-ver);
    return true;
}

void fw_init(fw_update_t *f, const fw_effects_t *fx, const fw_identity_t *current)
{
    *f = (fw_update_t){.fx=fx, .current=*current};
}

bool fw_query(fw_update_t *f)
{
    if (f->queried || !f->current.size || f->switch_at) return false;
    f->queried = true;
    uint8_t n = strlen(f->current.version);
    f->out = (fw_line_t){.type=W_FW_INFO, .len=38+n, .body={0,n}};
    f->out_by = f->fx->clock_us()+CLOSE_US;
    wire_put(f->out.body+2,4,f->current.size);
    memcpy(f->out.body+6,f->current.sha,32);
    memcpy(f->out.body+38,f->current.version,n);
    return true;
}

static void status(fw_update_t *f, uint32_t id, unsigned phase, unsigned code, uint32_t next)
{
    f->out = (fw_line_t){.type=W_FW_STATUS, .len=10};
    wire_put(f->out.body,4,id);
    f->out.body[4] = phase;
    f->out.body[5] = code;
    wire_put(f->out.body+6,4,next);
    f->out_by = f->fx->clock_us()+CLOSE_US;
    if (code && code != FW_CALL_BUSY && (code != FW_UPDATE_BUSY || !f->active)) f->terminal = true;
    TRACE(ota_status, phase, code, next);
}

static void stop(fw_update_t *f)
{
    if (f->handle) f->retire = true;
    if (f->active) f->fx->release();
    f->active = f->waiting = false;
    f->op = FW_NONE;
    mbedtls_sha256_free(&f->sha);
}

static void reject(fw_update_t *f, uint32_t id, enum fw_code code, uint64_t now)
{
    if (code != FW_UPDATE_BUSY && code != FW_CALL_BUSY) stop(f);
    if ((code == FW_ORDER || code == FW_TIMEOUT) && !f->close_at) f->close_at = now+CLOSE_US;
    if (code == FW_TIMEOUT && f->out_staged) f->timeout_after_out = true;
    else status(f,id,0x7f,code,0);
}

void fw_reset(fw_update_t *f)
{
    if (!f->fx) return;
    if (!f->switch_at) stop(f);
    f->out.type = 0;
    f->last_id = 0;
    f->queried = f->informed = f->written_rearms = f->written_closes = f->close_now = f->timeout_after_out =
        f->terminal = f->out_staged = false;
    f->close_at = f->out_by = 0;
}

static bool expired(const fw_update_t *f, uint64_t at)
{
    return f->active && (at >= f->total_by || (f->waiting && f->progress_by && at >= f->progress_by) ||
        (f->op && at >= f->op_by));
}

bool fw_request(fw_update_t *f, const wire_frame_t *req, uint64_t at)
{
    if (!f->informed || f->switch_at || f->terminal || !f->fx->alive() || req->sid || req->len < 4) return false;
    if (req->type == W_FW_BEGIN && (req->len < 42 || req->len > 72 || req->body[40] != req->len-41)) return false;
    uint32_t id = wire_get(req->body,4);
    if (!id) return false;
    uint64_t now = f->fx->clock_us();
    if (expired(f,at)) {
        reject(f,f->id,FW_TIMEOUT,now);
        return true;
    }
    if (f->close_at || f->op || f->out.type) return false;

    if (req->type == W_FW_BEGIN) {
        if ((!f->last_id && id != 1) || id <= f->last_id) {
            reject(f,id,FW_ORDER,now); return true;
        }
        f->last_id = id;
        if (f->active) { status(f,id,0x7f,FW_UPDATE_BUSY,0); return true; }
        uint32_t size = wire_get(req->body+4,4);
        if (!fw_size(size,FW_SLOT_SIZE)) { status(f,id,0x7f,FW_SIZE,0); return true; }
        if (!fw_version((const char *)req->body+41,req->body[40])) { status(f,id,0x7f,FW_IMAGE,0); return true; }
        if (!memcmp(req->body+8,f->current.sha,32)) { reject(f,id,FW_ORDER,now); return true; }
        if (now >= at+STEP_US) { reject(f,id,FW_TIMEOUT,now); return true; }
        if (!f->fx->acquire()) { status(f,id,0x7f,FW_CALL_BUSY,0); return true; }
        f->active = true;
        f->id = id;
        f->next = 0;
        f->candidate = (fw_identity_t){.size=size};
        memcpy(f->candidate.sha,req->body+8,32);
        memcpy(f->candidate.version,req->body+41,req->body[40]);
        f->total_by = at+TOTAL_US;
        f->op_by = at+STEP_US;
        f->op = FW_BEGIN;
        return true;
    }

    uint32_t remaining = f->candidate.size-f->next;
    size_t take = remaining < FW_BLOCK ? remaining : FW_BLOCK;
    if (!f->active || id != f->id || !f->waiting ||
        (req->type == W_FW_DATA ? !take || req->len != 8+take || wire_get(req->body+4,4) != f->next :
            req->type != W_FW_END || req->len != 4 || remaining)) {
        reject(f,id,FW_ORDER,now); return true;
    }
    f->waiting = false;
    f->op_by = at+(req->type == W_FW_DATA ? STEP_US : END_US);
    if (req->type == W_FW_DATA) {
        memcpy(f->buf,req->body+8,take);
        f->block_len = take;
        f->op = FW_DATA;
    } else f->op = FW_HASH_START;
    return true;
}

static bool guard(fw_update_t *f, uint64_t now)
{
    if (!f->fx->alive()) { fw_reset(f); return false; }
    if (expired(f,now)) { reject(f,f->id,FW_TIMEOUT,now); return false; }
    return true;
}

void fw_step(fw_update_t *f)
{
    if (f->retire) {
        f->retire = f->handle = false;
        f->fx->abort();
        return;
    }
    if (!f->active || f->switch_at) return;
    uint64_t now = f->fx->clock_us();
    if (!guard(f,now)) return;
    enum fw_code err = 0;
    switch (f->op) {
    case FW_NONE: return;
    case FW_BEGIN: {
        uint32_t size = f->fx->slot();
        if (!size) {
            stop(f); status(f,f->id,0x7f,FW_UPDATE_BUSY,0); return;
        }
        if (!fw_size(f->candidate.size,size)) { err = FW_SIZE; break; }
        if (!guard(f,f->fx->clock_us())) return;
        f->handle = f->fx->begin();
        if (!f->handle) err = FW_WRITE;
        break;
    }
    case FW_DATA:
        if (!f->next) {
            char ver[32];
            if (!fw_descriptor(f->buf,f->block_len,ver) || strcmp(ver,f->candidate.version)) {
                err = FW_IMAGE; break;
            }
        }
        if (!f->fx->write(f->buf,f->block_len)) err = FW_WRITE;
        else f->next += f->block_len;
        TRACE(ota_io, FW_DATA, f->block_len, f->fx->clock_us()-now);
        break;
    case FW_HASH_START:
        mbedtls_sha256_init(&f->sha);
        if (mbedtls_sha256_starts(&f->sha,0)) err = FW_WRITE;
        else { f->read_at = 0; f->op = FW_HASH_READ; }
        break;
    case FW_HASH_READ: {
        size_t n = f->candidate.size-f->read_at;
        if (n > sizeof f->buf) n = sizeof f->buf;
        if (!f->fx->read(f->read_at,f->buf,n) || mbedtls_sha256_update(&f->sha,f->buf,n)) err = FW_WRITE;
        else if ((f->read_at += n) == f->candidate.size) {
            uint8_t digest[32];
            if (mbedtls_sha256_finish(&f->sha,digest)) err = FW_WRITE;
            else if (memcmp(digest,f->candidate.sha,sizeof digest)) err = FW_SHA;
            else f->op = FW_END;
            mbedtls_sha256_free(&f->sha);
        }
        break;
    }
    case FW_END:
        f->handle = false;
        if (!f->fx->end()) err = FW_IMAGE;
        else f->op = FW_VERIFY;
        TRACE(ota_io, FW_END, f->candidate.size, f->fx->clock_us()-now);
        break;
    case FW_VERIFY:
        if (f->fx->verify() != f->candidate.size) err = FW_IMAGE;
        else f->op = FW_DESC;
        TRACE(ota_io, FW_VERIFY, f->candidate.size, f->fx->clock_us()-now);
        break;
    case FW_DESC: {
        char ver[32];
        if (!f->fx->read(0,f->buf,FW_MIN_SIZE)) err = FW_WRITE;
        else if (!fw_descriptor(f->buf,FW_MIN_SIZE,ver) || strcmp(ver,f->candidate.version)) err = FW_IMAGE;
        else f->op = FW_SELECT;
        break;
    }
    case FW_SELECT:
        f->selected = f->fx->select();
        now = f->fx->clock_us();
        TRACE(ota_sel, f->selected);
        // Never undo a selection, even if a close or timeout happened during the SDK call.
        if (f->selected != FW_SELECTED_CURRENT) {
            f->switch_at = now;
            f->op = FW_NONE;
            if (f->selected == FW_SELECTED_TARGET) status(f,f->id,3,0,f->candidate.size);
            return;
        }
        err = FW_BOOT_SELECT;
        break;
    }
    now = f->fx->clock_us();
    if (!guard(f,now)) return;
    if (err) reject(f,f->id,err,now);
    else if (f->op == FW_BEGIN || f->op == FW_DATA) {
        status(f,f->id,f->op == FW_BEGIN ? 1 : 2,0,f->next);
        f->op = FW_NONE;
    }
}

void fw_submitted(fw_update_t *f, uint64_t now)
{
    if (f->out.type == W_FW_INFO) f->informed = true;
    f->written_rearms = f->out.type == W_FW_STATUS && f->out.body[4] <= 2 && !f->out.body[5] && f->active;
    f->written_closes = f->out.type == W_FW_STATUS &&
        (f->out.body[5] == FW_ORDER || f->out.body[5] == FW_TIMEOUT);
    if (f->written_rearms) {
        f->waiting = true;
        f->progress_by = 0; // Writer owns the two-second deadline until WRITE_EVT.
    }
    f->out.type = 0;
    f->out_by = 0;
    f->out_staged = false;
    if (f->timeout_after_out) {
        f->timeout_after_out = false;
        reject(f,f->id,FW_TIMEOUT,now);
    }
}

void fw_completed(fw_update_t *f, uint64_t now)
{
    if (f->written_rearms && f->waiting) f->progress_by = now+STEP_US;
    if (f->written_closes) f->close_now = true;
    f->written_rearms = f->written_closes = false;
}

static void rollback(fw_boot_t *b, uint64_t now)
{
    b->restart_at = now ? now : 1;
    b->invalidate_after_disconnect = true;
    TRACE(ota_boot, 3, now);
}

void fw_boot_profiles_stopped(fw_boot_t *b)
{
    if (!b->invalidate_after_disconnect) return;
    b->invalidate_after_disconnect = false;
    b->fx->mark_invalid();
}

void fw_boot_recover(fw_boot_t *b)
{
    if (b->state != FW_BOOT_FALLBACK || b->restart_at || b->recovery_attempted) return;
    if (!b->fx->reserve_idle_recovery()) return;
    uint64_t now = b->fx->clock_us();
    b->fx->remember_recovery();
    b->recovery_attempted = true;
    b->restart_at = now ? now : 1;
    TRACE(ota_recovery, 1);
}

void fw_boot_init(fw_boot_t *b, const fw_boot_effects_t *fx)
{
    *b = (fw_boot_t){.fx=fx, .state=fx->state()};
    b->bridge = b->state == FW_BOOT_VALID;
    b->armed = fx->watchdog_start(b->state == FW_BOOT_PENDING);
    if (b->armed || b->state != FW_BOOT_PENDING) fx->disable_rtc_watchdog();
    if (b->state == FW_BOOT_FALLBACK) {
        b->recovery_attempted = fx->recovery_attempted();
        TRACE(ota_recovery, b->recovery_attempted ? 2 : 0);
    } else TRACE(ota_boot, b->state, b->armed);
    if (b->state == FW_BOOT_UNUSUAL && fx->previous_valid()) rollback(b,fx->clock_us());
    fw_boot_poll(b,false,false);
}

void fw_boot_poll(fw_boot_t *b, bool authenticated, bool identity)
{
    const fw_boot_effects_t *fx = b->fx;
    if (!fx || b->restart_at || b->proved) return;
    uint64_t now = fx->clock_us();
    if (b->state == FW_BOOT_PENDING && now >= FW_BOOT_DEADLINE_US) { rollback(b,now); return; }
    if (!authenticated || !identity || !b->armed || (!b->bridge && b->state != FW_BOOT_PENDING)) return;
    if (!fx->trusted()) return;
    if (b->state == FW_BOOT_PENDING) {
        now = fx->clock_us();
        if (now >= FW_BOOT_DEADLINE_US) { rollback(b,now); return; }
        bool wrote = fx->mark_valid();
        bool valid = fx->state() == FW_BOOT_VALID;
        bool watchdog = valid && fx->watchdog_finish();
        if (!wrote || !valid || !watchdog) {
            b->restart_at = now ? now : 1;
            TRACE(ota_boot, 4, now);
            return;
        }
        b->state = FW_BOOT_VALID;
        b->bridge = true;
        TRACE(ota_boot, 5, now);
    }
    b->proved = true;
}

void fw_restart_plan(fw_restart_t *r, uint64_t start, uint64_t grace, uint64_t limit)
{
    *r = (fw_restart_t){.planned=true, .grace_by=start+grace, .restart_by=start+limit};
}

void fw_restart_poll(fw_restart_t *r, uint64_t now, bool writer_done, const fw_restart_effects_t *fx)
{
    if (!r->planned) return;
    if (!r->stopped && (writer_done || now >= r->grace_by)) {
        r->stopped = true;
        r->stopped_by = now+FW_RESTART_LINK_WAIT_US;
        TRACE(ota_restart, 1, now);
        fx->stop_links();
    }
    if (r->stopped && (now >= r->restart_by || now >= r->stopped_by || !fx->profiles_open())) {
        r->planned = false;
        TRACE(ota_restart, 2, now);
        fx->restart();
    }
}
