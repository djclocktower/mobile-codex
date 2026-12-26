"""The provider runtime also runs directly on a PC host, outside the phone's Linux guest."""
import json
import os
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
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

    def test_a_tool_call_never_goes_through_a_proxy(self):
        reached = {'app': [], 'proxy': []}

        def server(name):
            class Handler(BaseHTTPRequestHandler):
                def do_POST(self):
                    self.rfile.read(int(self.headers['Content-Length']))
                    reached[name].append(self.headers['Authorization'])
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(b'{"content": "hello"}')

                def log_message(self, *args):
                    pass
            made = HTTPServer(('127.0.0.1', 0), Handler)
            threading.Thread(target=made.serve_forever, daemon=True).start()
            self.addCleanup(made.server_close)
            self.addCleanup(made.shutdown)
            return made.server_port

        config = self.work / 'run.json'
        config.write_text(json.dumps({'mcp': {'port': server('app'), 'token': 'private'}}))
        proxy = 'http://127.0.0.1:%d' % server('proxy')
        env = {k: v for k, v in os.environ.items() if k.lower() != 'no_proxy'}
        env.update({name: proxy for name in ('http_proxy', 'HTTP_PROXY', 'all_proxy', 'ALL_PROXY')})
        call = {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': {'name': 'mobile_read', 'arguments': {'path': 'a.txt'}}}
        done = subprocess.run([sys.executable, str(self.work / 'mobile-mcp.py'), str(config)], env=env, input=json.dumps(call) + '\n',
                              capture_output=True, text=True, timeout=60)
        self.assertIn('hello', done.stdout, done.stderr)
        self.assertEqual(reached, {'app': ['Bearer private'], 'proxy': []})


if __name__ == '__main__':
    unittest.main()


import importlib.util
_spec = importlib.util.spec_from_file_location('room_runtime_rows', SOURCE / 'provider-runtime.py')
runtime = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(runtime)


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
