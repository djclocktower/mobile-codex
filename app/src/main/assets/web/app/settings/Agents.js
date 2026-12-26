/* Accounts, the model for new messages, and what is left of each plan. */
import {html, useEffect, useState} from '../../vendor/preact.js';
import {AGENTS, NAMES, act, connected, toast, useStore} from '../store.js';
import {Button, IconButton, Menu, MenuItem, Switch, ask, useNow} from '../ui.js';
import {Icon} from '../icons.js';
import {effortName, effortOf, modelOf, pickModel, tune} from '../agents.js';
import {cls, plural, resets} from '../format.js';
import {Agent} from '../connect/Agent.js';
import {pickRepo} from '../github/Repos.js';
import {SignIn} from '../github/SignIn.js';
import {Row, Section, Select} from './parts.js';

function Usage({usage, now}) {
  if (!usage?.length) return null;
  return html`<ul class="limits">${usage.map(({label, remaining, resetsAt}) => { const left = Math.round(remaining); return html`<li key=${label} class=${cls(left < 10 && 'low')}>
    <span>${label}</span><span class="meter" role="meter" aria-label=${label + ' left'} aria-valuemin="0" aria-valuemax="100" aria-valuenow=${left}><i style=${{width: left + '%'}}/></span><span class="tnum">${left}% left</span><small>${resets(resetsAt, now)}</small></li>`; })}</ul>`;
}
/** Some ChatGPT plans come with credits that refill a used-up limit. */
function Credits() {
  const [credits, setCredits] = useState(null), [busy, setBusy] = useState(false);
  const load = () => act('rpc', {method: 'account/rateLimits/read', params: {}}).then(r => setCredits(r?.rateLimitResetCredits || null));
  useEffect(() => { load(); }, []);
  const next = [...credits?.credits || []].sort((a, b) => (a.expiresAt ?? Infinity) - (b.expiresAt ?? Infinity))[0];
  if (!(credits?.availableCount > 0) || !next) return null;
  const use = async () => {
    if (!await ask({title: 'Refill your Codex limit?', message: 'This uses one of your refills. It cannot be taken back.', confirm: 'Refill'})) return;
    setBusy(true);
    const result = await act('rpc', {method: 'account/rateLimitResetCredit/consume', params: {creditId: next.id, idempotencyKey: 'refill-' + next.id}});
    setBusy(false);
    if (result) { toast(['reset', 'alreadyRedeemed'].includes(result.outcome || result.status) ? 'Your Codex limit is full again.' : 'There is nothing to refill right now.'); load(); }
  };
  return html`<${Row} label="Refill a used-up limit" hint=${plural(credits.availableCount, 'refill') + ' available'}><${Button} size="sm" busy=${busy} onClick=${use}>Use one<//><//>`;
}
function Accounts({accounts}) {
  if (accounts.length < 2) return null;
  const remove = async ({key, email}) => { if (await ask({title: 'Remove this account?', message: `${email} will be signed out on this device.`, confirm: 'Remove', danger: true})) act('connect.remove', {agent: 'codex', key}); };
  return html`<ul class="accounts" aria-label="Codex accounts">${accounts.map(a => html`<li key=${a.key}>
    <button type="button" class="account" role="radio" aria-checked=${String(!!a.active)} onClick=${() => a.active || act('connect.switch', {agent: 'codex', key: a.key})}><i/><span class="truncate">${a.email}</span><small>${a.plan}</small></button>
    ${!a.active && html`<${IconButton} icon="close" size="sm" label=${'Remove ' + a.email} onClick=${() => remove(a)}/>`}</li>`)}</ul>`;
}
/** Google decides per account which models its CLI lists, and the CLI refuses any other. */
function NoNeon({agent}) {
  const [busy, setBusy] = useState(false);
  if (!agent.models?.length || agent.models.some(m => /neon/i.test(m.id))) return null;
  const change = async () => {
    if (!await ask({title: 'Use another Google account?', message: 'This account is signed out first. In your browser, choose the one with the paid plan. Your chats stay.', confirm: 'Continue'})) return;
    setBusy(true); if (await act('connect.signOut', {agent: 'gemini'}) !== undefined) await act('connect.start', {agent: 'gemini'}); setBusy(false);
  };
  return html`<${Row} label="Gemini 4 Neon is missing" hint="Needs a paid Google AI Pro or Ultra plan. Have one? Try Update Gemini first."><${Button} size="sm" busy=${busy} onClick=${change}>Use another account<//><//>`;
}
function Connected({id}) {
  const agent = useStore(s => s.engine.agents[id]), now = useNow(true, 60e3), model = modelOf(agent), efforts = model?.efforts || [];
  return html`<div class="agent-body set-agent">
    ${id === 'codex' && html`<${Accounts} accounts=${agent.accounts || []}/>`}
    ${agent.models?.length > 0 && html`<${Row} label="Model" hint=${model?.hint}><${Select} label=${NAMES[id] + ' model'} value=${model?.id} options=${agent.models.map(m => ({value: m.id, label: m.label}))} onChange=${value => pickModel(agent, value)}/><//>`}
    ${id === 'gemini' && html`<${NoNeon} agent=${agent}/>`}
    ${efforts.length > 0 && html`<${Row} label="Effort" hint="Higher thinks longer and uses more of your plan."><${Select} label=${NAMES[id] + ' effort'} value=${effortOf(agent)} options=${efforts.map(e => ({value: e, label: effortName(e)}))} onChange=${effort => tune(agent, {effort})}/><//>`}
    ${model?.fast && html`<${Row} label="Fast mode" hint="Quicker answers, uses more of your plan."><${Switch} label=${NAMES[id] + ' fast mode'} checked=${agent.fast} onChange=${fast => tune(agent, {fast})}/><//>`}
    <${Usage} usage=${agent.usage} now=${now}/>${id === 'codex' && html`<${Credits} key=${agent.account}/>`}
  </div>`;
}
function More({id}) {
  const update = async () => { if (await ask({title: `Update ${NAMES[id]}?`, message: 'This downloads the newest version, which also brings new models. It can be a few hundred megabytes, so use Wi-Fi if you can. Your chats and your sign-in stay.', confirm: 'Update'})) act('connect.start', {agent: id, update: true}); };
  const out = async () => { if (await ask({title: `Sign out of ${NAMES[id]}?`, message: 'Your chats stay. You can connect again at any time.', confirm: 'Sign out', danger: true})) act('connect.signOut', {agent: id}); };
  return html`<${Menu} label=${NAMES[id]} align="end" button=${props => html`<button type="button" class="icon-btn" aria-label=${NAMES[id] + ' account'} title="Account" ...${props}><${Icon} name="more"/></button>`}>${close => html`
    ${id === 'codex' && html`<${MenuItem} icon="plus" onClick=${() => { close(); act('connect.start', {agent: id, add: true}); }}>Add another account<//>`}
    ${id !== 'codex' && html`<${MenuItem} icon="download" onClick=${() => { close(); update(); }}>Update ${NAMES[id]}<//>`}
    <${MenuItem} icon="signout" onClick=${() => { close(); out(); }}>Sign out<//>`}<//>`;
}
function GitHub() {
  const github = useStore(s => s.engine.github);
  const out = async () => { if (await ask({title: 'Disconnect GitHub?', message: 'Your projects stay on this device. To end the access on GitHub too, remove it there under Settings, Developer settings.', confirm: 'Disconnect', danger: true})) act('github.signOut'); };
  if (github.state === 'connecting') return html`<${SignIn}/>`;
  return github.state === 'connected' ? html`<${Row} label=${github.login} hint="Repositories, pushes and pull requests use this account."><${Button} size="sm" onClick=${out}>Disconnect<//><//>`
    : html`<${Row} label="Not connected" hint="Connect it to work on your repositories."><${Button} size="sm" onClick=${pickRepo}>Connect<//><//>`;
}
export function Agents({at}) {
  const any = useStore(s => connected(s.engine).length > 0);
  return html`${AGENTS.map(id => html`<${Section} key=${id} id=${id} at=${at}><${Agent} id=${id} quiet=${any} menu=${html`<${More} id=${id}/>`}><${Connected} id=${id}/><//><//>`)}
    <${Section} id="github" at=${at} title="GitHub"><${GitHub}/><//>
    <p class="set-note">These choices are for new messages. You can change the model in a chat too.</p>`;
}
