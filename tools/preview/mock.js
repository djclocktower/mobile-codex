/* A stand-in for the engine that follows docs/architecture.md. No accounts, no network.
   Used by the preview server and the browser tests. ?scene=fresh|home|solo|team|team-done|approval|question|errors|long|damaged
   &platform=android|pc  &theme=light|dark  &speed=4  &late=1 (sign-ins are found a moment after the start)
   window.__mock = {calls, state, publish, send, actions}: change the state, publish it, replace an action. */
(() => {
  'use strict';
  const query = new URLSearchParams(location.search), scene = query.get('scene') || 'home', speed = Number(query.get('speed') || 1);
  const now = Date.now(), min = 60e3, calls = [];
  window.__mock = {calls, scene};
  const theme = query.get('theme'); if (theme) localStorage.setItem('ensemble.theme', JSON.stringify(theme));
  const wait = ms => new Promise(done => setTimeout(done, ms / speed));
  const uid = p => p + Math.random().toString(36).slice(2, 9);
  const agent = (id, name, more) => ({id, name, state: 'disconnected', step: '', progress: null, detail: '', url: '', needsCode: false, log: '', error: '', account: '', plan: '', accounts: [], models: [], model: '', effort: '', fast: false, usage: [], ...more});
  const ready = {
    claude: {state: 'connected', account: 'sam@example.com', plan: 'Max', model: 'opus', effort: 'high', models: [{id: 'opus', label: 'Opus', efforts: ['low', 'medium', 'high', 'max'], default: true}, {id: 'sonnet', label: 'Sonnet', efforts: ['low', 'medium', 'high']}, {id: 'haiku', label: 'Haiku', efforts: []}], usage: [{label: 'Session', remaining: 72, resetsAt: now + 130 * min}, {label: 'Week', remaining: 41, resetsAt: now + 3 * 1440 * min}]},
    codex: {state: 'connected', account: 'sam@example.com', plan: 'Pro', accounts: [{key: 'a', email: 'sam@example.com', plan: 'Pro', active: true}, {key: 'b', email: 'work@example.com', plan: 'Team', active: false}], model: 'gpt-codex', effort: 'medium', models: [{id: 'gpt-codex', label: 'GPT Codex', efforts: ['low', 'medium', 'high', 'xhigh'], default: true, fast: true, defaultEffort: 'low', hint: 'Our most capable and intuitive model.'}, {id: 'gpt-codex-mini', label: 'GPT Codex mini', efforts: ['low', 'medium'], defaultEffort: 'low', hint: 'Fast and affordable model for easier tasks.'}], usage: [{label: '5 hours', remaining: 88, resetsAt: now + 200 * min}, {label: 'Week', remaining: 9, resetsAt: now + 1440 * min}]},
    gemini: {state: 'connected', account: 'sam@example.com', plan: 'AI Pro', model: 'gemini-pro-high', models: [{id: 'gemini-pro-high', label: 'Gemini Pro (high)', efforts: [], default: true}, {id: 'gemini-flash', label: 'Gemini Flash', efforts: []}], usage: [{label: 'Gemini models', remaining: 64, resetsAt: now + 300 * min}]},
  };
  const project = {key: 'weather', name: 'weather-app', path: '/storage/emulated/0/Projects/weather-app', available: true, git: true, branch: 'main', repo: ''};
  const diff = `--- a/src/forecast.js\n+++ b/src/forecast.js\n@@ -12,9 +12,14 @@ export async function forecast(city) {\n   const url = endpoint(city);\n-  const res = await fetch(url);\n-  return res.json();\n+  const res = await fetch(url, {signal: AbortSignal.timeout(8000)});\n+  if (!res.ok) {\n+    throw new ForecastError(res.status, city);\n+  }\n+  const data = await res.json();\n+  cache.set(city, data);\n+  return data;\n }\n \n export function clear() {\n`;
  const step = (kind, title, more) => ({id: uid('s'), type: 'step', kind, title, state: 'done', at: now, ms: 400, ...more});
  const text = t => ({id: uid('p'), type: 'text', text: t});
  const user = (t, more) => ({id: uid('u'), role: 'user', text: t, createdAt: now - 9 * min, status: 'complete', to: [], attachments: [], ...more});
  const reply = (who, parts, more) => ({id: uid('m'), role: 'assistant', agent: who, createdAt: now - 8 * min, endedAt: now - 6 * min, status: 'complete', error: '', parts, text: parts.filter(p => p.type === 'text').map(p => p.text).join('\n\n'), checkpoint: null, ...more});
  const checkpoint = {id: 'cp1', additions: 34, deletions: 6, undone: false, canUndo: true, files: [{path: 'src/forecast.js', status: 'modified', additions: 7, deletions: 2}, {path: 'src/errors.js', status: 'added', additions: 14, deletions: 0}, {path: 'test/forecast.test.js', status: 'modified', additions: 13, deletions: 4}]};
  const solo = () => [
    user('The forecast page hangs when the weather API is slow. Can you add a timeout and show a proper error?'),
    reply('claude', [
      text('I\'ll look at how requests are made first.'),
      step('search', 'fetch(', {output: 'src/forecast.js:14\nsrc/geocode.js:8', ms: 90}), step('read', 'src/forecast.js', {path: 'src/forecast.js', ms: 40}), step('read', 'src/ui/ForecastPage.js', {path: 'src/ui/ForecastPage.js', ms: 35}),
      {id: 't', type: 'thinking', text: 'The request has no timeout and errors are swallowed by the page.'},
      text('`forecast()` has no timeout, and the page treats every failure as "no data". I\'ll add both.'),
      step('edit', 'src/forecast.js', {path: 'src/forecast.js', additions: 7, deletions: 2, diff}), step('create', 'src/errors.js', {path: 'src/errors.js', additions: 14, deletions: 0, diff: '--- /dev/null\n+++ b/src/errors.js\n@@ -0,0 +1,3 @@\n+export class ForecastError extends Error {\n+  constructor(status, city) { super(`No forecast for ${city} (${status})`); }\n+}\n'}),
      step('command', 'npm test', {output: '\n> weather-app@1.2.0 test\n> node --test\n\nok 1 - returns a forecast\nok 2 - times out after 8 seconds\nok 3 - reports a server error\n\n# pass 3\n# fail 0\n', exitCode: 0, ms: 4200}),
      text('The forecast now gives up after **8 seconds** and says why.\n\n- `src/forecast.js` cancels slow requests and throws a `ForecastError` with the status\n- `src/errors.js` holds the new error type\n- the page shows *"Weather is taking too long. Try again."* with a retry button\n\n```js\nconst res = await fetch(url, {signal: AbortSignal.timeout(8000)});\nif (!res.ok) throw new ForecastError(res.status, city);\n```\n\n| Case | Before | After |\n| --- | --- | --- |\n| Slow API | spinner forever | message after 8 s |\n| 500 | "No data" | "Weather service is down" |\n\nAll 3 tests pass. The geocoder in `src/geocode.js:8` has the same problem; want me to fix it too?'),
    ], {checkpoint}),
  ];
  const tasks = done => [
    {id: 't1', title: 'Alert rules and storage', brief: 'Add src/alerts/rules.js: evaluate thresholds, keep rules in local storage. Export evaluate(forecast, rules).', owner: 'codex', reviewer: 'claude', after: [], status: 'done', summary: 'Rules evaluate rain, wind and temperature. 6 tests.', reviewNote: 'Good. Clean API, edge cases covered.', rounds: 1, files: ['src/alerts/rules.js', 'test/rules.test.js'], startedAt: now - 7 * min, endedAt: now - 4 * min, messageIds: []},
    {id: 't2', title: 'Alert settings screen', brief: 'Build the settings screen with a switch and a threshold for each alert.', owner: 'gemini', reviewer: 'codex', after: [], status: done ? 'done' : 'review', summary: 'Screen with three alert rows, keyboard accessible.', reviewNote: done ? 'Works. Asked for a label on the slider; fixed.' : '', rounds: 1, files: ['src/ui/AlertSettings.js', 'src/ui/alerts.css'], startedAt: now - 7 * min, endedAt: done ? now - 3 * min : 0, messageIds: []},
    {id: 't3', title: 'Send the notification', brief: 'Check the rules when a forecast arrives and notify once per event.', owner: 'claude', reviewer: 'gemini', after: ['t1'], status: done ? 'done' : 'working', summary: done ? 'Notifies once per event, quiet hours respected.' : '', reviewNote: '', rounds: 0, files: ['src/alerts/notify.js'], startedAt: now - 4 * min, endedAt: done ? now - min : 0, messageIds: []},
    {id: 't4', title: 'Try it end to end', brief: 'Run the whole flow with a stormy forecast and fix what breaks.', owner: 'codex', reviewer: '', after: ['t2', 't3'], status: done ? 'done' : 'waiting', summary: done ? 'Storm forecast triggers one alert. All 21 tests pass.' : '', reviewNote: '', rounds: 0, files: [], startedAt: done ? now - min : 0, endedAt: done ? now - 20e3 : 0, messageIds: []},
  ];
  const notes = [
    {id: 'n1', from: 'claude', to: 'codex', text: 'Please return the matched rule from evaluate(), not just true. I need its name in the notification.', taskId: 't1', at: now - 6 * min},
    {id: 'n2', from: 'codex', to: 'claude', text: 'Done: evaluate() returns [{rule, value}], empty when nothing matches.', taskId: 't1', at: now - 5.5 * min},
    {id: 'n3', from: 'gemini', to: 'all', text: 'Thresholds are stored in metric. The screen converts for display.', taskId: 't2', at: now - 5 * min},
  ];
  const team = done => {
    const ask = user('Add weather alerts: let people pick what they want to be warned about and send a notification when it is coming.');
    const list = tasks(done), run = {id: 'run1', messageId: ask.id, status: done ? 'done' : 'working', lead: 'claude', members: ['claude', 'codex', 'gemini'], startedAt: now - 8 * min, endedAt: done ? now - 10e3 : 0, note: '', tasks: list, notes, agreements: [{name: 'alert rule', value: '{kind: \'rain\' | \'wind\' | \'temperature\', limit: number, on: boolean}', by: 'claude', version: 1, at: now - 7 * min}, {name: 'evaluate()', value: 'evaluate(forecast, rules) → [{rule, at, value}], sorted by time', by: 'codex', version: 2, at: now - 5 * min}], claims: done ? [] : [{path: 'src/alerts/notify.js', owner: 'claude', taskId: 't3'}], checkpoint: done ? {...checkpoint, id: 'cp-run', additions: 312, deletions: 18, files: [{path: 'src/alerts/rules.js', status: 'added', additions: 96, deletions: 0}, {path: 'src/alerts/notify.js', status: 'added', additions: 58, deletions: 0}, {path: 'src/ui/AlertSettings.js', status: 'added', additions: 120, deletions: 0}, {path: 'src/app.js', status: 'modified', additions: 38, deletions: 18}]} : null};
    const plan = reply('claude', [step('read', 'src/app.js', {path: 'src/app.js'}), text('Three parts can be built side by side; Codex then tries it all together.')], {runId: 'run1', phase: 'plan'});
    const a = reply('codex', [step('create', 'src/alerts/rules.js', {path: 'src/alerts/rules.js', additions: 96, deletions: 0}), step('command', 'node --test test/rules.test.js', {output: '# pass 6\n# fail 0', exitCode: 0}), text('Rules are ready. `evaluate(forecast, rules)` returns every match with its value.')], {runId: 'run1', taskId: 't1', phase: 'task'});
    const b = reply('gemini', [step('create', 'src/ui/AlertSettings.js', {path: 'src/ui/AlertSettings.js', additions: 120, deletions: 0}), text('The settings screen is in place, with a switch and a threshold per alert.')], {runId: 'run1', taskId: 't2', phase: 'task'});
    const r = reply('claude', [text('Approved. The API is clean and the empty case is covered.')], {runId: 'run1', taskId: 't1', phase: 'review'});
    const c = reply('claude', [step('read', 'src/alerts/rules.js', {path: 'src/alerts/rules.js'}), step(done ? 'create' : 'create', 'src/alerts/notify.js', {path: 'src/alerts/notify.js', additions: 58, deletions: 0}), done ? text('Each event notifies once.') : step('command', 'node --test test/notify.test.js', {state: 'running', output: 'ok 1 - notifies on heavy rain\n', at: Date.now() - 6000, ms: 0})], {runId: 'run1', taskId: 't3', phase: 'task', status: done ? 'complete' : 'streaming', endedAt: done ? now : 0});
    list[0].messageIds = [a.id, r.id]; list[1].messageIds = [b.id]; list[2].messageIds = [c.id];
    const messages = [ask, plan, a, b, r, c];
    if (done) messages.push(reply('claude', [text('Weather alerts are in.\n\n- **Pick your alerts** in Settings → Alerts: rain, wind and temperature, each with its own threshold\n- **One notification per event**, none during quiet hours\n- 21 tests pass, including a full stormy-forecast run\n\nCodex wrote the rules, Gemini the screen, and I connected them to notifications. Nothing was left out.')], {runId: 'run1', phase: 'report', endedAt: now - 10e3}));
    return {messages, runs: [run]};
  };
  const thread = (messages, more) => ({id: 'th1', title: 'Forecast timeout', projectKey: 'weather', members: ['claude'], lead: 'claude', access: 'ask', working: false, messages, history: {hasMore: false, beforeId: ''}, runs: [], queued: [], ...more});
  const threads = [
    {id: 'th1', title: scene.startsWith('team') ? 'Weather alerts' : 'Forecast timeout', projectKey: 'weather', updatedAt: now - 2 * min, members: scene.startsWith('team') ? ['claude', 'codex', 'gemini'] : ['claude'], status: ['team', 'approval', 'question'].includes(scene) ? (scene === 'team' ? 'working' : 'approval') : 'idle'},
    {id: 'th2', title: 'Dark mode for the radar map', projectKey: 'weather', updatedAt: now - 55 * min, members: ['codex', 'gemini'], status: 'unread'},
    {id: 'th3', title: 'Why is the build slow?', projectKey: 'weather', updatedAt: now - 26 * 60 * min, members: ['gemini'], status: 'idle'},
    {id: 'th4', title: 'Landing page copy', projectKey: 'site', updatedAt: now - 3 * 1440 * min, members: ['claude'], status: 'idle'},
    {id: 'th5', title: 'Explain CRDTs simply', projectKey: '', updatedAt: now - 9 * 1440 * min, members: ['claude'], status: 'idle'},
  ];
  const none = scene === 'fresh', terminal = {id: '', revision: 0, running: false, stopping: false, output: '', exitCode: null};
  const state = {
    version: '1.0.0', platform: query.get('platform') || 'android',
    agents: {claude: agent('claude', 'Claude', none ? {} : ready.claude), codex: agent('codex', 'Codex', none ? {} : ready.codex), gemini: agent('gemini', 'Gemini', none ? {} : ready.gemini)},
    projects: none ? [] : [project, {key: 'site', name: 'portfolio', path: '/storage/emulated/0/Projects/portfolio', available: true, git: true, branch: 'redesign'}],
    project: none ? null : project, threads: none ? [] : threads, thread: null,
    draft: {members: none ? [] : ['claude', 'codex', 'gemini'], lead: 'claude', access: 'ask'}, approvals: [],
    github: {state: query.get('github') || 'disconnected', login: query.get('github') ? 'sam' : '', code: '', error: '', oneClick: !query.get('token'), copy: null},
    permissions: {allFilesAccess: true}, phone: query.get('platform') === 'pc' ? null : {connected: true, enabled: false},
  };
  const running = reply('claude', [text('The parser is fine. I want to run the tests before changing anything.')], {status: 'streaming', endedAt: 0});
  if (scene === 'solo') state.thread = thread(solo());
  if (scene === 'team' || scene === 'team-done') state.thread = thread([], {title: 'Weather alerts', members: ['claude', 'codex', 'gemini'], working: scene === 'team', ...team(scene === 'team-done')});
  if (scene === 'approval') { state.thread = thread([...solo(), user('Fix the geocoder too, then commit.'), running], {working: true}); state.approvals = [{id: 'ap1', threadId: 'th1', agent: 'claude', taskId: '', kind: 'command', title: 'Run a command', command: 'git commit -am "Add timeouts to weather requests"', detail: '', reason: 'Saves the change to your repository.', canAlways: true, questions: []}, {id: 'ap2', threadId: 'th1', agent: 'codex', taskId: '', kind: 'edit', title: 'Edit src/geocode.js', path: 'src/geocode.js', diff: diff.replaceAll('forecast', 'geocode'), detail: '', reason: '', canAlways: true, questions: []}]; }
  if (scene === 'question') { state.thread = thread([user('Set up deployment.'), running], {working: true, members: ['claude', 'codex']}); state.approvals = [{id: 'aq', threadId: 'th1', agent: 'codex', taskId: '', kind: 'question', title: 'Codex has a question', detail: '', canAlways: false, questions: [{id: 'q1', header: 'Host', question: 'Where should the site be deployed?', options: [{label: 'Cloudflare Pages', description: 'Free tier, already used by portfolio'}, {label: 'Vercel', description: 'Easiest previews'}, {label: 'My own server', description: 'Needs an SSH key'}], multiple: false, secret: false, other: true}]}]; }
  if (scene === 'errors') state.thread = thread([user('Refactor the map layer.'), reply('codex', [step('command', 'npm run build', {state: 'failed', exitCode: 1, output: 'src/map.js:41\n    layer.addTo(\n                ^\nSyntaxError: missing ) after argument list\n'}), text('The build broke halfway.')], {status: 'error', error: 'Codex reached its weekly limit. It resets tomorrow at 9:00. Ask Claude or Gemini to continue.'}), user('Claude, take over please', {to: ['claude']}), reply('claude', [text('Picking it up from the failed build.')], {status: 'interrupted'})], {members: ['claude', 'codex']});
  if (scene === 'damaged') Object.assign(state, {threads: [], recovery: {reason: 'list', copy: 'c0py', chats: threads.length}});
  if (scene === 'damaged-chat') Object.assign(state, {threads: threads.slice(1), recovery: {reason: 'chats', copy: 'c0py', chats: 1, damaged: [threads[0].title]}});
  if (scene === 'long') { const all = []; for (let i = 0; i < 60; i++) all.push(...solo()); state.thread = thread(all, {history: {hasMore: true, beforeId: all[0].id}}); }

  const send = (name, data) => window.mobileCodexEvent?.(name, JSON.parse(JSON.stringify(data)));
  const publish = () => send('state', state);
  async function stream(thread, message, words) {
    const part = {id: uid('p'), type: 'text', text: ''}; message.parts.push(part); publish();
    for (const word of words.match(/\S+\s*/g) || []) { if (message.status !== 'streaming') return; part.text += word; message.text = part.text; send('message.delta', {threadId: thread.id, id: message.id, partId: part.id, delta: word}); await wait(28); }
  }
  /** Works on in the background when another chat is opened. */
  async function answer(textIn, args) {
    const here = state.thread, row = state.threads.find(t => t.id === here.id), who = args.to?.length ? args.to : here.members;
    here.working = true; if (row) row.status = 'working'; publish(); await wait(500);
    const m = reply(who[0] || 'claude', [], {status: 'streaming', createdAt: Date.now(), endedAt: 0}); here.messages.push(m);
    await stream(here, m, 'Let me look at the project first.');
    const s = step('command', 'npm test', {state: 'running', at: Date.now(), ms: 0, output: ''}); m.parts.push(s); publish();
    for (const line of ['ok 1 - parses\n', 'ok 2 - renders\n', '# pass 2\n']) { await wait(350); s.output += line; send('step.delta', {threadId: here.id, id: m.id, partId: s.id, delta: line}); }
    Object.assign(s, {state: 'done', ms: 1100, exitCode: 0}); publish();
    await stream(here, m, 'Everything passes. You said: "' + textIn + '". This is the preview, so nothing was changed.');
    if (m.status === 'streaming') Object.assign(m, {status: 'complete', endedAt: Date.now()});
    here.working = false; if (row) row.status = state.thread === here ? 'idle' : 'unread'; publish();
  }
  /** `add`: another Codex account, while the one in use stays connected until the new one is. */
  async function connect(id, add) {
    const a = state.agents[id]; if (a.state === 'connecting' || a.state === 'connected' && !add) return;
    if (add) before[id] = {...a};
    const go = (stepName, detail, progress = null) => { if (a.state !== 'connecting') throw 0; Object.assign(a, {step: stepName, detail, progress}); publish(); };
    Object.assign(a, {state: 'connecting', error: '', log: ''});
    try {
      if (id !== 'codex') { go('installing', 'Installing ' + a.name + '. This happens once.', .1); for (const p of [.35, .6, .85]) { await wait(500); a.log += 'Downloading… ' + p * 100 + '%\n'; go('installing', a.detail, p); } }
      go('opening', 'Opening your browser'); await wait(500); a.url = 'https://example.com/sign-in'; go('waiting', 'Finish signing in in your browser. This page updates by itself.'); await wait(2500); while (a.needsCode && !a.code) await wait(100);
      go('finishing', 'Checking your account'); await wait(500);
      Object.assign(a, ready[id], CLEAR, add && {account: 'new@example.com', accounts: [...before[id].accounts.map(x => ({...x, active: false})), {key: uid('k'), email: 'new@example.com', plan: 'Pro', active: true}]}); delete before[id]; if (!state.draft.members.includes(id)) state.draft.members.push(id); state.draft.lead ||= id; publish();
    } catch { /* cancelled */ }
  }
  const CLEAR = {step: '', url: '', detail: '', progress: null, needsCode: false, code: ''}, before = {}, opened = {};
  const files = {'': [{name: 'src', path: 'src', type: 'directory'}, {name: 'test', path: 'test', type: 'directory'}, {name: 'package.json', path: 'package.json', type: 'file', size: 812}, {name: 'README.md', path: 'README.md', type: 'file', size: 2304}], src: [{name: 'alerts', path: 'src/alerts', type: 'directory'}, {name: 'forecast.js', path: 'src/forecast.js', type: 'file', size: 1290}, {name: 'errors.js', path: 'src/errors.js', type: 'file', size: 310}]};
  for (const row of Object.values(files).flat()) row.directory = row.type === 'directory';
  // One command at a time, like the engine. "ask" waits for an answer.
  const term = (more, name = 'terminal.state') => { Object.assign(terminal, more, {revision: terminal.revision + 1}); send(name, name === 'terminal.state' ? terminal : {id: terminal.id, revision: terminal.revision, text: more.text}); return {...terminal}; };
  const print = text => { terminal.output += text; term({text}, 'terminal.output'); };
  async function command(line) {
    if (terminal.running) throw Error('A terminal command is running.');
    const id = uid('t'), started = term({id, running: true, stopping: false, inputError: '', output: '', exitCode: null});
    (async () => { await wait(120); if (line.startsWith('ask')) return print('Your name: '); if (line.startsWith('lines')) print(Array.from({length: Number(line.split(' ')[1])}, (_, i) => 'line ' + (i + 1) + '\n').join('')); else print('\x1b[32m✓\x1b[0m Hello from the preview.\r\n' + (line === 'false' ? '\x1b[31merror:\x1b[0m it broke\n' : '')); await wait(120); term({running: false, exitCode: line === 'false' ? 1 : 0}); })();
    return started;
  }
  const skills = [{name: 'code-review', description: 'Reviews a change for bugs and risky edits before you commit it.', path: '/skills/code-review', enabled: true}, {name: 'pdf', interface: {displayName: 'PDF'}, description: 'Reads, fills and makes PDF files.', path: '/skills/pdf', enabled: false}];
  const plugins = [{id: 'github', name: 'github', installed: true, enabled: true, interface: {displayName: 'GitHub', shortDescription: 'Issues, pull requests and reviews'}}, {id: 'figma', name: 'figma', installed: false, enabled: false, interface: {displayName: 'Figma', shortDescription: 'Read designs and their values'}}, {id: 'sentry', name: 'sentry', installed: false, enabled: false, interface: {displayName: 'Sentry', shortDescription: 'Look into errors from your live app'}}];
  const rpc = {
    'skills/list': () => ({data: [{cwd: '', skills, errors: []}]}), 'skills/config/write': a => { skills.find(s => s.path === a.path).enabled = a.enabled; return {}; }, 'plugin/list': () => ({marketplaces: [{name: 'store', plugins}]}), 'plugin/read': a => ({plugin: {description: '', skills: [{}, {}], mcpServers: ['x'], hooks: []}}), 'plugin/install': a => { Object.assign(plugins.find(p => p.name === a.pluginName), {installed: true, enabled: true}); return {appsNeedingAuth: []}; }, 'plugin/uninstall': a => { plugins.find(p => p.id === a.pluginId).installed = false; return {}; },
    'config/read': () => ({config: {mcp_servers: {linear: {url: 'https://example.com/mcp'}}}}), 'mcpServerStatus/list': () => ({data: [{name: 'github', authStatus: 'oAuth', tools: {a: {}, b: {}, c: {}}}, {name: 'linear', authStatus: 'notLoggedIn', tools: {}}]}), 'mcpServer/oauth/login': () => ({authorizationUrl: 'https://example.com/sign-in'}),
    'account/rateLimits/read': () => ({rateLimitResetCredits: {availableCount: 1, credits: [{id: 'c1', expiresAt: now + 9 * 1440 * min}]}}), 'account/rateLimitResetCredit/consume': () => ({outcome: 'reset'}),
  };
  const target = () => state.thread || state.draft;
  const repos = [['sam/weather-app', 'Forecasts without ads', true], ['sam/portfolio', '', false], ['acme/handbook', 'How we work', true]].map(([name, about, secret], i) => ({name, about, private: secret, archived: false, pushedAt: new Date(now - (i + 1) * 1440 * min).toISOString()}));
  const hub = {ahead: 1, behind: 0, published: true, base: 'main'}, hubState = more => { Object.assign(state.github, more); publish(); };
  if (query.get('repo')) Object.assign(project, {repo: 'sam/weather-app'});
  const actions = {
    state: () => state, 'sessions.recover': () => { delete state.recovery; state.threads = threads; publish(); return {ok: true}; }, 'connect.start': a => { connect(a.agent, a.add); }, 'connect.open': a => { if (a.manual) { state.agents[a.agent].needsCode = true; publish(); } }, 'connect.code': a => { state.agents[a.agent].code = a.code; }, 'connect.cancel': a => { Object.assign(state.agents[a.agent], CLEAR, before[a.agent] || {state: 'disconnected'}); delete before[a.agent]; publish(); },
    'connect.signOut': a => { state.agents[a.agent] = agent(a.agent, state.agents[a.agent].name); state.draft.members = state.draft.members.filter(m => m !== a.agent); publish(); }, 'connect.switch': a => { for (const row of state.agents.codex.accounts) row.active = row.key === a.key; publish(); },
    'agent.set': a => { Object.assign(state.agents[a.agent], Object.fromEntries(Object.entries(a).filter(([k]) => k !== 'agent'))); publish(); },
    'chat.new': a => { if (state.thread) opened[state.thread.id] = state.thread; state.thread = null; if ('projectKey' in a) state.project = state.projects.find(p => p.key === a.projectKey) || null; publish(); },
    'chat.open': a => { const row = state.threads.find(t => t.id === a.id); if (state.thread) opened[state.thread.id] = state.thread; state.thread = opened[a.id] || (a.id === 'th1' && scene.startsWith('team') ? thread([], {title: row.title, members: row.members, ...team(true)}) : thread(solo(), {id: a.id, title: row?.title, members: row?.members || ['claude'], projectKey: row?.projectKey})); if (row?.status === 'unread') row.status = 'idle'; publish(); },
    'chat.setup': a => { Object.assign(target(), a); if (target().members.length && !target().members.includes(target().lead)) target().lead = target().members[0]; publish(); },
    'chat.send': a => { if (!state.thread) { state.thread = thread([], {id: uid('th'), title: a.text.slice(0, 48), members: [...state.draft.members], lead: state.draft.lead, access: state.draft.access}); state.threads.unshift({id: state.thread.id, title: state.thread.title, projectKey: state.project?.key || '', updatedAt: Date.now(), members: state.thread.members, status: 'working'}); }
      if (state.thread.working && !a.now) { state.thread.queued.push({id: uid('q'), text: a.text, to: a.to || []}); publish(); return; }
      state.thread.messages.push(user(a.text, {createdAt: Date.now(), to: a.to || [], attachments: (a.attachments || []).map(x => ({id: x, name: 'attachment', mime: 'text/plain', size: 1}))})); answer(a.text, a); },
    'chat.stop': () => { for (const m of state.thread.messages) if (m.status === 'streaming') m.status = 'interrupted'; state.thread.working = false; state.approvals = []; for (const r of state.thread.runs) if (!r.endedAt) Object.assign(r, {status: 'stopped', endedAt: Date.now()}); publish(); },
    'chat.unqueue': a => { state.thread.queued = state.thread.queued.filter(q => q.id !== a.id); publish(); }, 'chat.rename': a => { for (const t of state.threads) if (t.id === a.id) t.title = a.title; if (state.thread?.id === a.id) state.thread.title = a.title; publish(); }, 'chat.delete': a => { state.threads = state.threads.filter(t => t.id !== a.id); if (state.thread?.id === a.id) state.thread = null; publish(); },
    'chat.fork': a => { const from = state.thread, end = a.messageId ? from.messages.findIndex(m => m.id === a.messageId) + 1 : from.messages.length; state.thread = {...from, id: uid('th'), title: from.title + ' (copy)', messages: from.messages.slice(0, end), queued: [], runs: []}; state.threads.unshift({id: state.thread.id, title: state.thread.title, projectKey: from.projectKey, updatedAt: Date.now(), members: from.members, status: 'idle'}); publish(); return {id: state.thread.id}; }, 'chat.history': () => ({messages: solo(), hasMore: false, beforeId: ''}),
    'approval.respond': a => { state.approvals = state.approvals.filter(x => x.id !== a.id); publish(); }, 'team.note': a => { state.thread.runs.at(-1).notes.push({id: uid('n'), from: 'user', to: a.to || 'all', text: a.text, taskId: '', at: Date.now()}); publish(); },
    'team.stopTask': a => { state.thread.runs.at(-1).tasks.find(t => t.id === a.taskId).status = 'skipped'; publish(); }, 'team.retryTask': a => { state.thread.runs.at(-1).tasks.find(t => t.id === a.taskId).status = 'working'; publish(); },
    'checkpoint.diff': () => ({diff}), 'checkpoint.undo': a => { for (const m of state.thread.messages) if (m.checkpoint?.id === a.id) Object.assign(m.checkpoint, {undone: true, all: !!a.all}); for (const r of state.thread.runs) if (r.checkpoint?.id === a.id) Object.assign(r.checkpoint, {undone: true, all: !!a.all}); publish(); }, 'checkpoint.redo': a => { for (const m of state.thread.messages) if (m.checkpoint?.id === a.id) m.checkpoint.undone = false; for (const r of state.thread.runs) if (r.checkpoint?.id === a.id) r.checkpoint.undone = false; publish(); },
    'project.open': a => { state.project = state.projects.find(p => p.key === a.key) || null; state.thread = null; publish(); }, 'project.pick': () => { const p = {key: uid('p'), name: 'picked-folder', path: '/storage/emulated/0/picked-folder', available: true, git: false, branch: ''}; state.projects.push(p); state.project = p; state.thread = null; publish(); return p; }, 'project.create': a => { const p = {key: uid('p'), name: a.name, path: '/storage/emulated/0/Projects/' + a.name, available: true, git: false, branch: ''}; state.projects.push(p); state.project = p; state.thread = null; publish(); return p; },
    'project.rename': a => { state.projects.find(p => p.key === a.key).name = a.name; publish(); }, 'project.remove': a => { state.projects = state.projects.filter(p => p.key !== a.key); if (state.project?.key === a.key) state.project = null; publish(); },
    'github.connect': async () => { hubState({state: 'connecting', code: '', error: ''}); await wait(200); hubState({code: 'WDJB-MJHT'}); }, 'github.open': async () => { wait(1500).then(() => hubState({state: 'connected', login: 'sam', code: ''})); return {ok: true}; },
    'github.cancel': () => hubState({state: 'disconnected', code: ''}), 'github.signOut': () => hubState({state: 'disconnected', login: ''}), 'github.tokenPage': () => ({ok: true}), 'github.token': a => { if (!a.token.startsWith('ghp_')) throw Error('This does not look like a GitHub token.'); hubState({state: 'connected', login: 'sam'}); return {ok: true}; },
    'github.repos': () => ({repos, more: false}), 'github.stopCopy': () => { hub.stopped = true; },
    'github.copy': async a => { hub.stopped = false; const name = a.repo.replace(/^https?:\/\/github\.com\//, ''); for (const percent of [0, 30, 70]) { hubState({copy: {repo: name, percent}}); await wait(400); if (hub.stopped) { hubState({copy: null}); return {cancelled: true}; } }
      const p = {key: uid('p'), name: name.split('/')[1], path: '/data/projects/' + name.split('/')[1], available: true, git: true, branch: 'main', repo: name}; state.github.copy = null; state.projects.push(p); state.project = p; state.thread = null; publish(); return p; },
    'github.check': () => ({pull: hub.pull || null}), 'github.push': () => { hub.ahead = 0; }, 'github.pull': () => { hub.behind = 0; }, 'github.propose': a => { hub.pull = {number: 7, title: a.title, url: 'https://github.com/sam/weather-app/pull/7'}; state.project.branch = 'ensemble/alerts'; publish(); return hub.pull; },
    'git.branches': () => ({current: state.project.branch, branches: [{name: 'main', here: true}, {name: 'radar', here: false}]}), 'git.switch': a => { state.project.branch = a.branch; publish(); return {ok: true, branch: a.branch}; },
    'git.status': () => ({git: true, branch: state.project?.branch || 'main', github: state.project?.repo ? {...hub, pull: undefined, stopped: undefined} : null, files: checkpoint.files.map(f => ({...f, staged: false}))}), 'git.diff': () => ({diff}), 'git.commit': () => { send('notice', {message: 'Committed', tone: 'success'}); return {ok: true}; },
    'files.list': a => ({entries: files[a.path || ''] || []}), 'files.search': a => ({entries: Object.values(files).flat().filter(f => f.name.includes(a.query))}), 'files.grep': a => ({matches: [{path: 'src/forecast.js', line: 14, text: '  const res = await fetch(url);'}]}), 'files.read': a => ({path: a.path, content: a.path.endsWith('.md') ? '# Weather app\n\nA small forecast app.\n\n- fast\n- offline\n' : 'import {endpoint} from \'./api.js\';\n\nexport async function forecast(city) {\n  const url = endpoint(city);\n  const res = await fetch(url);\n  return res.json();\n}\n', sha256: 'x'.repeat(64)}),
    'attachments.pick': () => ({attachments: [{id: uid('f'), name: 'screenshot.png', mime: 'image/png', size: 48213, image: true}], errors: [], cancelled: false}),
    'terminal.run': a => command(a.command), 'terminal.state': () => terminal, 'terminal.input': a => { print('Hello ' + a.text + '\n'); term({running: false, exitCode: 0}); return {ok: true, queued: true, id: a.id}; }, 'terminal.stop': () => { term({running: false, exitCode: 143}); return terminal; },
    'images.read': a => ({name: a.path, svg: true, url: 'data:image/svg+xml;base64,' + btoa('<svg xmlns="http://www.w3.org/2000/svg" width="320" height="200"><rect width="320" height="200" fill="#8ab"/><circle cx="220" cy="70" r="30" fill="#fff"/></svg>')}), 'outputs.prepare': a => ({id: uid('f'), name: a.path.split('/').pop()}),
    rpc: a => rpc[a.method]?.(a.params) || {}, 'ui.textSize': a => ({percent: a.percent || 100}), 'devtools.check': () => ({ok: true, checks: [{name: 'Git', ok: true, output: 'git version 2.48.1'}, {name: 'Node.js', ok: true, output: 'v24.4.0'}, {name: 'Python', ok: true, output: 'Python 3.13.1'}]}),
    'skills.import': () => { skills.push({name: 'release-notes', description: 'Writes release notes from the last changes.', path: '/skills/release-notes', enabled: true}); return {path: '/skills/release-notes'}; }, 'phone.stop': () => { state.phone.enabled = false; publish(); }, 'ui.phoneEnable': () => { state.phone.enabled = true; publish(); return state.phone; },
    'connect.remove': a => { state.agents.codex.accounts = state.agents.codex.accounts.filter(x => x.key !== a.key); publish(); }, 'instructions.provider.read': a => ({provider: a.provider, content: 'Prefer small changes. Run the tests.', revision: 'r1'}), 'instructions.save': a => a, 'instructions.provider.save': a => a,
    'attachments.recover': () => ({receipts: []}), 'voice.recover': () => ({receipts: []}),
    'notifications.state': () => ({enabled: true, vibration: true, permission: true}), 'updates.state': () => ({revision: 1, versionName: '1.0.0', status: 'idle', available: false, message: 'You have the latest version.', repository: 'owner/app', prereleases: true}), 'updates.check': () => ({revision: 2, versionName: '1.0.0', status: 'available', available: true, candidate: {versionName: '1.1.0', size: 88e6, sha256: 'abc', notes: 'Faster start.'}, message: 'A new version is ready to download.', repository: 'owner/app', prereleases: true}), 'instructions.read': () => ({content: 'Prefer small changes. Run the tests.', activePath: 'AGENTS.md'}), 'linux.status': () => ({supported: true, installed: true, enabled: true, state: 'ready', busy: false, hasFiles: true, downloadBytes: 210e6}),
  };
  // Native actions with nothing to show here. Anything else that is missing above is a mistake.
  const QUIET = 'attachments.ack attachments.export images.export voice.ack voice.start voice.stop voice.cancel ui.theme ui.openLink ui.storageAccess ui.phoneSettings ui.floatingChat notifications.configure notifications.openSettings updates.configure updates.download updates.install updates.cancel updates.permission linux.install linux.enable linux.remove linux.cancel'.split(' ');
  window.Native = {textSize: () => '{"percent":100}', async postMessage(raw) {
    const {id, action, args = {}} = JSON.parse(raw); calls.push({action, args});
    await wait(15);
    try { const run = actions[action]; if (!run && !QUIET.includes(action)) throw Error('The preview does not know ' + action + '.'); const result = await run?.(args); send('response', {id, result: result === undefined ? {ok: true} : result, error: null}); }
    catch (error) { send('response', {id, result: null, error: String(error?.message || error)}); }
  }};
  if (query.get('late')) { const signedIn = state.agents; state.agents = Object.fromEntries(Object.values(signedIn).map(a => [a.id, agent(a.id, a.name)])); setTimeout(() => { state.agents = signedIn; publish(); }, 1200 / speed); }
  Object.assign(window.__mock, {state, publish, send, actions});
})();
