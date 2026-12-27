#!/usr/bin/env bash
# Build the trace firmware twice from scratch, in unrelated paths, for release_module.py to compare.
# Runs inside the pinned espressif/idf container (see .github/workflows/release.yml).
# Usage: IDF_COMMIT=<sha> build-firmware.sh <version> <checkout> <output directory>
set -euo pipefail
: "${IDF_PATH:?ESP-IDF environment is not set up}"
: "${IDF_COMMIT:?Set IDF_COMMIT to the expected ESP-IDF commit}"
version=${1:?version} checkout=${2:?checkout} out=${3:?output directory}

idf_version=$(idf.py --version)
if [[ "$idf_version" != 'ESP-IDF v5.5.6' ]]; then
    printf 'Expected ESP-IDF v5.5.6, got: %s\n' "$idf_version" >&2
    exit 1
fi
idf_commit=$(git -C "$IDF_PATH" rev-parse HEAD)
if [[ "$idf_commit" != "$IDF_COMMIT" ]]; then
    printf 'Expected ESP-IDF commit %s, got %s\n' "$IDF_COMMIT" "$idf_commit" >&2
    exit 1
fi

# The image enables ccache by default; the second build must not reuse objects of the first one.
export IDF_CCACHE_ENABLE=0 CCACHE_DISABLE=1
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

build() {
    local tree=$1 result=$2 file
    mkdir -p "$tree"
    cp -R "$checkout/firmware/esp32/." "$tree/"
    # Generated files override the defaults, so a tree that already has them is not a clean one.
    if [[ -e "$tree/build-trace" || -e "$tree/sdkconfig" ]]; then
        printf 'The checkout contains build results in firmware/esp32\n' >&2
        exit 1
    fi
    (cd "$tree" && idf.py -B build-trace -D SDKCONFIG=build-trace/sdkconfig \
        -D 'SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.trace' -D "PROJECT_VER=$version" build)
    for file in robby_module.bin bootloader/bootloader.bin partition_table/partition-table.bin \
        flasher_args.json sdkconfig; do
        install -D -m 644 "$tree/build-trace/$file" "$result/$file"
    done
}

build "$work/a/esp32" "$out/first"
build "$work/second/checkout/firmware/esp32" "$out/second"
