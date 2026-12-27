// Included by radio_test.c; exercise real SPP parsing and radio callbacks.
static void hangup_line(unsigned seq)
{
    const char *line=seq==2 ?
        "{\"v\":1,\"type\":\"hangup\",\"sid\":\"0000000000000008\",\"seq\":\"00000002\",\"data\":\"0RcgmtH5xEnfOBbcuWvWRqlIZig=\"}\n" :
        "{\"v\":1,\"type\":\"hangup\",\"sid\":\"0000000000000008\",\"seq\":\"00000003\",\"data\":\"g4gzZVbvEMUtzpzJt2ohLRVTP5Y=\"}\n";
    uint8_t bytes[256];
    size_t n=rec_put(bytes,sizeof bytes,CH_LINE,(const uint8_t *)line,strlen(line));
    assert(n);
    esp_spp_cb_param_t e={.data_ind={.handle=1,.data=bytes,.len=n}};
    spp_deliver(ESP_SPP_DATA_IND_EVT,&e);
}

static unsigned hangup_replies(enum wire_type type)
{
    radio_record_t rec;
    unsigned n=0;
    while (radio_record(link.epoch,&rec)) {
        if ((rec.type==W_ACK || rec.type==W_ERROR) && rec.body[0]==W_HANGUP) {
            assert(rec.type==type && rec.sid==8 && rec.len==5 && wire_get(rec.body+1,4)==1);
            ++n;
        }
    }
    return n;
}

static void hangup_phone(void)
{
    enum { ABSENT, DROPPED, LATE, TIMELY, NORMAL, DUPLICATE, LOST_DURING_CLCC, LATE_CLCC };
    const char *names[]={"absent", "dropped", "late", "timely", "normal", "duplicate", "lost-during-clcc", "late-clcc"};
    for (unsigned k=0;k<sizeof names/sizeof *names;++k) {
        if (k==DROPPED || k==NORMAL || k==DUPLICATE || k>=LOST_DURING_CLCC) own_call();
        else own_call_without_sco();
        if (k==DROPPED) sco_connected(false);
        uint64_t deadline=fake_ms+AT_MS;
        hangup_line(2);
        if (k==DROPPED) {
            assert(queries==3 && !hangups && hangup_replies(W_ERROR)==1);
            sco_connected(true);
        } else if (k<=TIMELY) {
            assert(queries==3 && !hangups && !hangup_replies(W_ERROR));
            if (k==TIMELY) {
                fake_ms=deadline-100;
                sco_connected(true);
                assert(queries==4);
            } else if (k==ABSENT) radio_tick(fake_ms=deadline);
            else { fake_ms=deadline; sco_connected(true); }
            if (k!=TIMELY) {
                assert(queries==3 && !hangups && hangup_replies(W_ERROR)==1);
                at_response(ESP_HF_AT_RESPONSE_CODE_OK); // No old result can issue CHUP.
            }
        } else {
            assert(queries==4 && !hangups);
            if (k==DUPLICATE) { hangup_line(3); assert(hangup_replies(W_ERROR)==1); }
            if (k==LOST_DURING_CLCC) { sco_connected(false); sco_connected(true); }
            if (k==LATE_CLCC) {
                radio_tick(fake_ms=deadline);
                assert(hangup_replies(W_ERROR)==1); // Even without a response, drain without CHUP.
            }
        }
        bool pass=k==TIMELY || k==NORMAL || k==DUPLICATE;
        if (pass || k>=LOST_DURING_CLCC) {
            clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        }
        if (pass) {
            assert(hangups==1 && !hangup_replies(W_ACK));
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            assert(hangup_replies(W_ACK)==1);
            if (k==NORMAL) { hangup_line(3); assert(hangup_replies(W_ERROR)==1); }
        } else if (k==LOST_DURING_CLCC) assert(hangup_replies(W_ERROR)==1);
        assert(hangups==pass && radio_healthy(link.epoch));
        cleanup_trace_drain();
        printf("hangup-phone/%s: CHUP=%u\n",names[k],hangups);
    }
}

