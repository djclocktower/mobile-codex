/* The user's own command line in the project folder. The engine runs one command at a time, each in a new shell. */
import {html, memo, useEffect, useLayoutEffect, useReducer, useRef, useState} from '../../vendor/preact.js';
import {act, toast, useStore} from '../store.js';
import {call, on} from '../bridge.js';
import {Icon} from '../icons.js';
import {Button, Empty, IconButton, Menu, MenuItem, MenuLabel, useWide} from '../ui.js';
import {cls, duration} from '../format.js';
import {CopyButton} from '../chat/Code.js';

/* ---- Output: text with colour codes → blocks of lines of [class, text] ---- */
const BLOCK = 100, BLOCKS = 50;
const ESCAPE = /\x1b(?:\[([0-9;:?<=>]*)[ -/]*([@-~])|\][^\x07\x1b]*(?:\x07|\x1b\\)|[PX^_][^\x1b]*\x1b\\|[()*+].|[^[\]PX^_()*+])|[\x00-\x08\x0b\x0c\x0e-\x1a\x1c-\x1f\x7f]/g;
function restyle(style, codes) {
  const next = {...style}, list = codes.split(/[;:]/).map(Number);
  for (let i = 0; i < list.length; i++) {
    const n = list[i];
    if (!n) Object.assign(next, {fg: null, bold: false, dim: false, underline: false});
    else if (n === 1) next.bold = true; else if (n === 2) next.dim = true; else if (n === 22) next.bold = next.dim = false;
    else if (n === 4) next.underline = true; else if (n === 24) next.underline = false;
    else if (n >= 30 && n <= 37) next.fg = n - 30; else if (n >= 90 && n <= 97) next.fg = n - 82; else if (n === 39) next.fg = null;
    else if (n === 38 || n === 48) { if (list[i + 1] === 5) { if (n === 38) next.fg = list[i + 2] < 16 ? list[i + 2] : null; i += 2; } else if (list[i + 1] === 2) i += 4; }
  }
  return next;
}
const styled = s => cls(s.fg != null && 'ansi-' + s.fg, s.bold && 'bold', s.dim && 'dim', s.underline && 'underline');
/** One line. A carriage return starts it over, the way progress bars redraw themselves. */
function drawLine(raw, start) {
  let style = start, spans = [], at = 0;
  const add = text => { for (const [i, piece] of text.split('\r').entries()) { if (i && piece) spans = []; if (piece) spans.push([styled(style), piece]); } };
  for (const match of raw.matchAll(ESCAPE)) { add(raw.slice(at, match.index)); at = match.index + match[0].length; if (match[2] === 'm') style = restyle(style, match[1] || '0'); else if (match[2] === 'K' && raw[match.index - 1] === '\r') spans = []; }
  add(raw.slice(at));
  return {spans, style};
}
export function createOutput() { return {blocks: [{id: 0, lines: []}], open: '', style: {}, dropped: false}; }
export function appendOutput(out, text) {
  const pieces = (out.open + text).replace(/\r+\n/g, '\n').split('\n');
  out.open = pieces.pop();
  if (out.open.length > 20000) { pieces.push(out.open); out.open = ''; }
  const blocks = out.blocks.slice(); let last = {...blocks[blocks.length - 1]}; last.lines = last.lines.slice(); blocks[blocks.length - 1] = last;
  for (const raw of pieces) {
    if (last.lines.length === BLOCK) blocks.push(last = {id: last.id + 1, lines: []});
    const line = drawLine(raw, out.style); out.style = line.style; last.lines.push(line.spans);
  }
  if (blocks.length > BLOCKS) { blocks.splice(0, blocks.length - BLOCKS); out.dropped = true; }
  out.blocks = blocks;
}
const plain = entry => [...entry.out.blocks.flatMap(b => b.lines), drawLine(entry.out.open, entry.out.style).spans].map(line => line.map(([, text]) => text).join('')).join('\n').trimEnd();

