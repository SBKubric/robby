#include "radio.h"
#include "pcm.h"
#include "policy.h"
#include "trace.h"
#include <string.h>
#include "driver/gpio.h"
#include "esp_bt.h"
#include "esp_bt_main.h"
#include "esp_gap_bt_api.h"
#include "esp_hf_client_api.h"
#include "esp_spp_api.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs.h"
#include "sdkconfig.h"
#include <stdatomic.h>
#ifdef CONFIG_ROBBY_RFCOMM_LAB
#include "acl_btu.h"
#include "rfcomm_lab.h"
#else
#include "spp_channel.h"
#include "reverse_call.h"
#endif

#define BOOT_PIN GPIO_NUM_0
#define LED_PIN GPIO_NUM_2
#define OUT_COUNT 12
#define PAIR_MS 60000
#define CONFIRM_MS 24000
#define AT_MS 1800
#define ANSWER_GAP_MS 150
#define SCO_QUEUE_DEPTH 3

enum operation { AT_NONE, AT_CHECK, AT_ANSWER_CHECK, AT_ANSWER, AT_WAIT_ACTIVE, AT_PROVE, AT_END_CHECK, AT_END,
                 AT_AUTO_CHECK, AT_AUTO_END, AT_END_WAIT_SCO, AT_END_DRAIN };
#ifndef CONFIG_ROBBY_RFCOMM_LAB
enum auto_reason { AUTO_OWNED = 1, AUTO_ATA };
enum auto_code { AUTO_OK, AUTO_COUNT, AUTO_INDEX, AUTO_DIRECTION, AUTO_STATUS, AUTO_CONFERENCE,
                 AUTO_SCO, AUTO_CHANGED, AUTO_REJECTED, AUTO_TIMEOUT, AUTO_NO_HFP, AUTO_SEND,
                 AUTO_NO_RIGHT, AUTO_EARLY_ACTIVE, AUTO_PHONE_HANGUP, AUTO_GAP };
struct cleanup {
    enum auto_reason reason;
    enum auto_code veto;
    int idx;
    bool seen_active;
};
#endif
struct sco_packet {
    esp_hf_audio_buff_t *buf;
    esp_hf_sync_conn_hdl_t sync;
    uint32_t generation;
    bool bad;
};
static SemaphoreHandle_t lock;
static TaskHandle_t audio_task;
static portMUX_TYPE sco_guard = portMUX_INITIALIZER_UNLOCKED;
static struct {
    struct sco_packet packet[SCO_QUEUE_DEPTH];
    unsigned head, count;
    bool active;
    esp_hf_sync_conn_hdl_t sync;
    uint32_t generation;
} sco_queue;
static struct {
    nvs_handle_t nvs;
    esp_bd_addr_t owner, candidate;
    bool owns, approved, store_owner, pending, discoverable, connectable;
    uint64_t pair_by, code_since, retry_at, repair_after;
    uint8_t digits[6];
    bool was_low, raw_low, long_done;
    uint64_t raw_since, pressed;
    bool slc, prof, sco, ccwa, at_desync;
    int call, setup, held;
    uint16_t sync;
    char clip[65];
    uint32_t spp, epoch;
    bool blocked, online, fault;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    struct cleanup cleanup;
    bool early_active, sco_seen, clcc_outgoing, clcc_conference;
    enum auto_code phone_veto;
    bool fw_lease, fw_inhibit, fw_suppressed, fw_ring_pending, fw_idle_notify, fw_stopping;
    bool hf_connected, fw_sco_busy, fw_acl_open;
    uint64_t fw_quiet_from;
    reverse_t rev;
    uint64_t rev_generation, rev_veto, rev_repair_at, rev_disconnect_by, rev_sco_since, rev_audio_sid;
    enum { REV_LINK_OK, REV_LINK_WAIT_IDLE, REV_LINK_DISCONNECT, REV_LINK_RECONNECT, REV_LINK_CIND } rev_link;
    bool rev_skip_ring, rev_ring_pending;
    uint32_t rev_next_slot, rev_audio_token;
#endif
    call_policy_t policy;
    enum operation op;
    uint64_t op_by, sid, answer_gap_by;
    uint32_t token;
    unsigned clcc_count;
    int idx, status;
    bool single_in;
    radio_record_t out[OUT_COUNT];
    unsigned head, count;
    media_t media;
    uint64_t last_audio_sid;
    uint32_t last_audio_token;
    pcm_t pcm;
} r;

#ifdef CONFIG_ROBBY_TRACE
static _Atomic uint32_t sco_rx, sco_tx;

// Each counter has exactly one writer (BTU or the SCO worker). The sampler
// never resets them, so use relaxed load/store instead of a CAS loop or lock.
static void count_sco(_Atomic uint32_t *count)
{
    atomic_store_explicit(count, atomic_load_explicit(count, memory_order_relaxed) + 1,
                          memory_order_relaxed);
}

void radio_sco_counts(uint32_t *rx, uint32_t *tx)
{
    *rx = atomic_load_explicit(&sco_rx, memory_order_relaxed);
    *tx = atomic_load_explicit(&sco_tx, memory_order_relaxed);
}

static void set_op(enum operation op)
{
    if (r.op != op) TRACE(op, r.op, op);
    r.op = op;
}
#else
#define set_op(value) (r.op = (value))
#endif

static uint64_t now_ms(void) { return (uint64_t)esp_timer_get_time() / 1000; }
static void enter(void) { xSemaphoreTake(lock, portMAX_DELAY); }
static void leave(void) { xSemaphoreGive(lock); }
static bool same(const uint8_t *a, const uint8_t *b) { return !memcmp(a, b, ESP_BD_ADDR_LEN); }
#ifdef CONFIG_ROBBY_RFCOMM_LAB
// This image cannot acquire Wire call authority, even with an attached SPP.
static bool ready(void) { return false; }
#else
static _Atomic uint32_t live_spp;

void radio_channel_revoke(uint32_t handle)
{
    if (!handle) atomic_store_explicit(&live_spp,0,memory_order_release);
    else (void)atomic_compare_exchange_strong_explicit(&live_spp,&handle,0,memory_order_acq_rel,memory_order_relaxed);
}

static bool live(void)
{
    return r.spp && r.spp == atomic_load_explicit(&live_spp,memory_order_acquire);
}
static bool ready(void) { return r.online && r.slc && !r.blocked && !r.fault && !r.fw_stopping && live(); }

static bool fw_indicators_idle(void) { return r.call == 0 && r.setup == 0 && r.held == 0 && !r.ccwa; }

static void fw_reconcile_episode(void)
{
    // Follow HFP, not Wire policy, which is reset on CLOSE and may be absent.
    if (r.call > 0 || r.setup > 0 || r.held > 0 || r.ccwa) r.fw_ring_pending = false;
    if ((r.fw_lease || r.fw_inhibit) && r.setup == ESP_HF_CALL_SETUP_STATUS_INCOMING)
        r.fw_suppressed = true;
    if (fw_indicators_idle() && !r.fw_ring_pending) r.fw_suppressed = false;
}

static bool fw_quiet(uint64_t now)
{
    return fw_indicators_idle() && !r.sco && !r.fw_sco_busy &&
        r.policy.state == CALL_IDLE && !r.policy.checked_sid && !r.policy.owner && !r.policy.answer_by &&
        !r.cleanup.reason && !r.at_desync && r.op == AT_NONE && !r.answer_gap_by && !r.media.sid &&
        !r.fw_suppressed && now >= r.fw_quiet_from+1000;
}

bool radio_fw_acquire(uint32_t epoch)
{
    enter();
    bool ok = r.epoch == epoch && ready() && !r.fw_inhibit && !r.fw_lease &&
        !reverse_busy(&r.rev) && r.rev_link==REV_LINK_OK && fw_quiet(now_ms());
    if (ok) r.fw_lease = true;
    leave();
    return ok;
}

void radio_fw_release(void) { enter(); r.fw_lease = false; leave(); }

void radio_fw_inhibit(bool inhibit) { enter(); r.fw_inhibit = inhibit; leave(); }

void radio_fw_notify_idle(uint32_t epoch)
{
    enter(); if (r.epoch == epoch && ready()) r.fw_idle_notify = true; leave();
}

bool radio_fw_reserve_recovery(void)
{
    enter();
    // Unknown indicators, SCO negotiation, or a bare RING do not prove idle.
    bool idle = r.slc && fw_indicators_idle() && !r.sco && !r.fw_sco_busy && !r.fw_ring_pending &&
        !r.fw_stopping && now_ms() >= r.fw_quiet_from+1000;
    if (idle) r.fw_stopping = true;
    leave();
    return idle;
}

void radio_fw_disconnect(void)
{
    esp_bd_addr_t peer;
    enter();
    r.fw_stopping = true;
    bool hfp = r.owns && (r.slc || r.hf_connected);
    if (hfp) memcpy(peer,r.owner,sizeof peer);
    leave();
    if (hfp) (void)esp_hf_client_disconnect(peer);
}

bool radio_fw_links_open(void)
{
    enter(); bool open = r.slc || r.hf_connected || r.fw_acl_open; leave(); return open;
}
#endif

#if defined(CONFIG_ROBBY_RFCOMM_LAB)
static bool acl_sniff; // GAP event, under the radio lock.
static _Atomic bool acl_wake_pending;
static uint64_t acl_wake_after; // Main loop only.
static uint32_t acl_wake_token, acl_wake_epoch; // Under the radio lock.

#ifdef CONFIG_ROBBY_RFCOMM_LAB
static rf_link_state_t rf_link;
static bool rf_keep;
static uint32_t rf_keep_generation;

static uint32_t wake_token(void) { return rf_keep_generation; }
static bool acl_should_wake(void) { return rf_keep && r.owns && r.slc && r.spp && acl_sniff; }