static void hangup_vs_close(void)
{
    for (unsigned after=0;after<2;++after) {
        own_call(); hangup_line(2);
        assert(queries==4 && !hangups);
        if (after) { clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); at_response(ESP_HF_AT_RESPONSE_CODE_OK); }
        esp_spp_cb_param_t e={.close={.handle=1}};
        spp_post(ESP_SPP_CLOSE_EVT,&e);
        if (!after) clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(hangups==after); // Neither the revoked command nor an old CLCC can issue CHUP.
        spp_channel_step();
        if (!after) {
            assert(queries==5);
            clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        }
        peer_closed();
        assert(hangups==1);
        try_reopen(8,true);
        cleanup_trace_drain();
    }
    puts("hangup-close: either one phone CHUP or one automatic CHUP after fresh CLCC");
}

static void hangup_ambiguous_answer(void)
{
    // Each observed order can be a handset pickup even if ATA gets OK.
    for (unsigned order=0;order<2;++order) for (unsigned phone=0;phone<2;++phone) {
        bool setup_first=order==0;
        transport_reset(); start_ata(); transport_bound(1);
        link.cong=true;
        channel.wire.tcp_rx=2; // The fixture sent CHECK/ANSWER directly, not over Wire.
        if (setup_first) setup_indicator(0);
        else { call_indicator(1); setup_indicator(0); }
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        if (setup_first) { fake_ms+=20; call_indicator(1); }
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(answered());
        sco_connected(true);
        if (phone) hangup_line(2);
        else peer_closed();
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(!hangups && queries==3);
        if (phone) assert(hangup_replies(W_ERROR)==1);
        else try_reopen(8,true);
        cleanup_trace_drain();
    }
    puts("hangup-early: both CHUP paths reject call=1 or callsetup=0 before ATA OK");
}

static void next_call(uint64_t sid)
{
    call_indicator(0); setup_indicator(0); sco_connected(false);
    setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
    wire_frame_t cmd={.type=W_CHECK,.sid=sid,.len=4};
    wire_put(cmd.body,4,r.policy.token);
    radio_command(link.epoch,&cmd,fake_ms);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_INCOMING); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    cmd.type=W_ANSWER;
    radio_command(link.epoch,&cmd,fake_ms);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_INCOMING); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(answers==2 && !r.early_active); // The next ATA clears the prior mark.
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    call_indicator(1); setup_indicator(0);
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(r.policy.owner==sid);
    sco_connected(true);
}

static void hangup_next_call(void)
{
    for (unsigned reset=0;reset<3;++reset) {
        transport_reset(); start_ata(); transport_bound(1); link.cong=true;
        call_indicator(1); setup_indicator(0); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(answered() && r.early_active);
        sco_connected(true);
        if (reset) {
            if (reset==2) call_indicator(0); // No live call, so no automatic cleanup to clear the mark.
            peer_closed();
            if (reset==1) assert(!r.early_active && !hangups); // cleanup_clear
            try_reopen(8,true);
            assert(radio_online(link.epoch) && !r.early_active); // New Wire session.
            transport_bound(8); link.cong=true;
        }
        next_call(9);
        if (reset==1) {
            esp_spp_cb_param_t e={.close={.handle=8}};
            spp_deliver(ESP_SPP_CLOSE_EVT,&e);
        } else {
            wire_frame_t cmd={.type=W_HANGUP,.sid=9,.len=4};
            wire_put(cmd.body,4,r.policy.token);
            radio_command(link.epoch,&cmd,fake_ms);
        }
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(hangups==1);
        cleanup_trace_drain();
    }
    puts("hangup-reset: new ATA, cleanup completion and new Wire session clear early indication");
}

static void hangup_hfp_loss(void)
{
    own_call();
    hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
    spp_channel_step();
    assert(!hangups && !link.handle);
    cleanup_trace_drain();

    transport_reset(); r.owns=r.slc=true;
    r.call=1; r.setup=r.held=0; // Active before the channel, no ATA.
    assert(radio_attach(1,r.owner) && radio_online(1)); transport_bound(1);
    hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
    spp_channel_step();
    assert(!hangups && !link.handle);
    cleanup_trace_drain();
    puts("hangup-hfp-loss: owned vs unowned active call use different trace codes");
}
