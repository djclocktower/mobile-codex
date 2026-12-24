/* The workspace beside the chat: a column on a wide window, a sheet on a small one. */
import {html, useLayoutEffect, useRef} from '../../vendor/preact.js';
import {setUi, useStore} from '../store.js';
import {Icon} from '../icons.js';
import {IconButton, useFocusTrap, useLayer, useWide} from '../ui.js';
import {cls} from '../format.js';
import {Team} from './Team.js';
import {Changes} from './Changes.js';
import {Files} from './Files.js';
import {Terminal} from './Terminal.js';

const TABS = [['team', 'Team', 'team', Team], ['changes', 'Changes', 'diff', Changes], ['files', 'Files', 'folder', Files], ['terminal', 'Terminal', 'terminal', Terminal]];
const close = () => setUi({panel: null, panelArg: null});

const WIDTH = 'ensemble.panelWidth', MIN = 320, root = document.documentElement;
/** The chat always keeps enough room to read, whatever width was saved on a larger screen. */
function setWidth(px) { if (px) root.style.setProperty('--panel-width', `min(${px}px, calc(100vw - 42rem))`); else root.style.removeProperty('--panel-width'); }
function saveWidth(px) { try { if (px) localStorage.setItem(WIDTH, px); else localStorage.removeItem(WIDTH); } catch { /* private window */ } }
try { setWidth(Number(localStorage.getItem(WIDTH)) || 0); } catch { /* private window */ }

function Resizer({panel}) {
  const width = () => Math.round(panel.current.getBoundingClientRect().width);
  const resize = px => { const next = Math.max(MIN, Math.round(px)); setWidth(next); return next; };
  const drag = event => {
    if (event.button) return;
    event.preventDefault();
    const handle = event.currentTarget, right = panel.current.getBoundingClientRect().right;
    let last = 0;
    handle.setPointerCapture(event.pointerId); root.classList.add('resizing');
    const move = e => { last = resize(right - e.clientX); };
    const end = () => { handle.removeEventListener('pointermove', move); root.classList.remove('resizing'); if (last) { last = width(); setWidth(last); saveWidth(last); } };
    handle.addEventListener('pointermove', move); handle.addEventListener('lostpointercapture', end, {once: true});
  };
  const key = event => {
    const step = {ArrowLeft: 24, ArrowRight: -24}[event.key]; if (!step) return;
    event.preventDefault(); saveWidth(resize(width() + step));
  };
  return html`<div class="panel-resizer" role="separator" aria-orientation="vertical" aria-label="Resize panel" title="Drag to resize. Double-click to reset." tabindex="0"
    onPointerDown=${drag} onKeyDown=${key} onDblClick=${() => { setWidth(0); saveWidth(0); }}/>`;
}

/** On a small window the panel covers the chat: it takes the focus, and back closes it. */
function Sheet({panel}) { useLayer(true, close); useFocusTrap(panel); return null; }

export function Panel() {
  const {panel, arg, team} = useStore(({ui, engine}) => ({panel: ui.panel, arg: ui.panelArg, team: engine.thread?.runs?.length > 0}));
  const docked = useWide('(min-width: 1100px)'), ref = useRef(), tabs = useRef();
  // Another chat may have no team; its changes are the closest thing to look at.
  const name = panel === 'team' && !team ? 'changes' : panel, shown = TABS.filter(([id]) => id !== 'team' || team);
  const [, label, , Body] = TABS.find(([id]) => id === name) || TABS[1];
  useLayoutEffect(() => { tabs.current.querySelector('[aria-selected="true"]')?.scrollIntoView({block: 'nearest', inline: 'nearest'}); }, [name]);
  const move = event => {
    const step = {ArrowRight: 1, ArrowLeft: -1}[event.key]; if (!step) return;
    event.preventDefault();
    const at = shown.findIndex(([id]) => id === name), next = shown[(at + step + shown.length) % shown.length][0];
    setUi({panel: next, panelArg: null}); tabs.current.querySelector(`[data-tab="${next}"]`).focus();
  };
  return html`${!docked && html`<div class="panel-scrim" onClick=${close}/>`}
    <aside ref=${ref} class=${cls('panel', !docked && 'sheet')} role=${docked ? 'complementary' : 'dialog'} aria-modal=${docked ? undefined : 'true'} aria-label=${label} tabindex="-1">
      ${docked ? html`<${Resizer} panel=${ref}/>` : html`<${Sheet} panel=${ref}/>`}
      <header class="panel-head">
        <div ref=${tabs} class="panel-tabs" role="tablist" aria-label="Panel" onKeyDown=${move}>${shown.map(([id, text, icon]) => html`<button key=${id} type="button" role="tab" data-tab=${id} id=${'tab-' + id}
          aria-selected=${String(id === name)} aria-controls="panel-body" tabindex=${id === name ? 0 : -1} onClick=${() => setUi({panel: id, panelArg: null})}><${Icon} name=${icon} size="sm"/><span>${text}</span></button>`)}</div>
        <${IconButton} icon="close" label="Close panel" onClick=${close}/>
      </header>
      <div class="panel-body" id="panel-body" role="tabpanel" aria-labelledby=${'tab-' + name}><${Body} key=${name} arg=${arg}/></div>
    </aside>`;
}
