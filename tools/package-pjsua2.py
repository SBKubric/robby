#!/usr/bin/env python3
"""Package the pinned PJSUA2 Java bindings and ARM64 JNI libraries, not the experimental APK."""

import argparse
import hashlib
import io
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parents[1]
REVISION = 'cee63dabc40ebdc77b1f804348687a7834198b8f'
SOURCE = REVISION + ':spike/sip/app/src/main'
LIBRARIES = {
    'libc++_shared.so': 'c4c2fe5cbcb1fba0003a31fc7ab29a9bb12df6cc187ec45a806462540e83d93b',
    'libpjsua2.so': '28ef63148ff9b1d4286817d16701754a748c7724e26dfd435f15c71eb7e00999',
}
MANIFEST = b'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.pjsip.pjsua2"><uses-sdk android:minSdkVersion="31"/></manifest>\n'


def put(archive, name, data):
    # Fixed timestamps and permissions, including in classes.jar.
    entry = ZipInfo(name)
    entry.create_system = 3
    entry.external_attr = 0o100644 << 16
    archive.writestr(entry, data, compress_type=ZIP_DEFLATED, compresslevel=9)


def package():
    src = subprocess.check_output(['git', 'archive', '--format=zip', SOURCE, 'java', 'jniLibs'], cwd=ROOT)
    result = io.BytesIO()
    with tempfile.TemporaryDirectory() as work, ZipFile(io.BytesIO(src)) as source, ZipFile(result, 'w') as aar:
        files = sorted(n for n in source.namelist() if n.startswith('java/org/pjsip/pjsua2/') and n.endswith('.java'))
        if not files:
            raise ValueError('Missing PJSUA2 bindings')
        for name in files:
            source.extract(name, work)
        subprocess.run(['javac', '-proc:none', '--release', '17', '-encoding', 'UTF-8', '-d', 'classes', *files],
                       cwd=work, check=True)
        output = Path(work) / 'classes'
        classes = io.BytesIO()
        with ZipFile(classes, 'w') as jar:
            for path in sorted(output.rglob('*.class')):
                put(jar, path.relative_to(output).as_posix(), path.read_bytes())
        put(aar, 'AndroidManifest.xml', MANIFEST)
        put(aar, 'classes.jar', classes.getvalue())
        for lib, digest in LIBRARIES.items():
            binary = source.read('jniLibs/arm64-v8a/' + lib)
            if hashlib.sha256(binary).hexdigest() != digest:
                raise ValueError('Unexpected binary: ' + lib)
            put(aar, 'jni/arm64-v8a/' + lib, binary)
    return result.getvalue()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='compare without replacing the archive')
    args = parser.parse_args()
    target = ROOT / 'app/libs/pjsua2-2.18-arm64.aar'
    data = package()
    if args.check:
        if target.read_bytes() != data:
            raise SystemExit('PJSUA2 archive differs from the pinned build')
    else:
        target.parent.mkdir(exist_ok=True)
        target.write_bytes(data)
    print(hashlib.sha256(data).hexdigest(), target)
