/* Who is on the job, and what they may do. One agent does the work alone; two or more work as a team. */
import {html, useRef, useState} from '../../vendor/preact.js';
import {act, AGENTS, NAMES, setUi} from '../store.js';
import {Icon, Mark, Marks} from '../icons.js';
import {Button, IconButton, Menu, MenuItem, Popover, Switch} from '../ui.js';
import {cls, list, resets} from '../format.js';

const EFFORT = {none: 'None', minimal: 'Minimal', low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra', max: 'Max', ultra: 'Ultra'};
const effortName = id => EFFORT[id] || id;
export const modelOf = agent => agent.models?.find(m => m.id === agent.model) || agent.models?.find(m => m.default) || agent.models?.[0];
/** The limit that runs out first. */
export const tightest = agent => (agent?.usage || []).reduce((low, row) => !low || row.remaining < low.remaining ? row : low, null);
const leadFirst = (members, lead) => [...members].sort((a, b) => (b === lead) - (a === lead));

const crew = (members, lead) => { const rest = members.filter(id => id !== lead).map(id => NAMES[id]); return rest.length ? `${NAMES[lead]} leads, with ${list(rest)}` : NAMES[lead]; };
const short = (members, lead) => members.length > 1 ? `${NAMES[lead]} + ${members.length - 1}` : NAMES[members[0]];

export function TeamPicker({agents, setup, to, onClosed}) {
  const [open, setOpen] = useState(false), anchor = useRef();
  const {members, lead} = setup, shown = to.length ? to : leadFirst(members, lead);
  const label = to.length ? 'Only ' + list(to.map(id => NAMES[id])) : members.length ? crew(members, lead) : 'Choose an agent';
  const close = () => { setOpen(false); onClosed?.(); };
  return html`<button ref=${anchor} type="button" class="chip who" aria-haspopup="dialog" aria-expanded=${String(open)} aria-label=${label + '. Change who works on this'} title="Who works on this" onClick=${() => setOpen(!open)}>
      ${shown.length > 0 && html`<${Marks} agents=${shown}/>`}<span class="who-full truncate">${label}</span><span class="who-short truncate">${to.length || !members.length ? label : short(members, lead)}</span><${Icon} name="down" size="sm"/></button>
    ${open && html`<${Popover} anchor=${anchor} role="dialog" label="Who works on this" class="who-menu" onClose=${close}><${Crew} agents=${agents} setup=${setup}/><//>`}`;
}
function Crew({agents, setup}) {
  const {members, lead} = setup, [tuning, setTuning] = useState('');
  const toggle = id => {
    const next = members.includes(id) ? members.filter(m => m !== id) : AGENTS.filter(m => m === id || members.includes(m));
    if (next.length) act('chat.setup', {members: next, lead: next.includes(lead) ? lead : next[0]});
  };
  return html`<h3 class="who-title">Who works on this</h3>
    ${AGENTS.filter(id => agents[id]).map(id => html`<${AgentRow} key=${id} agent=${agents[id]} on=${members.includes(id)} last=${members.length === 1 && members[0] === id} tuning=${tuning === id} onToggle=${() => toggle(id)} onTune=${() => setTuning(tuning === id ? '' : id)}/>`)}
    ${members.length > 1 && html`<div class="who-lead"><span id="who-leads">Leads the team</span><div class="lead-pick" role="radiogroup" aria-labelledby="who-leads">${members.map(id => html`<button key=${id} type="button" role="radio" aria-checked=${String(id === lead)} onClick=${() => act('chat.setup', {lead: id})}><${Mark} agent=${id} size="sm" bare/>${NAMES[id]}</button>`)}</div></div>`}
    <p class="who-note">${members.length > 1 ? `${NAMES[lead]} splits up the work. Everyone builds at the same time and checks each other's results.` : 'Add another agent and they work as a team.'}</p>`;
}
function AgentRow({agent, on, last, tuning, onToggle, onTune}) {
  const {id, name, state} = agent, model = modelOf(agent), low = tightest(agent);
  if (state !== 'connected') return html`<div class="who-row"><${ConnectRow} agent=${agent} on=${on} onRemove=${!last && onToggle}/></div>`;
  const facts = [model?.label, model?.efforts?.length > 0 && agent.effort && effortName(agent.effort), agent.fast && model?.fast && 'Fast'].filter(Boolean).join(' · ');
  return html`<div class="who-row">
    <button type="button" class="who-toggle" role="checkbox" aria-checked=${String(on)} aria-disabled=${last ? 'true' : undefined} title=${last ? 'At least one agent has to work on it' : undefined} onClick=${onToggle}>
      <span class=${cls('who-tick', on && 'on')} data-agent=${id}>${on && html`<${Icon} name="check" size="sm"/>`}</span><${Mark} agent=${id}/>
      <span class="grow"><span class="who-name">${name}</span>${facts && html`<small class="truncate">${facts}</small>`}${low?.remaining <= 20 && html`<small class="who-low">${low.label}: ${Math.round(low.remaining)}% left${low.resetsAt ? ', ' + resets(low.resetsAt) : ''}</small>`}</span></button>
    ${agent.models?.length > 0 && html`<${IconButton} icon="settings" label=${name + ' model and effort'} aria-expanded=${String(tuning)} onClick=${onTune}/>`}</div>
    ${tuning && html`<${Tune} agent=${agent} model=${model}/>`}`;
}
function Tune({agent, model}) {
  const efforts = model?.efforts || [];
  const set = patch => act('agent.set', {agent: agent.id, model: model.id, effort: agent.effort, fast: !!agent.fast, ...patch});
  const pick = id => {
    const next = agent.models.find(m => m.id === id), known = next.efforts || [];
    set({model: id, effort: known.includes(agent.effort) ? agent.effort : known.includes('medium') ? 'medium' : known[known.length - 1] || '', fast: !!agent.fast && !!next.fast});
  };
  return html`<div class="who-tune">
    <label class="tune-line"><span>Model</span><span class="tune-select"><select class="input" value=${model.id} onChange=${e => pick(e.target.value)}>${agent.models.map(m => html`<option key=${m.id} value=${m.id} selected=${m.id === model.id}>${m.label}</option>`)}</select><${Icon} name="down" size="sm"/></span></label>
    ${efforts.length > 0 && html`<div class="tune-line"><span>Effort</span><div class="segmented" role="radiogroup" aria-label=${agent.name + ' effort'}>${efforts.map(e => html`<button key=${e} type="button" role="radio" aria-checked=${String(e === agent.effort)} onClick=${() => set({effort: e})}>${effortName(e)}</button>`)}</div></div>`}
    ${model.fast && html`<div class="tune-line"><span>Faster answers<small>Uses more of your limit</small></span><${Switch} checked=${agent.fast} label="Faster answers" onChange=${fast => set({fast})}/></div>`}</div>`;
}
/** Connecting happens here too; only a sign-in that needs a code goes to its own page. */
function ConnectRow({agent, on, onRemove}) {
  const {id, name, state} = agent, busy = state === 'connecting';
  return html`<${Mark} agent=${id} working=${busy}/><span class="grow"><span class="who-name">${name}</span><small role="status" class=${state === 'error' ? 'who-low' : ''}>${busy ? agent.detail || 'Connecting…' : state === 'error' ? agent.error : on ? 'Not connected, so it will not take part' : 'Not connected'}</small>
      ${busy && agent.progress != null && html`<progress class="who-progress" value=${agent.progress} max="1" aria-label=${'Setting up ' + name}/>`}</span>
    ${busy ? html`${agent.needsCode ? html`<${Button} size="sm" kind="primary" onClick=${() => setUi({page: {name: 'connect'}})}>Enter code<//>` : agent.url && html`<${Button} size="sm" onClick=${() => act('connect.open', {agent: id})}>Open again<//>`}<${IconButton} size="sm" icon="close" label=${'Stop connecting ' + name} onClick=${() => act('connect.cancel', {agent: id})}/>`
      : html`${on && onRemove && html`<${Button} size="sm" kind="ghost" onClick=${onRemove}>Leave out<//>`}<${Button} size="sm" onClick=${() => act('connect.start', {agent: id})}>${state === 'error' ? 'Try again' : 'Connect'}<//>`}`;
}

const ACCESS = [
  {id: 'read', icon: 'eye', label: 'Read only', hint: 'Looks and answers. Changes nothing.'},
  {id: 'ask', icon: 'shield', label: 'Ask first', hint: 'Asks before it runs commands or changes files.'},
  {id: 'full', icon: 'bolt', label: 'Full access', hint: 'Works without asking. You can undo each turn.'},
];
export function AccessPicker({access}) {
  const now = ACCESS.find(a => a.id === access) || ACCESS[1];
  return html`<${Menu} label="What agents may do" button=${props => html`<button type="button" class=${cls('chip access-chip', now.id === 'full' && 'full')} aria-label=${'Access: ' + now.label} title=${now.hint} ...${props}><${Icon} name=${now.icon} size="sm"/><span class="access-label">${now.label}</span></button>`}>${close => ACCESS.map(a => html`<${MenuItem} key=${a.id} icon=${a.icon} hint=${a.hint} checked=${a.id === now.id} onClick=${() => { act('chat.setup', {access: a.id}); close(); }}>${a.label}<//>`)}<//>`;
}
