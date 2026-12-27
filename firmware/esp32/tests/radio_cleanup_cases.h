// Included by radio_test.c after the production radio/SPP callbacks and fixtures.
static void try_reopen(uint32_t handle, bool ok)
{
    esp_spp_cb_param_t e={.srv_open={.handle=handle}};
    spp_deliver(ESP_SPP_SRV_OPEN_EVT,&e);
    assert(link.handle==(ok ? handle : 0));
    if (ok) assert(channel.state==CH_WAIT_SETUP);
}

static void hfp_state(esp_hf_client_connection_state_t state)
{
    esp_hf_client_cb_param_t e={.conn_stat={.state=state}};
    memcpy(e.conn_stat.remote_bda,r.owner,sizeof r.owner);
    hf_cb(ESP_HF_CLIENT_CONNECTION_STATE_EVT,&e);
}

static void cleanup_trace_drain(void)
{
#ifdef CONFIG_ROBBY_TRACE
    trace_drain();
#endif
}

static void auto_close_order(void)
{
    for (unsigned order=0;order<4;++order) {
        transport_reset(); start_ata(); transport_bound(1);
        if (order==2) {
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            call_indicator(1); setup_indicator(0); // Normal proof in flight.
            assert(queries==3);
        }
        esp_spp_cb_param_t e={.close={.handle=1}};
        if (order==3) {
            // A local channel fault precedes its CLOSE event. The HFP reply
            // can still arrive before the channel worker notices the fault.
            wire_frame_t duplicate={.type=W_ANSWER,.sid=8,.len=4};
            wire_put(duplicate.body,4,r.policy.token);
            radio_command(1,&duplicate,fake_ms);
            assert(!radio_healthy(1));
        } else spp_post(ESP_SPP_CLOSE_EVT,&e);
        if (order==1) { call_indicator(1); setup_indicator(0); }
        if (order==2) clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); // Drain the old proof.
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        if (order==0 || order==3) { setup_indicator(0); call_indicator(1); }
        sco_connected(true);
        spp_channel_step();
        assert(!link.handle && !hangups && !hfp_disconnects);
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(answers==1 && hangups==(order!=1)); // call=1 before OK bars cleanup.
        assert(queries==(order==1 ? 2u : order==2 ? 4u : 3u));
        try_reopen(8,true);
        cleanup_trace_drain();
    }
    puts("auto-close-order: pending proof drained; early call=1 vetoes cleanup before worker");
}

static void auto_human_race(void)
{
    for (unsigned closed=0;closed<2;++closed) {
        transport_reset(); start_ata(); transport_bound(1);
        if (closed) peer_closed();
        call_indicator(1); setup_indicator(0); sco_connected(true);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK); // AOSP may return OK even to an ineffective ATA.
        if (!closed) {
            clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            assert(answered()); // Do not change the ordinary bridge (§3.11.12).
            peer_closed();
        }
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(answers==1 && !hangups && !hfp_disconnects);
        assert(queries==(closed ? 2u : 3u));
        try_reopen(8,true);
        cleanup_trace_drain();
    }
    puts("auto-human-race: call=1 before ATA OK vetoes cleanup before and after ownership proof");
}

static void auto_wait_sco(void)
{
    for (unsigned owned=0;owned<2;++owned) for (unsigned late=0;late<2;++late) {
        uint64_t deadline;
        if (owned) {
            own_call_without_sco();
            fake_ms+=350;
            deadline=fake_ms+AT_MS;
            peer_closed();
        } else {
            transport_reset(); start_ata(); transport_bound(1);
            deadline=fake_ms+AT_MS;
            fake_ms+=350;
            peer_closed();
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            setup_indicator(0); call_indicator(1);
        }
        unsigned prior=owned ? 3 : 2;
        assert(queries==prior && !hangups); // No CLCC until SCO is up.
        try_reopen(7,false);
        // A CLCC result predating SCO must not be used, even if it matches.
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(queries==prior && !hangups);
        radio_tick(fake_ms=deadline-1);
        try_reopen(7,false);
        if (late) ++fake_ms; // Check the deadline in the event path, without a tick.
        sco_connected(true);
        assert(queries==prior+!late && !hangups);
        if (!late) {
            fake_ms+=20;
            clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
            at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        }
        assert(answers==1 && hangups==!late && !hfp_disconnects);
        try_reopen(8,true);
        cleanup_trace_drain();
    }
    puts("auto-wait-sco: fresh CLCC only after timely SCO, ATA budget not renewed by CLOSE");
}

