#!/usr/bin/env bash
# Check the signature, application ID and version of a signed release APK.
# Usage: [EXPECTED_CERT_SHA256=<fingerprint>] verify-apk.sh <apk> <application ID> <versionName> <versionCode>
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
apk=${1:?apk} package=${2:?application ID} name=${3:?versionName} code=${4:?versionCode}
tools=$(printf '%s\n' "$ANDROID_HOME"/build-tools/* | sort -V | tail -n 1)

fail() {
    printf '%s: %s\n' "$apk" "$1" >&2
    exit 1
}

signature=$("$tools/apksigner" verify --verbose --print-certs "$apk") || fail 'signature is not valid'
grep -E 'Number of signers|certificate (DN|SHA-256 digest)' <<< "$signature" || true
grep -qx 'Number of signers: 1' <<< "$signature" || fail 'expected exactly one signer'
if grep -q 'CN=Android Debug' <<< "$signature"; then
    fail 'signed with the debug key'
fi
actual=$(sed -n 's/.*certificate SHA-256 digest: //p' <<< "$signature" | sort -u)
[[ "$actual" =~ ^[0-9a-f]{64}$ ]] || fail 'cannot read the certificate fingerprint'
# keytool prints the same fingerprint in upper case with colons.
expected=$(tr -d ': \n' <<< "${EXPECTED_CERT_SHA256:-}" | tr 'A-F' 'a-f')
if [[ -z "$expected" ]]; then
    printf '::warning::The signing certificate is not compared with anything: set the repository variable %s to %s\n' \
        ROBBY_CERT_SHA256 "$actual"
elif [[ "$actual" != "$expected" ]]; then
    fail "signed with certificate $actual, expected $expected"
fi

badging=$("$tools/aapt2" dump badging "$apk")
line=$(grep '^package: ' <<< "$badging")
printf '%s\n' "$line"
[[ "$line" == *" name='$package' "* ]] || fail "expected application ID $package"
[[ "$line" == *" versionCode='$code' "* ]] || fail "expected versionCode $code"
[[ "$line" == *" versionName='$name' "* ]] || fail "expected versionName $name"
[[ "$line" != *" split='"* ]] || fail 'split APK'
if grep -q '^application-debuggable' <<< "$badging"; then
    fail 'debuggable build'
fi
