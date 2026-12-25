/* A new chat: where to work, what to do, and the way back to recent work. */
import {html, useEffect, useState} from '../../vendor/preact.js';
import {act, AGENTS, connected, NAMES, useStore} from '../store.js';
import {call, on} from '../bridge.js';
import {Icon, Mark, Marks} from '../icons.js';
import {Menu, MenuItem, MenuLabel, MenuSep} from '../ui.js';
import {ago, plural} from '../format.js';
import {createProject, openChat, pickProject} from '../shell/actions.js';
import {Composer, compose} from './Composer.js';

export function Home() {
  const s = useStore(({engine: e}) => ({project: e.project, projects: e.projects, threads: e.threads, agents: e.agents}));
  const key = s.project?.key || '', recent = s.threads.filter(t => (t.projectKey || '') === key).sort((a, b) => b.updatedAt - a.updatedAt).slice(0, 4);
  return html`<div class="home">
    <header class="home-head"><${ProjectPicker} project=${s.project} projects=${s.projects}/>${s.project?.branch && html`<span class="home-branch" title="Current branch"><${Icon} name="branch" size="sm"/><span class="truncate">${s.project.branch}</span></span>`}</header>
    <div class="home-composer"><${Composer}/><${Invite} agents=${s.agents}/></div>
    <div class="home-more">
      <${Starters} project=${s.project}/>
      ${recent.length > 0 && html`<section aria-labelledby="recent"><h2 id="recent" class="home-label">Recent${s.project ? ' in ' + s.project.name : ' chats'}</h2><ul>${recent.map(t => html`<li key=${t.id}><button type="button" class="home-row" onClick=${() => openChat(t.id)}>
        <${Icon} name="note" size="sm"/><span class="grow truncate">${t.title}</span><${Marks} agents=${t.members} size="sm" working=${t.status === 'working' ? t.members : []}/>${STATUS[t.status] ? html`<span class="home-status" data-status=${t.status}>${STATUS[t.status]}</span>` : html`<time class="muted tnum">${ago(t.updatedAt)}</time>`}</button></li>`)}</ul></section>`}
    </div></div>`;
}
const STATUS = {working: 'Working', approval: 'Needs you', unread: 'New', error: 'Stopped'};

function ProjectPicker({project, projects}) {
  return html`<${Menu} label="Project" class="project-menu" button=${props => html`<button type="button" class="home-project" ...${props}><${Icon} name=${project ? 'folder' : 'note'}/><span class="truncate">${project?.name || 'No project'}</span><${Icon} name="down" size="sm"/></button>`}>${close => {
    const go = run => () => { close(); run(); };
    return html`${projects.length > 0 && html`<${MenuLabel}>Projects<//>`}
      ${projects.map(p => html`<${MenuItem} key=${p.key} icon="folder" hint=${p.available === false ? 'Folder not found' : p.path.replace(/^\/storage\/emulated\/0\//, '')} checked=${p.key === project?.key} onClick=${go(() => act('project.open', {key: p.key}))}>${p.name}<//>`)}
      <${MenuItem} icon="note" hint="Just a conversation, without files" checked=${!project} onClick=${go(() => act('project.open', {key: ''}))}>No project<//><${MenuSep}/>
      <${MenuItem} icon="folder" onClick=${go(pickProject)}>Open a folder<//><${MenuItem} icon="folderPlus" onClick=${go(createProject)}>New project<//>`;
  }}<//>`;
}

/** Up to three ways in. They fill the composer; nothing is sent until the user does. */
function Starters({project}) {
  const [changed, setChanged] = useState(0);
  useEffect(() => {
    setChanged(0);
    if (!project?.git) return;
    let live = true;
    const look = () => call('git.status').then(({files}) => live && setChanged(files?.length || 0), () => {});
    look(); const off = on('files.changed', look);
    return () => { live = false; off(); };
  }, [project?.key, project?.git]);
  const rows = project ? [
    changed > 0 ? {icon: 'diff', label: `Review ${changed === 1 ? 'the changed file' : 'the ' + plural(changed, 'changed file')}`, text: 'Review my uncommitted changes. Tell me about bugs and risky parts first, then smaller things.'}
      : {icon: 'search', label: 'Find what to fix first', text: 'Look through this project for the most important bug or risk. Explain it and suggest a fix before changing anything.'},
    {icon: 'folder', label: 'Explain how ' + project.name + ' works', text: 'Give me a short tour of this project: what it does, how it is organised, and how to run it.'},
    {icon: 'plus', label: 'Add something new', text: 'I want to add '},
  ] : [
    {icon: 'list', label: 'Plan an idea', text: 'Help me turn this idea into a plan with clear steps: '},
    {icon: 'question', label: 'Explain something', text: 'Explain in simple words: '},
  ];
  return html`<ul class="starters" aria-label="Ways to start">${rows.map(r => html`<li key=${r.label}><button type="button" class="home-row" onClick=${() => compose(r.text)}><${Icon} name=${r.icon} size="sm"/><span class="grow truncate">${r.label}</span></button></li>`)}
    ${!project && html`<li><button type="button" class="home-row" onClick=${pickProject}><${Icon} name="folder" size="sm"/><span class="grow truncate">Open a folder to work on its files</span></button></li>`}</ul>`;
}

/** One quiet line for agents that are not connected yet. */
function Invite({agents}) {
  const off = AGENTS.filter(id => agents[id] && !['connected', 'unknown'].includes(agents[id].state));
  if (!off.length || !connected({agents}).length) return null;
  const busy = off.find(id => agents[id].state === 'connecting');
  if (busy) return html`<p class="invite" role="status"><${Mark} agent=${busy} size="sm" working/><span class="truncate">${agents[busy].detail || 'Connecting ' + NAMES[busy] + '…'}</span></p>`;
  return html`<p class="invite"><span>Work as a team: connect</span>${off.map(id => html`<button key=${id} type="button" class="chip" onClick=${() => act('connect.start', {agent: id})}><${Mark} agent=${id} size="sm"/>${NAMES[id]}</button>`)}</p>`;
}