static void auto_extra_vetoes(void)
{
    own_call(); peer_closed();
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    at_response(ESP_HF_AT_RESPONSE_CODE_ERR);
    assert(!hangups); try_reopen(8,true); cleanup_trace_drain();

    transport_reset(); start_ata(); transport_bound(1); peer_closed();
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    setup_indicator(0); sco_connected(true);
    fake_ms+=ANSWER_GAP_MS+1;
    call_indicator(1); // No tick between the deadline and the indicator.
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE); at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(queries==2 && !hangups); try_reopen(8,true); cleanup_trace_drain();

    own_call(); peer_closed();
    clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
    esp_hf_client_cb_param_t e={0};
    hf_cb(ESP_HF_CLIENT_RING_IND_EVT,&e); // No other indicators to veto independently.
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
    assert(!hangups); try_reopen(8,true); cleanup_trace_drain();
    puts("auto-extra-vetoes: CLCC ERROR, expired 150-ms gap and RING each veto CHUP");
}

static void auto_other_close(void)
{
    for (unsigned k=0;k<3;++k) {
        own_call();
        if (k==0) {
            fake_ms+=15000;
        } else {
            uint8_t invalid[]={0};
            esp_spp_cb_param_t e={.data_ind={.handle=1,.len=sizeof invalid,.data=invalid}};
            for (unsigned i=0;i<(k==1 ? 1u : IN_CAP);++i) spp_post(ESP_SPP_DATA_IND_EVT,&e);
        }
        spp_channel_step();
        assert(!link.handle && channel.state==CH_CLOSED && queries==4 && !hangups);
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(hangups==1);
        if (k==2) {
            try_reopen(7,false);
            radio_tick(fake_ms+=AT_MS); // No CHUP result; do not retry.
            assert(!r.slc && hfp_disconnects==1);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED);
        } else at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        try_reopen(8,true);
        assert(hangups==1);
        cleanup_trace_drain();
    }
    puts("auto-other-close: timeout, protocol error, overflow; CHUP reply timeout recovers without retry");
}

static void already_sent_chup(void)
{
    for (unsigned timeout=0;timeout<2;++timeout) {
        own_call();
        wire_frame_t cmd={.type=W_HANGUP,.sid=8,.len=4};
        wire_put(cmd.body,4,r.policy.token);
        radio_command(r.epoch,&cmd,fake_ms);
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        assert(hangups==1 && queries==4);
        peer_closed();
        try_reopen(7,false);
        if (timeout) {
            radio_tick(fake_ms+=AT_MS-1);
            assert(r.slc && !hfp_disconnects);
            try_reopen(7,false);
            radio_tick(++fake_ms);
            assert(!r.slc && hfp_disconnects==1);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED);
        } else at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        peer_closed();
        try_reopen(8,true);
        assert(hangups==1 && queries==4 && hfp_disconnects==timeout);
        cleanup_trace_drain();
    }
    puts("already-sent-chup: drain phone CHUP or repair at deadline, no retry after CLOSE");
}

static void auto_no_right(void)
{
    enum { HUMAN, ALREADY_ACTIVE, UNANSWERED, ATA_ERR, TOKEN_REVOKED };
    const char *names[]={"human", "already-active", "unanswered", "ata-error", "token-revoked"};
    for (unsigned k=0;k<sizeof names/sizeof *names;++k) {
        transport_reset();
        if (k>=ATA_ERR) { start_ata(); transport_bound(1); }
        else {
            r.owns=r.slc=true;
            r.call=k==ALREADY_ACTIVE; r.setup=r.held=0;
            assert(radio_attach(1,r.owner) && radio_online(1)); transport_bound(1);
            if (k!=ALREADY_ACTIVE) setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
            if (k==HUMAN) { call_indicator(1); setup_indicator(0); }
        }
        if (k==TOKEN_REVOKED) {
            // Another incoming sequence while waiting on our old ATA.
            setup_indicator(0);
            fake_ms+=ANSWER_GAP_MS-1;
            setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
            assert(!r.policy.token);
        }
        sco_connected(true); // SCO alone must not grant ownership.
        unsigned before=queries;
        peer_closed();
        if (k>=ATA_ERR) {
            assert(r.slc && !hfp_disconnects);
            try_reopen(7,false);
            at_response(k==ATA_ERR ? ESP_HF_AT_RESPONSE_CODE_ERR : ESP_HF_AT_RESPONSE_CODE_OK);
        }
        // Even a misleading active single entry cannot create authority.
        if (k!=UNANSWERED) { call_indicator(1); setup_indicator(0); }
        clcc(2,ESP_HF_CURRENT_CALL_STATUS_ACTIVE);
        assert(!hangups && queries==before && !hfp_disconnects && answers==(k>=ATA_ERR));
        try_reopen(8,true);
        cleanup_trace_drain();
        printf("auto-no-right/%s: no CHUP\n",names[k]);
    }
}

