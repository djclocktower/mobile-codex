/* The branch the project is on, and the way to another one. */
import {html, useState} from '../../vendor/preact.js';
import {act} from '../store.js';
import {call} from '../bridge.js';
import {Menu, MenuItem, MenuLabel, MenuSep, Skeleton, ask} from '../ui.js';
import {Icon} from '../icons.js';

const SHOWN = 30;
export function BranchMenu({branch, onChange, class: extra = ''}) {
  const [state, set] = useState(null), [query, setQuery] = useState('');
  const load = () => { set(null); setQuery(''); call('git.branches').then(set, error => set({error: error.message, branches: []})); };
  const go = async (name, create) => { if (await act('git.switch', {branch: name, ...create && {create}}) !== undefined) onChange?.(); };
  const start = async () => { const name = await ask({title: 'New branch', message: 'It starts from what you have now, with changes that are not committed.', input: 'Branch name', confirm: 'Create'}); if (name) go(name.trim().replace(/\s+/g, '-'), true); };
  const rows = (state?.branches || []).filter(b => b.name.toLowerCase().includes(query.trim().toLowerCase()));
  return html`<${Menu} label="Branch" class="branch-menu" onOpen=${load} button=${props => html`<button type="button" class=${'branch-button ' + extra} title=${'Branch ' + branch} aria-label=${'Branch ' + branch} ...${props}><${Icon} name="branch" size="sm"/><span class="truncate">${branch}</span><${Icon} name="down" size="sm"/></button>`}>${close => html`
    <${MenuLabel}>Branch<//>${!state ? html`<${Skeleton} lines=${3}/>` : state.error ? html`<p class="hint">${state.error}</p>` : html`
      ${state.branches.length > 8 && html`<input class="input" type="search" placeholder="Search branches" aria-label="Search branches" value=${query} onInput=${e => setQuery(e.target.value)}/>`}
      ${rows.slice(0, SHOWN).map(b => html`<${MenuItem} key=${b.name} checked=${b.name === state.current} hint=${b.here ? '' : 'On GitHub'} onClick=${() => { close(); if (b.name !== state.current) go(b.name); }}>${b.name}<//>`)}
      ${rows.length > SHOWN && html`<p class="hint">Search to find the other ${rows.length - SHOWN}.</p>`}`}
    <${MenuSep}/><${MenuItem} icon="plus" onClick=${() => { close(); start(); }}>New branch<//>`}<//>`;
}
