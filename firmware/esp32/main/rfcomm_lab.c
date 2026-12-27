#include "rfcomm_lab.h"
#include <string.h>

#define NO_ECHO UINT32_MAX
#define ECHO_MS 100u
#define LAG_MS 30000u
#define DATA_HEAD 24u

bool rf_record_size(uint8_t type, uint16_t len)
{
    switch (type) {
    case RF_RUN: return len == 16;
    case RF_ACK: return len == 8;
    case RF_DATA: return len >= RF_MIN_RECORD-REC_HEADER && len <= RF_MAX_RECORD-REC_HEADER;
    case RF_STOP: return len == 2;
    case RF_STATE: return len == 10;
    case RF_STATS: return len == 52;
    case RF_ECHO: return len == 6;
    default: return false;
    }
}

bool rf_params_read(const uint8_t *b, rf_params_t *p)
{
    *p = (rf_params_t){.mode=b[5],.run=rec_u16(b+6),.period=rec_u16(b+8),
                       .a_size=rec_u16(b+10),.m_size=rec_u16(b+12),.window=b[14],.flags=b[15]};
    return !memcmp(b,"RBYL",4) && b[4]==1 && p->run && p->period>=10 && p->period<=1000 &&
           p->a_size>=RF_MIN_RECORD && p->a_size<=RF_MAX_RECORD &&
           p->m_size>=RF_MIN_RECORD && p->m_size<=RF_MAX_RECORD &&
           p->window>=1 && p->window<=16 && !(p->flags & ~RF_KEEP_ACTIVE);
}

void rf_begin(rf_run_t *r, const rf_params_t *p, uint32_t now)
{
    // The lag deque is empty; old entries need not be cleared.
    memset(r,0,offsetof(rf_run_t,lag));
    r->p = *p;
    r->start = r->next_slot = r->sent_at = r->echo_at = now;
}

static bool reached(uint32_t now, uint32_t due) { return now - due <= INT32_MAX; }

bool rf_slot(rf_run_t *r, uint32_t now, bool busy)
{
    if (!reached(now,r->next_slot)) return false;
    uint32_t missed = (now-r->next_slot)/r->p.period;
    r->next_slot += (missed+1)*r->p.period;
    // Earlier deadlines cannot be replayed. A worker that did not run was busy.
    r->skip_busy += missed;
    if (busy) ++r->skip_busy;
    else if (r->tx_seq-r->tx_acked >= r->p.window) ++r->skip_win;
    else return true;
    return false;
}

bool rf_echo_due(const rf_run_t *r, uint32_t now)
{
    return r->rx_next != r->rx_echoed && now-r->sent_at >= ECHO_MS && now-r->echo_at >= ECHO_MS;
}

void rf_sent(rf_run_t *r, uint8_t type, uint32_t now)
{
    if (type==RF_DATA) {
        ++r->tx_seq;
        uint32_t inflight=r->tx_seq-r->tx_acked;
        if (inflight>r->inflight_max) r->inflight_max=inflight;
        r->sent_at=now;
    } else if (type==RF_ECHO) r->echo_at=now;
    r->rx_echoed=r->rx_next;
}

static void sample(rf_hist_t *h, uint32_t ms)
{
    // Upper bounds (0, 5, 10, ...); saturate before adding to avoid overflow.
    ++h->hist[ms>=1000? 200 : (ms+4)/5];
    ++h->n;
}

unsigned rf_percentile(const rf_hist_t *h, unsigned p)
{
    if (!h->n) return 0;
    uint32_t rank=((uint64_t)h->n*p+99)/100, sum=0;
    for (unsigned i=0;i<201;++i) {
        sum+=h->hist[i];
        if (sum>=rank) return i*5;
    }
    return 1000;
}

