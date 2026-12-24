/* A team's work as one block in the conversation: the plan, who does what, what they told each other. */
import {html, memo, useState} from '../../vendor/preact.js';
import {NAMES, act, setUi} from '../store.js';
import {Icon, Mark, Marks} from '../icons.js';
import {useNow} from '../ui.js';
import {cls, duration, list, plural} from '../format.js';
import {Markdown} from './Markdown.js';
import {Activity, Author, Body, Changed} from './Message.js';
import {Elapsed, shortPath, stepLabel} from './Steps.js';
import {answerText} from './rows.js';

const STATUS = {planning: 'Planning', working: 'Working', reviewing: 'Checking the work', reporting: 'Writing the summary', done: 'Done', stopped: 'Stopped', failed: 'Did not finish'};
const BUSY = ['working', 'review', 'changes'], OVER = ['done', 'failed', 'skipped'];

/** What happens in a task right now: {text, since, who}. */
function now(task, run, messages) {
  const names = ids => list(ids.map(id => run.tasks.find(t => t.id === id)).filter(t => t && t.status !== 'done').map(t => '“' + t.title + '”'));
  if (task.status === 'waiting') { const first = names(task.after || []); return {text: first ? 'Starts after ' + first : 'Starts next'}; }
  const live = messages.findLast(message => message.status === 'streaming'), part = live?.parts?.[live.parts.length - 1], step = part?.type === 'step' && part.state === 'running' ? part : null;
  if (task.status === 'review') return {text: task.reviewer ? NAMES[task.reviewer] + ' is checking the work' : 'Being checked', who: task.reviewer};
  if (step) return {text: stepLabel({...step, title: step.path ? shortPath(step.path) : step.title}), since: step.at};
  if (task.status === 'changes') return {text: 'Fixing what ' + (NAMES[task.reviewer] || 'the check') + ' found'};
  return {text: part?.type === 'text' ? 'Writing' : 'Thinking'};
}

function Notes({notes, crowd}) {
  return html`<ul class="team-notes">${notes.map(note => html`<li key=${note.id} data-agent=${note.from}>${note.from === 'user' ? html`<span class="mark sm"><${Icon} name="user" size="sm"/></span>` : html`<${Mark} agent=${note.from} size="sm"/>`}
    <div><p class="note-names"><strong>${NAMES[note.from]}</strong>${note.to && html` to ${note.to === 'user' ? 'you' : note.to === 'all' ? (crowd ? 'everyone' : 'the team') : NAMES[note.to]}`}</p><${Markdown} text=${note.text}/></div></li>`)}</ul>`;
}

const PHASE = {review: 'checked the work', reply: 'answered', plan: 'planned', task: ''};
const Task = memo(function Task({task, run, messages, waiting}) {
  const [open, setOpen] = useState(false), {status} = task, over = OVER.includes(status), stopped = !!run.endedAt, busy = !stopped && BUSY.includes(status), notes = run.notes.filter(note => note.taskId === task.id);
  const line = over || stopped ? {text: status === 'failed' ? task.summary || 'Did not work' : status === 'skipped' || !over ? 'Stopped' : task.summary} : now(task, run, messages), took = task.startedAt && task.endedAt ? duration(task.endedAt - task.startedAt) : '';
  const act2 = (name, event) => act(name, {runId: run.id, taskId: task.id});
  return html`<li class=${cls('team-task', status, open && 'open')} data-agent=${task.owner}>
    <button type="button" class="team-line" aria-expanded=${String(open)} onClick=${() => setOpen(!open)}><${Mark} agent=${task.owner} working=${busy && !waiting}/>
      <span class="team-words"><span class="team-title">${task.title}</span><span class="sr-only">, ${NAMES[task.owner]}, ${status === 'done' ? 'done' : ''}</span>
        ${waiting ? html`<span class="team-now waiting">Waiting for your answer</span>` : line.text && html`<span class=${cls('team-now', busy && 'busy')} data-agent=${line.who || task.owner}><span class="truncate">${line.text}</span>${line.since > 0 && busy && html`<${Elapsed} since=${line.since}/>`}</span>`}
        ${status === 'done' && task.reviewNote && !open && html`<span class="team-verdict" title=${'Checked by ' + NAMES[task.reviewer]}><${Mark} agent=${task.reviewer} size="sm" bare/><span class="truncate"><b>${NAMES[task.reviewer]}:</b> ${task.reviewNote}</span></span>`}</span>
      <span class="team-state tnum">${busy && task.startedAt ? html`<${Elapsed} since=${task.startedAt}/>` : took}${status === 'done' ? html`<${Icon} name="check" size="sm"/>` : status === 'failed' ? html`<${Icon} name="warn" size="sm"/>` : status === 'waiting' && !stopped ? html`<${Icon} name="clock" size="sm"/>` : null}<${Icon} name="right" size="sm"/></span></button>
    ${open && html`<div class="team-detail">
      ${task.brief && html`<p class="team-brief">${task.brief}</p>`}
      ${messages.map(message => html`<div key=${message.id} class="team-message">${(message.agent !== task.owner || message.phase !== 'task') && html`<${Author} agent=${message.agent} note=${PHASE[message.phase]}/>`}<${Body} message=${message}/>${message.status === 'streaming' && html`<${Activity} label="Working" since=${message.createdAt}/>`}${message.error && html`<p class="step-failed">${message.error}</p>`}</div>`)}
      ${status === 'done' && task.reviewNote && !messages.some(message => message.phase === 'review') && html`<div class="team-message"><${Author} agent=${task.reviewer} note=${PHASE.review}/><${Markdown} text=${task.reviewNote}/></div>`}
      ${notes.length > 0 && html`<${Notes} notes=${notes} crowd=${run.members.length > 2}/>`}
      ${!stopped && !over && html`<button type="button" class="text-btn" onClick=${() => act2('team.stopTask')}><${Icon} name="stop" size="sm"/>Stop this task</button>`}
      ${['failed', 'skipped'].includes(status) && html`<button type="button" class="text-btn" onClick=${() => act2('team.retryTask')}><${Icon} name="retry" size="sm"/>Try this task again</button>`}
    </div>`}</li>`;
}, (a, b) => a.task === b.task && a.waiting === b.waiting && a.run.endedAt === b.run.endedAt && a.run.notes === b.run.notes && a.run.tasks === b.run.tasks && sameList(a.messages, b.messages));
const sameList = (a, b) => a.length === b.length && a.every((row, i) => row === b[i]);