static void auto_denied(void)
{
    enum { INDEX, OUTGOING, HELD, SECOND, CONFERENCE, NO_SCO, ENDED, CLCC_TIMEOUT, HFP_LOST,
           ATA_TIMEOUT, REUSED_INDEX, ENC_LOST, NEVER_ACTIVE };
    const char *names[]={"index", "outgoing", "held", "second", "conference", "no-sco", "ended",
                         "clcc-timeout", "hfp-lost", "ata-timeout", "reused-index", "enc-lost", "never-active"};
    for (unsigned k=0;k<sizeof names/sizeof *names;++k) {
        if (k==ATA_TIMEOUT || k==NEVER_ACTIVE) { transport_reset(); start_ata(); transport_bound(1); }
        else own_call();
        if (k==ATA_TIMEOUT) fake_ms+=AT_MS-100; // CLOSE must not renew the ATA budget.
        peer_closed();
        try_reopen(7,false);
        esp_hf_client_cb_param_t e={.clcc={.idx=k==INDEX ? 3 : 2,
            .dir=k==OUTGOING ? ESP_HF_CURRENT_CALL_DIRECTION_OUTGOING : ESP_HF_CURRENT_CALL_DIRECTION_INCOMING,
            .status=k==HELD ? ESP_HF_CURRENT_CALL_STATUS_HELD : ESP_HF_CURRENT_CALL_STATUS_ACTIVE,
            .mpty=k==CONFERENCE ? ESP_HF_CURRENT_CALL_MPTY_TYPE_MULTI : ESP_HF_CURRENT_CALL_MPTY_TYPE_SINGLE}};
        if (k==NO_SCO) sco_connected(false);
        if (k==ENDED || k==REUSED_INDEX) call_indicator(0);
        if (k==REUSED_INDEX) call_indicator(1);
        if (k==HFP_LOST) hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
        if (k==ENC_LOST) {
            esp_bt_gap_cb_param_t gap={.enc_chg={.enc_mode=ESP_BT_ENC_MODE_OFF}};
            gap_cb(ESP_BT_GAP_ENC_CHG_EVT,&gap);
        }
        if (k!=ENDED && k!=ATA_TIMEOUT && k!=NEVER_ACTIVE) hf_cb(ESP_HF_CLIENT_CLCC_EVT,&e);
        if (k==SECOND) clcc(3,ESP_HF_CURRENT_CALL_STATUS_HELD);
        bool bounce=k==CLCC_TIMEOUT || k==HFP_LOST || k==ATA_TIMEOUT || k==ENC_LOST;
        if (k==NEVER_ACTIVE) at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        if (k==CLCC_TIMEOUT || k==ATA_TIMEOUT || k==NEVER_ACTIVE) {
            radio_tick(fake_ms=100+AT_MS-1);
            assert(r.slc && !hfp_disconnects);
            radio_tick(++fake_ms);
        }
        if (k!=NEVER_ACTIVE) at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        if (k==NO_SCO) {
            unsigned q=queries;
            sco_connected(true);
            assert(queries==q); // Later SCO cannot revive a failed CLCC decision.
        }
        assert(!hangups && !r.cleanup.reason && !r.policy.owner && !r.policy.token);
        assert(r.slc!=bounce && hfp_disconnects==(k==CLCC_TIMEOUT || k==ATA_TIMEOUT || k==ENC_LOST));
        if (bounce) {
            try_reopen(8,false);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED);
        }
        try_reopen(9,true);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK); // Stale result does not revive permission.
        assert(!hangups);
        cleanup_trace_drain();
        printf("auto-denied/%s: no CHUP, reopened\n",names[k]);
    }
}
