#!/usr/bin/env python3
"""Run official CLIs in Mobile Codex's private Linux guest, never external Termux.

No project directory is mounted here. All project/phone access goes through
mobile-mcp.py and the Android host's per-turn scope and approval checks.
"""
import argparse
import json
import os
from pathlib import Path
import re
import selectors
import shlex
import shutil
import subprocess
import sys
import time
import tempfile
from urllib.parse import parse_qs, urlsplit

LIMIT = 2 * 1024 * 1024
SAFE = re.compile(r'^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$')
# Together under providers.cjs' probe limit, whatever each step costs on a slow phone.
PROBE_SECONDS = 100
STEP_SECONDS = 30
SLOW_REASON = 'Could not check the account status. You may still be signed in; try again in a moment.'
SIGNED_OUT = re.compile(r'authentication required|unauthenticated|not (?:logged|signed)[- ]?in|\bplease (?:sign|log)[- ]?in\b|\b(?:sign|log)[- ]?in (?:first|required)\b', re.I)
NAMES = {'claude': 'Claude', 'agy': 'Gemini'}
# What a CLI must offer before the app can talk to it.
REQUIRED = {'claude': ('--input-format', '--output-format', '--resume'), 'agy': ('--input-format', '--output-format', '--conversation')}
SIGN_IN_HOSTS = {'claude': ('claude.com', 'claude.ai', 'platform.claude.com', 'console.anthropic.com'), 'agy': ('accounts.google.com',)}
# How long a CLI that printed its sign-in page may still take to open it itself.
OPENER_SECONDS = 8
NETWORK_FAILURE = re.compile(r'network|timed? ?out|unreachable|ENOTFOUND|ECONN|EAI_AGAIN|ETIMEDOUT', re.I)

# The Android app runs this inside its Linux guest at fixed paths. A PC host runs it
# directly: it names the folder that holds the private provider homes, and the folder
# this script was copied to is the workspace.
NATIVE = bool(os.environ.get('MC_PROVIDER_HOMES'))
HOMES = Path(os.environ['MC_PROVIDER_HOMES']) if NATIVE else Path('/root/mobile-codex')
WORKSPACE = Path(__file__).resolve().parent if NATIVE else Path('/workspace')
PYTHON = sys.executable if NATIVE else '/usr/bin/python3'
CURL = (shutil.which('curl') if NATIVE else None) or '/usr/bin/curl'
BASH = (shutil.which('bash') if NATIVE else None) or '/bin/bash'
# A Windows PC is only ever a direct host: its CLIs are .exe files installed by PowerShell.
WINDOWS = NATIVE and os.name == 'nt'
EXE = '.exe' if WINDOWS else ''
# No console window may flash up for a child of this windowless process.
HIDDEN = {'creationflags': 0x08000000} if WINDOWS else {}
if NATIVE:
    # An embedded Python does not put the script's own folder on its import path.
    sys.path.insert(0, str(WORKSPACE))
INSTALL_HINT = 'Not installed yet. Press Connect to set it up.'
# The opener below leaves the sign-in page here for sign_in() to pick up.
SIGN_IN_PAGE = WORKSPACE / 'sign-in-page'

def emit(**value):
    print(json.dumps(value, ensure_ascii=False), flush=True)

def write_json(file, value):
    file.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temp = file.with_suffix('.tmp')
    temp.write_text(json.dumps(value), encoding='utf-8')
    temp.chmod(0o600)
    temp.replace(file)