static void rf_status(void)
{
    rf_link.sco = r.sco;
    if (r.spp) rf_lab_state_changed(rf_link);
}
#endif

static void acl_wake_on_btu(void *arg)
{
    (void)arg;
    esp_bd_addr_t peer;
    bool wake = false;
    // Never block BTU on the application lock. Do not retain it across BTM.
    if (xSemaphoreTake(lock, 0)) {
        wake = acl_should_wake() && wake_token() == acl_wake_token && r.epoch == acl_wake_epoch;
        if (wake) memcpy(peer, r.owner, sizeof peer);
        leave();
    }
    if (wake) acl_btu_exit_sniff(peer);
    atomic_store_explicit(&acl_wake_pending, false, memory_order_release);
}

static bool acl_wake_due(uint64_t now)
{
    if (now < acl_wake_after || !acl_should_wake() ||
        atomic_load_explicit(&acl_wake_pending, memory_order_acquire)) return false;
    acl_wake_after = now + 1000;
    acl_wake_token = wake_token();
    acl_wake_epoch = r.epoch;
    atomic_store_explicit(&acl_wake_pending, true, memory_order_relaxed);
    return true;
}
#endif

static void mute(void)
{
    r.media.sid = 0;
    r.media.frames = 0;
    ++r.media.generation;
    esp_hf_audio_buff_t *old[SCO_QUEUE_DEPTH];
    portENTER_CRITICAL(&sco_guard);
    unsigned n = sco_queue.count;
    for (unsigned i=0; i<n; ++i) old[i] = sco_queue.packet[(sco_queue.head+i)%SCO_QUEUE_DEPTH].buf;
    sco_queue.count = sco_queue.head = 0;
    sco_queue.active = r.sco;
    sco_queue.sync = r.sync;
    sco_queue.generation = r.media.generation;
    portEXIT_CRITICAL(&sco_guard);
    pcm_clear(&r.pcm);
    for (unsigned i=0; i<n; ++i) esp_hf_client_audio_buff_free(old[i]);
}

// Clear the media immediately, but retain AT deadlines until the worker or
// HFP callback has drained (or abandoned) the outstanding exchange.
static void apply_fault(void) { r.fault = true; mute(); }
#define fault() do { TRACE(fault, __LINE__); apply_fault(); } while (0)

static void enqueue(enum wire_type type, uint64_t sid, const uint8_t *b, size_t n)
{
    if (!ready()) return;
    if (r.count == OUT_COUNT) { fault(); return; }
    radio_record_t *v = &r.out[(r.head + r.count++) % OUT_COUNT];
    v->type = type;
    v->sid = sid;
    v->len = n;
    memcpy(v->body, b, n);
#ifdef CONFIG_ROBBY_TRACE
    if (type == W_ACK || type == W_ERROR) TRACE(reply, type, b[0]);
#endif
}

static void reply(bool ok, enum wire_type command, uint64_t sid, uint32_t token)
{
    uint8_t body[5] = {command};
    wire_put(body+1, 4, token);
    enqueue(ok ? W_ACK : W_ERROR, sid, body, sizeof body);
}

#ifndef CONFIG_ROBBY_RFCOMM_LAB
// All reverse effects run under the same radio lock as HFP callbacks and inbound AT.
static reverse_line_t reverse_line(uint64_t now)
{
    return (reverse_line_t){.wire=ready(),.slc=r.slc && r.owns,
        .idle_ok=!r.at_desync && r.rev_link==REV_LINK_OK && !r.rev_skip_ring && !r.rev_ring_pending &&
            r.policy.serial!=UINT32_MAX && now>=r.rev_sco_since+1000 && fw_quiet(now),
        .ota=r.fw_lease || r.fw_inhibit,.sco=r.sco,.sco_busy=r.fw_sco_busy,
        .call=r.call,.setup=r.setup,.held=r.ccwa ? 1 : r.held,.generation=r.rev_generation,.veto=r.rev_veto};
}
static bool reverse_query(void) { return esp_hf_client_query_current_calls()==ESP_OK; }
// DialBackend: ESP_OK means queued, not the terminal response from the AG.
static bool reverse_submit(const char *number) { return ready() && esp_hf_client_dial(number)==ESP_OK; }
static bool reverse_chup(void)
{
    return r.rev_link==REV_LINK_OK && r.slc && r.owns && !r.at_desync && r.op==AT_NONE &&
        (!r.rev.phone || ready()) && esp_hf_client_reject_call()==ESP_OK;
}
static void reverse_audio(void) { (void)esp_hf_client_connect_audio(r.owner); }
static uint32_t reverse_token(void) { return r.policy.serial==UINT32_MAX ? 0 : ++r.policy.serial; }
static void reverse_status(uint64_t sid,unsigned phase,unsigned code,uint32_t token)
{
    uint8_t bytes[6]={phase,code};
    wire_put(bytes+2,4,token);
    TRACE(reverse_state,phase,code);
    enqueue(W_DIAL_STATE,sid,bytes,sizeof bytes);
}
static void reverse_reply(uint64_t sid,uint32_t token,bool ok) { reply(ok,W_HANGUP,sid,token); }
static void reverse_desync(void)
{
    r.at_desync=true;
    r.rev_link=REV_LINK_WAIT_IDLE;
    mute();
    TRACE(reverse_repair,1);
}
static const reverse_ops_t reverse_ops={reverse_query,reverse_submit,reverse_chup,reverse_audio,mute,
    reverse_token,reverse_status,reverse_reply,reverse_desync};

static void reverse_media_start(unsigned frames)
{
    r.media.sid=r.rev.sid;
    r.media.frames=frames;
    r.pcm.paired=frames==2;
    r.pcm.produced=r.rev_next_slot;
}
#endif

static void publish(void)
{
    enum call_state s = r.policy.state;
    if (s == CALL_ANSWER_TRANSITION) return;
    if (s == CALL_UNKNOWN || (s == CALL_RING && !r.policy.token)) s = CALL_AMBIGUOUS;
    uint8_t body[70] = {s};
    wire_put(body+1, 4, r.policy.token);
    body[5] = r.sco;
    size_t clip_len = r.policy.token && s == CALL_RING ? strlen(r.clip) : 0;
    memcpy(body+6, r.clip, clip_len);
    enqueue(W_CALL, 0, body, 6+clip_len);
}

static bool answering(void) { return r.op == AT_ANSWER || r.op == AT_WAIT_ACTIVE; }

static bool op_expired(uint64_t now)
{
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    // Keep Wire alive long enough to reply error(hangup) on a denied command.
    if (r.op == AT_END_WAIT_SCO || r.op == AT_END_CHECK || r.op == AT_END_DRAIN) return false;
#endif
    if (r.op == AT_NONE || (now < r.op_by && (!r.answer_gap_by || now < r.answer_gap_by))) return false;
    TRACE(op_expired, r.op, now >= r.op_by, r.answer_gap_by && now >= r.answer_gap_by);
    r.at_desync = true;
    fault();
    return true;
}

#ifndef CONFIG_ROBBY_RFCOMM_LAB
static bool reverse_answer_overlap(void)
{
    return r.call==1 && (r.setup==ESP_HF_CALL_SETUP_STATUS_OUTGOING_DIALING ||
                        r.setup==ESP_HF_CALL_SETUP_STATUS_OUTGOING_ALERTING);
}
#endif

static enum call_state observed(uint64_t now)
{
    (void)now;
    if (r.call < 0 || r.setup < 0 || r.held < 0) return CALL_UNKNOWN;
    if (r.held || r.ccwa) return CALL_AMBIGUOUS;
    if (r.call && r.setup) {
        if (r.setup == ESP_HF_CALL_SETUP_STATUS_INCOMING && r.policy.attempted &&
            answering() && r.policy.state != CALL_ACTIVE)
            return CALL_ANSWER_TRANSITION;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        // Keep the outgoing publication during call=1 before callsetup=0.
        // The reverse automaton still sees the raw tuple and owns the 150 ms deadline.
        if (reverse_answer_overlap() && r.rev.started && r.rev.seen_out && !r.rev.terminal &&
            !r.rev.active && r.rev_veto==r.rev.veto && (!r.rev.gap_by || now<r.rev.gap_by))
            return CALL_OUTGOING;
#endif
        return CALL_AMBIGUOUS;
    }
    if (r.call) return CALL_ACTIVE;
    if (!r.setup) return CALL_IDLE;
    if (r.setup == ESP_HF_CALL_SETUP_STATUS_INCOMING) return CALL_RING;
    return CALL_OUTGOING;
}

static esp_err_t query(enum operation op, uint64_t now)
{
    r.clcc_count = 0;
    r.idx = 0;
    r.single_in = false;
    set_op(op);
    r.op_by = now + AT_MS;
    esp_err_t err = esp_hf_client_query_current_calls();
    if (err != ESP_OK) set_op(AT_NONE);
    return err;
}

static void state_changed(uint64_t now)
{
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    fw_reconcile_episode();
#endif
    if (!ready() || op_expired(now)) return;
    enum call_state s = observed(now), old = r.policy.state;
    // callsetup=0 may precede call=1 even on a successful ATA. Tolerate only
    // a short, uninterrupted idle tuple after our ATA, not another ringing
    // cycle. This grants no rights: ATA OK and matching CLCC are still needed.
    if (!r.answer_gap_by && answering() && old == CALL_RING && s == CALL_IDLE &&
        r.policy.attempted && r.policy.token && r.policy.token == r.token)
        r.answer_gap_by = now + ANSWER_GAP_MS;
    if (r.answer_gap_by) {
        if (s == CALL_IDLE) s = CALL_ANSWER_TRANSITION;
        else if (s == CALL_ACTIVE) r.answer_gap_by = 0;
        else { policy_link(&r.policy); fault(); return; }
    }
    if (old == s) return;
    policy_state(&r.policy, s);
    if (s != CALL_ACTIVE || !r.policy.owner) mute();
    if (s == CALL_IDLE || (s != CALL_RING && s != CALL_ANSWER_TRANSITION)) memset(r.clip, 0, sizeof r.clip);
    if ((answering() || r.op == AT_PROVE) &&
        (!r.policy.token || r.token != r.policy.token)) { fault(); return; }
    if (r.op == AT_WAIT_ACTIVE && s == CALL_ACTIVE && query(AT_PROVE, now) != ESP_OK) { fault(); return; }
    publish();
}

