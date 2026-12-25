/* The open chat's name, where it works, and the side panels. */
import {html, useRef, useState} from '../../vendor/preact.js';
import {act, useStore} from '../store.js';
import {IconButton, Menu, MenuItem, MenuSep} from '../ui.js';
import {Icon} from '../icons.js';
import {withKeys} from './Shortcuts.js';
import {ATTENTION, deleteChat, newChat, renameChat, togglePanel, toggleSidebar} from './actions.js';

/** Click the name to change it. Enter or clicking away keeps it, Escape does not. */
function Title({id, title}) {
  const [draft, setDraft] = useState(null), done = useRef(false);
  const finish = keep => {
    if (done.current) return;
    done.current = true; const next = draft.trim(); setDraft(null);
    if (keep && next && next !== title) act('chat.rename', {id, title: next});
  };
  if (draft === null) return html`<h1><button type="button" class="truncate" title="Rename" onClick=${() => { done.current = false; setDraft(title); }}>${title}</button></h1>`;
  return html`<input class="title-input" aria-label="Chat name" value=${draft} ref=${el => { if (el && document.activeElement !== el) { el.focus(); el.select(); } }} onInput=${e => setDraft(e.target.value)} onBlur=${() => finish(true)}
    onKeyDown=${e => { if (e.key === 'Enter') finish(true); else if (e.key === 'Escape') { e.preventDefault(); finish(false); } }}/>`;
}

export function Topbar({wide}) {
  const s = useStore(({engine, ui}) => {
    const {thread} = engine, run = thread?.runs?.at(-1), project = thread ? engine.projects.find(p => p.key === thread.projectKey) : engine.project;
    return {
      id: thread?.id, title: thread?.title || 'New chat', project: project?.name, branch: project?.branch, folder: !!project, panel: ui.panel, hidden: ui.sidebarHidden, phoneControl: !!engine.phone?.enabled,
      team: run ? run.tasks.length ? `${run.tasks.filter(t => t.status === 'done').length}/${run.tasks.length}` : ' ' : '',
      elsewhere: engine.threads.some(t => t.id !== thread?.id && ATTENTION.includes(t.status)),
    };
  });
  const where = s.id && s.project && html`<span class="where truncate"><span class="truncate">${s.project}</span>${s.branch && html`<${Icon} name="branch" size="sm"/><span class="truncate">${s.branch}</span>`}</span>`;
  const views = [s.team && ['team', 'team', 'Team'], s.folder && ['changes', 'diff', 'Changes'], s.folder && ['files', 'folder', 'Files'], ['terminal', 'terminal', 'Terminal']].filter(Boolean);
  const stop = s.phoneControl && html`<button type="button" class="btn sm danger" onClick=${() => act('phone.stop')}><${Icon} name="phone" size="sm"/>Stop phone control</button>`;
  if (!wide) return html`<header class="topbar phone">
    <${IconButton} icon="menu" class="badge-host" label=${s.elsewhere ? 'Chats, one needs you' : 'Chats'} onClick=${() => toggleSidebar(false)}><${Icon} name="menu"/>${s.elsewhere && html`<i class="dot-badge"/>`}<//>
    <div class="topbar-title">${s.id && html`<h1 class="truncate">${s.title}</h1>${where}`}</div>${stop}
    <${Menu} label="More" align="end" button=${props => html`<button type="button" class="icon-btn" aria-label="More" title="More" ...${props}><${Icon} name="more"/></button>`}>${close => { const go = run => () => { close(); run(); }; return html`
      ${s.id && html`<${MenuItem} icon="compose" onClick=${go(() => newChat())}>New chat<//><${MenuSep}/>`}
      ${views.map(([name, icon, label]) => html`<${MenuItem} key=${name} icon=${icon} onClick=${go(() => togglePanel(name))}>${label}${name === 'team' && s.team.trim() && html`<span class="menu-note tnum">${s.team} done</span>`}<//>`)}
      ${s.id && html`<${MenuSep}/><${MenuItem} icon="edit" onClick=${go(() => renameChat(s))}>Rename chat<//><${MenuItem} icon="trash" danger onClick=${go(() => deleteChat(s))}>Delete chat<//>`}`; }}<//>
  </header>`;
  return html`<header class="topbar">
    ${s.hidden && html`<${IconButton} icon="sidebar" size="sm" class="badge-host" label=${withKeys('Show the sidebar', 'mod+b')} onClick=${() => toggleSidebar(true)}><${Icon} name="sidebar"/>${s.elsewhere && html`<i class="dot-badge"/>`}<//><${IconButton} icon="compose" size="sm" label="New chat" onClick=${() => newChat()}/>`}
    <div class="topbar-title">${s.id && html`<${Title} key=${s.id} id=${s.id} title=${s.title}/>`}${where}</div>
    ${stop}<div class="topbar-views" role="group" aria-label="Side panel">${views.map(([name, icon, label]) => name === 'team'
      ? html`<button key="team" type="button" class="chip team-chip" aria-pressed=${String(s.panel === name)} aria-label=${`Team, ${s.team.trim() ? s.team.replace('/', ' of ') + ' tasks done' : 'planning'}`} title="Team" onClick=${() => togglePanel(name)}><${Icon} name="team"/>${s.team.trim() ? html`<span class="tnum">${s.team}</span>` : 'Planning'}</button>`
      : html`<${IconButton} key=${name} icon=${icon} size="sm" label=${label} aria-pressed=${String(s.panel === name)} onClick=${() => togglePanel(name)}/>`)}</div>
  </header>`;
}
