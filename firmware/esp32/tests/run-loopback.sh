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
if [ "${1:-}" = --build-only ]; then printf '%s\n' "$client"; exit 0; fi

# Resolve the compiler from the local cache only. Callers may override both jars
# and JAVA_HOME; the transported :core module sources themselves need only stdlib.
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
    v=2.2.10
    KOTLIN_STDLIB=$(jar "$k" kotlin-stdlib "$v")
    KOTLIN_COMPILER_CP=$(jar "$k" kotlin-compiler-embeddable "$v")
    for artifact in kotlin-script-runtime kotlin-daemon-embeddable; do
        KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$(jar "$k" "$artifact" "$v")"
    done
    KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$KOTLIN_STDLIB:$(jar "$k" kotlin-reflect 1.6.10)"
    KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$(jar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.0)"
    KOTLIN_COMPILER_CP="$KOTLIN_COMPILER_CP:$(jar org.jetbrains annotations 13.0)"
fi
: "${KOTLIN_STDLIB:?Set KOTLIN_STDLIB to the Kotlin standard library JAR}"
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
core=../../core/src/main/kotlin/com/sbkubric/robby/core/module
"$java" -cp "$KOTLIN_COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -Werror -no-stdlib -no-reflect -classpath "$KOTLIN_STDLIB" \
    "$core"/*.kt tests/Loopback.kt -d build-host/loopback.jar
exec "$java" -cp "build-host/loopback.jar:$KOTLIN_STDLIB" LoopbackKt "$client" "$@"