def environment(provider, signing_in=False):
    home = HOMES / provider
    home.mkdir(parents=True, exist_ok=True, mode=0o700)
    system = os.environ.get('PATH') or os.defpath if NATIVE else '/usr/local/bin:/usr/bin:/bin'
    env = {**os.environ, 'HOME': str(home), 'PATH': str(home / '.local/bin') + os.pathsep + system,
           'TERM': 'xterm-256color', 'LANG': 'C.UTF-8', 'NO_COLOR': '1',
           # Without this agy may keep its account in a keyring shared with the user's own installation.
           'AGY_CLI_FORCE_FILE_TOKEN_STORAGE': '1'}
    if provider == 'agy':
        # Every step reads the whole conversation again, which counts against the plan. By itself agy
        # shortens it only at several hundred thousand tokens.
        env.setdefault('AGY_CLI_AUTO_COMPACT_OVERRIDE', '120000')
    if WINDOWS:
        # Windows programs find the user's folder through USERPROFILE, not HOME.
        env['USERPROFILE'] = str(home)
        # Each CLI keeps its program data inside this private home too, apart from the user's own installation.
        for name, folder in (('LOCALAPPDATA', 'Local'), ('APPDATA', 'Roaming')):
            env[name] = str(home / 'AppData' / folder)
            (home / 'AppData' / folder).mkdir(parents=True, exist_ok=True)
        env['PATH'] = str(home / '.local' / 'bin') + os.pathsep + system
        if os.environ.get('MC_GIT_BASH'):
            env['CLAUDE_CODE_GIT_BASH_PATH'] = os.environ['MC_GIT_BASH']
    # A CLI returns from the browser by itself only when it believes it can open one. Outside a
    # sign-in it must believe the opposite, so that no check or turn ever opens a page.
    if signing_in:
        for name in ('SSH_CONNECTION', 'SSH_CLIENT', 'SSH_TTY', 'BROWSER'):
            env.pop(name, None)
        if not WINDOWS:
            opener = browser_opener()
            env['BROWSER'] = str(opener / 'xdg-open')
            env['PATH'] = str(opener) + os.pathsep + env['PATH']
            if not env.get('WAYLAND_DISPLAY'):
                env.setdefault('DISPLAY', ':0')
    else:
        env['SSH_CONNECTION'] = '127.0.0.1 1 127.0.0.1 1'
    return env

def browser_opener():
    """A folder whose xdg-open (macOS: open) hands the page to the app instead of a browser."""
    folder = WORKSPACE / 'opener'
    folder.mkdir(exist_ok=True, mode=0o700)
    page = shlex.quote(str(SIGN_IN_PAGE))
    for name in ('xdg-open', 'open'):
        script = folder / name
        script.write_text(f'#!/bin/sh\numask 077\nprintf %s "$1" > {page}.part && mv {page}.part {page}\n', encoding='utf-8')
        script.chmod(0o700)
    return folder

def capture(argv, env, timeout=20):
    try:
        p = subprocess.run(argv, env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=timeout,
                           **({'encoding': 'utf-8', 'errors': 'replace', **HIDDEN} if WINDOWS else {}))
        return p.returncode, p.stdout[:LIMIT], p.stderr[:LIMIT]
    except subprocess.TimeoutExpired:
        return 124, '', 'Timed out'

def interrupted(code):
    """The command never finished: too slow under PRoot, or killed by a signal."""
    return code == 124 or code < 0

def claude_authenticated(code, text):
    """True or False only when the CLI said so; None when it could not answer."""
    if interrupted(code):
        return None
    try:
        logged_in = json.loads(text).get('loggedIn')
    except (ValueError, AttributeError):
        return None
    if logged_in is False:
        return False
    return True if logged_in is True and code == 0 else None

