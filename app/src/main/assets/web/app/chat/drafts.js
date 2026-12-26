/* What the user is writing, for each chat. Kept in this window's storage, so it survives switching and restarts. */
import {useEffect, useReducer} from '../../vendor/preact.js';
import {call} from '../bridge.js';
import {get} from '../store.js';

const KEY = 'ensemble.drafts', EMPTY = {text: '', files: [], adding: []};
// `receipts`: results of native pickers that are already in a draft. Saved together with it, so a restart cannot add one twice.
const store = (() => { try { return {drafts: {}, receipts: [], ...JSON.parse(localStorage.getItem(KEY))}; } catch { return {drafts: {}, receipts: []}; } })();
const subscribers = new Set();
let timer = 0;

export const draftKey = (thread, project) => thread ? 'chat:' + thread.id : 'new:' + (project?.key || '');
/** The draft that is on screen. */
export const openDraft = () => { const {thread, project} = get().engine; return draftKey(thread, project); };
/** The name the engine uses for the same draft. Pickers and dropped files come back with it. */
export const nativeKey = (thread, project) => JSON.stringify([(thread ? thread.projectKey : project?.key) || '', thread?.id || 'new']);
export function fromNative(key) {
  try { const [project, id] = JSON.parse(key); return id === 'new' ? 'new:' + project : 'chat:' + id; } catch { return String(key || 'new:'); }
}

/** The files of every message that is not sent yet, except in the chat with this id. */
export const unsentFiles = except => [...new Set(Object.entries(store.drafts).flatMap(([key, draft]) => key === 'chat:' + except ? [] : draft.files.map(file => file.id)))];
export const getDraft = key => ({...EMPTY, ...store.drafts[key]});
export function setDraft(key, patch) {
  const next = {...getDraft(key), ...patch}, used = next.text || next.files.length || next.adding.length;
  delete store.drafts[key];
  if (used) store.drafts[key] = next;
  for (const fn of [...subscribers]) fn(key);
  clearTimeout(timer); timer = setTimeout(save, 250);
}
export function useDraft(key) {
  const [, redraw] = useReducer(n => n + 1, 0);
  useEffect(() => { const check = changed => changed === key && redraw(); subscribers.add(check); return () => subscribers.delete(check); }, [key]);
  return getDraft(key);
}
function save() {
  clearTimeout(timer); timer = 0;
  // Newest last: only the oldest forgotten drafts are dropped.
  const drafts = Object.fromEntries(Object.entries(store.drafts).filter(([, d]) => d.text || d.files.length).slice(-60).map(([key, {text, files}]) => [key, {text, files}]));
  localStorage.setItem(KEY, JSON.stringify({drafts, receipts: store.receipts}));
}
const flush = () => { if (timer) try { save(); } catch { /* storage is full or blocked: the draft lives until the window closes */ } };
addEventListener('pagehide', flush);
document.addEventListener('visibilitychange', () => document.hidden && flush());

/** Applies a native result once, saves, and only then tells the app it may forget it. */
export function takeReceipt(id, ack, apply) {
  if (id && store.receipts.includes(id)) return;
  apply();
  if (!id) return;
  store.receipts = [...store.receipts.slice(-30), id];
  try { save(); } catch { return; }
  call(ack, {receiptId: id}).catch(() => {});
}
