static const char reverse_number[]="+73000000000"; // Synthetic fixture only.
static const uint64_t reverse_sid=UINT64_C(0x4000000000000001);
static unsigned rev_dials;
static bool dial_not_sent;
esp_err_t esp_hf_client_dial(const char *n)
{
    assert(locked && !strcmp(n,reverse_number)); ++rev_dials;
    return dial_not_sent ? ESP_FAIL : ESP_OK;
}

static void rev_spp_ready(bool info)
{
    ota_ready(true); rev_dials=rev_connects=0;
    if(info) {
        uint8_t empty=0;
        ota_phone("fw_query",W_FW_QUERY,0,&empty,0);
        ota_write_done(); ota_write_done();
    }
}
static void rev_dial(void)
{
    ota_phone("dial",17,reverse_sid,(const uint8_t *)reverse_number,strlen(reverse_number));
}
static void rev_clcc(int idx,int status,const char *number)
{
    esp_hf_client_cb_param_t e={.clcc={.idx=idx,.dir=ESP_HF_CURRENT_CALL_DIRECTION_OUTGOING,
        .status=status,.mpty=ESP_HF_CURRENT_CALL_MPTY_TYPE_SINGLE,.number=(char *)number}};
    hf_cb(ESP_HF_CLIENT_CLCC_EVT,&e);
}
static void rev_hfp_state(int state)
{
    esp_hf_client_cb_param_t e={.conn_stat={.state=state}};
    hf_cb(ESP_HF_CLIENT_CONNECTION_STATE_EVT,&e);
}
static void rev_atd(void)
{
    rev_spp_ready(true);
    rev_dial(); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(rev_dials==1 && !hangups);
}