#ifndef CONFIG_ROBBY_RFCOMM_LAB
static void reverse_poll(uint64_t now)
{
    reverse_line_t line=reverse_line(now);
    reverse_step(&r.rev,&line,&reverse_ops,now);
    // Expiry or a veto can end the overlap without another CIND event.
    if (r.policy.state==CALL_OUTGOING && reverse_answer_overlap() && observed(now)==CALL_AMBIGUOUS)
        state_changed(now);
}
#endif

static bool matching(int status)
{
    return r.clcc_count == 1 && r.single_in && r.idx > 0 && r.status == status;
}

#ifndef CONFIG_ROBBY_RFCOMM_LAB
static bool hangup_active(void) { return r.call == 1 && !r.setup && !r.held && !r.ccwa; }

static enum auto_code phone_right(void)
{
    if (!r.policy.attempted || !policy_can_end(&r.policy, r.sid, r.token, r.policy.idx))
        return r.policy.hung ? AUTO_PHONE_HANGUP : AUTO_NO_RIGHT;
    if (r.early_active) return AUTO_EARLY_ACTIVE;
    if (!hangup_active()) return AUTO_CHANGED;
    return AUTO_OK;
}

// The sole AT+CHUP dispatch point. Both callers have consumed a fresh CLCC
// result; the phone path still needs its live Wire authority at dispatch.
static enum auto_code submit_chup(bool phone, bool clcc_ok, int expected, enum auto_code veto)
{
    if (!clcc_ok) return AUTO_REJECTED;
    if (r.clcc_count != 1) return AUTO_COUNT;
    if (r.idx != expected || expected <= 0) return AUTO_INDEX;
    if (r.clcc_outgoing) return AUTO_DIRECTION;
    if (r.status != ESP_HF_CURRENT_CALL_STATUS_ACTIVE) return AUTO_STATUS;
    if (r.clcc_conference) return AUTO_CONFERENCE;
    if (veto) return veto;
    if (r.early_active) return AUTO_EARLY_ACTIVE;
    if (!r.sco) return AUTO_SCO;
    if (!r.slc || !hangup_active()) return AUTO_CHANGED;
    if (phone) {
        enum auto_code code = phone_right();
        if (code) return code;
        mute();
        if (!ready()) return AUTO_NO_RIGHT;
        r.policy.hung = true;
    }
    return esp_hf_client_reject_call() == ESP_OK ? AUTO_OK : AUTO_SEND;
}

static void phone_hangup_error(uint64_t sid, uint32_t token, enum auto_code code)
{
    (void)code;
    TRACE(hangup_denied, code);
    reply(false, W_HANGUP, sid, token);
}

static void phone_hangup_step(uint64_t now)
{
    if (!ready()) return;
    if (r.op == AT_END_DRAIN) {
        if (now >= r.op_by) { r.at_desync = true; fault(); }
        return;
    }
    bool wait = r.op == AT_END_WAIT_SCO;
    if (!wait && r.op != AT_END_CHECK) return;
    if (now >= r.op_by) {
        phone_hangup_error(r.sid, r.token, wait ? AUTO_SCO : AUTO_TIMEOUT);
        // A timed-out CLCC may still return. Drain its result, never use it.
        set_op(wait ? AT_NONE : AT_END_DRAIN);
        if (!wait) r.op_by = now + AT_MS;
        return;
    }
    enum auto_code code = phone_right();
    if (!r.phone_veto) r.phone_veto = code ? code : !r.sco && r.sco_seen ? AUTO_SCO : AUTO_OK;
    if (!wait) return;
    if (r.phone_veto) {
        phone_hangup_error(r.sid, r.token, r.phone_veto);
        set_op(AT_NONE);
    } else if (r.sco) {
        uint64_t by = r.op_by;
        if (query(AT_END_CHECK, now) != ESP_OK) phone_hangup_error(r.sid, r.token, AUTO_SEND);
        r.op_by = by; // The command + first-SCO wait + CLCC share one budget.
    }
}

static void cleanup_step(uint64_t now);
static void cleanup_result(esp_hf_at_response_code_t code, uint64_t now);
#endif

static void at_result(esp_hf_at_response_code_t code)
{
    uint64_t now = now_ms();
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    if (r.cleanup.reason) { cleanup_result(code, now); return; }
    if (r.op == AT_END_WAIT_SCO) return;
    // A phone CHUP already posted before CLOSE still owns its AT reply.
    if (r.op == AT_END && !ready()) {
        if (now < r.op_by) { set_op(AT_NONE); r.at_desync = false; }
        return;
    }
#endif
    if (!ready() || r.op == AT_NONE) return;
    if (op_expired(now) || r.op == AT_WAIT_ACTIVE) return;
    enum operation op = r.op;
    bool ok = code == ESP_HF_AT_RESPONSE_CODE_OK;
    set_op(AT_NONE);
    switch (op) {
    case AT_CHECK:
        ok = ok && matching(ESP_HF_CURRENT_CALL_STATUS_INCOMING) &&
             policy_check(&r.policy, r.sid, r.token, r.idx, now);
        if (!ok && r.policy.state == CALL_RING && r.policy.token == r.token &&
            (!matching(ESP_HF_CURRENT_CALL_STATUS_INCOMING) || !r.clcc_count)) {
            // Do not recover privileges on the same handset call after an ambiguous list.
            r.ccwa = true;
            state_changed(now);
        }
        reply(ok, W_CHECK, r.sid, r.token);
        break;
    case AT_ANSWER_CHECK:
        if (ok && matching(ESP_HF_CURRENT_CALL_STATUS_INCOMING) &&
            policy_can_answer(&r.policy, r.sid, r.token, r.idx, now) &&
            policy_answer(&r.policy, r.sid, r.token, now) && ready() && esp_hf_client_answer_call() == ESP_OK) {
            set_op(AT_ANSWER);
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            r.early_active = false;
            r.sco_seen = r.sco;
#endif
            r.op_by = now + AT_MS;
        } else {
            if (r.sid == r.policy.checked_sid) r.policy.answer_by = 0;
            reply(false, W_ANSWER, r.sid, r.token);
        }
        break;
    case AT_ANSWER:
        if (!ok) {
            if ((code == ESP_HF_AT_RESPONSE_CODE_ERR || code == ESP_HF_AT_RESPONSE_CODE_CME) &&
                observed(now) == CALL_RING && r.policy.token == r.token) reply(false, W_ANSWER, r.sid, r.token);
            else fault();
        } else if (r.policy.state == CALL_ACTIVE) {
            if (query(AT_PROVE, now) != ESP_OK) fault();
        } else {
            set_op(AT_WAIT_ACTIVE);
            r.op_by = now + AT_MS;
        }
        break;
    case AT_PROVE:
        if (!ok || !matching(ESP_HF_CURRENT_CALL_STATUS_ACTIVE) || !policy_own(&r.policy, r.sid, r.idx)) {
            fault();
            break;
        }
        reply(true, W_ANSWER, r.sid, r.token);
        if (!r.sco && ready()) (void)esp_hf_client_connect_audio(r.owner);
        break;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    case AT_END_CHECK: {
        enum auto_code veto = now >= r.op_by ? AUTO_TIMEOUT :
            submit_chup(true, ok, r.policy.idx, r.phone_veto);
        if (veto) phone_hangup_error(r.sid, r.token, veto);
        else {
            set_op(AT_END);
            r.op_by = now + AT_MS;
        }
        break;
    }
    case AT_END_DRAIN:
        break;
#endif
    case AT_END:
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (!ok) { phone_hangup_error(r.sid, r.token, AUTO_REJECTED); break; }
#endif
        reply(ok, W_HANGUP, r.sid, r.token);
        break;
    default: break;
    }
}

static void apply_drop_spp(void)
{
#ifdef CONFIG_ROBBY_RFCOMM_LAB
    rf_keep = false;
    ++rf_keep_generation;
#else
    radio_channel_revoke(r.spp);
#endif
    r.spp = 0;
    r.blocked = true;
    if (r.op != AT_NONE) r.at_desync = true;
    fault();
}

#define drop_spp() do { TRACE(drop_spp, __LINE__); apply_drop_spp(); } while (0)

#ifndef CONFIG_ROBBY_RFCOMM_LAB
static enum auto_reason cleanup_context(void)
{
    if (answering() || r.op == AT_PROVE || r.op == AT_ANSWER_CHECK) return AUTO_ATA;
    return r.call == 1 ? AUTO_OWNED : 0;
}

static bool answered_by_module(void)
{
    const call_policy_t *p = &r.policy;
    return p->attempted && p->token && p->idx > 0 && p->owner && p->owner == p->checked_sid;
}

static void cleanup_clear(void)
{
    r.cleanup = (struct cleanup){0};
    r.early_active = r.sco_seen = false;
    set_op(AT_NONE);
    r.op_by = r.answer_gap_by = r.sid = 0;
    r.token = 0;
    r.clcc_count = 0;
    r.idx = r.status = 0;
    r.single_in = false;
}
#endif