static bool qd_sample(rf_run_t *r, uint32_t now, uint32_t peer)
{
    const uint32_t offset=now-peer;
    if (r->records==1) r->lag_ref=offset;
    // Remove arbitrary clock skew before interpreting the modular delta.
    const int32_t lag=(int32_t)(offset-r->lag_ref);
    // Keep an exact rolling minimum: only newer samples that might become
    // minima survive in this bounded, timestamped monotonic deque.
    while (r->lag_n && now-r->lag[r->lag_head].at>=LAG_MS) {
        r->lag_head=(r->lag_head+1)%RF_QD_CAP;
        --r->lag_n;
    }
    while (r->lag_n && r->lag[(r->lag_head+r->lag_n-1)%RF_QD_CAP].lag>=lag) --r->lag_n;
    if (r->lag_n==RF_QD_CAP) return false; // Traffic exceeds the negotiated pacing bound.
    r->lag[(r->lag_head+r->lag_n++)%RF_QD_CAP]=(rf_lag_t){now,lag};
    sample(&r->qd,(uint32_t)((int64_t)lag-r->lag[r->lag_head].lag));
    return true;
}

bool rf_rx(rf_run_t *r, uint8_t type, const uint8_t *b, uint16_t len, uint32_t now)
{
    if (rec_u16(b)!=r->p.run) return true;
    if (type==RF_ECHO) {
        uint32_t e=rec_u32(b+2);
        if (e<r->tx_seq && e>=r->tx_acked) r->tx_acked=e+1;
        return true;
    }
    if (type!=RF_DATA) return false;
    // The envelope can be valid but the record can disagree with the RUN.
    // Count one error for the record; keep reading the ordered stream.
    uint32_t seq=rec_u32(b+4), t=rec_u32(b+8), e=rec_u32(b+12);
    bool bad=len+REC_HEADER!=r->p.a_size || rec_u16(b+2) || rec_u16(b+22) || seq!=r->rx_next ||
             seq==NO_ECHO || (e!=NO_ECHO && e>=r->tx_seq);
    for (unsigned i=0;!bad && i<len-DATA_HEAD;++i) bad=b[DATA_HEAD+i]!=(uint8_t)(seq+i);
    r->bad+=bad;
    if (r->records && now-r->last_rx>r->gap_max) r->gap_max=now-r->last_rx;
    ++r->records;
    r->bytes+=len+REC_HEADER;
    r->last_rx=now;
    if (seq>=r->rx_next && seq!=NO_ECHO) {
        r->rx_next=seq+1;
        r->rx_echo_t=t;
        r->rx_echo_at=now;
    }
    if (e<r->tx_seq) {
        if (e>=r->tx_acked) r->tx_acked=e+1;
        if (e>=r->rtt_acked) {
            r->rtt_acked=e+1;
            uint32_t age=now-rec_u32(b+16);
            uint32_t hold=rec_u16(b+20);
            uint32_t rtt=age>hold? age-hold : 0;
            if (rtt>r->rtt_max) r->rtt_max=rtt;
            sample(&r->rtt,rtt);
        }
    }
    return qd_sample(r,now,t);
}

size_t rf_ack(uint8_t *out, uint16_t run, uint8_t status, bool sco, uint16_t len, uint8_t mode)
{
    uint8_t b[8]={0,0,status,sco,0,0,mode,1};
    rec_put_u16(b,run);
    rec_put_u16(b+4,len);
    return rec_put(out,RF_MAX_RECORD,RF_ACK,b,sizeof b);
}

static uint16_t u16_sat(uint32_t ms) { return ms>UINT16_MAX? UINT16_MAX : ms; }

size_t rf_data(uint8_t *out, const rf_run_t *r, uint32_t now)
{
    uint8_t *b=out+REC_HEADER;
    uint16_t len=r->p.m_size-REC_HEADER;
    rec_put_u16(b,r->p.run);
    rec_put_u16(b+2,0);
    rec_put_u32(b+4,r->tx_seq);
    rec_put_u32(b+8,now);
    rec_put_u32(b+12,r->rx_next? r->rx_next-1 : NO_ECHO);
    rec_put_u32(b+16,r->rx_next? r->rx_echo_t : 0);
    rec_put_u16(b+20,r->rx_next? u16_sat(now-r->rx_echo_at) : 0);
    rec_put_u16(b+22,0);
    for (unsigned i=0;i<len-DATA_HEAD;++i) b[DATA_HEAD+i]=(uint8_t)(r->tx_seq+i);
    return rec_put(out,RF_MAX_RECORD,RF_DATA,b,len);
}

size_t rf_echo(uint8_t *out, const rf_run_t *r)
{
    uint8_t b[6];
    rec_put_u16(b,r->p.run);
    rec_put_u32(b+2,r->rx_next-1);
    return rec_put(out,RF_MAX_RECORD,RF_ECHO,b,sizeof b);
}

