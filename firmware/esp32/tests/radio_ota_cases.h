#include "mbedtls/base64.h"
#include "mbedtls/gcm.h"

static fw_update_t test_ota;
static fw_boot_t test_boot;
static unsigned ota_begins, ota_aborts, ota_restarts, ota_selects, ota_invalidations;
static enum fw_boot_state ota_trial_state;
static uint32_t ota_slot(void) { return FW_SLOT_SIZE; }
static bool ota_begin(void)
{
    assert(!in_btc && !locked && atomic_load(&rd)==atomic_load(&wr));
    ++ota_begins;
    return true;
}
static void ota_abort(void) { assert(!locked); ++ota_aborts; }
static bool ota_arm(bool panic) { assert(panic==(ota_trial_state==FW_BOOT_PENDING)); return true; }
static enum fw_boot_state ota_state(void) { return ota_trial_state; }
static bool ota_mark_valid(void) { ota_trial_state=FW_BOOT_VALID; return true; }
static bool ota_finish_wdt(void) { return true; }
static void ota_disable_rtc(void) {}
static void ota_mark_invalid(void)
{
    assert(spp_disconnects==1 && hfp_disconnects==1 && !ota_restarts);
    ++ota_invalidations;
}
static void ota_restart(void) { ++ota_restarts; }
static enum fw_selected ota_select(void) { ++ota_selects; return FW_SELECTED_TARGET; }
static const fw_effects_t radio_flash={.clock_us=micros, .alive=spp_firmware_alive, .acquire=spp_firmware_acquire,
    .release=radio_fw_release, .slot=ota_slot, .begin=ota_begin, .abort=ota_abort, .select=ota_select};
static const fw_boot_effects_t radio_boot={.clock_us=micros, .trusted=spp_firmware_alive,
    .watchdog_start=ota_arm, .watchdog_finish=ota_finish_wdt, .mark_valid=ota_mark_valid,
    .mark_invalid=ota_mark_invalid, .state=ota_state, .disable_rtc_watchdog=ota_disable_rtc};

static void ota_write_done(void)
{
    assert(channel.writing);
    esp_spp_cb_param_t e={.write={.handle=1,.len=spp_tx_len}};
    spp_deliver(ESP_SPP_WRITE_EVT,&e);
}

static size_t phone_line(uint8_t *packet, size_t cap, const char *name, unsigned type,
                         uint64_t sid, uint32_t seq, const uint8_t *body, size_t n)
{
    uint8_t aad[16]={'R','B',1,type}, nonce[12]={0}, enc[536], b64[717], key[16]={0};
    wire_put(aad+4,8,sid);
    wire_put(aad+12,4,seq);
    wire_put(nonce+8,4,seq);
    mbedtls_gcm_context g;
    mbedtls_gcm_init(&g);
    assert(!mbedtls_gcm_setkey(&g,MBEDTLS_CIPHER_ID_AES,key,128));
    assert(!mbedtls_gcm_crypt_and_tag(&g,MBEDTLS_GCM_ENCRYPT,n,nonce,sizeof nonce,aad,sizeof aad,
                                    body,enc,16,enc+n));
    mbedtls_gcm_free(&g);
    size_t written;
    assert(!mbedtls_base64_encode(b64,sizeof b64,&written,enc,n+16));
    char line[850];
    int len=snprintf(line,sizeof line,"{\"v\":1,\"type\":\"%s\",\"sid\":\"%016llx\",\"seq\":\"%08x\",\"data\":\"%s\"}\n",
                     name,(unsigned long long)sid,seq,(char *)b64);
    assert(len>0 && (size_t)len<sizeof line);
    return rec_put(packet,cap,CH_LINE,(uint8_t *)line,len);
}

static void ota_in(const uint8_t *packet, size_t n)
{
    esp_spp_cb_param_t event={.data_ind={.handle=1,.len=n,.data=(uint8_t *)packet}};
    spp_deliver(ESP_SPP_DATA_IND_EVT,&event);
}

