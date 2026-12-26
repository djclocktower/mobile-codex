/* The team at work: who does what, what waits for what, what they check and what they tell each other. */
import {html, memo, useEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {NAMES, act, setUi, useStore} from '../store.js';
import {Icon, Mark, Marks} from '../icons.js';
import {Button, DiffStat, IconButton, Menu, MenuItem, MenuLabel, useNow, useWide} from '../ui.js';
import {ago, basename, clock, cls, dirname, duration, list, plain, plural} from '../format.js';
import {RUN_STATUS, towards} from '../work.js';
import {Markdown} from '../chat/Markdown.js';
import {stepLabel} from '../chat/Steps.js';

const CLOSED = ['done', 'failed', 'skipped'];
const TASK_ICON = {waiting: 'clock', review: 'eye', done: 'check', failed: 'warn', skipped: 'minus'};
const TASK_WORD = {waiting: 'Waiting', working: 'Working', review: 'Being checked', changes: 'Fixing', done: 'Done', failed: 'Did not work', skipped: 'Stopped'};
const quoted = title => '“' + title + '”';

/** What an agent does this second, from the message it is writing. A plain string, so streaming text does not redraw the board. */
function live(messages, runId, agent) {
  const message = messages.findLast(m => m.runId === runId && m.agent === agent && m.status === 'streaming');
  if (!message) return '';
  const part = message.parts?.at(-1);
  if (part?.type === 'step' && part.state === 'running') return stepLabel(part);
  return part?.type === 'text' ? 'Writing' : 'Thinking';
}
/** 'approved', 'changes', or '' when nobody gave a verdict. The engine then says in the note why the check is missing. */
function verdict(task) {
  if (task.verdict) return task.verdict;
  if (!task.reviewNote || !task.reviewer) return '';
  if (task.status !== 'done') return 'changes';
  return /^(Not checked|You stopped the check|Checked without)|not checked again\.\)$/.test(task.reviewNote) ? '' : 'approved';
}
const blockers = (run, task) => run.tasks.filter(t => task.after?.includes(t.id) && t.status !== 'done');
const isMine = (task, id) => task.owner === id && (task.status === 'working' || task.status === 'changes');

/** One line per member: the job, and for a waiting one, whom it waits for. */
function job(run, id) {
  if (run.status === 'planning') return id === run.lead ? {text: 'Splitting up the work', busy: true} : {text: 'Waiting for the plan'};
  if (run.status === 'reporting') return id === run.lead ? {text: 'Writing the summary', busy: true} : {text: 'Finished', done: true};
  const own = run.tasks.find(t => isMine(t, id)), check = run.tasks.find(t => t.status === 'review' && t.reviewer === id);
  if (own) return {text: (own.status === 'changes' ? 'Fixing ' : '') + own.title, busy: true, since: own.startedAt};
  if (check) return {text: `Checking ${NAMES[check.owner]}’s work: ${check.title}`, busy: true};
  const next = run.tasks.find(t => t.owner === id && t.status === 'waiting'), first = next && blockers(run, next)[0];
  if (first) return {text: `Waiting for ${NAMES[first.owner]} to finish ${quoted(first.title)}`};
  if (next) return {text: 'Next: ' + next.title};
  const waits = run.tasks.find(t => t.owner === id && t.status === 'review');
  if (waits) return {text: `Waiting for ${NAMES[waits.reviewer]} to check ${quoted(waits.title)}`};
  return run.tasks.some(t => t.owner === id && t.status === 'done') ? {text: 'Finished', done: true} : {text: 'Ready to help'};
}
/** Tasks in the order they can start: everything in one group can happen side by side. */
function stages(tasks) {
  const byId = new Map(tasks.map(t => [t.id, t])), depth = new Map();
  const at = (task, seen = []) => {
    if (depth.has(task.id)) return depth.get(task.id);
    const before = (task.after || []).filter(id => byId.has(id) && !seen.includes(id)).map(id => at(byId.get(id), [...seen, task.id]));
    const value = before.length ? Math.max(...before) + 1 : 0;
    depth.set(task.id, value); return value;
  };
  const out = [];
  for (const task of tasks) (out[at(task)] ||= []).push(task);
  return out.filter(Boolean);
}

function Clock({from, to}) {
  const now = useNow(!to && !!from), text = from ? duration((to || now) - from) : '';
  return text ? html`<span class="tnum time">${text}</span>` : null;
}