size_t rf_stats(uint8_t *out, const rf_run_t *r, uint32_t now, uint32_t sco_rx, uint32_t sco_tx)
{
    uint8_t b[52]={0,0,1,0};
    rec_put_u16(b,r->p.run);
    rec_put_u32(b+4,now-r->start);
    rec_put_u32(b+8,r->tx_seq);
    rec_put_u32(b+12,r->skip_win);
    rec_put_u32(b+16,r->skip_busy);
    rec_put_u32(b+20,r->records);
    rec_put_u32(b+24,r->bytes);
    rec_put_u32(b+28,r->gap_max);
    rec_put_u16(b+32,rf_percentile(&r->qd,95));
    rec_put_u16(b+34,rf_percentile(&r->qd,99));
    rec_put_u16(b+36,rf_percentile(&r->rtt,50));
    rec_put_u16(b+38,rf_percentile(&r->rtt,95));
    rec_put_u16(b+40,rf_percentile(&r->rtt,99));
    rec_put_u16(b+42,u16_sat(r->rtt_max));
    rec_put_u32(b+44,sco_rx);
    rec_put_u32(b+48,sco_tx);
    return rec_put(out,RF_MAX_RECORD,RF_STATS,b,sizeof b);
}

#if defined(ESP_PLATFORM) || defined(RF_HOST_TRANSPORT)
#ifdef ESP_PLATFORM
#include "esp_heap_caps.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#endif
#include "radio.h"
#include "trace.h"
#include <stdatomic.h>

enum { IN_CAP=16, CTRL_CAP=16, STATE_CAP=12 };
typedef struct {
    esp_spp_cb_event_t kind;
    esp_spp_status_t status;
    uint32_t handle, at;
    uint16_t len;
    bool cong;
    union { esp_bd_addr_t peer; uint8_t bytes[ESP_SPP_MAX_MTU]; } data;
} spp_event_t;
static spp_event_t input[IN_CAP];
// BTC is the sole producer; app_main is the sole consumer of SPP events.
static _Atomic unsigned rd, wr;
static _Atomic uint32_t dropped_handle;
static _Atomic bool state_overflow;
static QueueHandle_t states;
static TaskHandle_t worker;

typedef struct { uint8_t bytes[REC_HEADER+52]; uint16_t len; bool starts; } control_t;
static struct {
    uint32_t handle, closing, by_state, by_report, write_at, rx0, tx0, stop_at, stop_rx, stop_tx;
    uint16_t highest, writing_len;
    bool busy, cong, active, pacing, stopping, starts, state_due, measure_write;
    rf_link_state_t link;
    uint8_t rx[RF_MAX_RECORD-REC_HEADER], tx[RF_MAX_RECORD];
    rec_reader_t reader;
    rf_run_t run;
    control_t ctrl[CTRL_CAP];
    unsigned head, count;
} lab;

static uint32_t millis(void) { return (uint32_t)(esp_timer_get_time()/1000); }

void rf_lab_init(void)
{
    worker=xTaskGetCurrentTaskHandle();
    states=xQueueCreate(STATE_CAP,sizeof(rf_link_state_t));
    ESP_ERROR_CHECK(states? ESP_OK : ESP_ERR_NO_MEM);
    lab.reader=(rec_reader_t){.check=rf_record_size,.body=lab.rx,.capacity=sizeof lab.rx};
}

void rf_lab_state_changed(rf_link_state_t state)
{
    if (xQueueSend(states,&state,0)!=pdTRUE) atomic_store_explicit(&state_overflow,true,memory_order_release);
    xTaskNotifyGive(worker);
}