static void apply_drop_hfp(void)
{
    if (r.slc && r.owns) (void)esp_hf_client_disconnect(r.owner);
    r.slc = r.sco = r.ccwa = false;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    r.fw_sco_busy = false;
    r.rev_skip_ring=r.rev_ring_pending=false;
    reverse_poll(now_ms());
    if (r.cleanup.reason && r.op != AT_AUTO_END)
        TRACE(auto_hangup, r.cleanup.reason, 0, r.cleanup.veto ? r.cleanup.veto :
              r.early_active ? AUTO_EARLY_ACTIVE : AUTO_NO_HFP);
    else if (r.online && cleanup_context()) {
        TRACE(auto_hangup, cleanup_context(), 0, r.policy.hung ? AUTO_PHONE_HANGUP :
              r.early_active ? AUTO_EARLY_ACTIVE : cleanup_context() == AUTO_OWNED && !answered_by_module() ?
              AUTO_NO_RIGHT : AUTO_NO_HFP);
    }
    cleanup_clear();
    r.online = false;
    r.head = r.count = 0;
    r.last_audio_sid = r.last_audio_token = 0;
    policy_link(&r.policy);
    r.at_desync = true;
#endif
#ifdef CONFIG_ROBBY_RFCOMM_LAB
    rf_link.sco_pkt_len = 0;
    rf_status();
#endif
    r.call = r.setup = r.held = -1;
    memset(r.clip, 0, sizeof r.clip);
    r.repair_after = now_ms() + 1500;
    drop_spp();
}
#define drop_hfp() do { TRACE(drop_hfp, __LINE__); apply_drop_hfp(); } while (0)

#ifndef CONFIG_ROBBY_RFCOMM_LAB
// Transfer one call's provenance, not its Wire authority. This may run on
// the HFP callback before the worker consumes the SPP CLOSE event.
static void cleanup_arm(uint64_t now)
{
    const call_policy_t *p = &r.policy;
    if (!r.online || !r.slc) return;
    bool bound = p->attempted && p->token && p->idx > 0 && p->checked_sid;
    bool owned = answered_by_module() && r.call == 1 && !p->hung;
    bool pending = answering() || r.op == AT_PROVE;
    if (!owned && !pending) {
        if (cleanup_context()) {
            TRACE(auto_hangup, cleanup_context(), 0, p->hung ? AUTO_PHONE_HANGUP : AUTO_NO_RIGHT);
            r.online = false; // The worker still drains/repairs the old operation; log once.
        }
        return;
    }
    r.cleanup.reason = owned ? AUTO_OWNED : AUTO_ATA;
    r.cleanup.idx = p->idx;
    // AT_ANSWER proves ATA was posted, even if its call right was revoked.
    // Drain the result but do not use it to adopt a different call.
    if (!owned && (!bound || r.sid != p->checked_sid || r.token != p->token || r.at_desync))
        r.cleanup.veto = AUTO_CHANGED;
    r.cleanup.seen_active = r.call == 1;
    if (r.op == AT_NONE) r.op_by = now + AT_MS;
    if (r.op == AT_END_CHECK || r.op == AT_END_WAIT_SCO) {
        if (r.phone_veto) r.cleanup.veto = r.phone_veto;
        if (r.op == AT_END_WAIT_SCO) set_op(AT_NONE); // No AT result to drain.
    }
    r.online = false;
    policy_link(&r.policy);
    mute();
    if (owned) TRACE(call_link_lost, 1);
}

static void cleanup_finish(enum auto_code code, bool repair)
{
    (void)code;
    if (r.op != AT_AUTO_END) TRACE(auto_hangup, r.cleanup.reason, 0, code);
    cleanup_clear();
    // A missing AT result cannot safely be associated with the next request.
    if (repair) drop_hfp();
    else r.at_desync = false;
}

static void cleanup_step(uint64_t now)
{
    if (!r.cleanup.reason) return;
    if (now >= r.op_by) {
        bool inflight = r.op != AT_NONE && r.op != AT_WAIT_ACTIVE;
        cleanup_finish(!inflight && r.call == 1 && !r.sco ? AUTO_SCO : AUTO_TIMEOUT, inflight);
        return;
    }
    if (r.op == AT_AUTO_END) return;
    bool active = hangup_active();
    bool transition = r.cleanup.reason == AUTO_ATA &&
        (answering() || r.op == AT_PROVE) && !r.held && !r.ccwa;
    if (active) {
        if (r.answer_gap_by && now >= r.answer_gap_by) r.cleanup.veto = AUTO_GAP;
        r.answer_gap_by = 0;
        r.cleanup.seen_active = true;
    } else if (transition && !r.cleanup.seen_active && r.call == 0 && !r.setup) {
        if (!r.answer_gap_by) r.answer_gap_by = now + ANSWER_GAP_MS;
        else if (now >= r.answer_gap_by) r.cleanup.veto = AUTO_GAP;
    } else if (!transition || r.answer_gap_by || (r.cleanup.seen_active && !r.call) ||
               r.setup != ESP_HF_CALL_SETUP_STATUS_INCOMING) {
        r.cleanup.veto = AUTO_CHANGED;
    }
    if (r.call == 1) r.cleanup.seen_active = true;
    // Keep this veto even if the live bridge already confirmed ownership.
    // The AG can return OK to a no-op ATA after a handset pickup.
    if (!r.cleanup.veto && r.early_active) r.cleanup.veto = AUTO_EARLY_ACTIVE;
    if (!r.cleanup.veto && !r.sco && r.sco_seen) r.cleanup.veto = AUTO_SCO;
    if (r.op != AT_NONE && r.op != AT_WAIT_ACTIVE) return;
    if (r.cleanup.veto) cleanup_finish(r.cleanup.veto, false);
    else if (active && r.sco && query(AT_AUTO_CHECK, now) != ESP_OK) cleanup_finish(AUTO_SEND, false);
}

static void cleanup_result(esp_hf_at_response_code_t code, uint64_t now)
{
    enum operation op = r.op;
    if (op == AT_NONE || op == AT_WAIT_ACTIVE) return;
    if (now >= r.op_by) { cleanup_finish(AUTO_TIMEOUT, true); return; }
    if (op == AT_AUTO_END) { cleanup_finish(AUTO_OK, false); return; }
    bool ok = code == ESP_HF_AT_RESPONSE_CODE_OK;
    if (op == AT_AUTO_CHECK) {
        enum auto_code veto = submit_chup(false, ok, r.cleanup.idx, r.cleanup.veto);
        if (veto) cleanup_finish(veto, false);
        else {
            TRACE(auto_hangup, r.cleanup.reason, 1, AUTO_OK);
            set_op(AT_AUTO_END);
            r.op_by = now + AT_MS; // Drain CHUP's reply, never retry it.
        }
        return;
    }
    if (op == AT_ANSWER && !ok) { cleanup_finish(AUTO_REJECTED, false); return; }
    if (op == AT_PROVE && (!ok || !matching(ESP_HF_CURRENT_CALL_STATUS_ACTIVE) || r.idx != r.cleanup.idx)) {
        cleanup_finish(AUTO_CHANGED, false);
        return;
    }
    // The pre-CLOSE command's result has been consumed. Never use a cached
    // CLCC to hang up. For pending ATA keep its original indicator deadline.
    set_op(op == AT_ANSWER ? AT_WAIT_ACTIVE : AT_NONE);
    cleanup_step(now);
}
#endif

static void audio_cb(esp_hf_sync_conn_hdl_t sync, esp_hf_audio_buff_t *b, bool bad)
{
#ifdef CONFIG_ROBBY_TRACE
    count_sco(&sco_rx);
#endif
    // BTU never takes the radio mutex or posts audio_data_send back to itself.
    // This critical section protects only the queue and its link snapshot.
    bool queued = false;
    if (b->data_len && !(b->data_len & 1) && b->data_len <= b->buff_size) {
        portENTER_CRITICAL(&sco_guard);
        if (sco_queue.active && sync == sco_queue.sync && sco_queue.count < SCO_QUEUE_DEPTH) {
            sco_queue.packet[(sco_queue.head+sco_queue.count++) % SCO_QUEUE_DEPTH] = (struct sco_packet){
                .buf = b, .sync = sync, .generation = sco_queue.generation, .bad = bad,
            };
            queued = true;
        }
        portEXIT_CRITICAL(&sco_guard);
    }
    if (queued) xTaskNotifyGive(audio_task);
    else esp_hf_client_audio_buff_free(b);
}

static bool audio_send_one(void)
{
    struct sco_packet p = {0};
    portENTER_CRITICAL(&sco_guard);
    if (sco_queue.count) {
        p = sco_queue.packet[sco_queue.head];
        sco_queue.head = (sco_queue.head+1) % SCO_QUEUE_DEPTH;
        --sco_queue.count;
    }
    portEXIT_CRITICAL(&sco_guard);
    if (!p.buf) return false;
    enter();
    esp_hf_audio_buff_t *b = p.buf;
    bool current = r.sco && p.sync == r.sync && p.generation == r.media.generation;
    if (current) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (ready() && r.media.sid) pcm_sco(&r.pcm, b->data, b->data_len, p.bad, now_ms());
        else
#endif
            memset(b->data, 0, b->data_len);
    }
    leave();
    // No application lock across the SDK call. ESP_OK transfers ownership
    // to IDF; a packet already submitted cannot be recalled by mute().
    if (!current || esp_hf_client_audio_data_send(p.sync, b) != ESP_OK) esp_hf_client_audio_buff_free(b);
#ifdef CONFIG_ROBBY_TRACE
    else count_sco(&sco_tx);
#endif
    return true;
}

static void audio_worker(void *arg)
{
    (void)arg;
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        while (audio_send_one()) { }
    }
}

