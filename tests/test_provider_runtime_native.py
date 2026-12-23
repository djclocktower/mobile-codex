"""The provider runtime also runs directly on a PC host, outside the phone's Linux guest."""
import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/main/assets/rooms'

FAKE_CLAUDE = '''#!/bin/sh
case "$1" in
  --version) echo "9.9.9 (Fake)";;
  --help) printf '%s\\n' "  --input-format" "  --output-format" "  --resume" "  --model <model>  e.g. 'sonnet'";;
  auth) echo '{"loggedIn": false}'; exit 1;;
  *) printf '%s\\n' "$@" > "$HOME/argv.txt";;
esac
'''


class NativeProviderRuntime(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.homes = Path(self.temp.name) / 'homes'
        self.work = Path(self.temp.name) / 'work' / 'claude' / 'setup'
        self.work.mkdir(parents=True)
        for name in ('provider-runtime.py', 'terminal_io.py', 'mobile-mcp.py'):
            (self.work / name).write_bytes((SOURCE / name).read_bytes())
        self.addCleanup(self.temp.cleanup)

    def run_runtime(self, *args):
        env = {**os.environ, 'MC_PROVIDER_HOMES': str(self.homes)}
        return subprocess.run([sys.executable, str(self.work / 'provider-runtime.py'), *args], env=env,
                              stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)

    def install_fake(self):
        binary = self.homes / 'claude/.local/bin/claude'
        binary.parent.mkdir(parents=True)
        binary.write_text(FAKE_CLAUDE, encoding='utf-8')
        binary.chmod(binary.stat().st_mode | stat.S_IXUSR)
        return binary

    def test_guest_paths_stay_the_default(self):
        text = (SOURCE / 'provider-runtime.py').read_text(encoding='utf-8')
        self.assertIn("else Path('/root/mobile-codex')", text)
        self.assertIn("else Path('/workspace')", text)
        self.assertIn("else '/usr/bin/python3'", text)

    @unittest.skipIf(os.name == 'nt', 'the provider runtime needs a Unix host')
    def test_missing_cli_is_reported_from_the_private_home(self):
        result = self.run_runtime('claude', 'probe')
        probe = json.loads(result.stdout.strip().splitlines()[-1])
        self.assertEqual(probe['state'], 'missing')
        self.assertNotIn('Linux', probe['reason'])
        self.assertTrue((self.homes / 'claude').is_dir(), 'the provider home is created under the host-named folder')
        self.assertTrue((self.work / 'open-browser').is_file(), 'the browser stub is written beside the script')

    @unittest.skipIf(os.name == 'nt', 'the provider runtime needs a Unix host')
    def test_signed_out_cli_is_probed_and_run_with_host_paths(self):
        self.install_fake()
        probe = json.loads(self.run_runtime('claude', 'probe').stdout.strip().splitlines()[-1])
        self.assertEqual((probe['state'], probe['auth'], probe['version']), ('login_required', 'signed_out', '9.9.9 (Fake)'))
        (self.work / 'run.json').write_text(json.dumps({'model': 'sonnet', 'mode': 'read', 'approvalMode': 'ask',
                                                         'mcp': {'port': 1, 'token': 't'}}), encoding='utf-8')
        self.assertEqual(self.run_runtime('claude', 'run').returncode, 0)
        argv = (self.homes / 'claude/argv.txt').read_text(encoding='utf-8').splitlines()
        self.assertEqual(argv[argv.index('--mcp-config') + 1], str(self.work.resolve() / 'mcp.json'))
        server = json.loads((self.work / 'mcp.json').read_text(encoding='utf-8'))['mcpServers']['mobile']
        self.assertEqual(server['command'], sys.executable)
        self.assertEqual(server['args'], [str(self.work.resolve() / 'mobile-mcp.py'), str(self.work.resolve() / 'run.json')])


if __name__ == '__main__':
    unittest.main()


import importlib.util
_spec = importlib.util.spec_from_file_location('room_runtime_rows', SOURCE / 'provider-runtime.py')
runtime = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(runtime)


FAKE_AGY = '''#!/bin/sh
case "$1 $2" in
  "--help ") printf '%s\\n' "Available subcommands:" "  login           Sign in to your account" LOGOUT >&2;;
  "logout ") echo logout >> "$HOME/calls.txt"; [ -n "$STUCK" ] || rm -f "$HOME/session";;
  "login --status") [ -f "$HOME/session" ];;
  " ") echo "open signed-$([ -f "$HOME/session" ] && echo in || echo out)" >> "$HOME/calls.txt";;
esac
'''


@unittest.skipIf(os.name == 'nt', 'the fake CLI is a shell script')
class AgySwitchAccount(unittest.TestCase):
    def login(self, config, logout='"  logout          Sign out"', **extra):
        with tempfile.TemporaryDirectory() as temp:
            home, work = Path(temp) / 'homes/agy', Path(temp) / 'work'
            (home / '.local/bin').mkdir(parents=True)
            work.mkdir()
            for name in ('provider-runtime.py', 'terminal_io.py', 'mobile-mcp.py'):
                (work / name).write_bytes((SOURCE / name).read_bytes())
            (work / 'run.json').write_text(json.dumps(config), encoding='utf-8')
            (home / 'session').touch()
            binary = home / '.local/bin/agy'
            binary.write_text(FAKE_AGY.replace('LOGOUT', logout), encoding='utf-8')
            binary.chmod(0o755)
            # Input stays open, as in the app: its end would stop the sign-in terminal.
            with subprocess.Popen([sys.executable, str(work / 'provider-runtime.py'), 'agy', 'login'],
                                  env={**os.environ, 'MC_PROVIDER_HOMES': str(home.parent), **extra},
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process:
                output = process.stdout.read()
                code = process.wait(timeout=30)
            calls = home / 'calls.txt'
            return code, output, calls.read_text().splitlines() if calls.exists() else []

    def test_signing_in_again_leaves_the_current_account_first(self):
        self.assertEqual(self.login({'switchAccount': True})[2], ['logout', 'open signed-out'])

    def test_a_first_sign_in_does_not_sign_out(self):
        self.assertEqual(self.login({})[2], ['open signed-in'])

    def test_a_cli_without_the_command_still_opens(self):
        self.assertEqual(self.login({'switchAccount': True}, logout='')[2], ['open signed-in'])

    def test_a_failed_sign_out_is_reported(self):
        code, output, calls = self.login({'switchAccount': True}, STUCK='1')
        self.assertEqual((code, calls), (1, ['logout']))
        self.assertIn('Could not sign out', output)


class AgyModelRows(unittest.TestCase):
    def test_the_cli_s_own_format_keeps_every_neon_row(self):
        # Copied from agy 1.6.3, which separates slug and name with a tab.
        listing = ('gemini-4-neon-high\tGemini 4 Neon (High)\ngemini-4-neon-xhigh\tGemini 4 Neon (XHigh)\n'
                   'gemini-4-neon-medium\tGemini 4 Neon (Medium)\ngemini-4-neon-low\tGemini 4 Neon (Low)\n'
                   'gemini-4-hydrogen-high\tGemini 4 Hydrogen (High)\n')
        self.assertEqual([m['id'] for m in runtime.parse_agy_models(listing)], [
            'gemini-4-neon-high', 'gemini-4-neon-xhigh', 'gemini-4-neon-medium', 'gemini-4-neon-low', 'gemini-4-hydrogen-high'])

    def test_rows_with_markers_and_an_overwritten_progress_line_are_read(self):
        listing = ('⠋ Fetching available models...\r\x1b[2Kgemini-4-hydrogen-high\tGemini 4 Hydrogen (High)\n'
                   'NEW gemini-4-neon-high   Gemini 4 Neon (High)\n* gemini-4-neon-low Gemini 4 Neon (Low)\n'
                   'Available models:\nPlease sign-in to continue now\n')
        self.assertEqual([(m['id'], m['label']) for m in runtime.parse_agy_models(listing)], [
            ('gemini-4-hydrogen-high', 'Gemini 4 Hydrogen (High)'), ('gemini-4-neon-high', 'Gemini 4 Neon (High)'),
            ('gemini-4-neon-low', 'Gemini 4 Neon (Low)')])
