/* Projects with their chats. A column on a wide screen, a drawer on a phone. */
import {html, memo, useEffect, useLayoutEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {AGENTS, NAMES, connected, setUi, useStore} from '../store.js';
import {Button, IconButton, Menu, MenuItem, MenuLabel, Popover, Spinner, useLayer, useNow} from '../ui.js';
import {Icon, Logo, Mark} from '../icons.js';
import {ago, cls, resets} from '../format.js';
import {useUpdates} from '../settings/updates.js';
import {ATTENTION, NO_PROJECT, createProject, deleteChat, newChat, openChat, openPage, openSettings, pickProject, recent, removeProject, renameChat, renameProject, toggleSidebar} from './actions.js';
import {Keys, Shortcuts, useShortcuts} from './Shortcuts.js';

const read = key => { try { return JSON.parse(localStorage.getItem('ensemble.' + key)); } catch { return null; } };
const write = (key, value) => { try { localStorage.setItem('ensemble.' + key, JSON.stringify(value)); } catch { /* private window */ } };
const OPEN_GROUPS = 5, ROWS = 6;
const STATUS = {working: 'Working', approval: 'Needs you', unread: 'New reply', error: 'Stopped with an error'};

/** Projects in the order they were last used, each with its chats. Chats of a removed project count as having none. */
export function groups({threads, projects, project}) {
  const by = new Map(projects.map(p => [p.key, {...p, threads: []}])), loose = {key: '', name: NO_PROJECT, available: true, threads: []};
  for (const thread of recent(threads)) (by.get(thread.projectKey) || loose).threads.push(thread);
  const used = g => g.threads[0]?.updatedAt || (g.key === project?.key ? Infinity : 0);
  const all = [...by.values(), ...(loose.threads.length ? [loose] : [])];
  return all.sort((a, b) => used(a) === used(b) ? a.name.localeCompare(b.name) : used(b) - used(a));
}

/** Right click, or a long press on a touch screen. The tap that ends the press is not a click. */
function useHold(open) {
  const press = useRef({});
  const stop = () => clearTimeout(press.current.timer);
  useEffect(() => stop, []);
  return {
    onPointerDown: e => { stop(); press.current = {x: e.clientX, y: e.clientY}; if (e.pointerType === 'touch') press.current.timer = setTimeout(() => { press.current.held = true; open(); }, 450); },
    onPointerMove: e => { if (Math.hypot(e.clientX - press.current.x, e.clientY - press.current.y) > 8) stop(); },
    onPointerUp: stop, onPointerCancel: stop,
    onContextMenu: e => { e.preventDefault(); stop(); if (!press.current.held) open(); },
    onClickCapture: e => { if (press.current.held) { press.current = {}; e.preventDefault(); e.stopPropagation(); } },
  };
}

const Chat = memo(function Chat({thread, active, when}) {
  const [menu, setMenu] = useState(false), row = useRef(), more = useRef(), {id, title, members, status} = thread;
  const pick = run => () => { setMenu(false); run(thread); };
  return html`<li ref=${row} class=${cls('chat-row', status, menu && 'open')} ...${useHold(() => setMenu(true))}>
    <button type="button" class="chat-link" aria-current=${active ? 'page' : undefined} onClick=${() => openChat(id)}>
      <span class="truncate grow">${title || 'New chat'}</span>
      ${status !== 'approval' && html`<span class="chat-members">${members.map(m => html`<${Mark} key=${m} agent=${m} size="sm" bare/>`)}</span>`}
      <span class="chat-state">${status === 'working' ? html`<${Spinner}/>` : status === 'approval' ? html`<b>Needs you</b>` : status === 'error' ? html`<${Icon} name="warn" size="sm"/>` : status === 'unread' ? html`<i class="dot"/>` : when}</span>
      ${STATUS[status] && status !== 'approval' && status !== 'working' && html`<span class="sr-only">${STATUS[status]}</span>`}
    </button>
    <button type="button" ref=${more} class="icon-btn sm row-more" aria-label=${'Options for ' + title} title="Options" aria-haspopup="menu" aria-expanded=${String(menu)} onClick=${() => setMenu(true)}><${Icon} name="more"/></button>
    ${menu && html`<${Popover} anchor=${row} align="end" label=${title} onClose=${() => setMenu(false)}>
      <${MenuLabel}>${title}<//><${MenuItem} icon="edit" onClick=${pick(renameChat)}>Rename<//><${MenuItem} icon="trash" danger onClick=${pick(deleteChat)}>Delete<//><//>`}
  </li>`;
});

function Group({group, open, onToggle, current, now}) {
  const [all, setAll] = useState(false), [menu, setMenu] = useState(false), head = useRef(), {key, name, threads, available} = group;
  const hold = useHold(() => key && setMenu(true));
  const shown = all ? threads : threads.filter((t, i) => i < ROWS || t.id === current || ATTENTION.includes(t.status) || t.status === 'working');
  const rest = threads.length - shown.length, alert = !open && (threads.some(t => t.status === 'approval') ? 'approval' : threads.find(t => t.status !== 'idle')?.status);
  const pick = run => () => { setMenu(false); run(); };
  return html`<section class=${cls('group', menu && 'open')} aria-label=${name}>
    <div class="group-row" ref=${head} ...${hold}>
      <button type="button" class="group-head" aria-expanded=${String(open)} title=${group.path || undefined} onClick=${onToggle}>
        <${Icon} name="right" size="sm"/><span class="truncate">${name}</span>${!available && html`<small>Folder missing</small>`}
        ${alert && html`<span class=${cls('group-alert', alert)}>${alert === 'working' ? html`<${Spinner}/>` : html`<i class="dot"/>`}<span class="sr-only">${STATUS[alert]}</span></span>`}
      </button>
      ${key && html`<button type="button" class="icon-btn sm row-more" aria-label=${'Options for ' + name} title="Options" aria-haspopup="menu" aria-expanded=${String(menu)} onClick=${() => setMenu(true)}><${Icon} name="more"/></button>`}
      ${available && html`<${IconButton} icon="plus" size="sm" class="group-new" label=${key ? 'New chat in ' + name : 'New chat without a project'} onClick=${() => newChat(key)}/>`}
      ${menu && html`<${Popover} anchor=${head} align="end" label=${name} onClose=${() => setMenu(false)}>
        <${MenuLabel}>${name}<//>${available && html`<${MenuItem} icon="compose" onClick=${pick(() => newChat(key))}>New chat<//>`}
        <${MenuItem} icon="edit" onClick=${pick(() => renameProject(group))}>Rename<//><${MenuItem} icon="close" onClick=${pick(() => removeProject(group))}>Remove from list<//><//>`}
    </div>
    ${open && html`<ul>${shown.map(t => html`<${Chat} key=${t.id} thread=${t} active=${t.id === current} when=${ago(t.updatedAt, now)}/>`)}
      ${!threads.length && html`<li class="group-note">No chats yet</li>`}
      ${(rest > 0 || all && threads.length > ROWS) && html`<li><button type="button" class="group-note" onClick=${() => setAll(!all)}>${all ? 'Show less' : `Show ${rest} more`}</button></li>`}</ul>`}
  </section>`;
}

function Chats() {
  const engine = useStore(s => ({threads: s.engine.threads, projects: s.engine.projects, project: s.engine.project, current: s.engine.thread?.id}));
  const [toggled, setToggled] = useState(() => read('groups') || {}), now = useNow(true, 60e3);
  const rows = useMemo(() => groups(engine), [engine.threads, engine.projects, engine.project]);
  if (!rows.length) return html`<div class="side-list"><p class="side-empty">Your projects and chats appear here.</p></div>`;
  return html`<nav class="side-list" aria-label="Chats">${rows.map((group, i) => {
    const open = toggled[group.key] ?? (i < OPEN_GROUPS || group.threads.some(t => t.id === engine.current));
    return html`<${Group} key=${group.key} group=${group} open=${open} current=${engine.current} now=${now} onToggle=${() => { const next = {...toggled, [group.key]: !open}; setToggled(next); write('groups', next); }}/>`;
  })}</nav>`;
}

/** The limit that runs out first is the one worth knowing. */
const lowest = usage => [...usage || []].sort((a, b) => a.remaining - b.remaining)[0];
function Footer() {
  const engine = useStore(s => s.engine), ready = connected(engine), update = useUpdates();
  const shown = AGENTS.filter(id => ready.includes(id) || engine.agents[id]?.state === 'connecting');
  return html`<div class="side-foot">
    ${(update.available || update.ready) && html`<button type="button" class="side-row" onClick=${() => openSettings('about')}><${Icon} name="download"/><span class="grow truncate">Version ${update.candidate?.versionName} is ${update.ready ? 'ready to install' : 'available'}</span></button>`}
    <div class="side-agents">
      ${shown.length ? html`<button type="button" class="usage" aria-label="Agents and usage" onClick=${() => openSettings('agents')}>${shown.map(id => {
        const limit = lowest(engine.agents[id].usage), busy = !ready.includes(id);
        return html`<span key=${id} class=${cls('usage-item', limit?.remaining < 10 && 'low')} title=${busy ? `${NAMES[id]}: connecting` : limit ? `${NAMES[id]}: ${Math.round(limit.remaining)}% left (${[limit.label, resets(limit.resetsAt)].filter(Boolean).join(', ')})` : `${NAMES[id]}: connected`}>
          <${Mark} agent=${id} bare working=${busy}/>${limit && !busy && html`<span class="tnum">${Math.round(limit.remaining)}%</span>`}</span>`; })}</button>`
        : html`<${Button} size="sm" onClick=${() => openPage('connect')}>Connect an agent<//>`}
      <${IconButton} icon="settings" label="Settings" onClick=${() => openSettings()}/>
    </div>
  </div>`;
}

const MIN = 13, MAX = 28, widthOf = value => Math.min(MAX, Math.max(MIN, value));
/** Drag the edge, or focus it and use the arrow keys. Double-click goes back to the normal width. */
function Resizer() {
  const [width, setWidth] = useState(() => widthOf(read('sidebarWidth') || 17)), rem = () => parseFloat(getComputedStyle(document.documentElement).fontSize);
  useLayoutEffect(() => { document.documentElement.style.setProperty('--sidebar', width + 'rem'); }, [width]);
  const set = value => { const next = widthOf(value); setWidth(next); write('sidebarWidth', next); };
  return html`<div class="resizer" role="separator" aria-orientation="vertical" aria-label="Sidebar width" aria-valuemin=${MIN} aria-valuemax=${MAX} aria-valuenow=${Math.round(width)} tabindex="0"
    onDblClick=${() => set(17)} onKeyDown=${e => { if (e.key === 'ArrowLeft') set(width - 1); else if (e.key === 'ArrowRight') set(width + 1); }}
    onPointerDown=${e => { e.preventDefault(); e.currentTarget.setPointerCapture(e.pointerId); }}
    onPointerMove=${e => { if (e.currentTarget.hasPointerCapture(e.pointerId)) set(e.clientX / rem()); }}/>`;
}

/** Swipe left to close. The drawer follows the finger. */
function useSwipe(ref, on) {
  const drag = useRef(null);
  if (!on) return {};
  const end = () => {
    const at = drag.current, box = ref.current; drag.current = null; if (!at?.dx) return;
    box.style.transition = box.style.transform = '';
    if (at.dx < -64) setUi({sidebar: false});
  };
  return {
    onTouchStart: e => { drag.current = {x: e.touches[0].clientX, y: e.touches[0].clientY, dx: 0}; },
    onTouchMove: e => {
      const at = drag.current; if (!at || at.scrolls) return;
      const dx = e.touches[0].clientX - at.x, dy = e.touches[0].clientY - at.y;
      if (!at.dx && Math.abs(dy) > Math.abs(dx)) { at.scrolls = true; return; }
      if (Math.abs(dx) < 6 && !at.dx) return;
      at.dx = Math.min(0, dx); ref.current.style.transition = 'none'; ref.current.style.transform = `translateX(${at.dx}px)`;
    },
    onTouchEnd: end, onTouchCancel: end,
  };
}

/** "(2) Fix the build · Ensemble": how many chats wait for the user, in the window's title. */
function useTitle() {
  const s = useStore(({engine}) => ({title: engine.thread?.title || '', waiting: engine.threads.filter(t => ATTENTION.includes(t.status) && (t.id !== engine.thread?.id || t.status === 'approval')).length}));
  useEffect(() => { document.title = (s.waiting ? `(${s.waiting}) ` : '') + (s.title ? s.title + ' · ' : '') + 'Ensemble'; }, [s]);
}

export function Sidebar({wide, open}) {
  const ref = useRef(), hidden = useStore(s => s.ui.sidebarHidden), shortcuts = useStore(s => s.ui.page?.name === 'shortcuts'), drawer = !wide;
  useTitle(); useShortcuts();
  useLayer(drawer && open, () => setUi({sidebar: false}));
  const swipe = useSwipe(ref, drawer && open);
  useEffect(() => { if (!drawer || !open) return; const before = document.activeElement; ref.current.focus({preventScroll: true}); return () => { if (before?.isConnected && (document.activeElement === document.body || ref.current?.contains(document.activeElement))) before.focus({preventScroll: true}); }; }, [drawer, open]);
  return html`${shortcuts && html`<${Shortcuts}/>`}
    ${drawer && html`<div class=${cls('drawer-scrim', open && 'open')} onClick=${() => setUi({sidebar: false})}/>`}
    ${(drawer || !hidden) && html`<aside ref=${ref} class=${cls('sidebar', drawer && 'drawer', open && 'open')} aria-label="Sidebar" tabindex="-1" inert=${drawer && !open} ...${swipe}>
      <div class="side-head"><${Logo} size=${22}/><b class="grow">Ensemble</b>
        <${Menu} label="Add a project" align="end" button=${props => html`<button type="button" class="icon-btn sm" aria-label="Add a project" title="Add a project" ...${props}><${Icon} name="folderPlus"/></button>`}>${close => html`
          <${MenuItem} icon="folder" onClick=${() => { close(); pickProject(); }}>Open a folder<//><${MenuItem} icon="folderPlus" onClick=${() => { close(); createProject(); }}>New project<//>`}<//>
        ${wide && html`<${IconButton} icon="sidebar" size="sm" label="Hide the sidebar (Ctrl B)" onClick=${() => toggleSidebar(true)}/>`}</div>
      <div class="side-top">
        <button type="button" class="side-row" onClick=${() => newChat()}><${Icon} name="compose"/><span class="grow">New chat</span><${Keys} combo="mod+shift+o"/></button>
        <button type="button" class="side-row" onClick=${() => setUi({palette: true, sidebar: false})}><${Icon} name="search"/><span class="grow">Search</span><${Keys} combo="mod+k"/></button>
      </div>
      <${Chats}/><${Footer}/>
      ${wide && html`<${Resizer}/>`}
    </aside>`}`;
}
