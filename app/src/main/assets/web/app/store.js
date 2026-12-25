/* One store. `engine` is the last snapshot, patched by streaming deltas. `ui` is this window's own layout state. */
import {useEffect, useReducer, useRef} from '../vendor/preact.js';
import {call, on, start} from './bridge.js';

export const AGENTS = ['claude', 'codex', 'gemini'];
export const NAMES = {claude: 'Claude', codex: 'Codex', gemini: 'Gemini', local: 'Local', user: 'You', all: 'Everyone'};

/** Small choices of this window that survive a restart. */
export const saved = key => { try { return JSON.parse(localStorage.getItem('ensemble.' + key)); } catch { return null; } };
export const persist = (key, value) => { try { localStorage.setItem('ensemble.' + key, JSON.stringify(value)); } catch { /* private window */ } };

/** What a snapshot may leave out. */
const EMPTY = {recovery: null, github: {state: 'disconnected', login: '', code: '', error: '', oneClick: false, copy: null}, agents: {}, projects: [], project: null, threads: [], thread: null, draft: {members: [], access: 'ask'}, approvals: [], permissions: {}};
let state = {
  loaded: false,
  engine: EMPTY,
  ui: {
    sidebar: false,                              // drawer on a phone
    sidebarHidden: !!saved('sidebarHidden'),     // collapsed on a wide screen
    panel: null,                                 // null | 'team' | 'changes' | 'files' | 'terminal'
    panelArg: null,
    page: null,                                  // null | {name: 'settings' | 'connect', ...}
    palette: false,
    code: false,                                 // Code was chosen for a new chat before there is a project
    theme: saved('theme') || 'system',
    keyboard: false,
  },
};
const subscribers = new Set();
let queued = false;
const flush = () => { queued = false; for (const fn of [...subscribers]) fn(); };
function changed() {
  if (queued) return;
  queued = true;
  // Streaming can outrun the screen: draw at most once per frame. A hidden window has no frames.
  if (document.hidden) setTimeout(flush, 0); else requestAnimationFrame(flush);
}
export const get = () => state;
export function setUi(patch) {
  state = {...state, ui: {...state.ui, ...patch}};
  for (const key of ['theme', 'sidebarHidden']) if (key in patch) persist(key, patch[key]);
  if ('theme' in patch) applyTheme();
  flush(); // what the user does shows before their next key or click
}
function setEngine(engine) { state = {...state, loaded: true, engine}; changed(); }

function same(a, b) {
  if (Object.is(a, b)) return true;
  if (!a || !b || typeof a !== 'object' || typeof b !== 'object') return false;
  const keys = Object.keys(a);
  return keys.length === Object.keys(b).length && keys.every(key => Object.is(a[key], b[key]));
}
/** `const x = useStore(s => s.engine.thread)`. Redraws only when the selection changes (compared one level deep). */
export function useStore(select) {
  const [, redraw] = useReducer(n => n + 1, 0);
  const ref = useRef(); ref.current = {select, value: select(state)};
  useEffect(() => {
    const check = () => { const next = ref.current.select(state); if (!same(next, ref.current.value)) redraw(); };
    subscribers.add(check); check();
    return () => subscribers.delete(check);
  }, []);
  return ref.current.value;
}

/* Snapshots repeat everything. Reuse the objects that did not change, so memoized rows can skip redrawing. */
export function reconcile(before, after) {
  if (Object.is(before, after)) return before;
  if (Array.isArray(before) && Array.isArray(after)) {
    const byId = new Map(before.filter(row => row && row.id != null).map(row => [row.id, row]));
    const next = after.map((row, i) => reconcile(row && row.id != null && byId.has(row.id) ? byId.get(row.id) : before[i], row));
    return next.length === before.length && next.every((row, i) => row === before[i]) ? before : next;
  }
  if (before && after && typeof before === 'object' && typeof after === 'object' && !Array.isArray(before) && !Array.isArray(after)) {
    const next = {}; let equal = Object.keys(before).length === Object.keys(after).length;
    for (const key of Object.keys(after)) { next[key] = reconcile(before[key], after[key]); if (next[key] !== before[key]) equal = false; }
    return equal ? before : next;
  }
  return after;
}
export function patchPart(messages, {id, partId, delta}, field) {
  const at = messages.findIndex(m => m.id === id);
  if (at < 0) return messages;
  const message = messages[at], parts = message.parts || [], p = parts.findIndex(part => part.id === partId);
  const next = p < 0 ? [...parts, {id: partId, type: field === 'text' ? 'text' : 'step', kind: 'command', state: 'running', title: '', [field]: delta}]
    : parts.map((part, i) => i === p ? {...part, [field]: (part[field] || '') + delta} : part);
  const out = messages.slice(); out[at] = {...message, parts: next}; return out;
}
function delta(data, field) {
  const thread = state.engine.thread;
  if (!thread || data.threadId !== thread.id) return;
  const messages = patchPart(thread.messages, data, field);
  if (messages !== thread.messages) setEngine({...state.engine, thread: {...thread, messages}});
}
/** Older pages loaded by the reader are kept in front of the engine's recent page. */
function keepHistory(before, after) {
  if (!before || !after || before.id !== after.id || !before.older) return after;
  const first = after.messages[0]?.id, at = before.messages.findIndex(m => m.id === first);
  if (at <= 0) return after;
  return {...after, older: true, messages: [...before.messages.slice(0, at), ...after.messages], history: before.history};
}
/** What became of an older turn, which snapshots no longer repeat. */
export function patchCheckpoint(messages, checkpoint) {
  const at = messages.findIndex(m => m.checkpoint?.id === checkpoint.id);
  return at < 0 ? messages : messages.map((m, i) => i === at ? {...m, checkpoint: reconcile(m.checkpoint, checkpoint)} : m);
}
export async function loadOlder() {
  const thread = state.engine.thread;
  if (!thread?.history?.hasMore) return;
  const page = await call('chat.history', {beforeId: thread.history.beforeId});
  const now = state.engine.thread;
  if (now?.id !== thread.id) return;
  setEngine({...state.engine, thread: {...now, older: true, messages: [...page.messages, ...now.messages], history: {hasMore: page.hasMore, beforeId: page.beforeId}}});
}

