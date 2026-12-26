/* What an agent did: one quiet line per group of steps, opening to rows, opening to output.
   The grouping and wording are adapted from T3 Code (MIT), work-log/presentation. */
import {html, memo, useLayoutEffect, useRef, useState} from '../../vendor/preact.js';
import {Icon} from '../icons.js';
import {DiffStat, useNow} from '../ui.js';
import {get} from '../store.js';
import {basename, cls, dirname, duration, plural} from '../format.js';
import {CopyButton} from './Code.js';
import {Diff} from './Diff.js';
import {FileLink, Markdown, openFile} from './Markdown.js';

const KINDS = { // icon, while it runs, when it is done
  command: ['terminal', 'Running', 'Ran'], edit: ['edit', 'Editing', 'Edited'], create: ['file', 'Creating', 'Created'], delete: ['trash', 'Deleting', 'Deleted'],
  read: ['eye', 'Reading', 'Read'], list: ['folder', 'Looking in', 'Looked in'], search: ['search', 'Searching for', 'Searched for'], web: ['globe', 'Searching the web', 'Searched the web'],
  tool: ['tool', 'Using', 'Used'], phone: ['phone', 'On the phone:', 'On the phone:'], team: ['team', '', ''],
};
const OPEN = ['globe', 'Opening', 'Opened'], FOR = ['globe', 'Searching the web for', 'Searched the web for'];
const kindOf = step => step.kind === 'web' && target(step) ? /^https?:/.test(step.title) ? OPEN : FOR : KINDS[step.kind] || KINDS.tool;
const FILES = ['read', 'list', 'edit', 'create', 'delete'];
/** Paths inside the project are shown from the project's folder. */
export function shortPath(path) {
  const root = (get().engine.project?.path || '').replaceAll('\\', '/').replace(/\/$/, ''), name = String(path || '').replaceAll('\\', '/');
  return root && name.startsWith(root + '/') ? name.slice(root.length + 1) : name;
}
const target = step => { const title = String(step.title || step.path || '').trim(); if (step.kind === 'web' && title === 'Search the web') return ''; return FILES.includes(step.kind) ? shortPath(step.path || title) : title.split('\n')[0]; };
/** "Running npm test". `state` decides the tense. */
export const stepLabel = step => [kindOf(step)[step.state === 'running' ? 1 : 2], target(step) || (step.kind === 'command' ? 'a command' : '')].filter(Boolean).join(' ');

/** "Read 4 files, edited 2, ran 1 command" */
function summarize(steps) {
  const groups = new Map();
  for (const step of steps) { const kind = KINDS[step.kind] ? step.kind : 'tool'; if (!groups.has(kind)) groups.set(kind, new Set()); groups.get(kind).add(FILES.includes(kind) ? step.path || step.title : step.id); }
  let files = false;
  const words = [...groups].map(([kind, set]) => {
    const n = set.size, file = () => { const said = files; files = true; return said ? n : plural(n, 'file'); };
    switch (kind) {
      case 'command': return 'ran ' + plural(n, 'command');
      case 'read': return 'read ' + file(); case 'edit': return 'edited ' + file(); case 'create': return 'created ' + file(); case 'delete': return 'deleted ' + file();
      case 'list': return 'looked in ' + plural(n, 'folder');
      case 'search': return n === 1 ? 'searched the project' : 'searched the project ' + n + ' times';
      case 'web': return n === 1 ? 'searched the web' : 'searched the web ' + n + ' times';
      case 'phone': return 'did ' + plural(n, 'thing') + ' on the phone';
      case 'team': return 'talked to the team';
      default: return 'used ' + plural(n, 'tool');
    }
  }).join(', ');
  return words.charAt(0).toUpperCase() + words.slice(1);
}

const failed = step => step.state === 'failed' || step.state === 'denied';
const Failed = ({step}) => html`<span class="step-failed">${step.state === 'denied' ? 'Not allowed' : step.exitCode > 0 ? 'Failed (' + step.exitCode + ')' : 'Failed'}</span>`;
export function Elapsed({since}) { const now = useNow(true); return html`<span class="tnum">${duration(now - since)}</span>`; }
function Target({step}) {
  const text = target(step);
  if (!FILES.includes(step.kind)) return html`<span class=${cls('step-target truncate', step.kind === 'command' && 'mono')}>${text}</span>`;
  const dir = dirname(text);
  return html`<span class="step-target step-path mono" title=${text}>${dir && html`<span class="truncate">${dir}/</span>`}<span>${basename(text) || text}</span></span>`;
}
function Line({step}) {
  const [icon, running, done] = kindOf(step), live = step.state === 'running';
  return html`<${Icon} name=${icon} size="sm"/><span class="step-text">${(live ? running : done) && html`<span class=${cls('step-verb', live && 'shimmer')}>${live ? running : done}</span>`} <${Target} step=${step}/></span>
    <span class="step-meta">${live ? step.at > 0 && html`<${Elapsed} since=${step.at}/>` : html`${failed(step) && html`<${Failed} step=${step}/>`}${(step.additions > 0 || step.deletions > 0) && html`<${DiffStat} ...${step}/>`}${step.ms >= 2000 && html`<span class="tnum">${duration(step.ms)}</span>`}`}</span>`;
}

