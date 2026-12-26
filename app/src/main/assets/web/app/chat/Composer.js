/* Where a message is written, for an open chat and for a new one. */
import {html, useEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {act, AGENTS, connected, NAMES, setUi, setup, toast, useStore} from '../store.js';
import {call} from '../bridge.js';
import {Icon, Mark} from '../icons.js';
import {covered, IconButton} from '../ui.js';
import {tightest} from '../agents.js';
import {cls, list, resets} from '../format.js';
import {draftKey, getDraft, openDraft, setDraft, useDraft} from './drafts.js';
import {fileMention, insert, mentionBefore, mentionOf, recipients, Suggestions, tokens, trigger, useSuggestions, withAddress, withoutAddress} from './Mention.js';
import {announce, Attachments, pasteFiles, pickFiles, useRecoveredFiles} from './Attachments.js';
import {AccessPicker, TeamPicker} from './TeamPicker.js';
import {Approvals} from './Approvals.js';
import {Dictation, startVoice, useVoice} from './Voice.js';
import {Queue} from './Queue.js';
import {withKeys} from '../shell/Shortcuts.js';

const NO_TASKS = [];
let field = null;
const caretTo = at => requestAnimationFrame(() => { field?.focus({preventScroll: true}); field?.setSelectionRange(at, at); });
/** Puts text in the composer that is on screen, for the user to finish and send. */
export function compose(text) {
  const key = openDraft(), before = getDraft(key).text;
  setDraft(key, {text}); caretTo(text.length);
  if (before.trim() && before !== text) toast('This replaced what you had written.', {action: {label: 'Undo', run: () => setDraft(key, {text: before})}});
}
/** Adds a file where the caret was. */
export function mentionFile(path) {
  const key = openDraft(), {text} = getDraft(key), at = Math.min(text.length, field?.selectionEnd ?? text.length), before = text.slice(0, at);
  const added = (!before || /\s$/.test(before) ? '' : ' ') + fileMention(path) + ' ';
  setDraft(key, {text: before + added + text.slice(at).replace(/^ /, '')}); caretTo(at + added.length);
}

export function Composer() {
  const s = useStore(({engine: e}) => ({
    threadId: e.thread?.id || '', projectKey: e.thread ? e.thread.projectKey || '' : e.project?.key || '', working: !!e.thread?.working, queued: e.thread?.queued, runs: e.thread?.runs,
    members: setup(e).members, lead: setup(e).lead, access: setup(e).access, agents: e.agents, approvals: e.approvals, projects: e.projects, threads: e.threads, pc: e.platform === 'pc', files: e.permissions?.allFilesAccess,
  }));
  const {threadId, projectKey, working, agents, pc} = s;
  const thread = threadId ? {id: threadId, projectKey} : null, project = projectKey ? {key: projectKey} : null;
  const key = draftKey(thread, project), draft = useDraft(key), {text} = draft;
  const box = useRef(), root = useRef(), [caret, setCaret] = useState(0), [dismissed, setDismissed] = useState(-1), [active, setActive] = useState(0), [sent, setSent] = useState(''), [dropping, setDropping] = useState(false);
  const sending = sent === key, shown = useRef(); shown.current = key;   // the user may open another chat while this one is being sent
  const voice = useVoice(!pc), speaking = voice.phase !== 'idle';
  useRecoveredFiles();

  const parts = useMemo(() => tokens(text), [text]), to = useMemo(() => recipients(text), [text]);
  const body = withoutAddress(text), empty = !text.trim() && !draft.files.length;
  const notice = noticeFor(s, to), ready = !sending && !draft.adding.length && !notice?.blocks && !speaking && (!!body || draft.files.length > 0);

  const at = trigger(text, caret), open = !!at && at.start !== dismissed && !speaking;
  const found = useSuggestions(open ? at : null, {agents: AGENTS.filter(id => agents[id]?.state === 'connected'), files: !!projectKey});
  useEffect(() => setActive(0), [at?.query, at?.start]);
  const chosen = Math.min(active, found.rows.length - 1);
  const pick = row => { insert(box.current, mentionOf(row) + ' ', at.start, at.end); setCaret(box.current.selectionStart); };
  const closeSuggestions = () => setDismissed(at ? at.start : -1);

  /** On a computer the keyboard comes back here, unless it is used elsewhere by now. */
  const focus = () => { const now = document.activeElement; if (pc && !covered() && (now === document.body || root.current?.contains(now))) box.current?.focus({preventScroll: true}); };
  useEffect(() => { field = box.current; if (pc && !covered()) box.current.focus({preventScroll: true}); setCaret(text.length); return () => { field = null; }; }, [key]);
  // On a computer, typing goes to the composer when nothing else has the focus.
  useEffect(() => {
    if (!pc) return;
    const type = e => { if (e.target === document.body && e.key.length === 1 && !e.ctrlKey && !e.metaKey && !e.altKey && e.key !== ' ' && !covered()) field?.focus(); };
    addEventListener('keydown', type); return () => removeEventListener('keydown', type);
  }, [pc]);

  async function send(now = false) {
    const before = getDraft(key);
    if (!ready || !before.text.trim() && !before.files.length) return;   // a second press comes before the redraw
    setSent(key); setDraft(key, {text: '', files: []}); setDismissed(-1);
    try { await call('chat.send', {text: body, attachments: before.files.map(f => f.id), to, threadId, ...(now && working && {now: true})}); }
    catch (error) {
      const since = getDraft(key);   // keep anything written in the meantime
      setDraft(key, {text: [before.text, since.text].filter(Boolean).join('\n'), files: [...before.files, ...since.files]});
      toast(error.message || 'The message was not sent. Try again.', {tone: 'error', ms: 6000});
    }
    setSent(now => now === key ? '' : now); if (shown.current === key) focus();
  }
  async function editQueued(item, removed = false) {
    if (!removed && await act('chat.unqueue', {id: item.id}) === undefined) return;
    const now = getDraft(key), next = [withAddress(item.text, item.to), now.text].filter(Boolean).join('\n');
    setDraft(key, {text: next, files: [...(item.attachments || []), ...now.files]});
    requestAnimationFrame(() => { box.current?.focus(); box.current?.setSelectionRange(next.length, next.length); });
  }
  const stop = () => act('chat.stop', {threadId}), dictate = () => startVoice(box.current, thread, project);

  function onKeyDown(e) {
    if (e.isComposing || e.keyCode === 229) return;
    const plain = !e.shiftKey && !e.altKey, command = e.ctrlKey || e.metaKey;
    if (open && found.rows.length) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') { e.preventDefault(); setActive((chosen + (e.key === 'ArrowDown' ? 1 : found.rows.length - 1)) % found.rows.length); return; }
      if ((e.key === 'Enter' || e.key === 'Tab') && plain && !command) { e.preventDefault(); pick(found.rows[chosen]); return; }
    }
    if (e.key === 'Enter' && plain && (pc || command)) { e.preventDefault(); if (!e.repeat) send(command); }
    else if (e.key === 'ArrowUp' && !text && s.queued?.length) { e.preventDefault(); editQueued(s.queued[s.queued.length - 1]); }
    else if (e.key === 'Escape' && !open && working && empty) { e.preventDefault(); stop(); }
  }
  // Both keyboards and phones report this one: a finished mention goes away as a whole.
  function onBeforeInput(e) {
    if (e.inputType !== 'deleteContentBackward' || e.isComposing || open || e.target.selectionStart !== e.target.selectionEnd) return;
    const mention = mentionBefore(text, e.target.selectionStart);
    if (mention) { e.preventDefault(); insert(e.target, '', mention.at, mention.at + mention.text.length); }
  }
  function onPaste(e) {
    const files = [...(e.clipboardData?.files || [])];
    if (!files.length || e.clipboardData.getData('text/plain')) return;
    e.preventDefault();
    if (pc) pasteFiles(key, files); else toast('Pictures cannot be pasted here.', {action: {label: 'Choose files', run: () => pickFiles(thread, project)}});
  }
  const over = e => [...(e.dataTransfer?.types || [])].includes('Files');
  const run = s.runs?.[s.runs.length - 1], team = s.members.length > 1;
  const placeholder = speaking ? '' : working ? 'Queue a follow-up' : threadId ? (team ? 'Reply to the team' : 'Reply to ' + (NAMES[s.members[0]] || 'the agent')) : team ? 'What should the team work on?' : 'What should ' + (NAMES[s.members[0]] || 'the agent') + ' work on?';

  return html`<div ref=${root} class="composer-wrap" onDragEnter=${e => over(e) && setDropping(true)} onDragLeave=${e => !root.current.contains(e.relatedTarget) && setDropping(false)} onDrop=${e => { setDropping(false); if (over(e)) announce(key, e.dataTransfer.files); }}>
    <${Approvals} approvals=${s.approvals} threadId=${threadId} tasks=${run?.tasks || NO_TASKS} titles=${Object.fromEntries(s.threads.map(t => [t.id, t.title]))} onDone=${focus}/>
    <div class="composer-stack">
      <${Queue} threadId=${threadId} queued=${s.queued} onEdit=${editQueued}/>
      ${notice && html`<div class="tray tray-row composer-notice" role="status">${notice.agent ? html`<${Mark} agent=${notice.agent} size="sm" working=${notice.busy}/>` : html`<${Icon} name=${notice.icon || 'info'} size="sm"/>`}<span class="grow">${notice.text}</span>${notice.action && html`<button type="button" class="tray-action" onClick=${notice.run}>${notice.action}</button>`}</div>`}
      <div class=${cls('composer', dropping && 'dropping')}>
        ${open && html`<${Suggestions} id="mentions" found=${found} active=${chosen} files=${!!projectKey} onPick=${pick} onClose=${closeSuggestions}/>`}
        <${Attachments} draft=${draft} onRemove=${id => setDraft(key, {files: draft.files.filter(f => f.id !== id)})}/>
        <div class="composer-scroll" onClick=${e => e.target === e.currentTarget && box.current.focus()}><div class="composer-field">
          <div class="composer-mirror" aria-hidden="true">${text ? parts.map(p => p.agent ? html`<span class="mention" data-agent=${p.agent}>${p.text}</span>` : p.file ? html`<span class="mention file">${p.text}</span>` : p.text) : placeholder}${'\u200b'}</div>
          <textarea ref=${box} rows="1" value=${text} placeholder=${placeholder} aria-label="Message" readOnly=${speaking} spellcheck enterkeyhint=${pc ? 'send' : 'enter'} autocapitalize="sentences"
            aria-autocomplete="list" aria-controls=${open ? 'mentions' : undefined} aria-activedescendant=${open && chosen >= 0 ? 'mentions-' + chosen : undefined}
            onInput=${e => { setDraft(key, {text: e.target.value}); setCaret(e.target.selectionStart); }} onSelect=${e => setCaret(e.target.selectionStart)} onKeyDown=${onKeyDown} onBeforeInput=${onBeforeInput} onPaste=${onPaste}/>
        </div></div>
        ${speaking && voice.partial && html`<p class="dictation-text">${voice.partial}</p>`}
        ${speaking ? html`<${Dictation} voice=${voice}/>` : html`<div class="composer-row">
          <${IconButton} icon="clip" label="Attach files" onClick=${() => pickFiles(thread, project)}/>
          <${TeamPicker} agents=${agents} setup=${s} to=${to} onClosed=${() => pc && box.current?.focus({preventScroll: true})}/>
          <${AccessPicker} access=${s.access}/>
          <span class="grow"/>
          ${!pc && empty && working && html`<${IconButton} icon="mic" label="Dictate" onClick=${dictate}/>`}
          ${working && !empty && html`<button type="button" class="chip send-now" disabled=${!ready} title=${withKeys('Send now, while they work', 'mod+enter')} onClick=${() => send(true)}>Send now</button>`}
          ${working && empty ? html`<button type="button" class="send-btn" aria-label="Stop" title="Stop (Esc)" onClick=${stop}><svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><rect class="stop-square" x="6.5" y="6.5" width="11" height="11" rx="2.5"/></svg></button>`
            : !pc && empty && !sending ? html`<button type="button" class="send-btn quiet" aria-label="Dictate" title="Dictate" onClick=${dictate}><${Icon} name="mic"/></button>`
            : html`<button type="button" class="send-btn" aria-label=${working ? 'Add to the queue' : 'Send'} title=${working ? 'Send when they are done (Enter)' : pc ? 'Send (Enter)' : 'Send'} disabled=${!ready} onClick=${() => send()}>${sending ? html`<span class="spinner"/>` : html`<${Icon} name="send"/>`}</button>`}</div>`}
        ${dropping && html`<div class="drop-hint" aria-hidden="true"><${Icon} name="clip"/>Drop to attach</div>`}
      </div>
    </div></div>`;
}

