#!/usr/bin/env bash
# Устанавливает ESP-IDF закреплённой версии вне репозитория (по умолчанию в /root/esp)
# и инструменты для ESP32. После этого: `. "$IDF_PATH/export.sh"` и `idf.py build`.
#
# Переменные:
#   ESP_ROOT   — куда ставить (по умолчанию $HOME/esp)
#   IDF_TAG    — версия ESP-IDF (закреплена: v5.5.6)
#   IDF_GITHUB_ASSETS — зеркало ассетов GitHub (по умолчанию dl.espressif.com/github_assets,
#                       т.к. release-ассеты GitHub могут быть недоступны)
set -euo pipefail

IDF_TAG="${IDF_TAG:-v5.5.6}"
ESP_ROOT="${ESP_ROOT:-$HOME/esp}"
IDF_DIR="$ESP_ROOT/esp-idf-$IDF_TAG"
export IDF_GITHUB_ASSETS="${IDF_GITHUB_ASSETS:-dl.espressif.com/github_assets}"

mkdir -p "$ESP_ROOT"
if [ ! -d "$IDF_DIR/.git" ]; then
  git clone --depth 1 --branch "$IDF_TAG" --recursive --shallow-submodules \
    https://github.com/espressif/esp-idf "$IDF_DIR"
else
  echo "ESP-IDF уже есть: $IDF_DIR"
fi

"$IDF_DIR/install.sh" esp32

echo
echo "Готово. Для сборки:"
echo "  . $IDF_DIR/export.sh"
echo "  cd spike/esp32-hfp/firmware && idf.py build"