void rf_lab_spp_event(esp_spp_cb_event_t kind, const esp_spp_cb_param_t *p)
{
    uint32_t handle;
    switch (kind) {
    case ESP_SPP_INIT_EVT: handle=0; break;
    case ESP_SPP_SRV_OPEN_EVT: handle=p->srv_open.handle; break;
    case ESP_SPP_CLOSE_EVT: handle=p->close.handle; break;
    case ESP_SPP_DATA_IND_EVT: handle=p->data_ind.handle; break;
    case ESP_SPP_WRITE_EVT: handle=p->write.handle; break;
    case ESP_SPP_CONG_EVT: handle=p->cong.handle; break;
    default: return;
    }
    unsigned pos=atomic_load_explicit(&wr,memory_order_relaxed), next=(pos+1)%IN_CAP;
    if (next==atomic_load_explicit(&rd,memory_order_acquire) ||
        (kind==ESP_SPP_DATA_IND_EVT && p->data_ind.len>sizeof input[0].data.bytes)) {
        atomic_store_explicit(&dropped_handle,handle? handle : UINT32_MAX,memory_order_release);
        xTaskNotifyGive(worker);
        return;
    }
    spp_event_t *e=&input[pos];
    e->kind=kind;
    e->handle=handle;
    e->at=millis();
    switch (kind) {
    case ESP_SPP_INIT_EVT: e->status=p->init.status; break;
    case ESP_SPP_SRV_OPEN_EVT:
        e->status=p->srv_open.status;
        memcpy(e->data.peer,p->srv_open.rem_bda,sizeof e->data.peer);
        break;
    case ESP_SPP_CLOSE_EVT: e->status=p->close.status; break;
    case ESP_SPP_DATA_IND_EVT:
        e->status=p->data_ind.status;
        e->len=p->data_ind.len;
        if (e->len) memcpy(e->data.bytes,p->data_ind.data,e->len);
        break;
    case ESP_SPP_WRITE_EVT:
        e->status=p->write.status;
        e->len=p->write.len>=0 && p->write.len<=UINT16_MAX? p->write.len : 0;
        e->cong=p->write.cong;
        break;
    case ESP_SPP_CONG_EVT: e->status=p->cong.status; e->cong=p->cong.cong; break;
    default: break;
    }
    atomic_store_explicit(&wr,next,memory_order_release);
    xTaskNotifyGive(worker);
}

static void report(uint32_t rx, uint32_t tx)
{
    const rf_run_t *r=&lab.run;
    TRACE(rf_tx,r->p.run,r->tx_seq,r->skip_win,r->skip_busy,r->inflight_max,r->write_max,r->write_fail);
    TRACE(rf_rx,r->p.run,r->records,r->bytes,r->bad,r->gap_max,rf_percentile(&r->qd,95),rf_percentile(&r->qd,99));
    TRACE(rf_rtt,r->p.run,r->rtt.n,rf_percentile(&r->rtt,50),rf_percentile(&r->rtt,95),rf_percentile(&r->rtt,99),r->rtt_max);
    TRACE(rf_sco,r->p.run,rx-lab.rx0,tx-lab.tx0,esp_get_minimum_free_heap_size());
}

static void close_link(bool local)
{
    uint32_t h=lab.handle;
    if (!h) return;
    bool interrupted=lab.active || lab.stopping;
    if (interrupted) {
        uint32_t rx,tx;
        radio_sco_counts(&rx,&tx);
        report(rx,tx);
    }
    radio_rf_detach(h,local || interrupted);
    lab.active=lab.stopping=lab.pacing=lab.busy=lab.cong=lab.state_due=false;
    lab.head=lab.count=0;
    lab.handle=0;
    rec_reset(&lab.reader);
    if (local) {
        lab.closing=h;
        (void)esp_spp_disconnect(h);
    }
}

static control_t *control(void)
{
    if (lab.count==CTRL_CAP) { close_link(true); return NULL; }
    control_t *c=&lab.ctrl[(lab.head+lab.count++)%CTRL_CAP];
    c->starts=false;
    return c;
}

static size_t state_record(uint8_t *out, size_t capacity)
{
    uint8_t b[10]={lab.link.sco,lab.link.acl_mode};
    rec_put_u16(b+2,lab.link.acl_interval);
    rec_put_u16(b+4,lab.link.sco_pkt_len);
    rec_put_u32(b+6,esp_get_minimum_free_heap_size());
    return rec_put(out,capacity,RF_STATE,b,sizeof b);
}

static void send_state(void)
{
    control_t *c=control();
    if (c) c->len=state_record(c->bytes,sizeof c->bytes);
}

static void drain_states(void)
{
    rf_link_state_t s;
    unsigned changed=uxQueueMessagesWaiting(states);
    while (changed-- && lab.handle && xQueueReceive(states,&s,0)==pdTRUE) {
        lab.link=s;
        send_state();
    }
}

