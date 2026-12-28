// The module's side of FirmwareLoopback.kt: the firmware's own spp_channel.c, radio.c, channel.c, wire.c, setup.c and
// firmware_update.c under the fakes of radio_test.c. Only the flash, the bootloader and Bluetooth are fixtures. The
// peer owns the clock: nothing here waits, and every command is answered once the firmware has nothing left to do.
#define main radio_test_main
#include "radio_test.c"
#undef main
#include <stdlib.h>

// --- Flash and bootloader --------------------------------------------------------------------------------------------

enum ota_img { IMG_EMPTY, IMG_NEW, IMG_PENDING, IMG_VALID, IMG_INVALID, IMG_ABORTED };
static uint8_t slots[2][FW_SLOT_SIZE];
static enum ota_img img[2];
static unsigned running_slot, boot_slot;
static bool handle_open, restart_wanted;
static uint32_t written_bytes;
static unsigned begins, ends, aborts, selects, erases, restarts;
static bool recovery_tried; // Survives a restart, like the RTC memory.
static bool lose_info;           // A faulty module: it takes fw_query and loses its own answer.
static fw_update_t transfer;
static fw_boot_t trial;

static uint32_t le32(const uint8_t *p) { return p[0] | p[1]<<8 | p[2]<<16 | (uint32_t)p[3]<<24; }

// The length that esp_image_verify() reports for an unsigned ESP32 image; zero if it would refuse the image.
static uint32_t image_len(const uint8_t *p)
{
    if (p[0]!=0xe9 || !p[1] || p[1]>16 || p[12] || p[13] || p[23]>1) return 0;
    uint32_t at=24;
    uint8_t sum=0xef;
    for (unsigned i=0;i<p[1];++i) {
        if (at+8>FW_SLOT_SIZE) return 0;
        uint32_t n=le32(p+at+4);
        at+=8;
        if (n%4 || n>FW_SLOT_SIZE-at) return 0;
        for (uint32_t j=0;j<n;++j) sum^=p[at+j];
        at+=n;
    }
    at=(at+16)&~UINT32_C(15);
    if (at+32>FW_SLOT_SIZE || p[at-1]!=sum) return 0;
    if (!p[23]) return at;
    uint8_t digest[32];
    assert(!mbedtls_sha256(p,at,digest,0));
    return memcmp(digest,p+at,32) ? 0 : at+32;
}

static uint32_t flash_slot(void) { return img[running_slot]==IMG_VALID && boot_slot==running_slot ? FW_SLOT_SIZE : 0; }
static bool flash_begin(void)
{
    assert(!in_btc && !locked && !handle_open);
    ++begins;
    written_bytes=0;
    img[!running_slot]=IMG_EMPTY;
    return handle_open=true;
}
static bool flash_write(const uint8_t *p, size_t n)
{
    assert(!in_btc && !locked && handle_open && n && written_bytes+n<=FW_SLOT_SIZE);
    for (size_t i=0;i<n;++i,++written_bytes) {
        uint8_t *cell=&slots[!running_slot][written_bytes];
        if (written_bytes%FW_SECTOR==0) { memset(cell,0xff,FW_SECTOR); ++erases; }
        *cell&=p[i];
    }
    return true;
}
static bool flash_read(uint32_t off, uint8_t *p, size_t n)
{
    assert(off+n<=FW_SLOT_SIZE);
    memcpy(p,slots[!running_slot]+off,n);
    return true;
}
static uint32_t flash_verify(void) { return image_len(slots[!running_slot]); }
static bool flash_end(void) { assert(handle_open); handle_open=false; ++ends; return flash_verify()!=0; }
static void flash_abort(void) { assert(handle_open); handle_open=false; ++aborts; }
static enum fw_selected flash_select(void)
{
    assert(!handle_open);
    ++selects;
    if (!flash_verify()) return FW_SELECTED_CURRENT;
    boot_slot=!running_slot;
    img[boot_slot]=IMG_NEW;
    return FW_SELECTED_TARGET;
}
static uint64_t transfer_clock(void)
{
    if (lose_info && transfer.out.type==W_FW_INFO) transfer.out.type=0;
    return micros();
}
static const fw_effects_t flash_fx={transfer_clock,spp_firmware_alive,spp_firmware_acquire,radio_fw_release,
    flash_slot,flash_begin,flash_write,flash_read,flash_end,flash_abort,flash_verify,flash_select};