static void hf_cb(esp_hf_client_cb_event_t event, esp_hf_client_cb_param_t *p)
{
    enter();
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    if ((r.fault || !live()) && !reverse_busy(&r.rev) && r.rev_link==REV_LINK_OK) cleanup_arm(now_ms());
#endif
    switch (event) {
    case ESP_HF_CLIENT_PROF_STATE_EVT:
        r.prof = p->prof_stat.state == ESP_HF_INIT_SUCCESS;
        break;
    case ESP_HF_CLIENT_CONNECTION_STATE_EVT:
        if (!r.owns || !same(p->conn_stat.remote_bda, r.owner)) {
            TRACE(hfp, p->conn_stat.state, r.slc, 0);
            if (p->conn_stat.state == ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED ||
                p->conn_stat.state == ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED)
                (void)esp_hf_client_disconnect(p->conn_stat.remote_bda);
            break;
        }
        if (p->conn_stat.state == ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            r.hf_connected = true;
            r.fw_quiet_from = now_ms();
            if (r.cleanup.reason) cleanup_finish(AUTO_NO_HFP, false);
#endif
            r.call = r.setup = r.held = -1;
            r.ccwa = false;
        } else if (p->conn_stat.state == ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            if (!r.slc) ++r.rev_generation;
            r.hf_connected = true;
            if (r.rev_link==REV_LINK_RECONNECT) {
                // IDF may report the fresh +CIND snapshot before SLC_CONNECTED.
                r.rev_link=r.call>=0 && r.setup>=0 && r.held>=0 ? REV_LINK_OK : REV_LINK_CIND;
                r.fw_quiet_from=now_ms();
                TRACE(reverse_repair,4);
            }
#endif
            r.slc = true; r.at_desync = false;
        } else if (p->conn_stat.state == ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            r.hf_connected = false;
            r.fw_suppressed = r.fw_ring_pending = r.fw_idle_notify = false;
#endif
            r.slc = false;
            TRACE(hfp, p->conn_stat.state, r.slc, 1);
            drop_hfp();
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            if (r.rev_link!=REV_LINK_OK) {
                bool first=r.rev_link==REV_LINK_WAIT_IDLE || r.rev_link==REV_LINK_DISCONNECT;
                r.rev_link=REV_LINK_RECONNECT;
                if(first) r.retry_at=r.repair_after;
                TRACE(reverse_repair,3);
            }
#endif
            break;
        }
        TRACE(hfp, p->conn_stat.state, r.slc, 1);
        break;
    case ESP_HF_CLIENT_AUDIO_STATE_EVT: {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        // A late SCO notification must not satisfy the wait retroactively.
        uint64_t now = now_ms();
        if (r.cleanup.reason && now >= r.op_by) cleanup_step(now);
#endif
        bool accepted = r.slc && same(p->audio_stat.remote_bda, r.owner);
        TRACE(sco, p->audio_stat.state, accepted);
        if (!accepted) break;
        bool sco = p->audio_stat.state == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED;
        esp_hf_sync_conn_hdl_t sync = p->audio_stat.sync_conn_handle;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (!sco && r.sco && r.media.sid && r.media.sid==r.rev.sid) r.rev_next_slot=r.pcm.produced;
        if (sco!=r.sco || r.fw_sco_busy!=(p->audio_stat.state!=ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED))
            r.rev_sco_since=now; // Idle and SCO gates are independent of CLCC generation.
        if (sco && r.sco && sync!=r.sync) ++r.rev_veto;
#endif
        if (!sco) mute();
        else if (r.sco && sync != r.sync) {
            if (r.media.sid) fault();
            else mute();
        }
#ifdef CONFIG_ROBBY_RFCOMM_LAB
        uint16_t len = sco ? p->audio_stat.preferred_frame_size : 0;
        bool changed = sco != r.sco || len != rf_link.sco_pkt_len;
        rf_link.sco_pkt_len = len;
#endif
        r.sco = sco;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        r.fw_sco_busy = p->audio_stat.state != ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED;
        if (sco && (r.policy.attempted || r.cleanup.reason)) r.sco_seen = true;
#endif
        r.sync = sync;
        portENTER_CRITICAL(&sco_guard);
        sco_queue.active = sco;
        sco_queue.sync = sync;
        portEXIT_CRITICAL(&sco_guard);
#ifdef CONFIG_ROBBY_RFCOMM_LAB
        if (changed) rf_status();
#else
        reverse_poll(now);
        if (sco && ready() && !r.media.sid && reverse_media(&r.rev) && r.rev.audio_frames)
            reverse_media_start(r.rev.audio_frames);
#endif
        publish();
        break;
    }
    case ESP_HF_CLIENT_CIND_CALL_EVT:
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (r.call != (int)p->call.status) { r.fw_quiet_from = now_ms(); ++r.rev_generation; }
#endif
        r.call = p->call.status;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (r.call == 1 && r.op == AT_ANSWER) r.early_active = true;
#endif
        TRACE(cind, 0, r.call, r.setup, r.held);
        if (!r.call && !r.setup && !r.held) r.ccwa = false;
        state_changed(now_ms());
        break;
    case ESP_HF_CLIENT_CIND_CALL_SETUP_EVT:
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        // A handset pickup can clear callsetup before OK, with call=1 delayed.
        if (r.setup != (int)p->call_setup.status) {
            r.fw_quiet_from=now_ms();
            // DIALING and ALERTING describe the same outgoing episode.
            if (r.setup!=ESP_HF_CALL_SETUP_STATUS_OUTGOING_DIALING ||
                p->call_setup.status!=ESP_HF_CALL_SETUP_STATUS_OUTGOING_ALERTING) ++r.rev_generation;
        }
        if (p->call_setup.status == ESP_HF_CALL_SETUP_STATUS_INCOMING && r.rev.started) r.rev_skip_ring=true;
        r.fw_ring_pending = r.rev_ring_pending = false; // An explicit callsetup report supersedes a bare RING.
        if (r.op == AT_ANSWER && r.setup == ESP_HF_CALL_SETUP_STATUS_INCOMING && !p->call_setup.status)
            r.early_active = true;
#endif
        r.setup = p->call_setup.status;
        TRACE(cind, 1, r.call, r.setup, r.held);
        if (!r.call && !r.setup && !r.held) r.ccwa = false;
        state_changed(now_ms());
        break;
    case ESP_HF_CLIENT_CIND_CALL_HELD_EVT:
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (r.held != (int)p->call_held.status) { r.fw_quiet_from = now_ms(); ++r.rev_generation; }
#endif
        r.held = p->call_held.status;
        TRACE(cind, 2, r.call, r.setup, r.held);
        if (!r.call && !r.setup && !r.held) r.ccwa = false;
        state_changed(now_ms());
        break;
    case ESP_HF_CLIENT_CCWA_EVT:
    case ESP_HF_CLIENT_BTRH_EVT:
#ifdef CONFIG_ROBBY_TRACE
        if (event == ESP_HF_CLIENT_CCWA_EVT) TRACE_EVENT(ccwa);
        else TRACE(btrh, p->btrh.status);
#endif
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        r.fw_quiet_from = now_ms();
        ++r.rev_veto;
        if (r.rev.started) r.rev_skip_ring=true;
        if (r.fw_lease || r.fw_inhibit) r.fw_suppressed = true;
#endif
        r.ccwa = true;
        state_changed(now_ms());
        break;
    case ESP_HF_CLIENT_RING_IND_EVT:
        TRACE_EVENT(ring);
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        r.fw_quiet_from = now_ms();
        ++r.rev_veto;
        r.rev_ring_pending=r.call<=0 && r.setup<=0 && r.held<=0 && !r.ccwa;
        if (r.rev.started) r.rev_skip_ring=true;
        if (r.fw_lease || r.fw_inhibit) {
            r.fw_suppressed = true;
            r.fw_ring_pending = r.call <= 0 && r.setup <= 0 && r.held <= 0 && !r.ccwa;
        }
        if (r.cleanup.reason && (r.cleanup.seen_active || r.answer_gap_by)) r.cleanup.veto = AUTO_CHANGED;
        if (r.op == AT_END_WAIT_SCO || r.op == AT_END_CHECK) r.phone_veto = AUTO_CHANGED;
        if (r.answer_gap_by && !r.cleanup.reason) { policy_link(&r.policy); fault(); }
#else
        if (r.answer_gap_by) fault();
#endif
        break;
    case ESP_HF_CLIENT_CLIP_EVT:
        TRACE_EVENT(clip);
        if (ready() && r.policy.state == CALL_RING && r.policy.token) {
            const char *s = p->clip.number;
            size_t n = 0;
            while (s && n < 64 && s[n] >= ' ' && s[n] <= '~') { r.clip[n] = s[n]; ++n; }
            r.clip[n] = 0;
            publish();
        }
        break;
    case ESP_HF_CLIENT_CLCC_EVT:
        TRACE(clcc, p->clcc.idx, p->clcc.dir, p->clcc.status, p->clcc.mpty);
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (reverse_busy(&r.rev)) {
            reverse_row(&r.rev,p->clcc.idx,p->clcc.dir==ESP_HF_CURRENT_CALL_DIRECTION_OUTGOING,
                p->clcc.mpty==ESP_HF_CURRENT_CALL_MPTY_TYPE_SINGLE,p->clcc.status,p->clcc.number);
            break;
        }
#endif
        if ((ready() && (r.op == AT_CHECK || r.op == AT_ANSWER_CHECK || r.op == AT_PROVE || r.op == AT_END_CHECK))
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            || (r.cleanup.reason && (r.op == AT_PROVE || r.op == AT_AUTO_CHECK))
#endif
        ) {
            if (r.clcc_count < 2) ++r.clcc_count;
            r.idx = p->clcc.idx;
            r.status = p->clcc.status;
            r.single_in = p->clcc.dir == ESP_HF_CURRENT_CALL_DIRECTION_INCOMING &&
                          p->clcc.mpty == ESP_HF_CURRENT_CALL_MPTY_TYPE_SINGLE;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            r.clcc_outgoing = p->clcc.dir != ESP_HF_CURRENT_CALL_DIRECTION_INCOMING;
            r.clcc_conference = p->clcc.mpty != ESP_HF_CURRENT_CALL_MPTY_TYPE_SINGLE;
#endif
        }
        break;
    case ESP_HF_CLIENT_AT_RESPONSE_EVT:
        TRACE(at_response, p->at_response.code,
              p->at_response.code == ESP_HF_AT_RESPONSE_CODE_CME ? (int)p->at_response.cme : -1);
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (reverse_busy(&r.rev)) {
            uint64_t now=now_ms();
            reverse_line_t line=reverse_line(now);
            reverse_result(&r.rev,&line,&reverse_ops,p->at_response.code,now);
            break;
        }
        if (r.rev_link!=REV_LINK_OK) break;
#endif
        at_result(p->at_response.code);
        break;
    default: break;
    }
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    if (event==ESP_HF_CLIENT_CIND_CALL_EVT || event==ESP_HF_CLIENT_CIND_CALL_SETUP_EVT ||
        event==ESP_HF_CLIENT_CIND_CALL_HELD_EVT) {
        if (r.call>0 || r.setup>0 || r.held>0) r.rev_ring_pending=false;
        if (fw_indicators_idle() && !r.rev_ring_pending) r.rev_skip_ring=false;
        if (r.rev_link==REV_LINK_CIND && r.call>=0 && r.setup>=0 && r.held>=0) {
            r.rev_link=REV_LINK_OK;
            TRACE(reverse_repair,5);
        }
    }
    reverse_poll(now_ms());
    cleanup_step(now_ms());
    phone_hangup_step(now_ms());
#endif
    leave();
}

