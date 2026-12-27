#!/bin/sh
# Build format-valid lab-only rollback and near-cap app images; never flash them.
set -eu
cd "$(dirname "$0")/.."
: "${1:?Usage: sh tests/build-ota-fixtures.sh /absolute/path/to/output}"
case "$1" in /*) root=$1;; *) echo 'Use an absolute output path' >&2; exit 2;; esac
: "${HEAVY_LOCK:?Set HEAVY_LOCK to the shared lock file for builds}"
export IDF_PY_BUILD_JOBS=3 MAKEFLAGS=-j3
work=$root/work
build() {
    name=$1 fixture=$2 version=$3
    flock "$HEAVY_LOCK" idf.py -B "$work" -D "SDKCONFIG=$work/sdkconfig" \
        -D 'SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.trace' \
        -D "PROJECT_VER=$version" -D "ROBBY_OTA_FIXTURE=$fixture" \
        -D "ROBBY_OTA_FIXTURE_PAD=${ROBBY_OTA_FIXTURE_PAD:-1250000}" build
    python3 tests/firmware_artifacts_test.py --build "$work" --version "$version"
    mkdir -p "$root/$name"
    cp "$work/robby_module.bin" "$root/$name/robby_module.bin"
}
build no-hfp NO_HFP 0.2.0-rc2
build no-wire NO_WIRE 0.2.0-rc3
build crash CRASH 0.2.0-rc4
build near-cap NEAR_CAP 0.2.0-rc5
python3 - "$root/near-cap/robby_module.bin" <<'PY'
import sys
from pathlib import Path
size = Path(sys.argv[1]).stat().st_size
if not 0x1d0000 <= size <= 0x1e0000:
    raise SystemExit(f'near-cap fixture size {size} is not within 64 KiB of the limit; adjust ROBBY_OTA_FIXTURE_PAD')
PY
