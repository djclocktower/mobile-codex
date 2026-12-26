/* What the agents are waiting for. Docked above the composer, which stays usable. */
import {html, useEffect, useLayoutEffect, useRef, useState} from '../../vendor/preact.js';
import {act, NAMES} from '../store.js';
import {Icon, Mark} from '../icons.js';
import {Button, IconButton} from '../ui.js';
import {basename, cls, plural} from '../format.js';
import {Diff} from './Diff.js';
import {highlight} from './Code.js';

const HOLD = 400;
/** Nothing counts until the card has been still for a moment: a tap meant for what was there before must not answer it. */
function useSteady(key) {
  const [steady, setSteady] = useState(''), ready = steady === key;
  useEffect(() => { const timer = setTimeout(() => setSteady(key), HOLD); return () => clearTimeout(timer); }, [key]);
  return ready;
}
// Answers that were started stay while the user looks at another chat. In memory only: they may be secrets.
const started = new Map();

export function Approvals({approvals, threadId, tasks, titles, onDone}) {
  const mine = approvals.filter(a => a.threadId === threadId), other = approvals.find(a => a.threadId !== threadId);
  const card = mine[0], rest = approvals.length - mine.length;
  return html`${other && html`<button type="button" class="tray tray-row elsewhere" onClick=${() => act('chat.open', {id: other.threadId})}>
      <${Mark} agent=${other.agent} size="sm"/><span class="grow truncate">${NAMES[other.agent]} is waiting in “${titles[other.threadId] || 'another chat'}”</span>${rest > 1 && html`<span class="count" aria-label=${rest + ' requests'}>${rest}</span>`}<${Icon} name="right" size="sm"/></button>`}
    ${card && html`<${Card} key=${card.id} request=${card} of=${mine.length} task=${tasks.find(t => t.id === card.taskId)} onDone=${onDone}/>`}`;
}
const wants = ({kind, path, title}) => kind === 'command' ? 'wants to run a command' : kind === 'edit' ? 'wants to change ' + (basename(path) || 'files') : kind === 'question' ? 'has a question' : kind === 'tool' ? 'wants to use a tool' : 'needs your permission';

function Card({request, of, task, onDone}) {
  const card = useRef(), [busy, setBusy] = useState(false);
  const steady = useSteady(JSON.stringify([request.id, request.command, request.diff, request.questions?.length, of > 1]));
  const heading = NAMES[request.agent] + ' ' + wants(request);
  const respond = async (decision, more) => {
    if (!steady || busy) return;
    setBusy(true);
    const inside = card.current?.contains(document.activeElement), sent = await act('approval.respond', {id: request.id, decision, answers: {}, note: '', ...more});
    if (sent === undefined) setBusy(false); else { started.delete(request.id); if (inside) onDone(); }
  };
  // With nothing else in use, a keyboard can answer straight away.
  useEffect(() => { if (matchMedia('(hover: hover) and (pointer: fine)').matches && (!document.activeElement || document.activeElement === document.body)) card.current?.focus({preventScroll: true}); }, []);
  const Body = request.kind === 'question' && request.questions?.length ? Questions : Permission;
  return html`<section ref=${card} class=${cls('ask-card', !steady && 'settling')} data-agent=${request.agent} tabindex="-1" aria-label=${heading} aria-busy=${String(busy)}
      onKeyDown=${e => { if (e.key === 'Enter' && e.target === card.current && Body === Permission) { e.preventDefault(); if (!e.repeat) respond('once'); } }}>
    <header class="ask-head"><${Mark} agent=${request.agent}/><div class="grow" role="status"><h3>${heading}</h3>${task && html`<small class="truncate">${task.title}</small>`}</div>${of > 1 && html`<span class="muted tnum ask-count">1 of ${of}</span>`}</header>
    <${Body} request=${request} ready=${steady && !busy} busy=${busy} respond=${respond}/></section>`;
}

