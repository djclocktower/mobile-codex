/* The project's files: a tree that loads folders when they open, search, and a reader. */
import {html, memo, useEffect, useLayoutEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {act, get, setUi, toast, useStore} from '../store.js';
import {call, on} from '../bridge.js';
import {Icon} from '../icons.js';
import {Button, Empty, IconButton, Menu, MenuItem, Segmented, useLayer, useWide} from '../ui.js';
import {basename, bytes, cls, dirname, plural} from '../format.js';
import {copyText, spans, tokenLines} from '../chat/Code.js';
import {Markdown} from '../chat/Markdown.js';

const PAGE = 300, MATCHES = 200;
/** Where the reader was, so switching tabs does not lose the place. One project at a time. */
let place = {project: null, open: new Set(), file: null, query: ''};

function mention(path) {
  dispatchEvent(new CustomEvent('ensemble:mention', {detail: {path}}));
  if (!matchMedia('(min-width: 1100px)').matches) setUi({panel: null, panelArg: null});
}

/* ---- Tree ---- */
const sorted = entries => [...entries].sort((a, b) => b.directory - a.directory || a.name.localeCompare(b.name, undefined, {numeric: true}));
function Tree({onOpen}) {
  const [open, setOpen] = useState(place.open), [folders, setFolders] = useState({}), [limits, setLimits] = useState({}), [active, setActive] = useState(null), box = useRef();
  const load = async path => {
    try { const {entries} = await call('files.list', {path}); setFolders(all => ({...all, [path]: {entries: sorted(entries)}})); }
    catch (error) { setFolders(all => all[path]?.entries && path ? {...all, [path]: undefined} : {...all, [path]: {error: error.message || 'This folder could not be read.'}}); }
  };
  useEffect(() => {
    load(''); for (const path of open) load(path);
    let timer; const off = on('files.changed', () => { clearTimeout(timer); timer = setTimeout(() => { load(''); for (const path of place.open) load(path); }, 300); });
    return () => { off(); clearTimeout(timer); };
  }, []);
  const toggle = (path, want = !open.has(path)) => {
    const next = new Set(open); if (want) { next.add(path); load(path); } else next.delete(path);
    place.open = next; setOpen(next);
  };
  const rows = [];
  const add = (path, depth) => {
    const folder = folders[path], limit = limits[path] || PAGE;
    if (!folder) { rows.push({key: path + '/…', depth, loading: true}); return; }
    if (folder.error) { rows.push({key: path + '/!', depth, error: folder.error, path}); return; }
    if (!folder.entries.length && depth) rows.push({key: path + '/0', depth, note: 'Empty folder'});
    for (const entry of folder.entries.slice(0, limit)) { rows.push({key: entry.path, depth, entry}); if (entry.directory && open.has(entry.path)) add(entry.path, depth + 1); }
    if (folder.entries.length > limit) rows.push({key: path + '/+', depth, more: folder.entries.length - limit, path, limit});
  };
  add('', 0);
  const items = rows.filter(r => r.entry), current = items.some(r => r.key === active) ? active : items[0]?.key;
  const keys = event => {
    const at = items.findIndex(r => r.key === event.target.dataset.path), {entry} = items[at] || {}; if (!entry) return;
    const go = key => [...box.current.querySelectorAll('.tree-row')].find(el => el.dataset.path === key)?.focus();
    const run = {
      ArrowDown: () => go(items[at + 1]?.key), ArrowUp: () => go(items[at - 1]?.key), Home: () => go(items[0].key), End: () => go(items.at(-1).key),
      ArrowRight: () => entry.directory && (open.has(entry.path) ? go(items[at + 1]?.key) : toggle(entry.path, true)),
      ArrowLeft: () => entry.directory && open.has(entry.path) ? toggle(entry.path, false) : go(items.find(r => r.key === dirname(entry.path))?.key),
    }[event.key];
    if (run) { event.preventDefault(); run(); }
  };
  if (folders['']?.error) return html`<${Empty} icon="warn" title="Could not read this project"><p>${folders[''].error}</p><${Button} size="sm" icon="retry" onClick=${() => load('')}>Try again<//><//>`;
  if (!folders['']) return html`<div class="panel-rows-skeleton" role="status" aria-label="Loading files">${[0, 1, 2, 3, 4].map(i => html`<i key=${i}/>`)}</div>`;
  if (!folders[''].entries.length) return html`<${Empty} icon="folder" title="This folder is empty"><p>Ask for something in the chat and the files appear here.</p><//>`;
  return html`<ul ref=${box} class="tree" role="tree" aria-label="Files" onKeyDown=${keys}>${rows.map(r => {
    const {entry} = r, indent = html`<span class="tree-indent" aria-hidden="true">${Array.from({length: r.depth}, (_, i) => html`<i key=${i}/>`)}</span>`;
    if (!entry) return html`<li key=${r.key} role="none" class="tree-note">${indent}${r.loading ? 'Loading…' : r.error || r.note || html`<button type="button" class="panel-link" onClick=${() => setLimits({...limits, [r.path]: r.limit + PAGE})}>Show ${Math.min(PAGE, r.more)} of ${r.more} more</button>`}</li>`;
    return html`<li key=${r.key} role="none" class="tree-item"><button type="button" class="tree-row" role="treeitem" aria-level=${r.depth + 1} aria-expanded=${entry.directory ? String(open.has(entry.path)) : undefined} data-path=${entry.path} title=${entry.path}
      tabindex=${r.key === current ? 0 : -1} onFocus=${() => setActive(r.key)} onClick=${() => entry.directory ? toggle(entry.path) : onOpen(entry.path, 0, entry.size)}>
      ${indent}${entry.directory ? html`<${Icon} name="right" size="sm"/>` : html`<${Icon} name="file" size="sm"/>`}<span class="truncate">${entry.name}</span></button>
      <${IconButton} icon="at" label=${`Mention ${entry.name} in chat`} size="sm" class="panel-reveal" onClick=${() => mention(entry.path)}/></li>`;
  })}</ul>`;
}

/* ---- Search ---- */
function Marked({text, query}) {
  const at = text.toLowerCase().indexOf(query.toLowerCase());
  if (at < 0) return text;
  return html`${text.slice(0, at)}<mark>${text.slice(at, at + query.length)}</mark>${text.slice(at + query.length)}`;
}
/** Starts a long line shortly before the match, so the match is on the screen. */
const cropped = (text, query) => { const line = text.trim(), at = line.toLowerCase().indexOf(query.toLowerCase()); return at > 40 ? '…' + line.slice(at - 24, at + 200) : line.slice(0, 240); };
function Search({query, onOpen}) {
  const [found, setFound] = useState(null);
  useEffect(() => {
    let current = true; setFound(before => before && {...before, stale: true});
    const timer = setTimeout(async () => {
      const [names, texts] = await Promise.allSettled([call('files.search', {query}), query.length > 1 ? call('files.grep', {query, ignore_case: true}) : {matches: []}]);
      if (!current) return;
      const files = new Map();
      for (const match of (texts.value?.matches || []).slice(0, MATCHES)) { if (!files.has(match.path)) files.set(match.path, []); files.get(match.path).push(match); }
      setFound({query, names: (names.value?.entries || []).filter(e => !e.directory).slice(0, MATCHES), files: [...files], count: texts.value?.matches?.length || 0, more: texts.value?.truncated || texts.value?.matches?.length > MATCHES, error: names.reason?.message || texts.reason?.message || ''});
    }, 220);
    return () => { current = false; clearTimeout(timer); };
  }, [query]);
  if (!found) return html`<div class="panel-rows-skeleton" role="status" aria-label="Searching">${[0, 1, 2].map(i => html`<i key=${i}/>`)}</div>`;
  if (!found.names.length && !found.files.length) return found.error ? html`<${Empty} icon="warn" title="The search did not work"><p>${found.error}</p><//>` : found.stale ? null : html`<${Empty} icon="search" title=${`Nothing found for “${found.query}”`}><p>File names and the text inside files were searched.</p><//>`;
  return html`<div class=${cls('files-found', found.stale && 'stale')} role="status" aria-busy=${String(!!found.stale)}>
    ${found.names.length > 0 && html`<h3>Files</h3><ul>${found.names.map(e => html`<li key=${e.path}><button type="button" class="file-link" title=${e.path} onClick=${() => onOpen(e.path, 0, e.size)}><${Icon} name="file" size="sm"/><span class="truncate"><span class="file-name"><${Marked} text=${e.name} query=${found.query}/></span> <span class="file-dir">${dirname(e.path)}</span></span></button></li>`)}</ul>`}
    ${found.files.length > 0 && html`<h3>Inside files<span class="hint">${found.more ? `First ${MATCHES} matches` : plural(found.count, 'match', 'matches')}</span></h3>${found.files.map(([path, matches]) => html`<section key=${path} class="files-found-file"><p class="truncate" title=${path}><span class="file-name">${basename(path)}</span> <span class="file-dir">${dirname(path)}</span></p>
      <ul>${matches.map(m => html`<li key=${m.line}><button type="button" class="files-found-line mono" onClick=${() => onOpen(path, m.line)}><span class="tnum">${m.line}</span><code class="truncate"><${Marked} text=${cropped(m.text, found.query)} query=${found.query}/></code></button></li>`)}</ul></section>`)}`}
  </div>`;
}

/* ---- Reader ---- */
const CHUNK = 200;
/** Two hundred lines that exist only near the screen, so a file of any length opens at once. */
const Lines = memo(function Lines({lines, from, mark, scroller}) {
  const box = useRef(), height = useRef(0), [near, setNear] = useState(from === 0 || (mark > from && mark <= from + CHUNK));
  useEffect(() => {
    const watch = new IntersectionObserver(([entry]) => { if (!entry.isIntersecting) height.current = entry.boundingClientRect.height; setNear(entry.isIntersecting); }, {root: scroller.current, rootMargin: '900px 0px'});
    watch.observe(box.current); return () => watch.disconnect();
  }, []);
  return html`<div ref=${box} class=${cls('code-lines', !near && 'away')} style=${{'--lines': lines.length, height: near || !height.current ? '' : height.current + 'px'}}>
    ${near && lines.map((tokens, i) => html`<div key=${i} class=${cls('code-line', from + i + 1 === mark && 'marked')}><span class="code-num" data-n=${from + i + 1}/><code>${tokens.length ? spans(tokens) : '\n'}</code></div>`)}</div>`;
});
function Source({path, content, line}) {
  const scroller = useRef(), [wrap, setWrap] = useState(false), lines = useMemo(() => tokenLines(content.replace(/\n$/, ''), path), [content, path]);
  const chunks = useMemo(() => Array.from({length: Math.ceil(lines.length / CHUNK)}, (_, i) => lines.slice(i * CHUNK, (i + 1) * CHUNK)), [lines]);
  const columns = useMemo(() => content.split('\n').reduce((most, text) => Math.max(most, text.length), 0), [content]);
  useLayoutEffect(() => {
    const box = scroller.current, at = box.querySelector('.marked');
    if (at) box.scrollTop += at.getBoundingClientRect().top - box.getBoundingClientRect().top - box.clientHeight / 3;
  }, []);
  return html`<div class=${cls('reader-source', wrap && 'wrap')}><div ref=${scroller} class="reader-scroll" tabindex="0" role="region" aria-label=${basename(path)}>
      <div class="reader-lines" style=${{'--columns': Math.min(columns, 2000), '--digits': String(lines.length).length}}>${chunks.map((part, i) => html`<${Lines} key=${i} lines=${part} from=${i * CHUNK} mark=${line || 0} scroller=${scroller}/>`)}</div></div>
    <${IconButton} icon="wrap" size="sm" class="reader-wrap" label=${wrap ? 'Do not wrap lines' : 'Wrap lines'} aria-pressed=${String(wrap)} onClick=${() => setWrap(!wrap)}/></div>`;
}
const IMAGE = /\.(png|jpe?g|webp|gif|bmp|svg|avif|heic|heif)$/i, MARKDOWN = /\.(md|markdown)$/i;
const BINARY = /\.(pdf|zip|gz|tar|7z|rar|jar|apk|aab|exe|dll|so|dylib|bin|class|o|a|woff2?|ttf|otf|eot|ico|mp[34]|m4a|mov|webm|wav|ogg|flac|docx?|xlsx?|pptx?|sqlite|db|keystore|psd|glb|stl)$/i, MAX = 1024 * 1024;

async function read({path, size}) {
  if (IMAGE.test(path)) { const image = await call('images.read', {path}); return {image: image.url || '/images/' + image.id}; }
  if (BINARY.test(path)) return {title: 'This file cannot be shown here', why: 'It is not a text file.' + (size ? ' Its size is ' + bytes(size) + '.' : '')};
  if (size > MAX) return {title: 'This file is too large to show here', why: `Its size is ${bytes(size)}. Files up to ${bytes(MAX)} open here.`};
  try { return {content: (await call('files.read', {path})).content}; }
  catch (error) {
    if (/UTF-8|text file/i.test(error.message)) return {title: 'This file cannot be shown here', why: 'It is not a text file.'};
    if (/size limit/i.test(error.message)) return {title: 'This file is too large to show here', why: `Files up to ${bytes(MAX)} open here.`};
    throw error;
  }
}
async function saveCopy(path) {
  const {project, thread} = get().engine;
  const file = await act('outputs.prepare', {path, workspaceKey: project?.key || '', expectedThreadId: thread?.id || ''});
  if (file) await act('attachments.export', {id: file.id, name: file.name});
}
function Reader({file, onBack}) {
  const {path, line} = file, [state, set] = useState(null), [view, setView] = useState(line ? 'source' : 'preview'), [again, retry] = useState(0), box = useRef();
  const markdown = MARKDOWN.test(path), folder = dirname(path);
  // Beside the chat, Escape belongs to whatever has the focus. Over the chat, back goes up one step at a time.
  useLayer(!useWide('(min-width: 1100px)'), onBack);
  // Take the focus from the list, never from the chat.
  useLayoutEffect(() => { const now = document.activeElement; if (now === document.body || now.closest('.panel')) box.current.focus({preventScroll: true}); }, []);
  useEffect(() => {
    let current = true;
    const load = () => read(file).then(next => current && set(before => before?.content !== undefined && before.content === next.content ? before : next), error => current && set({title: 'This file could not be opened', why: error.message, retry: true}));
    set(null); load();
    let timer; const off = on('files.changed', () => { clearTimeout(timer); timer = setTimeout(load, 300); });
    return () => { current = false; off(); clearTimeout(timer); };
  }, [path, again]);
  useEffect(() => { if (line) setView('source'); }, [file]);
  const copy = async (text, done) => { if (await copyText(text)) toast(done, {tone: 'success'}); };
  return html`<div ref=${box} class="reader" tabindex="-1" onKeyDown=${e => { if (e.key === 'Escape' && !e.defaultPrevented) { e.preventDefault(); onBack(); } }}><div class="reader-head"><${IconButton} icon="back" label="Back to files" onClick=${onBack}/>
      <span class="reader-name grow" title=${path}><b class="truncate">${basename(path)}</b>${folder && html`<span class="truncate">${folder}</span>`}</span>
      <${IconButton} icon="at" label="Mention in chat" onClick=${() => mention(path)}/>
      <${Menu} align="end" label="File" button=${props => html`<button type="button" class="icon-btn" aria-label="More" title="More" ...${props}><${Icon} name="more"/></button>`}>${close => html`
        <${MenuItem} icon="copy" onClick=${() => { close(); copy(path, 'Path copied'); }}>Copy path<//>
        ${state?.content !== undefined && html`<${MenuItem} icon="copy" onClick=${() => { close(); copy(state.content, 'Contents copied'); }}>Copy contents<//>`}
        <${MenuItem} icon="download" onClick=${() => { close(); saveCopy(path); }}>Save a copy<//>`}<//></div>
    ${markdown && state?.content !== undefined && html`<div class="panel-bar"><${Segmented} label="View" value=${view} onChange=${setView} options=${[{value: 'preview', label: 'Preview'}, {value: 'source', label: 'Source'}]}/></div>`}
    ${!state ? html`<div class="panel-lines-skeleton" role="status" aria-label="Opening"><i/><i/><i/><i/><i/></div>`
      : state.image ? html`<div class="reader-image"><img src=${state.image} alt=${basename(path)} onError=${() => set({title: 'This picture cannot be shown here', why: 'Save a copy to open it in another app.'})}/></div>`
      : state.content === undefined ? html`<${Empty} icon="file" title=${state.title}><p>${state.why}</p><div class="panel-actions">${state.retry && html`<${Button} size="sm" icon="retry" onClick=${() => retry(again + 1)}>Try again<//>`}<${Button} size="sm" icon="download" onClick=${() => saveCopy(path)}>Save a copy<//></div><//>`
      : !state.content ? html`<${Empty} icon="file" title="This file is empty"/>`
      : markdown && view === 'preview' ? html`<div class="panel-scroll reader-text"><${Markdown} text=${state.content}/></div>`
      : html`<${Source} key=${path + ':' + line} path=${path} content=${state.content} line=${line}/>`}</div>`;
}

let answered = null;
function Browser({project, arg}) {
  if (place.project !== project) place = {project, open: new Set(), file: null, query: ''};
  const [file, setFile] = useState(place.file), [query, setQuery] = useState(place.query), box = useRef(), before = useRef();
  const open = next => { if (next && !file) before.current = document.activeElement; place.file = next; setFile(next); };
  const back = () => { open(null); requestAnimationFrame(() => before.current?.isConnected && before.current.closest('.panel') && before.current.focus({preventScroll: true})); };
  useLayoutEffect(() => {
    if (!arg?.path || arg === answered) return;
    answered = arg; open({path: arg.path, line: arg.line || 0});
  }, [arg]);
  const search = value => { place.query = value; setQuery(value); }, term = query.trim(), show = (path, line, size) => open({path, line, size});
  // The list stays underneath, so going back finds it as it was.
  return html`${file && html`<${Reader} key=${file.path} file=${file} onBack=${back}/>`}<div class="files" hidden=${!!file}><div class="panel-bar"><label class="panel-search"><${Icon} name="search" size="sm"/><input ref=${box} type="search" value=${query} placeholder="Search names and contents" aria-label="Search files" autocomplete="off" autocapitalize="off" spellcheck=${false}
      onInput=${e => search(e.target.value)} onKeyDown=${e => { if (e.key === 'Escape' && query) { e.preventDefault(); search(''); } }}/>${query && html`<${IconButton} icon="close" label="Clear search" size="sm" onClick=${() => { search(''); box.current.focus(); }}/>`}</label></div>
    <div class="panel-scroll">${term ? html`<${Search} query=${term} onOpen=${show}/>` : html`<${Tree} onOpen=${show}/>`}</div></div>`;
}
export function Files({arg}) {
  const project = useStore(s => s.engine.project?.key || '');
  return html`<${Browser} key=${'p' + project} project=${project} arg=${arg}/>`;
}
