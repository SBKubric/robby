#!/usr/bin/env bash
# Offline compile against the pinned SWIG sources and run native-free tests.
set -euo pipefail
shopt -s nullglob
root=$(cd -- "$(dirname -- "$0")/../.." && pwd)
: "${TMPDIR:?Set TMPDIR to a writable scratch directory}"
: "${PJSUA2_JAVA:?Set PJSUA2_JAVA to the Java source root containing org/pjsip/pjsua2}"
cache=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
javac=${JAVA_HOME:+$JAVA_HOME/bin/}javac
version=${KOTLIN_VERSION:-2.4.21}
work=$(mktemp -d "$TMPDIR/robby-sip-jvm.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$work"
jar() {
    local group=$1 artifact=$2 ver=$3
    local paths=("$cache/$group/$artifact/$ver"/*/"$artifact-$ver.jar")
    if [[ ${#paths[@]} -ne 1 ]]; then
        printf 'Expected one cached artifact %s:%s:%s\n' "$group" "$artifact" "$ver" >&2
        return 1
    fi
    printf '%s' "${paths[0]}"
}
compiler=$(jar org.jetbrains.kotlin kotlin-compiler-embeddable "$version")
stdlib=$(jar org.jetbrains.kotlin kotlin-stdlib "$version")
build_api=$(jar org.jetbrains.kotlin kotlin-build-tools-api "$version")
script=$(jar org.jetbrains.kotlin kotlin-script-runtime "$version")
reflect=$(jar org.jetbrains.kotlin kotlin-reflect 1.6.10)
daemon=$(jar org.jetbrains.kotlin kotlin-daemon-embeddable "$version")
coroutines=$(jar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.0)
annotations=$(jar org.jetbrains annotations 13.0)
junit=$(jar junit junit 4.13.2)
hamcrest=$(jar org.hamcrest hamcrest-core 1.3)
kotlin_test=$(jar org.jetbrains.kotlin kotlin-test "$version")
kotlin_junit=$(jar org.jetbrains.kotlin kotlin-test-junit "$version")

bindings=("$PJSUA2_JAVA"/org/pjsip/pjsua2/*.java)
if [[ ! -f "$PJSUA2_JAVA/org/pjsip/pjsua2/pjsua2JNI.java" || ${#bindings[@]} -le 100 ]]; then
    printf 'PJSUA2_JAVA does not contain the full PJSUA2 SWIG sources\n' >&2
    exit 1
fi
"$javac" --release 17 -Xlint:-deprecation -d "$work/bindings" "${bindings[@]}"
printf 'Compiled %s PJSUA2 Java sources\n' "${#bindings[@]}"

sip=com/sbkubric/robby/applets/sip
bridge=com/sbkubric/robby/core/bridge
main=("$root/core/src/main/kotlin/$bridge/CallBridge.kt" "$root/core/src/main/kotlin/$bridge/SipDirectory.kt" "$root/app/src/main/kotlin/$sip"/*.kt)
tests=("$root/app/src/test/kotlin/$sip"/*Test.kt)
[[ ${#tests[@]} -gt 0 ]]
core_tests=("$root/core/src/test/kotlin/$bridge/CallBridgeTest.kt" "$root/core/src/test/kotlin/$bridge/SipDirectoryTest.kt")
cp="$stdlib:$work/bindings:$junit:$hamcrest:$kotlin_test:$kotlin_junit"
"$java" -cp "$compiler:$stdlib:$build_api:$script:$reflect:$daemon:$coroutines:$annotations" \
    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 \
    -classpath "$cp" -d "$work/classes" "${main[@]}" "${tests[@]}" "${core_tests[@]}"
classes=("${bridge//\//.}.CallBridgeTest" "${bridge//\//.}.SipDirectoryTest")
for test in "${tests[@]}"; do
    name=${test##*/}
    classes+=("${sip//\//.}.${name%.kt}")
done
"$java" -cp "$work/classes:$cp" org.junit.runner.JUnitCore "${classes[@]}"
