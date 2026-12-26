/* "@" in the composer: agents and project files. Trigger detection adapted from T3 Code (MIT). */
import {html, useEffect, useLayoutEffect, useRef, useState} from '../../vendor/preact.js';
import {call} from '../bridge.js';
import {AGENTS, NAMES} from '../store.js';
import {Icon, Mark} from '../icons.js';
import {useLayer} from '../ui.js';
import {basename, cls, dirname} from '../format.js';

const TOKEN = /(^|[\s(])@("[^"\n]+"|[^\s"@]+)/g;
const agentNamed = word => AGENTS.find(id => NAMES[id].toLowerCase() === word.toLowerCase());
const isPath = word => /[\\/]/.test(word) || /[^.]\.\w{1,8}$/.test(word);

/** Splits text into plain runs and mentions: [{text, at, agent?, file?}] */
export function tokens(text) {
  const out = []; let from = 0;
  for (const match of text.matchAll(TOKEN)) {
    const quoted = match[2][0] === '"', word = quoted ? match[2].slice(1, -1) : match[2].replace(/[.,;:!?)'’]+$/, '');
    const agent = quoted ? undefined : agentNamed(word), file = !agent && (quoted || isPath(word)) ? word : '';
    if (!agent && !file) continue;
    const at = match.index + match[1].length, end = at + 1 + (quoted ? match[2].length : word.length);
    if (at > from) out.push({text: text.slice(from, at), at: from});
    out.push({text: text.slice(at, end), at, agent, file}); from = end;
  }
  if (from < text.length) out.push({text: text.slice(from), at: from});
  return out;
}
/** The agents a message is only for. */
export const recipients = text => [...new Set(tokens(text).map(t => t.agent).filter(Boolean))];
/** "@Claude, fix it" is sent as "fix it" to Claude: the message shows who it went to. */
export function withoutAddress(text) {
  let rest = text.trim();
  for (let first; (first = tokens(rest)[0])?.agent && first.at === 0;) rest = rest.slice(first.text.length).replace(/^[\s,:]+/, '');
  return rest;
}
/** The other way round, to edit a message that was already queued. */
export const withAddress = (text, to = []) => to.filter(id => !recipients(text).includes(id)).map(id => '@' + NAMES[id] + ' ').join('') + text;
const picked = new Set();   // finished file mentions, so the menu does not open on them again
export function fileMention(path) { picked.add(path); return /[\s"]/.test(path) ? `@"${path}"` : '@' + path; }

/** The unfinished "@word" before the caret. */
export function trigger(text, caret) {
  const match = /(^|[\s(])@([^\s@"]*)$/.exec(text.slice(0, caret));
  if (!match || agentNamed(match[2]) || picked.has(match[2])) return null;
  return {start: match.index + match[1].length, end: caret, query: match[2]};
}
/** The whole mention that ends at the caret, so that one Backspace removes it. */
export const mentionBefore = (text, caret) => tokens(text).find(t => (t.agent || t.file) && t.at + t.text.length === caret);

export const mentionOf = row => row.agent ? '@' + NAMES[row.agent] : fileMention(row.path);

/** Replaces a range as if it was typed, which keeps undo working. */
export function insert(field, text, from, to) {
  field.focus({preventScroll: true}); field.setSelectionRange(from, to);
  if (document.execCommand(text ? 'insertText' : 'delete', false, text)) return;
  field.setRangeText(text, from, to, 'end'); field.dispatchEvent(new Event('input', {bubbles: true}));
}

/** Suggestions for the trigger. `rows` is what the arrow keys move through. */
export function useSuggestions(at, {agents, files}) {
  const [found, setFound] = useState({query: '', rows: [], state: 'idle'}), query = at?.query;
  useEffect(() => {
    if (!query || !files) { setFound({query: '', rows: [], state: 'idle'}); return; }
    let live = true;
    setFound(last => ({...last, state: 'loading'}));
    const timer = setTimeout(async () => {
      const needle = query.toLowerCase().replaceAll('\\', '/'), name = needle.split('/').filter(Boolean).pop() || needle;
      try {
        const {entries = []} = await call('files.search', {query: name});
        const rows = entries.filter(e => e.path.replaceAll('\\', '/').toLowerCase().includes(needle.replace(/\/$/, '')))
          .sort((a, b) => !a.name.toLowerCase().startsWith(name) - !b.name.toLowerCase().startsWith(name) || a.path.length - b.path.length).slice(0, 12);
        if (live) setFound({query, rows, state: rows.length ? 'idle' : 'none'});
      } catch (error) { if (live) setFound({query, rows: [], state: 'error', error: error.message}); }
    }, 110);
    return () => { live = false; clearTimeout(timer); };
  }, [query, files]);
  if (!at) return {rows: [], state: 'idle'};
  const who = agents.filter(id => NAMES[id].toLowerCase().startsWith(at.query.toLowerCase()));
  return {...found, rows: [...who.map(id => ({id: 'a-' + id, agent: id})),
    ...(query ? found.rows : []).map(e => ({id: 'f-' + e.path, name: e.name || basename(e.path), folder: dirname(e.path), directory: e.type === 'directory', path: e.type === 'directory' ? e.path + '/' : e.path}))]};
}
export function Suggestions({id, found, active, files, onPick, onClose}) {
  const list = useRef();
  useLayer(true, onClose);
  useLayoutEffect(() => { list.current.querySelector('.active')?.scrollIntoView({block: 'nearest'}); }, [active]);
  const note = found.state === 'none' ? 'No files match.' : found.state === 'error' ? found.error : !files ? 'Open a project to mention its files.' : !found.query && found.state === 'idle' ? 'Keep typing to find a file.' : '';
  return html`<div ref=${list} id=${id} class="mention-menu" role="listbox" aria-label="Agents and files" onMouseDown=${e => e.preventDefault()}>
    ${found.rows.map((row, i) => html`<div key=${row.id} id=${id + '-' + i} role="option" aria-selected=${String(i === active)} class=${cls('menu-item', i === active && 'active')} onClick=${() => onPick(row)}>
      ${row.agent ? html`<${Mark} agent=${row.agent} size="sm"/><span>${NAMES[row.agent]}</span><span class="mention-hint">only this agent answers</span>`
        : html`<${Icon} name=${row.directory ? 'folder' : 'file'} size="sm"/><span class="truncate">${row.name}</span><span class="mention-hint truncate">${row.folder}</span>`}</div>`)}
    ${note ? html`<p class="mention-note" role="status">${note}</p>` : found.state === 'loading' && !found.rows.some(r => !r.agent) && html`<p class="mention-note">Searching…</p>`}</div>`;
}
