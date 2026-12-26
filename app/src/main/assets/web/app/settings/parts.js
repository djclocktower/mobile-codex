/* The few pieces every settings page is made of. */
import {html, useEffect, useRef} from '../../vendor/preact.js';
import {Menu, MenuItem} from '../ui.js';
import {Icon} from '../icons.js';

/** `at` is the part someone asked for by name: it scrolls into view. */
export function Section({id, at, title, action, children}) {
  const ref = useRef();
  useEffect(() => { if (at && at === id) ref.current.scrollIntoView({block: 'start'}); }, []);
  return html`<section class="set-section" ref=${ref} aria-label=${title}>${title && html`<div class="set-title"><h3>${title}</h3>${action}</div>`}${children}</section>`;
}
/** A name with its control. `children` is the control. */
export const Row = ({label, hint, children}) => html`<div class="set-row"><span class="grow"><span class="set-label">${label}</span>${hint && html`<small>${hint}</small>`}</span>${children}</div>`;
export function Select({label, value, options, onChange, disabled}) {
  const now = options.find(o => o.value === value);
  return html`<${Menu} label=${label} align="end" button=${props => html`<button type="button" class="select" disabled=${disabled} aria-label=${`${label}: ${now?.label || 'not chosen'}`} ...${props}><span class="truncate">${now?.label || 'Choose'}</span><${Icon} name="down" size="sm"/></button>`}>${close => options.map(o => html`
    <${MenuItem} key=${o.value} checked=${o.value === value} hint=${o.hint} onClick=${() => { close(); if (o.value !== value) onChange(o.value); }}>${o.label}<//>`)}<//>`;
}