function Member({run, id, doing, held, asks}) {
  const what = asks ? {text: 'Waiting for your answer in the chat'} : job(run, id), over = !!run.endedAt;
  const tasks = run.tasks.filter(t => t.owner === id && t.status === 'done'), checked = run.tasks.filter(t => t.reviewer === id && verdict(t));
  const summary = [tasks.length && tasks.map(t => t.title).join(', '), checked.length && 'Checked ' + list([...new Set(checked.map(t => NAMES[t.owner]))]) + '’s work', id === run.lead && !tasks.length && (run.status === 'done' ? 'Planned the work and wrote the summary' : 'Planned the work')].filter(Boolean);
  const files = over && run.checkpoint ? run.checkpoint.files.filter(f => run.tasks.some(t => t.owner === id && t.files?.includes(f.path))) : [];
  const sum = key => files.reduce((n, f) => n + (f[key] || 0), 0);
  return html`<li class="board-member" data-agent=${id}>
    <${Mark} agent=${id} working=${!over && what.busy}/>
    <div class="grow">
      <div class="board-member-top"><strong>${NAMES[id]}</strong>${id === run.lead && run.members.length > 1 && html`<span class="hint">Lead</span>`}<span class="grow"/>
        ${over ? html`<${DiffStat} additions=${sum('additions')} deletions=${sum('deletions')}/>` : what.since ? html`<${Clock} from=${what.since}/>` : what.done && html`<${Icon} name="check" size="sm"/>`}</div>
      ${over ? html`<p class="board-member-job">${summary.join('. ') || 'Was not needed'}</p>` : html`<p class=${cls('board-member-job', (what.busy || asks) && 'busy')}>${what.text}</p>`}
      ${!over && doing && !asks && html`<p class="board-member-live truncate" title=${doing}>${doing}</p>`}
      ${held.length > 0 && html`<p class="board-member-held"><${Icon} name="lock" size="sm"/><span class="sr-only">Only ${NAMES[id]} can edit now: </span>${held.slice(0, 4).map(path => html`<span key=${path} class="mono truncate" title=${`${path}: only ${NAMES[id]} can edit this now`}>${basename(path)}</span>`)}${held.length > 4 && html`<span>and ${held.length - 4} more</span>`}</p>`}
    </div></li>`;
}

function byline(run, task) {
  const checker = NAMES[task.reviewer];
  if (task.status === 'waiting') { const by = blockers(run, task); return by.length ? 'waits for ' + list(by.map(t => quoted(t.title))) : 'starts next'; }
  if (task.status === 'review') return checker ? checker + ' is checking it' : 'being checked';
  if (task.status === 'changes') return checker ? 'fixing what ' + checker + ' found' : 'fixing';
  if (task.status === 'done') return verdict(task) === 'approved' ? 'approved by ' + checker : task.reviewNote ? 'not checked' : '';
  if (task.status === 'failed') return 'did not work';
  if (task.status === 'skipped') return 'stopped';
  return checker ? checker + ' checks it next' : '';
}
const openFile = (run, path) => setUi(run.checkpoint?.files.some(f => f.path === path) ? {panel: 'changes', panelArg: {checkpoint: run.checkpoint.id, path}} : {panel: 'files', panelArg: {path}});

