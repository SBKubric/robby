#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
: "${IDF_PATH:?Set IDF_PATH to ESP-IDF 5.5.6}"
mbed="$IDF_PATH/components/mbedtls/mbedtls"
crypto=build-host/mbedtls/library/libmbedcrypto.a
if [ ! -f "$crypto" ]; then sh tests/run-host.sh; fi
"${CC:-cc}" -std=c11 -Wall -Wextra -Werror -I main -I "$mbed/include" \
    tests/loopback_client.c main/channel.c main/rec.c main/wire.c main/setup.c main/ulaw.c main/pcm.c \
    "$crypto" -o build-host/loopback_client
client="$PWD/build-host/loopback_client"
sh tests/run-radio.sh --build-only tests/ota_loopback_client.c build-host/ota_loopback_client
sh tests/run-radio.sh --build-only tests/reverse_loopback_client.c build-host/reverse_loopback_client
if [ "${1:-}" = --build-only ]; then printf '%s\n' "$client"; exit 0; fi

# Resolve the compiler from the local cache only. Callers may override both jars
# (with KOTLIN_LIBS: coroutines and serialization cores) and JAVA_HOME.
if [ -z "${KOTLIN_COMPILER_CP:-}" ]; then
    cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
    jar() {
        artifact=$2
        for file in "$cache/$1/$artifact/$3/"*/"$artifact-$3.jar"; do
            if [ -f "$file" ]; then printf '%s' "$file"; return; fi
        done
        printf 'Missing cached jar: %s:%s:%s\n' "$1" "$artifact" "$3" >&2
        return 1
    }
    k=org.jetbrains.kotlin
    v=2.4.21 # As in gradle/libs.versions.toml, like the two libraries below.
    KOTLIN_STDLIB=$(jar "$k" kotlin-stdlib "$v")
    KOTLIN_COMPILER_CP=$(jar "$k" kotlin-compiler-embeddable "$v")
    for artifact in kotlin-script-runtime kotlin-daemon-embeddable kotlin-build-tools-api; do
        KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$(jar "$k" "$artifact" "$v")"
    done
    KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$KOTLIN_STDLIB:$(jar "$k" kotlin-reflect 1.6.10)"
    KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$(jar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.0)"
    KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$(jar org.jetbrains annotations 13.0)"
    # For the activity log's own types, which the update's entries come from, and for the link.
    KOTLIN_LIBS="$(jar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.11.0)"
    KOTLIN_LIBS="$KOTLIN_LIBS:$(jar org.jetbrains.kotlinx kotlinx-serialization-core-jvm 1.13.0)"
fi
: "${KOTLIN_STDLIB:?Set KOTLIN_STDLIB to the Kotlin standard library JAR}"
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
core=../../core/src/main/kotlin/com/sbkubric/robby/core
link=../../app/src/main/kotlin/com/sbkubric/robby/applets/module
libs="$KOTLIN_STDLIB:${KOTLIN_LIBS:?Set KOTLIN_LIBS to the coroutines and serialization core JARs}"
"$java" -cp "$KOTLIN_COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -Werror -no-stdlib -no-reflect -classpath "$libs" \
    "$core"/module/*.kt "$core"/module/update/*.kt "$core/log/ActivityLog.kt" "$core/applet/Applet.kt" "$core/applet/ParamValues.kt" \
    "$core/bridge/CallBridge.kt" "$core/bridge/BridgeAudioCounters.kt" \
    "$link/ModuleLink.kt" "$link/ModuleCalls.kt" "$link/ModuleAudio.kt" "$link/ModuleClosure.kt" "$link/ChannelLife.kt" \
    tests/Loopback.kt tests/FirmwareLoopback.kt tests/FirmwareLinkLoopback.kt tests/ReverseLoopback.kt -d build-host/loopback.jar
run() { "$java" -cp "build-host/loopback.jar:$libs" "$@"; }
# `ota [case…]`: only the firmware update. ROBBY_OTA_ASSETS: assets/module of an APK, to transfer its image instead of a synthetic one.
# `dial [case…]`: only the calls that the module dials.
if [ "${1:-}" = dial ]; then
    shift
    run ReverseLoopbackKt "$PWD/build-host/reverse_loopback_client" "$@"
    exit 0
fi
mode=${1:-all}
if [ "${1:-}" != ota ]; then
    run LoopbackKt "$client" "$@"
    [ "$#" -eq 0 ] || exit 0
else shift; fi
run FirmwareLoopbackKt "$PWD/build-host/ota_loopback_client" "$@"
[ "$mode" != all ] || run ReverseLoopbackKt "$PWD/build-host/reverse_loopback_client"
