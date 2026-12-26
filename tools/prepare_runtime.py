#!/usr/bin/env python3
"""Bundle Termux's Android build of Codex, pinned by checksum in runtime-lock.json.

This is openai/codex compiled for Android by the Termux project, not an official
OpenAI Android build. Package scripts are never run, and nothing is downloaded on
the user's device.
"""
import argparse
import hashlib
import json
from pathlib import Path

import prepare_devtools as termux

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / 'tools/runtime-lock.json'
NATIVE = ROOT / 'app/src/main/jniLibs/arm64-v8a'
ASSETS = ROOT / 'app/src/main/assets/runtime'
CACHE = ROOT / '.runtime-cache/codex'
PREFIX = 'data/data/com.termux/files/usr/'
RUNPATH = b'\0/data/data/com.termux/files/usr/lib\0'
# Android only installs executable files named lib*.so. Each name is replaced by one of
# the same length, so no offset in the file moves. OpenSSL 4 gets names of its own: the
# developer tools bring version 3.
NAMES = {b'codex-code-mode-host': b'libcodexmodehostx.so', b'libssl.so.4': b'libssl4x.so', b'libcrypto.so.4': b'libcrypto4x.so'}
# Installed name: the file in the package, and how often each name must occur in it.
FILES = {
    'libcodex.so': ('codex', 'bin/codex', {b'codex-code-mode-host': 3, b'libssl.so.4': 1, b'libcrypto.so.4': 1}),
    # The helper does not look for itself, so its own name stays.
    'libcodexmodehostx.so': ('codex', 'bin/codex-code-mode-host', {b'libssl.so.4': 1, b'libcrypto.so.4': 1}),
    'libssl4x.so': ('openssl', 'lib/libssl.so.4', {b'libssl.so.4': 1, b'libcrypto.so.4': 1}),
    'libcrypto4x.so': ('openssl', 'lib/libcrypto.so.4', {b'libcrypto.so.4': 1}),
}
TEXTS = {'CODEX-LICENSE.txt': 'share/doc/codex/LICENSE', 'CODEX-NOTICE.txt': 'share/doc/codex/NOTICE'}


def patch(data, expected):
    """Renames what is looked up by name, and finds libraries beside the file instead of in Termux."""
    for old, count in expected.items():
        if len(old) != len(NAMES[old]) or data.count(old) != count:
            raise ValueError('Unknown Codex layout; review the new runtime before packaging')
        data = data.replace(old, NAMES[old])
    if data.count(RUNPATH) != 1:
        raise ValueError('Unknown library path; review the new runtime before packaging')
    return data.replace(RUNPATH, b'\0$ORIGIN'.ljust(len(RUNPATH), b'\0'))


def package_files(archive, wanted):
    """Only the named files: arbitrary paths and links of the archive are never followed."""
    name, data = termux.deb_data_tar(archive)
    found = {}
    with termux.open_tar(name, data) as tar:
        for member in tar:
            path = member.name.removeprefix('./').removeprefix(PREFIX)
            if path in wanted:
                if not member.isfile():
                    raise ValueError(f'Unexpected archive member: {member.name}')
                found[path] = tar.extractfile(member).read()
    if missing := set(wanted) - set(found):
        raise ValueError(f'The package lacks {sorted(missing)}')
    return found


def prepare(lock_path=LOCK):
    lock = json.loads(lock_path.read_text())
    contents = {}
    for name, package in lock['packages'].items():
        archive = CACHE / f"{name}-{package['sha256'][:16]}.deb"
        termux.download(termux.POOL_URL + package['filename'], archive, package['sha256'])
        wanted = [path for owner, path, _ in FILES.values() if owner == name] + (list(TEXTS.values()) if name == 'codex' else [])
        contents[name] = package_files(archive, wanted)
    NATIVE.mkdir(parents=True, exist_ok=True)
    ASSETS.mkdir(parents=True, exist_ok=True)
    manifest = dict(lock, files={}, packagingPatch='Names of the same length: ' + ', '.join(f'{old.decode()} -> {new.decode()}' for old, new in NAMES.items()))
    for target, (owner, path, expected) in FILES.items():
        data = patch(contents[owner][path], expected)
        if termux.elf_info(data) is None:
            raise ValueError(f'Not an ARM64 ELF: {path}')
        (NATIVE / target).write_bytes(data)
        (NATIVE / target).chmod(0o755)
        manifest['files'][target] = hashlib.sha256(data).hexdigest()
    for target, path in TEXTS.items():
        (ASSETS / target).write_bytes(contents['codex'][path])
    (ASSETS / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    print(f"Prepared Codex {lock['version']} for {lock['abi']}")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--lock', type=Path, default=LOCK, help='Another lock, to try a build before pinning it')
    prepare(parser.parse_args().lock)
