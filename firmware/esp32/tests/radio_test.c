#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "esp_err.h"

typedef int nvs_handle_t;
typedef bool *SemaphoreHandle_t;
typedef void *TaskHandle_t;
typedef struct { uint64_t pin_bit_mask; int mode, pull_up_en; } gpio_config_t;
typedef struct { int unused; } esp_bt_controller_config_t;
#define GPIO_NUM_0 0
#define GPIO_NUM_2 2
#define CONFIG_ROBBY_LED 1
#define GPIO_MODE_OUTPUT 2
#define GPIO_MODE_INPUT 1
#define GPIO_PULLUP_ENABLE 1
#define NVS_READWRITE 1
#define ESP_ERR_NVS_NOT_FOUND ESP_ERR_NOT_FOUND
#define ESP_BT_MODE_BLE 1
#define ESP_BT_MODE_CLASSIC_BT 2
#define BT_CONTROLLER_INIT_CONFIG_DEFAULT() {0}
#define portMAX_DELAY UINT32_MAX
#define pdTRUE 1
#define xTaskGetCurrentTaskHandle() (&notifications)
#define esp_fill_random(out,n) memset(out,1,n)
#define pdPASS 1
#define tskIDLE_PRIORITY 0
#define configASSERT assert
#undef ESP_ERROR_CHECK
#define ESP_ERROR_CHECK(expr) assert((expr) == ESP_OK)

static uint64_t fake_ms;
static bool locked, in_btc, btu_rx, in_critical;
typedef bool portMUX_TYPE;
#define portMUX_INITIALIZER_UNLOCKED false
#define portENTER_CRITICAL(p) do { assert(!in_critical && !*(p)); *(p)=in_critical=true; } while (0)
#define portEXIT_CRITICAL(p) do { assert(in_critical && *(p)); *(p)=in_critical=false; } while (0)
static unsigned notifications;
static int64_t esp_timer_get_time(void) { return (int64_t)fake_ms * 1000; }
static SemaphoreHandle_t xSemaphoreCreateMutex(void) { return &locked; }
static bool xSemaphoreTake(SemaphoreHandle_t mutex, uint32_t wait)
{
    assert(!in_btc);
    if (*mutex) { assert(wait == 0); return false; }
    return *mutex = true;
}
static void xSemaphoreGive(SemaphoreHandle_t mutex) { assert(*mutex); *mutex = false; }
static int xTaskCreate(void (*worker)(void *), const char *name, int stack, void *arg, int priority, TaskHandle_t *task)
{
    assert(worker);
    *task = &notifications;
    return pdPASS;
}
static uint32_t ulTaskNotifyTake(int clear, uint32_t wait) { return 0; }
static void xTaskNotifyGive(TaskHandle_t task) { assert(task && !in_critical && (!locked || btu_rx)); ++notifications; }
#define gpio_config(config) ((void)(config), ESP_OK)
static bool button_down, led_on;
static unsigned accepted, declined;
#define gpio_get_level(pin) (!button_down)
#define gpio_set_level(pin, level) (led_on = (level))
#define nvs_open(name, mode, handle) ESP_OK
#define nvs_get_blob(handle, key, value, len) ESP_ERR_NOT_FOUND
#define nvs_set_blob(handle, key, value, len) ESP_OK
#define nvs_erase_key(handle, key) ESP_ERR_NOT_FOUND
#define nvs_commit(handle) ESP_OK
#define esp_bt_controller_init(cfg) ((void)(cfg), ESP_OK)
#define esp_bt_controller_enable(mode) ESP_OK
#define esp_bt_controller_mem_release(mode) ESP_OK


#include "../main/radio.c"
#include "../main/spp_channel.c"
#ifdef CONFIG_ROBBY_TRACE
#include "../main/trace.c"
#endif

static esp_spp_mode_t spp_mode;
static esp_spp_cb_t spp_callback;
static esp_spp_sec_t spp_security;
static unsigned spp_writes, spp_disconnects;
static uint8_t spp_tx[512];
static size_t spp_tx_len;
static unsigned queries, answers, hangups, hfp_disconnects;
static unsigned sends, frees;
static bool send_failure;
static esp_hf_audio_buff_t *last_freed;

#define OK_STUB(fn, args) esp_err_t fn args { return ESP_OK; }
OK_STUB(esp_bluedroid_init_with_cfg, (esp_bluedroid_config_t *cfg))
OK_STUB(esp_bluedroid_enable, (void))
OK_STUB(esp_bt_gap_register_callback, (esp_bt_gap_cb_t cb))
OK_STUB(esp_bt_gap_set_device_name, (const char *name))
OK_STUB(esp_bt_gap_set_cod, (esp_bt_cod_t cod, esp_bt_cod_mode_t mode))
OK_STUB(esp_bt_gap_set_security_param, (esp_bt_sp_param_t param, void *value, uint8_t len))
OK_STUB(esp_bt_gap_set_pin, (esp_bt_pin_type_t type, uint8_t len, esp_bt_pin_code_t code))
OK_STUB(esp_bt_gap_set_scan_mode, (esp_bt_connection_mode_t conn, esp_bt_discovery_mode_t disc))
OK_STUB(esp_bt_gap_remove_bond_device, (esp_bd_addr_t address))
esp_err_t esp_bt_gap_ssp_confirm_reply(esp_bd_addr_t address, bool accept)
{
    if (accept) ++accepted; else ++declined;
    return ESP_OK;
}
OK_STUB(esp_bt_gap_ssp_passkey_reply, (esp_bd_addr_t address, bool accept, uint32_t passkey))
OK_STUB(esp_bt_gap_pin_reply, (esp_bd_addr_t address, bool accept, uint8_t len, esp_bt_pin_code_t code))
OK_STUB(esp_hf_client_register_callback, (esp_hf_client_cb_t cb))
OK_STUB(esp_hf_client_register_audio_data_callback, (esp_hf_client_audio_data_cb_t cb))
OK_STUB(esp_hf_client_init, (void))
static unsigned rev_connects;
esp_err_t esp_hf_client_connect(esp_bd_addr_t p) { (void)p; ++rev_connects; return ESP_OK; }
OK_STUB(esp_hf_client_connect_audio, (esp_bd_addr_t address))
esp_err_t esp_hf_client_disconnect(esp_bd_addr_t address) { ++hfp_disconnects; return ESP_OK; }
esp_err_t esp_spp_disconnect(uint32_t handle) { assert(!in_btc && handle); ++spp_disconnects; return ESP_OK; }
esp_err_t esp_spp_write(uint32_t handle, int len, uint8_t *data)
{
    assert(!in_btc && !locked && handle==link.handle && (size_t)len<=sizeof spp_tx);
    memcpy(spp_tx,data,len); spp_tx_len=len; ++spp_writes; return ESP_OK;
}
esp_err_t esp_hf_client_audio_data_send(esp_hf_sync_conn_hdl_t sync, esp_hf_audio_buff_t *buf)
{
    assert(!btu_rx && "posting SCO TX from BTU RX would deadlock when BTU's queue is full");
    assert(!locked && "SCO TX must not hold the radio lock while posting to BTU");
    assert(sync == r.sync);
    ++sends;
    return send_failure ? ESP_FAIL : ESP_OK;
}