const ESCAPES = /\x1b(?:\][^\x07\x1b]*(?:\x07|\x1b\\)|[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])/g;
/** What a terminal would show in the end: no colour codes, and a line that was redrawn only once. */
const terminalText = text => String(text || '').replace(ESCAPES, '').replace(/\r\n/g, '\n').split('\n').map(line => line.includes('\r') ? line.split('\r').filter(Boolean).pop() || '' : line).join('\n').replace(/^\n+|\s+$/g, '');
export function Output({text, command = '', running = false, label = 'Output'}) {
  const ref = useRef(), follow = useRef(true), shown = terminalText(text);
  // The end is what matters: it starts there, and stays there unless the reader scrolls.
  useLayoutEffect(() => { if (follow.current && ref.current) ref.current.scrollTop = ref.current.scrollHeight; }, [shown]);
  return html`<div class="output"><${CopyButton} text=${() => shown || command} label=${shown ? 'Copy output' : 'Copy command'}/>
    ${command && html`<div class="output-command"><span aria-hidden="true">$</span><code>${command}</code></div>`}
    ${shown ? html`<pre ref=${ref} tabindex="0" aria-label=${label} onScroll=${e => { follow.current = e.target.scrollHeight - e.target.scrollTop - e.target.clientHeight < 8; }}>${shown}</pre>` : html`<p class="output-none">${running ? 'No output yet' : 'No output'}</p>`}</div>`;
}
const expandable = step => step.kind === 'command' || !!(step.output || step.diff);
function Details({step}) {
  const file = FILES.includes(step.kind) && step.kind !== 'list' && step.kind !== 'delete' && (step.path || step.title), long = String(step.title || '').includes('\n') || String(step.title || '').length > 60;
  return html`<div class="step-details">
    ${step.diff && html`<${Diff} diff=${step.diff} path=${shortPath(step.path)} maxLines=${80}/>`}
    ${step.kind === 'command' ? html`<${Output} command=${step.title} text=${step.output} running=${step.state === 'running'}/>` : step.output && html`${!file && long && html`<p class="step-full">${step.title}</p>`}<${Output} text=${step.output}/>`}
    ${file && html`<${FileLink} path=${file}>Open ${basename(file)}<//>`}</div>`;
}
/** One step. Without output, a file opens straight away and anything else is just a line. */
const Step = memo(function Step({step}) {
  const [open, setOpen] = useState(false), more = expandable(step), file = !more && ['read', 'edit', 'create'].includes(step.kind) && (step.path || step.title);
  if (!more && !file) return html`<div class="step"><div class="step-line"><${Line} step=${step}/></div></div>`;
  return html`<div class=${cls('step', open && 'open')}><button type="button" class="step-line" aria-expanded=${more ? String(open) : undefined} aria-label=${stepLabel(step) + (step.state === 'failed' ? ', failed' : step.state === 'denied' ? ', not allowed' : '')} title=${file ? 'Open ' + basename(file) : undefined} onClick=${() => more ? setOpen(!open) : openFile(file)}>
    <${Line} step=${step}/><${Icon} name=${more ? 'right' : 'external'} size="sm"/></button>${open && html`<${Details} step=${step}/>`}</div>`;
});
const Thought = memo(function Thought({part, live}) {
  const [open, setOpen] = useState(false);
  return html`<div class=${cls('step', open && 'open')}><button type="button" class="step-line" aria-expanded=${String(open)} onClick=${() => setOpen(!open)}><${Icon} name="spark" size="sm"/><span class="step-text"><span class=${cls('step-verb', live && 'shimmer')}>${live ? 'Thinking' : 'Thought'}</span></span><span class="step-meta"/><${Icon} name="right" size="sm"/></button>
    ${open && html`<div class="step-thought"><${Markdown} text=${part.text} streaming=${live}/></div>`}</div>`;
});

/** Steps and thoughts that followed each other. `live`: the agent is still in this group. */
export const Steps = memo(function Steps({parts, live}) {
  const [open, setOpen] = useState(false), steps = parts.filter(part => part.type === 'step');
  const row = part => part.type === 'step' ? html`<${Step} key=${part.id} step=${part}/>` : html`<${Thought} key=${part.id} part=${part} live=${live && part === parts[parts.length - 1]}/>`;
  if (parts.length === 1) return html`<div class="steps">${row(parts[0])}</div>`;
  const now = live && steps.findLast(step => step.state === 'running'), bad = steps.filter(failed).length;
  const additions = steps.reduce((n, step) => n + (step.additions || 0), 0), deletions = steps.reduce((n, step) => n + (step.deletions || 0), 0);
  return html`<div class=${cls('steps steps-group', open && 'open')}><button type="button" class="step-line" aria-expanded=${String(open)} onClick=${() => setOpen(!open)}>
    ${now ? html`<${Line} step=${now}/>` : html`<${Icon} name=${steps.length === 1 ? kindOf(steps[0])[0] : steps.length ? 'list' : 'spark'} size="sm"/><span class="step-text">${steps.length === 1 ? html`<span class="step-verb">${kindOf(steps[0])[2]}</span> <${Target} step=${steps[0]}/>` : html`<span class="step-verb truncate">${steps.length ? summarize(steps) : 'Thought'}</span>`}</span>
      <span class="step-meta">${bad > 0 && html`<span class="step-failed">${steps.length === 1 ? 'Failed' : bad + ' failed'}</span>`}${(additions > 0 || deletions > 0) && html`<${DiffStat} additions=${additions} deletions=${deletions}/>`}</span>`}
    <${Icon} name="right" size="sm"/></button>${open && html`<div class="steps-rows">${parts.map(row)}</div>`}</div>`;
}, (a, b) => a.live === b.live && a.parts.length === b.parts.length && a.parts.every((part, i) => part === b.parts[i]));
