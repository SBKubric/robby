#!/usr/bin/env python3
"""Offline checks for the partition layout and an optional IDF build (no serial I/O)."""
import argparse
import csv
import hashlib
import re
import struct
from pathlib import Path


LAYOUT = [
    ('nvs', 'data', 'nvs', 0x9000, 0x6000),
    ('phy_init', 'data', 'phy', 0xF000, 0x1000),
    ('otadata', 'data', 'ota', 0x10000, 0x2000),
    ('ota_0', 'app', 'ota_0', 0x20000, 0x1F0000),
    ('ota_1', 'app', 'ota_1', 0x210000, 0x1F0000),
]
NAMES = [(1, 2), (1, 1), (1, 0), (0, 0x10), (0, 0x11)]
LIMIT = 0x1E0000


def require(ok, message):
    if not ok:
        raise ValueError(message)


def layout(path):
    with path.open(newline='') as stream:
        rows = [r for r in csv.reader(stream) if r and not r[0].startswith('#')]
    require(all(len(r) == 6 and not r[5] for r in rows), 'unexpected partition flags/shape')
    require([(*r[:3], int(r[3], 0), int(r[4], 0)) for r in rows] == LAYOUT, 'wrong partition layout')
    print('OTA layout: NVS/PHY preserved; two aligned slots, two otadata sectors, 64 KiB reserve')


def app_check(app, expected_version):
    require(288 <= len(app) <= LIMIT, 'application size outside OTA limit')
    require(app[0] == 0xE9 and 1 <= app[1] <= 16 and app[12:14] == b'\0\0' and app[23] in (0, 1),
            'bad ESP32 image header')
    require(app[32:36] == b'\x32\x54\xcd\xab' and app[80:112].split(b'\0', 1)[0] == b'robby_module',
            'bad ESP32 image descriptor/project')
    version, nul, _ = app[48:80].partition(b'\0')
    require(nul and re.fullmatch(rb'(?:0|[1-9][0-9]{0,3})\.(?:0|[1-9][0-9]?)\.(?:0|[1-9][0-9]?)(?:-rc(?:[1-9]|[1-8][0-9]|9[0-8]))?', version)
            and not version.startswith((b'0.0.0-',)) and version != b'0.0.0', 'bad firmware version')
    if expected_version:
        require(version == expected_version.encode('ascii'), 'version differs from PROJECT_VER')
    off, checksum = 24, 0xEF
    for i in range(app[1]):
        require(off + 8 <= len(app), 'truncated segment header')
        addr, size = struct.unpack_from('<II', app, off)
        off += 8
        require(size % 4 == 0 and size <= len(app)-off and (i != 0 or size >= 256), 'invalid segment length')
        if 0x3F400000 <= addr < 0x3F800000 or 0x400D0000 <= addr < 0x40400000:
            require(off % 0x10000 == addr % 0x10000, 'bad ESP32 flash-mapped alignment')
        for byte in app[off:off+size]:
            checksum ^= byte
        off += size
    # Same image length boundaries as ESP-IDF 5.5.6 process_checksum and
    # process_appended_hash_and_sig, in the unsigned ESP32 configuration.
    through_checksum = (off+16) & ~15
    require(len(app) == through_checksum + 32*app[23], 'extra/truncated bytes outside IDF image length')
    require(app[through_checksum-1] == checksum, 'incorrect ESP image checksum')
    if app[23]:
        require(hashlib.sha256(app[:through_checksum]).digest() == app[through_checksum:], 'incorrect IDF appended hash')
    return version.decode('ascii')


