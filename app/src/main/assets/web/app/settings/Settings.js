/* A dialog with its pages on the left; on a phone the list of pages, then one page at a time. */
import {html, useEffect, useRef, useState} from '../../vendor/preact.js';
import {setUi} from '../store.js';
import {Dialog, useLayer, useWide} from '../ui.js';
import {Icon} from '../icons.js';
import {Agents} from './Agents.js';
import {General} from './General.js';
import {Tools} from './Tools.js';
import {About} from './About.js';
import {PAGES} from './pages.js';

const VIEW = {agents: Agents, general: General, tools: Tools, about: About};
export function Settings({page, at}) {
  const wide = useWide('(min-width: 721px)'), [chosen, setChosen] = useState(page || null), body = useRef(), first = useRef(true);
  const open = chosen || (wide ? 'agents' : null), now = PAGES.find(p => p.id === open), View = VIEW[open], back = () => setChosen(null);
  useLayer(!wide && !!open, back);
  useEffect(() => { if (first.current) { first.current = false; return; } body.current?.closest('.dialog-body').scrollTo(0, 0); }, [open]);
  const pages = html`<nav class="set-nav" aria-label="Settings">${PAGES.map(p => html`<button key=${p.id} type="button" aria-current=${p.id === open ? 'page' : undefined} onClick=${() => setChosen(p.id)}>
    <${Icon} name=${p.icon}/><span class="grow">${p.label}${!wide && html`<small>${p.about}</small>`}</span>${!wide && html`<${Icon} name="right" size="sm"/>`}</button>`)}</nav>`;
  return html`<${Dialog} title=${wide || !now ? 'Settings' : now.label} width="50rem" full class="settings" onBack=${!wide && now ? back : null} onClose=${() => setUi({page: null})}>
    <div class="set-layout" ref=${body}>${(wide || !now) && pages}${now && html`<div class="set-page" key=${open}>${wide && html`<h2>${now.label}</h2>`}<${View} at=${at}/></div>`}</div><//>`;
}