/* ---- Session: lives as long as the window, so the transcript survives closing the panel ---- */
const HISTORY = 'ensemble.terminalHistory';
const saved = () => { try { return JSON.parse(localStorage.getItem(HISTORY)) || []; } catch { return []; } };
const session = {entries: [], id: '', revision: -1, running: false, stopping: false, starting: '', history: saved()};
const watchers = new Set();
const redraw = () => { for (const fn of watchers) fn(); };
const last = () => session.entries[session.entries.length - 1];
function begin(id, command) { session.entries = [...session.entries.slice(-29), {id, command, out: createOutput(), at: Date.now(), ended: 0, exitCode: null}]; }
function sync(state) {
  if (!state?.id || state.revision < session.revision && state.id === session.id) return;
  const fresh = state.id !== session.id;
  if (fresh) begin(state.id, session.starting);
  const entry = last();
  // After a gap, for example a reload, the engine's own copy of the output is the right one.
  if (entry && state.output != null && (fresh || state.revision > session.revision + 1)) { entry.out = createOutput(); appendOutput(entry.out, state.output); }
  if (entry && session.running && !state.running) entry.ended = Date.now();
  if (entry) entry.exitCode = state.running ? null : state.exitCode;
  Object.assign(session, {id: state.id, revision: state.revision, running: !!state.running, stopping: !!state.stopping});
  redraw();
}
on('terminal.state', sync);
on('terminal.output', data => {
  if (data.id !== session.id || data.revision <= session.revision) return;
  if (last()) appendOutput(last().out, data.text);
  session.revision = data.revision; redraw();
});
function remember(command) {
  if (command.startsWith(' ')) return;            // like a shell: a leading space keeps it out of the history
  session.history = [...session.history.filter(c => c !== command), command].slice(-60);
  try { localStorage.setItem(HISTORY, JSON.stringify(session.history)); } catch { /* private window */ }
}
async function run(command) {
  session.starting = command.trim();
  const state = await act('terminal.run', {command});
  if (state) { remember(command); sync(state); }
  return !!state;
}
async function answer(text, secret) {
  const result = await act('terminal.input', {id: session.id, text});
  if (!result) return false;
  if (result.ok === false) { toast(result.reason === 'input_queue_full' ? 'The command is busy. Try again in a moment.' : 'The command does not take input any more.', {tone: 'error'}); return false; }
  // The terminal does not repeat what is typed, so the transcript does.
  if (last()) appendOutput(last().out, (secret ? '••••' : text) + '\n');
  redraw(); return true;
}
const stop = () => session.running && !session.stopping && act('terminal.stop', {id: session.id}).then(sync);
function clear() { session.entries = session.running ? [{...last(), out: createOutput()}] : []; redraw(); }

const Block = memo(function Block({lines}) { return html`<div>${lines.map((line, i) => html`<div key=${i} class="term-line">${line.length ? line.map(([kind, text]) => kind ? html`<span class=${kind}>${text}</span>` : text) : '\n'}</div>`)}</div>`; });
function Entry({entry, live}) {
  const {out} = entry, open = drawLine(out.open, out.style).spans, failed = !live && entry.exitCode !== 0 && entry.exitCode != null;
  const note = [failed && (entry.exitCode < 0 || entry.exitCode > 128 ? 'Stopped' : 'Failed with code ' + entry.exitCode), entry.ended && duration(entry.ended - entry.at)].filter(Boolean).join(' · ');
  return html`<li class="term-entry"><div class="term-command">${live ? html`<span class="spinner"/>` : html`<span class=${cls('term-sign', failed && 'bad')} aria-hidden="true">$</span>`}<code class="grow">${entry.command || 'Earlier command'}</code>
      ${note && html`<span class=${cls('time', failed && 'bad')}>${note}</span>`}${!live && html`<${CopyButton} text=${() => plain(entry)} label="Copy output" class="panel-reveal"/>`}</div>
    ${out.dropped && html`<p class="hint">Only the last ${BLOCK * BLOCKS} lines are kept.</p>`}
    <div class="term-output">${out.blocks.map(b => html`<${Block} key=${b.id} lines=${b.lines}/>`)}${open.length > 0 && html`<${Block} lines=${[open]}/>`}</div></li>`;
}

