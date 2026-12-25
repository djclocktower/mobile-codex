/* One agent: connect it with one button and see how that is going. Used by the first screen and by Settings. */
import {html, useEffect, useId, useLayoutEffect, useRef, useState} from '../../vendor/preact.js';
import {NAMES, act, useStore} from '../store.js';
import {Button, Spinner} from '../ui.js';
import {Icon, Mark} from '../icons.js';
import {cls} from '../format.js';

const USES = {claude: 'Uses your Claude Pro or Max plan', codex: 'Uses your ChatGPT plan', gemini: 'Uses your Google account'};
const STEPS = ['Install', 'Sign in', 'Check'], AT = {preparing: 0, installing: 0, opening: 1, waiting: 1, finishing: 2};
const SAYS = {preparing: 'Getting ready', installing: 'Installing. This happens once.', opening: 'Opening your browser', waiting: 'Finish signing in in your browser. This page updates by itself.', finishing: 'Checking your account'};

/** What the installer and the sign-in printed. Closed until someone wants to know. */
function Details({log}) {
  const [open, setOpen] = useState(false), id = useId(), box = useRef();
  useLayoutEffect(() => { if (box.current) box.current.scrollTop = box.current.scrollHeight; }, [log, open]);
  if (!log) return null;
  return html`<${Button} kind="ghost" size="sm" aria-expanded=${String(open)} aria-controls=${id} onClick=${() => setOpen(!open)}>${open ? 'Hide details' : 'Show details'}<//>
    ${open && html`<pre class="agent-log" id=${id} ref=${box} tabindex="0" aria-label="Details">${log}</pre>`}`;
}
function Code({id}) {
  const [code, setCode] = useState(''), [sending, setSending] = useState(false);
  const send = async event => { event.preventDefault(); if (!code.trim() || sending) return; setSending(true); await act('connect.code', {agent: id, code: code.trim()}); setSending(false); };
  return html`<form class="agent-code" onSubmit=${send}><label for=${'code-' + id}>Paste the code your browser shows. If there is none, paste the whole address of the page it ended on.</label>
    <div><input class="input mono" id=${'code-' + id} autocomplete="one-time-code" autocapitalize="off" spellcheck=${false} value=${code} onInput=${e => setCode(e.target.value)}/><${Button} kind="primary" type="submit" busy=${sending} disabled=${!code.trim()}>Continue<//></div></form>`;
}
function Progress({agent, id}) {
  const at = AT[agent.step] ?? 0, known = at === 0 && agent.progress != null;
  return html`<div class="agent-body">
    <ol class="agent-steps">${STEPS.map((name, i) => html`<li key=${name} class=${cls(i < at && 'done', i === at && (known ? 'now' : 'now waiting'))} aria-current=${i === at ? 'step' : undefined}>
      <i><b style=${{width: i < at ? '100%' : i === at && known ? Math.max(4, agent.progress * 100) + '%' : undefined}}/></i><span>${name}${i === at && known && html` <em class="tnum">${Math.round(agent.progress * 100)}%</em>`}</span></li>`)}</ol>
    ${agent.needsCode ? html`<${Code} id=${id}/>` : html`<p class="agent-says" role="status">${agent.detail || SAYS[agent.step] || SAYS.preparing}</p>`}
    <div class="agent-actions">${agent.url && html`<${Button} size="sm" icon="external" onClick=${() => act('connect.open', {agent: id})}>Open the page again<//>`}${agent.step === 'waiting' && !agent.needsCode && html`<${Button} kind="ghost" size="sm" onClick=${() => act('connect.open', {agent: id, manual: true})}>Browser did not come back?<//>`}<${Details} log=${agent.log}/></div>
  </div>`;
}

/** `quiet`: another agent is connected already, so this button is not the main thing on the screen. `children` and `menu` are shown once connected. */
export function Agent({id, quiet = false, menu, children}) {
  const agent = useStore(s => s.engine.agents[id]) || {state: 'unknown'}, {state} = agent, title = useId();
  const [pressed, setPressed] = useState(false);
  useEffect(() => setPressed(false), [state]);
  const connect = async () => { setPressed(true); if (await act('connect.start', {agent: id}) === undefined) setPressed(false); };
  const about = state === 'connected' ? [agent.account, agent.plan].filter(Boolean).join(' · ') || 'Connected' : USES[id];
  return html`<section class=${cls('agent', state)} data-agent=${id} aria-labelledby=${title}>
    <div class="agent-row"><${Mark} agent=${id} size="lg" working=${state === 'connecting'}/>
      <div class="agent-who"><h3 id=${title}>${NAMES[id]}</h3><p>${about}</p></div>
      ${state === 'connected' ? menu || html`<span class="agent-ok"><${Icon} name="check"/><span class="sr-only">Connected</span></span>`
        : state === 'unknown' ? html`<span class="agent-wait"><${Spinner}/></span>`
        : state === 'connecting' ? html`<${Button} kind="ghost" aria-label=${'Cancel ' + NAMES[id]} onClick=${() => act('connect.cancel', {agent: id})}>Cancel<//>`
        : html`<${Button} kind=${quiet || state === 'error' ? 'secondary' : 'primary'} busy=${pressed} aria-label=${(state === 'error' ? 'Try again: ' : 'Connect ') + NAMES[id]} onClick=${connect}>${state === 'error' ? 'Try again' : 'Connect'}<//>`}
    </div>
    ${state === 'connecting' && html`<${Progress} agent=${agent} id=${id}/>`}
    ${state === 'error' && html`<div class="agent-body"><p class="agent-error" role="alert">${agent.error || 'That did not work.'}</p><div class="agent-actions"><${Details} log=${agent.log}/></div></div>`}
    ${state === 'connected' && children}
  </section>`;
}