/** Scrolls when it is long, and says so: what is approved must never be hidden. */
function Whole({children, label}) {
  const box = useRef(), [open, setOpen] = useState(false), [more, setMore] = useState(false);
  useLayoutEffect(() => { const el = box.current, check = () => setMore(el.scrollHeight > el.clientHeight + 4); check(); const seen = new ResizeObserver(check); seen.observe(el); return () => seen.disconnect(); }, [children]);
  return html`<div class="ask-whole"><pre ref=${box} class=${cls('ask-code', open && 'open')} tabindex="0" aria-label=${label}><code>${children}</code></pre>
    ${(more || open) && html`<button type="button" class="ask-more" onClick=${() => setOpen(!open)}>${open ? 'Show less' : 'Show all'}</button>`}</div>`;
}
function Permission({request, ready, busy, respond}) {
  const {kind, title, detail, command, path, diff, outside, reason, canAlways} = request, name = NAMES[request.agent];
  const [note, setNote] = useState(null), plain = !command && !diff;
  return html`<div class="ask-body">
      ${reason && html`<p>${reason}</p>`}
      ${kind !== 'command' && kind !== 'edit' && title && html`<p class="ask-what">${title}</p>`}
      ${command && html`<${Whole} label="The command">${highlight(command, 'bash')}<//>`}
      ${path && (plain || basename(path) !== path) && html`<p class="mono ask-path">${path}</p>`}
      ${outside && html`<p class="ask-outside" role="note"><${Icon} name="warn" size="sm"/><span>Outside this project: <span class="mono">${outside}</span></span></p>`}
      ${diff && html`<div class="ask-diff"><${Diff} diff=${diff} path=${path} wrap maxLines=${200}/></div>`}
      ${detail && (plain && !path ? html`<${Whole} label="Details">${detail}<//>` : html`<p class="muted">${detail}</p>`)}
    </div>
    ${note === null ? html`<footer class="ask-foot">
        <button type="button" class="ask-link ask-instead" onClick=${() => setNote('')}>Tell ${name} what to do instead</button>
        <${Button} size="sm" kind="ghost" aria-disabled=${String(!ready)} onClick=${() => respond('deny')}>Deny<//>
        ${canAlways && html`<${Button} size="sm" class="ask-always" aria-disabled=${String(!ready)} onClick=${() => respond('always')}>Always in this chat<//>`}
        <${Button} size="sm" kind="primary" busy=${busy} aria-disabled=${String(!ready)} onClick=${() => respond('once')}>Allow once<kbd class="ask-key" aria-hidden="true">↵</kbd><//></footer>`
      : html`<form class="ask-foot instead" onSubmit=${e => { e.preventDefault(); if (note.trim()) respond('deny', {note: note.trim()}); }}>
        <input class="input" autofocus ref=${el => el && !el.dataset.seen && (el.dataset.seen = '1', el.focus())} value=${note} aria-label=${'What ' + name + ' should do instead'} placeholder="For example: use the test database" onInput=${e => setNote(e.target.value)} onKeyDown=${e => { if (e.key === 'Escape') { e.preventDefault(); setNote(null); } }}/>
        <${Button} size="sm" kind="ghost" onClick=${() => setNote(null)}>Back<//><${Button} size="sm" kind="primary" type="submit" busy=${busy} disabled=${!note.trim()}>Deny and send<//></form>`}`;
}

function Questions({request, ready, busy, respond}) {
  const all = request.questions, kept = started.get(request.id) || {page: 0, answers: {}};
  const [{page, answers}, setState] = useState(kept), q = all[page];
  const set = next => { started.set(request.id, next); setState(next); };
  const {chosen = [], text = ''} = answers[q.id] || {}, options = q.options || [], free = q.other || !options.length;
  const answer = patch => set({page, answers: {...answers, [q.id]: {chosen, text, ...patch}}});
  const values = id => { const a = answers[id] || {}; return [...(a.chosen || []), ...(a.text?.trim() ? [a.text.trim()] : [])]; };
  const last = page === all.length - 1, done = values(q.id).length > 0;
  const next = () => { if (!ready || !done) return; if (!last) set({page: page + 1, answers}); else respond('once', {answers: Object.fromEntries(all.map(x => [x.id, values(x.id)]))}); };
  const toggle = label => answer(q.multiple ? {chosen: chosen.includes(label) ? chosen.filter(x => x !== label) : [...chosen, label]} : {chosen: [label], text: ''});
  return html`<form class="ask-form" onSubmit=${e => { e.preventDefault(); next(); }}>
    <div class="ask-body" key=${q.id}>
      <fieldset class="ask-question"><legend>${q.question}${q.multiple && options.length > 0 && html`<small>Choose one or more</small>`}</legend>
        ${options.map(o => html`<label key=${o.label} class="ask-option"><input type=${q.multiple ? 'checkbox' : 'radio'} name=${request.id + q.id} checked=${chosen.includes(o.label)} onChange=${() => toggle(o.label)}/><span class="grow"><span>${o.label}</span>${o.description && html`<small>${o.description}</small>`}</span></label>`)}
        ${free && (q.secret ? html`<${Secret} value=${text} label=${q.header || q.question} onInput=${value => answer({text: value, ...(!q.multiple && {chosen: []})})}/>`
          : html`<input class="input" value=${text} aria-label=${options.length ? 'Another answer' : q.question} placeholder=${options.length ? 'Something else…' : 'Your answer'} onInput=${e => answer({text: e.target.value, ...(!q.multiple && e.target.value && {chosen: []})})}/>`)}
      </fieldset></div>
    <footer class="ask-foot">
      ${all.length > 1 && html`<span class="ask-instead muted tnum">Question ${page + 1} of ${all.length}</span>`}
      ${page > 0 ? html`<${Button} size="sm" kind="ghost" onClick=${() => set({page: page - 1, answers})}>Back<//>` : html`<${Button} size="sm" kind="ghost" aria-disabled=${String(!ready)} onClick=${() => respond('deny')}>Skip<//>`}
      <${Button} size="sm" kind="primary" type="submit" busy=${busy} disabled=${!done} aria-disabled=${String(!ready)}>${last ? all.length > 1 ? `Send ${plural(all.length, 'answer')}` : 'Answer' : 'Next'}<//></footer></form>`;
}
function Secret({value, label, onInput}) {
  const [shown, setShown] = useState(false);
  return html`<div class="ask-secret"><input class="input" type=${shown ? 'text' : 'password'} autocomplete="off" spellcheck=${false} value=${value} aria-label=${label} placeholder="Hidden while you type" onInput=${e => onInput(e.target.value)}/>
    <${IconButton} icon="eye" label=${shown ? 'Hide' : 'Show'} aria-pressed=${String(shown)} onClick=${() => setShown(!shown)}/></div>`;
}