def artifacts(build, expected_version):
    app_path = build/'robby_module.bin'
    boot_path = build/'bootloader/bootloader.bin'
    table_path = build/'partition_table/partition-table.bin'
    app, boot, table = [p.read_bytes() for p in (app_path, boot_path, table_path)]
    version = app_check(app, expected_version)
    require(0 < len(boot) <= 0x7000 and boot[0] == 0xE9, 'bootloader not contained in UART range')
    require(len(table) <= 4096 and len(table) >= 192, 'partition table not contained in its sector')
    for i, ((label, _, _, offset, size), (kind, subtype)) in enumerate(zip(LAYOUT, NAMES)):
        entry = struct.unpack_from('<HBBII16sI', table, i*32)
        require(entry == (0x50AA, kind, subtype, offset, size, label.encode().ljust(16, b'\0'), 0), 'partition-table.bin does not match layout')
    require(table[160:176] == b'\xEB\xEB'+b'\xFF'*14 and table[176:192] == hashlib.md5(table[:160]).digest()
            and all(b == 0xff for b in table[192:]), 'unexpected partition table trailer')
    cfg = dict(line.split('=', 1) for line in (build/'sdkconfig').read_text().splitlines() if line.startswith('CONFIG_'))
    needed = {
        'CONFIG_PARTITION_TABLE_CUSTOM': 'y', 'CONFIG_PARTITION_TABLE_CUSTOM_FILENAME': '"partitions.csv"',
        'CONFIG_PARTITION_TABLE_OFFSET': '0x8000', 'CONFIG_ESPTOOLPY_FLASHSIZE_4MB': 'y',
        'CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE': 'y', 'CONFIG_BOOTLOADER_WDT_ENABLE': 'y',
        'CONFIG_BOOTLOADER_WDT_TIME_MS': '9000', 'CONFIG_BOOTLOADER_WDT_DISABLE_IN_USER_CODE': 'y',
        'CONFIG_ESP_INT_WDT': 'y', 'CONFIG_ESP_INT_WDT_TIMEOUT_MS': '1000', 'CONFIG_ESP_TASK_WDT_EN': 'y',
        'CONFIG_ESP_TASK_WDT_INIT': 'y', 'CONFIG_ESP_TASK_WDT_TIMEOUT_S': '5',
        'CONFIG_ESP_SYSTEM_PANIC_SILENT_REBOOT': 'y', 'CONFIG_SPI_FLASH_YIELD_DURING_ERASE': 'y',
        'CONFIG_APP_REPRODUCIBLE_BUILD': 'y', 'CONFIG_ROBBY_TRACE': 'y',
    }
    off = ('CONFIG_APP_COMPILE_TIME_DATE', 'CONFIG_APP_PROJECT_VER_FROM_CONFIG', 'CONFIG_SECURE_BOOT',
           'CONFIG_SECURE_FLASH_ENC_ENABLED', 'CONFIG_SECURE_SIGNED_APPS_NO_SECURE_BOOT',
           'CONFIG_BOOTLOADER_APP_ANTI_ROLLBACK', 'CONFIG_ESP_TASK_WDT_PANIC', 'CONFIG_ROBBY_RFCOMM_LAB',
           'CONFIG_BOOTLOADER_SKIP_VALIDATE_IN_DEEP_SLEEP', 'CONFIG_BOOTLOADER_SKIP_VALIDATE_ON_POWER_ON',
           'CONFIG_BOOTLOADER_SKIP_VALIDATE_ALWAYS')
    for key, value in needed.items():
        require(cfg.get(key) == value, f'effective config: {key} must be {value}')
    for key in off:
        require(cfg.get(key) != 'y', f'effective config: {key} must be disabled')
    print(f'{version}  verified original image length {len(app)} B, OTA reserve {LIMIT-len(app)} B')
    for path, data in zip((app_path, boot_path, table_path), (app, boot, table)):
        print(f'{len(data):8} B  {hashlib.sha256(data).hexdigest()}  {path.relative_to(build)}')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--layout', type=Path, default=Path(__file__).resolve().parents[1]/'partitions.csv')
    cli.add_argument('--build', type=Path)
    cli.add_argument('--version')
    options = cli.parse_args()
    layout(options.layout)
    if options.build:
        artifacts(options.build, options.version)
