/* Keyboard shortcuts, and the list of them (Ctrl+/). Ctrl+K and Ctrl+B are handled in main.js. */
import {html, useEffect} from '../../vendor/preact.js';
import {get, setUi} from '../store.js';
import {Dialog} from '../ui.js';
import {newChat, openPage, openSettings, stepChat, togglePanel} from './actions.js';

const MAC = /Mac|iPhone|iPad/.test(navigator.platform);
/** 'mod+shift+o' → ⇧⌘O on a Mac, Ctrl Shift O elsewhere. */
export function Keys({combo}) {
  const names = MAC ? {mod: '⌘', shift: '⇧', enter: '↩'} : {mod: 'Ctrl', shift: 'Shift', enter: 'Enter', esc: 'Esc'};
  return html`<span class="keys">${combo.split('+').map(k => html`<kbd key=${k}>${names[k] || k.toUpperCase()}</kbd>`)}</span>`;
}
const LIST = [
  ['Chats', [['mod+k', 'Search chats, projects and settings'], ['mod+shift+o', 'New chat'], ['mod+shift+[', 'Newer chat'], ['mod+shift+]', 'Older chat']]],
  ['Message', [['enter', 'Send'], ['shift+enter', 'New line'], ['esc', 'Close what is on top']]],
  ['View', [['mod+b', 'Show or hide the sidebar'], ['mod+shift+d', 'Changes'], ['mod+shift+e', 'Files'], ['mod+j', 'Terminal'], ['mod+,', 'Settings'], ['mod+/', 'This list']]],
];
const RUN = {
  '/': () => openPage('shortcuts'), ',': () => openSettings(), j: () => togglePanel('terminal'),
  'shift+KeyO': () => newChat(), 'shift+KeyD': () => togglePanel('changes'), 'shift+KeyE': () => togglePanel('files'),
  'shift+BracketLeft': () => stepChat(-1), 'shift+BracketRight': () => stepChat(1),
};
export function useShortcuts() {
  useEffect(() => {
    const press = event => {
      if (!(event.ctrlKey || event.metaKey) || event.altKey || event.defaultPrevented) return;
      const run = RUN[event.shiftKey ? 'shift+' + event.code : event.key.toLowerCase()];
      // A dialog keeps the keyboard until it is closed.
      if (!run || document.querySelector('[aria-modal="true"]')) return;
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