#ifdef CONFIG_ROBBY_RFCOMM_LAB
bool radio_rf_attach(uint32_t handle, const uint8_t *peer, rf_link_state_t *state)
{
    enter();
    bool ok = r.owns && r.slc && !r.at_desync && !r.spp && same(r.owner,peer);
    if (ok) {
        if (!++r.epoch) ++r.epoch;
        r.spp = handle;
        r.fault = r.blocked = false;
        *state = rf_link;
    }
    leave();
    return ok;
}

bool radio_rf_attached(uint32_t handle)
{
    enter();
    bool ok = r.spp == handle && r.slc && r.owns && !r.blocked;
    leave();
    return ok;
}

void radio_rf_detach(uint32_t handle, bool failed)
{
    enter();
    if (r.spp == handle) {
        r.spp = 0;
        rf_keep = false;
        ++rf_keep_generation;
        // A bad byte stream must not stop HFP or flush the SCO silence queue.
        if (failed) TRACE(fault, __LINE__);
    }
    leave();
}

void radio_rf_keep_active(uint32_t handle, bool enabled)
{
    enter();
    if (r.spp == handle) {
        rf_keep = enabled;
        ++rf_keep_generation;
    }
    leave();
}

static void spp_cb(esp_spp_cb_event_t event, esp_spp_cb_param_t *p) { rf_lab_spp_event(event,p); }
#else
static void spp_cb(esp_spp_cb_event_t event, esp_spp_cb_param_t *p) { spp_channel_event(event,p); }

uint32_t radio_attach(uint32_t handle, const uint8_t *peer)
{
    enter();
    bool ok = r.owns && r.slc && !r.at_desync && r.rev_link==REV_LINK_OK && !reverse_busy(&r.rev) &&
              !r.spp && !r.cleanup.reason && r.op == AT_NONE && same(r.owner,peer);
    if (ok) {
        r.rev.high_sid=0;
        r.rev_audio_sid=0;
        r.rev_audio_token=0;
        if (!++r.epoch) ++r.epoch;
        r.spp = handle;
        atomic_store_explicit(&live_spp,handle,memory_order_release);
        r.blocked = r.online = r.fault = false;
    }
    uint32_t epoch = ok ? r.epoch : 0;
    leave();
    return epoch;
}

#endif

static void cancel_pair(void)
{
    if (r.pending && !r.approved) (void)esp_bt_gap_ssp_confirm_reply(r.candidate, false);
    r.pending = r.approved = false;
    r.pair_by = 0;
}

static void gap_cb(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t *p)
{
    enter();
    uint64_t now = now_ms();
    switch (event) {
    case ESP_BT_GAP_CFM_REQ_EVT:
        if (r.owns || !r.pair_by || now >= r.pair_by || r.pending || r.store_owner) {
            (void)esp_bt_gap_ssp_confirm_reply(p->cfm_req.bda, false);
            break;
        }
        memcpy(r.candidate, p->cfm_req.bda, sizeof r.candidate);
        for (unsigned i = 0, x = p->cfm_req.num_val; i < 6; ++i, x /= 10) r.digits[5-i] = x % 10;
        r.pending = true;
        r.code_since = now;
        // Discovery limits new requests, not the time to compare an already displayed code.
        r.pair_by = now + CONFIRM_MS;
        break;
    case ESP_BT_GAP_AUTH_CMPL_EVT:
        if (r.owns && same(r.owner, p->auth_cmpl.bda)) {
            if (p->auth_cmpl.stat != ESP_BT_STATUS_SUCCESS) drop_hfp();
            break;
        }
        if (p->auth_cmpl.stat == ESP_BT_STATUS_SUCCESS) {
            if (!r.owns && r.pending && r.approved && same(r.candidate, p->auth_cmpl.bda) &&
                (p->auth_cmpl.lk_type == ESP_BT_LINK_KEY_AUTHED_COMB_P256 ||
                 p->auth_cmpl.lk_type == ESP_BT_LINK_KEY_AUTHED_COMB_P192)) {
                r.store_owner = true;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
                // First pairing authenticates an ACL opened before this peer was the owner.
                r.fw_acl_open = true;
#endif
            } else (void)esp_bt_gap_remove_bond_device(p->auth_cmpl.bda);
        }
        if (r.pending && same(r.candidate, p->auth_cmpl.bda)) cancel_pair();
        break;
    case ESP_BT_GAP_PIN_REQ_EVT: (void)esp_bt_gap_pin_reply(p->pin_req.bda, false, 0, NULL); break;
    case ESP_BT_GAP_KEY_REQ_EVT: (void)esp_bt_gap_ssp_passkey_reply(p->key_req.bda, false, 0); break;
    case ESP_BT_GAP_ENC_CHG_EVT:
        if (r.owns && same(r.owner, p->enc_chg.bda) && p->enc_chg.enc_mode == ESP_BT_ENC_MODE_OFF) {
#ifdef CONFIG_ROBBY_RFCOMM_LAB
            drop_spp();
#else
            drop_hfp(); // No authenticated bearer on which to prove/send the cleanup.
#endif
        }
        break;
    case ESP_BT_GAP_ACL_CONN_CMPL_STAT_EVT:
        if (r.owns && same(r.owner, p->acl_conn_cmpl_stat.bda) &&
            p->acl_conn_cmpl_stat.stat == ESP_BT_STATUS_SUCCESS) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
            r.fw_acl_open = true;
#elif defined(CONFIG_ROBBY_TRACE)
            acl_sniff = false;
            rf_link.acl_mode = ESP_BT_PM_MD_ACTIVE;
            rf_link.acl_interval = 0;
            rf_status();
#endif
            TRACE(acl_mode, ESP_BT_PM_MD_ACTIVE, 0);
        }
        break;
#ifdef CONFIG_ROBBY_TRACE
    case ESP_BT_GAP_MODE_CHG_EVT:
        if (r.owns && same(r.owner, p->mode_chg.bda)) {
#if defined(CONFIG_ROBBY_RFCOMM_LAB)
            acl_sniff = p->mode_chg.mode == ESP_BT_PM_MD_SNIFF;
#endif
#ifdef CONFIG_ROBBY_RFCOMM_LAB
            if (rf_link.acl_mode != p->mode_chg.mode || rf_link.acl_interval != p->mode_chg.interval) {
                rf_link.acl_mode = p->mode_chg.mode;
                rf_link.acl_interval = p->mode_chg.interval;
                rf_status();
            }
#endif
            TRACE(acl_mode, p->mode_chg.mode, p->mode_chg.interval);
        }
        break;
#endif
    case ESP_BT_GAP_ACL_DISCONN_CMPL_STAT_EVT:
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (((r.owns || r.fw_stopping) && same(r.owner, p->acl_disconn_cmpl_stat.bda)) ||
            (r.store_owner && same(r.candidate, p->acl_disconn_cmpl_stat.bda))) r.fw_acl_open = false;
#endif
        if (r.owns && same(r.owner, p->acl_disconn_cmpl_stat.bda)) {
#if defined(CONFIG_ROBBY_RFCOMM_LAB)
            acl_sniff = false;
#endif
            r.slc = false;
            drop_hfp();
        }
        break;
    default: break;
    }
    leave();
}

static bool trusted_bond(void)
{
    esp_bd_addr_t peers[8];
    int n = 8;
    if (esp_bt_gap_get_bond_device_list(&n, peers) != ESP_OK) return false;
    for (int i = 0; i < n; ++i) if (same(r.owner, peers[i])) return true;
    return false;
}

static void forget(void)
{
    cancel_pair();
    drop_hfp();
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    r.rev_link=REV_LINK_OK;
    r.rev_repair_at=r.rev_disconnect_by=0;
    if (!r.fw_stopping) r.fw_acl_open = false;
#endif
    r.at_desync = true;
    r.store_owner = r.owns = false;
    esp_err_t err = nvs_erase_key(r.nvs, "owner");
    if (err == ESP_OK) err = nvs_commit(r.nvs);
    // Remove the stack's bond as well. A failed reset must not open another pairing window.
    if (trusted_bond()) (void)esp_bt_gap_remove_bond_device(r.owner);
    r.repair_after = (err == ESP_OK || err == ESP_ERR_NVS_NOT_FOUND) ? now_ms() + 1500 : UINT64_MAX;
}