void esp_hf_client_audio_buff_free(esp_hf_audio_buff_t *buf) { assert(!in_critical); ++frees; last_freed = buf; }
esp_err_t esp_hf_client_query_current_calls(void) { ++queries; return ESP_OK; }
esp_err_t esp_hf_client_answer_call(void) { ++answers; return ESP_OK; }
esp_err_t esp_hf_client_reject_call(void) { ++hangups; return ESP_OK; }
static bool rev_bond;
esp_err_t esp_bt_gap_get_bond_device_list(int *count, esp_bd_addr_t *devices)
{
    *count=rev_bond && *count>0 ? 1 : 0;
    if (*count) memset(devices[0],0,sizeof devices[0]);
    return ESP_OK;
}
esp_err_t esp_spp_register_callback(esp_spp_cb_t cb) { spp_callback = cb; return ESP_OK; }
esp_err_t esp_spp_enhanced_init(const esp_spp_cfg_t *cfg) { spp_mode = cfg->mode; return ESP_OK; }
esp_err_t esp_spp_start_srv(esp_spp_sec_t sec, esp_spp_role_t role, uint8_t scn, const char *name)
{
    spp_security = sec;
    return ESP_OK;
}

static void spp_post(esp_spp_cb_event_t kind, esp_spp_cb_param_t *p)
{
    in_btc=true; spp_callback(kind,p); in_btc=false;
}

static void spp_deliver(esp_spp_cb_event_t kind, esp_spp_cb_param_t *p)
{
    spp_post(kind,p);
    spp_channel_step();
}

static void spp_setup(void)
{
    spp_channel_init();
    radio_init();
    r.owns=true; r.owner[0]=0x12;
    esp_spp_cb_param_t e={.init={.status=ESP_SPP_SUCCESS}};
    spp_deliver(ESP_SPP_INIT_EVT,&e);
    assert(spp_mode==ESP_SPP_MODE_CB && spp_security==(ESP_SPP_SEC_AUTHENTICATE|ESP_SPP_SEC_ENCRYPT));
    e=(esp_spp_cb_param_t){.srv_open={.status=ESP_SPP_SUCCESS,.handle=4}};
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e); assert(!r.spp);
    r.slc=true;
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e); assert(!r.spp);
    memcpy(e.srv_open.rem_bda,r.owner,sizeof r.owner);
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e); assert(r.spp==4);
    e=(esp_spp_cb_param_t){.cong={.handle=4,.cong=true}};
    spp_deliver(ESP_SPP_CONG_EVT,&e);
    uint8_t packet[42]={0xa5,1,0,38,'R','B','Y','2',2,0};
    e=(esp_spp_cb_param_t){.data_ind={.handle=4,.len=11,.data=packet}};
    spp_deliver(ESP_SPP_DATA_IND_EVT,&e); assert(channel.state==CH_WAIT_SETUP);
    e.data_ind.len=sizeof packet-11; e.data_ind.data=packet+11;
    spp_deliver(ESP_SPP_DATA_IND_EVT,&e);
    assert(channel.state==CH_HANDSHAKE && !spp_writes);
    e=(esp_spp_cb_param_t){.cong={.handle=4,.cong=false}};
    spp_deliver(ESP_SPP_CONG_EVT,&e);
    assert(spp_writes==1 && spp_tx[0]==0xa5 && spp_tx[1]==2 && spp_tx[spp_tx_len-1]=='\n');
    spp_channel_step(); assert(spp_writes==1);
    e=(esp_spp_cb_param_t){.write={.handle=4,.len=(int)spp_tx_len-1}};
    spp_deliver(ESP_SPP_WRITE_EVT,&e);
    assert(!r.spp && channel.state==CH_CLOSED && spp_disconnects==3);
    puts("SPP: admission, fragmented SETUP, congestion, exclusive writer and short-write closure");
}

static void call_indicator(esp_hf_call_status_t status)
{
    esp_hf_client_cb_param_t event = {.call = {.status = status}};
    hf_cb(ESP_HF_CLIENT_CIND_CALL_EVT, &event);
}

static void setup_indicator(esp_hf_call_setup_status_t status)
{
    esp_hf_client_cb_param_t event = {.call_setup = {.status = status}};
    hf_cb(ESP_HF_CLIENT_CIND_CALL_SETUP_EVT, &event);
}

static void at_response(esp_hf_at_response_code_t code)
{
    esp_hf_client_cb_param_t event = {.at_response = {.code = code}};
    hf_cb(ESP_HF_CLIENT_AT_RESPONSE_EVT, &event);
}

