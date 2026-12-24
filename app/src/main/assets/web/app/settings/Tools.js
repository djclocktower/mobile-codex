/* What agents can use besides the project: skills, plugins, connectors, the phone, developer tools. */
import {html, useCallback, useEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import {act, toast, useStore} from '../store.js';
import {call} from '../bridge.js';
import {Button, Dialog, Field, IconButton, Switch, ask} from '../ui.js';
import {Icon} from '../icons.js';
import {bytes, plural} from '../format.js';
import {openLink} from '../shell/actions.js';
import {rank} from '../shell/search.js';
import {Row, Section} from './parts.js';

const rpc = (method, params = {}) => call('rpc', {method, params});
const Loading = () => html`<div class="skeleton"/><div class="skeleton"/>`;
const failed = error => toast(error.message, {tone: 'error', ms: 6000});
/** Loads a list and keeps it. `reload(true)` also makes Codex look at the disk again. */
function useList(load, deps) {
  const [list, setList] = useState(null), [error, setError] = useState(''), alive = useRef(true);
  const reload = useCallback(force => load(force).then(rows => { if (alive.current) { setList(rows); setError(''); } }, e => { if (alive.current) { setList(old => old || []); setError(e.message); } }), deps);
  useEffect(() => { alive.current = true; reload(); return () => { alive.current = false; }; }, [reload]);
  return [list, reload, error];
}
const Problem = ({error, retry}) => error && html`<p class="set-problem" role="alert">${error} <button type="button" class="link" onClick=${() => retry(true)}>Try again</button></p>`;

function Skills({at, cwds}) {
  const [skills, reload, error] = useList(async force => (await rpc('skills/list', {cwds, ...force && {forceReload: true}})).data.flatMap(entry => entry.skills || []), [cwds]), [all, setAll] = useState(false);
  const add = async () => { const result = await act('skills.import'); if (result?.path) { toast('Skill added.', {tone: 'success'}); reload(true); } };
  const set = (skill, enabled) => rpc('skills/config/write', {path: skill.path, enabled}).then(() => reload(true), failed);
  return html`<${Section} id="skills" at=${at} title="Skills" action=${html`<${Button} size="sm" kind="ghost" icon="plus" onClick=${add}>Add<//>`}>
    <p class="set-note">Know-how for a kind of work, kept in a folder with a SKILL.md file.</p>
    ${!skills ? html`<${Loading}/>` : (all ? skills : skills.slice(0, 6)).map(s => html`<${Row} key=${s.path} label=${s.interface?.displayName || s.name} hint=${s.interface?.shortDescription || s.shortDescription || s.description}><${Switch} label=${s.name} checked=${s.enabled !== false} onChange=${on => set(s, on)}/><//>`)}
    ${skills?.length > 6 && html`<button type="button" class="link" onClick=${() => setAll(!all)}>${all ? 'Show less' : `Show all ${skills.length}`}</button>`}<${Problem} error=${error} retry=${reload}/><//>`;
}

const pluginName = p => p.interface?.displayName || p.name;
function Browse({plugins, onClose, onChange}) {
  const [query, setQuery] = useState(''), [busy, setBusy] = useState('');
  const rows = useMemo(() => { const items = plugins.map(p => ({...p, label: pluginName(p), words: p.interface?.shortDescription})); return query.trim() ? rank(query, items) : items; }, [plugins, query]);
  const install = async plugin => {
    const where = {pluginName: plugin.name, ...plugin.market.path ? {marketplacePath: plugin.market.path} : {remoteMarketplaceName: plugin.market.name}};
    setBusy(plugin.id);
    try {
      const {plugin: detail} = await rpc('plugin/read', where), brings = [detail.skills?.length && plural(detail.skills.length, 'skill'), detail.mcpServers?.length && plural(detail.mcpServers.length, 'connector'), detail.hooks?.length && plural(detail.hooks.length, 'automatic command')].filter(Boolean).join(', ');
      if (await ask({title: `Add ${pluginName(plugin)}?`, message: [detail.description || plugin.interface?.shortDescription, brings && `It adds ${brings}.`].filter(Boolean).join(' '), confirm: 'Add'})) {
        const {appsNeedingAuth = []} = await rpc('plugin/install', where);
        toast(pluginName(plugin) + ' added.', appsNeedingAuth[0]?.installUrl ? {action: {label: 'Connect its account', run: () => openLink(appsNeedingAuth[0].installUrl)}} : {tone: 'success'});
        onChange();
      }
    } catch (error) { failed(error); }
    setBusy('');
  };
  return html`<${Dialog} title="Plugins" width="34rem" full onClose=${onClose}>
    <input class="input" type="search" autofocus placeholder="Search plugins" aria-label="Search plugins" value=${query} onInput=${e => setQuery(e.target.value)}/>
    <div class="browse">${rows.map(p => html`<${Row} key=${p.id} label=${pluginName(p)} hint=${p.interface?.shortDescription}>${p.installed ? html`<span class="muted">Added</span>` : html`<${Button} size="sm" busy=${busy === p.id} disabled=${!!busy} aria-label=${'Add ' + pluginName(p)} onClick=${() => install(p)}>Add<//>`}<//>`)}
      ${!rows.length && html`<p class="set-note">Nothing found.</p>`}</div><//>`;
}
function Plugins({at, cwds, onChange}) {
  const [plugins, reload, error] = useList(async force => (await rpc('plugin/list', {cwds, ...force && {forceRefetch: true}})).marketplaces.flatMap(market => (market.plugins || []).map(p => ({...p, market}))), [cwds]), [browse, setBrowse] = useState(false);
  const changed = () => { reload(); onChange(); }, mine = plugins?.filter(p => p.installed);
  const remove = async p => { if (await ask({title: `Remove ${pluginName(p)}?`, confirm: 'Remove', danger: true})) rpc('plugin/uninstall', {pluginId: p.id}).then(changed, failed); };
  return html`<${Section} id="plugins" at=${at} title="Plugins" action=${plugins?.length > 0 && html`<${Button} size="sm" kind="ghost" icon="search" onClick=${() => setBrowse(true)}>Browse<//>`}>
    <p class="set-note">Ready-made sets of skills and connectors.</p>
    ${!plugins ? html`<${Loading}/>` : mine.map(p => html`<${Row} key=${p.id} label=${pluginName(p)} hint=${p.interface?.shortDescription}>
      <${IconButton} icon="trash" size="sm" label=${'Remove ' + pluginName(p)} onClick=${() => remove(p)}/><${Switch} label=${pluginName(p)} checked=${p.enabled} onChange=${on => rpc('config/value/write', {keyPath: `plugins.${JSON.stringify(p.id)}.enabled`, value: on, mergeStrategy: 'replace'}).then(changed, failed)}/><//>`)}
    <${Problem} error=${error} retry=${reload}/>${browse && html`<${Browse} plugins=${plugins} onClose=${() => setBrowse(false)} onChange=${changed}/>`}<//>`;
}

function AddConnector({onClose, onAdded}) {
  const [name, setName] = useState(''), [address, setAddress] = useState(''), [busy, setBusy] = useState(false), ok = /^[\w-]+$/.test(name) && address.trim();
  const add = async () => {
    const web = /^https?:\/\//i.test(address.trim()), [command, ...args] = address.trim().split(/\s+/);
    setBusy(true);
    try { await rpc('config/value/write', {keyPath: 'mcp_servers.' + name, value: web ? {url: address.trim()} : {command, args}, mergeStrategy: 'replace'}); await rpc('config/mcpServer/reload'); onAdded(); onClose(); }
    catch (error) { failed(error); setBusy(false); }
  };
  return html`<${Dialog} title="Add a connector" width="26rem" onClose=${onClose} foot=${html`<${Button} kind="ghost" onClick=${onClose}>Cancel<//><${Button} kind="primary" busy=${busy} disabled=${!ok} onClick=${add}>Add<//>`}>
    <div class="set-form"><${Field} label="Name" hint="Letters, numbers and dashes"><input class="input" autofocus autocapitalize="off" spellcheck=${false} value=${name} onInput=${e => setName(e.target.value.trim())}/><//>
      <${Field} label="Address or command" hint="From the service’s setup page, for example https://mcp.example.com or npx some-server"><input class="input mono" autocapitalize="off" spellcheck=${false} value=${address} onInput=${e => setAddress(e.target.value)}/><//></div><//>`;
}
/** Names come from Codex's settings at once; how each one is doing can take long when a server does not answer. */
async function connectors(show) {
  const {config} = await rpc('config/read', {includeLayers: false}), own = Object.keys(config.mcp_servers || {});
  if (own.length) show(own.map(name => ({name, own: true, checking: true})));
  const status = await rpc('mcpServerStatus/list', {limit: 100}).then(r => r.data, () => []);
  return [...own.map(name => ({...status.find(s => s.name === name) || {name, toolsError: true}, own: true})), ...status.filter(s => !own.includes(s.name))];
}
function Connectors({at, version}) {
  const [early, setEarly] = useState([]), [servers, reload, error] = useList(() => connectors(setEarly), [version]), [adding, setAdding] = useState(false), rows = servers || early;
  const signIn = name => rpc('mcpServer/oauth/login', {name}).then(r => openLink(r.authorizationUrl), failed);
  const remove = async name => { if (await ask({title: `Remove ${name}?`, confirm: 'Remove', danger: true})) rpc('config/value/write', {keyPath: 'mcp_servers.' + name, value: null, mergeStrategy: 'replace'}).then(() => rpc('config/mcpServer/reload')).then(() => reload(), failed); };
  return html`<${Section} id="connectors" at=${at} title="Connectors" action=${html`<${Button} size="sm" kind="ghost" icon="plus" onClick=${() => setAdding(true)}>Add<//>`}>
    <p class="set-note">Let agents use other services, such as your issue tracker or a database.</p>
    ${!rows.length && !servers ? html`<${Loading}/>` : rows.map(s => { const signedOut = s.authStatus === 'notLoggedIn'; return html`<${Row} key=${s.name} label=${s.name} hint=${s.checking ? 'Checking…' : signedOut ? 'Needs you to sign in' : s.toolsError ? 'Does not answer' : plural(Object.keys(s.tools || {}).length, 'tool')}>
      ${signedOut && html`<${Button} size="sm" onClick=${() => signIn(s.name)}>Sign in<//>`}${s.own && html`<${IconButton} icon="trash" size="sm" label=${'Remove ' + s.name} onClick=${() => remove(s.name)}/>`}<//>`; })}
    <${Problem} error=${error} retry=${reload}/>${adding && html`<${AddConnector} onClose=${() => setAdding(false)} onAdded=${reload}/>`}<//>`;
}

function Phone() {
  const phone = useStore(s => s.engine.phone);
  if (!phone) return null;
  return html`<${Section} title="Phone control"><${Row} label="Let agents use other apps" hint=${phone.connected ? 'They can read the screen, tap and type for you. It turns off when the app closes.' : 'First turn on Ensemble in Android’s accessibility settings.'}>
      ${phone.connected ? html`<${Switch} label="Phone control" checked=${phone.enabled} onChange=${on => act(on ? 'ui.phoneEnable' : 'phone.stop')}/>` : html`<${Button} size="sm" onClick=${() => act('ui.phoneSettings')}>Open settings<//>`}<//>
    ${phone.connected && html`<${Row} label="Floating chat" hint="A small chat that stays on top of other apps."><${Button} size="sm" onClick=${() => act('ui.floatingChat')}>Open<//><//>`}<//>`;
}

const PHASE = {downloading: 'Downloading', verifying: 'Checking the download', extracting: 'Unpacking', checking: 'Checking'};
function Linux() {
  const [linux, setLinux] = useState(null), alive = useRef(true);
  const refresh = () => call('linux.status').then(next => alive.current && setLinux(next), () => {});
  useEffect(() => { refresh(); return () => { alive.current = false; }; }, []);
  useEffect(() => { if (!linux?.busy) return; const timer = setInterval(refresh, 1000); return () => clearInterval(timer); }, [linux?.busy]);
  if (!linux?.supported) return null;
  const run = async (action, args) => { const next = await act('linux.' + action, args); if (next?.state) setLinux(next); else refresh(); };
  const remove = async () => { if (await ask({title: 'Remove the Linux tools?', message: 'Claude and Gemini need them and install them again when you connect. Your projects stay.', confirm: 'Remove', danger: true})) run('remove'); };
  const hint = linux.busy ? `${PHASE[linux.state] || 'Working'}${linux.state === 'downloading' && linux.totalBytes ? ` ${bytes(linux.downloadedBytes)} of ${bytes(linux.totalBytes)}` : ''}` : linux.error || (linux.installed ? 'Installed. Claude and Gemini run in them.' : `Claude and Gemini run in them. Download ${bytes(linux.downloadBytes)}.`);
  return html`<${Row} label="Linux tools" hint=${hint}>${linux.busy ? html`<${Button} size="sm" onClick=${() => run('cancel')}>Cancel<//>` : linux.installed || linux.hasFiles ? html`<${Button} size="sm" onClick=${remove}>Remove<//>` : html`<${Button} size="sm" onClick=${() => run('install')}>Install<//>`}<//>
    ${linux.installed && !linux.busy && html`<${Row} label="Use them for Codex and the terminal too"><${Switch} label="Use Linux for Codex and the terminal" checked=${linux.enabled} onChange=${enabled => run('enable', {enabled})}/><//>`}`;
}
function DevTools({at, pc}) {
  const [result, setResult] = useState(null), [busy, setBusy] = useState(false);
  const check = async () => { setBusy(true); const next = await act('devtools.check'); setBusy(false); if (next) setResult(next); };
  return html`<${Section} id="devtools" at=${at} title="Developer tools">${!pc && html`<${Linux}/>`}
    <${Row} label="Git, Node.js and Python" hint=${pc ? 'The ones installed on this computer.' : 'Included in the app.'}><${Button} size="sm" busy=${busy} onClick=${check}>Check<//><//>
    ${result && html`<ul class="checks" role="status">${(result.checks || []).map(c => html`<li key=${c.name} class=${c.ok ? 'ok' : 'bad'}><${Icon} name=${c.ok ? 'check' : 'warn'} size="sm"/><span>${c.name}</span><code class="truncate">${String(c.output || '').trim().split('\n').pop()}</code></li>`)}</ul>`}<//>`;
}
export function Tools({at}) {
  const s = useStore(({engine}) => ({codex: engine.agents.codex?.state === 'connected', pc: engine.platform === 'pc', path: engine.project?.path || ''})), [version, setVersion] = useState(0);
  const cwds = useMemo(() => s.path ? [s.path] : [], [s.path]);
  return html`${s.codex ? html`<${Skills} key=${'s' + version} at=${at} cwds=${cwds}/><${Plugins} at=${at} cwds=${cwds} onChange=${() => setVersion(v => v + 1)}/><${Connectors} at=${at} version=${version}/>
      <p class="set-note">Skills, plugins and connectors are used by Codex.</p>` : html`<${Section} title="Skills and connectors"><p class="set-note">These belong to Codex. Connect it to add some.</p><//>`}
    <${Phone}/><${DevTools} at=${at} pc=${s.pc}/>`;
}