static void rev_ok(void) { at_response(ESP_HF_AT_RESPONSE_CODE_OK); }
static void rev_cancel(void) { ota_phone("dial_cancel",W_DIAL_CANCEL,reverse_sid,(const uint8_t *)"",0); }
static void rev_drop_spp(void)
{
    esp_spp_cb_param_t event={.close={.handle=1}};
    spp_deliver(ESP_SPP_CLOSE_EVT,&event);
}
static void rev_owned(void)
{
    rev_atd(); setup_indicator(2); rev_ok();
    rev_clcc(3,3,reverse_number); rev_ok();
    assert(r.rev.owned && !hangups);
}
static void rev_active(void)
{
    rev_owned(); call_indicator(1); setup_indicator(0);
    rev_clcc(3,0,reverse_number); rev_ok(); sco_connected(true);
    assert(r.rev.answered && !hangups);
}
static unsigned rev_records(unsigned type, unsigned code)
{
    unsigned seen=0;
    for(unsigned i=0;i<r.count;++i) {
        const radio_record_t *msg=&r.out[(r.head+i)%OUT_COUNT];
        if(msg->type==type && msg->body[0]==code) ++seen;
    }
    return seen;
}
static void reverse_answer_order(void)
{
    rev_owned(); setup_indicator(3); ota_flush();
    call_indicator(1); sco_connected(true);
    assert(!rev_records(W_CALL,CALL_AMBIGUOUS));
    assert(rev_records(W_CALL,CALL_OUTGOING)==1);
    assert(queries==2 && !hangups && !rev_records(W_DIAL_STATE,REV_ANSWERED));
    fake_ms+=149; setup_indicator(0);
    assert(queries==3 && !hangups && !rev_records(W_DIAL_STATE,REV_ANSWERED));
    rev_clcc(3,ESP_HF_CURRENT_CALL_STATUS_ACTIVE,reverse_number); rev_ok();
    assert(rev_records(W_DIAL_STATE,REV_ANSWERED)==1 && !rev_records(W_CALL,CALL_AMBIGUOUS) && !hangups);
    update=NULL; boot=NULL;
}
static void reverse_answer_gap(void)
{
    rev_owned(); setup_indicator(3); ota_flush(); call_indicator(1);
    fake_ms+=149; radio_tick(fake_ms);
    assert(!rev_records(W_CALL,CALL_AMBIGUOUS) && r.rev.owned && !hangups);
    ++fake_ms; radio_tick(fake_ms);
    assert(rev_records(W_CALL,CALL_AMBIGUOUS)==1 && !r.rev.owned);
    setup_indicator(0); rev_clcc(3,ESP_HF_CURRENT_CALL_STATUS_ACTIVE,reverse_number); rev_ok();
    assert(!rev_records(W_DIAL_STATE,REV_ANSWERED) && !hangups);
    update=NULL; boot=NULL;
}
static void reverse_answer_foreign(void)
{
    rev_spp_ready(true); setup_indicator(3); ota_flush(); call_indicator(1);
    assert(rev_records(W_CALL,CALL_AMBIGUOUS)==1 && !rev_dials && !hangups);
    update=NULL; boot=NULL;
}
static void reverse_answer_veto(void)
{
    const esp_hf_client_cb_event_t veto[]={ESP_HF_CLIENT_RING_IND_EVT,ESP_HF_CLIENT_CCWA_EVT};
    for(unsigned i=0;i<sizeof veto/sizeof veto[0];++i) {
        rev_owned(); setup_indicator(3); ota_flush(); call_indicator(1);
        fake_ms+=50;
        esp_hf_client_cb_param_t event={0}; hf_cb(veto[i],&event);
        assert(!r.rev.owned && rev_records(W_CALL,CALL_AMBIGUOUS)==1);
        setup_indicator(0); rev_clcc(3,ESP_HF_CURRENT_CALL_STATUS_ACTIVE,reverse_number); rev_ok();
        assert(!rev_records(W_DIAL_STATE,REV_ANSWERED) && queries==2 && !hangups);
    }
    update=NULL; boot=NULL;
}
static void reverse_sco_and_alerting(void)
{
    for (unsigned stop=0;stop<2;++stop) {
        rev_atd(); setup_indicator(2); rev_ok();
        if(stop) rev_cancel();
        setup_indicator(3);
        rev_clcc(3,3,reverse_number); rev_ok();
        sco_connected(true);
        if(r.rev.at==REV_AT_PROOF) { rev_clcc(3,3,reverse_number); rev_ok(); }
        assert(r.rev.owned && queries==(stop?3:2) && !hangups);
        if(!stop) rev_cancel();
        rev_clcc(3,2,reverse_number); rev_ok(); assert(hangups==1);
    }
    rev_owned(); rev_cancel(); setup_indicator(3);
    rev_clcc(3,3,reverse_number); rev_ok();
    sco_connected(true);
    if(!hangups) { rev_clcc(3,2,reverse_number); rev_ok(); }
    assert(hangups==1 && queries==3);

    rev_atd(); setup_indicator(2); rev_ok(); sco_connected(true);
    rev_clcc(3,2,reverse_number); rev_ok(); assert(r.rev.owned && queries==2 && !hangups);
    rev_cancel(); sco_connected(false);
    rev_clcc(3,3,reverse_number); rev_ok(); assert(!hangups);
    ++fake_ms; sco_connected(true);
    rev_clcc(3,2,reverse_number); rev_ok(); assert(hangups==1);
}
static void reverse_forget_repair(void)
{
    rev_atd(); fake_ms+=14000; radio_tick(fake_ms);
    assert(r.rev_link!=REV_LINK_OK && !hangups);
    button_down=true; radio_tick(fake_ms);
    fake_ms+=30; radio_tick(fake_ms);
    fake_ms+=4999; radio_tick(fake_ms); assert(r.owns && !hangups);
    ++fake_ms; radio_tick(fake_ms); assert(!r.owns);
    button_down=false; radio_tick(fake_ms);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
    r.owns=r.prof=rev_bond=true; // Commit of a replacement pairing.
    fake_ms+=1500; radio_tick(fake_ms);
    assert(rev_connects==1 && r.rev_link==REV_LINK_OK && !hangups);
    rev_bond=false;
}
static void reverse_spp_loss(void)
{
    rev_active(); rev_drop_spp(); assert(!hangups && !hfp_disconnects);
    rev_clcc(3,0,reverse_number); rev_ok(); assert(hangups==1);
    rev_atd(); rev_drop_spp(); assert(!hangups && !hfp_disconnects);
    fake_ms+=10000; at_response(ESP_HF_AT_RESPONSE_CODE_ERR);
    fake_ms+=1500; setup_indicator(2);
    rev_clcc(3,3,reverse_number); rev_ok(); assert(!hangups && !r.rev.token);
    rev_clcc(3,2,reverse_number); rev_ok(); assert(hangups==1 && !r.rev.answered);
}
static void reverse_new_slc(void)
{
    rev_active(); rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
    spp_channel_step(); assert(!r.rev.sid && !hangups);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED);
    setup_indicator(0); call_indicator(1);
    assert(radio_attach(1,r.owner) && radio_online(r.epoch));
    wire_frame_t old={.type=W_DIAL_CANCEL,.sid=reverse_sid};
    assert(!radio_reverse_command(r.epoch,&old,fake_ms));
    rev_clcc(3,0,reverse_number); rev_ok(); assert(!hangups && !r.rev.sid);
}
static void assert_refused(unsigned code)
{
    const radio_record_t *msg=&r.out[(r.head+r.count+OUT_COUNT-1)%OUT_COUNT];
    assert(msg->type==W_DIAL_STATE && msg->sid==reverse_sid && msg->body[0]==REV_REFUSED && msg->body[1]==code);
}
static void reverse_refused_replay_overflow_ring(void)
{
    rev_spp_ready(true); setup_indicator(1); rev_dial();
    assert(!queries && !hangups); assert_refused(1);
    rev_spp_ready(true);
    uint8_t invalid[sizeof reverse_number-1]; memcpy(invalid,reverse_number,sizeof invalid); invalid[1]='0';
    ota_phone("dial",W_DIAL,reverse_sid,invalid,sizeof invalid);
    assert(!queries && !hangups); assert_refused(3);
    rev_spp_ready(true); dial_not_sent=true; rev_dial(); rev_ok(); dial_not_sent=false;
    assert(rev_dials==1 && !r.rev.started && !hangups); assert_refused(5);
    rev_dial(); assert(!link.handle && rev_dials==1 && !hangups);

    rev_active();
    esp_spp_cb_param_t congestion={.cong={.handle=1,.cong=true}};
    for(unsigned i=0;i<IN_CAP;++i) spp_post(ESP_SPP_CONG_EVT,&congestion);
    spp_channel_step(); assert(!link.handle && !hangups && !hfp_disconnects);
    rev_clcc(3,0,reverse_number); rev_ok(); assert(hangups==1);

    rev_atd();
    esp_hf_client_cb_param_t ring={0}; hf_cb(ESP_HF_CLIENT_RING_IND_EVT,&ring);
    setup_indicator(1); rev_ok(); assert(!r.rev.owned && !hangups);
    uint8_t token[4]; wire_put(token,4,r.policy.token);
    ota_phone("check",W_CHECK,8,token,4); assert(queries==1 && !hangups);
    setup_indicator(0); ota_flush();
    setup_indicator(1); wire_put(token,4,r.policy.token);
    ota_phone("check",W_CHECK,9,token,4); assert(queries==2 && !hangups);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_INCOMING); rev_ok();
    assert(r.policy.checked_sid==9 && !hangups);
    update=NULL; boot=NULL;
}

