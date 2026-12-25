/* Shared controls. Area modules use these instead of making their own. */
import {html, useState, useEffect, useLayoutEffect, useRef, useCallback, createPortal, useId} from '../vendor/preact.js';
import {Icon, Mark} from './icons.js';
import {cls} from './format.js';
import {useToasts, dismissToast} from './store.js';

export function Button({kind = 'secondary', size = '', icon, busy = false, wide = false, class: extra = '', children, ...rest}) {
  return html`<button type="button" class=${cls('btn', kind, size, wide && 'wide', extra)} ...${rest} disabled=${rest.disabled || busy}>
    ${busy ? html`<span class="spinner"/>` : icon && html`<${Icon} name=${icon}/>`}${children}</button>`;
}
/** Always give `label`: it is the accessible name and the tooltip. */
export function IconButton({icon, label, size = '', class: extra = '', children, ...rest}) {
  return html`<button type="button" class=${cls('icon-btn', size, extra)} aria-label=${label} title=${label} ...${rest}>${children || html`<${Icon} name=${icon}/>`}</button>`;
}
export const Spinner = () => html`<span class="spinner" role="status" aria-label="Working"/>`;
export function Switch({checked, onChange, label, disabled}) {
  return html`<button type="button" class="switch" role="switch" aria-checked=${String(!!checked)} aria-label=${label} disabled=${disabled} onClick=${() => onChange(!checked)}/>`;
}
export function Segmented({value, options, onChange, label}) {
  return html`<div class="segmented" role="radiogroup" aria-label=${label}>${options.map(o => html`<button key=${o.value} type="button" role="radio" aria-checked=${String(o.value === value)} onClick=${() => onChange(o.value)}>${o.icon && html`<${Icon} name=${o.icon} size="sm"/>`}${o.label}</button>`)}</div>`;
}
export const Field = ({label, hint, children}) => html`<label class="field"><span>${label}</span>${children}${hint && html`<small>${hint}</small>`}</label>`;
export const Empty = ({icon, title, children}) => html`<div class="empty">${icon && html`<${Icon} name=${icon}/>`}<h3>${title}</h3>${children}</div>`;
/** Grey lines where something is about to be. */
export const Skeleton = ({label = 'Loading', lines = 4}) => html`<div class="skeleton" role="status" aria-label=${label}>${Array.from({length: lines}, (_, i) => html`<i key=${i}/>`)}</div>`;
export function DiffStat({additions = 0, deletions = 0}) {
  return html`<span class="diffstat" aria-label=${additions + ' lines added, ' + deletions + ' removed'}>${additions > 0 && html`<span class="add">+${additions}</span>`}${deletions > 0 && html`<span class="del">−${deletions}</span>`}</span>`;
}

/* Back closes the top layer first: Escape on a keyboard, the back gesture on Android. */
const layers = [];
export function useLayer(open, close) {
  const ref = useRef(close); ref.current = close;
  useLayoutEffect(() => {
    if (!open) return;
    const layer = {close: () => ref.current()}; layers.push(layer);
    return () => { layers.splice(layers.indexOf(layer), 1); };
  }, [open]);
}
/** Something is open that has the keyboard: a dialog, a menu, search. */
export const covered = () => !!document.querySelector('[aria-modal="true"],.menu');
export function closeTopLayer() { const top = layers[layers.length - 1]; if (!top) return false; top.close(); return true; }
document.addEventListener('keydown', event => { if (event.key === 'Escape' && !event.defaultPrevented && closeTopLayer()) event.preventDefault(); });

/** Keeps Tab inside `ref` and gives focus back when it goes away. */
export function useFocusTrap(ref, initial) {
  useLayoutEffect(() => {
    const before = document.activeElement, root = ref.current;
    const items = () => [...root.querySelectorAll('button:not(:disabled),[href],input:not(:disabled),textarea:not(:disabled),select:not(:disabled),[tabindex="0"]')].filter(el => el.offsetParent !== null);
    if (initial !== false) (root.querySelector('[autofocus],[data-autofocus]') || root).focus({preventScroll: true});
    const keep = event => {
      if (event.key !== 'Tab') return;
      const all = items(); if (!all.length) return;
      const first = all[0], last = all[all.length - 1];
      if (event.shiftKey && (document.activeElement === first || document.activeElement === root)) { event.preventDefault(); last.focus(); }
      else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
    };
    root.addEventListener('keydown', keep);
    // Unless something else took the focus on purpose.
    return () => { root.removeEventListener('keydown', keep); const now = document.activeElement; if (before?.isConnected && (now === document.body || root.contains(now))) before.focus?.({preventScroll: true}); };
  }, []);
}

