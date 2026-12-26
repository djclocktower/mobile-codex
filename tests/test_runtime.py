import io
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
import prepare_runtime as runtime  # noqa: E402

HOST = {b'codex-code-mode-host': 2}
PROGRAM = b'\x7fELF' + b'codex-code-mode-host\0' * 2 + runtime.RUNPATH + b'suffix'


def deb(folder, entries):
    """A Debian package with these files; None stands for a link out of the package."""
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode='w:xz') as tar:
        for name, content in entries.items():
            info = tarfile.TarInfo('./' + runtime.PREFIX + name)
            if content is None:
                info.type, info.linkname = tarfile.SYMTYPE, '/etc/passwd'
            else:
                info.size = len(content)
            tar.addfile(info, None if content is None else io.BytesIO(content))
    path = Path(folder) / 'package.deb'
    archive = b'!<arch>\n'
    for name, body in {'debian-binary': b'2.0\n', 'data.tar.xz': data.getvalue()}.items():
        archive += f"{name + '/':<16}{0:<12}{0:<6}{0:<6}{'100644':<8}{len(body):<10}`\n".encode() + body + b'\n' * (len(body) % 2)
    path.write_bytes(archive)
    return path


class PackagingTests(unittest.TestCase):
    def test_every_new_name_fits_and_is_installed_by_android(self):
        for old, new in runtime.NAMES.items():
            self.assertEqual(len(old), len(new))
            self.assertRegex(new.decode(), r'^lib[a-z0-9]+\.so$')
        self.assertLessEqual({name.decode() for name in runtime.NAMES.values()}, set(runtime.FILES))

    def test_names_and_library_folder_change_without_moving_anything(self):
        patched = runtime.patch(PROGRAM, HOST)
        self.assertEqual(len(patched), len(PROGRAM))
        self.assertEqual(patched.count(b'libcodexmodehostx.so\0'), 2)
        self.assertIn(b'\0$ORIGIN\0', patched)
        self.assertNotIn(b'com.termux', patched)
        self.assertTrue(patched.endswith(b'\0suffix'))

    def test_an_unknown_layout_is_refused(self):
        for data in [PROGRAM + b'codex-code-mode-host', PROGRAM.replace(b'codex-code-mode-host', b'codex-other-mode-hos', 1), PROGRAM.replace(runtime.RUNPATH, b''), PROGRAM + runtime.RUNPATH]:
            with self.assertRaisesRegex(ValueError, 'review the new runtime'):
                runtime.patch(data, HOST)

    def test_only_named_ordinary_files_leave_the_package(self):
        with tempfile.TemporaryDirectory() as folder:
            package = deb(folder, {'bin/codex': b'program', 'bin/other': b'ignored', 'bin/link': None})
            self.assertEqual(runtime.package_files(package, ['bin/codex']), {'bin/codex': b'program'})
            with self.assertRaisesRegex(ValueError, 'lacks'):
                runtime.package_files(package, ['bin/codex', 'bin/missing'])
            with self.assertRaisesRegex(ValueError, 'Unexpected archive member'):
                runtime.package_files(package, ['bin/link'])


if __name__ == '__main__':
    unittest.main()
