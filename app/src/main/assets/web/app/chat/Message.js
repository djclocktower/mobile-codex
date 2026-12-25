/* One message of the conversation: what the user asked, or what an agent did and answered. */
import {html, memo, useLayoutEffect, useRef, useState} from '../../vendor/preact.js';
import {AGENTS, NAMES, act, connected, get, setUi} from '../store.js';
import {Icon, Mark} from '../icons.js';
import {Button, DiffStat, IconButton} from '../ui.js';
import {basename, clock, cls, dirname, duration, list, plural} from '../format.js';
import {FileStatus, Left, putBack, useUndo} from '../work.js';
import {CopyButton} from './Code.js';
import {Markdown} from './Markdown.js';
import {Attachments, Drawing} from './Media.js';
import {Elapsed, Steps, shortPath} from './Steps.js';
import {answerText, segments} from './rows.js';
import {setDraft} from './drafts.js';

const When = ({message}) => { const at = message.endedAt || message.createdAt, took = message.role === 'assistant' && message.endedAt && duration(message.endedAt - message.createdAt); return at ? html`<time class="tnum" datetime=${new Date(at).toISOString()} title=${new Date(at).toLocaleString()}>${clock(at)}${took && ' · ' + took}</time>` : null; };

/** Ask again with other words. The conversation up to here continues in a new chat; this one stays as it is. */
async function editMessage(message) {
  const {thread} = get().engine, at = thread.messages.findIndex(m => m.id === message.id), before = thread.messages[at - 1];
  const made = before ? await act('chat.fork', {id: thread.id, messageId: before.id}) : await act('chat.new', {projectKey: thread.projectKey});
  if (made) setDraft(before ? 'chat:' + made.id : 'new:' + (thread.projectKey || ''), {text: message.text, files: message.attachments || []});
}

export const UserMessage = memo(function UserMessage({message, crowd}) {
  const text = message.text || '', ref = useRef(), [long, setLong] = useState(false), [open, setOpen] = useState(false);
  useLayoutEffect(() => { const box = ref.current; if (box && !open) setLong(box.scrollHeight > box.clientHeight + 4); }, [text]);
  return html`<div class="user-message">
    ${message.attachments?.length > 0 && html`<${Attachments} items=${message.attachments}/>`}
    ${text && html`<div class="bubble">
      ${crowd && message.to?.length > 0 && html`<div class="bubble-to">To ${list(message.to.map(id => NAMES[id]))}</div>`}
      <div ref=${ref} class=${cls('bubble-text', !open && 'clamped', long && !open && 'faded')}>${text}</div>
      ${long && html`<button type="button" class="bubble-more" aria-expanded=${String(open)} onClick=${() => setOpen(!open)}>${open ? 'Show less' : 'Show all'}</button>`}</div>`}
    <div class="message-foot">${text && html`<${CopyButton} text=${text} label="Copy message"/><${IconButton} icon="edit" size="sm" label="Edit and ask again in a new chat" onClick=${() => editMessage(message)}/>`}<${When} message=${message}/></div></div>`;
});

/** The text, steps and pictures of an agent's message, without its name. */
export function Body({message}) {
  const live = message.status === 'streaming', all = segments(message);
  return all.map((part, i) => {
    const last = live && i === all.length - 1;
    return part.type === 'work' ? html`<${Steps} key=${part.key} parts=${part.parts} live=${last}/>` : part.type === 'image' ? html`<${Drawing} key=${part.key} part=${part.part}/>` : html`<${Markdown} key=${part.key} text=${part.part.text} streaming=${last}/>`;
  });
}
/** What an agent does this second, in one word. The step itself is shown where it happens. */
function doing(message) {
  const part = message.parts?.[message.parts.length - 1];
  return part?.type === 'text' ? 'Writing' : part?.type === 'step' && part.state === 'running' ? 'Working' : part?.type === 'image' && part.state === 'generating' ? 'Drawing' : 'Thinking';
}
export const Activity = ({label, since, waiting}) => html`<p class=${cls('activity', waiting && 'waiting')}>${waiting ? html`<${Icon} name="question" size="sm"/><span>Waiting for your answer</span>` : html`<span class="shimmer">${label}</span>`}${since > 0 && html`<${Elapsed} since=${since}/>`}</p>`;
export const Author = ({agent, working, note}) => html`<header class="author" data-agent=${agent}><${Mark} agent=${agent} working=${working}/><strong>${NAMES[agent] || agent}</strong>${note && html`<span>${note}</span>`}</header>`;

