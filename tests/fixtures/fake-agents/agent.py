#!/usr/bin/env python3
"""Stand-ins for `claude`, `agy` and `codex`, and for the user's browser; the file name chooses which.
To try the app with them: `node tests/fixtures/fake-agents/start.cjs` (see there). turns.py says what they do in a chat.

They copy what the real programs were seen to do (Claude Code 2.1.358, agy 1.6.4, codex 0.177.4): ask the
system's opener to show a page whose redirect_uri is a local port they listen on, and finish when
the browser calls it. Without a usable opener they print a page that ends in a code instead.
FAKE_SIGN_IN: `code` ignores the opener, `refuse` ends with an error, `busy` (codex) has no free port.
FAKE_BROWSER: `idle` is a user who never finishes the page.
"""
import http.server
import json
import os
import secrets
import shutil
import subprocess
import sys
import threading
import urllib.parse
import urllib.request
from pathlib import Path

import turns

NAME = Path(sys.argv[0]).name
ARGS = sys.argv[1:]
MODE = os.environ.get('FAKE_SIGN_IN', '')
HOME = Path(os.environ.get('CODEX_HOME' if NAME == 'codex' else 'HOME', '.'))
SESSION = HOME / ('auth.json' if NAME == 'codex' else 'session')
CODE = 'one-time-code'


def say(text):
    print(text, flush=True)


def listen(path, state, done, last=''):
    """The CLI's own local address: only the right path with the right state finishes the sign-in.
    Codex redirects to a `last` page of its own and is done once that was read."""
    accepted = []

    class Callback(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            url = urllib.parse.urlsplit(self.path)
            query = urllib.parse.parse_qs(url.query)
            good = url.path == path and query.get('state') == [state] and query.get('code') == [CODE]
            if good:
                accepted.append(query)
            if good and last:
                self.send_response(302)
                self.send_header('Location', f'http://localhost:{self.server.server_port}{last}?id=x')
                self.end_headers()
                return
            finished = good or bool(accepted) and url.path == last
            self.send_response(200 if finished else 400)
            self.end_headers()
            self.wfile.write(b'You can close this page.')
            if finished:
                done(accepted[0])

        def log_message(self, *_):
            pass
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Callback)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def page(host, redirect, state):
    return f'https://{host}?' + urllib.parse.urlencode({'response_type': 'code', 'redirect_uri': redirect, 'state': state, 'code_challenge': 'x'})


def finish(event, prompt):
    def typed():
        print(prompt, end='', flush=True)
        for line in sys.stdin:
            if line.strip() == CODE:
                event.set()
                return
            say('Invalid code.')
    threading.Thread(target=typed, daemon=True).start()
    event.wait()
    SESSION.write_text('signed in', encoding='utf-8')


def opener():
    """What the real CLIs look at before they decide that a browser can be opened."""
    if MODE == 'code' or os.environ.get('SSH_CONNECTION') or not (os.environ.get('DISPLAY') or os.environ.get('WAYLAND_DISPLAY')):
        return None
    return os.environ.get('BROWSER') if NAME == 'claude' else shutil.which('xdg-open')


def login():
    if MODE == 'refuse':
        say('Login failed: Request failed with status code 400')
        sys.exit(1)
    event, state, browser = threading.Event(), secrets.token_hex(8), opener()
    if NAME == 'claude':
        port = listen('/callback', state, lambda _: event.set()).server_port
        say('Opening browser to sign in…')
        if browser:
            subprocess.run([browser, page('claude.com/cai/oauth/authorize', f'http://localhost:{port}/callback', state)], check=False)
        say("If the browser didn't open, visit: https://claude.ai/oauth/authorize?z-" + state)
        finish(event, 'Paste code here if prompted > ')
        say('Login successful.')
    elif browser:
        port = listen('/auth/callback', state, lambda _: event.set()).server_port
        url = page('accounts.google.com/o/oauth2/auth', f'http://localhost:{port}/auth/callback', state)
        subprocess.run([browser, url], check=False)
        say(url + '\n\nWaiting for sign-in to complete...')
        event.wait()
        SESSION.write_text('signed in', encoding='utf-8')
    else:
        say("Browser sign-in isn't available here (no graphical display available); switching to manual code entry.")
        say(page('accounts.google.com/o/oauth2/auth', 'https://antigravity.google/oauth-callback', state))
        finish(event, 'Paste the authorization code (or full callback URL) and press Enter: ')


def claude():
    if ARGS[:1] == ['--version']:
        say('9.9.9 (Fake)')
    elif ARGS[:1] == ['--help']:
        say("  --input-format\n  --output-format\n  --resume\n  --model <model>  e.g. 'sonnet'")
    elif ARGS[:2] == ['auth', 'status']:
        signed = SESSION.exists()
        say(json.dumps({'loggedIn': signed, **({'email': 'sam@example.test', 'subscriptionType': 'max'} if signed else {})}))
        sys.exit(0 if signed else 1)
    elif ARGS[:2] == ['auth', 'login']:
        login()
    elif ARGS[:2] == ['auth', 'logout']:
        SESSION.unlink(missing_ok=True)
    elif ARGS == ['-p', '/usage']:
        say('Current session: 28% used · resets Dec 31, 7pm (UTC)')
    elif '--include-partial-messages' in ARGS:
        turns.claude(ARGS, HOME)
    elif '-p' in ARGS:
        sys.stdin.readline()
        say(json.dumps({'type': 'control_response', 'response': {'response': {'models': [
            {'value': 'opus', 'displayName': 'Opus', 'supportsEffort': True, 'supportedEffortLevels': ['low', 'high']}]}}}))


