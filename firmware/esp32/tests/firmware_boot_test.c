#include "firmware_update.h"
#include <assert.h>
#include <stdio.h>

static uint64_t now;
static bool trusted, identity, arm_ok, transition_ok, mark_ok, previous;
static bool rtc_attempted, recovery_idle;
static unsigned panic_on, panic_off, marks, invalids, stops, resets, rtc_disabled, reservations;
static enum fw_boot_state state;
static uint64_t clock_us(void) { return now; }
static bool live(void) { return trusted; }
static bool watchdog_start(bool panic) { panic_on += panic; return arm_ok; }
static bool watchdog_finish(void) { ++panic_off; return transition_ok; }
static bool mark_valid(void) { ++marks; if (mark_ok) state = FW_BOOT_VALID; return mark_ok; }
static void mark_invalid(void) { assert(stops>=1); ++invalids; }
static bool prior(void) { return previous; }
static enum fw_boot_state get_state(void) { return state; }
static void disable_rtc(void) { ++rtc_disabled; }
static bool already_recovered(void) { return rtc_attempted; }
static bool reserve_recovery(void) { ++reservations; return recovery_idle; }
static void remember_recovery(void) { assert(!rtc_attempted); rtc_attempted=true; }
static const fw_boot_effects_t fx = {clock_us, live, watchdog_start, watchdog_finish,
    mark_valid, mark_invalid, prior, get_state, disable_rtc, already_recovered, reserve_recovery, remember_recovery};
static fw_boot_t b;
static void reset(enum fw_boot_state initial)
{
    now = 1; state = initial;
    trusted = identity = arm_ok = transition_ok = mark_ok = true;
    previous = rtc_attempted = recovery_idle = false;
    panic_on = panic_off = marks = invalids = stops = rtc_disabled = reservations = 0;
    fw_boot_init(&b,&fx);
}
static void stop_links(void) { ++stops; fw_boot_profiles_stopped(&b); }
static void restart(void) { ++resets; }
static bool profiles;
static bool profiles_open(void) { return profiles; }
int main(void)
{
    const fw_restart_effects_t power = {stop_links, profiles_open, restart};
    fw_restart_t r = {0};
    reset(FW_BOOT_PENDING);
    assert(panic_on == 1 && !panic_off && !b.bridge && rtc_disabled==1);
    now = 299999999; fw_boot_poll(&b,false,identity); // FINISH alone is not proof.
    assert(!marks && !b.restart_at);
    trusted = false; fw_boot_poll(&b,true,identity);
    assert(!marks && !b.restart_at);
    trusted = true; fw_boot_poll(&b,true,identity);
    assert(b.bridge && b.proved && marks == 1 && panic_off == 1 && !b.restart_at);

    reset(FW_BOOT_PENDING);
    now = 300000000; fw_boot_poll(&b,true,identity);
    assert(!marks && !b.bridge && b.restart_at == now && invalids == 0);
    fw_boot_poll(&b,true,identity); assert(invalids == 0);
    profiles=true; resets=0;
    fw_restart_plan(&r,b.restart_at,0,1000000);
    fw_restart_poll(&r,now,true,&power);
    assert(stops==1 && invalids==1 && resets==0); // Post disconnect before mark; don't need CLOSE yet.
    fw_boot_profiles_stopped(&b); assert(invalids==1);
    reset(FW_BOOT_PENDING); mark_ok = false;
    fw_boot_poll(&b,true,identity); assert(!b.bridge && b.restart_at && marks == 1 && !panic_off);
    reset(FW_BOOT_PENDING); transition_ok = false;
    fw_boot_poll(&b,true,identity); assert(!b.bridge && b.restart_at && panic_off == 1);
    state = FW_BOOT_PENDING; arm_ok = false; rtc_disabled=0;
    fw_boot_init(&b,&fx); fw_boot_poll(&b,true,identity);
    assert(!b.bridge && !b.proved && !b.armed && !rtc_disabled);
    state = FW_BOOT_VALID;
    fw_boot_init(&b,&fx);
    assert(b.bridge && !b.armed && rtc_disabled==1 && !b.restart_at);
    reset(FW_BOOT_PENDING); identity = false;
    fw_boot_poll(&b,true,identity); assert(!b.proved && !marks);

    reset(FW_BOOT_VALID);
    assert(b.bridge && !b.proved && !panic_on);
    now = 300000000; fw_boot_poll(&b,false,identity); assert(!b.restart_at && !invalids);
    fw_boot_poll(&b,true,identity); assert(b.proved && !marks);
    reset(FW_BOOT_UNUSUAL); fw_boot_poll(&b,true,identity);
    assert(!b.bridge && !b.restart_at && !invalids);
    previous = true; fw_boot_init(&b,&fx);
    assert(!b.bridge && b.restart_at && invalids==0);
    stop_links(); assert(invalids==1);
    puts("OTA boot: probe, 299999999/300000000 us, no seed rollback, watchdog transitions and fault paths");

    reset(FW_BOOT_FALLBACK);
    fw_boot_poll(&b,true,identity);
    fw_boot_recover(&b);
    assert(!b.bridge && !b.restart_at && !rtc_attempted && reservations==1);
    recovery_idle=true;
    fw_boot_recover(&b);
    assert(b.restart_at==now && rtc_attempted && !b.bridge && !invalids && reservations==2);
    fw_boot_init(&b,&fx); // Restart with the same anomalous selection and retained RTC marker.
    fw_boot_recover(&b);
    assert(!b.restart_at && rtc_attempted && !b.bridge && !invalids && reservations==2);
    puts("OTA fallback: waits for idle, reserves one RTC-guarded restart, then stays inhibited");

    r = (fw_restart_t){0};
    stops = resets = 0; profiles = true;
    fw_restart_plan(&r,100,1000000,2000000);
    fw_restart_poll(&r,1000099,false,&power); assert(!stops && !resets);
    fw_restart_poll(&r,1000100,false,&power); assert(stops == 1 && !resets);
    fw_restart_poll(&r,2000100,false,&power); assert(stops == 1 && resets == 1);
    r = (fw_restart_t){0};
    fw_restart_plan(&r,100,0,1000000);
    fw_restart_poll(&r,200,true,&power); assert(stops == 2 && resets == 1);
    profiles = false; fw_restart_poll(&r,201,true,&power); assert(resets == 2);
    puts("OTA reboot: writer grace, disconnect then callback or hard bound");
    return 0;
}