let toastSeq = 0;
const toasts = new Set(); let toastList = [];
export const useToasts = () => { const [, redraw] = useReducer(n => n + 1, 0); useEffect(() => { toasts.add(redraw); return () => toasts.delete(redraw); }, []); return toastList; };
/** A short message. `action: {label, run}` adds one button. */
export function toast(message, {tone = 'info', action = null, ms = action ? 7000 : 3500} = {}) {
  const id = ++toastSeq;
  toastList = [...toastList.filter(t => t.message !== message).slice(-2), {id, message, tone, action}];
  for (const fn of toasts) fn();
  setTimeout(() => dismissToast(id), ms);
}
export function dismissToast(id) { toastList = toastList.filter(t => t.id !== id); for (const fn of toasts) fn(); }

/** Run an action and say what went wrong. Returns undefined on failure. */
export async function act(action, args) {
  try { return await call(action, args); }
  catch (error) { toast(error.message || 'That did not work. Try again.', {tone: 'error', ms: 6000}); return undefined; }
}

const dark = window.matchMedia?.('(prefers-color-scheme: dark)');
function applyTheme() {
  const theme = state.ui.theme === 'system' ? (dark?.matches ? 'dark' : 'light') : state.ui.theme;
  document.documentElement.dataset.theme = theme;
  try { window.Native?.postMessage(JSON.stringify({id: 'theme', action: 'ui.theme', args: {theme: state.ui.theme}})); } catch { /* not in the app */ }
}

/* The engine checks sign-ins after it starts. For someone who was here before, that is "one moment", not "not connected". */
let settling = new Set();
function settle(engine) {
  if (!state.loaded && (engine.threads.length || engine.projects.length)) {
    settling = new Set(AGENTS.filter(id => engine.agents[id]?.state === 'disconnected'));
    if (settling.size) setTimeout(() => { settling.clear(); call('state').then(receive, () => {}); }, 6000);
  }
  for (const id of settling) if (engine.agents[id]?.state !== 'disconnected') settling.delete(id);
  return settling.size ? {...engine, agents: Object.fromEntries(Object.entries(engine.agents).map(([id, agent]) => [id, settling.has(id) ? {...agent, state: 'unknown'} : agent]))} : engine;
}
const receive = next => setEngine(reconcile(state.engine, settle({...EMPTY, ...next, thread: keepHistory(state.engine.thread, next.thread) || null})));

export function boot() {
  dark?.addEventListener?.('change', applyTheme);
  on('state', receive);
  on('message.delta', data => delta(data, 'text'));
  on('step.delta', data => delta(data, 'output'));
  on('checkpoint.changed', ({threadId, checkpoint}) => {
    const thread = state.engine.thread;
    if (thread?.id === threadId) setEngine({...state.engine, thread: {...thread, messages: patchCheckpoint(thread.messages, checkpoint)}});
  });
  // The Connect screen shows for itself that an agent got connected.
  on('notice', data => (data.tone === 'success' && state.ui.page?.name === 'connect') || toast(data.message, {tone: data.tone || 'info'}));
  on('error', data => data?.message && toast(data.message, {tone: 'error', ms: 6000}));
  on('viewport', data => setUi({keyboard: !!data.keyboardVisible}));
  // Android says which one it is when it changes between light and dark.
  on('theme', data => { document.documentElement.dataset.theme = data.theme; });
  start();
  applyTheme();
  const first = () => call('state').then(receive, error => toast(error.message || 'Ensemble could not start.', {tone: 'error', action: {label: 'Try again', run: first}, ms: 600e3}));
  first();
}

/* Selections used in several places */
export const connected = engine => AGENTS.filter(id => engine.agents[id]?.state === 'connected');
/** Who the composer sends to: the open thread's setup, or the draft's. */
export const setup = engine => {
  const from = engine.thread || engine.draft || {};
  return {members: from.members || [], lead: from.lead || from.members?.[0], access: from.access || 'ask'};
};
