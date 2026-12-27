#include "firmware_update.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "mbedtls/sha256.h"

static fw_update_t fw;
static uint8_t bytes[545], flash[2*FW_SECTOR];
static uint64_t now;
static bool live, idle, leased, base;
static int handles, writes, aborts, selections, failure;
static size_t erased_until;
static uint32_t reported_len;
static enum fw_selected selection;
static uint64_t clock_us(void) { return now; }
static bool alive(void) { return live; }
static bool acquire(void) { return leased = idle; }
static void release(void) { leased = false; }
static uint32_t slot(void) { return base ? 0x1f0000 : 0; }
static bool begin(void)
{
    if (failure == FW_WRITE) return false;
    writes=0; erased_until=0;
    ++handles;
    return true;
}
static bool write_block(const uint8_t *p, size_t n)
{
    assert(handles == 1 && (size_t)writes <= sizeof flash && n <= sizeof flash-(size_t)writes);
    if (failure == -FW_WRITE) return false;
    // Sequential OTA erases each touched sector once per handle, not once per block.
    while (erased_until < (size_t)writes+n) {
        memset(flash+erased_until,0xff,FW_SECTOR);
        erased_until+=FW_SECTOR;
    }
    for (size_t i=0; i<n; ++i) flash[(size_t)writes+i] &= p[i];
    writes += n;
    return true;
}
static bool read_block(uint32_t off, uint8_t *p, size_t n)
{
    if (failure == -2*FW_WRITE) return false;
    memcpy(p, flash+off, n); return true;
}
static bool end(void) { assert(handles-- == 1); return failure != FW_IMAGE; }
static void abort_image(void) { assert(handles-- == 1); ++aborts; }
static uint32_t verify(void) { return reported_len; }
static enum fw_selected select_slot(void) { ++selections; return selection; }
static fw_effects_t fx = {clock_us, alive, acquire, release, slot, begin, write_block,
                          read_block, end, abort_image, verify, select_slot};

static void start(void)
{
    now = 1000000; live = idle = base = true; leased = false;
    handles = writes = aborts = selections = failure = 0;
    reported_len = sizeof bytes; selection = FW_SELECTED_TARGET;
    memset(bytes, 0, sizeof bytes); memset(flash, 0, sizeof flash); // Dirty previous image.
    bytes[0] = 0xe9; bytes[1] = 1; bytes[29] = 1; // First segment covers all 256 descriptor bytes.
    bytes[32] = 0x32; bytes[33] = 0x54; bytes[34] = 0xcd; bytes[35] = 0xab;
    memcpy(bytes+48, "0.2.0-rc1", 9); memcpy(bytes+80, "robby_module", 12);
    fw_identity_t current = {.size=sizeof bytes, .version="0.2.0-rc1"};
    fw_init(&fw, &fx, &current);
    assert(fw_query(&fw));
    assert(fw.out.type == W_FW_INFO && fw.out.len == 47 && fw.out.body[1] == 9);
    fw_submitted(&fw, now); fw_completed(&fw, now);
}
static bool request(enum wire_type type, uint32_t id, uint32_t arg, size_t n, bool correct_sha)
{
    wire_frame_t f = {.type=type};
    wire_put(f.body, 4, id);
    if (type == W_FW_BEGIN) {
        f.len = 50; wire_put(f.body+4, 4, arg);
        assert(!mbedtls_sha256(bytes, sizeof bytes, f.body+8, 0));
        if (!correct_sha) f.body[8] ^= 1;
        f.body[40] = 9; memcpy(f.body+41, "0.2.0-rc1", 9);
    } else if (type == W_FW_DATA) {
        f.len = n+8; wire_put(f.body+4, 4, arg);
        memcpy(f.body+8, bytes+(arg < sizeof bytes ? arg : 0), n);
    } else f.len = 4;
    return fw_request(&fw, &f, now);
}
static void step(void) { fw_step(&fw); }
static void status(uint32_t id, unsigned phase, unsigned code, uint32_t next)
{
    assert(fw.out.type == W_FW_STATUS && fw.out.len == 10);
    assert(wire_get(fw.out.body, 4) == id && fw.out.body[4] == phase && fw.out.body[5] == code);
    assert(wire_get(fw.out.body+6, 4) == next);
    fw_submitted(&fw, now); fw_completed(&fw, now);
    if (!fw.active) fw_step(&fw); // Deferred abort runs in its own worker turn.
}
static void accept(bool sha_ok)
{
    assert(request(W_FW_BEGIN, 1, sizeof bytes, 0, sha_ok));
    assert(leased && handles == 0); // RX owns no flash calls.
    step(); status(1, 1, 0, 0);
}
static void transfer(bool sha_ok)
{
    accept(sha_ok);
    assert(request(W_FW_DATA, 1, 0, 512, true)); step(); status(1, 2, 0, 512);
    assert(request(W_FW_DATA, 1, 512, 33, true)); step(); status(1, 2, 0, sizeof bytes);
    assert(request(W_FW_END, 1, 0, 0, true));
    for (unsigned i=0; i<10; ++i) step();
}
static void nor_sector_and_bits(void)
{
    start();
    flash[0]=flash[1]=flash[FW_SECTOR]=0;
    uint8_t zero[FW_BLOCK]={0}, one=0xff;
    assert(begin() && write_block(zero,1));
    assert(flash[1]==0xff && flash[FW_SECTOR]==0); // Full touched sector only.
    writes=0; // Force a second program of the same byte, not an erase.
    assert(write_block(&one,1) && flash[0]==0);
    writes=FW_SECTOR;
    assert(write_block(&one,1) && flash[FW_SECTOR]==0xff);
    abort_image();
}