/** Swipe something away with a finger, which it follows. `axis` 'x' | 'y', `way` 1 | -1. */
export function useSwipe(ref, on, axis, way, close) {
  const drag = useRef(null);
  if (!on) return {};
  const end = () => {
    const at = drag.current, box = ref.current; drag.current = null; if (!at?.by) return;
    box.style.transition = box.style.transform = '';
    if (at.by * way > 64) close();
  };
  return {
    onTouchStart: e => { drag.current = {x: e.touches[0].clientX, y: e.touches[0].clientY, by: 0, scrolls: axis === 'y' && ref.current.scrollTop > 0}; },
    onTouchMove: e => {
      const at = drag.current; if (!at || at.scrolls) return;
      const dx = e.touches[0].clientX - at.x, dy = e.touches[0].clientY - at.y, along = axis === 'x' ? dx : dy, across = axis === 'x' ? dy : dx;
      if (!at.by && (Math.abs(across) > Math.abs(along) || along * way < -6)) { at.scrolls = true; return; }
      if (Math.abs(along) < 6 && !at.by) return;
      at.by = way * Math.max(0, along * way); ref.current.style.transition = 'none'; ref.current.style.transform = `translate${axis.toUpperCase()}(${at.by}px)`;
    },
    onTouchEnd: end, onTouchCancel: end,
  };
}

/** `full` keeps a tall height on phones. `foot` is a row of buttons. `onBack` puts a back button before the title. */
export function Dialog({title, onClose, onBack, children, foot, width, full = false, class: extra = '', dismissable = true}) {
  const ref = useRef(), id = useId();
  useLayer(true, () => dismissable && onClose());
  useFocusTrap(ref);
  useLayoutEffect(() => { if (width) ref.current.style.setProperty('--dialog', width); }, [width]);
  return createPortal(html`<div class="dialog-scrim" onClick=${e => e.target === e.currentTarget && dismissable && onClose()}>
    <div ref=${ref} class=${cls('dialog', full && 'full', extra)} role="dialog" aria-modal="true" aria-labelledby=${id} tabindex="-1">
      <div class="dialog-head">${onBack && html`<${IconButton} icon="back" label="Back" onClick=${onBack}/>`}<h2 id=${id}>${title}</h2>${dismissable && html`<${IconButton} icon="close" label="Close" onClick=${onClose}/>`}</div>
      <div class="dialog-body">${children}</div>${foot && html`<div class="dialog-foot">${foot}</div>`}
    </div></div>`, document.body);
}

/**
 * A button that opens a menu.
 *   <${Menu} button=${props => html`<button ...${props}>…</button>`} label="More">${close => html`<${MenuItem} …/>`}<//>
 * `align`: 'start' | 'end'. The menu opens above or below, whichever has room; on a phone it is a bottom sheet.
 */
export function Menu({button, children, label, align = 'start', class: extra = '', onOpen}) {
  const [open, setOpen] = useState(false), anchor = useRef();
  const close = useCallback(() => setOpen(false), []);
  return html`${button({ref: anchor, 'aria-haspopup': 'menu', 'aria-expanded': String(open), onClick: () => { if (!open) onOpen?.(); setOpen(!open); }})}
    ${open && html`<${Popover} anchor=${anchor} align=${align} label=${label} class=${extra} onClose=${close}>${typeof children === 'function' ? children(close) : children}<//>`}`;
}
export function Popover({anchor, align = 'start', label, onClose, children, class: extra = '', role = 'menu', focus = true}) {
  const ref = useRef();
  useLayer(true, onClose);
  useFocusTrap(ref, focus);
  const swipe = useSwipe(ref, matchMedia('(max-width: 640px)').matches, 'y', 1, onClose);
  useLayoutEffect(() => {
    const place = () => {
      const box = ref.current, at = anchor.current?.getBoundingClientRect(); if (!box || !at) return;
      const w = box.offsetWidth, h = box.offsetHeight, below = innerHeight - at.bottom, up = below < h + 12 && at.top > below;
      box.style.left = Math.max(8, Math.min(innerWidth - w - 8, align === 'end' ? at.right - w : at.left)) + 'px';
      box.style.top = (up ? Math.max(8, at.top - h - 6) : Math.min(innerHeight - h - 8, at.bottom + 6)) + 'px';
      box.style.setProperty('--pop', up ? '4px' : '-4px');
    };
    place(); addEventListener('resize', place);
    const observer = new ResizeObserver(place); observer.observe(ref.current);
    return () => { removeEventListener('resize', place); observer.disconnect(); };
  }, []);
  const move = event => {
    if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key) || /^(INPUT|TEXTAREA)$/.test(event.target.tagName) && !event.key.startsWith('Arrow')) return;
    const items = [...ref.current.querySelectorAll('.menu-item:not(:disabled)')]; if (!items.length) return;
    event.preventDefault();
    const now = items.indexOf(document.activeElement);
    items[event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1 : event.key === 'ArrowDown' ? (now + 1) % items.length : (now <= 0 ? items.length : now) - 1].focus();
  };
  return createPortal(html`<div class="menu-scrim" onClick=${onClose} onContextMenu=${e => { e.preventDefault(); onClose(); }}/>
    <div ref=${ref} class=${cls('menu', extra)} role=${role} aria-label=${label} tabindex="-1" onKeyDown=${move} ...${swipe}>${children}</div>`, document.body);
}
/** `checked` draws a tick at the end; leave it out for a plain command. */
export function MenuItem({icon, mark, hint, checked, danger, children, ...rest}) {
  return html`<button type="button" class=${cls('menu-item', danger && 'danger')} role=${checked === undefined ? 'menuitem' : 'menuitemradio'} aria-checked=${checked === undefined ? undefined : String(!!checked)} ...${rest}>
    ${icon && html`<${Icon} name=${icon}/>`}${mark && html`<${Mark} agent=${mark} size="sm"/>`}<span class="grow">${children}${hint && html`<small>${hint}</small>`}</span>${checked && html`<${Icon} name="check" size="sm"/>`}</button>`;
}
export const MenuLabel = ({children}) => html`<div class="menu-label">${children}</div>`;
export const MenuSep = () => html`<div class="menu-sep" role="separator"/>`;

