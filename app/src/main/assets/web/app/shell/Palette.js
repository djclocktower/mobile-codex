/* Ctrl+K: every chat, project, action and setting by name. The idea and the ranking follow T3 Code's command palette (MIT). */
import {html, createPortal, useEffect, useLayoutEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {act, connected, get, setUi, useStore} from '../store.js';
import {IconButton, useLayer} from '../ui.js';
import {Icon, Mark} from '../icons.js';
import {ago, cls} from '../format.js';
import {FIND} from '../settings/pages.js';
import {createProject, newChat, openChat, openPage, openSettings, pickProject, recent, renameChat, togglePanel, toggleSidebar} from './actions.js';
import {Keys} from './Shortcuts.js';
import {rank} from './search.js';
import {pickRepo} from '../github/Repos.js';

function commands({engine, ui}) {
  const thread = engine.thread, folder = thread ? engine.projects.some(p => p.key === thread.projectKey) : engine.project, wide = matchMedia('(min-width: 900px)').matches;
  const themes = {system: ['device', 'Use the device theme'], light: ['sun', 'Use the light theme'], dark: ['moon', 'Use the dark theme']};
  return [
    {icon: 'compose', label: 'New chat', keys: 'mod+shift+o', run: () => newChat()},
    thread?.working && {icon: 'stop', label: 'Stop working', words: 'cancel interrupt', run: () => act('chat.stop', {threadId: thread.id})},
    {icon: 'fork', label: 'Open a GitHub repository', words: 'project add clone code connect', run: pickRepo},
    {icon: 'folder', label: 'Open a folder', words: 'project add', run: pickProject},
    {icon: 'folderPlus', label: 'New project', words: 'create folder', run: createProject},
    thread?.runs?.length && {icon: 'team', label: 'Show the team', words: 'tasks board progress', run: () => togglePanel('team')},
    folder && {icon: 'diff', label: 'Show changes', words: 'git diff commit', keys: 'mod+shift+d', run: () => togglePanel('changes')},
    folder && {icon: 'file', label: 'Show files', words: 'explorer browse', keys: 'mod+shift+e', run: () => togglePanel('files')},
    {icon: 'terminal', label: 'Show the terminal', words: 'shell command console', keys: 'mod+j', run: () => togglePanel('terminal')},
    thread && {icon: 'edit', label: 'Rename this chat', run: () => renameChat(thread)},
    connected(engine).length < 3 && {icon: 'plus', label: 'Connect an agent', words: 'sign in login account claude codex gemini', run: () => openPage('connect')},
    wide && {icon: 'sidebar', label: ui.sidebarHidden ? 'Show the sidebar' : 'Hide the sidebar', keys: 'mod+b', run: () => toggleSidebar(true)},
    ...Object.entries(themes).filter(([id]) => id !== ui.theme).map(([id, [icon, label]]) => ({icon, label, words: 'appearance colour color mode', run: () => setUi({theme: id})})),
    {icon: 'settings', label: 'Settings', keys: 'mod+,', run: () => openSettings()},
    engine.platform === 'pc' && {icon: 'bolt', label: 'Keyboard shortcuts', keys: 'mod+/', run: () => openPage('shortcuts')},
  ].filter(Boolean).map(item => ({...item, id: 'a:' + item.label}));
}
function results(query, state) {
  const {engine} = state, names = new Map(engine.projects.map(p => [p.key, p.name]));
  const chats = recent(engine.threads).map(t => ({id: 'c:' + t.id, marks: t.members, label: t.title || 'New chat', words: names.get(t.projectKey), hint: names.get(t.projectKey), note: ago(t.updatedAt), run: () => openChat(t.id)}));
  const projects = engine.projects.filter(p => p.available).map(p => ({id: 'p:' + p.key, icon: 'folder', label: p.name, words: p.path, hint: p.path, run: () => newChat(p.key)}));
  const settings = FIND.map(([label, page, at, words]) => ({id: 's:' + label, icon: 'settings', label, words, hint: 'Settings', run: () => openSettings(page, {at})}));
  const typed = query.trim();
  if (!typed) return [['Recent chats', chats.slice(0, 5)], ['Actions', commands(state)]].filter(([, rows]) => rows.length);
  const found = [['Chats', chats, 8], ['Projects', projects, 5], ['Actions', commands(state), 6], ['Settings', settings, 5]].map(([name, rows, max]) => [name, rank(typed, rows).slice(0, max)]).filter(([, rows]) => rows.length);
  // The group with the best match first, so Enter runs what was meant.
  const best = rank(typed, found.map(([, rows]) => rows[0]));
  return found.sort((a, b) => best.indexOf(a[1][0]) - best.indexOf(b[1][0]));
}

export function Palette() {
  const [query, setQuery] = useState(''), [at, setAt] = useState(0), box = useRef(), input = useRef(), pointer = useRef(false);
  // Follow the chats, not every word that streams into the open one.
  const deps = useStore(s => ({threads: s.engine.threads, projects: s.engine.projects}));
  const found = useMemo(() => results(query, get()), [query, deps]), rows = found.flatMap(([, items]) => items), active = rows[Math.min(at, rows.length - 1)];
  const close = () => setUi({palette: false});
  useLayer(true, close);
  useLayoutEffect(() => { const before = document.activeElement; input.current.focus(); return () => { if (before?.isConnected && document.activeElement === document.body) before.focus({preventScroll: true}); }; }, []);
  useEffect(() => { if (!pointer.current) box.current.querySelector('[aria-selected="true"]')?.scrollIntoView({block: 'nearest'}); }, [active?.id]);
  const run = item => { if (!item) return; close(); item.run(); };
  const keys = event => {
    const step = {ArrowDown: 1, ArrowUp: -1}[event.key];
    if (step && rows.length) { event.preventDefault(); pointer.current = false; setAt((Math.min(at, rows.length - 1) + step + rows.length) % rows.length); }
    else if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); run(active); }
    else if (event.key === 'Tab') event.preventDefault();
    else if (event.key.toLowerCase() === 'k' && (event.ctrlKey || event.metaKey)) { event.preventDefault(); close(); }
  };
  return createPortal(html`<div class="dialog-scrim palette-scrim" onClick=${e => e.target === e.currentTarget && close()}>
    <div class="palette" role="dialog" aria-modal="true" aria-label="Search" onKeyDown=${keys}>
      <div class="palette-head"><${Icon} name="search"/><input ref=${input} role="combobox" aria-expanded="true" aria-controls="palette-list" aria-activedescendant=${active ? 'item-' + active.id : undefined} aria-label="Search chats, projects and settings" placeholder="Search chats, projects and settings" autocomplete="off" spellcheck=${false} enterkeyhint="go" value=${query} onInput=${e => { setQuery(e.target.value); setAt(0); pointer.current = false; box.current.scrollTop = 0; }}/>
        <${IconButton} icon="close" size="sm" label="Close" onClick=${close}/></div>
      <div class="palette-list" id="palette-list" role="listbox" aria-label="Results" ref=${box}>
        ${found.map(([name, items]) => html`<div key=${name} role="group" aria-label=${name}><div class="menu-label">${name}</div>${items.map(item => html`<div key=${item.id} id=${'item-' + item.id} role="option" aria-selected=${String(item === active)} class=${cls('palette-item', item === active && 'active')} onClick=${() => run(item)} onPointerMove=${() => { if (item !== active) { pointer.current = true; setAt(rows.indexOf(item)); } }}>
          ${item.icon ? html`<${Icon} name=${item.icon}/>` : html`<${Mark} agent=${item.marks[0]} size="sm" bare/>`}<span class="truncate palette-label">${item.label}</span>${item.hint && html`<span class="truncate palette-hint">${item.hint}</span>`}
          ${item.note && html`<span class="palette-note">${item.note}</span>`}${item.keys && html`<${Keys} combo=${item.keys}/>`}</div>`)}</div>`)}
        ${!rows.length && html`<p class="palette-none">Nothing matches “${query.trim()}”.</p>`}
      </div>
    </div></div>`, document.body);
}