static void ota_phone(const char *name, unsigned type, uint64_t sid, const uint8_t *body, size_t n)
{
    uint8_t packet[854];
    size_t len=phone_line(packet,sizeof packet,name,type,sid,channel.wire.tcp_rx,body,n);
    assert(len>6);
    ota_in(packet,3); ota_in(packet+3,4); ota_in(packet+7,len-7);
}

static void ota_ready_in(bool negotiated, enum fw_boot_state state)
{
    transport_reset();
    update=NULL; boot=NULL;
    reboot_started=false; restart_plan=(fw_restart_t){0};
    ota_begins=ota_aborts=ota_restarts=ota_invalidations=0;
    ota_trial_state=state;
    r.owns=r.slc=true;
    r.call=r.setup=r.held=0;
    assert(radio_attach(1,r.owner) && radio_online(r.epoch));
    fake_ms=2000;
    transport_bound(1);
    channel.ota=negotiated;
    fw_identity_t current={.size=512,.version="0.2.0-rc1"};
    fw_init(&test_ota,&radio_flash,&current);
    fw_boot_init(&test_boot,&radio_boot);
    spp_channel_firmware(&test_ota,&test_boot,ota_restart);
    spp_channel_step(); // HFP accepted by SPP.
    ota_write_done();   // The next CALL is accepted, but has no WRITE_EVT yet.
    assert(link.call_handed && !test_boot.proved);
}

static void ota_ready(bool negotiated) { ota_ready_in(negotiated,FW_BOOT_VALID); }

static void ota_flush(void)
{
    for (unsigned i=0; i<16 && (channel.writing || r.count || test_ota.out.type); ++i) {
        if (channel.writing) ota_write_done(); else spp_channel_step();
    }
    assert(!channel.writing && !r.count && !test_ota.out.type);
}

static void ota_acl_connected(bool owner, esp_bt_status_t status)
{
    esp_bt_gap_cb_param_t e={.acl_conn_cmpl_stat={.stat=status}};
    memcpy(e.acl_conn_cmpl_stat.bda,r.owner,sizeof r.owner);
    if (!owner) e.acl_conn_cmpl_stat.bda[0]^=1;
    gap_cb(ESP_BT_GAP_ACL_CONN_CMPL_STAT_EVT,&e);
}

static void ota_acl_disconnected(bool owner)
{
    esp_bt_gap_cb_param_t e={0};
    memcpy(e.acl_disconn_cmpl_stat.bda,r.owner,sizeof r.owner);
    if (!owner) e.acl_disconn_cmpl_stat.bda[0]^=1;
    gap_cb(ESP_BT_GAP_ACL_DISCONN_CMPL_STAT_EVT,&e);
}

static void ota_profiles_closed(void)
{
    esp_spp_cb_param_t spp={.close={.handle=1}};
    esp_hf_client_cb_param_t hf={.conn_stat={.state=ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED}};
    memcpy(hf.conn_stat.remote_bda,r.owner,sizeof r.owner);
    hf_cb(ESP_HF_CLIENT_CONNECTION_STATE_EVT,&hf);
    spp_deliver(ESP_SPP_CLOSE_EVT,&spp);
}

static void ota_restart_acl(void)
{
    for (unsigned rollback=0; rollback<2; ++rollback) {
        ota_ready_in(true,rollback?FW_BOOT_PENDING:FW_BOOT_VALID);
        ota_acl_connected(true,ESP_BT_STATUS_SUCCESS);
        if (rollback) fake_ms=300000;
        else { test_ota.switch_at=micros(); test_ota.selected=FW_SELECTED_TARGET; link.switch_done=true; }
        spp_channel_step();
        assert(hfp_disconnects==1 && spp_disconnects==1 && ota_invalidations==rollback && !ota_restarts);
        ota_profiles_closed(); // Only the owner's ACL remains.
        assert(!link.closing && !r.slc && !r.hf_connected && !ota_restarts);
        ota_acl_disconnected(false);
        fake_ms+=4500;
        spp_channel_step(); assert(!ota_restarts);
        radio_tick(fake_ms);
        ota_acl_disconnected(true);
        spp_channel_step(); assert(ota_restarts==1);
    }

    ota_ready(true);
    ota_acl_connected(false,ESP_BT_STATUS_SUCCESS);
    ota_acl_connected(true,ESP_BT_STATUS_FAIL);
    test_ota.switch_at=micros(); test_ota.selected=FW_SELECTED_TARGET; link.switch_done=true;
    spp_channel_step();
    ota_profiles_closed(); assert(ota_restarts==1); // No owner ACL to wait for.

    update=NULL; boot=NULL; reboot_started=false; restart_plan=(fw_restart_t){0};
}

