#include "spp_channel.h"
#include "channel.h"
#include "firmware_update.h"
#include "radio.h"
#include "trace.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <stdatomic.h>
#include <string.h>

// One sentinel cell in this SPSC ring; 16 usable BTC events.
#define IN_CAP (16 + 1)

typedef struct {
    esp_spp_cb_event_t kind;
    esp_spp_status_t status;
    uint32_t handle;
    uint64_t at;
    unsigned len;
    bool cong;
    union { esp_bd_addr_t peer; uint8_t bytes[ESP_SPP_MAX_MTU]; } data;
} spp_event_t;

// One producer (BTC), one consumer (app_main). No radio lock or parsing in BTC.
static spp_event_t events[IN_CAP];
static _Atomic unsigned rd, wr;
static _Atomic uint32_t lost;
static TaskHandle_t worker;
static struct {
    uint32_t handle, epoch, closing;
    const uint8_t *pending_data;
    size_t pending_len;
    bool cong, finish_handed, hfp_handed, call_handed, query_pending, proof, switch_done;
    uint64_t arrived_us;
    enum wire_type tx_line;
#ifdef CONFIG_ROBBY_TRACE
    uint32_t rx, tx, sw, sb, sco_rx, sco_tx, generation;
    unsigned ota_peak;
    radio_playout_t playout;
    uint64_t report;
#endif
} link;
static channel_t channel;
static fw_update_t *update;
static fw_boot_t *boot;
static void (*restart_device)(void);
static fw_restart_t restart_plan;
static bool reboot_started;

static uint64_t micros(void) { return (uint64_t)esp_timer_get_time(); }
static uint64_t millis(void) { return micros()/1000; }
void spp_channel_init(void) { worker = xTaskGetCurrentTaskHandle(); }

void spp_channel_firmware(fw_update_t *f, fw_boot_t *b, void (*restart)(void))
{
    update = f;
    boot = b;
    restart_device = restart;
    radio_fw_inhibit(!b->bridge);
}

bool spp_firmware_alive(void)
{
    return link.handle && link.finish_handed && channel.state == CH_READY && channel_live_at(&channel,millis()) &&
        !atomic_load_explicit(&lost,memory_order_acquire) && radio_healthy(link.epoch);
}

bool spp_firmware_acquire(void) { return radio_fw_acquire(link.epoch); }

void spp_channel_event(esp_spp_cb_event_t kind, const esp_spp_cb_param_t *p)
{
    uint64_t at=micros();
    uint32_t handle;
    switch (kind) {
    case ESP_SPP_INIT_EVT: handle=0; break;
    case ESP_SPP_SRV_OPEN_EVT: handle=p->srv_open.handle; break;
    case ESP_SPP_CLOSE_EVT:
        handle=p->close.handle;
        if (handle) radio_channel_revoke(handle);
        break;
    case ESP_SPP_DATA_IND_EVT: handle=p->data_ind.handle; break;
    case ESP_SPP_WRITE_EVT: handle=p->write.handle; break;
    case ESP_SPP_CONG_EVT: handle=p->cong.handle; break;
    default: return;
    }
    unsigned i=atomic_load_explicit(&wr,memory_order_relaxed), next=(i+1)%IN_CAP;
    if (next==atomic_load_explicit(&rd,memory_order_acquire) ||
        (kind==ESP_SPP_DATA_IND_EVT && p->data_ind.len>sizeof events[0].data.bytes)) {
        radio_channel_revoke(0); // Loss of ordering will close this transport.
        atomic_store_explicit(&lost,handle?handle:UINT32_MAX,memory_order_release);
        xTaskNotifyGive(worker);
        return;
    }
    spp_event_t *e=&events[i];
    e->kind=kind; e->handle=handle; e->at=at;
    switch (kind) {
    case ESP_SPP_INIT_EVT: e->status=p->init.status; break;
    case ESP_SPP_SRV_OPEN_EVT:
        e->status=p->srv_open.status;
        memcpy(e->data.peer,p->srv_open.rem_bda,sizeof e->data.peer);
        break;
    case ESP_SPP_CLOSE_EVT: e->status=p->close.status; break;
    case ESP_SPP_DATA_IND_EVT:
        e->status=p->data_ind.status; e->len=p->data_ind.len;
        memcpy(e->data.bytes,p->data_ind.data,e->len);
        break;
    case ESP_SPP_WRITE_EVT:
        e->status=p->write.status; e->cong=p->write.cong;
        e->len=p->write.len < 0 ? 0u : (unsigned)p->write.len;
        break;
    case ESP_SPP_CONG_EVT: e->status=p->cong.status; e->cong=p->cong.cong; break;
    default: break;
    }
    atomic_store_explicit(&wr,next,memory_order_release);
    xTaskNotifyGive(worker);
}