/** The one thing that stands in the way, or is worth knowing, with the button that fixes it. */
function noticeFor(s, to) {
  // While the engine still checks a sign-in there is nothing to say.
  const {agents} = s, on = connected({agents}), missing = id => agents[id] && !['connected', 'unknown'].includes(agents[id].state), off = s.members.filter(missing);
  const project = s.projects.find(p => p.key === s.projectKey), connect = id => {
    const agent = agents[id];
    return agent.state === 'connecting' ? {agent: id, busy: true, text: agent.detail || `Connecting ${NAMES[id]}…`, action: agent.needsCode ? 'Enter code' : '', run: () => setUi({page: {name: 'connect'}})}
      : {agent: id, text: agent.error || `${NAMES[id]} is not connected.`, action: agent.error ? 'Try again' : 'Connect', run: () => act('connect.start', {agent: id})};
  };
  if (!on.length && !AGENTS.some(id => agents[id]?.state === 'unknown')) return {blocks: true, icon: 'user', text: 'Connect an agent to start.', action: 'Connect', run: () => setUi({page: {name: 'connect'}})};
  if (project && !s.pc && s.files === false) return {blocks: true, icon: 'lock', text: `Ensemble may not open your files yet, so it cannot work in ${project.name}.`, action: 'Allow', run: () => act('ui.storageAccess')};
  if (project && project.available === false) return {blocks: true, icon: 'folder', text: `The folder of ${project.name} cannot be found.`, action: 'Open folder', run: () => act('project.pick')};
  const away = to.find(missing);
  if (away) return {blocks: true, ...connect(away)};
  if (off.length && off.length === s.members.length && !to.length) return {blocks: true, ...connect(off[0])};
  if (off.length && !to.length) { const it = connect(off[0]); return it.busy ? it : {...it, text: agents[off[0]].error || `${list(off.map(id => NAMES[id]))} ${off.length > 1 ? 'are' : 'is'} not connected and will not take part.`}; }
  const spent = (to.length ? to : s.members).find(id => tightest(agents[id])?.remaining <= 0);
  if (spent) { const row = tightest(agents[spent]); return {agent: spent, text: `${NAMES[spent]} has used up its limit${row.resetsAt ? '. It ' + resets(row.resetsAt) : ''}.`}; }
  return null;
}
