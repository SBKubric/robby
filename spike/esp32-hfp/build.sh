#!/usr/bin/env bash
# Собирает прошивку спайка и кладёт готовые образы в spike/esp32-hfp/bin/.
#   bash spike/esp32-hfp/build.sh            # сборка + bin/
# Нужен ESP-IDF v5.5.6 (см. setup-idf.sh); IDF_PATH по умолчанию $HOME/esp/esp-idf-v5.5.6.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
IDF_PATH="${IDF_PATH:-$HOME/esp/esp-idf-v5.5.6}"
# shellcheck disable=SC1091
. "$IDF_PATH/export.sh" > /dev/null

cd "$HERE/firmware"
idf.py build
idf.py size

OUT="$HERE/bin"
mkdir -p "$OUT"
cp build/bootloader/bootloader.bin "$OUT/bootloader.bin"
cp build/partition_table/partition-table.bin "$OUT/partition-table.bin"
cp build/robby-esp32-hfp-spike.bin "$OUT/robby-esp32-hfp-spike-app.bin"
# Один образ с адреса 0x0: bootloader @0x1000, таблица разделов @0x8000, приложение @0x10000.
# Промежутки (в т.ч. NVS @0x9000) заполняются 0xFF, т.е. прошивка образа стирает настройки и сопряжение.
python -m esptool --chip esp32 merge_bin -o "$OUT/robby-esp32-hfp-spike.bin" \
  --flash_mode dio --flash_freq 40m --flash_size 4MB \
  0x1000 "$OUT/bootloader.bin" 0x8000 "$OUT/partition-table.bin" 0x10000 "$OUT/robby-esp32-hfp-spike-app.bin"
(cd "$OUT" && sha256sum bootloader.bin partition-table.bin robby-esp32-hfp-spike-app.bin robby-esp32-hfp-spike.bin > SHA256SUMS)
ls -l "$OUT"