static void nonce(void *ctx, uint8_t out[32])
{
    (void)ctx;
    // Bluetooth is already active (owner SLC), enabling RF entropy on ESP32.
    esp_fill_random(out,32);
}
static bool send(void *ctx, const uint8_t *bytes, size_t n)
{
    (void)ctx;
    if (n > ESP_SPP_MAX_MTU || link.pending_len) return false;
    link.pending_data=bytes;
    link.pending_len=n;
    return true;
}
static bool online(void *ctx) { (void)ctx; return radio_online(link.epoch); }
static void command(void *ctx, const wire_frame_t *frame, uint64_t now)
{
    (void)ctx;
    if (wire_firmware(frame->type)) {
        if (!update || !spp_firmware_alive()) { channel.reject_command = true; return; }
        if (frame->type == W_FW_QUERY) {
            if (!link.call_handed || link.query_pending || update->queried) {
                channel.reject_command = true; return;
            }
            link.query_pending = link.proof = true;
        } else if (!fw_request(update,frame,link.arrived_us)) channel.reject_command = true;
        return;
    }
    if (wire_reverse(frame->type) || wire_outgoing_sid(frame->sid)) {
        if (!channel.ota || !update || !update->informed || !spp_firmware_alive() ||
            !radio_reverse_command(link.epoch,frame,now)) channel.reject_command=true;
        return;
    }
    if (frame->type == W_PING && boot && !boot->proved && spp_firmware_alive()) link.proof = true;
    radio_command(link.epoch,frame,now);
}
static bool line(void *ctx, channel_line_t *out)
{
    (void)ctx;
    radio_record_t msg;
    if (radio_record(link.epoch,&msg)) {
        out->type=msg.type; out->sid=msg.sid; out->len=msg.len;
        memcpy(out->body,msg.body,msg.len);
        return true;
    }
    if (!channel.ota || !update || !update->out.type) return false;
    out->type=update->out.type; out->sid=0; out->len=update->out.len;
    memcpy(out->body,update->out.body,out->len);
    update->out_staged=true;
    return true;
}
static bool has_line(void *ctx)
{
    (void)ctx;
    return radio_has_record(link.epoch) || (channel.ota && update && update->out.type);
}
static channel_media_t media(void *ctx)
{
    (void)ctx;
    media_t m=radio_media(link.epoch);
    return (channel_media_t){m.sid,m.generation,m.frames};
}
static unsigned take(void *ctx, channel_media_t m, unsigned frames, uint32_t *slot, uint8_t out[][WIRE_PCM])
{
    (void)ctx;
    return radio_pcm_out(link.epoch,(media_t){.sid=m.sid,.generation=m.generation,.frames=m.frames},frames,slot,out);
}
static void play(void *ctx, channel_media_t m, uint32_t slot, const uint8_t in[WIRE_PCM])
{
    (void)ctx;
    radio_pcm_in(link.epoch,(media_t){.sid=m.sid,.generation=m.generation,.frames=m.frames},slot,in);
}
static void closed(void *ctx, enum channel_close reason)
{
    (void)ctx;
    if (update) fw_reset(update);
    radio_down(link.epoch);
    if (reason != CH_PEER) {
        link.closing=link.handle;
        (void)esp_spp_disconnect(link.handle);
    }
    link.handle=0;
    link.pending_data=NULL;
    link.pending_len=0;
    link.cong=link.finish_handed=link.hfp_handed=link.call_handed=false;
    link.query_pending=link.proof=link.switch_done=false;
    link.tx_line=0;
#ifdef CONFIG_ROBBY_TRACE
    link.report=0;
    link.ota_peak=0;
#endif
}
static const channel_ops_t ops={nonce,send,online,command,line,has_line,media,take,play,closed};