def agy():
    signed = SESSION.exists()
    if ARGS[:1] == ['--version']:
        say('9.9.9')
    elif ARGS[:1] == ['--help']:
        print('  --conversation\n  --input-format\n  --output-format\n  --log-file\n\nAvailable subcommands:\n'
              '  login           Sign in to your account\n  logout          Sign out', file=sys.stderr)
    elif ARGS == ['login', '--status']:
        sys.exit(0 if signed else 1)
    elif ARGS == ['login']:
        login()
    elif ARGS == ['logout']:
        SESSION.unlink(missing_ok=True)
    elif not signed:
        print('Error: not signed in', file=sys.stderr)
        sys.exit(1)
    elif '--agent' in ARGS:
        turns.gemini(ARGS, HOME)
    elif ARGS == ['models']:
        say('gemini-9-pro-high\tGemini 9 Pro (High)')
    elif ARGS[-2:] == ['-p', '/usage']:
        if ARGS[0] == '--log-file':
            Path(ARGS[1]).write_text('server_oauth.go:314] applyAuthResult: email=sam@example.test, authMethod=consumer\n', encoding='utf-8')
        say('Gemini Models\tWeekly Limit\t64%\t2099-01-01T00:00:00Z')


def codex():
    waiting, chats, send = {}, turns.Codex(HOME), turns.send

    def account():
        return {'type': 'chatgpt', 'email': json.loads(SESSION.read_text())['tokens']['account_id'], 'planType': 'pro'} if SESSION.exists() else None
    for line in sys.stdin:
        request = json.loads(line)
        method, params, result = request.get('method'), request.get('params') or {}, {}
        if not method:
            chats.answered(request)
        if 'id' not in request or not method:
            continue
        if method == 'account/read':
            result = {'account': account(), 'requiresOpenaiAuth': True}
        elif method == 'model/list':
            result = {'data': [{'id': 'gpt-9', 'model': 'gpt-9', 'displayName': 'GPT-9', 'isDefault': True, 'defaultReasoningEffort': 'medium',
                                'supportedReasoningEfforts': [{'reasoningEffort': 'medium'}, {'reasoningEffort': 'high'}], 'serviceTiers': []}]}
        elif method == 'account/rateLimits/read':
            result = {'rateLimits': {'primary': {'usedPercent': 12, 'windowDurationMins': 300, 'resetsAt': 4070908800}}}
        elif method == 'account/logout':
            SESSION.unlink(missing_ok=True)
        elif method == 'account/login/cancel':
            server = waiting.pop(params['loginId'], None)
            if server:
                server.shutdown()
                server.server_close()
                send({'method': 'account/login/completed', 'params': {'loginId': params['loginId'], 'success': False, 'error': 'Login server error: Login cancelled'}})
            result = {'status': 'canceled' if server else 'notFound'}
        elif method == 'account/login/start':
            login_id, state = secrets.token_hex(4), secrets.token_hex(8)

            def done(query, login_id=login_id):
                # The page decides who signs in: `account` picks another user than usual.
                email = query.get('account', ['sam'])[0] + '@example.test'
                SESSION.write_text(json.dumps({'tokens': {'access_token': 'fake-' + secrets.token_hex(4), 'account_id': email}}), encoding='utf-8')
                send({'method': 'account/login/completed', 'params': {'loginId': login_id, 'success': True, 'error': None}})
            if params.get('type') == 'chatgptDeviceCode':
                result = {'type': 'chatgptDeviceCode', 'loginId': login_id, 'userCode': 'FAKE-CODE', 'verificationUrl': 'https://auth.openai.com/codex/device'}
            elif MODE == 'busy':
                send({'id': request['id'], 'error': {'code': -32603, 'message': 'failed to start login server: Address already in use'}})
                continue
            else:
                waiting[login_id] = listen('/auth/callback', state, done, '/success')
                result = {'type': 'chatgpt', 'loginId': login_id, 'authUrl': page('auth.openai.com/oauth/authorize', f'http://127.0.0.1:{waiting[login_id].server_port}/auth/callback', state)}
        else:
            try:
                result = chats.handle(method, params) or {}
            except turns.Failure as error:
                send({'id': request['id'], 'error': {'code': -32600, 'message': str(error)}})
                continue
        send({'id': request['id'], 'result': result})


def browser():
    """A user who signs in at once: the page sends the browser back to the CLI's local address."""
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(ARGS[0]).query)
    with open(os.environ['FAKE_BROWSER_LOG'], 'a', encoding='utf-8') as log:
        log.write(ARGS[0] + '\n')
    if os.environ.get('FAKE_BROWSER') != 'idle' and query.get('redirect_uri', [''])[0].startswith(('http://localhost:', 'http://127.0.0.1:')):
        back = query['redirect_uri'][0] + '?' + urllib.parse.urlencode({'code': CODE, 'state': query['state'][0]})
        urllib.request.build_opener(urllib.request.ProxyHandler({})).open(back, timeout=10).read()


{'claude': claude, 'agy': agy, 'codex': codex, 'xdg-open': browser}[NAME]()
