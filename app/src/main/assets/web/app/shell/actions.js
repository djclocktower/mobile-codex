/* What the sidebar, the top bar, the palette and the shortcuts can all do. */
import {act, get, setUi} from '../store.js';
import {ask, DOCKED} from '../ui.js';
import {unsentFiles} from '../chat/drafts.js';

export const ATTENTION = ['approval', 'unread', 'error'];
export const NO_PROJECT = 'No project';

export const openPage = (name, more) => setUi({page: {name, ...more}, palette: false, sidebar: false});
export const openSettings = (page, more) => openPage('settings', {page, ...more});
export function togglePanel(panel) { const {ui} = get(); setUi({panel: ui.panel === panel ? null : panel, panelArg: null, sidebar: false}); }
export function toggleSidebar(wide) { const {ui} = get(); setUi(wide ? {sidebarHidden: !ui.sidebarHidden} : {sidebar: !ui.sidebar}); }

export function newChat(projectKey = get().engine.project?.key || '') {
  setUi({sidebar: false, page: null, code: !!projectKey});
  return act('chat.new', {projectKey});
}
/** Whatever covers the chat goes away; a panel beside it stays. */
export function openChat(id) { setUi({sidebar: false, page: null, palette: false, ...!matchMedia(DOCKED).matches && {panel: null}}); return act('chat.open', {id}); }
/** Steps through the chats in the order of their last change. */
export function stepChat(by) {
  const {engine} = get(), rows = recent(engine.threads);
  const next = rows[rows.findIndex(t => t.id === engine.thread?.id) + by];
  if (next) openChat(next.id);
}
export const recent = threads => [...threads].sort((a, b) => b.updatedAt - a.updatedAt);

export async function renameChat({id, title}) {
  const next = await ask({title: 'Rename chat', input: 'Chat name', value: title, confirm: 'Rename'});
  if (next && next !== title) act('chat.rename', {id, title: next});
}
export async function deleteChat({id, title}) {
  if (!await ask({title: 'Delete this chat?', message: `“${title}” will be gone for good. Files in your project stay as they are.`, confirm: 'Delete', danger: true})) return;
  const keep = unsentFiles(id); act('chat.delete', {id, ...(keep.length > 0 && {keep})});
}

/* Each resolves to true when a project was opened. */
export async function pickProject() {
  setUi({sidebar: false});
  const result = await act('project.pick');
  return !!result && !result.cancelled;
}
export async function createProject() {
  const name = await ask({title: 'New project', message: 'A new, empty folder for your agents to work in.', input: 'Project name', confirm: 'Create'});
  if (!name) return false;
  setUi({sidebar: false});
  return !!await act('project.create', {name});
}
export async function renameProject({key, name}) {
  const next = await ask({title: 'Rename project', message: 'Only the name shown here changes. The folder keeps its name.', input: 'Project name', value: name, confirm: 'Rename'});
  if (next && next !== name) act('project.rename', {key, name: next});
}
export async function removeProject({key, name}) {
  if (await ask({title: `Remove ${name}?`, message: 'It disappears from this list. The folder and its files stay on this device.', confirm: 'Remove', danger: true})) act('project.remove', {key});
}
/** A web page, in the user's own browser. */
export const openLink = url => act('ui.openLink', {url});
