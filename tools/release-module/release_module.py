#!/usr/bin/env python3
"""Release helper: tag version, module compatibility table, firmware image checks and release assets."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import sys
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parents[2]
COMPATIBILITY = ROOT / 'config/module-compatibility.json'

PROJECT = 'robby_module'
IDF_VERSION = 'v5.5.6'
IMAGE_MIN = 24 + 8 + 256  # image header, segment header, application descriptor
IMAGE_LIMIT = 0x1e0000  # 64 KiB below the size of an OTA slot
BOOTLOADER_LIMIT = 0x7000
SECTOR = 0x1000
APP = 'robby_module.bin'
MANIFEST = 'firmware.json'
# File of the build directory: flash offset.
FLASH_FILES = {
    APP: 0x20000,
    'bootloader/bootloader.bin': 0x1000,
    'partition_table/partition-table.bin': 0x8000,
}
BUILD_FILES = (*FLASH_FILES, 'flasher_args.json', 'sdkconfig')
# Label, type, subtype, offset, size.
PARTITIONS = [
    ('nvs', 1, 0x02, 0x9000, 0x6000),
    ('phy_init', 1, 0x01, 0xf000, 0x1000),
    ('otadata', 1, 0x00, 0x10000, 0x2000),
    ('ota_0', 0, 0x10, 0x20000, 0x1f0000),
    ('ota_1', 0, 0x11, 0x210000, 0x1f0000),
]
CONFIG_VALUES = {
    'IDF_TARGET': '"esp32"',
    'ESPTOOLPY_FLASHSIZE': '"4MB"',
    'PARTITION_TABLE_CUSTOM': 'y',
    'PARTITION_TABLE_CUSTOM_FILENAME': '"partitions.csv"',
    'PARTITION_TABLE_OFFSET': '0x8000',
    'BOOTLOADER_APP_ROLLBACK_ENABLE': 'y',
    'BOOTLOADER_WDT_ENABLE': 'y',
    'BOOTLOADER_WDT_TIME_MS': '9000',
    'BOOTLOADER_WDT_DISABLE_IN_USER_CODE': 'y',
    'ESP_INT_WDT': 'y',
    'ESP_INT_WDT_TIMEOUT_MS': '1000',
    'ESP_TASK_WDT_EN': 'y',
    'ESP_TASK_WDT_INIT': 'y',
    'ESP_TASK_WDT_TIMEOUT_S': '5',
    'ESP_SYSTEM_PANIC_SILENT_REBOOT': 'y',
    'SPI_FLASH_YIELD_DURING_ERASE': 'y',
    'APP_REPRODUCIBLE_BUILD': 'y',
    'ROBBY_TRACE': 'y',
}
CONFIG_DISABLED = (
    'BOOTLOADER_APP_ANTI_ROLLBACK',
    'BOOTLOADER_SKIP_VALIDATE_ALWAYS',
    'BOOTLOADER_SKIP_VALIDATE_IN_DEEP_SLEEP',
    'BOOTLOADER_SKIP_VALIDATE_ON_POWER_ON',
    'SECURE_BOOT',
    'SECURE_FLASH_ENC_ENABLED',
    'SECURE_SIGNED_APPS_NO_SECURE_BOOT',
    'ESP_TASK_WDT_PANIC',
    'APP_COMPILE_TIME_DATE',
    'APP_PROJECT_VER_FROM_CONFIG',
    'ROBBY_RFCOMM_LAB',
)
VERSION = re.compile(r'(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)(?:-rc([1-9][0-9]?))?')
BASELINE = '0.0.0'
COMPATIBILITY_LIMIT = 65536


class ReleaseError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise ReleaseError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


# Versions

def parse_version(text):
    """Sort key of a version, as FirmwareVersion in :core: a candidate precedes the final version of the same X.Y.Z."""
    match = VERSION.fullmatch(text) if isinstance(text, str) else None
    require(match and match[4] != '99', f'Not a canonical version X.Y.Z or X.Y.Z-rcN (N up to 98): {text!r}')
    return tuple(int(part) for part in match.groups(default='99'))


def parse_image_version(text):
    key = parse_version(text)
    require(key[:3] != (0, 0, 0), f'{BASELINE} is reserved for firmware without a version: {text!r}')
    return key


def tag_version(tag):
    require(tag.startswith('v'), f'Tag must look like vX.Y.Z or vX.Y.Z-rcN, got {tag!r}')
    major, minor, patch, candidate = parse_image_version(tag[1:])
    return {
        'name': tag[1:],
        'code': major * 10000 + minor * 100 + patch,
        'prerelease': 'true' if candidate != 99 else 'false',
    }


# JSON

def strict_json(data, where):
    def pairs(items):
        result = dict(items)
        require(len(result) == len(items), f'{where}: repeated key')
        return result

    try:
        return json.loads(data.decode('utf-8'), object_pairs_hook=pairs)
    except ValueError as error:
        raise ReleaseError(f'{where}: {error}') from error


def require_keys(value, keys, where):
    require(isinstance(value, dict) and set(value) == set(keys), f'{where}: expected exactly the keys {", ".join(keys)}')


def is_integer(value):
    return isinstance(value, int) and not isinstance(value, bool)


def pretty_json(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + '\n').encode()


# Compatibility table

def read_compatibility(data):
    """The rules of ModuleCompatibility in :core: whatever passes here must be readable by the app."""
    require(len(data) <= COMPATIBILITY_LIMIT, f'Compatibility: {len(data)} bytes, allowed {COMPATIBILITY_LIMIT}')
    root = strict_json(data, 'Compatibility')
    require_keys(root, ('schema', 'features'), 'Compatibility')
    require(is_integer(root['schema']) and root['schema'] == 1, f'Compatibility: unknown schema {root["schema"]!r}')
    features = root['features']
    require(isinstance(features, list), 'Compatibility: features must be a list')
    for feature in features:
        require_keys(feature, ('id', 'nameRu', 'minFirmware'), 'Compatibility feature')
        for key in ('id', 'nameRu'):
            require(isinstance(feature[key], str) and feature[key].strip(), f'Compatibility: bad {key} {feature[key]!r}')
        parse_version(feature['minFirmware'])
    names = [feature['id'] for feature in features]
    require(len(set(names)) == len(names), 'Compatibility: repeated id')
    return features


def compatibility_table(features):
    lines = ['## Совместимость с прошивкой внешнего модуля', '',
             '| Функция | Прошивка модуля не ниже |', '| --- | --- |']
    for feature in features:
        minimum = feature['minFirmware']
        if minimum == BASELINE:
            minimum += ' (включая работающий Wire v1 без номера версии)'
        # Any name is allowed, so it must not break the row.
        title = re.sub(r'([\\|])', r'\\\1', ' '.join(feature['nameRu'].split()))
        lines.append(f'| {title} | {minimum} |')
    return '\n'.join(lines) + '\n'


# Firmware build

def check_image(data, where):
    """Walk an ESP32 image the way the IDF bootloader does; the file must end exactly where the image ends."""
    require(len(data) >= 24 and data[0] == 0xe9, f'{where}: not an ESP image')
    segments, chip = data[1], struct.unpack_from('<H', data, 12)[0]
    require(chip == 0, f'{where}: built for another chip (ID {chip})')
    require(1 <= segments <= 16, f'{where}: bad segment count')
    position, checksum = 24, 0xef
    for _ in range(segments):
        require(position + 8 <= len(data), f'{where}: truncated')
        length = struct.unpack_from('<I', data, position + 4)[0]
        position += 8
        require(position + length <= len(data), f'{where}: truncated')
        for byte in data[position:position + length]:
            checksum ^= byte
        position += length
    position = (position + 16) // 16 * 16
    hashed = data[23] == 1
    require(len(data) == position + (32 if hashed else 0), f'{where}: file length differs from the image length')
    require(data[position - 1] == checksum, f'{where}: bad checksum')
    require(not hashed or hashlib.sha256(data[:position]).digest() == data[position:], f'{where}: bad appended hash')


def check_app(data, version):
    require(IMAGE_MIN <= len(data) <= IMAGE_LIMIT,
            f'{APP}: {len(data)} bytes, allowed {IMAGE_MIN}...{IMAGE_LIMIT}')
    check_image(data, APP)

    def text(offset, size):
        return data[32 + offset:32 + offset + size].split(b'\0')[0].decode('ascii', 'replace')

    require(struct.unpack_from('<I', data, 32)[0] == 0xabcd5432, f'{APP}: no application descriptor')
    require(text(48, 32) == PROJECT, f'{APP}: project {text(48, 32)!r}, expected {PROJECT!r}')
    require(text(16, 32) == version, f'{APP}: version {text(16, 32)!r}, expected {version!r}')
    require(text(112, 32) == IDF_VERSION, f'{APP}: built with ESP-IDF {text(112, 32)!r}, expected {IDF_VERSION!r}')


def check_partitions(data):
    rows, position = [], 0
    while data[position:position + 2] == b'\xaa\x50':
        kind, subtype, offset, size, label, flags = struct.unpack_from('<BBII16sI', data, position + 2)
        require(flags == 0, 'Partition table: unexpected flags')
        rows.append((label.rstrip(b'\0').decode('ascii', 'replace'), kind, subtype, offset, size))
        position += 32
    require(rows == PARTITIONS, f'Partition table differs from the expected layout: {rows}')
    checksum = b'\xeb\xeb' + b'\xff' * 14 + hashlib.md5(data[:position]).digest()
    require(data[position:position + 32] == checksum, 'Partition table: bad MD5 row')
    require(len(data) <= SECTOR and not data[position + 32:].strip(b'\xff'), 'Partition table: unexpected tail')


def check_config(text):
    config = dict(re.findall(r'^CONFIG_(\w+)=(.*)$', text, re.MULTILINE))
    wrong = [f'CONFIG_{key}={config.get(key, "n")}, expected {value}'
             for key, value in CONFIG_VALUES.items() if config.get(key) != value]
    wrong += [f'CONFIG_{key} must be off' for key in CONFIG_DISABLED if config.get(key, 'n') != 'n']
    require(not wrong, 'sdkconfig: ' + '; '.join(wrong))


def check_build(build, version):
    """Verify a build directory and return {file: bytes} of what goes to flash."""
    parse_image_version(version)
    for name in BUILD_FILES:
        require((build / name).is_file(), f'No {name} in {build}')
    files = {name: (build / name).read_bytes() for name in FLASH_FILES}
    check_config((build / 'sdkconfig').read_text())
    check_app(files[APP], version)
    bootloader = files['bootloader/bootloader.bin']
    require(len(bootloader) <= BOOTLOADER_LIMIT, f'Bootloader: {len(bootloader)} bytes, allowed {BOOTLOADER_LIMIT}')
    check_image(bootloader, 'Bootloader')
    # Bytes 2 and 3 of the header: flash mode, size and frequency.
    require(bootloader[2:4] == files[APP][2:4], 'Bootloader and application disagree on flash parameters')
    check_partitions(files['partition_table/partition-table.bin'])
    placed = {name: int(offset, 16) for offset, name in flasher_args(build)['flash_files'].items()}
    for name, offset in FLASH_FILES.items():
        require(placed.get(name) == offset, f'{name}: ESP-IDF places it at {placed.get(name)}, expected {offset:#x}')
    return files


def flasher_args(build):
    return strict_json((build / 'flasher_args.json').read_bytes(), 'flasher_args.json')


def compare_builds(first, second):
    require(first.resolve() != second.resolve(), 'Nothing to compare: the same directory twice')
    for name in BUILD_FILES:
        left, right = digest((first / name).read_bytes()), digest((second / name).read_bytes())
        require(left == right, f'Build is not reproducible: {name} is {left} and {right}')
        print(left, name)


def manifest(app, version):
    return pretty_json({'schema': 1, 'target': 'esp32', 'profile': 'trace', 'version': version,
                        'size': len(app), 'sha256': digest(app)})


def stage(build, version, staging):
    app = check_build(build, version)[APP]
    staging.mkdir(parents=True, exist_ok=True)
    require(not any(staging.iterdir()), f'{staging} is not empty')
    (staging / APP).write_bytes(app)
    (staging / MANIFEST).write_bytes(manifest(app, version))
    print(digest(app), len(app), staging / APP)


# APK and release assets

def check_apk(apk, compatibility, staging=None):
    """With a staging directory the APK must carry exactly its files, without one no firmware at all."""
    expected = {'compatibility.json': compatibility}
    if staging:
        expected.update((name, (staging / name).read_bytes()) for name in (APP, MANIFEST))
    prefix = 'assets/module/'
    with ZipFile(apk) as archive:
        names = sorted(name for name in archive.namelist() if name.startswith(prefix))
        require(names == sorted(prefix + name for name in expected), f'{apk}: unexpected module assets {names}')
        for name, data in expected.items():
            require(archive.read(prefix + name) == data, f'{apk}: {name} differs from the source file')


def asset_names(tag):
    return {
        'apk': f'robby-{tag}.apk',
        'image': f'robby-module-{tag}.bin',
        'sha256': f'robby-module-{tag}.bin.sha256',
        'manifest': f'robby-module-{tag}.json',
        'uart': f'robby-module-uart-{tag}.zip',
        'table': 'module-compatibility.md',
    }


def build_info(files, build, version, source_commit, idf_commit, container):
    return {
        'version': version,
        'sourceCommit': source_commit,
        'idfVersion': IDF_VERSION,
        'idfCommit': idf_commit,
        'container': container,
        'sdkconfigSha256': digest((build / 'sdkconfig').read_bytes()),
        'flash': flasher_args(build)['flash_settings'],
        'files': [{'file': Path(name).name, 'offset': f'{FLASH_FILES[name]:#x}', 'size': len(data),
                   'sha256': digest(data)} for name, data in files.items()],
    }


def uart_archive(target, files, build, info):
    entries = {Path(name).name: data for name, data in files.items()}
    entries['README.md'] = uart_instructions(info).encode()
    entries['build-info.json'] = pretty_json(info)
    entries['sdkconfig'] = (build / 'sdkconfig').read_bytes()
    with ZipFile(target, 'w') as archive:
        for name, data in sorted(entries.items()):
            # Fixed timestamps and permissions: the same build gives the same archive.
            entry = ZipInfo(name)
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, data, compress_type=ZIP_DEFLATED, compresslevel=9)


def uart_instructions(info):
    flash = info['flash']
    table = '\n'.join(f'| `{item["file"]}` | `{item["offset"]}` | {item["size"]} | `{item["sha256"]}` |'
                      for item in info['files'])
    regions = {item['file']: f'{item["offset"]} {item["size"]} {item["file"]}' for item in info['files']}
    sums = '\n'.join(f'{item["sha256"]}  {item["file"]}' for item in info['files'])
    template = Path(__file__).with_name('uart-instructions.md').read_text(encoding='utf-8')
    for key, value in {'VERSION': info['version'], 'FILES': table, 'SUMS': sums, 'APP': regions[APP],
                       'SHORT': next(item['sha256'][:8] for item in info['files'] if item['file'] == APP),
                       'READBACK': '\n'.join(f'same {region}' for region in regions.values()),
                       'MODE': flash['flash_mode'], 'FREQUENCY': flash['flash_freq'], 'SIZE': flash['flash_size']}.items():
        template = template.replace(f'@{key}@', value)
    return template


def make_assets(tag, build, staging, apk, out, source_commit, idf_commit, container):
    version = tag_version(tag)['name']
    files = check_build(build, version)
    app = files[APP]
    require((staging / APP).read_bytes() == app, 'Staged image differs from the build')
    require((staging / MANIFEST).read_bytes() == manifest(app, version), 'Staged manifest differs from the build')
    compatibility = COMPATIBILITY.read_bytes()
    check_apk(apk, compatibility, staging)
    names = asset_names(tag)
    out.mkdir(parents=True, exist_ok=True)
    require(not any(out.iterdir()), f'{out} is not empty')
    (out / names['apk']).write_bytes(apk.read_bytes())
    (out / names['image']).write_bytes(app)
    (out / names['sha256']).write_bytes(f'{digest(app)}  {names["image"]}\n'.encode())
    (out / names['manifest']).write_bytes(manifest(app, version))
    (out / names['table']).write_bytes(compatibility_table(read_compatibility(compatibility)).encode())
    uart_archive(out / names['uart'], files, build,
                 build_info(files, build, version, source_commit, idf_commit, container))


def check_assets(tag, published):
    expected = sorted(asset_names(tag).values())
    require(sorted(published) == expected, f'Published files {sorted(published)}, expected {expected}')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)

    command = commands.add_parser('version', help='print name, code and prerelease of a tag')
    command.add_argument('tag')

    commands.add_parser('table', help='check config/module-compatibility.json and print it as Markdown')

    command = commands.add_parser('compare', help='require two builds to be identical')
    command.add_argument('first', type=Path)
    command.add_argument('second', type=Path)

    command = commands.add_parser('stage', help='check a trace build and prepare the input of Gradle')
    command.add_argument('--build', type=Path, required=True)
    command.add_argument('--version', required=True)
    command.add_argument('--staging', type=Path, required=True)

    command = commands.add_parser('check-apk', help='check the module files inside an APK')
    command.add_argument('apk', type=Path)
    command.add_argument('--staging', type=Path, help='expected firmware; without it the APK must have none')

    command = commands.add_parser('assets', help='collect the files of a GitHub release')
    command.add_argument('--tag', required=True)
    for name in ('build', 'staging', 'apk', 'out'):
        command.add_argument('--' + name, type=Path, required=True)
    for name in ('source-commit', 'idf-commit', 'container'):
        command.add_argument('--' + name, required=True)

    command = commands.add_parser('check-assets', help='compare published file names, one per line on stdin')
    command.add_argument('tag')

    args = vars(parser.parse_args(argv))
    action = args.pop('command')
    if action == 'version':
        for key, value in tag_version(args['tag']).items():
            print(f'{key}={value}')
    elif action == 'table':
        sys.stdout.write(compatibility_table(read_compatibility(COMPATIBILITY.read_bytes())))
    elif action == 'compare':
        compare_builds(**args)
    elif action == 'stage':
        stage(**args)
    elif action == 'check-apk':
        check_apk(args['apk'], COMPATIBILITY.read_bytes(), args['staging'])
    elif action == 'assets':
        make_assets(**args)
    elif action == 'check-assets':
        check_assets(args['tag'], sys.stdin.read().split())


if __name__ == '__main__':
    try:
        main()
    except (ReleaseError, OSError) as error:
        raise SystemExit(f'error: {error}')