// A digit is one long separator pulse then 1..10 short pulses (10 means zero).
// The six digit slots run once, then the LED is steady while confirmation is allowed.
#ifdef CONFIG_ROBBY_LED
static bool pairing_led(uint64_t elapsed)
{
    unsigned digit = elapsed / 2500, slot = elapsed % 2500;
    if (digit >= 6) return true;
    if (slot < 450) return true;
    if (slot < 650) return false;
    unsigned count = r.digits[digit] ? r.digits[digit] : 10;
    return slot-650 < count*140 && (slot-650)%140 < 70;
}
#endif

#ifndef CONFIG_ROBBY_RFCOMM_LAB
static void reverse_repair(uint64_t now)
{
    if (r.rev_link!=REV_LINK_WAIT_IDLE && r.rev_link!=REV_LINK_DISCONNECT) return;
    if (r.rev_link==REV_LINK_DISCONNECT && r.rev_disconnect_by && now>=r.rev_disconnect_by) {
        r.rev_disconnect_by=0;
        TRACE(reverse_repair,6); // Still wait for the real DISCONNECTED; never connect over this SLC.
    }
    if (reverse_busy(&r.rev) || !r.slc || !r.owns || !r.prof || !fw_indicators_idle() || r.sco || r.fw_sco_busy ||
        r.rev_skip_ring || r.rev_ring_pending || r.fw_ring_pending || now<r.fw_quiet_from+1000 ||
        now<r.rev_sco_since+1000) return;
    if (r.spp) { radio_channel_revoke(r.spp); return; } // Worker closes SPP before the HFP request.
    if (r.rev_link==REV_LINK_DISCONNECT && now<r.rev_repair_at) return;
    if (!trusted_bond()) return;
    (void)esp_hf_client_disconnect(r.owner);
    r.rev_link=REV_LINK_DISCONNECT;
    r.rev_disconnect_by=now+2000;
    r.rev_repair_at=now+8000;
    TRACE(reverse_repair,2);
}
#endif

void radio_tick(uint64_t now)
{
    enter();
    if (r.store_owner) {
        r.store_owner = false;
        memcpy(r.owner, r.candidate, sizeof r.owner);
        r.owns = trusted_bond() && nvs_set_blob(r.nvs, "owner", r.owner, sizeof r.owner) == ESP_OK &&
                 nvs_commit(r.nvs) == ESP_OK;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (!r.owns) r.fw_acl_open = false;
#endif
        if (!r.owns) (void)esp_bt_gap_remove_bond_device(r.candidate);
    }
    if (r.pair_by && now >= r.pair_by) cancel_pair();
    bool low = !gpio_get_level(BOOT_PIN);
    if (low != r.raw_low) { r.raw_low = low; r.raw_since = now; }
    if (low != r.was_low && now-r.raw_since >= 30) {
        r.was_low = low;
        if (low) { r.pressed = now; r.long_done = false; }
        else if (!r.long_done && now-r.pressed < 1000 && now >= r.repair_after) {
#ifdef CONFIG_ROBBY_LED
            if (r.pending && !r.approved && r.pressed >= r.code_since+15000 && now < r.pair_by)
                r.approved = esp_bt_gap_ssp_confirm_reply(r.candidate, true) == ESP_OK;
            else if (!r.pending && !r.owns && !r.store_owner) r.pair_by = now + PAIR_MS;
#endif
        }
    }
    if (r.was_low && !r.long_done && now-r.pressed >= 5000) { r.long_done = true; forget(); }
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    if (r.fw_stopping) { leave(); return; }
    reverse_poll(now);
    reverse_repair(now);
    if (r.fw_idle_notify && ready() && !r.fw_lease && !reverse_busy(&r.rev) && fw_quiet(now)) {
        r.fw_idle_notify = false;
        publish();
    }
    cleanup_step(now);
    phone_hangup_step(now);
    if (r.op == AT_END && !ready() && now >= r.op_by) drop_hfp();
#endif
    bool discover = !r.owns && r.pair_by && !r.pending;
    bool connect = r.owns || discover;
    if (discover != r.discoverable || connect != r.connectable) {
        if (esp_bt_gap_set_scan_mode(connect ? ESP_BT_CONNECTABLE : ESP_BT_NON_CONNECTABLE,
            discover ? ESP_BT_GENERAL_DISCOVERABLE : ESP_BT_NON_DISCOVERABLE) == ESP_OK) {
            r.discoverable = discover;
            r.connectable = connect;
        }
    }
#ifdef CONFIG_ROBBY_LED
    gpio_set_level(LED_PIN, r.pending ? pairing_led(now-r.code_since) : discover ? (now % 800 < 400) : ready());
#endif
    if (!r.slc && r.owns && r.prof && now >= r.repair_after && now >= r.retry_at
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        && (r.rev_link==REV_LINK_OK || r.rev_link==REV_LINK_RECONNECT)
#endif
        ) {
        r.retry_at = now + 8000;
        if (trusted_bond()) (void)esp_hf_client_connect(r.owner);
    }
    if (ready()) (void)op_expired(now);
#if defined(CONFIG_ROBBY_RFCOMM_LAB)
    bool wake = acl_wake_due(now);
#endif
    leave();
#if defined(CONFIG_ROBBY_RFCOMM_LAB)
    if (wake && !acl_btu_post(acl_wake_on_btu)) {
        atomic_store_explicit(&acl_wake_pending, false, memory_order_release);
        TRACE(acl_wake, -1);
    }
#endif
}

void radio_init(void)
{
    lock = xSemaphoreCreateMutex();
    configASSERT(lock);
    ESP_ERROR_CHECK(xTaskCreate(audio_worker, "robby_sco", 3072, NULL, tskIDLE_PRIORITY+3, &audio_task) == pdPASS
                    ? ESP_OK : ESP_ERR_NO_MEM);
    r.call = r.setup = r.held = -1;
    gpio_config_t boot = {.pin_bit_mask = 1ULL << BOOT_PIN, .mode = GPIO_MODE_INPUT, .pull_up_en = GPIO_PULLUP_ENABLE};
    ESP_ERROR_CHECK(gpio_config(&boot));
#ifdef CONFIG_ROBBY_LED
    gpio_config_t led = {.pin_bit_mask = 1ULL << LED_PIN, .mode = GPIO_MODE_OUTPUT};
    ESP_ERROR_CHECK(gpio_config(&led));
#endif
    ESP_ERROR_CHECK(nvs_open("robby_bt", NVS_READWRITE, &r.nvs));
    size_t n = sizeof r.owner;
    bool has_owner = nvs_get_blob(r.nvs, "owner", r.owner, &n) == ESP_OK && n == sizeof r.owner;
    ESP_ERROR_CHECK(esp_bt_controller_mem_release(ESP_BT_MODE_BLE));
    esp_bt_controller_config_t cfg = BT_CONTROLLER_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_bt_controller_init(&cfg));
    ESP_ERROR_CHECK(esp_bt_controller_enable(ESP_BT_MODE_CLASSIC_BT));
    esp_bluedroid_config_t blue = BT_BLUEDROID_INIT_CONFIG_DEFAULT();
    blue.ssp_en = true;
    ESP_ERROR_CHECK(esp_bluedroid_init_with_cfg(&blue));
    ESP_ERROR_CHECK(esp_bluedroid_enable());
    r.owns = has_owner && trusted_bond();
    ESP_ERROR_CHECK(esp_bt_gap_register_callback(gap_cb));
    ESP_ERROR_CHECK(esp_bt_gap_set_device_name("Robby Module"));
    const esp_bt_cod_t cod = {.major = ESP_BT_COD_MAJOR_DEV_AV, .minor = 1,
                              .service = ESP_BT_COD_SRVC_AUDIO | ESP_BT_COD_SRVC_TELEPHONY};
    ESP_ERROR_CHECK(esp_bt_gap_set_cod(cod, ESP_BT_SET_COD_ALL));
    esp_bt_io_cap_t io = ESP_BT_IO_CAP_IO;
    ESP_ERROR_CHECK(esp_bt_gap_set_security_param(ESP_BT_SP_IOCAP_MODE, &io, sizeof io));
    esp_bt_pin_code_t unused = {0};
    ESP_ERROR_CHECK(esp_bt_gap_set_pin(ESP_BT_PIN_TYPE_VARIABLE, 0, unused));
    ESP_ERROR_CHECK(esp_bt_gap_set_scan_mode(r.owns ? ESP_BT_CONNECTABLE : ESP_BT_NON_CONNECTABLE, ESP_BT_NON_DISCOVERABLE));
    r.connectable = r.owns;
    ESP_ERROR_CHECK(esp_hf_client_register_callback(hf_cb));
#ifndef ROBBY_OTA_NO_HFP
    ESP_ERROR_CHECK(esp_hf_client_init());
    ESP_ERROR_CHECK(esp_hf_client_register_audio_data_callback(audio_cb));
#else
    (void)audio_cb; // The fixture starts the controller/SPP, but never initializes HFP.
#endif
    ESP_ERROR_CHECK(esp_spp_register_callback(spp_cb));
    esp_spp_cfg_t spp = BT_SPP_DEFAULT_CONFIG();
    spp.mode = ESP_SPP_MODE_CB; // The IDF default is VFS; setup uses DATA_IND and esp_spp_write.
    ESP_ERROR_CHECK(esp_spp_enhanced_init(&spp));
}

uint32_t radio_peer(void)
{
    enter(); uint32_t epoch = r.slc && r.spp && !r.blocked ? r.epoch : 0; leave(); return epoch;
}