static void clcc(int idx, esp_hf_current_call_status_t status)
{
    esp_hf_client_cb_param_t event = {.clcc = {.idx = idx, .status = status,
        .dir = ESP_HF_CURRENT_CALL_DIRECTION_INCOMING, .mpty = ESP_HF_CURRENT_CALL_MPTY_TYPE_SINGLE}};
    hf_cb(ESP_HF_CLIENT_CLCC_EVT, &event);
}

static bool answered(void)
{
    radio_record_t rec;
    bool found = false;
    while (radio_record(1, &rec)) {
        if (rec.type == W_ACK && rec.body[0] == W_ANSWER) {
            assert(!found && rec.sid == 8 && wire_get(rec.body+1, 4) == r.token);
            found = true;
        }
    }
    return found;
}

static void start_answer_check(void)
{
    memset(&r, 0, sizeof r);
    fake_ms = 100;
    queries = answers = hangups = 0;
    r.slc = r.owns = true;
    lock = xSemaphoreCreateMutex();
    assert(radio_attach(1,r.owner)==1);
    assert(radio_online(1));
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    wire_frame_t cmd = {.type = W_CHECK, .sid = 8, .len = 4};
    wire_put(cmd.body, 4, r.policy.token);
    radio_command(1, &cmd, fake_ms);
    clcc(2, ESP_HF_CURRENT_CALL_STATUS_INCOMING);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    cmd.type = W_ANSWER;
    radio_command(1, &cmd, fake_ms);
    assert(r.op==AT_ANSWER_CHECK && queries==2 && !answers);
}

static void start_ata(void)
{
    start_answer_check();
    clcc(2, ESP_HF_CURRENT_CALL_STATUS_INCOMING);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(queries == 2 && answers == 1 && !answered());
}

static void answer_indicator_gap(void)
{
    for (unsigned order = 0; order < 3; ++order) {
        start_ata();
        if (order == 0) at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        setup_indicator(0);
        assert(radio_healthy(1) && "transient all-zero indicators must not revoke pending ATA");
        assert(!answered() && r.policy.owner == 0 && queries == 2);
        if (order == 1) at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        fake_ms += 25;
        call_indicator(1);
        if (order == 2) {
            assert(!answered() && queries == 2);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        }
        assert(queries == 3 && !answered());
        clcc(2, ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(r.policy.owner == 8 && answered() && answers == 1 && hangups == 0);
    }
    puts("ATA: inverted CIND order needs ATA OK and matching active CLCC");
}

static void answer_does_not_adopt_an_ambiguous_call(void)
{
    for (unsigned failure = 0; failure < 7; ++failure) {
        start_ata();
        setup_indicator(0);
        assert(radio_healthy(1));
        if (failure == 0) {
            // The late ATA OK must not extend the CIND transition window.
            fake_ms += ANSWER_GAP_MS-1;
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            ++fake_ms;
            call_indicator(1); // No radio_tick between deadline and event.
        } else if (failure == 1) {
            fake_ms += ANSWER_GAP_MS;
            radio_tick(fake_ms);
            assert(!radio_healthy(1));
            call_indicator(1);
        } else if (failure == 2) {
            setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
            call_indicator(1);
        } else if (failure == 3) {
            esp_hf_client_cb_param_t event = {0};
            hf_cb(ESP_HF_CLIENT_CCWA_EVT, &event);
            call_indicator(1);
        } else if (failure == 4) {
            esp_hf_client_cb_param_t event = {0};
            hf_cb(ESP_HF_CLIENT_RING_IND_EVT, &event);
            call_indicator(1);
        } else if (failure == 5) {
            at_response(ESP_HF_AT_RESPONSE_CODE_ERR);
            call_indicator(1);
        } else {
            call_indicator(1);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            assert(queries == 3);
        }
        clcc(3, ESP_HF_CURRENT_CALL_STATUS_ACTIVE); // Different index, even if otherwise eligible.
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(!radio_healthy(1) && !answered() && !r.policy.owner);
        wire_frame_t cmd = {.type = W_HANGUP, .sid = 8, .len = 4};
        wire_put(cmd.body, 4, r.token);
        radio_command(1, &cmd, fake_ms);
        assert(!hangups && answers == 1 && !radio_media(1).sid);
    }
    start_ata();
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    call_indicator(1); // The other valid ordering must still work.
    setup_indicator(0);
    clcc(2, ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(answered());
    puts("ATA: expires at boundary; rejects new ring, waiting, ATA error and wrong CLCC index");
}

static void sco_rx_does_not_post_to_btu(void)
{
    memset(&r, 0, sizeof r);
    radio_init();
    r.slc = r.owns = true;
    assert(radio_attach(1,r.owner)==1 && radio_online(1));
    esp_hf_client_cb_param_t event = {.audio_stat = {.state = ESP_HF_CLIENT_AUDIO_STATE_CONNECTED,
        .sync_conn_handle = 42}};
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT, &event);
    notifications = sends = frees = 0;
#ifdef CONFIG_ROBBY_TRACE
    uint32_t rx_before, tx_before;
    radio_sco_counts(&rx_before, &tx_before);
#endif
    uint8_t bytes[4][120];
    memset(bytes, 77, sizeof bytes);
    esp_hf_audio_buff_t frames[4];
    btu_rx = true;
    for (unsigned j = 0; j < 4; ++j) {
        frames[j] = (esp_hf_audio_buff_t){.data_len = 120, .buff_size = 120, .data = bytes[j]};
        audio_cb(42, &frames[j], false);
    }
    assert(frees == 1 && last_freed == &frames[3] && notifications == 3 && !sends);
    btu_rx = false;
    assert(audio_send_one() && sends == 1 && frees == 1);
    const uint8_t zero[120] = {0};
    assert(!memcmp(bytes[0], zero, sizeof zero)); // No media authority: send silence.
    send_failure = true;
    assert(audio_send_one() && sends == 2 && frees == 2 && last_freed == &frames[1]);
    send_failure = false;

    // Dropping SCO discards the queued buffer; reconnecting never replays it.
    event.audio_stat.state = ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED;
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT, &event);
    assert(frees == 3 && last_freed == &frames[2]);
    event.audio_stat.state = ESP_HF_CLIENT_AUDIO_STATE_CONNECTED;
    event.audio_stat.sync_conn_handle = 43;
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT, &event);
    assert(!audio_send_one() && sends == 2);

    enter();
    btu_rx = true;
    for (unsigned j=0;j<3;++j) audio_cb(43,&frames[j],false);
    btu_rx = false;
    leave();
    assert(frees == 3 && notifications == 6);
    for (unsigned j=0;j<3;++j) assert(audio_send_one());
    assert(sends==5 && !audio_send_one());