static void pending_ring_and_rollback(void)
{
    uint8_t tk[4], empty=0;
    esp_hf_client_cb_param_t ring={0};
    ota_ready_in(true,FW_BOOT_PENDING);
    hf_cb(ESP_HF_CLIENT_RING_IND_EVT,&ring);
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    wire_put(tk,4,r.policy.token);
    ota_phone("check",W_CHECK,8,tk,sizeof tk);
    ota_phone("answer",W_ANSWER,8,tk,sizeof tk);
    assert(!test_boot.bridge && r.fw_suppressed && !queries && !answers && !hangups);
    ota_flush();
    ota_phone("fw_query",W_FW_QUERY,0,&empty,0);
    assert(test_boot.proved && test_boot.bridge && !r.fw_inhibit && r.fw_suppressed);
    ota_phone("check",W_CHECK,8,tk,sizeof tk);
    assert(!queries && !answers && !hangups);
    setup_indicator(0);
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    wire_put(tk,4,r.policy.token);
    ota_phone("check",W_CHECK,9,tk,sizeof tk);
    assert(queries==1 && r.op==AT_CHECK);

    ota_ready_in(true,FW_BOOT_PENDING);
    fake_ms=300000;
    spp_channel_step(); // mark_invalid spy requires both disconnect calls before validation.
    assert(ota_invalidations==1 && spp_disconnects==1 && hfp_disconnects==1 && !ota_restarts);
}