bool radio_online(uint32_t epoch)
{
    enter();
    bool ok = r.epoch == epoch && r.spp && r.slc && !r.fault && !r.blocked && !r.at_desync;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    ok = ok && live() && !r.fw_stopping;
#endif
    if (ok) {
        r.online = true;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        r.early_active = r.sco_seen = false;
        fw_reconcile_episode();
#endif
        r.head = r.count = 0;
        r.last_audio_sid = r.last_audio_token = 0;
        set_op(AT_NONE);
        r.answer_gap_by = 0;
        mute();
        policy_link(&r.policy);
        policy_state(&r.policy, observed(now_ms()));
        const uint8_t connected = 1;
        enqueue(W_HFP, 0, &connected, 1);
        publish();
    }
    leave();
    return ok;
}

void radio_down(uint32_t epoch)
{
    enter();
    if (r.epoch == epoch && (r.spp || r.online)) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        radio_channel_revoke(r.spp);
        uint64_t now = now_ms();
        if (!reverse_busy(&r.rev) && r.rev_link==REV_LINK_OK) cleanup_arm(now);
#endif
        r.online = false;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        r.fw_idle_notify = false;
#endif
        r.head = r.count = 0;
        r.last_audio_sid = r.last_audio_token = 0;
        policy_link(&r.policy);
        mute();
        r.spp = 0;
        r.blocked = true;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
        if (reverse_busy(&r.rev) || r.rev_link!=REV_LINK_OK) reverse_poll(now);
        else if (r.cleanup.reason) cleanup_step(now);
        else if (r.op != AT_END) {
            if (r.op != AT_NONE && r.op != AT_END_WAIT_SCO) r.at_desync = true;
            set_op(AT_NONE);
            r.answer_gap_by = 0;
            if (r.slc && r.at_desync) drop_hfp();
        }
#else
        if (r.op != AT_NONE) r.at_desync = true;
        set_op(AT_NONE);
        r.answer_gap_by = 0;
#endif
    }
    leave();
}

bool radio_healthy(uint32_t epoch)
{
    enter(); bool alive = r.epoch == epoch && ready(); leave(); return alive;
}

bool radio_record(uint32_t epoch, radio_record_t *out)
{
    enter();
    bool ok = r.epoch == epoch && ready() && r.count;
    if (ok) { *out = r.out[r.head]; r.head = (r.head+1) % OUT_COUNT; --r.count; }
    leave();
    return ok;
}

bool radio_has_record(uint32_t epoch)
{
    enter(); bool pending = r.epoch == epoch && ready() && r.count; leave(); return pending;
}

#ifndef CONFIG_ROBBY_RFCOMM_LAB
static bool reverse_control_late(uint64_t arrived)
{
    const reverse_t *d=&r.rev;
    if (!d->sid) return false;
    return (d->at && arrived>=d->at_by) || (d->gap_by && arrived>=d->gap_by) ||
        (d->sco_by && arrived>=d->sco_by) || (!d->saw_sco && d->first_sco_by && arrived>=d->first_sco_by) ||
        (d->started && !d->active && arrived>=d->at0+REVERSE_ANSWER_MS);
}

bool radio_reverse_command(uint32_t epoch,const wire_frame_t *f,uint64_t arrived)
{
    enter();
    bool ok=false;
    if (r.epoch!=epoch || !ready() || !wire_outgoing_sid(f->sid)) goto done;
    uint64_t now=now_ms();
    if (f->type!=W_DIAL && reverse_control_late(arrived)) reverse_poll(now);
    reverse_line_t line=reverse_line(now);
    if (f->type==W_DIAL) {
        ok=reverse_dial(&r.rev,&line,&reverse_ops,f->sid,f->body,f->len,now);
    } else if (f->type==W_DIAL_CANCEL) {
        // A timely stop is recorded before servicing deadlines; effects use the live clock.
        ok=reverse_cancel(&r.rev,&line,&reverse_ops,f->sid,now);
    } else if (f->sid<=r.rev.high_sid) {
        uint32_t token=f->sid==r.rev.sid ? r.rev.token : 0;
        ok=true;
        switch (f->type) {
        case W_HANGUP:
            token=wire_get(f->body,4);
            if(!reverse_hangup(&r.rev,&line,&reverse_ops,f->sid,token,now)) reply(false,f->type,f->sid,token);
            break;
        case W_AUDIO_START: {
            bool allowed=token && r.sco && reverse_media(&r.rev) && !r.media.sid &&
                f->sid!=r.rev_audio_sid && f->body[0]==1 && (f->body[1]==1 || f->body[1]==2);
            if(allowed) {
                mute();
                r.rev_next_slot=0;
                r.rev.audio_frames=f->body[1];
                reverse_media_start(f->body[1]);
                r.rev_audio_sid=f->sid; r.rev_audio_token=token;
            }
            reply(allowed,f->type,f->sid,token);
            break;
        }
        case W_AUDIO_STOP:
            if (f->sid==r.rev_audio_sid) token=r.rev_audio_token;
            if (f->sid==r.rev.sid) r.rev.audio_frames=0;
            if (r.media.sid==f->sid) mute();
            reply(token!=0,f->type,f->sid,token);
            break;
        default: ok=false; break;
        }
    }
done:
    leave();
    return ok;
}
#endif

void radio_command(uint32_t epoch, const wire_frame_t *f, uint64_t now)
{
    enter();
    TRACE(cmd, f->type, (uint16_t)f->sid,
          f->len != 4 || (uint32_t)wire_get(f->body, 4) == r.policy.token);
    if (r.epoch != epoch || !ready() || f->type == W_PING) goto done;
    uint32_t token = f->len == 4 ? (uint32_t)wire_get(f->body, 4) : r.policy.token;
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    if ((r.fw_lease || r.fw_inhibit || r.fw_suppressed || reverse_busy(&r.rev) || r.rev_skip_ring ||
         r.rev_link!=REV_LINK_OK) &&
        (f->type == W_CHECK || f->type == W_ANSWER || f->type == W_HANGUP ||
         f->type == W_AUDIO_START || f->type == W_AUDIO_STOP)) {
        reply(false, f->type, f->sid, f->len == 4 ? token : 0);
        goto done;
    }
#endif
    bool ok = false;
    switch (f->type) {
#ifndef CONFIG_ROBBY_RFCOMM_LAB
    case W_HANGUP:
        if (r.op != AT_NONE) {
            phone_hangup_error(f->sid, token, AUTO_PHONE_HANGUP);
        } else {
            r.sid = f->sid; r.token = token;
            r.phone_veto = AUTO_OK;
            set_op(AT_END_WAIT_SCO);
            r.op_by = now + AT_MS;
            phone_hangup_step(now_ms());
        }
        goto done;
#endif
    case W_CHECK:
    case W_ANSWER:
        if (r.op != AT_NONE) {
            // A duplicate during ATA cannot honestly receive error(answer).
            fault();
            goto done;
        }
        r.sid = f->sid; r.token = token;
        if (f->type == W_CHECK && token && token == r.policy.token && r.policy.state == CALL_RING &&
            !r.policy.checked_sid && !r.policy.attempted && f->sid > r.policy.high_sid) {
            if (query(AT_CHECK, now) == ESP_OK) goto done;
        } else if (f->type == W_ANSWER) {
            if (policy_can_answer(&r.policy, f->sid, token, r.policy.idx, now)) {
                if (query(AT_ANSWER_CHECK, now) == ESP_OK) goto done;
                r.policy.answer_by = 0;
            } else if (r.policy.attempted && f->sid == r.policy.checked_sid) { fault(); goto done; }
        }
        break;
    case W_AUDIO_START:
        if (f->len == 2 && f->body[0] == 1 && (f->body[1] == 1 || f->body[1] == 2) &&
            r.sco && policy_can_end(&r.policy, f->sid, token, r.policy.idx) &&
            r.op == AT_NONE && !r.media.sid && f->sid != r.last_audio_sid) {
            mute();
            r.media.sid = r.last_audio_sid = f->sid;
            r.media.frames = f->body[1];
            r.pcm.paired = r.media.frames == 2;
            r.last_audio_token = token;
            ok = true;
        }
        break;
    case W_AUDIO_STOP:
        if (f->sid == r.last_audio_sid || f->sid == r.policy.owner) {
            if (r.media.sid == f->sid) mute();
            if (f->sid == r.last_audio_sid) token = r.last_audio_token;
            ok = true;
        } else token = 0;
        break;
    default: goto done;
    }
    reply(ok, f->type, f->sid, token);
done:
    leave();
}

media_t radio_media(uint32_t epoch)
{
    enter(); media_t m = r.epoch == epoch && ready() ? r.media : (media_t){0}; leave(); return m;
}

unsigned radio_pcm_out(uint32_t epoch, media_t m, unsigned frames, uint32_t *slot, uint8_t out[][WIRE_PCM])
{
    enter();
    unsigned n = m.sid && m.generation == r.media.generation && r.epoch == epoch && ready()
        ? pcm_take(&r.pcm, frames, slot, out, now_ms()) : 0;
    leave();
    return n;
}

void radio_pcm_in(uint32_t epoch, media_t m, uint32_t slot, const uint8_t in[WIRE_PCM])
{
    enter();
    if (m.sid && m.generation == r.media.generation && r.epoch == epoch && ready()) pcm_put(&r.pcm, slot, in);
    leave();
}

#ifdef CONFIG_ROBBY_TRACE
bool radio_pcm_counts(uint32_t generation, radio_playout_t *out)
{
    enter();
    bool ok = r.media.sid && r.media.generation == generation && ready();
    if (ok) *out = (radio_playout_t){r.pcm.silence,r.pcm.resyncs,r.pcm.late,r.pcm.overflow,r.pcm.trims};
    leave();
    return ok;
}
#endif