def probe(provider, binary, env):
    if not Path(binary).is_file():
        return {'state': 'missing', 'auth': 'signed_out', 'reason': INSTALL_HINT, 'models': []}
    deadline = time.monotonic() + PROBE_SECONDS
    steps = []
    def remaining(limit):
        return max(1, min(limit, deadline - time.monotonic()))
    def run(*argv, limit=STEP_SECONDS):
        started = time.monotonic()
        code, out, err = capture([binary, *argv], env, timeout=remaining(limit))
        # Step details stay inside the runner; they are excluded from capability state.
        steps.append({'step': ' '.join(argv), 'code': code, 'ms': int((time.monotonic() - started) * 1000), 'error': err[-300:] if code else ''})
        return code, out, err
    code, version, error = run('--version')
    if interrupted(code) or (code != 0 and NETWORK_FAILURE.search(error)):
        return {'state': 'unverified', 'auth': 'unknown', 'reason': SLOW_REASON, 'models': [], 'steps': steps}
    if code:
        return {'state': 'unavailable', 'auth': 'unknown', 'reason': 'The CLI failed to run. Check the Linux libraries and the installation.', 'models': [], 'steps': steps}
    code, help_out, help_err = run('--help')
    help_text = help_out + '\n' + help_err  # agy prints its usage to stderr
    if interrupted(code) or (code != 0 and NETWORK_FAILURE.search(help_err)) or not help_text.strip():
        return {'state': 'unverified', 'auth': 'unknown', 'version': version.strip()[:150], 'reason': SLOW_REASON, 'models': [], 'steps': steps}
    if any(flag not in help_text for flag in REQUIRED[provider]):
        return {'state': 'unsupported', 'auth': 'unknown', 'version': version.strip(), 'reason': 'Update to a CLI version that supports session streaming.', 'models': [], 'steps': steps}
    models, usage, account, plan = [], [], '', ''
    if provider == 'claude':
        code, auth, _ = run('auth', 'status')
        authenticated = claude_authenticated(code, auth)
        account, plan = claude_account(auth)
        # Aliases are read from the installed CLI, never a baked-in model list.
        section = re.search(r'--model\b(.*?)(?=\n\s+--|\Z)', help_text, re.S)
        aliases = re.findall(r'[\'\"]([a-z][a-z0-9._:/-]+)[\'\"]', section.group(1) if section else '')
        models = [{'id': m, 'label': m, 'efforts': []} for m in dict.fromkeys(aliases) if SAFE.fullmatch(m)]
        # Effort is intentionally disabled until this exact model advertises
        # supportedEffortLevels through the SDK initialize response.
        if authenticated:
            models = claude_models(binary, env, remaining(STEP_SECONDS))
            # /usage is a local command: it reports plan limits without sending a prompt.
            code, report, _ = run('-p', '/usage')
            usage = parse_claude_usage(report) if code == 0 else []
    else:
        code, listing, _ = run('models')
        if code == 0:
            models = parse_agy_models(listing)
            if NATIVE:
                # Kept beside the CLI's own files so a short menu can be compared with what the CLI printed.
                try:
                    (Path(env['HOME']) / 'models-listing.txt').write_text(listing, encoding='utf-8')
                except (OSError, KeyError):
                    pass
        # agy names its account only in its log.
        log = WORKSPACE / 'usage-check.log'
        logged = ('--log-file', str(log)) if '--log-file' in help_text else ()
        authenticated, usage = agy_status(*run(*logged, '-p', '/usage'))
        account = agy_account(log)
    state, auth, reason = {True: ('ready', 'signed_in', ''),
                           False: ('login_required', 'signed_out', 'Press Connect to sign in.'),
                           None: ('unverified', 'unknown', SLOW_REASON)}[authenticated]
    return {'state': state, 'auth': auth,
            'version': version.strip()[:150], 'models': models, 'transport': 'app-linux',
            'usage': usage if authenticated else [],
            'account': account if authenticated else '', 'plan': plan if authenticated else '',
            'reason': reason, 'steps': steps,
            'nativeAutoReview': supports_auto_review(provider, help_text),
            'nativeApproval': False, 'approval': 'mobile-mcp', 'resume': True, 'streaming': True}

def claude_account(status):
    """The address and plan in `claude auth status`; empty when it does not say."""
    try:
        value = json.loads(status)
        plan = value.get('subscriptionType') or ''
        return str(value.get('email') or '')[:200], str(plan)[:40].replace('_', ' ').capitalize()
    except (ValueError, AttributeError):
        return '', ''

def agy_account(log):
    try:
        found = re.findall(r'applyAuthResult: email=([^,\s@]+@[^,\s@]+)', log.read_text(encoding='utf-8', errors='replace'))
        log.unlink()
    except OSError:
        return ''
    return found[-1][:200] if found else ''

def supports_auto_review(provider, help_text):
    section = re.search(r'--permission-mode\b(.*?)(?=\n\s+--|\Z)', help_text, re.S)
    return provider == 'claude' and bool(section and re.search(r'\bauto\b', section.group(1)))