static bool dog_start(bool panic) { assert(panic==(img[running_slot]==IMG_PENDING)); return true; }
static bool dog_finish(void) { return true; }
static bool image_valid(void) { img[running_slot]=IMG_VALID; return true; }
static bool image_previous(void) { return img[!running_slot]==IMG_VALID; }
static void image_invalid(void)
{
    img[running_slot]=IMG_INVALID;
    if (image_previous()) boot_slot=!running_slot;
}
static enum fw_boot_state image_state(void)
{
    if (boot_slot!=running_slot) return img[running_slot]==IMG_VALID ? FW_BOOT_FALLBACK : FW_BOOT_UNUSUAL;
    return img[running_slot]==IMG_VALID ? FW_BOOT_VALID : img[running_slot]==IMG_PENDING ? FW_BOOT_PENDING : FW_BOOT_UNUSUAL;
}
static void rtc_dog_off(void) {}
static bool recovery_known(void) { return recovery_tried; }
static void recovery_note(void) { recovery_tried=true; }
static const fw_boot_effects_t boot_fx={micros,spp_firmware_alive,dog_start,dog_finish,
    image_valid,image_invalid,image_previous,image_state,rtc_dog_off,recovery_known,radio_fw_reserve_recovery,recovery_note};
static void want_restart(void) { restart_wanted=true; }

// --- Answers to the peer ---------------------------------------------------------------------------------------------

static unsigned seen_writes, seen_spp, seen_hfp, seen_queries, seen_answers;
static uint32_t next_handle;
static bool talking; // The phone's call: answered, not just ringing.
static bool (*dialling_phone)(void); // Set by reverse_loopback_client.c, like the next one.
static bool (*more_commands)(char, uint32_t);

static void answer(uint8_t type, const void *bytes, uint32_t n)
{
    uint8_t head[5]={type};
    wire_put(head+1,4,n);
    assert(fwrite(head,1,sizeof head,stdout)==sizeof head && fwrite(bytes,1,n,stdout)==n);
}

// The bootloader's choice, then app_main() without its hardware.
static void power_on(void)
{
    if (img[boot_slot]==IMG_PENDING) { img[boot_slot]=IMG_ABORTED; boot_slot=!boot_slot; }
    else if (img[boot_slot]==IMG_NEW) img[boot_slot]=IMG_PENDING;
    running_slot=boot_slot;
    handle_open=restart_wanted=reboot_started=false;
    update=NULL; boot=NULL;
    restart_plan=(fw_restart_t){0};
    transport_reset(); // Also starts the clock of the new boot.
    seen_writes=seen_spp=seen_hfp=0;
    seen_queries=queries; seen_answers=answers; talking=false;
    r.owns=true; r.owner[0]=0x12;
    fw_boot_init(&trial,&boot_fx);
    fw_identity_t current={.size=image_len(slots[running_slot])};
    assert(current.size && fw_descriptor(slots[running_slot],FW_MIN_SIZE,current.version));
    assert(!mbedtls_sha256(slots[running_slot],current.size,current.sha,0));
    fw_init(&transfer,&flash_fx,&current);
    spp_channel_firmware(&transfer,&trial,want_restart);
    if (trial.state==FW_BOOT_VALID || trial.state==FW_BOOT_PENDING) recovery_tried=false;
}

// One turn's effects: every write completes, every disconnect is confirmed.
static bool react(void)
{
    if (seen_writes!=spp_writes) {
        assert(++seen_writes==spp_writes);
        answer('D',spp_tx,spp_tx_len);
        esp_spp_cb_param_t e={.write={.handle=link.handle,.len=spp_tx_len}};
        spp_post(ESP_SPP_WRITE_EVT,&e);
        return true;
    }
    if (seen_spp!=spp_disconnects) {
        assert(++seen_spp==spp_disconnects);
        answer('X',"M",1);
        // Without a link of its own it is a channel that has been turned away.
        esp_spp_cb_param_t e={.close={.handle=link.closing ? link.closing : next_handle}};
        spp_post(ESP_SPP_CLOSE_EVT,&e);
        return true;
    }
    if (dialling_phone && dialling_phone()) return true;
    if (seen_queries!=queries && !(dialling_phone && reverse_busy(&r.rev))) {
        assert(++seen_queries==queries);
        clcc(2,talking ? ESP_HF_CURRENT_CALL_STATUS_ACTIVE : ESP_HF_CURRENT_CALL_STATUS_INCOMING);
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        return true;
    }
    if (seen_answers!=answers) {
        assert(++seen_answers==answers);
        talking=true;
        at_response(ESP_HF_AT_RESPONSE_CODE_OK);
        setup_indicator(0);
        call_indicator(1);
        return true;
    }
    if (seen_hfp!=hfp_disconnects) {
        assert(++seen_hfp==hfp_disconnects);
        hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED);
        return true;
    }
    if (restart_wanted) {
        ++restarts;
        answer('Z',NULL,0);
        power_on();
        return true;
    }
    return transfer.op || transfer.retire || transfer.out.type || link.query_pending ||
        atomic_load(&rd)!=atomic_load(&wr) || (link.epoch && radio_has_record(link.epoch));
}