/* `await ask({...})` instead of window.confirm / window.prompt. Resolves to null when dismissed, to 'other' for the second choice, and with `check: 'Also …'` to `{checked}`. */
let openAsk = null;
export const ask = options => new Promise(resolve => openAsk ? openAsk({...options, resolve}) : resolve(null));
export function AskHost() {
  const [request, setRequest] = useState(null), [value, setValue] = useState(''), [checked, setChecked] = useState(false);
  useEffect(() => { openAsk = next => { setValue(next.value || ''); setChecked(false); setRequest(next); }; return () => { openAsk = null; }; }, []);
  if (!request) return null;
  const done = result => { setRequest(null); request.resolve(result); };
  const input = request.input != null, ok = !input || value.trim();
  return html`<${Dialog} title=${request.title} width="24rem" onClose=${() => done(null)} foot=${html`<${Button} kind="ghost" onClick=${() => done(request.other ? 'other' : null)}>${request.other || 'Cancel'}<//>
      <${Button} kind=${request.danger ? 'danger' : 'primary'} disabled=${!ok} onClick=${() => done(input ? value.trim() : request.check ? {checked} : true)} data-autofocus=${!input}>${request.confirm || 'OK'}<//>`}>
    ${request.message && html`<p class="muted">${request.message}</p>`}
    ${request.check && html`<label class="ask-check"><input type="checkbox" checked=${checked} onChange=${e => setChecked(e.target.checked)}/><span>${request.check}</span></label>`}
    ${input && html`<input class="input" autofocus value=${value} placeholder=${request.input} aria-label=${request.input || request.title} onInput=${e => setValue(e.target.value)} onKeyDown=${e => { if (e.key === 'Enter' && ok) { e.preventDefault(); done(value.trim()); } }}/>`}<//>`;
}

export function Toasts() {
  const items = useToasts();
  return html`<div class="toasts" role="status" aria-live="polite">${items.map(t => html`<div key=${t.id} class="toast">${t.tone === 'error' && html`<${Icon} name="warn" size="sm"/>`}${t.tone === 'success' && html`<${Icon} name="check" size="sm"/>`}<span>${t.message}</span>${t.action && html`<button type="button" onClick=${() => { t.action.run(); dismissToast(t.id); }}>${t.action.label}</button>`}</div>`)}</div>`;
}
/** Redraws every `ms` while `on`, for running clocks. */
export function useNow(on, ms = 1000) {
  const [now, set] = useState(Date.now());
  useEffect(() => { if (!on) return; set(Date.now()); const timer = setInterval(() => set(Date.now()), ms); return () => clearInterval(timer); }, [on, ms]);
  return now;
}
/** From this width on, the side panel stands beside the chat instead of over it. */
export const DOCKED = '(min-width: 1100px)';
export function useWide(query = '(min-width: 900px)') {
  const [wide, set] = useState(() => matchMedia(query).matches);
  useEffect(() => { const list = matchMedia(query), change = () => set(list.matches); list.addEventListener('change', change); change(); return () => list.removeEventListener('change', change); }, [query]);
  return wide;
}