def claude_models(binary, env, timeout=45):
    process = subprocess.Popen([binary, '-p', '--input-format', 'stream-json', '--output-format', 'stream-json',
        '--verbose', '--tools', '', '--strict-mcp-config', '--mcp-config', '{"mcpServers":{}}',
        '--setting-sources', '', '--settings', '{"disableAllHooks":true}'],
        env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
        **({'encoding': 'utf-8', 'errors': 'replace', **HIDDEN} if WINDOWS else {}))
    import queue
    import threading
    lines = queue.Queue()
    def read():
        for line in process.stdout:
            lines.put(line)
        lines.put(None)
    # A reader thread: select() cannot see lines already buffered by the text wrapper,
    # and the CLI may need several seconds to start in the Linux guest.
    threading.Thread(target=read, daemon=True).start()
    try:
        process.stdin.write(json.dumps({'type': 'control_request', 'request_id': 'models', 'request': {'subtype': 'initialize'}}) + '\n')
        process.stdin.flush()
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                line = lines.get(timeout=max(0.1, deadline - time.monotonic()))
            except queue.Empty:
                break
            if line is None:
                break
            try:
                value = json.loads(line)
            except ValueError:
                continue
            if value.get('type') != 'control_response':
                continue
            items = value.get('response', {}).get('response', {}).get('models', [])
            return [{'id': m['value'], 'label': m.get('displayName', m['value']),
                     'efforts': m.get('supportedEffortLevels') or [] if m.get('supportsEffort') else [],
                     'effortSupported': m.get('supportsEffort')}
                    for m in items if SAFE.fullmatch(m.get('value', ''))]
    except (OSError, KeyError):
        return []
    finally:
        # End of input lets the CLI exit by itself, so it can finish saving a refreshed token.
        try:
            process.stdin.close()
            process.wait(timeout=2)
        except (OSError, subprocess.TimeoutExpired):
            process.terminate()
            try:
                process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        for stream in (process.stdin, process.stdout):
            try:
                stream.close()
            except OSError:
                pass
    return []

AGY_MODEL_ID = re.compile(r'^[a-z][a-z0-9.]*(?:-[a-z0-9.]+)+$')

def parse_agy_models(listing):
    """Rows of `agy models`: a model slug, then its display name.

    AGY encodes reasoning in model slugs, so the exact slug is kept rather than a per-model effort.
    A row may carry a marker before the slug (a bullet, a lock, a "NEW" badge) and a progress line
    may have been overwritten in place, leaving the first row after a carriage return."""
    models, seen = [], set()
    for line in re.split(r'[\r\n]+', re.sub(r'\x1b\[[0-9;?]*[A-Za-z]', '', listing)):
        match = re.match(r'^\s*([a-z][a-z0-9._-]+)\s+(.+)$', line)
        slug, label = (match[1], match[2]) if match else ('', '')
        if not match or not AGY_MODEL_ID.fullmatch(slug):
            words = line.split()
            # One marker word at most, and only before something shaped like a model slug.
            if len(words) < 2 or not AGY_MODEL_ID.fullmatch(words[1]) or not re.search(r'\d', words[1]):
                if not match:
                    continue
            else:
                slug, label = words[1], ' '.join(words[2:]) or words[1]
        if SAFE.fullmatch(slug) and slug not in seen:
            seen.add(slug)
            models.append({'id': slug, 'label': label.strip(), 'efforts': []})
    return models

def arguments(provider, binary, config):
    approval = config.get('approvalMode', 'ask')
    if approval not in ('ask', 'allow-all', 'auto-review') or (approval == 'auto-review' and provider != 'claude'):
        raise ValueError('This provider does not support that approval mode.')
    for key in ('model', 'effort', 'sessionId'):
        if config.get(key) and not SAFE.fullmatch(config[key]):
            raise ValueError('Invalid CLI option: ' + key)
    if provider == 'claude':
        web = 'WebSearch,WebFetch' if approval == 'allow-all' and config.get('mode') == 'write' else 'WebSearch'
        args = [binary, '-p', '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose',
                '--include-partial-messages', '--tools', web, '--strict-mcp-config', '--mcp-config', str(WORKSPACE / 'mcp.json'),
                '--setting-sources', '', '--settings', '{"disableAllHooks":true}', '--permission-mode',
                'auto' if approval == 'auto-review' else 'dontAsk']
        # Pre-allowing the MCP wildcard skips Claude's classifier. Only manual/all
        # modes delegate approval entirely to Android; auto must pass the native gate.
        args += ['--append-system-prompt', 'WebSearch is available for public information in chat and project modes. Keep private context out of queries. Cite results and report search errors honestly.']
        if approval != 'auto-review':
            args += ['--allowedTools', web]
            if config.get('mode') != 'chat':
                args.append('mcp__mobile__*')
        if config.get('sessionId'):
            args += ['--resume', config['sessionId']]
    else:
        args = [binary, '--input-format', 'stream-json', '--output-format', 'stream-json',
                '--agent', 'mobile-room', '--disable-slash-commands']
        if config.get('sessionId'):
            args += ['--conversation', config['sessionId']]
    if config.get('model'):
        args += ['--model', config['model']]
    if config.get('effort'):
        args += ['--effort', config['effort']]
    return args