function Task({run, task, open, onToggle}) {
  const [busy, setBusy] = useState(false), over = !!run.endedAt, line = byline(run, task);
  const change = async action => { setBusy(true); await act(action, {runId: run.id, taskId: task.id}); setBusy(false); };
  const canStop = !over && !CLOSED.includes(task.status), canRetry = task.status === 'failed' || task.status === 'skipped';
  return html`<li class=${cls('board-task', task.status, open && 'open')} data-agent=${task.owner}>
    <button type="button" class="board-task-row" aria-expanded=${String(open)} onClick=${onToggle}>
      <span class="board-task-state" title=${TASK_WORD[task.status]}>${!over && isMine(task, task.owner) ? html`<span class="spinner"/>` : html`<${Icon} name=${TASK_ICON[task.status] || 'minus'} size="sm"/>`}<span class="sr-only">${TASK_WORD[task.status]}</span></span>
      <span class="grow"><span class="board-task-title">${task.title}</span>
        <span class="board-task-by"><${Mark} agent=${task.owner} size="sm" bare/><span><b>${NAMES[task.owner]}</b>${line && ' · ' + line}</span></span></span>
      <${Clock} from=${task.startedAt} to=${task.endedAt || (over ? run.endedAt : 0)}/><${Icon} name="down" size="sm"/>
    </button>
    ${open && html`<div class="board-task-more">
      ${task.brief && html`<p class="muted">${task.brief}</p>`}
      ${task.summary && html`<div class="board-task-said"><${Mark} agent=${task.owner} size="sm"/><p>${plain(task.summary)}</p></div>`}
      ${task.reviewNote && html`<div class="board-task-said" data-agent=${task.reviewer}><${Mark} agent=${task.reviewer} size="sm"/><p>${verdict(task) && html`<b>${verdict(task) === 'changes' ? 'Asked for changes. ' : 'Approved. '}</b>`}${plain(task.reviewNote)}</p></div>`}
      ${task.files?.length > 0 && html`<ul class="board-task-files">${task.files.map(path => html`<li key=${path}><button type="button" class="file-link mono" title=${path} onClick=${() => openFile(run, path)}><${Icon} name="file" size="sm"/><span class="truncate">${path}</span></button></li>`)}</ul>`}
      ${(canStop || canRetry) && html`<div class="panel-actions">${canStop && html`<${Button} size="sm" icon="stop" busy=${busy} onClick=${() => change('team.stopTask')}>Stop this task<//>`}${canRetry && html`<${Button} size="sm" icon="retry" busy=${busy} onClick=${() => change('team.retryTask')}>Try again<//>`}</div>`}
    </div>`}
  </li>`;
}

/** Notes and reviews in one conversation, in the order they were said. */
function conversation(run, reviewedAt) {
  const reviews = run.tasks.filter(verdict).map(t => ({id: 'review-' + t.id, from: t.reviewer, to: t.owner, text: t.reviewNote, at: reviewedAt[t.id] || t.endedAt || 0, verdict: verdict(t), about: t.title}));
  return [...run.notes, ...reviews].map(n => ({...n, order: n.at || Infinity})).sort((a, b) => a.order === b.order ? 0 : a.order - b.order);
}
const Said = memo(function Said({note, first}) {
  const mine = note.from === 'user';
  return html`<li class=${cls('said', mine && 'mine', first && 'first')} data-agent=${mine ? undefined : note.from}>
    ${!mine && html`<span class="said-mark">${first && html`<${Mark} agent=${note.from}/>`}</span>`}
    <div class="said-body">${first && html`<p class="said-who"><b>${NAMES[note.from]}</b> to ${towards(note.to)}<span class="time tnum">${clock(note.at)}</span></p>`}
      <div class="said-text">${note.verdict && html`<p class=${'verdict ' + note.verdict}><${Icon} name=${note.verdict === 'approved' ? 'check' : 'edit'} size="sm"/>${note.verdict === 'approved' ? 'Approved' : 'Asked for changes to'} ${quoted(note.about)}</p>`}<${Markdown} text=${note.text}/></div></div></li>`;
});
const NOTES = 60;
function useConversation(run) {
  const reviewedAt = useStore(s => Object.fromEntries((s.engine.thread?.messages || []).filter(m => m.runId === run?.id && m.phase === 'review' && m.taskId).map(m => [m.taskId, m.endedAt || m.createdAt])));
  return useMemo(() => run ? conversation(run, reviewedAt) : [], [run, reviewedAt]);
}
function Talk({run, notes, box}) {
  const [all, setAll] = useState(false);
  const shown = all ? notes : notes.slice(-NOTES);
  return html`<section ref=${box} class="board-section board-talk" aria-label="Messages between the agents"><h3>Conversation</h3>
    ${!notes.length && html`<p class="hint">${run.endedAt ? 'They did not need to talk.' : 'What the agents tell each other shows up here.'}</p>`}
    ${shown.length < notes.length && html`<${Button} kind="ghost" size="sm" onClick=${() => setAll(true)}>Show ${plural(notes.length - shown.length, 'earlier message')}<//>`}
    <ul role="log" aria-live="polite">${shown.map((note, i) => html`<${Said} key=${note.id} note=${note} first=${i === 0 || note.verdict || shown[i - 1].verdict || shown[i - 1].from !== note.from || shown[i - 1].to !== note.to}/>`)}</ul></section>`;
}

/** What several tasks have to do the same way. The agents write it down once instead of telling each other. */
function Agreed({run}) {
  const agreed = run.agreements || [];
  return agreed.length > 0 && html`<section class="board-section" aria-label="Agreed"><h3>Agreed</h3><dl class="board-agreed">${agreed.map(a => html`<div key=${a.name}><dt><span class="truncate" title=${a.name}>${a.name}</span><${Mark} agent=${a.by} size="sm" bare/><span class="hint">${NAMES[a.by]}${a.version > 1 && ' changed it'}</span></dt><dd class="mono">${a.value}</dd></div>`)}</dl></section>`;
}

/** The newest message, in sight while the conversation itself is further down. */
const Latest = ({note, onOpen}) => html`<button type="button" class="board-latest" data-agent=${note.from} onClick=${onOpen}><${Icon} name="note" size="sm"/><span class="truncate"><b>${NAMES[note.from]}</b> to ${towards(note.to)}: ${note.verdict === 'approved' ? 'Approved. ' : ''}${plain(note.text)}</span><${Icon} name="down" size="sm"/></button>`;
function Tell({run, onSent}) {
  const [text, setText] = useState(''), [to, setTo] = useState('all'), [busy, setBusy] = useState(false), mouse = useWide('(hover: hover) and (pointer: fine)');
  const send = async event => {
    event?.preventDefault();
    if (!text.trim() || busy) return;
    setBusy(true);
    if (await act('team.note', {runId: run.id, to, text: text.trim()}) !== undefined) { setText(''); onSent(); }
    setBusy(false);
  };
  const who = to === 'all' ? 'the team' : NAMES[to];
  return html`<form class="board-tell" onSubmit=${send}>
    <${Menu} label="Who to message" button=${props => html`<button type="button" class="board-tell-to" aria-label=${'To ' + (to === 'all' ? 'everyone' : NAMES[to]) + '. Change'} title="Who to message" ...${props}>${to === 'all' ? html`<${Marks} agents=${run.members} size="sm"/>` : html`<${Mark} agent=${to} size="sm"/>`}<${Icon} name="down" size="sm"/></button>`}>${close => html`
      <${MenuItem} icon="team" checked=${to === 'all'} onClick=${() => { setTo('all'); close(); }}>Everyone<//>
      ${run.members.map(id => html`<${MenuItem} key=${id} mark=${id} checked=${to === id} onClick=${() => { setTo(id); close(); }}>${NAMES[id]}<//>`)}`}<//>
    <textarea rows="1" value=${text} placeholder=${`Message ${who}`} aria-label=${`Message ${who}`} onInput=${e => setText(e.target.value)}
      onKeyDown=${e => { if (e.key === 'Enter' && !e.shiftKey && mouse && !e.isComposing) send(e); }}/>
    <${IconButton} type="submit" icon="send" label="Send" class="send" disabled=${!text.trim() || busy}/>
  </form>`;
}

const FILES = 8;
function RunChanges({run}) {
  const cp = run.checkpoint, show = path => setUi({panel: 'changes', panelArg: {checkpoint: cp.id, path}});
  if (!cp?.files.length) return null;
  const authors = path => [...new Set(run.tasks.filter(t => t.files?.includes(path)).map(t => t.owner))];
  return html`<section class="board-section"><h3>Changes<${DiffStat} ...${cp}/><span class="grow"/><${Button} kind="ghost" size="sm" onClick=${() => show('')}>Review<//></h3>
    <ul class="board-files">${cp.files.slice(0, FILES).map(f => html`<li key=${f.path}><button type="button" class="file-link" title=${f.path} onClick=${() => show(f.path)}>${authors(f.path).length ? html`<${Marks} agents=${authors(f.path)} size="sm"/>` : html`<${Icon} name="file" size="sm"/>`}<span class="truncate"><span class="file-name">${basename(f.path)}</span> <span class="file-dir">${dirname(f.path)}</span></span><${DiffStat} ...${f}/></button></li>`)}
    ${cp.files.length > FILES && html`<li><${Button} kind="ghost" size="sm" onClick=${() => show('')}>Show all ${plural(cp.files.length, 'file')}<//></li>`}</ul></section>`;
}
function Result({text}) {
  const [all, setAll] = useState(false), long = text.length > 420 || text.split('\n').length > 8;
  return html`<section class="board-section"><h3>Result</h3><div class=${cls('board-result', long && !all && 'clipped')}><${Markdown} text=${text}/></div>${long && html`<${Button} kind="ghost" size="sm" onClick=${() => setAll(!all)}>${all ? 'Show less' : 'Show all'}<//>`}</section>`;
}

function Picker({runs, run, onPick}) {
  const asked = useStore(s => Object.fromEntries(runs.map(r => [r.id, s.engine.thread?.messages.find(m => m.id === r.messageId)?.text || ''])));
  return html`<${Menu} align="end" label="Team runs in this chat" button=${props => html`<button type="button" class="chip" ...${props}>${runs.indexOf(run) + 1} of ${runs.length}<${Icon} name="down" size="sm"/></button>`}>${close => html`<${MenuLabel}>Team work in this chat<//>
    ${[...runs].reverse().map(r => html`<${MenuItem} key=${r.id} checked=${r.id === run.id} hint=${[RUN_STATUS[r.status], ago(r.startedAt)].join(' · ')} onClick=${() => { onPick(r.id); close(); }}><span class="board-picker-text">${asked[r.id] || plural(r.tasks.length, 'task')}</span><//>`)}`}<//>`;
}

export function Team({arg}) {
  const runs = useStore(s => s.engine.thread?.runs || []), [picked, pick] = useState(null), [open, setOpen] = useState(() => new Set()), talk = useRef();
  const run = runs.find(r => r.id === picked) || runs.at(-1);
  useEffect(() => { pick(arg?.runId || null); if (arg?.taskId) setOpen(new Set([arg.taskId])); }, [arg]);
  useEffect(() => pick(current => runs.length && runs.at(-1).id !== current && !runs.at(-1).endedAt ? null : current), [runs.length]);
  const now = useStore(s => Object.fromEntries((run?.members || []).map(id => [id, run.endedAt ? '' : live(s.engine.thread?.messages || [], run.id, id)])));
  const asks = useStore(s => s.engine.approvals.filter(a => a.threadId === s.engine.thread?.id).map(a => a.agent));
  const report = useStore(s => run?.endedAt ? s.engine.thread?.messages.findLast(m => m.runId === run.id && m.phase === 'report')?.text || '' : '');
  const groups = useMemo(() => stages(run?.tasks || []), [run?.tasks]);
  const notes = useConversation(run);
  if (!run) return null;
  const over = !!run.endedAt, done = run.tasks.filter(t => t.status === 'done').length;
  const toTalk = () => requestAnimationFrame(() => talk.current?.scrollIntoView({block: 'end', behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth'}));
  const toggle = id => { const next = new Set(open); if (!next.delete(id)) next.add(id); setOpen(next); };
  return html`<div class="board">
    <div class="panel-scroll">
      <div class="board-head"><div class="grow"><h2 role="status">${RUN_STATUS[run.status]}${over && html` <${Clock} from=${run.startedAt} to=${run.endedAt}/>`}</h2>
        <p class="hint">${!over && html`<${Clock} from=${run.startedAt}/>`}${run.tasks.length > 0 && html`<span>${over && done === run.tasks.length ? plural(done, 'task') : `${done} of ${plural(run.tasks.length, 'task')} done`}</span>`}</p></div>
        ${runs.length > 1 && html`<${Picker} runs=${runs} run=${run} onPick=${pick}/>`}</div>
      ${run.tasks.length > 0 && html`<div class="board-progress" aria-hidden="true">${groups.flat().map(t => html`<span key=${t.id} class=${t.status} data-agent=${t.owner}/>`)}</div>`}
      ${run.note && html`<p class=${cls('board-note', run.status === 'failed' && 'bad')}>${run.note}</p>`}
      <div class="board-columns"><div>
        ${report && html`<${Result} text=${report}/>`}
        <section class="board-section" aria-label="Members">${over && html`<h3>Who did what</h3>`}<ul class="board-members">${run.members.map(id => html`<${Member} key=${id} run=${run} id=${id} doing=${now[id]} asks=${asks.includes(id)} held=${over ? [] : run.claims.filter(c => c.owner === id).map(c => c.path)}/>`)}</ul></section>
        ${!over && notes.length > 0 && html`<${Latest} note=${notes.at(-1)} onOpen=${toTalk}/>`}
        ${run.tasks.length > 0 && html`<section class="board-section"><h3>Tasks</h3>${groups.map((tasks, i) => html`<div key=${i} class="board-stage"><p class="board-stage-label">${i ? 'Then' : 'First'}${new Set(tasks.map(t => t.owner)).size > 1 && ', side by side'}</p>
          <ol class="board-tasks">${tasks.map(t => html`<${Task} key=${t.id} run=${run} task=${t} open=${open.has(t.id)} onToggle=${() => toggle(t.id)}/>`)}</ol></div>`)}</section>`}
      </div><div>${over && html`<${RunChanges} run=${run}/>`}<${Agreed} run=${run}/><${Talk} run=${run} notes=${notes} box=${talk}/></div></div>
    </div>
    ${!over && html`<${Tell} run=${run} onSent=${toTalk}/>`}
  </div>`;
}
