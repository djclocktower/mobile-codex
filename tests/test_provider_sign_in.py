"""Connecting Claude and Gemini: the runner against fake CLIs that sign in the way the real ones do."""
import json
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/main/assets/rooms'
FAKE = ROOT / 'tests/fixtures/fake-agents/agent.py'
DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))


@unittest.skipIf(os.name == 'nt', 'the fake CLIs need a Unix host')
class SignIn(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def start(self, provider, action='connect', installed=True, **extra):
        work, home = self.root / 'work' / provider, self.root / 'homes' / provider
        work.mkdir(parents=True, exist_ok=True)
        (home / '.local/bin').mkdir(parents=True, exist_ok=True)
        for name in ('provider-runtime.py', 'terminal_io.py'):
            shutil.copy(SOURCE / name, work / name)
        if installed and not (home / '.local/bin' / provider).exists():
            (home / '.local/bin' / provider).symlink_to(FAKE)
        env = {key: value for key, value in os.environ.items() if key not in ('DISPLAY', 'WAYLAND_DISPLAY', 'BROWSER')}
        # The PC app may itself have been started over SSH; that must not bring the code back.
        env.update({'MC_PROVIDER_HOMES': str(self.root / 'homes'), 'SSH_CONNECTION': '192.0.2.1 1 192.0.2.2 22', **extra})
        process = subprocess.Popen([sys.executable, str(work / 'provider-runtime.py'), provider, action], env=env,
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True)
        process.events, lines = [], queue.Queue()

        def read():
            for line in process.stdout:
                lines.put(json.loads(line))
            lines.put(None)
        threading.Thread(target=read, daemon=True).start()

        def wait(kind=None, seconds=30):
            """The next event of that kind, or the exit code once the runner has ended."""
            while True:
                event = lines.get(timeout=seconds)
                if event is None:
                    self.assertIsNone(kind, f'{kind} never came: {process.events}')
                    return process.wait(timeout=5)
                process.events.append(event)
                if kind and event['kind'] == kind:
                    return event
        process.until = wait

        def cleanup():
            if process.poll() is None:
                process.kill()
            process.wait()
            process.stdin.close()
            process.stdout.close()
        self.addCleanup(cleanup)
        return process

    def back(self, url, code='one-time-code', **change):
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
        redirect = query['redirect_uri'][0]
        return DIRECT.open(redirect + '?' + urllib.parse.urlencode({'code': code, 'state': query['state'][0], **change}), timeout=10).status

    @staticmethod
    def port(url):
        return urllib.parse.urlsplit(urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)['redirect_uri'][0]).port

    def steps(self, process):
        return [event['step'] for event in process.events if event['kind'] == 'step']

    def test_the_browser_brings_the_user_back_without_a_code(self):
        for provider, host in (('claude', 'claude.com'), ('agy', 'accounts.google.com')):
            with self.subTest(provider):
                process = self.start(provider)
                page = process.until('signInPage')
                self.assertEqual((page['opened'], page['needsCode']), (False, False))
                self.assertEqual(urllib.parse.urlsplit(page['url']).hostname, host)
                self.assertEqual(self.back(page['url']), 200)
                self.assertEqual(process.until(), 0)
                self.assertEqual(self.steps(process), ['opening', 'finishing'])
                self.assertFalse((self.root / 'work' / provider / 'sign-in-page').exists(), 'the page address does not stay on disk')

    def test_a_cli_that_asks_for_a_code_gets_one(self):
        for provider in ('claude', 'agy'):
            with self.subTest(provider):
                process = self.start(provider, FAKE_SIGN_IN='code')
                page = process.until('signInPage')
                self.assertTrue(page['needsCode'])
                process.stdin.write(json.dumps({'text': 'one-time-code\n'}) + '\n')
                process.stdin.flush()
                self.assertEqual(process.until(), 0)
                self.assertNotIn('one-time-code', json.dumps(process.events))

    def test_claude_also_offers_the_page_that_shows_a_code(self):
        process = self.start('claude')
        process.until('signInPage')
        if not any(event['kind'] == 'codePage' for event in process.events):
            process.until('codePage')
        shown = next(event['url'] for event in process.events if event['kind'] == 'codePage')
        self.assertTrue(shown.startswith('https://claude.ai/oauth/authorize?z-'))
        process.stdin.write(json.dumps({'text': 'one-time-code\n'}) + '\n')
        process.stdin.flush()
        self.assertEqual(process.until(), 0)

    def test_an_account_that_is_already_there_opens_nothing(self):
        for provider in ('claude', 'agy'):
            (self.root / 'homes' / provider).mkdir(parents=True)
            (self.root / 'homes' / provider / 'session').touch()
            process = self.start(provider)
            self.assertEqual(process.until(), 0)
            self.assertEqual(process.events, [])

    def test_two_agents_connect_at_once(self):
        both = [self.start('claude'), self.start('agy')]
        pages = [process.until('signInPage')['url'] for process in both]
        for url in reversed(pages):
            self.back(url)
        self.assertEqual([process.until() for process in both], [0, 0])

    def test_cancel_ends_the_cli_and_frees_its_port(self):
        for provider in ('claude', 'agy'):
            with self.subTest(provider):
                process = self.start(provider)
                port = self.port(process.until('signInPage')['url'])
                socket.create_connection(('127.0.0.1', port), timeout=5).close()
                process.stdin.close()
                self.assertNotEqual(process.until(), 0)
                with self.assertRaises(ConnectionRefusedError):
                    socket.create_connection(('127.0.0.1', port), timeout=5)
                self.assertFalse(any(event['kind'] == 'runtime-error' for event in process.events))

    def test_a_wrong_return_does_not_sign_in(self):
        process = self.start('agy')
        page = process.until('signInPage')
        with self.assertRaises(urllib.error.HTTPError):
            self.back(page['url'], state='forged')
        self.assertIsNone(process.poll())
        self.back(page['url'])
        self.assertEqual(process.until(), 0)

    def test_a_refused_sign_in_says_what_to_do(self):
        process = self.start('claude', FAKE_SIGN_IN='refuse')
        self.assertEqual(process.until('runtime-error')['message'], 'Claude did not finish signing in. Press Connect to try again.')
        self.assertEqual(process.until(), 1)
        self.assertTrue(any('status code 400' in event.get('text', '') for event in process.events), 'the reason stays in the log')

    def test_missing_agents_are_installed_first(self):
        # A stand-in curl hands over an installer that puts the fake CLI in place.
        tools = self.root / 'tools'
        tools.mkdir()
        (tools / 'curl').write_text('#!/bin/sh\nwhile [ $# -gt 1 ]; do [ "$1" = --output ] && out=$2; shift; done\n'
                                    'case $1 in *claude*) name=claude;; *) name=agy;; esac\n'
                                    f'printf \'#!/bin/bash\\necho Installing\\nln -s "{FAKE}" "$HOME/.local/bin/%s"\\n\' $name > "$out"\n')
        (tools / 'curl').chmod(0o755)
        for provider in ('claude', 'agy'):
            with self.subTest(provider):
                process = self.start(provider, installed=False, PATH=str(tools) + os.pathsep + os.environ['PATH'])
                self.back(process.until('signInPage')['url'])
                self.assertEqual(process.until(), 0)
                self.assertEqual(self.steps(process), ['installing', 'opening', 'finishing'])

    def test_sign_out_and_the_account_shown_while_signed_in(self):
        for provider, plan in (('claude', 'Max'), ('agy', '')):
            with self.subTest(provider):
                self.start(provider, 'probe').until()
                (self.root / 'homes' / provider / 'session').touch()
                probe = self.start(provider, 'probe').until('probe')
                self.assertEqual((probe['state'], probe['account'], probe['plan']), ('ready', 'sam@example.test', plan))
                self.assertFalse((self.root / 'work' / provider / 'usage-check.log').exists())
                self.assertEqual(self.start(provider, 'logout').until(), 0)
                probe = self.start(provider, 'probe').until('probe')
                self.assertEqual((probe['state'], probe['account']), ('login_required', ''))

    def test_checks_never_open_a_browser(self):
        process = self.start('claude', 'probe', DISPLAY=':0')
        self.assertEqual(process.until('probe')['state'], 'login_required')
        source = (SOURCE / 'provider-runtime.py').read_text(encoding='utf-8')
        self.assertEqual(len(re.findall(r'signing_in=True', source)), 1)

    def test_a_page_address_is_never_run_as_a_command(self):
        process = self.start('claude')
        page = process.until('signInPage')['url']
        marker = self.root / 'ran'
        hostile = f'https://claude.com/x?a=$(touch {marker})&b=`touch {marker}`;touch {marker}\'"'
        subprocess.run([str(self.root / 'work/claude/opener/xdg-open'), hostile], check=True)
        self.assertEqual(process.until('signInPage')['url'], hostile)
        self.assertFalse(marker.exists())
        self.back(page)
        self.assertEqual(process.until(), 0)


if __name__ == '__main__':
    unittest.main()