static void settle(void)
{
    unsigned turns=0;
    do {
        assert(++turns<10000);
        radio_tick(fake_ms);
        spp_channel_step();
        if (lose_info && transfer.queried && !transfer.informed) transfer.out_by=0;
    } while (react());
}

static void input(uint8_t *out, size_t n) { if (fread(out,1,n,stdin)!=n) exit(feof(stdin) ? 0 : 1); }

static void deliver(const uint8_t *p, size_t n)
{
    static const size_t pieces[]={1,2,3,127,ESP_SPP_MAX_MTU,5,300};
    static unsigned turn;
    while (n && link.handle) {
        size_t part=pieces[turn++%(sizeof pieces/sizeof *pieces)];
        if (part>n) part=n;
        esp_spp_cb_param_t e={.data_ind={.handle=link.handle,.len=part,.data=(uint8_t *)p}};
        spp_post(ESP_SPP_DATA_IND_EVT,&e);
        settle();
        p+=part; n-=part;
    }
}

int main(int argc, char **argv)
{
    assert(argc==2);
    memset(slots,0xff,sizeof slots);
    FILE *base=fopen(argv[1],"rb");
    assert(base && fread(slots[0],1,FW_SLOT_SIZE,base) && !fclose(base));
    img[0]=IMG_VALID; // As the bootloader leaves the image installed over UART.
    power_on();
    static uint8_t bytes[4+WIRE_LINE];
    for (;;) {
        input(bytes,5);
        char op=bytes[0];
        uint32_t arg=wire_get(bytes+1,4);
        switch (op) {
        case 'H': // The owner's headset link with idle indicators.
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED);
            hfp_state(ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED);
            call_indicator(0);
            setup_indicator(0);
            esp_hf_client_cb_param_t held={.call_held={.status=0}};
            hf_cb(ESP_HF_CLIENT_CIND_CALL_HELD_EVT,&held);
            break;
        case 'O': {
            esp_spp_cb_param_t e={.srv_open={.status=ESP_SPP_SUCCESS,.handle=++next_handle}};
            memcpy(e.srv_open.rem_bda,r.owner,sizeof r.owner);
            spp_post(ESP_SPP_SRV_OPEN_EVT,&e);
            break;
        }
        case 'C': // The carrier is gone.
            if (link.handle) {
                esp_spp_cb_param_t e={.close={.handle=link.handle}};
                spp_post(ESP_SPP_CLOSE_EVT,&e);
            }
            break;
        case 'D':
            assert(arg<=sizeof bytes);
            input(bytes,arg);
            deliver(bytes,arg);
            break;
        case 'S': setup_indicator(arg); break;
        case 'I': { // An incoming call as a phone tells of it.
            esp_hf_client_cb_param_t ring={0};
            hf_cb(ESP_HF_CLIENT_RING_IND_EVT,&ring);
            setup_indicator(ESP_HF_CALL_SETUP_STATUS_INCOMING);
            hf_cb(ESP_HF_CLIENT_RING_IND_EVT,&ring);
            break;
        }
        case 'E': talking=false; setup_indicator(0); call_indicator(0); break;
        case 'M': lose_info=arg; break;
        case 'T':
            while (arg--) { ++fake_ms; settle(); }
            break;
        case 'F': // The slot that is not running.
            assert(arg<=FW_SLOT_SIZE);
            answer('F',slots[!running_slot],arg);
            break;
        case 'R': {
            char text[500];
            int n=snprintf(text,sizeof text,"state=%d window=%u ota=%d running=%u boot=%u valid=%d proved=%d queried=%d "
                "lease=%d begins=%u ends=%u aborts=%u selects=%u erases=%u written=%u switched=%d restarts=%u at=%u "
                "suppressed=%d queries=%u answers=%u hangups=%u invalid=%d",
                channel.state,channel.window,channel.ota,running_slot,boot_slot,img[running_slot]==IMG_VALID,trial.proved,
                transfer.queried,r.fw_lease,begins,ends,aborts,selects,erases,written_bytes,transfer.switch_at!=0,restarts,
                atomic_load(&live_spp),r.fw_suppressed,queries,answers,hangups,
                img[!running_slot]==IMG_INVALID);
            answer('R',text,n);
            break;
        }
        default: assert(more_commands && more_commands(op,arg));
        }
        settle();
        answer('.',NULL,0);
        assert(!fflush(stdout));
    }
}