export function Terminal() {
  const [, draw] = useReducer(n => n + 1, 0), [text, setText] = useState(''), [sending, setSending] = useState(false), [recall, setRecall] = useState(-1);
  const project = useStore(s => s.engine.project?.name), mouse = useWide('(hover: hover) and (pointer: fine)');
  const scroller = useRef(), input = useRef(), stuck = useRef(true), {entries, running, stopping} = session;
  useEffect(() => {
    let frame = 0; const later = () => { frame ||= requestAnimationFrame(() => { frame = 0; draw(); }); };
    watchers.add(later); call('terminal.state').then(sync, () => {});
    if (mouse) input.current?.focus({preventScroll: true});
    return () => { watchers.delete(later); cancelAnimationFrame(frame); };
  }, []);
  useLayoutEffect(() => { const box = scroller.current; if (box && stuck.current) box.scrollTop = box.scrollHeight; });
  // The keyboard of a phone makes the panel smaller: stay at the end.
  useEffect(() => { const watch = new ResizeObserver(() => { if (stuck.current) scroller.current.scrollTop = scroller.current.scrollHeight; }); watch.observe(scroller.current); return () => watch.disconnect(); }, []);
  const asks = running && entries.length ? drawLine(last().out.open, {}).spans.map(([, piece]) => piece).join('') : '', secret = /(password|passphrase|passcode|token|secret)[^:]*:\s*$/i.test(asks);
  const fill = value => { setText(value); requestAnimationFrame(() => { input.current?.focus(); input.current?.setSelectionRange(value.length, value.length); }); };
  const submit = async event => {
    event.preventDefault();
    if (sending || stopping || (!running && !text.trim())) return;
    setSending(true); stuck.current = true;
    if (await (running ? answer(text, secret) : run(text))) { setText(''); setRecall(-1); }
    setSending(false); input.current?.focus();
  };
  const keys = event => {
    const key = event.key.toLowerCase();
    if (event.ctrlKey && key === 'c' && running && !String(getSelection()) && input.current.selectionStart === input.current.selectionEnd) { event.preventDefault(); stop(); }
    else if (event.ctrlKey && key === 'l') { event.preventDefault(); clear(); }
    else if (!running && (event.key === 'ArrowUp' || event.key === 'ArrowDown') && session.history.length) {
      event.preventDefault();
      const next = Math.max(-1, Math.min(session.history.length - 1, recall + (event.key === 'ArrowUp' ? 1 : -1)));
      setRecall(next); fill(next < 0 ? '' : session.history[session.history.length - 1 - next]);
    }
  };
  const label = running ? 'Answer the running command' : 'Type a command';
  return html`<div ref=${scroller} class="panel-scroll term" onScroll=${e => { const box = e.currentTarget; stuck.current = box.scrollHeight - box.scrollTop - box.clientHeight < 40; }} onClick=${() => { if (mouse && !String(getSelection())) input.current.focus(); }}>
      ${entries.length ? html`<ol role="log" aria-label="Terminal">${entries.map(entry => html`<${Entry} key=${entry.id} entry=${entry} live=${running && entry === last()}/>`)}</ol>`
      : html`<${Empty} icon="terminal" title="Run your own commands"><p>They run in ${project || 'your chat folder'}. Each command starts in that folder again.</p><//>`}</div>
    <form class="term-form" onSubmit=${submit}>
      <span class="term-sign" aria-hidden="true">${running ? '>' : '$'}</span>
      <input ref=${input} type=${secret ? 'password' : 'text'} value=${text} placeholder=${label} aria-label=${label} autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck=${false} enterkeyhint="send" onInput=${e => { setText(e.target.value); setRecall(-1); }} onKeyDown=${keys}/>
      ${!running && session.history.length > 0 && html`<${Menu} align="end" label="Recent commands" button=${props => html`<button type="button" class="icon-btn" aria-label="Recent commands" title="Recent commands" ...${props}><${Icon} name="clock"/></button>`}>${close => html`<${MenuLabel}>Recent commands<//>${session.history.slice(-12).reverse().map(c => html`<${MenuItem} key=${c} onClick=${() => { close(); fill(c); }}><span class="mono truncate term-recent">${c}</span><//>`)}`}<//>`}
      ${entries.length > 0 && !running && html`<${IconButton} icon="trash" label="Clear" onClick=${clear}/>`}
      ${running && html`<${Button} size="sm" disabled=${stopping} onClick=${stop}>${stopping ? 'Stopping' : 'Stop'}<//>`}
      <${IconButton} type="submit" icon="send" class="send" label=${running ? 'Send answer' : 'Run'} disabled=${sending || stopping || (!running && !text.trim())}/>
    </form>`;
}
