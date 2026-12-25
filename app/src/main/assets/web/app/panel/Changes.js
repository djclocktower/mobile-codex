/* What changed: in one turn, which can be undone, or everything that is not committed yet. */
import {html, useEffect, useRef, useState} from '../../vendor/preact.js';
import {NAMES, act, setUi, useStore} from '../store.js';
import {call, on} from '../bridge.js';
import {Icon, Marks} from '../icons.js';
import {Button, DiffStat, Empty, IconButton, Segmented, Skeleton, ask} from '../ui.js';
import {ago, basename, cls, dirname, plural} from '../format.js';
import {FileStatus, Left, putBack, useUndo} from '../work.js';
import {Diff} from '../chat/Diff.js';

const PAGE = 200;

const known = new WeakMap();
/** The same row for the same checkpoint, so streaming text does not redraw the list. */
function row(checkpoint, agents, at) {
  const before = known.get(checkpoint);
  if (before?.at === at) return before;
  const next = {checkpoint, agents, at}; known.set(checkpoint, next); return next;
}
/** What the open chat changed, oldest first. A team's work counts once, as one run. */
function turns({messages, runs}) {
  const own = messages.filter(m => m.checkpoint?.files.length && !runs.some(r => r.id === m.runId && r.checkpoint)).map(m => row(m.checkpoint, [m.agent], m.endedAt || m.createdAt));
  return [...own, ...runs.filter(r => r.checkpoint?.files.length).map(r => row(r.checkpoint, r.members, r.endedAt))].sort((a, b) => a.at - b.at);
}
/** The edits of a turn that is still going. They are read from its steps, because its checkpoint comes at the end. */
function useLive() {
  const steps = useStore(s => s.engine.thread?.working ? s.engine.thread.messages.filter(m => m.role === 'assistant' && (m.status === 'streaming' || s.engine.thread.runs.some(r => r.id === m.runId && !r.endedAt)))
    .flatMap(m => (m.parts || []).filter(p => p.type === 'step' && p.path && p.state === 'done' && ['edit', 'create', 'delete'].includes(p.kind))) : []);
  const files = new Map();
  for (const step of steps) {
    const file = files.get(step.path) || {path: step.path, status: step.kind === 'create' ? 'added' : 'modified', additions: 0, deletions: 0, diffs: []};
    if (step.kind === 'delete') file.status = 'deleted';
    file.additions += step.additions || 0; file.deletions += step.deletions || 0; if (step.diff) file.diffs.push(step.diff);
    files.set(step.path, file);
  }
  return [...files.values()];
}