static void finish_stop(void)
{
    if (lab.busy || !lab.stopping) return;
    control_t *c=control();
    if (!c) return;
    report(lab.stop_rx,lab.stop_tx);
    c->len=rf_stats(c->bytes,&lab.run,lab.stop_at,lab.stop_rx-lab.rx0,lab.stop_tx-lab.tx0);
    lab.stopping=false;
}

static bool consume(rec_view_t v, uint32_t at)
{
    switch (v.type) {
    case RF_RUN: {
        rf_params_t p;
        bool valid=rf_params_read(v.body,&p) && p.run>lab.highest;
        if (valid) lab.highest=p.run;
        unsigned status=valid? ((lab.active || lab.stopping)? 2 : 0) : 1;
        control_t *c=control();
        if (!c) return false;
        c->len=rf_ack(c->bytes,p.run,status,lab.link.sco,lab.link.sco_pkt_len,lab.link.acl_mode);
        c->starts=!status;
        if (!status) {
            rf_begin(&lab.run,&p,at);
            radio_sco_counts(&lab.rx0,&lab.tx0);
            lab.active=true;
            lab.by_report=at+1000;
            radio_rf_keep_active(lab.handle,(p.flags & RF_KEEP_ACTIVE)!=0);
            TRACE(rf_run,p.run,p.mode,p.period,p.a_size,p.m_size,p.window);
        }
        return true;
    }
    case RF_STOP:
        if (lab.active && rec_u16(v.body)==lab.run.p.run) {
            lab.active=lab.pacing=false;
            lab.stopping=true;
            lab.stop_at=at;
            radio_sco_counts(&lab.stop_rx,&lab.stop_tx);
            radio_rf_keep_active(lab.handle,false);
            finish_stop();
        }
        return true;
    case RF_ECHO:
    case RF_DATA:
        return !lab.active || rf_rx(&lab.run,v.type,v.body,v.len,at);
    default: return false; // Known envelope, wrong direction for this stage.
    }
}

static void handle_event(const spp_event_t *e)
{
    switch (e->kind) {
    case ESP_SPP_INIT_EVT:
        if (e->status!=ESP_SPP_SUCCESS || esp_spp_start_srv(ESP_SPP_SEC_AUTHENTICATE | ESP_SPP_SEC_ENCRYPT,
            ESP_SPP_ROLE_SLAVE,0,"Robby setup")!=ESP_OK) TRACE(fault,__LINE__);
        return;
    case ESP_SPP_SRV_OPEN_EVT: {
        bool ok=false;
        if (e->status==ESP_SPP_SUCCESS && !lab.handle) {
            xQueueReset(states);
            ok=radio_rf_attach(e->handle,e->data.peer,&lab.link);
        }
        TRACE(spp_open,e->status,ok);
        if (ok) {
            lab.handle=e->handle;
            lab.highest=0;
            lab.by_state=e->at+1000;
            send_state();
        } else if (e->status==ESP_SPP_SUCCESS) (void)esp_spp_disconnect(e->handle);
        return;
    }
    case ESP_SPP_CLOSE_EVT:
        TRACE(spp_close,e->status,e->handle==lab.handle || e->handle==lab.closing);
        if (e->handle==lab.closing) lab.closing=0;
        if (e->handle==lab.handle) close_link(false);
        return;
    default: break;
    }
    if (!lab.handle || e->handle!=lab.handle) return;
    if (e->kind==ESP_SPP_CONG_EVT) {
        if (e->status==ESP_SPP_SUCCESS) lab.cong=e->cong;
        else close_link(true);
    } else if (e->kind==ESP_SPP_WRITE_EVT) {
        if (!lab.busy) return;
        lab.busy=false;
        lab.cong=e->cong;
        if (lab.measure_write && (lab.active || lab.stopping)) {
            uint32_t elapsed=e->at-lab.write_at;
            if (elapsed>lab.run.write_max) lab.run.write_max=elapsed;
        }
        if (e->status!=ESP_SPP_SUCCESS || e->len!=lab.writing_len) {
            ++lab.run.write_fail;
            close_link(true);
        } else {
            if (lab.starts && lab.active && rec_u16(lab.tx+REC_HEADER)==lab.run.p.run) {
                lab.pacing=true;
                lab.run.next_slot=lab.run.sent_at=lab.run.echo_at=e->at;
            }
            finish_stop();
        }
    } else if (e->kind==ESP_SPP_DATA_IND_EVT) {
        const uint8_t *p=e->data.bytes;
        size_t n=e->len;
        if (e->status!=ESP_SPP_SUCCESS) { close_link(true); return; }
        drain_states(); // A pending HFP/GAP update must also be reflected in ACK.
        while (n && lab.handle) {
            rec_view_t v;
            rec_result_t result=rec_feed(&lab.reader,&p,&n,&v);
            if (result==REC_ERROR || (result==REC_RECORD && !consume(v,e->at))) close_link(true);
        }
    }
}

