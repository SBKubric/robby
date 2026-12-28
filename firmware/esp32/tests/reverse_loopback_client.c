// The module's side of ReverseLoopback.kt: ota_loopback_client.c, whose phone can also dial. reverse_call.c and radio.c are
// the firmware's own; what the phone reports and when is up to the peer.
#include "ota_loopback_client.c"

enum { PHONE_CLCC=1, PHONE_ATD=2, PHONE_CHUP=4, PHONE_NO_CHUP=8 }; // What the phone answers at once and by itself.
enum { ROWS_RIGHT, ROWS_OTHER_NUMBER, ROWS_TWO, ROWS_NONE, ROWS_INCOMING };
static unsigned habits=PHONE_CLCC|PHONE_ATD|PHONE_CHUP, rows;
static bool row_there;
static int row_status;
static unsigned seen_dials, seen_chups;

static void list_calls(void)
{
    if (row_there && rows!=ROWS_NONE) {
        if (rows==ROWS_INCOMING) clcc(3,row_status);
        else rev_clcc(3,row_status,rows==ROWS_OTHER_NUMBER ? "+73000000001" : reverse_number);
        if (rows==ROWS_TWO) rev_clcc(4,row_status,reverse_number);
    }
    at_response(ESP_HF_AT_RESPONSE_CODE_OK);
}

static void sound(bool up)
{
    esp_hf_client_cb_param_t e={.audio_stat={.sync_conn_handle=42,
        .state=up ? ESP_HF_CLIENT_AUDIO_STATE_CONNECTED : ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED}};
    memcpy(e.audio_stat.remote_bda,r.owner,sizeof r.owner);
    hf_cb(ESP_HF_CLIENT_AUDIO_STATE_EVT,&e);
}

static void phone_does(uint32_t what)
{
    switch (what) {
    case 0: // The call is over.
        row_there=false;
        if (r.setup>0) setup_indicator(0);
        if (r.call>0) call_indicator(0);
        break;
    case 1: row_status=0; row_there=true; call_indicator(1); setup_indicator(0); break;
    case 2: // Android 12 lists a call that it dials as ALERTING.
    case 3: row_status=3; row_there=true; setup_indicator(what); break;
    case 4: sound(true); break;
    case 5: sound(false); break;
    case 6: row_status=0; row_there=true; break; // Without a word of the indicators.
    default: assert(false);
    }
}

static bool reverse_turn(void)
{
    if (seen_dials!=rev_dials) {
        assert(++seen_dials==rev_dials);
        if (!dial_not_sent && (habits&PHONE_ATD)) { at_response(ESP_HF_AT_RESPONSE_CODE_OK); phone_does(2); }
        return true;
    }
    if (seen_queries!=queries && reverse_busy(&r.rev) && (habits&PHONE_CLCC)) {
        assert(++seen_queries==queries);
        list_calls();
        return true;
    }
    if (seen_chups>hangups) seen_chups=0; // The module has restarted.
    if (seen_chups!=hangups) {
        assert(++seen_chups==hangups);
        if (habits&PHONE_NO_CHUP) at_response(ESP_HF_AT_RESPONSE_CODE_ERR);
        else if (habits&PHONE_CHUP) { at_response(ESP_HF_AT_RESPONSE_CODE_OK); phone_does(0); }
        return true;
    }
    return false;
}

static bool reverse_command(char op, uint32_t arg)
{
    switch (op) {
    case 'P': // Another module and another phone, with nothing behind them.
        power_on();
        habits=PHONE_CLCC|PHONE_ATD|PHONE_CHUP; rows=ROWS_RIGHT;
        row_there=dial_not_sent=false;
        rev_dials=seen_dials=seen_chups=0;
        break;
    case 'p': phone_does(arg); break;
    case 'q': habits=arg; break;
    case '1': row_status=0; call_indicator(1); break; // The two halves of 'p' 1.
    case '0': setup_indicator(0); break;
    case 'n': rows=arg; break;
    case 'd': dial_not_sent=arg; break;
    case 'a': at_response(arg); break;
    case 'c': // The answer to a CLCC that has been held back.
        assert(seen_queries!=queries);
        seen_queries=queries;
        list_calls();
        break;
    case 'u': { // A number that the app's codec lets nobody send, right behind the decryption.
        wire_frame_t f={.type=W_DIAL,.sid=(r.rev.high_sid ? r.rev.high_sid : WIRE_OUT_SID)+1,.len=12};
        memcpy(f.body,"+03000000000",12);
        assert(radio_reverse_command(link.epoch,&f,fake_ms));
        break;
    }
    case 'Q': {
        char text[200];
        int n=snprintf(text,sizeof text,"dials=%u chups=%u busy=%d at=%d media=%d owned=%d answered=%d hfp=%u",
            rev_dials,hangups,reverse_busy(&r.rev),r.rev.at,r.media.sid!=0,r.rev.owned,r.rev.answered,hfp_disconnects);
        answer('R',text,n);
        break;
    }
    default: return false;
    }
    return true;
}

__attribute__((constructor)) static void with_reverse(void)
{
    dialling_phone=reverse_turn;
    more_commands=reverse_command;
}
