#!/usr/bin/env python3
"""Pin the newest Android build of Codex in tools/runtime-lock.json.

Reads the package index of Termux and only moves forward. The packages are
pinned by the index's own SHA-256, which prepare_runtime.py verifies before
packaging. Nothing is downloaded or executed here; CI builds and checks the
new runtime in the pull request.
"""
import argparse
import json
import os
from pathlib import Path
import re
import urllib.request

import prepare_devtools as termux

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / 'tools/runtime-lock.json'
NOTICES = ROOT / 'THIRD_PARTY_NOTICES.md'


def version_key(version):
    """0.180.0 < 0.180.0-1 (packaged again) < 0.181.0; anything else, such as a prerelease, is ignored."""
    match = re.fullmatch(r'(\d+)\.(\d+)\.(\d+)(?:-(\d+))?', version)
    return tuple(int(part or 0) for part in match.groups()) if match else None


def pinned(name, record):
    filename, sha256 = record.get('Filename', ''), record.get('SHA256', '')
    if not re.fullmatch(r'[0-9a-f]{64}', sha256):
        raise ValueError(f'{name} has no SHA-256; refusing to pin it')
    if not re.fullmatch(r'pool/main/[A-Za-z0-9.+:~_/-]+_aarch64\.deb', filename) or '..' in filename:
        raise ValueError(f'{name} has an unexpected file name')
    return {'version': record['Version'], 'filename': filename, 'sha256': sha256}


def updated_lock(lock, index):
    """The lock for a newer Codex, or None. Its libraries come from the same index, which built them together."""
    current, candidate = version_key(lock['packages']['codex']['version']), version_key(index['codex']['Version'])
    if candidate is None or current is None or candidate <= current:
        return None
    version = '.'.join(map(str, candidate[:3]))
    return dict(lock, version=version, packages={name: pinned(name, index[name]) for name in lock['packages']},
                source=f'https://github.com/openai/codex/tree/rust-v{version}')


def replace_versions(text, old, new):
    """Only exact mentions of what is bundled."""
    openssl = [lock['packages']['openssl']['version'].split(':')[-1].split('-')[0] for lock in (old, new)]
    for before, after in [(f"Codex {old['version']} (", f"Codex {new['version']} ("), (f"/tree/rust-v{old['version']}", f"/tree/rust-v{new['version']}"),
                          (f'OpenSSL {openssl[0]} (', f'OpenSSL {openssl[1]} (')]:
        text = text.replace(before, after)
    return text


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--index', type=Path, help='package index for offline use')
    args = parser.parse_args()
    if args.index:
        text = args.index.read_text(encoding='utf-8')
    else:
        with urllib.request.urlopen(termux.INDEX_URL, timeout=60) as response:
            text = response.read().decode('utf-8')
    lock = json.loads(LOCK.read_text())
    new = updated_lock(lock, termux.parse_control(text))
    if new:
        LOCK.write_text(json.dumps(new, indent=2) + '\n')
        NOTICES.write_text(replace_versions(NOTICES.read_text(encoding='utf-8'), lock, new), encoding='utf-8')
        print(f"Pinned Codex {lock['version']} -> {new['version']}")
    else:
        print(f"Codex {lock['version']} is already the newest release")
    if os.environ.get('GITHUB_OUTPUT'):
        with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as out:
            for key, value in {'changed': 'true' if new else 'false', 'previous': lock['version'], 'version': (new or lock)['version']}.items():
                out.write(f'{key}={value}\n')


if __name__ == '__main__':
    main()
