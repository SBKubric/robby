#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
: "${IDF_PATH:?Set IDF_PATH to ESP-IDF 5.5.6}"
idf="$IDF_PATH/components"
mbed="$idf/mbedtls/mbedtls"
include=build-host/radio-include
# Platform headers aren't host-buildable. Stub their few used APIs, but keep
# the real IDF Bluetooth callbacks, structs, enums and SPP configuration.
mkdir -p "$include/driver" "$include/freertos"
for header in driver/gpio.h esp_bt.h esp_timer.h freertos/FreeRTOS.h freertos/semphr.h freertos/task.h nvs.h sdkconfig.h esp_random.h; do
    touch "$include/$header"
done
test=tests/radio_test.c
build_radio() {
    out=$1
    shift
    "${CC:-cc}" -std=c11 -Wall -Wextra -Werror -Wno-unused-parameter \
        -I main -I "$include" -I "$mbed/include" \
        -isystem "$idf/bt/host/bluedroid/api/include/api" -isystem "$idf/esp_common/include" \
        "$@" "$test" main/policy.c main/setup.c main/pcm.c main/wire.c main/channel.c main/rec.c main/ulaw.c main/firmware_update.c main/reverse_call.c \
        build-host/mbedtls/library/libmbedcrypto.a -o "$out"
}
if [ "${1:-}" = --build-only ]; then # Another test over the same fakes: its source and the program to build.
    test=$2
    build_radio "$3"
    exit 0
fi
if [ "${1:-}" != trace ]; then
    build_radio build-host/radio_test
    build-host/radio_test "$@"
    [ "$#" -eq 0 ] || exit 0
fi
build_radio build-host/radio_trace_test -DCONFIG_ROBBY_TRACE=1
trace=$(build-host/radio_trace_test trace)
fault_line=$(awk '/^static bool op_expired\(/ { in_expiry=1 } in_expiry && /fault\(\);/ { print NR; exit }' main/radio.c)
if ! printf '%s\n' "$trace" | grep -Fxq "T 1900 fault $fault_line"; then
    echo 'Trace: missing fault record with the AT expiry call-site line' >&2
    exit 1
fi
if ! printf '%s\n' "$trace" | grep -Fxq 'T 100 clip' ||
    printf '%s\n' "$trace" | grep -Fq '987654321654321'; then
    echo 'Trace: CLIP must record the event without its digits' >&2
    exit 1
fi
echo 'Trace: AT expiry reports the fault call-site; CLIP records only the event'
overflow=$(build-host/radio_trace_test overflow)
if ! printf '%s\n' "$overflow" | awk '
    NR <= 64 && $0 == "T 100 ring" { next }
    NR == 65 && $0 == "T 100 lost 5" { next }
    NR == 66 && $0 == "T 200 ring" { next }
    { bad=1 }
    END { exit (bad || NR != 66) }
'; then
    echo 'Trace: buffered events, lost count or post-overflow recovery differ' >&2
    exit 1
fi
echo 'Trace: 64 queued events, 5 drops counted once, then normal recording resumes'
audio=$(build-host/radio_trace_test sco)
if ! printf '%s\n' "$audio" | awk '$1 == "T" && $3 == "audio_stats" {
    if (NF == 10 && $4 == 0 && $5 == 0 && $6 == 0 && $7 == 0 && $8 == 0 && $9 == 7 && $10 == 4) ok++
} END { exit (ok != 1) }'; then
    echo 'Trace: audio_stats must render seven fields and the expected SCO counters' >&2
    exit 1
fi
echo 'Trace: audio_stats seven fields, 7 received SCO buffers and 4 successful submissions'

spp_overflow=$(build-host/radio_trace_test spp-overflow)
printf '%s\n' "$spp_overflow" | grep -Fxq 'T 100 channel_close 11'
playout=$(build-host/radio_trace_test audio-start)
printf '%s\n' "$playout" | grep -Fxq 'T 1101 audio_playout 0 1 3 0'
printf '%s\n' "$playout" | grep -Fxq 'T 1101 audio_rtt 37 37 37 1'
printf '%s\n' "$playout" | grep -Fxq 'T 2101 audio_rtt 0 0 0 0'
echo 'Trace: audio_playout separates resync, late, evictions and latency trims; SPP overflow closes with code 11'
echo 'Trace: audio_rtt uses dispatch and BTC arrival, deduplicates ack and resets each interval'

auto_trace=$(for test in auto-owned auto-ata auto-no-right auto-denied auto-close-order auto-human-race \
    auto-wait-sco auto-extra-vetoes already-sent-chup hangup-hfp-loss; do build-host/radio_trace_test "$test" || exit; done)
auto_fields=$(printf '%s\n' "$auto_trace" | awk '$3 == "auto_hangup" {
    if (NF != 6 || $4 !~ /^[12]$/ || $5 !~ /^[01]$/ || $6 !~ /^[0-9]+$/) exit 1
    print $4, $5, $6
}')
if [ "$auto_fields" != '1 1 0
2 1 0
1 0 12
1 0 12
2 0 8
2 0 7
1 0 2
1 0 3
1 0 4
1 0 1
1 0 5
1 0 6
1 0 1
1 0 9
1 0 10
2 0 9
1 0 7
1 0 10
2 0 9
2 1 0
2 0 13
2 1 0
2 1 0
1 0 13
2 0 13
2 1 0
2 0 6
1 1 0
1 0 6
1 0 8
2 0 15
1 0 7
1 0 14
1 0 14
1 0 10
1 0 12' ]; then
    echo 'Trace: missing, repeated or incorrect auto_hangup result' >&2
    printf '%s\n' "$auto_fields" >&2
    exit 1
fi
echo 'Trace: auto_hangup has exactly one numeric result for each cleanup'

hangup_trace=$(for test in hangup-phone hangup-early; do build-host/radio_trace_test "$test" || exit; done)
hangup_codes=$(printf '%s\n' "$hangup_trace" | awk '$3 == "hangup_denied" {
    if (NF != 4 || $4 !~ /^[0-9]+$/) exit 1
    print $4
}')
if [ "$hangup_codes" != '6
6
6
14
14
6
9
13
13' ]; then
    echo 'Trace: missing, repeated or incorrect hangup_denied reason' >&2
    exit 1
fi
echo 'Trace: hangup_denied distinguishes no SCO, duplicate, CLCC timeout and early indicators'

acl_mode=$(build-host/radio_trace_test acl-mode)
if [ "$acl_mode" != 'T 0 acl_mode 0 0
T 7000 acl_mode 2 96
T 8500 acl_mode 0 0' ]; then
    echo 'Trace: ACL events must contain only the owner mode and interval' >&2
    exit 1
fi
echo 'Trace: owner ACL baseline and mode changes, no foreign link or address'

