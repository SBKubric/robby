#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
: "${IDF_PATH:?Set IDF_PATH to ESP-IDF 5.5.6}"
mbed="$IDF_PATH/components/mbedtls/mbedtls"
python3 tests/firmware_artifacts_test.py
cmake -S "$mbed" -B build-host/mbedtls -DENABLE_PROGRAMS=OFF -DENABLE_TESTING=OFF
cmake --build build-host/mbedtls --target mbedcrypto -j 3
for test in wire policy setup pcm ulaw; do
    "${CC:-cc}" -std=c11 -Wall -Wextra -Werror -I main -I "$mbed/include" \
        "tests/${test}_test.c" "main/${test}.c" main/rec.c build-host/mbedtls/library/libmbedcrypto.a \
        -o "build-host/${test}_test"
    "build-host/${test}_test"
done
for test in pcm_drift pcm_burst pcm_latency uplink_pace uplink_stall channel channel_duplex; do
    "${CC:-cc}" -O2 -std=c11 -Wall -Wextra -Werror -I main -I "$mbed/include" \
        "tests/${test}_test.c" main/channel.c main/wire.c main/rec.c main/setup.c main/ulaw.c main/pcm.c \
        build-host/mbedtls/library/libmbedcrypto.a -o "build-host/${test}_test"
    "build-host/${test}_test"
done
"${CC:-cc}" -O2 -std=c11 -Wall -Wextra -Werror -DCONFIG_ROBBY_TRACE=1 -I main -I "$mbed/include" \
    tests/channel_test.c main/channel.c main/wire.c main/rec.c main/setup.c main/ulaw.c \
    build-host/mbedtls/library/libmbedcrypto.a -o build-host/channel_trace_test
build-host/channel_trace_test
"${CC:-cc}" -std=c11 -Wall -Wextra -Werror -I main -I "$mbed/include" \
    tests/reverse_call_test.c main/reverse_call.c build-host/mbedtls/library/libmbedcrypto.a -o build-host/reverse_call_test
build-host/reverse_call_test
for test in firmware_update firmware_boot; do
    "${CC:-cc}" -std=c11 -Wall -Wextra -Werror -I main -I "$mbed/include" \
        "tests/${test}_test.c" main/firmware_update.c main/wire.c build-host/mbedtls/library/libmbedcrypto.a \
        -o "build-host/${test}_test"
    "build-host/${test}_test"
done
sh tests/run-radio.sh

"${CC:-cc}" -std=c11 -Wall -Wextra -Werror -I main \
    tests/rfcomm_lab_test.c main/rec.c main/rfcomm_lab.c -o build-host/rfcomm_lab_test
build-host/rfcomm_lab_test

"${CC:-cc}" -std=c11 -Wall -Wextra -Werror -DCONFIG_ROBBY_TRACE=1 -DCONFIG_ROBBY_RFCOMM_LAB=1 \
    -I main -I build-host/radio-include \
    -isystem "$IDF_PATH/components/bt/host/bluedroid/api/include/api" \
    -isystem "$IDF_PATH/components/esp_common/include" \
    tests/rfcomm_transport_test.c main/rec.c -o build-host/rfcomm_transport_test
build-host/rfcomm_transport_test
