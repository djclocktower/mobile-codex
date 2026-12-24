/* Messages waiting for the agents to finish. */
import {html, useState} from '../../vendor/preact.js';
import {act, NAMES} from '../store.js';
import {Icon, Marks} from '../icons.js';
import {IconButton} from '../ui.js';
import {list} from '../format.js';

export function Queue({threadId, queued, onEdit}) {
  const [busy, setBusy] = useState('');
  if (!queued?.length) return null;
  // Taken out of the queue first, so it can never be sent twice.
  const sendNow = async item => {
    setBusy(item.id);
    if (await act('chat.unqueue', {id: item.id}) !== undefined && await act('chat.send', {text: item.text, attachments: (item.attachments || []).map(f => f.id), to: item.to || [], threadId, now: true}) === undefined) onEdit(item, true);
    setBusy('');
  };
  return html`<ul class="tray queue-tray" aria-label="Queued messages">${queued.map(item => html`<li key=${item.id} class="tray-row">
    ${item.to?.length ? html`<span title=${'Only for ' + list(item.to.map(id => NAMES[id]))}><${Marks} agents=${item.to} size="sm"/></span>` : html`<${Icon} name="clock" size="sm"/>`}
    <button type="button" class="grow truncate queue-text" title="Edit this message" onClick=${() => onEdit(item)}>${item.text || 'Files'}</button>
    <button type="button" class="tray-action" disabled=${!!busy} onClick=${() => sendNow(item)}>Send now</button>
    <${IconButton} size="sm" icon="close" label="Remove from the queue" disabled=${busy === item.id} onClick=${() => act('chat.unqueue', {id: item.id})}/></li>`)}</ul>`;
}