#ifdef CONFIG_ROBBY_TRACE
    uint32_t rx_after, tx_after;
    radio_sco_counts(&rx_after, &tx_after);
    assert(rx_after - rx_before == 7 && tx_after - tx_before == 4);
    TRACE(audio_stats, 0, 0, 0, 0, 0, rx_after - rx_before, tx_after - tx_before);
    trace_drain();
#endif
    puts("SCO: nonblocking RX, bounded queue, TX outside lock, buffer release and reset");
}

static void sco_worker_keeps_pcm_direction_and_bad_frame_silence(void)
{
    start_ata();
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    call_indicator(1);
    setup_indicator(0);
    clcc(2, ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(answered());
    esp_hf_client_cb_param_t event = {.audio_stat = {.state = ESP_HF_CLIENT_AUDIO_STATE_CONNECTED,
        .sync_conn_handle = 42}};
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT, &event);
    wire_frame_t cmd = {.type = W_AUDIO_START, .sid = 8, .len = 2};
    radio_command(1, &cmd, fake_ms); // Unsupported codec/frames is a command error, not a link fault.
    radio_record_t reply;
    bool rejected=false;
    while (radio_record(1,&reply)) rejected |= reply.type==W_ERROR && reply.body[0]==W_AUDIO_START;
    assert(rejected);
    assert(radio_healthy(1) && !radio_media(1).sid);
    cmd.body[0]=1; cmd.body[1]=1;
    radio_command(1, &cmd, fake_ms);
    media_t m = radio_media(1);
    assert(m.sid == 8 && m.frames == 1);
    uint8_t down[WIRE_PCM], up[1][WIRE_PCM], rx[2][WIRE_PCM/2];
    memset(down, 0x3c, sizeof down);
    memset(rx, 0x71, sizeof rx);
    radio_pcm_in(1, m, 0, down);
    radio_pcm_in(1, m, 1, down);
    uint8_t warmup[WIRE_PCM]={0};
    for (unsigned j=0;j<2;++j) pcm_sco(&r.pcm,warmup,sizeof warmup,true,fake_ms);
    uint32_t slot;
    assert(pcm_take(&r.pcm,0,&slot,NULL,fake_ms)==2 && slot==0);
    esp_hf_audio_buff_t frames[2];
    btu_rx = true;
    for (unsigned j = 0; j < 2; ++j) {
        frames[j] = (esp_hf_audio_buff_t){.data_len = sizeof rx[j], .buff_size = sizeof rx[j], .data = rx[j]};
        audio_cb(42, &frames[j], j == 1);
    }
    btu_rx = false;
    assert(audio_send_one() && audio_send_one() && !audio_send_one());
    assert(!memcmp(rx, down, sizeof down));
    assert(radio_pcm_out(1, m, 1, &slot, up) && slot==2);
    for (unsigned j = 0; j < WIRE_PCM; ++j) assert(up[0][j] == (j < WIRE_PCM/2 ? 0x71 : 0));
    unsigned prev_hangups=hangups;
    radio_down(1);
    assert(!r.policy.owner && !r.media.sid && r.slc && hangups==prev_hangups);
    call_indicator(0);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK); // Empty fresh CLCC: call already ended.
    assert(r.slc && r.op==AT_NONE && hangups==prev_hangups);
    puts("SCO: bidirectional PCM, bad-frame silence, and no hangup after call ended");
}

static void press_boot(uint64_t at)
{
    button_down = true;
    radio_tick(fake_ms = at);
    radio_tick(fake_ms = at + 40);
    button_down = false;
    radio_tick(fake_ms = at + 100);
    radio_tick(fake_ms = at + 140);
}

static void pairing_request(uint64_t at)
{
    memset(&r, 0, sizeof r);
    accepted = declined = 0;
    fake_ms = 0;
    radio_init();
    press_boot(100);
    assert(r.discoverable);
    fake_ms = at;
    esp_bt_gap_cb_param_t req = {.cfm_req = {.num_val = 123456}};
    gap_cb(ESP_BT_GAP_CFM_REQ_EVT, &req);
    assert(r.pending);
}

static void pairing(void)
{
    pairing_request(1000);
    press_boot(3000);
    assert(!accepted && !declined);
    radio_tick(fake_ms = 25000);
    assert(!accepted && declined == 1);
    puts("Pairing: no confirmation or early BOOT is rejected at 24 seconds");
    pairing_request(1000);
    radio_tick(fake_ms = 16000);
    assert(led_on && !accepted);
    press_boot(17000);
    assert(accepted == 1 && !declined);
    puts("Pairing: second BOOT after six digits confirms the request");
    pairing_request(50000);
    radio_tick(fake_ms = 60300);
    press_boot(66000);
    assert(accepted == 1 && !declined && "a request begun during discovery needs its full confirmation window");
    puts("Pairing: a request at 50 seconds survives the end of discovery");
}

#ifdef CONFIG_ROBBY_TRACE
static void trace_expired_at_with_clip(void)
{
    start_ata();
    const char clip[] = "987654321654321";
    esp_hf_client_cb_param_t event = {.clip = {.number = clip}};
    hf_cb(ESP_HF_CLIENT_CLIP_EVT, &event);
    assert(!strcmp(r.clip, clip)); // The real callback consumed the test digits.
    assert(r.op == AT_ANSWER);
    radio_tick(fake_ms = r.op_by);
    assert(!radio_healthy(1) && r.at_desync);
    trace_drain();
}