def configure(provider, config, env):
    server = {'command': PYTHON, 'args': [str(WORKSPACE / 'mobile-mcp.py'), str(WORKSPACE / 'run.json')]}
    mcp = {'mcpServers': {} if config.get('mode') == 'chat' else {'mobile': server}}
    write_json(WORKSPACE / 'mcp.json', mcp)
    if provider == 'agy':
        mcp['mcpServers']['attachments'] = {**server, 'args': [*server['args'], 'attachments']}
        # This HOME belongs only to this integration; never rewrite a user's
        # pre-existing Termux/desktop settings or credentials.
        home = Path(env['HOME'])
        settings_path = home / '.gemini/antigravity-cli/settings.json'
        settings = json.loads(settings_path.read_text(encoding='utf-8')) if settings_path.exists() else {}
        full = config.get('mode') == 'write' and config.get('approvalMode') == 'allow-all'
        settings.update({
            'toolPermission': 'request-review', 'artifactReviewPolicy': 'asks-for-review',
            'permissions': {'deny': ['command(*)', 'read_file(*)', 'write_file(*)'] + ([] if full else ['read_url(*)']),
                            'allow': ['mcp(attachments/read_attached_images)'] + (['read_url(*)'] if full else []) +
                                     ([] if config.get('mode') == 'chat' else ['mcp(mobile/*)'])}})
        write_json(settings_path, settings)
        write_json(WORKSPACE / '.agents/mcp_config.json', mcp)
        agent = WORKSPACE / '.agents/agents/mobile-room.md'
        agent.parent.mkdir(parents=True, exist_ok=True)
        web_tools = '[search_web, read_url_content]' if full else '[search_web]'
        agent.write_text('---\nname: mobile-room\ndescription: Mobile Codex room participant\nmainAgent: true\nsubagent: false\n'
                         f'commandExecutionPolicy: off\ninheritMcp: true\ntools: {web_tools}\n---\n'
                         'Use only the provided mobile MCP tools for project and phone operations.\n', encoding='utf-8')

CLAUDE_USAGE_LINE = re.compile(r'^\s*(\S.*?):\s*(\d{1,3}(?:\.\d+)?)%\s*used(?:\s*[·•|-]\s*resets\s+(.+?))?\s*$', re.I)
CLAUDE_RESET = re.compile(r'^([A-Za-z]{3})[a-z]*\s+(\d{1,2}),?\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)\s*\(UTC\)$', re.I)
MONTHS = ['jan', 'feb', 'mar', 'apr', 'may', 'jun', 'jul', 'aug', 'sep', 'oct', 'nov', 'dec']

def claude_reset_time(text, now=None):
    """'Oct 17, 7pm (UTC)' as an ISO time. /usage omits the year: use the next such date."""
    from datetime import datetime, timedelta, timezone
    match = CLAUDE_RESET.match(text.strip())
    if not match or match[1].lower()[:3] not in MONTHS:
        return ''
    now = now or datetime.now(timezone.utc)
    hour = int(match[3]) % 12 + (12 if match[5].lower() == 'pm' else 0)
    try:
        moment = datetime(now.year, MONTHS.index(match[1].lower()[:3]) + 1, int(match[2]), hour, int(match[4] or 0), tzinfo=timezone.utc)
        if moment < now - timedelta(days=1):
            moment = moment.replace(year=now.year + 1)
    except ValueError:
        return ''
    return moment.strftime('%Y-%m-%dT%H:%M:%SZ')

