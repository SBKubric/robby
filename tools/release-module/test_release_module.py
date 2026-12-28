#!/usr/bin/env python3
"""Tests of release_module.py, publish.sh and the UART instructions. Run: python3 tools/release-module/test_release_module.py"""

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

sys.dont_write_bytecode = True
import release_module as release
from release_module import ReleaseError

VERSION = '0.2.0-rc1'
TAG = 'v' + VERSION


def esp_image(payload, chip=0, flash=b'\x02\x20', hashed=True):
    header = b'\xe9\x01' + flash + struct.pack('<IB3sHBHH4sB', 0x40080000, 0xee, b'\0' * 3, chip, 0, 0, 399, b'\0' * 4,
                                              hashed)
    body = header + struct.pack('<II', 0x3f400020, len(payload)) + payload
    checksum = 0xef
    for byte in payload:
        checksum ^= byte
    body += b'\0' * (15 - len(body) % 16) + bytes([checksum])
    return body + (hashlib.sha256(body).digest() if hashed else b'')


def app_image(version=VERSION, project='robby_module', idf='v5.5.6', extra=1000, **options):
    descriptor = struct.pack('<II8s32s32s16s16s32s32s80s', 0xabcd5432, 0, b'', version.encode(), project.encode(), b'',
                             b'', idf.encode(), b'\x11' * 32, b'')
    return esp_image(descriptor + bytes(range(256)) * (extra // 256) + b'\x5a' * (extra % 256), **options)


def partition_table(rows=None):
    data = b''.join(struct.pack('<2sBBII16sI', b'\xaa\x50', kind, subtype, offset, size, label.encode(), 0)
                    for label, kind, subtype, offset, size in rows or release.PARTITIONS)
    data += b'\xeb\xeb' + b'\xff' * 14 + hashlib.md5(data).digest()
    return data.ljust(0xc00, b'\xff')


def sdkconfig(**changes):
    values = {**release.CONFIG_VALUES, **changes}
    lines = [f'CONFIG_{key}={value}' if value else f'# CONFIG_{key} is not set' for key, value in values.items()]
    return '\n'.join(lines + ['# CONFIG_SECURE_BOOT is not set', ''])


def write_build(path, version=VERSION, app=None, table=None, config=None, app_offset='0x20000', bootloader=None):
    (path / 'bootloader').mkdir(parents=True)
    (path / 'partition_table').mkdir()
    (path / 'robby_module.bin').write_bytes(app or app_image(version))
    (path / 'bootloader/bootloader.bin').write_bytes(bootloader or esp_image(b'boot' * 100))
    (path / 'partition_table/partition-table.bin').write_bytes(table or partition_table())
    (path / 'sdkconfig').write_text(config or sdkconfig())
    (path / 'flasher_args.json').write_text(json.dumps({
        'flash_settings': {'flash_mode': 'dio', 'flash_size': '4MB', 'flash_freq': '40m'},
        'flash_files': {'0x1000': 'bootloader/bootloader.bin', '0x8000': 'partition_table/partition-table.bin',
                        app_offset: 'robby_module.bin', '0x10000': 'ota_data_initial.bin'},
    }))
    return path


def write_apk(path, files):
    with ZipFile(path, 'w') as archive:
        archive.writestr('classes.dex', b'dex')
        for name, data in files.items():
            archive.writestr('assets/module/' + name, data)
    return path


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.tmp = Path(directory.name)

    def run_quiet(self, *arguments):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            release.main([str(argument) for argument in arguments])
        return output.getvalue()

    def rejects(self, pattern, function, *arguments):
        with self.assertRaisesRegex(ReleaseError, pattern):
            function(*arguments)


class VersionTest(ReleaseTest):
    def test_tag(self):
        for tag, name, code, prerelease in (
                ('v0.1.0', '0.1.0', 100, 'false'),
                ('v0.2.0-rc1', '0.2.0-rc1', 200, 'true'),
                ('v0.2.0-rc98', '0.2.0-rc98', 200, 'true'),
                ('v0.2.0', '0.2.0', 200, 'false'),
                ('v1.2.3', '1.2.3', 10203, 'false'),
                ('v9999.99.99', '9999.99.99', 99999999, 'false')):
            with self.subTest(tag):
                self.assertEqual(self.run_quiet('version', tag),
                                 f'name={name}\ncode={code}\nprerelease={prerelease}\n')

    def test_bad_tag(self):
        for tag in ('', 'v', '0.2.0', 'V0.2.0', 'v0.2', 'v0.2.0.1', 'v0.100.0', 'v0.2.100', 'v10000.0.0', 'v01.2.0',
                    'v0.02.0', 'v0.2.00', 'v0.0.0', 'v0.0.0-rc1', 'v0.2.0-rc', 'v0.2.0-rc0', 'v0.2.0-rc01', 'v0.2.0-rc99',
                    'v0.2.0-rc100', 'v0.2.0-RC1', 'v0.2.0rc1', 'v0.2.0-beta1', 'v0.2.0-rc1\n', ' v0.2.0', 'v0.2.0\n',
                    'v0.2.٠', 'v0.2.0;id'):
            with self.subTest(tag):
                self.rejects('.', release.tag_version, tag)

    def test_order(self):
        versions = ['0.1.99', '0.2.0-rc1', '0.2.0-rc2', '0.2.0-rc10', '0.2.0', '0.2.1-rc1', '0.10.0', '1.0.0']
        self.assertEqual(sorted(reversed(versions), key=release.parse_version), versions)


class CompatibilityTest(ReleaseTest):
    def feature(self, **changes):
        return {'id': 'a', 'nameRu': 'А', 'minFirmware': '0.0.0', **changes}

    def data(self, *features, **changes):
        return json.dumps({'schema': 1, 'features': list(features), **changes}).encode()

    def test_repository_file(self):
        features = release.read_compatibility(release.COMPATIBILITY.read_bytes())
        self.assertEqual([(feature['id'], feature['nameRu']) for feature in features],
                         [('incoming_bridge', 'Мост входящих звонков'),
                          ('firmware_update', 'Обновление прошивки из Robby'),
                          ('reverse_bridge', 'Обратный мост')])
        table = self.run_quiet('table')
        for feature in features:
            self.assertRegex(table, rf'(?m)^\| {feature["nameRu"]} \| {feature["minFirmware"]}[ (]')

    def test_table_keeps_order_and_explains_baseline(self):
        features = release.read_compatibility(self.data(
            self.feature(id='z', nameRu='Я', minFirmware='0.2.0-rc1'), self.feature()))
        self.assertEqual(release.compatibility_table(features).splitlines()[2:], [
            '| Функция | Прошивка модуля не ниже |',
            '| --- | --- |',
            '| Я | 0.2.0-rc1 |',
            '| А | 0.0.0 (включая работающий Wire v1 без номера версии) |'])

    def test_accepts_all_that_the_app_accepts(self):
        """Compare with ModuleCompatibility, StrictJson and FirmwareVersion in :core."""
        good = self.feature()
        escaped = self.data(good).replace(b'"id"', b'"\\u0069d"').replace(b'{', b' {\r\n\t')
        for data in (self.data(), self.data(good, self.feature(id='b')), self.data(self.feature(id='A b')),
                     self.data(self.feature(nameRu=' А|Б\\\n')), self.data(self.feature(minFirmware='0.0.0-rc1')),
                     self.data(self.feature(minFirmware='9999.99.99-rc98')), escaped,
                     self.data(good).ljust(release.COMPATIBILITY_LIMIT)):
            with self.subTest(data[:80]):
                release.read_compatibility(data)

    def test_any_name_keeps_the_table_whole(self):
        table = release.compatibility_table([self.feature(nameRu=' А|Б\\\nВ', minFirmware='1.0.0')])
        self.assertEqual(table.splitlines()[4:], [r'| А\|Б\\ В | 1.0.0 |'])

    def test_bad_file(self):
        good = self.feature()
        cases = {
            'unknown schema 2': self.data(good, schema=2),
            'unknown schema True': self.data(good, schema=True),
            'unknown schema 1.0': self.data(good, schema=1.0),
            "unknown schema '1'": self.data(good, schema='1'),
            'exactly the keys schema': self.data(good, extra=1),
            'exactly the keys schema, features': b'[]',
            'features must be a list': self.data(features={}),
            'repeated id': self.data(good, self.feature(nameRu='Б')),
            'exactly the keys id': self.data({'id': 'a', 'nameRu': 'А'}),
            'exactly the keys id, nameRu, minFirmware': self.data('a'),
            "bad id ''": self.data(self.feature(id='')),
            'bad id 1': self.data(self.feature(id=1)),
            "bad nameRu ' ": self.data(self.feature(nameRu=' \u00a0\t')),
            'bad nameRu None': self.data(self.feature(nameRu=None)),
            "canonical version.*'0.2'": self.data(self.feature(minFirmware='0.2')),
            "canonical version.*'0.0.0-rc99'": self.data(self.feature(minFirmware='0.0.0-rc99')),
            'canonical version.*None': self.data(self.feature(minFirmware=None)),
            'repeated key': b'{"schema":1,"schema":1,"features":[]}',
            'repeated key$': b'{"schema":1,"\\u0073chema":1,"features":[]}',
            '65537 bytes, allowed 65536': self.data(good).ljust(release.COMPATIBILITY_LIMIT + 1),
            'Compatibility:': b'\xff',
            'Compatibility: ': b'\xef\xbb\xbf{}',
            'Compatibility: E': self.data(good) + b'{}',
        }
        for pattern, data in cases.items():
            with self.subTest(pattern):
                self.rejects(pattern, release.read_compatibility, data)


class BuildTest(ReleaseTest):
    def test_stage(self):
        build = write_build(self.tmp / 'build')
        self.run_quiet('stage', '--build', build, '--version', VERSION, '--staging', self.tmp / 'staging')
        self.assertEqual(sorted(path.name for path in (self.tmp / 'staging').iterdir()),
                         ['firmware.json', 'robby_module.bin'])
        app = (build / 'robby_module.bin').read_bytes()
        self.assertEqual((self.tmp / 'staging/robby_module.bin').read_bytes(), app)
        self.assertEqual(json.loads((self.tmp / 'staging/firmware.json').read_bytes()), {
            'schema': 1, 'target': 'esp32', 'profile': 'trace', 'version': VERSION,
            'size': len(app), 'sha256': hashlib.sha256(app).hexdigest()})
        self.rejects('not empty', release.stage, build, VERSION, self.tmp / 'staging')

    def test_size_limit(self):
        overhead = len(app_image(extra=0))
        largest = app_image(extra=release.IMAGE_LIMIT - overhead)
        self.assertEqual(len(largest), release.IMAGE_LIMIT)
        release.check_app(largest, VERSION)
        self.rejects('allowed', release.check_app, app_image(extra=release.IMAGE_LIMIT - overhead + 16), VERSION)
        self.assertLess(release.IMAGE_LIMIT, release.PARTITIONS[-1][4])

    def test_image_without_hash(self):
        release.check_app(app_image(hashed=False), VERSION)

    def test_bad_image(self):
        good = app_image()
        flipped = bytearray(good)
        flipped[400] ^= 1
        cases = {
            'not an ESP image': b'\0' * 400,
            'another chip': app_image(chip=9),
            'project': app_image(project='robby-esp32-hfp-spike'),
            'version': app_image('0.2.0'),
            'ESP-IDF': app_image(idf='v5.5.6-dirty'),
            'file length': good + b'\0',
            'length differs': good[:-32],
            'truncated': good[:600],
            'checksum': bytes(flipped),
            'appended hash': good[:-1] + bytes([good[-1] ^ 1]),
            'no application descriptor': esp_image(b'\0' * 1000),
        }
        for pattern, data in cases.items():
            with self.subTest(pattern):
                self.rejects(pattern, release.check_app, data, VERSION)

    def test_bad_build(self):
        old_layout = [*release.PARTITIONS[:2], ('factory', 0, 0, 0x10000, 0x3f0000)]
        cases = {
            'Partition table differs': {'table': partition_table(old_layout)},
            'bad MD5': {'table': partition_table()[:0xb0] + b'\0' + partition_table()[0xb1:]},
            'CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE=n': {'config': sdkconfig(BOOTLOADER_APP_ROLLBACK_ENABLE='')},
            'CONFIG_ESP_INT_WDT_TIMEOUT_MS=300': {'config': sdkconfig(ESP_INT_WDT_TIMEOUT_MS='300')},
            'CONFIG_BOOTLOADER_APP_ANTI_ROLLBACK must be off': {'config': sdkconfig(BOOTLOADER_APP_ANTI_ROLLBACK='y')},
            'CONFIG_ROBBY_RFCOMM_LAB must be off': {'config': sdkconfig(ROBBY_RFCOMM_LAB='y')},
            'places it at 196608': {'app_offset': '0x30000'},
            'Bootloader: .* allowed 28672': {'bootloader': esp_image(b'\0' * 0x7000)},
            'disagree on flash': {'bootloader': esp_image(b'boot', flash=b'\x02\x2f')},
        }
        for number, (pattern, options) in enumerate(cases.items()):
            with self.subTest(pattern):
                self.rejects(pattern, release.check_build, write_build(self.tmp / str(number), **options), VERSION)
        with self.assertRaisesRegex(ReleaseError, 'No sdkconfig'):
            build = write_build(self.tmp / 'missing')
            (build / 'sdkconfig').unlink()
            release.check_build(build, VERSION)

    def test_compare(self):
        first, second = write_build(self.tmp / 'first'), write_build(self.tmp / 'second')
        self.run_quiet('compare', first, second)
        self.rejects('same directory', release.compare_builds, first, first)
        (second / 'bootloader/bootloader.bin').write_bytes(esp_image(b'other'))
        with contextlib.redirect_stdout(io.StringIO()):
            self.rejects('not reproducible: bootloader', release.compare_builds, first, second)


class AssetsTest(ReleaseTest):
    def setUp(self):
        super().setUp()
        self.compatibility = release.COMPATIBILITY.read_bytes()
        self.build = write_build(self.tmp / 'build')
        self.staging = self.tmp / 'staging'
        self.run_quiet('stage', '--build', self.build, '--version', VERSION, '--staging', self.staging)
        self.files = {'compatibility.json': self.compatibility,
                      **{path.name: path.read_bytes() for path in self.staging.iterdir()}}

    def assets(self, apk, out, tag=TAG):
        self.run_quiet('assets', '--tag', tag, '--build', self.build, '--staging', self.staging, '--apk', apk,
                       '--out', out, '--source-commit', 'a' * 40, '--idf-commit', 'b' * 40, '--container', 'idf@sha256:c')
        return out

    def test_apk(self):
        full = write_apk(self.tmp / 'full.apk', self.files)
        plain = write_apk(self.tmp / 'plain.apk', {'compatibility.json': self.compatibility})
        self.run_quiet('check-apk', full, '--staging', self.staging)
        self.run_quiet('check-apk', plain)
        self.rejects('unexpected module assets', release.check_apk, full, self.compatibility)
        self.rejects('unexpected module assets', release.check_apk, plain, self.compatibility, self.staging)
        for name in self.files:
            changed = write_apk(self.tmp / (name + '.apk'), {**self.files, name: self.files[name] + b' '})
            self.rejects(name + ' differs', release.check_apk, changed, self.compatibility, self.staging)

    def test_assets(self):
        apk = write_apk(self.tmp / 'app.apk', self.files)
        out = self.assets(apk, self.tmp / 'out')
        names = sorted(path.name for path in out.iterdir())
        self.assertEqual(names, [
            'module-compatibility.md', 'robby-module-uart-v0.2.0-rc1.zip', 'robby-module-v0.2.0-rc1.bin',
            'robby-module-v0.2.0-rc1.bin.sha256', 'robby-module-v0.2.0-rc1.json', 'robby-v0.2.0-rc1.apk'])
        release.check_assets(TAG, names)
        self.rejects('Published files', release.check_assets, TAG, names[1:])
        self.rejects('Published files', release.check_assets, TAG, names + ['extra'])

        app = self.files['robby_module.bin']
        self.assertEqual((out / f'robby-{TAG}.apk').read_bytes(), apk.read_bytes())
        self.assertEqual((out / f'robby-module-{TAG}.bin').read_bytes(), app)
        self.assertEqual((out / f'robby-module-{TAG}.bin.sha256').read_text(),
                         f'{hashlib.sha256(app).hexdigest()}  robby-module-{TAG}.bin\n')
        self.assertEqual((out / f'robby-module-{TAG}.json').read_bytes(), self.files['firmware.json'])
        with ZipFile(out / f'robby-module-uart-{TAG}.zip') as archive:
            self.assertEqual(sorted(archive.namelist()), ['README.md', 'bootloader.bin', 'build-info.json',
                                                         'partition-table.bin', 'robby_module.bin', 'sdkconfig'])
            self.assertEqual(archive.read('robby_module.bin'), app)
            instructions = archive.read('README.md').decode()
            info = json.loads(archive.read('build-info.json'))
        self.assertNotRegex(instructions, '@[A-Z]+@')
        self.assertIn(f'«Прошивка модуля: {VERSION} · {hashlib.sha256(app).hexdigest()[:8]}»', instructions)
        self.assertEqual(info['sourceCommit'], 'a' * 40)
        self.assertEqual({item['file']: item['offset'] for item in info['files']},
                         {'robby_module.bin': '0x20000', 'bootloader.bin': '0x1000', 'partition-table.bin': '0x8000'})
        for item in info['files']:
            self.assertIn(f'| `{item["file"]}` | `{item["offset"]}` | {item["size"]} | `{item["sha256"]}` |', instructions)
            self.assertIn(f'\n{item["sha256"]}  {item["file"]}\n', instructions)
            self.assertIn(f'\nsame {item["offset"]} {item["size"]} {item["file"]}\n', instructions)

        again = self.assets(apk, self.tmp / 'again')
        self.assertEqual([(out / name).read_bytes() for name in names], [(again / name).read_bytes() for name in names])

    def test_assets_of_another_version(self):
        apk = write_apk(self.tmp / 'app.apk', self.files)
        with self.assertRaisesRegex(ReleaseError, 'version'):
            self.assets(apk, self.tmp / 'out', 'v0.2.0')


# Reads and writes a file instead of the board. FAULT spoils every reading at FAULT_AT.
ESPTOOL = '''#!/usr/bin/env python3
import os, sys
from pathlib import Path
flash, log = Path(os.environ['FLASH']), Path(os.environ['LOG'])
options = ['--chip', 'esp32', '--port', '/dev/ttyUSB0', '--before', 'no_reset', '--after', 'no_reset']
assert sys.argv[1:9] == options, sys.argv
command, *rest = sys.argv[9:]
data = bytearray(flash.read_bytes())
if command == 'read_flash':
    start, size, target = int(rest[0], 0), int(rest[1], 0), Path(rest[2])
    fault = os.environ.get('FAULT') if int(os.environ.get('FAULT_AT', '-1'), 0) == start else None
    if fault == 'fails':
        sys.exit(2)
    if fault != 'no file':
        target.write_bytes(data[start:start + size - (fault == 'short')])
elif command in ('write_flash', 'erase_region'):
    if command == 'write_flash':
        assert rest[:6] == ['--flash_mode', 'keep', '--flash_freq', 'keep', '--flash_size', 'keep'], rest
        start, new = int(rest[6], 0), Path(rest[7]).read_bytes()
    else:
        start, new = int(rest[0], 0), b'\\xff' * int(rest[1], 0)
    end = (start + len(new) + 4095) // 4096 * 4096
    data[start:end] = new.ljust(end - start, b'\\xff')
    flash.write_bytes(data)
    with log.open('a') as file:
        print(start, end, file=file)
else:
    assert command == 'flash_id', command
'''


class UartInstructionsTest(ReleaseTest):
    """Runs the commands of the instructions, block by block, as the owner would."""

    def setUp(self):
        super().setUp()
        build = write_build(self.tmp / 'build')
        files = release.check_build(build, VERSION)
        text = release.uart_instructions(release.build_info(files, build, VERSION, 'a', 'b', 'c'))
        blocks = re.findall(r'^```sh\n(.*?)^```$', text, re.MULTILINE | re.DOTALL)
        (self.functions, self.sums, self.backup, self.write, self.pairing, self.written, self.started,
         self.restore) = blocks
        self.work, tools = self.tmp / 'work', self.tmp / 'bin'
        self.work.mkdir()
        tools.mkdir()
        for name, data in files.items():
            (self.work / Path(name).name).write_bytes(data)
        for name, script in (('esptool.py', ESPTOOL), ('espefuse.py', '#!/bin/sh\n')):
            (tools / name).write_text(script)
            (tools / name).chmod(0o755)
        self.flash, self.log = self.tmp / 'flash', self.tmp / 'log'
        # Nothing here is ff, so everything that has to be erased shows.
        self.old = bytes(range(251)) * (0x400000 // 251 + 1)
        self.old = self.old[:0x400000]
        self.flash.write_bytes(self.old)
        self.env = {**os.environ, 'PATH': f'{tools}:{os.environ["PATH"]}', 'FLASH': str(self.flash), 'LOG': str(self.log)}

    def shell(self, *blocks, **env):
        """The output and the exit status of the last command."""
        done = subprocess.run(['bash', '-c', '\n'.join((self.functions, *blocks))], cwd=self.work, text=True,
                              env={**self.env, **env}, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        return done.stdout, done.returncode

    def spoil(self, offset, value=None):
        data = bytearray(self.flash.read_bytes())
        data[offset] = data[offset] ^ 1 if value is None else value
        self.flash.write_bytes(data)

    def test_whole_procedure(self):
        output, status = self.shell(self.sums)
        self.assertEqual((output.count('robby_module.bin'), status), (1, 0), output)
        output, status = self.shell(self.backup, self.write, self.pairing, self.written)
        self.assertEqual((output.count('СНЯТО'), output.count('СОВПАДАЕТ'), output.count('СТОП'), status), (4, 16, 0, 0),
                         output)
        self.assertEqual((self.work / 'backup.bin').read_bytes(), self.old)
        seal = f'{hashlib.sha256(self.old).hexdigest()}  backup.bin\n'
        self.assertEqual((self.work / 'backup.bin.sha256').read_text(), seal)
        self.assertIn(seal, output)

        first_start = struct.pack('<I20sII', 1, b'\xff' * 20, 2, 0x4743989a)
        data = bytearray(self.flash.read_bytes())
        data[0x10000:0x10020] = first_start
        data[0x9000:0x9010] = b'\0' * 16  # The running module may write to NVS.
        self.flash.write_bytes(data)
        output, status = self.shell(self.started)
        self.assertEqual((output.count('СОВПАДАЕТ'), output.count('СТОП'), status), (3, 0, 0), output)

        output, status = self.shell(self.restore)
        self.assertEqual((output.count('СОВПАДАЕТ'), output.count('СТОП'), status), (4, 0, 0), output)
        self.assertIn('КОПИЯ ВОССТАНОВЛЕНА', output)
        self.assertEqual(self.flash.read_bytes(), self.old)
        self.assertEqual(self.log.read_text().splitlines()[5:], ['0 4194304'])

    def test_a_changed_backup_is_never_written(self):
        self.shell(self.backup, self.write)
        flash, log = self.flash.read_bytes(), self.log.read_bytes()
        changed = bytearray(self.old)
        changed[0x9123] ^= 1
        seal = (self.work / 'backup.bin.sha256').read_bytes()
        for name, copy, checksum in (('one byte', bytes(changed), seal), ('short', self.old[:-1], seal),
                                     ('long', self.old + b'x', seal), ('no copy', None, seal),
                                     ('no checksum', self.old, None), ('empty checksum', self.old, b'')):
            for file, data in (('backup.bin', copy), ('backup.bin.sha256', checksum)):
                (self.work / file).unlink(missing_ok=True)
                if data is not None:
                    (self.work / file).write_bytes(data)
            # The write of the restoration must refuse on its own, too.
            for block in (self.restore, 'flash 0x0 backup.bin', self.write):
                with self.subTest((name, block[:20])):
                    output, status = self.shell(block)
                    self.assertEqual((output.count('СТОП') > 0, output.count('СОВПАДАЕТ:'), status), (True, 0, 1), output)
                    self.assertEqual((self.flash.read_bytes(), self.log.read_bytes()), (flash, log))

    def test_nothing_is_written_until_two_readings_agree(self):
        steps = self.backup.splitlines()
        self.assertEqual(steps[-2:], ['save 0x0 0x400000 backup.bin', 'seal'])
        self.shell(*steps[:-1])
        self.spoil(0x300000)
        output, status = self.shell('seal', self.write)
        self.assertEqual((output.count('НЕ СОВПАДАЕТ'), status, self.log.exists()), (1, 1, False), output)
        self.assertFalse((self.work / 'backup.bin.sha256').exists())

    def test_a_bad_restoration_is_noticed(self):
        self.shell(self.backup, self.write)
        for fault in ('fails', 'no file', 'short'):
            with self.subTest(fault):
                output, status = self.shell(self.restore, FAULT=fault, FAULT_AT='0')
                self.assertEqual((output.count('НЕ ПРОЧИТАН'), output.count('ВОССТАНОВЛЕНА'), status), (1, 0, 1), output)
        broken = self.restore.replace('same', "printf x | dd of=\"$FLASH\" bs=1 seek=36864 conv=notrunc && same", 1)
        output, status = self.shell(broken)
        self.assertEqual((output.count('НЕ СОВПАДАЕТ'), output.count('ВОССТАНОВЛЕНА'), status), (1, 0, 1), output)

    def test_writing_leaves_pairing_alone(self):
        """Every range that is written or erased, rounded to sectors, stays outside NVS and PHY, whatever the file sizes."""
        self.shell(self.backup, self.write)
        starts = [int(line.split()[0]) for line in self.log.read_text().splitlines()]
        self.assertEqual(starts, [0x20000, 0x210000, 0x10000, 0x1000, 0x8000])
        limits = {0x20000: release.IMAGE_LIMIT, 0x210000: 0x1000, 0x10000: 0x2000, 0x1000: release.BOOTLOADER_LIMIT,
                  0x8000: release.SECTOR}
        for start, size in limits.items():
            self.assertTrue(start + size <= 0x9000 or start >= 0x10000)
        self.assertEqual(self.flash.read_bytes()[0x9000:0x10000], self.old[0x9000:0x10000])

    def test_every_check_notices_a_changed_byte(self):
        self.shell(self.backup, self.write)
        for block, offsets in ((self.pairing, (0x9000, 0xefff, 0xf000, 0xffff)),
                               (self.written, (0x20000, 0x1000, 0x8000, 0x10000, 0x11fff, 0x210000, 0x210fff))):
            for offset in offsets:
                with self.subTest(hex(offset)):
                    self.spoil(offset)
                    output, _ = self.shell(block)
                    self.assertEqual((output.count('СТОП'), output.count('НЕ СОВПАДАЕТ')), (1, 1), output)
                    self.spoil(offset)

    def test_a_failed_reading_is_not_a_match(self):
        self.shell(self.backup, self.write)
        self.shell(self.pairing)  # Leaves a good read.tmp behind.
        for fault in ('fails', 'no file', 'short'):
            for address, block in ((0x9000, self.pairing), (0x10000, self.written), (0x210000, self.written)):
                with self.subTest((fault, hex(address))):
                    output, _ = self.shell(block, FAULT=fault, FAULT_AT=str(address))
                    self.assertEqual((output.count('НЕ ПРОЧИТАН'), output.count('НЕ СОВПАДАЕТ')), (1, 0), output)
                    self.assertNotIn(f'СОВПАДАЕТ: {address:#x} ', output)

    def test_a_missing_or_cut_copy_is_not_a_match(self):
        self.shell(self.backup, self.write)
        (self.work / 'nvs.bin').write_bytes(self.old[0x9000:0xefff])
        (self.work / 'phy.bin').unlink()
        output, status = self.shell(self.pairing)
        self.assertEqual((output.count('СТОП'), output.count('СОВПАДАЕТ'), status), (2, 0, 1), output)

    def test_backup_is_never_replaced(self):
        self.shell(self.backup, self.write)
        output, _ = self.shell(self.backup)
        self.assertEqual((output.count('уже есть'), output.count('СНЯТО')), (4, 0), output)
        self.assertEqual((self.work / 'backup.bin').read_bytes(), self.old)
        self.assertTrue((self.work / 'backup.bin.sha256').read_text().startswith(hashlib.sha256(self.old).hexdigest()))
        output, status = self.shell('rm nvs.bin', 'save 0x9000 0x6000 nvs.bin', FAULT='short', FAULT_AT='0x9000')
        self.assertEqual((status, (self.work / 'nvs.bin').exists()), (1, False), output)

    def test_another_slot_after_the_start_is_noticed(self):
        self.shell(self.backup, self.write, self.written)
        output, _ = self.shell(self.started)  # otadata is still empty: the module has never started.
        self.assertEqual((output.count('СОВПАДАЕТ:'), output.count('НЕ СОВПАДАЕТ')), (2, 1), output)


# Keeps the state of one release in files; the answer to "api" depends on what is asked.
GH = '''#!/usr/bin/env bash
set -euo pipefail
echo "$*" | head -n 1 >> "$STATE/log"
[[ "${FAIL:-}" != "$1 $2" ]] || exit 1
case "$1 $2" in
    'api --paginate') cat "$STATE/tags" ;;
    'api repos/owner/repo/commits/refs/tags/v0.2.0-rc1' | 'api repos/owner/repo/commits/refs/tags/v0.2.0') echo "$TAG_COMMIT" ;;
    'release create')
        [[ " $* " == *' --draft '* && " $* " == *' --verify-tag '* ]]
        echo true > "$STATE/draft"
        printf '%s\\n' "$@" | sed -n 's#^dist/##p' > "$STATE/assets"
        [[ -z "${LOSE:-}" ]] || sed -i 1d "$STATE/assets" ;;
    'release view')
        if [[ " $* " == *' isDraft '* ]]; then cat "$STATE/draft"; else cat "$STATE/assets"; fi ;;
    'release edit') echo false > "$STATE/draft" ;;
    'release delete') echo deleted > "$STATE/draft" ;;
    *) exit 9 ;;
esac
'''


class PublishTest(ReleaseTest):
    def publish(self, tag=TAG, prerelease='true', tag_commit='c0', tags='v0.1.0\n', **env):
        """The exit status, the final state of the draft and the commands that gh has got."""
        work = Path(self.tmp / str(len(list(self.tmp.iterdir()))))
        (work / 'bin').mkdir(parents=True)
        (work / 'dist').mkdir()
        (work / 'bin/gh').write_text(GH)
        (work / 'bin/gh').chmod(0o755)
        (work / 'tags').write_text(tags)
        for name in release.asset_names(tag).values():
            (work / 'dist' / name).write_text('table')
        script = Path(release.__file__).with_name('publish.sh')
        done = subprocess.run(['bash', str(script), tag, 'c0', prerelease, 'dist'], cwd=work, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True,
                              env={**os.environ, 'PATH': f'{work}/bin:{os.environ["PATH"]}', 'STATE': str(work),
                                   'GITHUB_REPOSITORY': 'owner/repo', 'TAG_COMMIT': tag_commit, **env})
        draft = (work / 'draft').read_text().strip() if (work / 'draft').exists() else None
        log = (work / 'log').read_text().splitlines() if (work / 'log').exists() else []
        return done.returncode, draft, log

    def test_checks_come_before_publication(self):
        status, draft, log = self.publish()
        self.assertEqual((status, draft), (0, 'false'))
        self.assertEqual([' '.join(line.split()[:2]) for line in log],
                         ['api --paginate', 'release create', 'release view',
                          'api repos/owner/repo/commits/refs/tags/v0.2.0-rc1', 'release edit'])
        self.assertTrue(log[-1].endswith('--draft=false --prerelease --latest=false'))
        status, draft, log = self.publish(tag='v0.2.0', prerelease='false')
        self.assertEqual((status, draft), (0, 'false'))
        self.assertTrue(log[-1].endswith('--draft=false'))

    def test_nothing_is_published_after_an_error(self):
        for env, draft in (({'LOSE': '1'}, 'deleted'), ({'tag_commit': 'c1'}, 'deleted'),
                           ({'FAIL': 'release create'}, None), ({'FAIL': 'release edit'}, 'deleted'),
                           ({'FAIL': 'release view'}, 'true'), ({'FAIL': 'api --paginate'}, None),
                           ({'prerelease': ''}, None), ({'tags': f'v0.1.0\n{TAG}\n'}, None)):
            with self.subTest(env):
                status, state, log = self.publish(**env)
                self.assertEqual((status != 0, state), (True, draft), log)

    def test_a_published_release_is_never_deleted(self):
        _, _, log = self.publish(tags=TAG + '\n')
        self.assertEqual(len(log), 1)


if __name__ == '__main__':
    unittest.main()
