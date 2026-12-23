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
import shutil
import subprocess
import sys
import time
import tempfile

LIMIT = 2 * 1024 * 1024
SAFE = re.compile(r'^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$')
# Together under providers.cjs' probe limit, whatever each step costs on a slow phone.
PROBE_SECONDS = 100
STEP_SECONDS = 30
SLOW_REASON = 'Could not check the account status. You may still be signed in; tap Check status again in a moment.'
SIGNED_OUT = re.compile(r'authentication required|unauthenticated|not (?:logged|signed)[- ]?in|\bplease (?:sign|log)[- ]?in\b|\b(?:sign|log)[- ]?in (?:first|required)\b', re.I)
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
INSTALL_HINT = 'Choose Install CLI to install it for this app.' if NATIVE else 'Tap Install CLI to install it in the app\'s Linux environment.'

def emit(**value):
    print(json.dumps(value, ensure_ascii=False), flush=True)

def write_json(file, value):
    file.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temp = file.with_suffix('.tmp')
    temp.write_text(json.dumps(value), encoding='utf-8')
    temp.chmod(0o600)
    temp.replace(file)

def environment(provider):
    home = HOMES / provider
    home.mkdir(parents=True, exist_ok=True, mode=0o700)
    system = os.environ.get('PATH') or os.defpath if NATIVE else '/usr/local/bin:/usr/bin:/bin'
    env = {**os.environ, 'HOME': str(home), 'PATH': str(home / '.local/bin') + os.pathsep + system,
           'TERM': 'xterm-256color', 'LANG': 'C.UTF-8', 'NO_COLOR': '1'}
    # Ask the CLI for its documented manual browser flow; no authentication
    # credentials are fabricated or copied from a desktop account.
    opener = WORKSPACE / ('open-browser.cmd' if WINDOWS else 'open-browser')
    env['BROWSER'] = str(opener)
    env['SSH_CONNECTION'] = '127.0.0.1 1 127.0.0.1 1'
    if WINDOWS:
        opener.write_text('@echo off\r\necho.\r\necho %~1\r\n', encoding='utf-8')
        # Windows programs find the user's folder through USERPROFILE, not HOME.
        env['USERPROFILE'] = str(home)
        # Each CLI keeps its program data inside this private home too, apart from the user's own installation.
        for name, folder in (('LOCALAPPDATA', 'Local'), ('APPDATA', 'Roaming')):
            env[name] = str(home / 'AppData' / folder)
            (home / 'AppData' / folder).mkdir(parents=True, exist_ok=True)
        env['PATH'] = str(home / '.local' / 'bin') + os.pathsep + system
        if os.environ.get('MC_GIT_BASH'):
            env['CLAUDE_CODE_GIT_BASH_PATH'] = os.environ['MC_GIT_BASH']
    else:
        opener.write_text('#!/bin/sh\nprintf "\\n%s\\n" "$1"\n', encoding='utf-8')
        opener.chmod(0o700)
    return env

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
    required = ['--input-format', '--output-format', '--resume' if provider == 'claude' else '--conversation']
    if any(flag not in help_text for flag in required):
        return {'state': 'unsupported', 'auth': 'unknown', 'version': version.strip(), 'reason': 'Update to a CLI version that supports session streaming.', 'models': [], 'steps': steps}
    models, usage = [], []
    if provider == 'claude':
        code, auth, _ = run('auth', 'status')
        authenticated = claude_authenticated(code, auth)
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
        authenticated, usage = agy_status(*run('-p', '/usage'))
    state, auth, reason = {True: ('ready', 'signed_in', ''),
                           False: ('login_required', 'signed_out', 'Tap Sign in to finish connecting the CLI account.'),
                           None: ('unverified', 'unknown', SLOW_REASON)}[authenticated]
    return {'state': state, 'auth': auth,
            'version': version.strip()[:150], 'models': models, 'transport': 'app-linux',
            'usage': usage if authenticated else [],
            'reason': reason, 'steps': steps,
            'nativeAutoReview': supports_auto_review(provider, help_text),
            'nativeApproval': False, 'approval': 'mobile-mcp', 'resume': True, 'streaming': True}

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

def sign_out_agy(binary, env):
    """End agy's current session, so that opening it offers a sign-in instead of the same account.

    False only when the CLI has the command and is still signed in afterwards. An older CLI has no
    such command; it opens on the current account, where typing /logout does the same."""
    _, out, err = capture([binary, '--help'], env, timeout=STEP_SECONDS)
    if not re.search(r'^\s+logout\b', out + '\n' + err, re.M):
        return True
    capture([binary, 'logout'], env, timeout=STEP_SECONDS)
    # Exits 0 only while an account is signed in.
    return capture([binary, 'login', '--status'], env, timeout=STEP_SECONDS)[0] != 0

