/* Keyboard shortcuts, and the list of them (Ctrl+/). */
import {html, useLayoutEffect} from '../../vendor/preact.js';
import {get, setUi} from '../store.js';
import {covered, Dialog} from '../ui.js';
import {newChat, openPage, openSettings, stepChat, togglePanel, toggleSidebar} from './actions.js';

const MAC = /Mac|iPhone|iPad/.test(navigator.platform);
/** 'mod+shift+o' → ⇧⌘O on a Mac, Ctrl Shift O elsewhere. */
const NAMES = MAC ? {mod: '⌘', shift: '⇧', enter: '↩'} : {mod: 'Ctrl', shift: 'Shift', enter: 'Enter', esc: 'Esc'};
const names = combo => combo.split('+').map(k => NAMES[k] || k.toUpperCase());
export const Keys = ({combo}) => html`<span class="keys">${names(combo).map(k => html`<kbd key=${k}>${k}</kbd>`)}</span>`;
/** 'Send now' + 'mod+enter' → "Send now (Ctrl+Enter)", for a tooltip. */
export const withKeys = (text, combo) => `${text} (${names(combo).join(MAC ? '' : '+')})`;
const LIST = [
  ['Chats', [['mod+k', 'Search chats, projects and settings'], ['mod+shift+o', 'New chat'], ['mod+shift+[', 'Newer chat'], ['mod+shift+]', 'Older chat']]],
  ['Message', [['enter', 'Send'], ['shift+enter', 'New line'], ['esc', 'Close what is on top']]],
  ['View', [['mod+b', 'Show or hide the sidebar'], ['mod+shift+d', 'Changes'], ['mod+shift+e', 'Files'], ['mod+j', 'Terminal'], ['mod+,', 'Settings'], ['mod+/', 'This list']]],
];
const RUN = {
  k: () => setUi({palette: true}), b: () => toggleSidebar(true),
  '/': () => openPage('shortcuts'), ',': () => openSettings(), j: () => togglePanel('terminal'),
  'shift+KeyO': () => newChat(), 'shift+KeyD': () => togglePanel('changes'), 'shift+KeyE': () => togglePanel('files'),
  'shift+BracketLeft': () => stepChat(-1), 'shift+BracketRight': () => stepChat(1),
};
export function useShortcuts() {
  useLayoutEffect(() => {
    const press = event => {
      if (!(event.ctrlKey || event.metaKey) || event.altKey || event.defaultPrevented) return;
      const run = RUN[event.shiftKey ? 'shift+' + event.code : event.key.toLowerCase()];
      // A dialog keeps the keyboard until it is closed.
      if (!run || covered()) return;
      event.preventDefault(); run();
    };
    addEventListener('keydown', press);
    return () => removeEventListener('keydown', press);
  }, []);
}
export function Shortcuts() {
  return html`<${Dialog} title="Keyboard shortcuts" width="26rem" onClose=${() => get().ui.page?.name === 'shortcuts' && setUi({page: null})}>
    ${LIST.map(([title, rows]) => html`<section key=${title} class="shortcuts"><h3>${title}</h3><dl>${rows.map(([combo, label]) => html`<div key=${combo}><dt>${label}</dt><dd><${Keys} combo=${combo}/></dd></div>`)}</dl></section>`)}<//>`;
}
