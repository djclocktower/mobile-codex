/* The first screen: connect an agent, say where to work, start. Also reached from Settings and the palette. */
import {html, useEffect, useRef, useState} from '../../vendor/preact.js';
import {AGENTS, NAMES, act, connected, get, setUi, useStore} from '../store.js';
import {Button, IconButton} from '../ui.js';
import {Icon, Logo} from '../icons.js';
import {list} from '../format.js';
import {createProject, pickProject} from '../shell/actions.js';
import {Agent} from './Agent.js';
import {pickRepo} from '../github/Repos.js';

export function Choice({icon, label, children, ...rest}) {
  return html`<button type="button" class="choice" ...${rest}><${Icon} name=${icon}/><span class="grow"><b>${label}</b><small>${children}</small></span><${Icon} name="right" size="sm"/></button>`;
}
/** Agents can only work in the phone's own folders when Android allows it. */
function Files() {
  return html`<div class="access"><${Icon} name="lock"/><div class="grow"><b>Allow access to your files</b><p>Agents need it to work in your folders. Android shows a switch for Ensemble: turn it on and come back.</p>
    <${Button} kind="primary" onClick=${() => act('ui.storageAccess')}>Allow<//></div></div>`;
}
function Where({onDone}) {
  const blocked = useStore(({engine}) => engine.platform === 'android' && engine.permissions.allFilesAccess === false);
  const run = make => async () => { if (await make()) onDone(); };
  return html`<div class="choices"><${Choice} icon="fork" label="GitHub repository" onClick=${run(pickRepo)}>Work on your code and send it back<//>
      ${!blocked && html`<${Choice} icon="folder" label="Open a folder" onClick=${run(pickProject)}>Work on something you already have<//>`}
      ${!blocked && html`<${Choice} icon="folderPlus" label="New project" onClick=${run(createProject)}>Start with an empty folder<//>`}</div>${blocked && html`<${Files}/>`}
    <div class="connect-foot"><${Button} kind=${blocked ? 'ghost' : 'secondary'} wide onClick=${onDone}>Start without a project<//><p>You can add one at any time.</p></div>`;
}

export function Connect({first}) {
  // Being new does not end with the first connection: the person decides when to start.
  const [welcome] = useState(first), [where, setWhere] = useState(false), heading = useRef();
  const s = useStore(({engine}) => ({ready: connected(engine), busy: AGENTS.some(id => engine.agents[id]?.state === 'connecting'), project: engine.projects.length > 0}));
  const any = s.ready.length > 0, close = () => setUi({page: null});
  // Holds this screen when the first agent gets connected and the app would otherwise move on.
  useEffect(() => { if (s.busy && !get().ui.page) setUi({page: {name: 'connect'}}); }, [s.busy]);
  useEffect(() => { if (where) heading.current.focus({preventScroll: true}); }, [where]);
  const start = () => welcome && !s.project ? setWhere(true) : close();
  return html`<main class="connect"><div class="connect-page">
    ${where ? html`<${IconButton} icon="back" label="Back" class="connect-back" onClick=${() => setWhere(false)}/>` : !welcome && html`<${IconButton} icon="back" label="Back" class="connect-back" onClick=${close}/>`}
    <header class="connect-head"><${Logo} size=${44}/><h1 ref=${heading} tabindex="-1">${where ? 'Where should they work?' : 'Connect your agents'}</h1>
      <p>${where ? 'Agents read and change the files of one project at a time. Every change can be undone.' : 'Sign in with the plans you already have. One agent is enough to start.'}</p></header>
    ${where ? html`<${Where} onDone=${close}/>` : html`<div class="agents">${AGENTS.map(id => html`<${Agent} key=${id} id=${id} quiet=${any}/>`)}</div>
      <div class="connect-foot" aria-live="polite">${any && html`<${Button} kind="primary" wide onClick=${start}>${welcome ? 'Start' : 'Done'}<//>
        ${s.ready.length < AGENTS.length && html`<p>${welcome ? `${list(AGENTS.filter(id => !s.ready.includes(id)).map(id => NAMES[id]))} can join later.` : ''}</p>`}`}</div>`}
  </div></main>`;
}
