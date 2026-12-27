// Exercise the real transport pump with the IDF SPP event structs and a fake clock.
#define RF_HOST_TRANSPORT
#include "rfcomm_lab.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

#define pdTRUE 1
#define pdMS_TO_TICKS(t) (t)
#undef ESP_ERROR_CHECK
#define ESP_ERROR_CHECK(e) assert((e)==ESP_OK)
typedef void *TaskHandle_t;
typedef void *QueueHandle_t;
static rf_link_state_t q[12];
static unsigned qn, writes, disconnects, starts;
static uint32_t clock_now, handle;
static bool keep, failing, outstanding;
static uint8_t wire[RF_MAX_RECORD];
static unsigned wire_n;
static rf_link_state_t initial;
static QueueHandle_t xQueueCreate(unsigned cap, size_t size) { assert(cap==12 && size==sizeof *q); return q; }
static void xQueueReset(QueueHandle_t s) { assert(s==q); qn=0; }
static unsigned uxQueueMessagesWaiting(QueueHandle_t s) { assert(s==q); return qn; }
static int xQueueSend(QueueHandle_t s, const rf_link_state_t *v, unsigned timeout)
{
    assert(s==q && !timeout);
    if (qn==12) return 0;
    q[qn++]=*v;
    return pdTRUE;
}
static int xQueueReceive(QueueHandle_t s, rf_link_state_t *v, unsigned timeout)
{
    assert(s==q && !timeout && qn);
    *v=q[0]; memmove(q,q+1,--qn*sizeof *q);
    return pdTRUE;
}
static TaskHandle_t xTaskGetCurrentTaskHandle(void) { return &clock_now; }
static void xTaskNotifyGive(TaskHandle_t h) { assert(h==&clock_now); }
static unsigned ulTaskNotifyTake(unsigned clear, unsigned t) { assert(clear && t==2); return 0; }
int64_t esp_timer_get_time(void) { return (int64_t)clock_now*1000; }
static uint32_t esp_get_minimum_free_heap_size(void) { return 80000; }
void radio_sco_counts(uint32_t *rx, uint32_t *tx) { *rx=clock_now/8; *tx=clock_now/8; }
bool radio_rf_attach(uint32_t h, const uint8_t *peer, rf_link_state_t *state)
{
    if (handle || peer[0]!=1) return false;
    handle=h; *state=initial; return true;
}
bool radio_rf_attached(uint32_t h) { return handle==h; }
void radio_rf_detach(uint32_t h, bool fail) { assert(handle==h); handle=0; keep=false; failing=fail; }
void radio_rf_keep_active(uint32_t h, bool enabled) { assert(handle==h); keep=enabled; }
esp_err_t esp_spp_start_srv(esp_spp_sec_t sec, esp_spp_role_t role, uint8_t scn, const char *name)
{
    assert(sec==(ESP_SPP_SEC_AUTHENTICATE|ESP_SPP_SEC_ENCRYPT) && role==ESP_SPP_ROLE_SLAVE && scn==0 && name);
    ++starts; return ESP_OK;
}
esp_err_t esp_spp_disconnect(uint32_t h) { assert(h); ++disconnects; return ESP_OK; }
esp_err_t esp_spp_write(uint32_t h, int n, uint8_t *data)
{
    assert(h==handle && !outstanding && n>0 && n<=RF_MAX_RECORD);
    outstanding=true; ++writes; wire_n=n; memcpy(wire,data,n);
    return ESP_OK;
}

#include "../main/rfcomm_lab.c"
#include "../main/trace.c"

static void step(uint32_t at) { clock_now=at; rf_lab_step(); }
static void open_link(uint32_t h, uint8_t owner)
{
    esp_spp_cb_param_t p={.srv_open={.status=ESP_SPP_SUCCESS,.handle=h,.rem_bda={owner}}};
    rf_lab_spp_event(ESP_SPP_SRV_OPEN_EVT,&p);
}
static void complete(bool cong, int adjust)
{
    assert(outstanding);
    esp_spp_cb_param_t p={.write={.status=ESP_SPP_SUCCESS,.handle=handle,.len=(int)wire_n+adjust,.cong=cong}};
    outstanding=false;
    rf_lab_spp_event(ESP_SPP_WRITE_EVT,&p);
}
static void receive(uint8_t *data, size_t n)
{
    esp_spp_cb_param_t p={.data_ind={.status=ESP_SPP_SUCCESS,.handle=handle,.len=n,.data=data}};
    rf_lab_spp_event(ESP_SPP_DATA_IND_EVT,&p);
}

int main(void)
{
    rf_lab_init();
    esp_spp_cb_param_t init={.init={.status=ESP_SPP_SUCCESS}};
    rf_lab_spp_event(ESP_SPP_INIT_EVT,&init);
    assert(!starts);
    open_link(8,0);
    assert(!disconnects && !writes);
    step(1);
    assert(starts==1 && disconnects==1 && !handle);
    open_link(9,1);
    step(2);
    assert(handle==9 && writes==1 && wire[1]==RF_STATE);
    complete(true,0);
    step(3);

    uint8_t run[]={0xa5,0x71,0,16,'R','B','Y','L',1,7,0,1,0,20,0,40,0,40,8,2};
    receive(run,sizeof run);
    step(9000); // No eight-second setup deadline, even when congested.
    assert(writes==1 && !keep && handle==9);
    esp_spp_cb_param_t resume={.cong={.status=ESP_SPP_SUCCESS,.handle=9,.cong=false}};
    rf_lab_spp_event(ESP_SPP_CONG_EVT,&resume);
    step(9001);
    assert(wire[1]==RF_ACK && wire[6]==1);
    complete(false,0);
    step(9002);
    assert(wire[1]==RF_STATE); // Periodic STATE deferred during congestion.
    complete(false,0);
    run[11]=2; run[19]=1;
    rf_lab_state_changed((rf_link_state_t){.sco=true,.acl_mode=2,.acl_interval=96,.sco_pkt_len=120});
    receive(run,sizeof run);
    memset(run,0,sizeof run); // BTC must have copied the bytes before it returned.
    step(9003);
    assert(keep && wire[1]==RF_STATE && wire[4]==1 && wire[5]==2 && rec_u16(wire+8)==120);
    complete(false,0);
    step(9004);
    assert(wire[1]==RF_ACK && wire[6]==0 && wire[7]==1 && rec_u16(wire+8)==120);
    unsigned n=writes;
    step(9100);
    assert(writes==n); // Never queue a second write before WRITE_EVT.
    complete(false,0);
    step(9101);
    assert(wire[1]==RF_DATA && rec_u16(wire+4)==2 && rec_u32(wire+8)==0);
    uint8_t stop[]={0xa5,0x74,0,2,0,2};
    receive(stop,sizeof stop);
    step(9102);
    assert(!keep && wire[1]==RF_DATA && writes==n+1);
    complete(false,0);
    step(9103);
    assert(wire[1]==RF_STATS && wire_n==56 && rec_u16(wire+4)==2 && rec_u32(wire+12)==1);
    complete(false,-1); // Partial write breaks the stream.
    step(9104);
    assert(failing && !handle && disconnects==2);
    open_link(11,1);
    step(9105);
    assert(handle==11);
    uint8_t bad[]={0x52};
    receive(bad,sizeof bad);
    step(9106);
    assert(!handle && disconnects==3);
    trace_drain();
    puts("RFCOMM transport: deferred BTC, owner gate, congestion, ACK/STOP, short write and bad marker passed");
}