def parse_claude_usage(text, now=None):
    """Rows of `claude -p /usage`, e.g. 'Current week (all models): 40% used · resets Oct 17, 7pm (UTC)'."""
    rows = []
    for line in text.splitlines():
        match = CLAUDE_USAGE_LINE.match(line)
        if not match or len(rows) >= 8:
            continue
        label, reset = match[1].strip()[:80], (match[3] or '').strip()[:60]
        limit = 'week' if 'week' in label.lower() else 'session' if 'session' in label.lower() else ''
        rows.append({'label': label, 'limit': limit, 'remainingPercent': max(0.0, 100.0 - min(100.0, float(match[2]))),
                     'resetsAt': claude_reset_time(reset, now), 'resetText': reset})
    return rows

USAGE_LINE = re.compile(r'^\s*(\S.*?)(?:\t+|\s{2,})(\S.*?)(?:\t+|\s{2,})(\d{1,3}(?:\.\d+)?)%(?:(?:\t+|\s{2,})(\S+))?\s*$')

def parse_agy_usage(text):
    """Rows of `agy -p /usage`: model group, limit name, percent remaining, reset time."""
    rows = []
    for line in text.splitlines():
        match = USAGE_LINE.match(line)
        if match and len(rows) < 8:
            rows.append({'label': match[1].strip()[:80], 'limit': match[2].strip()[:80],
                         'remainingPercent': min(100.0, float(match[3])), 'resetsAt': (match[4] or '')[:40]})
    return rows

def agy_status(code, usage, error):
    """Whether agy is signed in, and its usage limits, from one /usage call.

    None means agy could not answer: a timeout or network failure is not a sign-out."""
    text = usage + '\n' + error
    if interrupted(code) or NETWORK_FAILURE.search(text):
        return None, []
    if SIGNED_OUT.search(text):
        return False, []
    rows = parse_agy_usage(text)
    if code or not rows:
        return None, []
    return True, rows

def signed_in(provider, binary, env):
    """True or False when the CLI said so, None when it could not answer."""
    if provider == 'claude':
        code, out, _ = capture([binary, 'auth', 'status'], env, timeout=STEP_SECONDS)
        return claude_authenticated(code, out)
    code = capture([binary, 'login', '--status'], env, timeout=STEP_SECONDS)[0]
    return {0: True, 1: False}.get(code)

def terminal(argv, env, output=None, poll=None):
    from terminal_io import run_terminal
    return run_terminal(argv, env, output or (lambda text: emit(kind='output', text=text)), columns=500,
                        input_result=lambda result: emit(kind='inputResult', **result), poll=poll)

def returns_by_itself(url):
    """Whether the browser ends on a local address the CLI listens on, instead of on a page showing a code."""
    target = urlsplit((parse_qs(urlsplit(url).query).get('redirect_uri') or [''])[0])
    return target.scheme == 'http' and target.hostname in ('localhost', '127.0.0.1')

def sign_in(provider, binary, env):
    """Run the CLI's own browser sign-in and tell the app which page to open."""
    SIGN_IN_PAGE.unlink(missing_ok=True)
    pending, printed, printed_at, announced = '', '', 0, False

    def output(text):
        # Whole lines only: the last one may be a prompt, and a page must not be cut in two.
        nonlocal pending, printed, printed_at
        *lines, pending = (pending + text.replace('\r', '\n'))[-LIMIT:].split('\n')
        for line in lines:
            for url in re.findall(r'https://[^\s<>"\']+', line):
                if urlsplit(url).hostname not in SIGN_IN_HOSTS[provider]:
                    continue
                printed, printed_at = url, time.monotonic()
                if not returns_by_itself(url):
                    emit(kind='codePage', url=url)
            if line.strip():
                emit(kind='output', text=line + '\n')

    def patience(url):
        # agy prints a page that ends in a code only after giving up on a browser; Claude always prints one.
        return 0 if WINDOWS or (provider == 'agy' and not returns_by_itself(url)) else OPENER_SECONDS

    def poll():
        nonlocal announced
        if SIGN_IN_PAGE.exists():
            url = SIGN_IN_PAGE.read_text(encoding='utf-8', errors='replace')
            SIGN_IN_PAGE.unlink()
        elif printed and not announced and time.monotonic() - printed_at > patience(printed):
            url = printed
        else:
            return
        announced = True
        # On Windows the CLI has already opened the default browser itself.
        emit(kind='signInPage', url=url, opened=WINDOWS, needsCode=not WINDOWS and not returns_by_itself(url))

    return terminal([binary, 'auth', 'login'] if provider == 'claude' else [binary, 'login'], env, output, poll)