static void ota_radio_cases(void)
{
    static uint8_t query_body[1];
    uint8_t begin_body[50]={0,0,0,1, 0,0,2,0, 0x11};
    begin_body[40]=9; memcpy(begin_body+41,"0.2.0-rc2",9);
    ota_ready(false);
    ota_phone("fw_query",W_FW_QUERY,0,query_body,0);
    assert(!link.handle && !test_boot.proved && !ota_begins);
    ota_ready(true);
    ota_phone("fw_query",W_FW_QUERY,0,query_body,0);
    ota_write_done(); ota_write_done();
    esp_hf_client_cb_param_t sco={.audio_stat={.state=ESP_HF_CLIENT_AUDIO_STATE_CONNECTING}};
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT,&sco);
    spp_channel_step(); ota_write_done();
    ota_phone("fw_begin",W_FW_BEGIN,0,begin_body,sizeof begin_body);
    assert(!ota_begins && test_ota.out.body[5]==FW_CALL_BUSY); // SCO negotiation also owns the line.
    ota_ready(true);
    ota_phone("fw_query",W_FW_QUERY,0,query_body,0);
    assert(test_boot.proved && test_ota.queried && !test_ota.informed);
    ota_write_done(); // INFO dispatches; BEGIN is allowed before its WRITE_EVT.
    assert(link.tx_line==W_FW_INFO && test_ota.informed);
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    uint32_t token=r.policy.token;
    ota_phone("fw_begin",W_FW_BEGIN,0,begin_body,sizeof begin_body);
    assert(token && r.policy.token==token && !r.fw_lease && !ota_begins);
    assert(test_ota.out.type==W_FW_STATUS && test_ota.out.body[5]==FW_CALL_BUSY);
    ota_write_done(); // The RING call has priority.
    assert(link.tx_line==W_CALL);
    ota_write_done(); // CALL_BUSY accepted by SPP.
    assert(link.tx_line==W_FW_STATUS && r.fw_idle_notify);
    ota_write_done();
    setup_indicator(0);
    spp_channel_step(); ota_write_done(); // Normal IDLE transition.
    unsigned old_writes=spp_writes;
    fake_ms+=999;
    radio_tick(fake_ms); spp_channel_step(); assert(spp_writes==old_writes);
    ++fake_ms;
    radio_tick(fake_ms); spp_channel_step();
    assert(spp_writes==old_writes+1 && link.tx_line==W_CALL && !r.fw_idle_notify); // Fresh IDLE.
    begin_body[3]=2;
    ota_phone("fw_begin",W_FW_BEGIN,0,begin_body,sizeof begin_body);
    assert(r.fw_lease && ota_begins==1 && test_ota.out.body[4]==1);
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    token=r.policy.token;
    uint8_t tk[4]; wire_put(tk,4,token);
    ota_phone("check",W_CHECK,8,tk,sizeof tk);
    ota_phone("answer",W_ANSWER,8,tk,sizeof tk);
    assert(token && !queries && !answers && !hangups && r.fw_suppressed && r.fw_lease && link.handle);
    // Revoke while an authenticated DATA record is in the event queue.
    uint8_t packet[854], data[520]={0,0,0,2};
    size_t n=phone_line(packet,sizeof packet,"fw_data",W_FW_DATA,0,channel.wire.tcp_rx,data,sizeof data);
    assert(n==797);
    esp_spp_cb_param_t e={.data_ind={.handle=1,.len=n,.data=packet}};
    spp_post(ESP_SPP_DATA_IND_EVT,&e);
    e=(esp_spp_cb_param_t){.close={.handle=1}};
    spp_deliver(ESP_SPP_CLOSE_EVT,&e);
    assert(ota_aborts==1 && !r.fw_lease && !link.handle && !ota_restarts);
    // The episode ends on HFP alone; the next SPP epoch must not inherit its veto.
    setup_indicator(0);
    assert(radio_attach(1,r.owner) && radio_online(r.epoch));
    transport_bound(1);
    channel.ota=true;
    spp_channel_step(); ota_write_done(); ota_write_done();
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    wire_put(tk,4,r.policy.token);
    ota_phone("check",W_CHECK,8,tk,sizeof tk);
    assert(queries==1 && r.op==AT_CHECK);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_INCOMING);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(r.count && r.out[(r.head+r.count-1)%OUT_COUNT].type==W_ACK);
    setup_indicator(0);
    ota_flush();
    fake_ms+=1000;
    ota_phone("fw_query",W_FW_QUERY,0,query_body,0);
    ota_write_done();
    begin_body[3]=1;
    ota_phone("fw_begin",W_FW_BEGIN,0,begin_body,sizeof begin_body);
    assert(ota_begins==2 && r.fw_lease && test_ota.out.body[4]==1);
    spp_deliver(ESP_SPP_CLOSE_EVT,&e);

    ota_ready(true);
    ota_write_done();
    test_ota.active=true; test_ota.op=FW_SELECT; test_ota.op_by=test_ota.total_by=50000000;
    fake_ms+=15000; // HFP SLC still exists, but authenticated Wire has expired.
    spp_channel_step();
    assert(!ota_selects && !link.handle && !ota_restarts);

    ota_ready(true);
    test_ota.switch_at=micros(); test_ota.selected=FW_SELECTED_TARGET;
    spp_channel_step();
    assert(!hfp_disconnects && !spp_disconnects && !ota_restarts);
    fake_ms+=1000;
    spp_channel_step();
    assert(hfp_disconnects==1 && spp_disconnects==1 && !ota_restarts);
    fake_ms+=1000;
    spp_channel_step(); assert(!ota_restarts);
    fake_ms+=4999;
    spp_channel_step(); assert(!ota_restarts);
    ++fake_ms;
    spp_channel_step(); assert(ota_restarts==1);
    pending_ring_and_rollback();
    update=NULL; boot=NULL; reboot_started=false; restart_plan=(fw_restart_t){0};
    puts("SPP/radio OTA: authenticated INFO, busy then fresh idle, RING leaves no AT right, CLOSE and two-profile restart");
}