static void trace_ring_overflow(void)
{
    esp_hf_client_cb_param_t event = {0};
    lock = xSemaphoreCreateMutex();
    fake_ms = 100;
    for (unsigned i = 0; i < TRACE_CAPACITY + 5; ++i) hf_cb(ESP_HF_CLIENT_RING_IND_EVT, &event);
    trace_drain();
    fake_ms = 200;
    hf_cb(ESP_HF_CLIENT_RING_IND_EVT, &event);
    trace_drain();
}

static void trace_acl_mode(void)
{
    lock = xSemaphoreCreateMutex();
    r.owns = true;
    memset(r.owner, 0xab, sizeof r.owner);
    esp_bt_gap_cb_param_t event = {.acl_conn_cmpl_stat = {.stat = ESP_BT_STATUS_SUCCESS}};
    memcpy(event.acl_conn_cmpl_stat.bda, r.owner, sizeof r.owner);
    gap_cb(ESP_BT_GAP_ACL_CONN_CMPL_STAT_EVT, &event);
    event = (esp_bt_gap_cb_param_t){.mode_chg = {.mode = ESP_BT_PM_MD_SNIFF, .interval = 96}};
    gap_cb(ESP_BT_GAP_MODE_CHG_EVT, &event); // Foreign address: must not be logged.
    memcpy(event.mode_chg.bda, r.owner, sizeof r.owner);
    fake_ms = 7000;
    gap_cb(ESP_BT_GAP_MODE_CHG_EVT, &event);
    event.mode_chg.mode = ESP_BT_PM_MD_ACTIVE;
    event.mode_chg.interval = 0;
    fake_ms = 8500;
    gap_cb(ESP_BT_GAP_MODE_CHG_EVT, &event);
    trace_drain();
}
#endif


static void transport_reset(void)
{
    memset(&r,0,sizeof r);
    memset(&sco_queue,0,sizeof sco_queue);
    memset(&link,0,sizeof link);
    memset(&channel,0,sizeof channel);
    atomic_store(&rd,0); atomic_store(&wr,0); atomic_store(&lost,0);
    spp_writes=spp_disconnects=0;
    queries=answers=hangups=hfp_disconnects=0;
    fake_ms=100;
    radio_init();
    spp_channel_init();
}

static void transport_bound(uint32_t handle)
{
    link.handle=handle; link.epoch=r.epoch;
    channel_open(&channel,&ops,NULL,fake_ms);
    channel.state=CH_READY;
    channel.wire.ready=true;
    channel.last_rx=channel.last_ping=fake_ms;
}

static void sco_connected(bool up)
{
    esp_hf_client_cb_param_t e={.audio_stat={.state=up ? ESP_HF_CLIENT_AUDIO_STATE_CONNECTED :
        ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED,.sync_conn_handle=42}};
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT,&e);
}

static void own_call_without_sco(void)
{
    transport_reset(); r.owns=r.slc=true;
    call_indicator(0); setup_indicator(0);
    esp_hf_client_cb_param_t held={.call_held={.status=0}};
    hf_cb(ESP_HF_CLIENT_CIND_CALL_HELD_EVT,&held);
    esp_spp_cb_param_t e={.srv_open={.handle=1}};
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e);
    assert(link.handle==1 && radio_online(link.epoch));
    // Start just past handshake with synthetic keys. Feed authenticated CHECK
    // and ANSWER through the same SPP record parser used by the phone.
    channel.state=CH_READY; channel.wire.ready=true;
    link.cong=true; // Leave control replies queued for answered() below.
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    assert(r.policy.token==1);
    // Both records carry token 1 for sid 8, encrypted under the zero test key.
    const char *commands[]={
        "{\"v\":1,\"type\":\"check\",\"sid\":\"0000000000000008\",\"seq\":\"00000000\",\"data\":\"A4jazzgrZEuq7ZrrXpmc8tSuLgA=\"}\n",
        "{\"v\":1,\"type\":\"answer\",\"sid\":\"0000000000000008\",\"seq\":\"00000001\",\"data\":\"bgHZMUplqmVAHQK/a0mw4zAk15w=\"}\n",
    };
    uint8_t packet[256];
    for (unsigned i=0;i<sizeof commands/sizeof *commands;++i) {
        size_t n=rec_put(packet,sizeof packet,CH_LINE,(const uint8_t *)commands[i],strlen(commands[i]));
        assert(n);
        e=(esp_spp_cb_param_t){.data_ind={.handle=1,.len=n,.data=packet}};
        spp_deliver(ESP_SPP_DATA_IND_EVT,&e);
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_INCOMING);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    }
    assert(answers==1);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    call_indicator(1); setup_indicator(0);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(answered() && queries==3 && answers==1);
}

static void own_call(void)
{
    own_call_without_sco();
    sco_connected(true);
}

static void peer_closed(void)
{
    esp_spp_cb_param_t e={.close={.handle=1}};
    spp_deliver(ESP_SPP_CLOSE_EVT,&e);
    assert(!link.handle && channel.state==CH_CLOSED && !radio_healthy(1));
}

static void auto_owned(void)
{
    own_call(); peer_closed();
    assert(queries==4 && !hangups && r.slc && !r.policy.owner && !r.policy.token);
    esp_spp_cb_param_t e={.srv_open={.handle=7}};
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e);
    assert(!link.handle);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(hangups==1);
    peer_closed();
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK); // CHUP result, not a second decision.
    assert(queries==4 && hangups==1);
    e=(esp_spp_cb_param_t){.srv_open={.handle=8}};
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e);
    assert(link.handle==8 && channel.state==CH_WAIT_SETUP);
    assert(!hfp_disconnects && !r.cleanup.reason && !r.cleanup.idx && !r.sid && !r.token);
