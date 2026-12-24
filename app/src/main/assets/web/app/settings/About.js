/* Version, updates, and where to get help. */
import {html, useState} from '../../vendor/preact.js';
import {toast, useStore} from '../store.js';
import {Button, Switch} from '../ui.js';
import {Icon, Logo} from '../icons.js';
import {bytes} from '../format.js';
import {openLink} from '../shell/actions.js';
import {Row, Section} from './parts.js';
import {update, useUpdates} from './updates.js';

const HOME = 'https://github.com/djclocktower/mobile-codex';
function Updates() {
  const u = useUpdates(), [busy, setBusy] = useState(false);
  const run = (action, args) => async () => { setBusy(true); try { await update(action, args); } catch (error) { toast(error.message, {tone: 'error', ms: 6000}); } setBusy(false); };
  const next = u.candidate, sha256 = next?.sha256 || '', part = next?.size && u.status === 'downloading' ? Math.min(100, u.received * 100 / next.size) : null;
  const action = u.busy ? u.canCancel && ['Cancel', run('cancel')] : u.ready ? u.canInstall ? ['Install', run('install', {sha256}), true] : ['Allow installing', run('permission')] : u.available ? ['Download', run('download', {sha256}), true] : ['Check', run('check')];
  return html`<${Row} label=${u.available || u.ready ? `Version ${next?.versionName}${next?.size ? ` · ${bytes(next.size)}` : ''}` : 'Updates'} hint=${u.message || 'Checked when you open the app.'}>${action && html`<${Button} size="sm" kind=${action[2] ? 'primary' : 'secondary'} busy=${busy} onClick=${action[1]}>${action[0]}<//>`}<//>
    ${part != null && html`<div class="meter wide" role="progressbar" aria-label="Download" aria-valuenow=${Math.round(part)}><i style=${{width: part + '%'}}/></div>`}
    ${next?.notes && html`<details class="notes"><summary>What is new</summary><pre>${next.notes}</pre></details>`}
    ${'prereleases' in u && html`<${Row} label="Early versions" hint="New features sooner, with more rough edges."><${Switch} label="Early versions" disabled=${!!u.busy} checked=${u.prereleases} onChange=${on => run('configure', {repository: u.repository, prereleases: on})()}/><//>`}`;
}
const Link = ({to, children}) => html`<button type="button" class="set-link" onClick=${() => openLink(HOME + to)}><span class="grow">${children}</span><${Icon} name="external" size="sm"/></button>`;
export function About({at}) {
  const {version, pc} = useStore(s => ({version: s.engine.version, pc: s.engine.platform === 'pc'}));
  return html`<div class="about"><${Logo} size=${48}/><h3>Ensemble</h3><p>${version && `Version ${version}`}</p></div>
    <${Section} id="updates" at=${at}>${pc ? html`<${Row} label="Updates" hint="Install a newer version over this one. Your chats stay."><${Button} size="sm" onClick=${() => openLink(HOME + '/releases')}>See versions<//><//>` : html`<${Updates}/>`}<//>
    <${Section} id="help" at=${at}><${Link} to="/issues/new">Report a problem<//><${Link} to="/blob/main/THIRD_PARTY_NOTICES.md">Licenses<//><${Link} to="">Source code<//><//>
    <p class="set-note">Ensemble is an independent app, not made by OpenAI, Anthropic or Google. Your messages and files go only to the agents you connect.</p>`;
}