/** `waiting`: agents of this run that need an answer, as "agent:task" words. */
export const TeamRun = memo(function TeamRun({run, messages, reported, waiting}) {
  const [talk, setTalk] = useState(false), over = !!run.endedAt, done = run.tasks.filter(task => task.status === 'done').length, clock = useNow(!over);
  const plan = messages.filter(message => message.phase === 'plan'), asks = waiting ? waiting.split(' ') : [];
  const of = task => messages.filter(message => message.phase !== 'plan' && (message.taskId === task.id || task.messageIds?.includes(message.id)));
  // Answers to a question from a teammate belong to the talk, unless the engine already wrote them down as a note.
  const talkRows = [...run.notes, ...messages.filter(message => !message.taskId && message.phase === 'reply').map(message => ({id: message.id, from: message.agent, to: '', text: answerText(message), at: message.createdAt})).filter(row => row.text && !run.notes.some(note => note.from === row.from && note.text === row.text))].sort((a, b) => a.at - b.at);
  const newest = talkRows[talkRows.length - 1];
  return html`<article class="reply team" aria-label="Team"><${Author} agent=${run.lead} note=${plan.length ? 'made a plan' : 'leads the team'} working=${run.status === 'planning'}/>
    ${plan.length > 0 && html`<div class="reply-body">${plan.map(message => html`<${Body} key=${message.id} message=${message}/>`)}</div>`}
    <section class="team-card" aria-label="Team work">
      <header class="team-head"><${Marks} agents=${run.members} size="sm"/><span class="grow truncate"><strong>${over ? STATUS[run.status] : STATUS[run.status] || 'Working'}</strong><span class="tnum"> · ${done} of ${run.tasks.length} done · ${duration((run.endedAt || clock) - run.startedAt)}</span></span>
        <button type="button" class="text-btn" onClick=${() => setUi({panel: 'team', panelArg: {runId: run.id}})}>Open board</button></header>
      <ul class="team-tasks">${run.tasks.map(task => html`<${Task} key=${task.id} task=${task} run=${run} messages=${of(task)} waiting=${asks.some(word => word === task.owner + ':' + task.id)}/>`)}</ul>
      ${newest && html`<div class=${cls('team-talk', talk && 'open')}><button type="button" class="team-line" aria-expanded=${String(talk)} onClick=${() => setTalk(!talk)}><${Icon} name="note"/>
          <span class="team-words">${talk ? html`<span class="team-title">What they told each other</span>` : html`<span class="truncate"><b>${NAMES[newest.from]}</b>${newest.to && ' to ' + (newest.to === 'all' ? 'everyone' : newest.to === 'user' ? 'you' : NAMES[newest.to])}: ${newest.text}</span>`}</span>
          <span class="team-state tnum">${plural(talkRows.length, 'note')}<${Icon} name="right" size="sm"/></span></button>${talk && html`<${Notes} notes=${talkRows} crowd=${run.members.length > 2}/>`}</div>`}
    </section>
    ${over && run.note && html`<p class="inline-note">${run.note}</p>`}
    ${over && !reported && run.checkpoint && html`<${Changed} checkpoint=${run.checkpoint} team/>`}</article>`;
}, (a, b) => a.run === b.run && a.reported === b.reported && a.waiting === b.waiting && sameList(a.messages, b.messages));