#ifdef CONFIG_ROBBY_TRACE
    trace_drain();
#endif
    puts("auto-owned: one fresh CLCC, one CHUP, duplicate CLOSE ignored, SPP reopens");
}

static void auto_ata(void)
{
    transport_reset(); start_ata(); transport_bound(1);
    peer_closed();
    assert(r.slc && queries==2 && !hangups);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(r.slc && queries==2 && !hangups);
    setup_indicator(0); fake_ms+=25; call_indicator(1); sco_connected(true);
    assert(queries==3 && !hangups);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(answers==1 && hangups==1);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(hangups==1 && !hfp_disconnects);
#ifdef CONFIG_ROBBY_TRACE
    trace_drain();
#endif
    puts("auto-ata: wait without disconnect, then prove and CHUP once");
}

#include "radio_cleanup_cases.h"
#include "radio_hangup_cases.h"

static void close_before_at_result(void)
{
    transport_reset(); start_answer_check(); transport_bound(1);
    esp_spp_cb_param_t close={.close={.handle=1}};
    spp_post(ESP_SPP_CLOSE_EVT,&close); // Do NOT run app_main between this and CLCC OK.
    wire_frame_t answer={.type=W_ANSWER,.sid=8,.len=4};
    wire_put(answer.body,4,r.policy.token);
    radio_command(1,&answer,fake_ms);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_INCOMING);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(r.spp==1 && !answers);
    spp_channel_step();
    assert(!r.spp && channel.state==CH_CLOSED);

    transport_reset(); start_ata(); transport_bound(1);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    call_indicator(1); setup_indicator(0);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(answered());
    sco_connected(true);
    wire_frame_t cmd={.type=W_HANGUP,.sid=8,.len=4};
    wire_put(cmd.body,4,r.policy.token);
    radio_command(1,&cmd,fake_ms);
    assert(r.op==AT_END_CHECK);
    spp_post(ESP_SPP_CLOSE_EVT,&close);
    radio_command(1,&cmd,fake_ms);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(r.spp==1 && !hangups);
    spp_channel_step();
    assert(!r.spp && r.slc && channel.state==CH_CLOSED);
    puts("SPP CLOSE queued before CLCC OK: neither ATA nor CHUP emitted");
}

static void reopen_and_overflow(void)
{
    transport_reset(); r.owns=r.slc=true;
    assert(radio_attach(7,r.owner)); transport_bound(7);
    uint32_t epoch=r.epoch;
    esp_spp_cb_param_t e={.close={.handle=7}};
    spp_post(ESP_SPP_CLOSE_EVT,&e);
    e=(esp_spp_cb_param_t){.srv_open={.handle=8}};
    spp_post(ESP_SPP_SRV_OPEN_EVT,&e);
    spp_channel_step();
    assert(link.handle==8 && r.epoch!=epoch && channel.state==CH_WAIT_SETUP);
    // A tardy notification on the old handle must not revoke the new one.
    e=(esp_spp_cb_param_t){.close={.handle=7}};
    spp_deliver(ESP_SPP_CLOSE_EVT,&e);
    assert(link.handle==8 && radio_peer()==r.epoch && live());
    uint8_t bytes[ESP_SPP_MAX_MTU];
    e=(esp_spp_cb_param_t){.data_ind={.handle=8,.len=sizeof bytes,.data=bytes}};
    unsigned first=atomic_load(&rd);
    for (unsigned i=0;i<16;++i) {
        memset(bytes,(int)i+1,sizeof bytes);
        spp_post(ESP_SPP_DATA_IND_EVT,&e);
        assert(!atomic_load(&lost));
    }
    spp_post(ESP_SPP_DATA_IND_EVT,&e);
    assert(atomic_load(&lost)==8);
    for (unsigned i=0;i<16;++i) {
        const spp_event_t *saved=&events[(first+i)%IN_CAP];
        assert(saved->len==sizeof bytes);
        for (size_t j=0;j<sizeof bytes;++j) assert(saved->data.bytes[j]==i+1);
    }
    spp_channel_step();
    assert(channel.state==CH_CLOSED && !link.handle && spp_disconnects==1);
#ifdef CONFIG_ROBBY_TRACE
    trace_drain();
#endif
    puts("SPP CLOSE→OPEN; 16 full events preserved, 17th closes the link");
}

static void window12_ring_budget(void)
{
    enum { window = 12 };
    for (unsigned frames=1;frames<=2;++frames) {
        own_call();
        // The fixture starts authenticated; channel_test verifies SETUP limits.
        channel.window=window;
        wire_frame_t start={.type=W_AUDIO_START,.sid=8,.len=2,.body={1,frames}};
        radio_command(link.epoch,&start,fake_ms);
        assert(r.media.sid==8 && r.media.frames==frames);
        link.cong=false;
        spp_channel_step();
        assert(channel.state==CH_READY && channel.writing && channel.writing==spp_tx_len);
        unsigned begin=atomic_load(&rd);
        assert(begin==atomic_load(&wr));

        esp_spp_cb_param_t e={.write={.handle=1,.len=spp_tx_len,.cong=true}};
        spp_post(ESP_SPP_WRITE_EVT,&e);
        e=(esp_spp_cb_param_t){.cong={.handle=1,.cong=false}};
        spp_post(ESP_SPP_CONG_EVT,&e);
        uint8_t bytes[REC_HEADER+WIRE_AUDIO_MAX];
        wire_t remote={.ready=true,.tcp_tx=channel.wire.tcp_rx};
        // Queue 12 SPP events even with frames=2 (more than W in frames).
        for (unsigned i=0;i<window;++i) {
            wire_audio_t audio={.sid=8,.slot=i*frames,.frames=frames};
            size_t n=wire_audio_write(&remote,&audio,bytes+REC_HEADER);
            assert(n);
            n=rec_put(bytes,sizeof bytes,CH_AUDIO,bytes+REC_HEADER,n);
            assert(n);
            e=(esp_spp_cb_param_t){.data_ind={.handle=1,.len=n,.data=bytes}};
            spp_post(ESP_SPP_DATA_IND_EVT,&e);
        }
        size_t n=wire_write(&remote,W_PING,0,NULL,0,(char *)bytes+REC_HEADER,sizeof bytes-REC_HEADER);
        assert(n);
        n=rec_put(bytes,sizeof bytes,CH_LINE,bytes+REC_HEADER,n);
        assert(n);
        e=(esp_spp_cb_param_t){.data_ind={.handle=1,.len=n,.data=bytes}};
        spp_post(ESP_SPP_DATA_IND_EVT,&e);

        unsigned queued=(atomic_load(&wr)+IN_CAP-begin)%IN_CAP;
        unsigned spare=IN_CAP-1-queued;
        assert(atomic_load(&rd)==begin && queued==15 && spare==1 && !atomic_load(&lost));
        spp_channel_step();
        assert(atomic_load(&rd)==atomic_load(&wr) && !atomic_load(&lost));
        assert(link.handle==1 && channel.state==CH_READY && radio_healthy(link.epoch));
        assert(r.policy.owner==8 && !hangups && !spp_disconnects);
        assert(channel.wire.audio_rx==window && channel.wire.tcp_rx==remote.tcp_tx);
        printf("SPP W=12 frames=%u: %u/%u events consumed, spare=%u, active channel kept\n",
               frames,queued,IN_CAP-1,spare);
    }
}