def connect(provider, binary, env):
    """Everything between pressing Connect and a signed-in account."""
    name = NAMES[provider]
    if not usable(provider, binary, env):
        emit(kind='step', step='installing')
        code = install(provider, binary, env)
        if code < 0:
            return 1  # Cancelled.
        if code or not usable(provider, binary, env):
            raise RuntimeError(f'Could not install {name}. Check your internet connection and free space, then press Connect again.')
    if not signed_in(provider, binary, env):
        emit(kind='step', step='opening')
        code = sign_in(provider, binary, environment(provider, signing_in=True))
        if code < 0:
            return 1
        emit(kind='step', step='finishing')
        if code or signed_in(provider, binary, env) is False:
            raise RuntimeError(f'{name} did not finish signing in. Press Connect to try again.')
    return 0

def update(provider, binary, env):
    """Replaces the program with its newest version, which is also how new models arrive. The account stays."""
    name = NAMES[provider]
    emit(kind='step', step='installing')
    code = install(provider, binary, env, fresh=True)
    if code < 0:
        return 1  # Cancelled.
    if code or not usable(provider, binary, env):
        raise RuntimeError(f'Could not update {name}. Check your internet connection and free space, then try again.')
    remove_old_versions(Path(binary))
    return 0

def remove_old_versions(binary):
    """Claude's installer keeps every version beside the one in use, hundreds of megabytes each."""
    current = binary.resolve()
    if not binary.is_symlink() or current.parent != (binary.parent.parent / 'share/claude/versions').resolve():
        return
    for version in current.parent.iterdir():
        if version != current and version.is_file():
            version.unlink(missing_ok=True)

def sign_out(provider, binary, env):
    capture([binary, 'auth', 'logout'] if provider == 'claude' else [binary, 'logout'], env, timeout=STEP_SECONDS)
    if signed_in(provider, binary, env) is not False:
        raise RuntimeError(f'Could not sign out of {NAMES[provider]}. Try again in a moment.')

def download_installer(url, installer, env):
    # Match the official curl-based installer. Python urllib is rejected with
    # HTTP 403 by claude.ai even when curl follows the same HTTPS URL successfully.
    result = subprocess.run([CURL, '--fail', '--show-error', '--silent', '--location',
        '--proto', '=https', '--proto-redir', '=https', '--max-time', '60', '--max-filesize', str(LIMIT),
        '--output', str(installer), url], env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=65, **HIDDEN)
    if result.returncode:
        installer.unlink(missing_ok=True)
        if result.returncode in (5, 6, 7, 28, 35, 52, 56):  # curl: no route, no name, no answer
            raise RuntimeError(f'Could not reach {url.split("/")[2]}. Check your internet connection and try again.')
        raise RuntimeError('Could not download the official CLI installer: ' + result.stderr.strip()[:600])
    script = installer.read_bytes()
    # A shell installer starts with its interpreter line; a PowerShell one must at least not be a web page.
    valid = not script.lstrip().startswith(b'<') and b'\x00' not in script if WINDOWS else script.startswith(b'#!/')
    if not script or len(script) > LIMIT or not valid:
        installer.unlink(missing_ok=True)
        raise ValueError('The installer content or size is invalid.')

def usable(provider, binary, env):
    """Only check local functionality. Account verification is a separate probe."""
    if not Path(binary).is_file():
        return False
    try:
        code, out, err = capture([str(binary), '--help'], env, timeout=STEP_SECONDS)
    except OSError:
        return False
    if interrupted(code) or (code and NETWORK_FAILURE.search(err)):
        raise RuntimeError(f'{NAMES[provider]} did not finish starting. Check the connection and try again.')
    text = out + err
    # An agy from before `agy login` can only sign in inside its own full-screen program.
    return all(flag in text for flag in REQUIRED[provider]) and (provider != 'agy' or bool(re.search(r'^\s+login\b', text, re.M)))

