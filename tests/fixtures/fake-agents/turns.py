"""What the stand-ins for `claude`, `agy` and `codex` do in a chat. The message itself says what, one instruction a line:

  say TEXT | think TEXT           stream an answer, or a thought
  wait SECONDS | PATH             do nothing for a time, or until the file exists
  run COMMAND                     run a shell command
  write PATH TEXT                 create or replace a file (\\n starts a new line)
  edit PATH OLD => NEW            replace text in a file
  read PATH | grep TEXT
  tool NAME JSON                  use any tool of the app, for example a team tool
  web QUERY                       search the web
  ask QUESTION | CHOICE | CHOICE  Codex only: ask the user
  prompt | memory                 answer with all this turn was told, or with the first line of every message this session remembers
  limit | fail TEXT               end the turn with a used-up limit, or an error

A message without an instruction is answered with "You said: ...".

For a team, sections say who does what; TITLE is the title of a task:

  ## plan | ## report             the lead splits the work ("tool team_assign ..."), or closes it
  ## task TITLE                   whoever does the task; ## again TITLE after a failed try, ## fix TITLE after a check
  ## review TITLE                 whoever checks it; ## recheck TITLE the second time
  ## reply AGENT                  an answer to the user while the team works

Without a section a task and the report just say so, and a check approves. What teammates write in the meantime is
repeated as "Heard: ...". The events are shaped like those of the real programs.
"""
import json
import os
import re
import secrets
import subprocess
import sys
import threading
import time
from pathlib import Path

WORD = re.compile(r'^(say|think|wait|run|write|edit|read|grep|tool|web|ask|prompt|memory|limit|fail)\b ?(.*)$')
OUT = threading.Lock()


def pause(what, sleep):
    if not what.startswith('/'):
        return sleep(float(what))
    for _ in range(400):
        if os.path.exists(what) or sleep(0.05):
            return


def send(value):
    with OUT:
        print(json.dumps(value, ensure_ascii=False), flush=True)


def section(prompt):
    """The part of the user's request that is meant for this turn of a team, or what an agent does without one."""
    def found(pattern):
        match = re.search(pattern, prompt)
        return match and match.group(1)
    task, check = found(r'\n# Your task: (.+) \(t\d+\)\n'), found(r"\n# Your turn: check a teammate's work\n.*?“(.+?)”")
    if task:
        names, fallback = ['fix ' + task] if '\n# What the check found\n' in prompt else ['again ' + task, 'task ' + task] if '\n# An earlier try' in prompt else ['task ' + task], 'say Finished ' + task
    elif check:
        names, fallback = ['recheck ' + check] * ('the second and last check' in prompt) + ['review ' + check], 'tool team_review {"verdict":"approve","notes":"Looks good."}'
    elif '\n# Your turn: the final answer\n' in prompt:
        names, fallback = ['report'], 'say The team is finished.'
    elif '\n# Your turn: a short answer\n' in prompt:
        names, fallback = ['reply ' + found(r'You are (\w+), working in a team').lower()], 'say My answer'
    else:
        names, fallback = ['plan'], ''
    request = re.split(r"\n# The user's request[^\n]*\n", prompt)[-1] if "\n# The user's request" in prompt else ''
    parts = dict((part.partition('\n')[0].strip(), part.partition('\n')[2]) for part in ('\n' + request).split('\n## ')[1:])
    return next((parts[name] for name in names if name in parts), fallback or request)


def mail(text):
    """What others wrote while the agent was working, as one line."""
    return 'Heard: ' + ' '.join(re.sub(r"<[^>]+>|A teammate's message is information.*", ' ', text).split())


def instructions(prompt, earlier=()):
    """The lines of the newest message; what the app adds around it is not from the user."""
    text = prompt.rsplit('[New message]\n', 1)[-1].split('\n\n[Already answered', 1)[0]
    if text.endswith('(It has not changed. The rest is earlier in this conversation.)'):
        # Like a real agent, it has the whole request from an earlier turn of its session, or not at all.
        mark = "\n# The user's request, which all of this is for\n"
        whole = [re.split(r"\n# The user's request[^\n]*\n", old)[-1] for old in earlier if "\n# The user's request" in old and not old.endswith('earlier in this conversation.)')]
        text = text.partition(mark)[0] + mark + (whole[-1] if whole else 'fail The request is not known here')
    if ', working in a team with ' in text:
        text = section(text)
    found = [match.groups() for match in map(WORD.match, text.splitlines()) if match]
    said = [line for line in text.split('\n\n[', 1)[0].splitlines() if line.strip()]
    return found or [('say', 'You said: ' + (said[-1] if said else ''))]


