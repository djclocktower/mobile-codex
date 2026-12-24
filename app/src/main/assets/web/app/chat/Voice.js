/* Dictation through the phone's own speech recognition. A computer has none of this, so nothing is shown there. */
import {html, useEffect, useReducer} from '../../vendor/preact.js';
import {call, on} from '../bridge.js';
import {act, toast} from '../store.js';
import {Icon} from '../icons.js';
import {IconButton, useNow} from '../ui.js';
import {fromNative, getDraft, nativeKey, setDraft, takeReceipt} from './drafts.js';

const IDLE = {phase: 'idle', partial: '', level: 0, elapsedMs: 0};
let now = IDLE, since = 0, asked = false;
const subscribers = new Set();
function set(next) {
  now = {...IDLE, ...next}; since = Date.now() - (now.elapsedMs || 0);
  for (const fn of subscribers) fn();
}
/** What was said goes where the caret was; if the text changed meanwhile, to the end. */
export function merge(current, {text, original, start, end}) {
  if (!text) return current;
  if (current !== original) return current + (!current || /\s$/.test(current) ? '' : '\n') + text;
  const from = Math.min(current.length, start ?? current.length), to = Math.max(from, Math.min(current.length, end ?? from));
  const gap = from && !/\s$/.test(current.slice(0, from)) ? ' ' : '';
  return current.slice(0, from) + gap + text + current.slice(to);
}
async function recover() {
  let result; try { result = await call('voice.recover'); } catch { return; }   // the phone keeps the result until the next time
  if (result.dictation) set(result.dictation);
  for (const receipt of result.receipts || []) takeReceipt(receipt.receiptId, 'voice.ack', () => {
    const key = fromNative(receipt.scope); setDraft(key, {text: merge(getDraft(key).text, receipt)});
    if (receipt.error) toast(receipt.error, {tone: 'error', ms: 6000});
  });
}
on('voice.state', data => { set(data); if (now.phase === 'idle') recover(); });
on('voice.changed', () => asked && recover());

export function useVoice(available) {
  const [, redraw] = useReducer(n => n + 1, 0);
  useEffect(() => {
    if (!available) return;
    subscribers.add(redraw);
    if (!asked) { asked = true; recover(); }
    return () => subscribers.delete(redraw);
  }, [available]);
  return available ? now : IDLE;
}
export const startVoice = (field, thread, project) => act('voice.start', {scope: nativeKey(thread, project), original: field.value, start: field.selectionStart, end: field.selectionEnd});

const WORDS = {permission: 'Allow the microphone to continue', starting: 'Starting…', listening: 'Listening', transcribing: 'Writing it down…'};
export function Dictation({voice}) {
  const time = Math.max(0, Math.floor((useNow(voice.phase === 'listening', 500) - since) / 1000));
  return html`<div class="dictation"><${IconButton} icon="close" label="Cancel dictation" onClick=${() => act('voice.cancel')}/>
    <span class="voice-level" aria-hidden="true">${[.55, 1, .7, .9, .5].map((k, i) => html`<i key=${i} style=${{transform: `scaleY(${.18 + .82 * Math.min(1, voice.level * k * 1.3)})`}}/>`)}</span>
    <span class="grow truncate" role="status">${WORDS[voice.phase] || ''}</span>
    ${voice.phase === 'listening' && html`<span class="tnum muted">${Math.floor(time / 60)}:${String(time % 60).padStart(2, '0')}</span>`}
    <button type="button" class="send-btn" aria-label="Finish dictation" title="Finish dictation" disabled=${voice.phase !== 'listening'} onClick=${() => act('voice.stop')}><${Icon} name="check"/></button></div>`;
}