def installer_command(installer, *options):
    if WINDOWS:
        return ['powershell.exe', '-NoLogo', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', str(installer), *options]
    return [BASH, str(installer), *options]

def install_existing_agy(binary, installer, url, env, fresh=False):
    if not fresh and usable('agy', binary, env):
        emit(kind='output', text='Gemini is already installed. Checking your account.\n')
        return 0
    # Stage a repair beside the existing executable. Leave account data and the
    # original executable in place until the replacement passes the same check.
    download_installer(url, installer, env)
    with tempfile.TemporaryDirectory(dir=binary.parent) as stage:
        code = terminal(installer_command(installer, '--dir', stage), env)
        if code:
            return code
        candidate = Path(stage) / ('agy' + EXE)
        if candidate.is_symlink() or not candidate.is_file() or not usable('agy', candidate, env):
            raise RuntimeError('Could not verify the new Gemini installation. The original was kept.')
        candidate.replace(binary)
    return 0

def install(provider, binary, env, fresh=False):
    script = 'install.ps1' if WINDOWS else 'install.sh'
    url = ('https://claude.ai/' if provider == 'claude' else 'https://antigravity.google/cli/') + script
    installer = WORKSPACE / ('official-' + script)
    if provider == 'agy' and Path(binary).is_file():
        return install_existing_agy(Path(binary), installer, url, env, fresh)
    download_installer(url, installer, env)
    # The agy shell bootstrapper accepts --dir/--help only; its native
    # installer handles interactive shell setup through the same terminal.
    # Claude's "stable" is a week or more behind and lacks the newest models.
    options = ['latest'] if provider == 'claude' else []
    if WINDOWS and provider == 'agy':
        # The Windows installer's default is a per-user folder outside this integration's home.
        options = ['--dir', str(Path(binary).parent)]
    return terminal(installer_command(installer, *options), env)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('provider', choices=['claude', 'agy'])
    parser.add_argument('action', choices=['probe', 'connect', 'update', 'logout', 'run'])
    args = parser.parse_args()
    env = environment(args.provider)
    binary = str(Path(env['HOME']) / '.local/bin' / (('claude' if args.provider == 'claude' else 'agy') + EXE))
    if args.action == 'probe':
        emit(kind='probe', **probe(args.provider, binary, env))
    elif args.action == 'connect':
        sys.exit(connect(args.provider, binary, env))
    elif args.action == 'update':
        sys.exit(update(args.provider, binary, env))
    elif args.action == 'logout':
        sign_out(args.provider, binary, env)
    else:
        if not Path(binary).is_file():
            emit(kind='runtime-error', message=INSTALL_HINT)
            sys.exit(1)
        config = json.loads((WORKSPACE / 'run.json').read_text(encoding='utf-8'))
        configure(args.provider, config, env)
        if WINDOWS:
            # Windows cannot replace this process, and a child only receives the app's pipes when they are
            # handed over explicitly; without them the CLI has nothing to read a turn from or answer on.
            sys.exit(subprocess.call(arguments(args.provider, binary, config), env=env,
                                     stdin=sys.stdin, stdout=sys.stdout, stderr=sys.stderr, **HIDDEN))
        os.execve(binary, arguments(args.provider, binary, config), env)

def main_windows():
    # The app reads UTF-8; Windows would otherwise write in the system's legacy code page.
    for stream in (sys.stdin, sys.stdout, sys.stderr):
        stream.reconfigure(encoding='utf-8', errors='replace')
    code = 0
    try:
        main()
    except SystemExit as stop:
        code = stop.code if isinstance(stop.code, int) else 1 if stop.code else 0
    except Exception as error:
        emit(kind='runtime-error', message=str(error)[:1000])
        code = 1
    sys.stdout.flush()
    # A terminal's input reader may still be blocked on stdin, which a normal exit would wait on.
    os._exit(code)

if __name__ == '__main__':
    if WINDOWS:
        main_windows()
    try:
        main()
    except Exception as error:
        emit(kind='runtime-error', message=str(error)[:1000])
        sys.exit(1)