def terminal(argv, env, onboarding=False):
    from terminal_io import run_terminal
    # AGY draws first-run menus by moving the cursor. Send snapshots there;
    # leave installer and Claude line-oriented output unchanged.
    return run_terminal(argv, env, lambda text: emit(kind='output', text=text),
                        columns=100 if onboarding else 500,
                        input_result=lambda result: emit(kind='inputResult', **result),
                        screen_output=(lambda text: emit(kind='screen', text=text)) if onboarding else None,
                        login_link=(lambda url: emit(kind='loginLink', url=url)) if onboarding else None)

def download_installer(url, installer, env):
    # Match the official curl-based installer. Python urllib is rejected with
    # HTTP 403 by claude.ai even when curl follows the same HTTPS URL successfully.
    result = subprocess.run([CURL, '--fail', '--show-error', '--silent', '--location',
        '--proto', '=https', '--proto-redir', '=https', '--max-time', '60', '--max-filesize', str(LIMIT),
        '--output', str(installer), url], env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=65, **HIDDEN)
    if result.returncode:
        installer.unlink(missing_ok=True)
        raise RuntimeError('Could not download the official CLI installer: ' + result.stderr.strip()[:600])
    script = installer.read_bytes()
    # A shell installer starts with its interpreter line; a PowerShell one must at least not be a web page.
    valid = not script.lstrip().startswith(b'<') and b'\x00' not in script if WINDOWS else script.startswith(b'#!/')
    if not script or len(script) > LIMIT or not valid:
        installer.unlink(missing_ok=True)
        raise ValueError('The installer content or size is invalid.')

def usable_agy(binary, env):
    """Only check local functionality. Account verification is a separate probe."""
    try:
        code, out, err = capture([str(binary), '--help'], env, timeout=STEP_SECONDS)
    except OSError:
        return False
    if interrupted(code) or (code and NETWORK_FAILURE.search(err)):
        raise RuntimeError('Gemini did not finish starting. Check the connection and try again.')
    return all(flag in out + err for flag in ('--input-format', '--output-format', '--conversation'))

def installer_command(installer, *options):
    if WINDOWS:
        return ['powershell.exe', '-NoLogo', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', str(installer), *options]
    return [BASH, str(installer), *options]

def install_existing_agy(binary, installer, url, env):
    if usable_agy(binary, env):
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
        if candidate.is_symlink() or not candidate.is_file() or not usable_agy(candidate, env):
            raise RuntimeError('Could not verify the new Gemini installation. The original was kept.')
        candidate.replace(binary)
    return 0

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('provider', choices=['claude', 'agy'])
    parser.add_argument('action', choices=['probe', 'install', 'login', 'run'])
    args = parser.parse_args()
    env = environment(args.provider)
    binary = str(Path(env['HOME']) / '.local/bin' / (('claude' if args.provider == 'claude' else 'agy') + EXE))
    if args.action == 'probe':
        emit(kind='probe', **probe(args.provider, binary, env))
    elif args.action == 'install':
        script = 'install.ps1' if WINDOWS else 'install.sh'
        url = ('https://claude.ai/' if args.provider == 'claude' else 'https://antigravity.google/cli/') + script
        installer = WORKSPACE / ('official-' + script)
        if args.provider == 'agy' and Path(binary).is_file():
            sys.exit(install_existing_agy(Path(binary), installer, url, env))
        download_installer(url, installer, env)
        # The agy shell bootstrapper accepts --dir/--help only; its native
        # installer handles interactive shell setup through the same terminal.
        options = ['stable'] if args.provider == 'claude' else []
        if WINDOWS and args.provider == 'agy':
            # The Windows installer's default is a per-user folder outside this integration's home.
            options = ['--dir', str(Path(binary).parent)]
        sys.exit(terminal(installer_command(installer, *options), env))
    elif args.action == 'login':
        if not Path(binary).is_file():
            emit(kind='runtime-error', message=INSTALL_HINT)
            sys.exit(1)
        if args.provider == 'agy':
            # A signed-in agy opens straight on its current account: signing in again must leave it first.
            config = json.loads((WORKSPACE / 'run.json').read_text(encoding='utf-8'))
            if config.get('switchAccount') and not sign_out_agy(binary, env):
                emit(kind='runtime-error', message='Could not sign out of the current Google account. Try again in a moment.')
                sys.exit(1)
        # Its own sign-in runs inside the agent: after signing in it stays open, so the
        # user ends it with the app's finish button. Never run a second agy alongside it.
        sys.exit(terminal([binary, 'auth', 'login'] if args.provider == 'claude' else [binary], env, onboarding=args.provider == 'agy'))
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