static void ack_from_btc_time(void)
{
    transport_reset(); r.owns=r.slc=true;
    assert(radio_attach(1,r.owner) && radio_online(r.epoch)); transport_bound(1);
    r.count=0; // Isolate the ACK from initial HFP/CALL control traffic.
    wire_t remote={.ready=true};
    wire_audio_t audio={.sid=8,.frames=1};
    uint8_t b[REC_HEADER+WIRE_AUDIO_MAX];
    size_t n=wire_audio_write(&remote,&audio,b+REC_HEADER);
    n=rec_put(b,sizeof b,CH_AUDIO,b+REC_HEADER,n);
    esp_spp_cb_param_t e={.data_ind={.handle=1,.len=n,.data=b}};
    spp_post(ESP_SPP_DATA_IND_EVT,&e); // received at 100, processed at 250
    fake_ms=250;
    spp_channel_step();
    assert(spp_writes==1 && spp_tx[1]==CH_ACK && rec_u32(spp_tx+4)==1);
    puts("SPP delayed worker: AUDIO_ACK due from BTC arrival, not processing time");
}

static void transport_audio_start(void)
{
    transport_reset(); r.owns=r.slc=true;
    assert(radio_attach(1,r.owner) && radio_online(r.epoch)); transport_bound(1);
    // Fixture is already authenticated (all-zero test keys) and owns call 8.
    // Exercise the real record handler, radio command, SCO queue and SPP writer.
    r.policy=(call_policy_t){.state=CALL_ACTIVE,.owner=8,.token=5,.idx=2};
    r.call=1; r.setup=r.held=0;
    esp_hf_client_cb_param_t audio_state={.audio_stat={.state=ESP_HF_CLIENT_AUDIO_STATE_CONNECTED,.sync_conn_handle=42}};
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT,&audio_state);
    r.head=r.count=0; // Initial HFP/CALL delivery is not the subject of this case.
    const char start[]="{\"v\":1,\"type\":\"audio_start\",\"sid\":\"0000000000000008\",\"seq\":\"00000000\",\"data\":\"AomVzqr5U48bH/7B8nNPE04y\"}\n";
    const char ack[]="{\"v\":1,\"type\":\"ack\",\"sid\":\"0000000000000008\",\"seq\":\"00000000\",\"data\":\"BIjazmV4AbKWSVsoEIdz2o5AOtXb\"}\n";
    uint8_t b[REC_HEADER+WIRE_AUDIO_MAX];
    size_t n=rec_put(b,sizeof b,CH_LINE,(const uint8_t *)start,sizeof start-1);
    esp_spp_cb_param_t e={.data_ind={.handle=1,.len=n,.data=b}};
    spp_deliver(ESP_SPP_DATA_IND_EVT,&e);
    assert(r.media.sid==8 && r.media.frames==1 && spp_writes==1 && spp_tx[1]==CH_LINE &&
           spp_tx_len==REC_HEADER+sizeof ack-1 && !memcmp(spp_tx+REC_HEADER,ack,sizeof ack-1));

    uint8_t samples[WIRE_PCM];
    for (unsigned i=0;i<sizeof samples;i+=2) { samples[i]=0x18; samples[i+1]=0xfc; }
    esp_hf_audio_buff_t sco={.data_len=sizeof samples,.buff_size=sizeof samples,.data=samples};
    audio_cb(42,&sco,false);
    assert(audio_send_one());
    ++fake_ms; spp_channel_step();
    assert(spp_writes==1 && r.pcm.input_count==1); // No drop or encoding while START ACK is in flight.
    e=(esp_spp_cb_param_t){.write={.handle=1,.len=spp_tx_len}};
    spp_deliver(ESP_SPP_WRITE_EVT,&e);
    wire_t remote={.ready=true}; wire_audio_t decoded;
    assert(spp_writes==2 && spp_tx[1]==CH_AUDIO &&
           wire_audio_read(&remote,spp_tx+REC_HEADER,spp_tx_len-REC_HEADER,&decoded));
    assert(decoded.sid==8 && decoded.slot==0 && decoded.frames==1 && remote.audio_rx==1);
    for (unsigned i=0;i<WIRE_ULAW;++i) assert(decoded.ulaw[i]==0x4e); // -1000 -> µ-law

    for (unsigned i=0;i<2;++i) {
        wire_audio_t frame={.sid=8,.slot=i,.ack=1,.frames=1};
        memset(frame.ulaw,0xce,WIRE_ULAW);
        n=wire_audio_write(&remote,&frame,b+REC_HEADER);
        n=rec_put(b,sizeof b,CH_AUDIO,b+REC_HEADER,n);
        e=(esp_spp_cb_param_t){.data_ind={.handle=1,.len=n,.data=b}};
        // First piggybacked ack arrives at 138 (RTT 37); worker sees it at
        // 201. The repeated ack in the second record must not add a sample.
        if (!i) { fake_ms=138; spp_post(ESP_SPP_DATA_IND_EVT,&e); fake_ms=201; spp_channel_step(); }
        else spp_deliver(ESP_SPP_DATA_IND_EVT,&e);
    }
    for (unsigned i=0;i<3;++i) { audio_cb(42,&sco,false); assert(audio_send_one()); }
    for (unsigned i=0;i<sizeof samples;i+=2) assert(samples[i]==0xdc && samples[i+1]==0x03); // 0xce -> 988.