int main(void)
{
    nor_sector_and_bits();
    start(); accept(true);
    assert(request(W_FW_DATA,1,0,512,true)); step(); status(1,2,0,512);
    assert(request(W_FW_DATA,1,0,512,true)); step(); status(1,0x7f,FW_ORDER,0);
    assert(writes==512 && aborts==1);
    start(); transfer(true); status(1, 3, 0, sizeof bytes);
    assert(selections == 1 && !handles && !aborts && fw.switch_at == now && leased);
    fw_reset(&fw); assert(fw.switch_at == now); // CLOSE cannot undo selection.
    puts("OTA: READY → blocks/tail → verified SWITCHING; disconnect does not undo selection");

    start(); idle = false; assert(request(W_FW_BEGIN, 1, sizeof bytes, 0, true));
    step(); status(1, 0x7f, FW_CALL_BUSY, 0); assert(!leased && !handles);
    idle = true; assert(request(W_FW_BEGIN, 2, sizeof bytes, 0, true)); step(); status(2, 1, 0, 0);
    assert(request(W_FW_BEGIN, 3, sizeof bytes, 0, true)); step(); status(3, 0x7f, FW_UPDATE_BUSY, 0);
    assert(request(W_FW_DATA, 2, UINT32_MAX, 512, true)); step(); status(2, 0x7f, FW_ORDER, 0);
    assert(!leased && aborts == 1 && !handles && !writes);
    puts("OTA: busy race, second BEGIN, overflow/order and exactly one abort");

    start(); assert(request(W_FW_BEGIN, 1, FW_MAX_SIZE+1, 0, true));
    step(); status(1, 0x7f, FW_SIZE, 0); assert(!handles);
    start(); base = false; assert(request(W_FW_BEGIN, 1, sizeof bytes, 0, true));
    step(); status(1, 0x7f, FW_UPDATE_BUSY, 0); assert(!leased && !handles);
    start(); transfer(false); status(1, 0x7f, FW_SHA, 0); assert(!selections && aborts == 1);
    start(); ++reported_len; transfer(true); status(1, 0x7f, FW_IMAGE, 0); assert(!selections && !aborts);
    start(); bytes[80] = 'x'; accept(true);
    assert(request(W_FW_DATA, 1, 0, 512, true)); step(); status(1, 0x7f, FW_IMAGE, 0);
    assert(!writes && !selections && aborts == 1);
    start(); failure = FW_IMAGE; transfer(true); status(1, 0x7f, FW_IMAGE, 0); assert(!selections && !aborts);
    start(); failure = -2*FW_WRITE; transfer(true); status(1, 0x7f, FW_WRITE, 0); assert(aborts == 1);
    start(); failure = -FW_WRITE; accept(true);
    assert(request(W_FW_DATA, 1, 0, 512, true)); step(); status(1, 0x7f, FW_WRITE, 0); assert(aborts == 1);
    start(); failure = FW_WRITE; assert(request(W_FW_BEGIN, 1, sizeof bytes, 0, true));
    step(); status(1, 0x7f, FW_WRITE, 0); assert(!aborts);
    start(); selection = FW_SELECTED_CURRENT; transfer(true); status(1, 0x7f, FW_BOOT_SELECT, 0);
    assert(!fw.switch_at && !leased);
    start(); selection = FW_SELECTED_UNKNOWN; transfer(true);
    assert(fw.switch_at == now && !fw.out.type && leased);
    puts("OTA: size, slot eligibility, descriptor, SHA, image length and injected flash/select errors");

    start(); accept(true); now += 9999999; step(); assert(!fw.out.type);
    ++now; step(); status(1, 0x7f, FW_TIMEOUT, 0); assert(aborts == 1 && !leased);
    start(); accept(true); live = false; step(); step(); assert(aborts == 1 && !leased && !fw.out.type);
    fw_reset(&fw); assert(aborts == 1);
    start(); accept(true); assert(request(W_FW_DATA, 1, 0, 512, true)); step();
    fw_submitted(&fw, now);
    assert(request(W_FW_DATA, 1, 512, 33, true)); // Before WRITE_EVT for the preceding response.
    fw_completed(&fw, now); step(); status(1, 2, 0, sizeof bytes);
    puts("OTA: exact deadline, revoke and DATA before previous WRITE_EVT");
    assert(fw_version("9999.99.99-rc98", 15));
    assert(!fw_version("00.2.0",6) && !fw_version("0.0.0",5) && !fw_version("0.2.0-rc99",10));
    start(); bytes[29]=0; // Incidental descriptor bytes outside a truncated first segment.
    accept(true); assert(request(W_FW_DATA,1,0,512,true)); step(); status(1,0x7f,FW_IMAGE,0);
    assert(!writes && !request(W_FW_BEGIN,2,sizeof bytes,0,true));
    puts("OTA: early rejects truncated app descriptor and requires a fresh channel after IMAGE");
    return 0;
}
