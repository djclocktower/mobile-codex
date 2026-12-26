import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
import prepare_devtools  # noqa: E402
import update_runtime  # noqa: E402


def lock(version='0.180.0'):
    packages = {'codex': {'version': version, 'filename': 'old', 'sha256': 'old'}, 'openssl': {'version': '1:4.1.1', 'filename': 'old', 'sha256': 'old'}}
    return {'version': version, 'packages': packages, 'source': 'old', 'abi': 'arm64-v8a'}


def index(version, sha256='a' * 64, folder='pool/main/c/codex'):
    return prepare_devtools.parse_control(f'''Package: codex
Version: {version}
Filename: {folder}/codex_{version}_aarch64.deb
SHA256: {sha256}

Package: openssl
Version: 1:4.2.0-1
Filename: pool/main/o/openssl/openssl_1:4.2.0-1_aarch64.deb
SHA256: {'b' * 64}

Package: unrelated
Version: 9''')


class UpdateRuntimeTests(unittest.TestCase):
    def test_only_moves_forward_to_a_release(self):
        for version in ['0.180.0', '0.179.9', '0.181.0~alpha.1', '0.181.0-alpha.1']:
            self.assertIsNone(update_runtime.updated_lock(lock(), index(version)), version)
        self.assertEqual(update_runtime.updated_lock(lock('0.99.0'), index('0.180.0'))['version'], '0.180.0')

    def test_a_new_release_pins_codex_and_its_libraries_together(self):
        new = update_runtime.updated_lock(lock(), index('0.181.0'))
        self.assertEqual(new['packages'], {
            'codex': {'version': '0.181.0', 'filename': 'pool/main/c/codex/codex_0.181.0_aarch64.deb', 'sha256': 'a' * 64},
            'openssl': {'version': '1:4.2.0-1', 'filename': 'pool/main/o/openssl/openssl_1:4.2.0-1_aarch64.deb', 'sha256': 'b' * 64}})
        self.assertEqual(new['source'], 'https://github.com/openai/codex/tree/rust-v0.181.0')
        self.assertEqual(new['abi'], 'arm64-v8a')

    def test_a_package_built_again_keeps_the_version_of_codex(self):
        new = update_runtime.updated_lock(lock(), index('0.180.0-1'))
        self.assertEqual((new['version'], new['packages']['codex']['version']), ('0.180.0', '0.180.0-1'))
        self.assertIsNone(update_runtime.updated_lock(new, index('0.180.0-1')))

    def test_rejects_unverifiable_or_foreign_packages(self):
        for wrong in [{'sha256': 'weak'}, {'folder': 'https://example.test'}, {'folder': 'pool/main/../../elsewhere'}]:
            with self.assertRaises(ValueError):
                update_runtime.updated_lock(lock(), index('0.181.0', **wrong))

    def test_changes_only_mentions_of_what_is_bundled(self):
        new = update_runtime.updated_lock(lock(), index('0.181.0'))
        text = 'Codex 0.180.0 (Apache-2.0) /tree/rust-v0.180.0 OpenSSL 4.1.1 (Apache-2.0). Tested with 0.180.0.'
        self.assertEqual(update_runtime.replace_versions(text, lock(), new),
                         'Codex 0.181.0 (Apache-2.0) /tree/rust-v0.181.0 OpenSSL 4.2.0 (Apache-2.0). Tested with 0.180.0.')

    def test_real_lock_and_notices_agree(self):
        real = json.loads(update_runtime.LOCK.read_text())
        self.assertIsNotNone(update_runtime.version_key(real['packages']['codex']['version']))
        notices = update_runtime.NOTICES.read_text(encoding='utf-8')
        for mention in [f"Codex {real['version']} (", real['source'], f"OpenSSL {real['packages']['openssl']['version'].split(':')[-1].split('-')[0]} ("]:
            self.assertIn(mention, notices)


if __name__ == '__main__':
    unittest.main()