static void send_record(uint32_t now)
{
    bool data_slot=lab.pacing && rf_slot(&lab.run,now,lab.busy || lab.cong || lab.count);
    if (lab.busy || lab.cong) return;
    size_t n;
    lab.starts=false;
    if (lab.count) {
        control_t *c=&lab.ctrl[lab.head];
        lab.head=(lab.head+1)%CTRL_CAP;
        --lab.count;
        n=c->len;
        lab.starts=c->starts;
        memcpy(lab.tx,c->bytes,n);
    } else if (data_slot) n=rf_data(lab.tx,&lab.run,now);
    else if (lab.pacing && rf_echo_due(&lab.run,now)) n=rf_echo(lab.tx,&lab.run);
    else if (lab.state_due) {
        lab.state_due=false;
        n=state_record(lab.tx,sizeof lab.tx);
    } else return;

    lab.write_at=now;
    lab.measure_write=lab.active || lab.stopping;
    lab.writing_len=n;
    if (esp_spp_write(lab.handle,n,lab.tx)!=ESP_OK) {
        ++lab.run.write_fail;
        close_link(true);
        return;
    }
    lab.busy=true;
    if (lab.tx[1]==RF_DATA || lab.tx[1]==RF_ECHO) rf_sent(&lab.run,lab.tx[1],now);
}

void rf_lab_step(void)
{
    // Drain in BTC delivery order. If bytes were lost, discard rather than
    // interpreting a suffix of the broken stream as a new record.
    unsigned pos=atomic_load_explicit(&rd,memory_order_relaxed);
    unsigned tail=atomic_load_explicit(&wr,memory_order_acquire);
    uint32_t overflow=atomic_exchange_explicit(&dropped_handle,0,memory_order_acq_rel);
    if (atomic_exchange_explicit(&state_overflow,false,memory_order_acq_rel)) close_link(true);
    if (overflow) {
        uint32_t h=lab.handle;
        close_link(true);
        if (overflow!=h && overflow!=UINT32_MAX) (void)esp_spp_disconnect(overflow);
    }
    while (pos!=tail) {
        const spp_event_t *e=&input[pos];
        if (!overflow || e->kind==ESP_SPP_CLOSE_EVT || e->kind==ESP_SPP_INIT_EVT) handle_event(e);
        else if (e->kind==ESP_SPP_SRV_OPEN_EVT && e->status==ESP_SPP_SUCCESS) (void)esp_spp_disconnect(e->handle);
        pos=(pos+1)%IN_CAP;
        atomic_store_explicit(&rd,pos,memory_order_release);
    }
    if (lab.handle && !radio_rf_attached(lab.handle)) close_link(true);
    if (lab.handle) {
        drain_states();
        uint32_t now=millis();
        if (lab.handle && reached(now,lab.by_state)) {
            lab.by_state=now+1000;
            // A periodic snapshot must not steal an aligned DATA slot.
            lab.state_due=true;
        }
        if (lab.active && reached(now,lab.by_report)) {
            uint32_t rx,tx;
            radio_sco_counts(&rx,&tx);
            lab.by_report=now+1000;
            report(rx,tx);
        }
        // Prefer a newly queued CONG/CLOSE/STOP to submitting another write.
        if (lab.handle && tail==atomic_load_explicit(&wr,memory_order_acquire) &&
            !atomic_load_explicit(&dropped_handle,memory_order_acquire)) send_record(now);
    }
    (void)ulTaskNotifyTake(pdTRUE,pdMS_TO_TICKS(2));
}
#endif