static void consume(const spp_event_t *e, bool overflow)
{
    switch (e->kind) {
    case ESP_SPP_INIT_EVT:
        if (e->status!=ESP_SPP_SUCCESS || esp_spp_start_srv(ESP_SPP_SEC_AUTHENTICATE|ESP_SPP_SEC_ENCRYPT,
                ESP_SPP_ROLE_SLAVE,0,"Robby setup")!=ESP_OK) TRACE(fault,__LINE__);
        return;
    case ESP_SPP_SRV_OPEN_EVT: {
        uint32_t epoch=0;
        if (!overflow && e->status==ESP_SPP_SUCCESS && !link.handle && !reboot_started &&
            !(update && update->switch_at) && !(boot && boot->restart_at))
            epoch=radio_attach(e->handle,e->data.peer);
        TRACE(spp_open,e->status,epoch!=0);
        if (epoch) {
            link.handle=e->handle; link.epoch=epoch;
            channel_open(&channel,&ops,NULL,e->at/1000);
        } else if (e->status==ESP_SPP_SUCCESS) (void)esp_spp_disconnect(e->handle);
        return;
    }
    case ESP_SPP_CLOSE_EVT:
        TRACE(spp_close,e->status,(e->handle==link.handle || e->handle==link.closing));
        if (e->handle==link.closing) link.closing=0;
        if (e->handle==link.handle) channel_close(&channel,CH_PEER);
        return;
    default: break;
    }
    if (!link.handle || link.handle!=e->handle) return;
    if (e->kind==ESP_SPP_WRITE_EVT) {
        link.cong=e->cong;
        channel_written(&channel,e->status==ESP_SPP_SUCCESS,e->len,e->at/1000);
        if (link.handle && update && (link.tx_line == W_FW_INFO || link.tx_line == W_FW_STATUS)) {
            fw_completed(update,e->at);
            if (update->switch_at && link.tx_line == W_FW_STATUS && !update->out.type) link.switch_done = true;
        }
        link.tx_line=0;
        return;
    }
    if (e->status!=ESP_SPP_SUCCESS) { channel_close(&channel,CH_WRITE_ERROR); return; }
    switch (e->kind) {
    case ESP_SPP_DATA_IND_EVT:
        link.arrived_us=e->at;
        channel_feed(&channel,e->data.bytes,e->len,e->at/1000);
        break;
    case ESP_SPP_CONG_EVT: link.cong=e->cong; break;
    default: break;
    }
}

#ifdef CONFIG_ROBBY_TRACE
static void report(uint64_t now)
{
    if (!channel.media.sid) { link.report=0; return; }
    uint32_t rx,tx;
    radio_sco_counts(&rx,&tx);
    radio_playout_t playout;
    if (!radio_pcm_counts(channel.media.generation,&playout)) return;
    if (!link.report || link.generation!=channel.media.generation) {
        link.generation=channel.media.generation;
    } else {
        if (now < link.report) return;
        TRACE(audio_stats,channel.rx_audio-link.rx,channel.tx_audio-link.tx,
            channel.skip_win-link.sw,channel.skip_busy-link.sb,playout.silence-link.playout.silence,rx-link.sco_rx,tx-link.sco_tx);
        TRACE(audio_peak,channel.peak_window,channel.peak_write);
        channel_report_rtt(&channel);
        TRACE(audio_playout,playout.resyncs-link.playout.resyncs,playout.late-link.playout.late,
            playout.overflow-link.playout.overflow,playout.trims-link.playout.trims);
    }
    link.report=now+1000;
    link.rx=channel.rx_audio; link.tx=channel.tx_audio;
    link.sw=channel.skip_win; link.sb=channel.skip_busy;
    link.playout=playout; link.sco_rx=rx; link.sco_tx=tx;
    channel.peak_window=channel.depth; channel.peak_write=0;
}
#endif

static void stop_profiles(void)
{
    if (link.handle) channel_close(&channel,CH_LOCAL); // Posts SPP disconnect, does not await CLOSE.
    radio_fw_disconnect();
    fw_boot_profiles_stopped(boot);
}

static bool profiles_open(void) { return link.closing || radio_fw_links_open(); }

static void poll_restart(void)
{
    if (!boot || !update) return;
    if (!reboot_started) {
        if (boot->restart_at) {
            fw_restart_plan(&restart_plan,boot->restart_at,0,FW_RESTART_LINK_WAIT_US);
            reboot_started=true;
        } else if (update->switch_at) {
            uint64_t grace=update->selected==FW_SELECTED_TARGET ? 1000000 : 0;
            fw_restart_plan(&restart_plan,update->switch_at,grace,grace+FW_RESTART_LINK_WAIT_US);
            reboot_started=true;
        }
    }
    const fw_restart_effects_t fx={stop_profiles,profiles_open,restart_device};
    fw_restart_poll(&restart_plan,micros(),!link.handle || link.switch_done,&fx);
}

