/* The conversation. It follows the newest line until the reader scrolls away. */
import {html, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {NAMES, loadOlder, useStore} from '../store.js';
import {Icon} from '../icons.js';
import {Button, Skeleton} from '../ui.js';
import {Activity, Author, Reply, UserMessage} from './Message.js';
import {TeamRun} from './TeamRun.js';
import {cls} from '../format.js';
import {buildRows} from './rows.js';

const NEAR = 40; // px from the end that count as being there
const places = new Map(); // chat id → where the reader left it
const distance = box => box.scrollHeight - box.scrollTop - box.clientHeight;
const rowTop = (box, el) => el.getBoundingClientRect().top - box.getBoundingClientRect().top;
/** The first message on the screen and how far it is from the top edge. */
function anchorOf(box) {
  for (const el of box.querySelectorAll('[data-row]')) if (el.getBoundingClientRect().bottom > box.getBoundingClientRect().top + 1) return {el, key: el.dataset.row, top: rowTop(box, el)};
  return null;
}

/**
 * Follow mode, adapted from T3 Code (MIT): only the reader's own scrolling or opening something leaves it,
 * and only coming back to the end returns to it.
 */
function useFollow(id, firstKey) {
  const box = useRef(), inner = useRef(), following = useRef(true), last = useRef(0), [away, setAway] = useState(false);
  const toEnd = useCallback(smooth => { const el = box.current; following.current = true; setAway(false); el.scrollTo({top: el.scrollHeight, behavior: smooth && !matchMedia('(prefers-reduced-motion: reduce)').matches && distance(el) < 4000 ? 'smooth' : 'instant'}); }, []);
  const measure = useCallback(() => { const el = box.current; if (el) setAway(!following.current && distance(el) > 120); }, []);
  const onScroll = useCallback(() => {
    const el = box.current, top = el.scrollTop, gap = distance(el);
    if (gap <= 2 || (top > last.current && gap <= NEAR)) following.current = true; else if (top < last.current - 1) following.current = false;
    last.current = top; measure();
  }, []);
  // Something was opened: keep it where the reader's eyes are.
  const onClick = useCallback(event => { if (event.target.closest?.('[aria-expanded]')) { following.current = false; requestAnimationFrame(() => requestAnimationFrame(onScrollEnd)); } }, []);
  const onScrollEnd = () => { const el = box.current; if (el && distance(el) <= 2) following.current = true; measure(); };

  useLayoutEffect(() => {
    const el = box.current, place = places.get(id), row = place && [...el.querySelectorAll('[data-row]')].find(node => node.dataset.row === place.key);
    if (row) { following.current = false; el.scrollTop += rowTop(el, row) - place.top; } else el.scrollTop = el.scrollHeight;
    last.current = el.scrollTop; measure();
    const observer = new ResizeObserver(() => { if (following.current) { el.scrollTop = el.scrollHeight; last.current = el.scrollTop; } measure(); });
    observer.observe(el); observer.observe(inner.current);
    return () => { observer.disconnect(); const anchor = !following.current && anchorOf(el); if (anchor) places.set(id, {key: anchor.key, top: anchor.top}); else places.delete(id); };
  }, [id]);

  // Older messages were put in front: the row the reader looks at stays put. Its place is read before the page changes.
  const first = useRef(firstKey), held = useRef(null);
  if (first.current !== firstKey && box.current && !held.current) held.current = anchorOf(box.current);
  useLayoutEffect(() => {
    const anchor = held.current, el = box.current; first.current = firstKey; held.current = null;
    if (anchor?.el.isConnected && !following.current) { el.scrollTop += rowTop(el, anchor.el) - anchor.top; last.current = el.scrollTop; }
  }, [firstKey]);
  return {box, inner, away, toEnd, onScroll, onClick, following};
}

function Older({box}) {
  const ref = useRef(), [state, setState] = useState('idle'), busy = useRef(false);
  const load = async () => {
    if (busy.current) return;
    busy.current = true; setState('loading');
    try { await loadOlder(); setState('idle'); } catch { setState('failed'); }
    busy.current = false;
  };
  useEffect(() => {
    if (state !== 'idle') return;
    const observer = new IntersectionObserver(entries => entries.some(entry => entry.isIntersecting) && load(), {root: box.current, rootMargin: '600px 0px 0px'});
    observer.observe(ref.current); return () => observer.disconnect();
  }, [state]);
  return html`<div ref=${ref} class="older" aria-busy=${String(state === 'loading')}>${state === 'failed' ? html`<${Button} size="sm" kind="ghost" icon="retry" onClick=${load}>Load earlier messages<//>` : html`<${Skeleton} label="Loading earlier messages" lines=${3}/>`}</div>`;
}

function Row({row, last, crowd, waiting}) {
  switch (row.kind) {
    case 'user': return html`<${UserMessage} message=${row.message} crowd=${crowd}/>`;
    case 'system': return html`<p class="system-message">${row.message.text}</p>`;
    case 'team': return html`<${TeamRun} run=${row.run} messages=${row.messages} reported=${row.reported} waiting=${row.run.endedAt ? '' : waiting}/>`;
    case 'starting': return html`<article class="reply"><${Author} agent=${row.agent} working/><${Activity} label="Getting started"/></article>`;
    default: return html`<${Reply} message=${row.message} checkpoint=${row.checkpoint} last=${last} waiting=${row.message.status === 'streaming' && waiting.split(' ').some(word => word.startsWith(row.message.agent + ':'))}/>`;
  }
}

function Conversation({id}) {
  const thread = useStore(({engine: {thread: t, approvals}}) => t?.id === id ? {messages: t.messages, runs: t.runs, working: t.working, lead: t.lead, members: t.members, more: !!t.history?.hasMore, waiting: approvals.filter(a => a.threadId === id).map(a => a.agent + ':' + (a.taskId || '')).join(' ')} : null);
  const kept = useRef(thread); if (thread) kept.current = thread; // the chat is being closed: keep the last picture
  const {messages, runs, working, lead, members, more, waiting} = kept.current;
  const rows = useMemo(() => buildRows({messages, runs, working, lead, members}), [messages, runs, working, lead, members]);
  const {box, inner, away, toEnd, onScroll, onClick} = useFollow(id, rows[0]?.key);

  // Sending something always shows it.
  const asked = messages.findLast(message => message.role === 'user')?.id, sent = useRef(asked);
  useLayoutEffect(() => { if (sent.current !== asked && messages[messages.length - 1]?.createdAt > Date.now() - 60e3) toEnd(); sent.current = asked; }, [asked]);

  const ending = messages.findLast(message => message.role === 'assistant'), names = [...new Set(messages.filter(message => message.status === 'streaming').map(message => NAMES[message.agent]))];
  const wasWorking = useRef(working); useEffect(() => { wasWorking.current = working; }, [working]);
  const status = waiting ? 'An answer from you is needed' : working ? (names.length > 1 ? 'The team is working' : (names[0] || NAMES[lead] || 'The agent') + ' is working') : wasWorking.current && ending ? (ending.status === 'complete' ? NAMES[ending.agent] + ' is done' : NAMES[ending.agent] + ' stopped') : '';
  return html`<div class="timeline-wrap"><div ref=${box} class="timeline" tabindex="0" role="region" aria-label="Conversation" onScroll=${onScroll} onClickCapture=${onClick}>
    <div ref=${inner} class="timeline-inner">${more && html`<${Older} box=${box}/>`}
      ${rows.map((row, i) => html`<div key=${row.key} data-row=${row.key} class=${cls('tl-row', row.kind === 'user' && 'asked', row.kind === 'reply' && 'answered')}><${Row} row=${row} last=${i === rows.length - 1 && !working} crowd=${members.length > 1} waiting=${waiting}/></div>`)}</div></div>
    ${away && html`<button type="button" class="jump" onClick=${() => toEnd(true)}><${Icon} name="down" size="sm"/>Jump to latest</button>`}
    <div class="sr-only" role="status">${status}</div></div>`;
}
export function Timeline() {
  const id = useStore(s => s.engine.thread?.id);
  return id ? html`<${Conversation} key=${id} id=${id}/>` : null;
}