/** The files a turn changed, and the way back. */
export function Changed({checkpoint, team}) {
  const {files, undone, canUndo} = checkpoint, [open, setOpen] = useState(false), [busy, change] = useUndo(checkpoint, team ? 'the team' : 'this turn');
  if (!files?.length) return checkpoint.left?.length > 0 && html`<${Left} checkpoint=${checkpoint} class="changed only changed-note"/>`;
  const show = path => setUi({panel: 'changes', panelArg: {checkpoint: checkpoint.id, path}});
  return html`<section class=${cls('changed', undone && 'undone')} aria-label="Changed files">
    <div class="changed-head"><button type="button" class="changed-toggle" aria-expanded=${String(open)} onClick=${() => setOpen(!open)}><${Icon} name="right" size="sm"/><span>${undone ? plural(putBack(checkpoint), 'file') + ' put back' : plural(files.length, 'file') + ' changed'}</span>${!undone && html`<${DiffStat} ...${checkpoint}/>`}</button>
      <button type="button" class="text-btn changed-review" onClick=${() => show()}>Review</button>
      ${(canUndo || undone) && html`<button type="button" class="text-btn" disabled=${busy} onClick=${change}><${Icon} name=${undone ? 'redo' : 'undo'} size="sm"/>${undone ? 'Bring back' : 'Undo'}</button>`}</div>
    ${open && html`<ul>${files.map(file => { const path = shortPath(file.path), dir = dirname(path); return html`<li key=${file.path}><button type="button" onClick=${() => show(file.path)}><${FileStatus} status=${file.status}/><span class="step-path mono" title=${path}>${dir && html`<span class="truncate">${dir}/</span>`}<span>${basename(path)}</span></span><${DiffStat} ...${file}/></button></li>`; })}</ul>`}
    ${!canUndo && !undone && html`<p class="changed-note">Some of these files changed again later, so this turn can no longer be undone.</p>`}
    <${Left} checkpoint=${checkpoint} class="changed-note"/>
  </section>`;
}

/** Why it ended early. `last`: nothing came after it, so it also offers what to do now. */
function Ended({message, last}) {
  const {thread, agents} = get().engine, error = message.status === 'error', others = last ? connected({agents}).filter(id => id !== message.agent && AGENTS.includes(id)) : [];
  const asked = thread?.messages.slice(0, thread.messages.findIndex(m => m.id === message.id)).findLast(m => m.role === 'user');
  const say = (text, to, attachments = []) => act('chat.send', {threadId: thread.id, text, to: [to], attachments});
  return html`<div class=${cls('ended', error && 'error')} role=${last && error ? 'alert' : undefined}><${Icon} name=${error ? 'warn' : 'stop'} size="sm"/><div class="grow"><p>${message.error || (error ? `${NAMES[message.agent]} could not finish.` : 'Stopped before it was finished.')}</p>
    ${last && html`<div class="ended-actions">${error ? asked && html`<${Button} size="sm" icon="retry" onClick=${() => say(asked.text, message.agent, (asked.attachments || []).map(file => file.id))}>Try again<//>` : html`<${Button} size="sm" onClick=${() => say('Continue where you stopped.', message.agent)}>Continue<//>`}
      ${error && others.map(id => html`<${Button} key=${id} size="sm" onClick=${() => say(`${NAMES[message.agent]} could not finish this. Please take over.`, id)}><${Mark} agent=${id} size="sm" bare/>Ask ${NAMES[id]}<//>`)}</div>`}</div></div>`;
}

export const Reply = memo(function Reply({message, checkpoint, last, waiting}) {
  const live = message.status === 'streaming', text = !live && answerText(message);
  return html`<article class="reply" aria-label=${NAMES[message.agent]}><${Author} agent=${message.agent} working=${live && !waiting}/>
    <div class="reply-body"><${Body} message=${message}/></div>
    ${live && html`<${Activity} label=${doing(message)} since=${message.createdAt} waiting=${waiting}/>`}
    ${(message.status === 'error' || message.status === 'interrupted') && html`<${Ended} message=${message} last=${last}/>`}
    ${!live && checkpoint && html`<${Changed} checkpoint=${checkpoint} team=${message.phase === 'report'}/>`}
    ${!live && html`<div class="message-foot">${text && html`<${CopyButton} text=${text} label="Copy answer"/>`}<${IconButton} icon="fork" size="sm" label="Continue in a new chat from here" onClick=${() => act('chat.fork', {id: get().engine.thread.id, messageId: message.id})}/><${When} message=${message}/></div>`}</article>`;
});