static void poll_boot(bool allow_proof)
{
    if (!boot) return;
    bool bridge=boot->bridge;
    bool proof=allow_proof && link.proof;
    fw_boot_poll(boot,proof,update->current.size != 0);
    if (allow_proof) fw_boot_recover(boot);
    if (proof) link.proof=false;
    if (bridge!=boot->bridge) radio_fw_inhibit(!boot->bridge);
    if (allow_proof && link.query_pending) {
        link.query_pending=false;
        if (!boot->proved || !spp_firmware_alive() || !fw_query(update))
            channel_close(&channel,CH_PROTOCOL);
    }
}

static void submitted(enum wire_type type)
{
    uint64_t now=micros();
    if (channel.state==CH_READY && !link.finish_handed) link.finish_handed=true;
    if (type==W_HFP) link.hfp_handed=true;
    if (type==W_CALL && link.hfp_handed) link.call_handed=true;
    if (update && (type==W_FW_INFO || type==W_FW_STATUS)) {
        bool idle_notify=type==W_FW_STATUS && update->out.body[5]==FW_CALL_BUSY;
        fw_submitted(update,now);
        if (idle_notify) radio_fw_notify_idle(link.epoch);
    }
}

void spp_channel_step(void)
{
    uint32_t dropped=atomic_exchange_explicit(&lost,0,memory_order_acq_rel);
    if (dropped) {
        if (link.handle) channel_close(&channel,CH_RX_OVERFLOW);
        if (dropped!=UINT32_MAX && dropped!=link.closing) (void)esp_spp_disconnect(dropped);
    }
    unsigned end=atomic_load_explicit(&wr,memory_order_acquire);
#ifdef CONFIG_ROBBY_TRACE
    unsigned depth=(end+IN_CAP-atomic_load_explicit(&rd,memory_order_relaxed))%IN_CAP;
    if (update && (update->active || channel.ota) && depth>link.ota_peak) {
        link.ota_peak=depth;
        TRACE(ota_queue,depth);
    }
#endif
    for (unsigned count=0;count<IN_CAP;++count) {
        unsigned i=atomic_load_explicit(&rd,memory_order_relaxed);
        if (i==end || atomic_load_explicit(&lost,memory_order_acquire)) break;
        if (link.handle && link.epoch!=radio_peer()) channel_close(&channel,CH_LOCAL);
        consume(&events[i],dropped!=0);
        // Scrub copied SETUP data before giving BTC the cell back.
        if (events[i].kind==ESP_SPP_DATA_IND_EVT) memset(events[i].data.bytes,0,events[i].len);
        atomic_store_explicit(&rd,(i+1)%IN_CAP,memory_order_release);
    }
    if (link.handle && (link.epoch!=radio_peer() || (channel.state==CH_READY && !radio_healthy(link.epoch))))
        channel_close(&channel,CH_LOCAL);
    bool pending=atomic_load_explicit(&wr,memory_order_acquire)!=atomic_load_explicit(&rd,memory_order_relaxed) ||
        atomic_load_explicit(&lost,memory_order_acquire);
    poll_boot(!pending);
    poll_restart();
    if (!pending && update && !reboot_started) fw_step(update);
    poll_restart();
    if (link.handle && update && (update->close_now || (update->close_at && micros()>=update->close_at)))
        channel_close(&channel,CH_PROTOCOL);
    if (link.handle && update && update->out_by && micros()>=update->out_by)
        channel_close(&channel,CH_WRITE_TIMEOUT);
    if (!link.handle || pending || restart_plan.stopped) return;
    uint64_t now=millis();
    channel_step(&channel,now,!link.cong);
#ifndef CONFIG_ROBBY_TRACE
    (void)now;
#endif
    // Crypto may have yielded to BTC. Recheck the event queue before handing
    // off the one committed record; process any newer CONG/CLOSE first.
    if (link.pending_len && !link.cong && link.epoch==radio_peer() &&
        atomic_load_explicit(&wr,memory_order_acquire)==atomic_load_explicit(&rd,memory_order_relaxed) &&
        !atomic_load_explicit(&lost,memory_order_acquire)) {
        size_t len=link.pending_len;
        link.pending_len=0;
#ifdef CONFIG_ROBBY_TRACE
        channel_dispatched(&channel,millis());
#endif
        if (esp_spp_write(link.handle,len,(uint8_t *)link.pending_data)!=ESP_OK)
            channel_written(&channel,false,0,millis());
        else {
            link.tx_line=channel.tx_line;
            channel.tx_line=0;
            submitted(link.tx_line);
        }
    }
#ifdef CONFIG_ROBBY_TRACE
    report(now);
#endif
}