static void radio_reverse_cases(void)
{
    rev_spp_ready(false); rev_dial(); assert(!link.handle && !queries && !rev_dials);
    rev_spp_ready(true);
    assert(radio_fw_acquire(r.epoch)); rev_dial();
    assert(!queries && !rev_dials && r.out[(r.head+OUT_COUNT-1)%OUT_COUNT].body[1]==2);
    radio_fw_release(); ota_flush();
    ota_phone("dial",17,reverse_sid+1,(const uint8_t *)reverse_number,strlen(reverse_number));
    assert(queries==1 && !radio_fw_acquire(r.epoch));
    uint8_t begin[50]={0,0,0,1, 0,0,2,0, 0x11};
    begin[40]=9; memcpy(begin+41,"0.2.0-rc2",9);
    ota_phone("fw_begin",W_FW_BEGIN,0,begin,sizeof begin);
    assert(!test_ota.active && !r.fw_lease && test_ota.out.body[4]==0x7f && test_ota.out.body[5]==FW_CALL_BUSY);
    ota_phone("dial_cancel",18,reverse_sid+1,(const uint8_t *)reverse_number,0);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK); assert(!rev_dials && !hangups);

    rev_spp_ready(true); rev_dial();
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    uint8_t t[4]; wire_put(t,4,r.policy.token);
    ota_phone("check",W_CHECK,8,t,4); assert(queries==1); // Old ERROR, no overlapping AT.
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    ota_phone("check",W_CHECK,8,t,4); assert(queries==2 && !rev_dials && !hangups);

    rev_spp_ready(true); rev_dial(); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(rev_dials==1);
    setup_indicator(2); at_response(ESP_HF_AT_RESPONSE_CODE_OK); rev_clcc(3,3,reverse_number);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK); assert(queries==2 && !hangups);
    esp_spp_cb_param_t lost_spp={.close={.handle=1}};
    spp_deliver(ESP_SPP_CLOSE_EVT,&lost_spp);
    assert(queries==3 && !hfp_disconnects);
    rev_clcc(3,2,reverse_number); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(hangups==1); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
    assert(hangups==1);

    rev_spp_ready(true); rev_dial(); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    setup_indicator(3); at_response(ESP_HF_AT_RESPONSE_CODE_OK); rev_clcc(3,2,reverse_number);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    uint8_t frames[]={1,1};
    ota_phone("audio_start",W_AUDIO_START,reverse_sid,frames,sizeof frames);
    assert(!r.media.sid); // OWNED is not ANSWERED.
    sco_connected(true);
    call_indicator(1); setup_indicator(0); rev_clcc(3,0,reverse_number); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    ota_phone("audio_start",W_AUDIO_START,reverse_sid,frames,sizeof frames);
    assert(r.media.sid==reverse_sid && r.rev.token && !hangups);
    uint32_t first_token=r.rev.token, first_epoch=r.epoch;
    ota_flush();
    r.pcm.produced=10;
    sco_connected(false); assert(!r.media.sid);
    fake_ms+=999; sco_connected(true); assert(r.media.sid==reverse_sid && r.pcm.produced==10);
    wire_put(t,4,r.rev.token+1); ota_phone("hangup",W_HANGUP,reverse_sid,t,4); assert(!hangups);
    wire_put(t,4,r.rev.token); ota_phone("hangup",W_HANGUP,reverse_sid,t,4); assert(!r.media.sid);
    rev_clcc(3,0,reverse_number); at_response(ESP_HF_AT_RESPONSE_CODE_OK); assert(hangups==1);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK); call_indicator(0); assert(hangups==1);
    sco_connected(false); spp_deliver(ESP_SPP_CLOSE_EVT,&lost_spp);
    assert(radio_attach(1,r.owner) && radio_online(r.epoch) && r.epoch!=first_epoch);
    fake_ms+=1000;
    transport_bound(1); channel.ota=true;
    spp_channel_step(); ota_write_done(); ota_write_done();
    uint8_t empty=0;
    ota_phone("fw_query",W_FW_QUERY,0,&empty,0); ota_write_done();
    rev_dial(); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    setup_indicator(2); at_response(ESP_HF_AT_RESPONSE_CODE_OK); rev_clcc(3,3,reverse_number);
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(r.rev.token && r.rev.token!=first_token && rev_dials==2);
    wire_put(t,4,first_token); ota_phone("hangup",W_HANGUP,reverse_sid,t,4); assert(hangups==1);
    wire_frame_t old_epoch={.type=W_DIAL_CANCEL,.sid=reverse_sid};
    assert(!radio_reverse_command(first_epoch,&old_epoch,fake_ms) && !r.rev.stop);

    rev_spp_ready(true); r.prof=true; rev_bond=true;
    rev_dial(); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    fake_ms+=12000; setup_indicator(2); radio_tick(fake_ms);
    assert(!hfp_disconnects && !hangups);
    fake_ms+=2000; radio_tick(fake_ms); // End of unusable ATD slot, still busy on GSM.
    setup_indicator(0); fake_ms+=999; radio_tick(fake_ms); assert(!hfp_disconnects);
    ++fake_ms; radio_tick(fake_ms); spp_channel_step(); radio_tick(fake_ms);
    assert(!link.handle && hfp_disconnects==1);
    fake_ms+=2000; radio_tick(fake_ms); assert(!rev_connects && hfp_disconnects==1);
    fake_ms+=5999; radio_tick(fake_ms); assert(!rev_connects && hfp_disconnects==1);
    ++fake_ms; radio_tick(fake_ms); assert(!rev_connects && hfp_disconnects==2);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED); r.prof=true;
    fake_ms+=1499; radio_tick(fake_ms); assert(!rev_connects);
    ++fake_ms; radio_tick(fake_ms); assert(rev_connects==1);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED);
    rev_hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED);
    assert(!radio_attach(1,r.owner));
    call_indicator(0); setup_indicator(0);
    esp_hf_client_cb_param_t held={.call_held={.status=0}};
    hf_cb(ESP_HF_CLIENT_CIND_CALL_HELD_EVT,&held);
    assert(radio_attach(1,r.owner) && radio_online(r.epoch));
    assert(!hangups);
    rev_bond=false; update=NULL; boot=NULL;
    puts("SPP/radio reverse: FW_INFO gate, OTA/incoming exclusion, local CHUP and fresh SLC after AT drain");
}