function FileDiff({file, load, version}) {
  const [state, set] = useState(null), [again, retry] = useState(0);
  useEffect(() => {
    let current = true;
    load(file.path).then(diffs => current && set({diffs}), error => current && set({error: error.message || 'The changes could not be loaded.'}));
    return () => { current = false; };
  }, [file.path, version, again]);
  if (!state) return html`<${Skeleton} lines=${3}/>`;
  if (state.error) return html`<p class="panel-error">${state.error}<${Button} kind="ghost" size="sm" onClick=${() => { set(null); retry(again + 1); }}>Try again<//></p>`;
  return state.diffs.length ? state.diffs.map((diff, i) => html`<${Diff} key=${i} diff=${diff} path=${file.path} maxLines=${300}/>`) : html`<p class="hint">Nothing to show for this file.</p>`;
}
/** Files with their diffs, opened in place. `focus` opens one and brings it into view. */
function ChangedFiles({files, load, version, focus}) {
  const [open, setOpen] = useState(() => new Set(files.length === 1 ? [files[0].path] : [])), [limit, setLimit] = useState(PAGE), box = useRef();
  useEffect(() => {
    if (!focus?.path) return;
    const at = files.findIndex(f => f.path === focus.path); if (at < 0) return;
    setOpen(new Set([focus.path])); if (at >= limit) setLimit(at + 1);
    requestAnimationFrame(() => [...box.current?.querySelectorAll('.change') || []].find(row => row.dataset.path === focus.path)?.scrollIntoView({block: 'start'}));
  }, [focus]);
  const toggle = path => { const next = new Set(open); if (!next.delete(path)) next.add(path); setOpen(next); };
  return html`<ul ref=${box} class="changes">${files.slice(0, limit).map(f => html`<li key=${f.path} class=${cls('change', open.has(f.path) && 'open')} data-path=${f.path}>
      <div class="change-head"><button type="button" class="change-row" aria-expanded=${String(open.has(f.path))} title=${f.path} onClick=${() => toggle(f.path)}>
        <${Icon} name="right" size="sm"/><${FileStatus} status=${f.status}/>
        <span class="grow truncate"><span class="file-name">${basename(f.path)}</span> <span class="file-dir">${dirname(f.path)}</span></span><${DiffStat} ...${f}/></button>
        ${f.status !== 'deleted' && html`<${IconButton} icon="file" label=${'Open ' + basename(f.path)} size="sm" class="panel-reveal" onClick=${() => setUi({panel: 'files', panelArg: {path: f.path}})}/>`}</div>
      ${open.has(f.path) && html`<div class="change-diff"><${FileDiff} file=${f} load=${load} version=${version}/></div>`}</li>`)}
    ${files.length > limit && html`<li><${Button} kind="ghost" size="sm" onClick=${() => setLimit(limit + PAGE)}>Show ${Math.min(PAGE, files.length - limit)} more of ${plural(files.length, 'file')}<//></li>`}</ul>`;
}
function Turn({turn, latest, focus}) {
  const {checkpoint: cp, agents, at} = turn, [busy, change] = useUndo(cp, agents.length > 1 ? 'the team' : NAMES[agents[0]]);
  return html`<div class="turn-head"><${Marks} agents=${agents} size="sm"/><span class="grow truncate"><b>${agents.length > 1 ? 'Team' : NAMES[agents[0]]}</b><span class="hint"> · ${ago(at) === 'now' ? 'just now' : ago(at) + ' ago'}</span></span>
      ${(cp.canUndo || cp.undone) && html`<${Button} size="sm" icon=${cp.undone ? 'redo' : 'undo'} busy=${busy} onClick=${change}>${cp.undone ? 'Bring back' : 'Undo'}<//>`}</div>
    ${!latest && html`<p class="turn-note">This is an earlier turn.<button type="button" onClick=${() => setUi({panelArg: null})}>Show the last one</button></p>`}
    ${cp.undone && html`<p class="turn-note">${cp.files.length > putBack(cp) ? `${plural(putBack(cp), 'file')} went back to how ${putBack(cp) === 1 ? 'it was' : 'they were'} before. The others were left alone.` : 'These changes were undone. The files are as they were before.'}</p>`}
    <${Left} checkpoint=${cp} class="turn-note"/>
    <div class="changes-total">${plural(cp.files.length, 'file')} changed<${DiffStat} ...${cp}/></div>
    <${ChangedFiles} key=${cp.id} files=${cp.files} focus=${focus} load=${async path => { const {diff} = await call('checkpoint.diff', {id: cp.id, path}); return diff ? [diff] : []; }}/>`;
}

function Uncommitted({status, error, reload, version}) {
  const [message, setMessage] = useState(''), [busy, setBusy] = useState(false);
  if (error) return html`<${Empty} icon="warn" title="Could not read the changes"><p>${error}</p><${Button} size="sm" icon="retry" onClick=${reload}>Try again<//><//>`;
  if (!status) return html`<${Skeleton}/>`;
  const sum = key => status.files.reduce((n, f) => n + (f[key] || 0), 0);
  const commit = async event => {
    event.preventDefault();
    if (!message.trim() || busy) return;
    let scripts = {};
    if (status.askScripts) {
      const answer = await ask({title: 'Run this project’s scripts?', message: 'This project comes with its own scripts that start with every commit, for example to check the files. Run them only if you trust where the project comes from. Your answer is kept for this project.', confirm: 'Commit without them', other: 'Run them'});
      if (!answer) return;
      scripts = {scripts: answer === 'other'};
    }
    setBusy(true);
    if (await act('git.commit', {message: message.trim(), ...scripts}) !== undefined) setMessage('');
    await reload(); setBusy(false);
  };
  return html`<div class="panel-scroll">
      ${status.files.length ? html`<div class="changes-total">${plural(status.files.length, 'file')} changed<${DiffStat} additions=${sum('additions')} deletions=${sum('deletions')}/><span class="grow"/>${status.branch && html`<span class="changes-branch truncate" title=${'Branch ' + status.branch}><${Icon} name="branch" size="sm"/><span class="truncate">${status.branch}</span></span>`}</div>
        <${ChangedFiles} files=${status.files} version=${version} load=${async path => { const {diff} = await call('git.diff', {path}); return diff ? [diff] : []; }}/>`
      : html`<${Empty} icon="check" title="Everything is committed"><p>New changes show up here as soon as a file changes.</p><//>`}</div>
    ${status.files.length > 0 && html`<form class="changes-commit" onSubmit=${commit}><input class="input" value=${message} placeholder="Describe these changes" aria-label="Commit message" onInput=${e => setMessage(e.target.value)}/><${Button} kind="primary" type="submit" busy=${busy} disabled=${!message.trim()}>Commit<//></form>`}`;
}

export function Changes({arg}) {
  const all = useStore(s => s.engine.thread ? turns(s.engine.thread) : []);
  const thread = useStore(s => s.engine.thread?.id), project = useStore(s => s.engine.project), live = useLive();
  const [view, setView] = useState(null), [git, setGit] = useState({}), [version, setVersion] = useState(0), seq = useRef(0);
  const hasGit = !!project?.git && git.status?.git !== false;

  const reload = async () => {
    const id = ++seq.current;
    try { const status = await call('git.status'); if (id === seq.current) { setGit({status}); setVersion(v => v + 1); } }
    catch (error) { if (id === seq.current) setGit({error: error.message || 'Git did not answer.'}); }
  };
  useEffect(() => {
    if (!project?.git) return;
    setGit({}); reload();
    let timer; const off = on('files.changed', () => { clearTimeout(timer); timer = setTimeout(reload, 250); });
    return () => { off(); clearTimeout(timer); seq.current++; };
  }, [project?.key, project?.git]);
  useEffect(() => { setView(arg?.checkpoint ? 'turn' : null); }, [arg, thread]);

  const asked = arg?.checkpoint ? all.find(t => t.checkpoint.id === arg.checkpoint) : null, turn = asked || all.at(-1);
  const shown = !hasGit ? 'turn' : view || (turn || live.length ? 'turn' : 'git');
  const working = live.length > 0 && !asked;
  return html`${hasGit && html`<div class="panel-bar"><${Segmented} label="Which changes" value=${shown} onChange=${setView} options=${[{value: 'turn', label: working ? 'This turn' : 'Last turn'}, {value: 'git', label: 'Not committed'}]}/></div>`}
    ${shown === 'git' ? html`<${Uncommitted} ...${git} reload=${reload} version=${version}/>` : html`<div class="panel-scroll">
      ${working ? html`<div class="changes-total"><span class="shimmer">Changes so far</span><${DiffStat} additions=${live.reduce((n, f) => n + f.additions, 0)} deletions=${live.reduce((n, f) => n + f.deletions, 0)}/></div><${ChangedFiles} files=${live} version=${live.reduce((n, f) => n + f.diffs.length, 0)} load=${async path => live.find(f => f.path === path)?.diffs || []}/>`
      : turn ? html`<${Turn} turn=${turn} latest=${turn === all.at(-1)} focus=${arg}/>`
      : html`<${Empty} icon="diff" title="No changes yet"><p>When an agent edits your files, you can check every line here and undo it.</p><//>`}</div>`}`;
}
