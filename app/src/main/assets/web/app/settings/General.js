/* How the app looks, when it calls you, and what every agent should know. */
import {html, useEffect, useRef, useState} from '../../vendor/preact.js';
import {AGENTS, NAMES, act, setUi, toast, useStore} from '../store.js';
import {call, on} from '../bridge.js';
import {Button, Segmented, Skeleton, Switch} from '../ui.js';
import {openPage} from '../shell/actions.js';
import {Keys} from '../shell/Shortcuts.js';
import {Row, Section, Select} from './parts.js';

const SIZES = [[75, 'Smallest'], [85, 'Small'], [100, 'Normal'], [115, 'Large'], [130, 'Larger'], [150, 'Largest']].map(([value, label]) => ({value, label}));
function TextSize() {
  const [size, setSize] = useState(null);
  useEffect(() => { call('ui.textSize').then(r => setSize(r?.percent || 100), () => setSize(100)); }, []);
  return html`<${Row} label="Text size"><${Select} label="Text size" value=${size} options=${SIZES} onChange=${async percent => { if (await act('ui.textSize', {percent})) setSize(percent); }}/><//>`;
}
function Notifications({pc}) {
  const [now, setNow] = useState(null);
  const load = () => call('notifications.state').then(setNow, () => {});
  useEffect(() => { load(); return on('notifications.changed', load); }, []);
  if (!now) return null;
  const set = async patch => { const next = {enabled: now.enabled, vibration: now.vibration, ...patch}; setNow({...now, ...patch}); await act('notifications.configure', next); load(); };
  return html`<${Row} label="Notifications" hint="When a reply is ready or an agent needs you."><${Switch} label="Notifications" checked=${now.enabled} onChange=${enabled => set({enabled})}/><//>
    ${now.enabled && now.permission === false && html`<${Row} label=${pc ? 'Your browser blocks them' : 'Android blocks them'} hint=${pc ? 'Allow notifications for this page in your browser.' : 'Allow notifications for Ensemble.'}>${!pc && html`<${Button} size="sm" onClick=${() => act('notifications.openSettings')}>Open settings<//>`}<//>`}
    ${!pc && now.enabled && html`<${Row} label="Vibrate"><${Switch} label="Vibrate" checked=${now.vibration} onChange=${vibration => set({vibration})}/><//>`}`;
}

/* Each agent keeps its own file. Here it is one text, until someone has written different ones. */
const KEY = {claude: 'claude', gemini: 'agy'};
const readOne = id => id === 'codex' ? call('instructions.read') : call('instructions.provider.read', {provider: KEY[id]});
const saveOne = (id, content, revision) => id === 'codex' ? call('instructions.save', {content}) : call('instructions.provider.save', {provider: KEY[id], content, revision});
let unsaved = null;   // {who, draft}: closing Settings by accident does not lose what was written
function Instructions() {
  const [files, setFiles] = useState(null), [who, setWho] = useState('all'), [draft, keep] = useState(null), [busy, setBusy] = useState(false), alive = useRef(true);
  const setDraft = (next, id = who) => { unsaved = next == null ? null : {who: id, draft: next}; keep(next); };
  const load = async () => {
    const read = await Promise.all(AGENTS.map(id => readOne(id).then(file => [id, file], () => null)));
    if (!alive.current) return;
    const next = Object.fromEntries(read.filter(Boolean)), texts = Object.values(next).map(f => f.content || '');
    const same = texts.every(t => t === texts[0]);
    setFiles(next); setWho(unsaved && (next[unsaved.who] || same && unsaved.who === 'all') ? unsaved.who : same ? 'all' : Object.keys(next)[0]); keep(unsaved?.draft ?? null);
  };
  useEffect(() => { load(); return () => { alive.current = false; }; }, []);
  if (!files) return html`<${Skeleton}/>`;
  const ids = Object.keys(files);
  if (!ids.length) return html`<p class="set-note">Connect an agent first.</p>`;
  const one = who === 'all' ? ids[0] : who, saved = files[one].content || '', value = draft ?? saved, dirty = value !== saved;
  const save = async targets => {
    setBusy(true);
    try { for (const id of targets) await saveOne(id, value, files[id].revision); unsaved = null; toast('Saved. Used from the next message.', {tone: 'success'}); await load(); }
    catch (error) { toast(error.message, {tone: 'error', ms: 6000}); }
    setBusy(false);
  };
  return html`<p class="set-note">Every agent reads this before every chat. A project can add its own in an AGENTS.md or CLAUDE.md file.</p>
    ${who !== 'all' && html`<${Segmented} label="Instructions for" value=${who} options=${ids.map(id => ({value: id, label: NAMES[id]}))} onChange=${id => { setWho(id); setDraft(null); }}/>`}
    <textarea class="input" rows="7" aria-label="Instructions for all chats" placeholder="For example: answer in Korean, prefer small changes, always run the tests." value=${value} onInput=${e => setDraft(e.target.value)}/>
    <div class="set-buttons">${who !== 'all' && html`<${Button} kind="ghost" size="sm" disabled=${busy} onClick=${() => save(ids)}>Use this for every agent<//>`}
      <${Button} kind="primary" size="sm" busy=${busy} disabled=${!dirty} onClick=${() => save(who === 'all' ? ids : [who])}>Save<//></div>`;
}
export function General({at}) {
  const {theme, pc} = useStore(s => ({theme: s.ui.theme, pc: s.engine.platform === 'pc'}));
  return html`<${Section} id="look" at=${at}><${Row} label="Theme"><${Segmented} label="Theme" value=${theme} options=${[{value: 'system', label: 'System'}, {value: 'light', label: 'Light'}, {value: 'dark', label: 'Dark'}]} onChange=${next => setUi({theme: next})}/><//><${TextSize}/><//>
    <${Section} id="notifications" at=${at}><${Notifications} pc=${pc}/><//>
    <${Section} id="instructions" at=${at} title="Instructions"><${Instructions}/><//>
    ${pc && html`<${Section}><${Row} label="Keyboard shortcuts" hint=${html`<${Keys} combo="mod+/"/>`}><${Button} size="sm" onClick=${() => openPage('shortcuts')}>Show<//><//><//>`}`;
}