#ifdef CONFIG_ROBBY_TRACE
    media_t active=radio_media(r.epoch);
    for (uint32_t slot=2;slot<PCM_DEPTH+4;++slot) radio_pcm_in(r.epoch,active,slot,samples);
    radio_pcm_in(r.epoch,active,3,samples); // Behind the retained head, slot 4.
    fake_ms=1101;
    spp_channel_step();
    e=(esp_spp_cb_param_t){.write={.handle=1,.len=spp_tx_len}};
    spp_deliver(ESP_SPP_WRITE_EVT,&e);
    fake_ms=2101;
    spp_channel_step();
    trace_drain();
#endif
    puts("SPP/radio: authenticated AUDIO_START, serialized ACK, both real SCO PCM directions");
}

#include "radio_ota_cases.h"
#include "radio_reverse_cases.h"

int main(int argc, char **argv)
{
#ifdef CONFIG_ROBBY_TRACE
    if (argc == 2 && !strcmp(argv[1], "trace")) { trace_expired_at_with_clip(); return 0; }
    if (argc == 2 && !strcmp(argv[1], "overflow")) { trace_ring_overflow(); return 0; }
    if (argc == 2 && !strcmp(argv[1], "acl-mode")) { trace_acl_mode(); return 0; }
#endif
    if (argc == 1 || !strcmp(argv[1], "pair")) pairing();
    if (argc == 1 || !strcmp(argv[1], "spp")) spp_setup();
    if (argc == 1 || !strcmp(argv[1], "close-race")) close_before_at_result();
    if (argc == 1 || !strcmp(argv[1], "auto-owned")) auto_owned();
    if (argc == 1 || !strcmp(argv[1], "auto-ata")) auto_ata();
    if (argc == 1 || !strcmp(argv[1], "auto-close-order")) auto_close_order();
    if (argc == 1 || !strcmp(argv[1], "auto-human-race")) auto_human_race();
    if (argc == 1 || !strcmp(argv[1], "auto-wait-sco")) auto_wait_sco();
    if (argc == 1 || !strcmp(argv[1], "auto-extra-vetoes")) auto_extra_vetoes();
    if (argc == 1 || !strcmp(argv[1], "auto-other-close")) auto_other_close();
    if (argc == 1 || !strcmp(argv[1], "already-sent-chup")) already_sent_chup();
    if (argc == 1 || !strcmp(argv[1], "hangup-phone")) hangup_phone();
    if (argc == 1 || !strcmp(argv[1], "hangup-close")) hangup_vs_close();
    if (argc == 1 || !strcmp(argv[1], "hangup-early")) hangup_ambiguous_answer();
    if (argc == 1 || !strcmp(argv[1], "hangup-reset")) hangup_next_call();
    if (argc == 1 || !strcmp(argv[1], "hangup-hfp-loss")) hangup_hfp_loss();
    if (argc == 1 || !strcmp(argv[1], "auto-no-right")) auto_no_right();
    if (argc == 1 || !strcmp(argv[1], "auto-denied")) auto_denied();
    if (argc == 1 || !strcmp(argv[1], "spp-overflow")) reopen_and_overflow();
    if (argc == 1 || !strcmp(argv[1], "spp-window12")) window12_ring_budget();
    if (argc == 1 || !strcmp(argv[1], "ack-arrival")) ack_from_btc_time();
    if (argc == 1 || !strcmp(argv[1], "audio-start")) transport_audio_start();
    if (argc == 1 || !strcmp(argv[1], "ota")) ota_radio_cases();
    if (argc == 1 || !strcmp(argv[1], "ota-restart-acl")) ota_restart_acl();
    if (argc == 1 || !strcmp(argv[1], "reverse")) radio_reverse_cases();
    if (argc == 1 || !strcmp(argv[1], "reverse-sco-alerting")) reverse_sco_and_alerting();
    if (argc == 1 || !strcmp(argv[1], "reverse-forget")) reverse_forget_repair();
    if (argc == 1 || !strcmp(argv[1], "reverse-spp-loss")) reverse_spp_loss();
    if (argc == 1 || !strcmp(argv[1], "reverse-new-slc")) reverse_new_slc();
    if (argc == 1 || !strcmp(argv[1], "reverse-refused")) reverse_refused_replay_overflow_ring();
    if (argc == 1 || !strcmp(argv[1], "reverse-answer-order")) reverse_answer_order();
    if (argc == 1 || !strcmp(argv[1], "reverse-answer-gap")) reverse_answer_gap();
    if (argc == 1 || !strcmp(argv[1], "reverse-answer-foreign")) reverse_answer_foreign();
    if (argc == 1 || !strcmp(argv[1], "reverse-answer-veto")) reverse_answer_veto();
    if (argc == 1 || !strcmp(argv[1], "ata")) {
        answer_indicator_gap();
        answer_does_not_adopt_an_ambiguous_call();
    }
    if (argc == 1 || !strcmp(argv[1], "sco")) {
        sco_rx_does_not_post_to_btu();
        sco_worker_keeps_pcm_direction_and_bad_frame_silence();
    }
    return 0;
}