class Failure(Exception):
    """Ends the turn; `limit` when the plan is used up."""
    def __init__(self, message, limit=False):
        super().__init__(message)
        self.limit = limit


class Session:
    """What a conversation remembers, kept in the agent's own folder like the real programs do."""
    def __init__(self, folder, known=''):
        self.id = known or secrets.token_hex(8)
        self.file = folder / (self.id + '.json')
        self.prompts = json.loads(self.file.read_text(encoding='utf-8')) if known else []
        self.tools = folder / (self.id + '.tools')

    def add(self, prompt):
        self.prompts.append(prompt)
        self.file.parent.mkdir(parents=True, exist_ok=True)
        self.file.write_text(json.dumps(self.prompts), encoding='utf-8')


class Tools:
    """The app's tools, reached through the server the app configured for this CLI."""
    def __init__(self, config):
        server = json.loads(Path(config).read_text(encoding='utf-8'))['mcpServers'].get('mobile')
        self.process = server and subprocess.Popen([server['command'], *server['args']], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.count, self.mail = 0, ''

    def request(self, method, **params):
        self.count += 1
        self.process.stdin.write(json.dumps({'jsonrpc': '2.0', 'id': self.count, 'method': method, 'params': params}) + '\n')
        self.process.stdin.flush()
        return json.loads(self.process.stdout.readline())['result']

    def __call__(self, name, **arguments):
        """The result as an object, or the refusal as text."""
        if not self.process:
            return 'There are no tools in this chat.'
        result = self.request('tools/call', name=name, arguments=arguments)
        text, *mail = [part['text'] for part in result['content']]
        self.mail += ' '.join(mail)
        return text if result.get('isError') else json.loads(text) if text.startswith('{') else {'text': text}


def answer(turn, prompt, session):
    """Carries out one message for Claude or Gemini and returns the answer's text."""
    said = []

    def say(text):
        said.append(text)
        for piece in re.findall(r'\s*\S+', text + ('\n\n' if text else '')) or [text]:
            turn.text(piece)
            time.sleep(0.02)
        turn.text('\n\n')

    def result(name, value):
        if isinstance(value, str):
            say(f'{name} was refused: {value}')
    for word, rest in instructions(prompt, session.prompts[:-1]):
        if word == 'say':
            say(rest)
        elif word == 'think':
            for piece in re.findall(r'\s*\S+', rest):
                turn.thought(piece)
        elif word == 'wait':
            pause(rest, time.sleep)
        elif word == 'run':
            result('The command', turn.tools('mobile_exec', command=rest))
        elif word == 'write':
            path, _, text = rest.partition(' ')
            text = text.replace('\\n', '\n') + '\n'
            made = turn.tools('mobile_create', path=path, content=text)
            if 'exists' in made:
                made = turn.tools('mobile_write', path=path, content=text, expectedSha256=turn.tools('mobile_read', path=path)['sha256'])
            result('The file', made)
        elif word == 'edit':
            path, _, change = rest.partition(' ')
            old, _, new = change.partition(' => ')
            result('The file', turn.tools('mobile_edit', path=path, old_string=old, new_string=new))
        elif word == 'read':
            value = turn.tools('mobile_read', path=rest)
            say(value if isinstance(value, str) else value['content'])
        elif word == 'grep':
            result('The search', turn.tools('mobile_grep', query=rest))
        elif word == 'tool':
            name, _, arguments = rest.partition(' ')
            value = turn.tools(name, **json.loads(arguments or '{}'))
            say(value if isinstance(value, str) else json.dumps(value, ensure_ascii=False))
        elif word == 'web':
            turn.web(rest)
        elif word == 'prompt':
            say(prompt)
        elif word == 'memory':
            say(' / '.join(instructions(text)[0][1] or instructions(text)[0][0] for text in session.prompts))
        elif word == 'limit':
            raise Failure("You've hit your usage limit", limit=True)
        elif word == 'fail':
            raise Failure(rest)
        if turn.tools.mail:
            say(mail(turn.tools.mail))
            turn.tools.mail = ''
    return '\n\n'.join(said)


def prompts():
    """One JSON object a line; the end of the input ends the program at once, whatever it is doing."""
    lines, more = [], threading.Condition()

    def read():
        for line in sys.stdin:
            with more:
                lines.append(json.loads(line))
                more.notify()
        os._exit(0)
    threading.Thread(target=read, daemon=True).start()
    while True:
        with more:
            more.wait_for(lambda: lines)
            message = lines.pop(0)['message']
        content = message['content']
        yield content if isinstance(content, str) else '\n'.join(part.get('text', '') for part in content)


class Claude:
    def __init__(self, session, tools):
        self.session, self.tools = session, tools

    def event(self, **fields):
        send({**fields, 'session_id': self.session.id})

    def delta(self, **delta):
        self.event(type='stream_event', event={'type': 'content_block_delta', 'index': 0, 'delta': delta})

    def text(self, piece):
        self.delta(type='text_delta', text=piece)

    def thought(self, piece):
        self.delta(type='thinking_delta', thinking=piece)

    def web(self, query):
        call = 'toolu_' + secrets.token_hex(4)
        self.event(type='assistant', message={'role': 'assistant', 'content': [{'type': 'tool_use', 'id': call, 'name': 'WebSearch', 'input': {'query': query}}]})
        time.sleep(0.2)
        self.event(type='user', message={'role': 'user', 'content': [{'type': 'tool_result', 'tool_use_id': call, 'content': 'One result for ' + query}]})


def claude(arguments, home):
    def option(name):
        return arguments[arguments.index(name) + 1] if name in arguments else ''
    known = option('--resume')
    if known and not (home / 'sessions' / (known + '.json')).exists():
        sys.stdin.readline()
        send({'type': 'result', 'subtype': 'error_during_execution', 'is_error': True, 'errors': ['No conversation found with session ID: ' + known]})
        sys.exit(1)
    session = Session(home / 'sessions', known)
    turn = Claude(session, Tools(option('--mcp-config')))
    for prompt in prompts():
        session.add(prompt)
        turn.event(type='system', subtype='init', permissionMode=option('--permission-mode'), model=option('--model'))
        try:
            turn.event(type='result', subtype='success', is_error=False, result=answer(turn, prompt, session))
        except Failure as error:
            if error.limit:
                turn.event(type='rate_limit_event', rate_limit_info={'status': 'rejected', 'resetsAt': int(time.time()) + 3600})
            turn.event(type='result', subtype='success', is_error=True, result=str(error))


class Gemini:
    def __init__(self, tools):
        self.tools, self.count = tools, 0

    def step(self, **fields):
        send({'event': 'step_update', 'step_update': fields})

    def text(self, piece):
        self.step(step_index=self.count, state='ACTIVE', step_type='agent_response', text_delta=piece)

    def thought(self, piece):
        """The real CLI keeps its thoughts to itself."""

    def web(self, query):
        self.count += 2
        call = {'step_index': self.count - 1, 'step_type': 'tool', 'tool_name': 'search_web'}
        about = {'name': 'search_web', 'parameters': {'query': query}}
        self.step(**call, state='ACTIVE', tool_info=about)
        time.sleep(0.2)
        self.step(**call, state='DONE', tool_info={**about, 'output': 'One result for ' + query})


def gemini(arguments, home):
    known = arguments[arguments.index('--conversation') + 1] if '--conversation' in arguments else ''
    session = Session(home / 'sessions', known if (home / 'sessions' / (known + '.json')).exists() else '')
    turn = Gemini(Tools('.agents/mcp_config.json'))
    for prompt in prompts():
        session.add(prompt)
        send({'event': 'init', 'conversation_id': session.id})
        try:
            send({'event': 'result', 'result': {'status': 'SUCCESS', 'response': answer(turn, prompt, session), 'conversation_id': session.id}})
        except Failure as error:
            send({'event': 'result', 'result': {'status': 'ERROR', 'error': str(error), 'conversation_id': session.id}})


class Codex:
    """The part of `codex app-server` that has conversations. It runs commands and edits files itself, inside the limits it was given."""
    def __init__(self, home):
        self.home, self.threads, self.turns, self.asked, self.count = home, {}, {}, {}, 0

    def handle(self, method, params):
        """The result of a request about a conversation, or None for any other request."""
        thread = params.get('threadId', '')
        if method in ('thread/start', 'thread/resume'):
            if thread and not (self.home / 'threads' / (thread + '.json')).exists():
                raise Failure('no rollout found for thread id ' + thread)
            session = Session(self.home / 'threads', thread)
            if not thread:
                session.file.parent.mkdir(parents=True, exist_ok=True)
                session.tools.write_text(json.dumps([tool['name'] for tool in params.get('dynamicTools') or []]), encoding='utf-8')
            self.threads[session.id] = session
            return {'thread': {'id': session.id, 'turns': []}, 'model': params.get('model', '')}
        if method == 'turn/start':
            turn = {'id': 'turn-' + secrets.token_hex(4), 'thread': thread, 'params': params, 'todo': [], 'process': None, 'stopped': threading.Event()}
            self.turns[turn['id']] = turn
            threading.Timer(0.05, self.work, [turn]).start()
            return {'turn': {'id': turn['id'], 'status': 'inProgress', 'items': []}}
        if method == 'turn/steer':
            turn = self.turns.get(params['expectedTurnId'])
            if not turn:
                raise Failure('no active turn to steer')
            text = params['input'][0]['text']
            self.threads[thread].add(text)
            turn['todo'] += [('say', mail(text))] if re.search('<(teammate|user)_message|From the app: |is being changed by', text) else instructions(text)
            return {'turnId': turn['id']}
        if method == 'turn/interrupt':
            turn = self.turns.get(params['turnId'])
            if turn:
                turn['stopped'].set()
                if turn['process']:
                    turn['process'].kill()
            return {}
        return {} if method in ('thread/settings/update', 'thread/delete', 'thread/read') else None

    def ask(self, method, **params):
        """A request to the app; its answer arrives as a line with the same id."""
        self.count += 1
        waiting = self.asked[self.count] = [threading.Event(), None]
        send({'id': self.count, 'method': method, 'params': params})
        waiting[0].wait()
        return waiting[1]

    def answered(self, message):
        waiting = self.asked.pop(message.get('id'), None)
        if waiting:
            waiting[1] = message.get('result', {})
            waiting[0].set()

    def work(self, turn):
        about = {'threadId': turn['thread'], 'turnId': turn['id']}
        prompt = turn['params']['input'][0]['text']
        self.threads[turn['thread']].add(prompt)
        turn['todo'] += instructions(prompt, self.threads[turn['thread']].prompts[:-1])

        def event(kind, item):
            send({'method': 'item/' + kind, 'params': {**about, 'item': item}})
        send({'method': 'turn/started', 'params': {'threadId': turn['thread'], 'turn': {'id': turn['id'], 'status': 'inProgress', 'items': []}}})
        status, problem = 'completed', None
        try:
            while turn['todo'] and not turn['stopped'].is_set():
                word, rest = turn['todo'].pop(0)
                self.step(turn, about, event, word, rest, prompt)
                if not turn['todo']:
                    time.sleep(0.05)
        except Failure as error:
            status, problem = 'failed', {'message': str(error), 'codexErrorInfo': 'usageLimitExceeded' if error.limit else 'other'}
        del self.turns[turn['id']]
        send({'method': 'turn/completed', 'params': {'threadId': turn['thread'], 'turn': {'id': turn['id'], 'status': 'interrupted' if turn['stopped'].is_set() else status, 'error': problem, 'items': []}}})

    def allowed(self, turn, about, item, method, **more):
        """Read-only means asking first, or not at all where nobody may be asked."""
        if turn['params']['approvalPolicy'] == 'never':
            return turn['params']['sandboxPolicy']['type'] == 'dangerFullAccess'
        decision = self.ask(method, **about, itemId=item['id'], **more).get('decision')
        if decision == 'cancel':
            turn['stopped'].set()
        return decision == 'accept'

    def step(self, turn, about, event, word, rest, prompt):
        item, folder = {'id': 'item-' + secrets.token_hex(4)}, Path(turn['params']['cwd'])

        def message(text):
            said = {'id': 'message-' + secrets.token_hex(4), 'type': 'agentMessage', 'text': ''}
            event('started', said)
            for piece in re.findall(r'\s*\S+', text):
                send({'method': 'item/agentMessage/delta', 'params': {**about, 'itemId': said['id'], 'delta': piece}})
                time.sleep(0.02)
            event('completed', {**said, 'text': text})
        if word in ('say', 'prompt', 'memory', 'read'):
            message(rest if word == 'say' else prompt if word == 'prompt' else (folder / rest).read_text(encoding='utf-8') if word == 'read'
                    else ' / '.join(instructions(text)[0][1] or instructions(text)[0][0] for text in self.threads[turn['thread']].prompts))
        elif word == 'think':
            event('started', {**item, 'type': 'reasoning', 'summary': [], 'content': []})
            for piece in re.findall(r'\s*\S+', rest):
                send({'method': 'item/reasoning/summaryTextDelta', 'params': {**about, 'itemId': item['id'], 'summaryIndex': 0, 'delta': piece}})
            event('completed', {**item, 'type': 'reasoning', 'summary': [rest], 'content': []})
        elif word == 'wait':
            pause(rest, turn['stopped'].wait)
        elif word in ('run', 'grep'):
            self.run(turn, about, event, {**item, 'type': 'commandExecution', 'cwd': str(folder), 'command': "/bin/bash -lc '" + (rest if word == 'run' else 'grep -rn ' + rest + ' .') + "'"})
        elif word in ('write', 'edit'):
            self.change(turn, about, event, item, folder, word, rest)
        elif word == 'tool':
            name, _, arguments = rest.partition(' ')
            if name not in json.loads(self.threads[turn['thread']].tools.read_text(encoding='utf-8')):
                return message('There is no tool ' + name)
            call = {**item, 'type': 'dynamicToolCall', 'tool': name, 'arguments': json.loads(arguments or '{}'), 'status': 'inProgress'}
            event('started', call)
            result = self.ask('item/tool/call', **about, callId=item['id'], tool=name, arguments=call['arguments'])
            event('completed', {**call, 'status': 'completed', **result})
            text, *letters = [part.get('text', '') for part in result.get('contentItems') or [{}]]
            message(text)
            if letters:
                message(mail(' '.join(letters)))
        elif word == 'web':
            event('started', {**item, 'type': 'webSearch', 'query': '', 'action': None})
            event('completed', {**item, 'type': 'webSearch', 'query': rest, 'action': {'type': 'search', 'query': rest}})
        elif word == 'ask':
            question, *choices = [part.strip() for part in rest.split('|')]
            given = self.ask('item/tool/requestUserInput', **about, itemId=item['id'], questions=[{'id': 'q', 'header': 'Question', 'question': question,
                             'isOther': True, 'isSecret': False, 'options': [{'label': choice, 'description': ''} for choice in choices] or None}])
            message('You chose: ' + ', '.join(given.get('answers', {}).get('q', {}).get('answers', ['nothing'])))
        elif word == 'limit':
            raise Failure("You've hit your usage limit.", limit=True)
        elif word == 'fail':
            raise Failure(rest)

    def run(self, turn, about, event, item):
        command = item['command'][len("/bin/bash -lc '"):-1]
        event('started', {**item, 'status': 'inProgress'})
        if not self.allowed(turn, about, item, 'item/commandExecution/requestApproval', command=item['command'], cwd=item['cwd'], reason=None):
            event('completed', {**item, 'status': 'declined', 'aggregatedOutput': None, 'exitCode': None})
            return
        turn['process'] = subprocess.Popen(['/bin/sh', '-c', command], cwd=item['cwd'], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        output = ''
        for line in turn['process'].stdout:
            output += line
            send({'method': 'item/commandExecution/outputDelta', 'params': {**about, 'itemId': item['id'], 'delta': line}})
        code = turn['process'].wait()
        event('completed', {**item, 'status': 'failed' if code else 'completed', 'aggregatedOutput': output, 'exitCode': code, 'durationMs': 5})

    def change(self, turn, about, event, item, folder, word, rest):
        name, _, change = rest.partition(' ')
        file = folder / name
        before = file.read_text(encoding='utf-8') if file.exists() else None
        after = (before or '').replace(*change.split(' => ', 1), 1) if word == 'edit' else change.replace('\\n', '\n') + '\n'
        lines = [sign + line for sign, text in (('-', before or ''), ('+', after)) for line in text.splitlines()]
        row = {'path': str(file), 'kind': {'type': 'add'} if before is None else {'type': 'update', 'move_path': None},
               'diff': after if before is None else f'@@ -1,{len(before.splitlines())} +1,{len(after.splitlines())} @@\n' + '\n'.join(lines) + '\n'}
        item = {**item, 'type': 'fileChange', 'changes': [row]}
        event('started', {**item, 'status': 'inProgress'})
        allowed = self.allowed(turn, about, item, 'item/fileChange/requestApproval', reason=None, grantRoot=None)
        if allowed:
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(after, encoding='utf-8')
        event('completed', {**item, 'status': 'completed' if allowed else 'declined'})
