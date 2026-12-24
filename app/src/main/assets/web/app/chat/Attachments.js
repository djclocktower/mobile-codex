/* Files that go with a message: picked, pasted or dropped. The app keeps the bytes; the draft holds their ids. */
import {html, useEffect, useState} from '../../vendor/preact.js';
import {act, get, toast} from '../store.js';
import {call, on} from '../bridge.js';
import {Icon} from '../icons.js';
import {bytes, plural} from '../format.js';
import {draftKey, fromNative, getDraft, nativeKey, setDraft, takeReceipt} from './drafts.js';

function accept(result, fallback) {
  if (!result) return;
  takeReceipt(result.receiptId, 'attachments.ack', () => {
    const key = result.draftKey ? fromNative(result.draftKey) : fallback, draft = getDraft(key), known = new Set(draft.files.map(f => f.id));
    setDraft(key, {adding: [], files: [...draft.files, ...(result.attachments || []).filter(f => f?.id && !known.has(f.id)).map(({id, name, mime, size, image}) => ({id, name, mime, size, image: image?.id || !!image}))]});
    if (result.errors?.length && !result.cancelled) toast(result.errors.join('\n'), {tone: 'error', ms: 6000});
  });
}
const here = () => { const {thread, project} = get().engine; return draftKey(thread, project); };
on('attachments.picked', result => accept(result, here()));
/** Android may restart the screen while its file picker is open; the result waits for us. */
let recovered = false;
export function useRecoveredFiles() {
  useEffect(() => { if (recovered) return; recovered = true; call('attachments.recover').then(result => accept(result, here()), () => {}); }, []);
}
export async function pickFiles(thread, project) { accept(await act('attachments.pick', {draftKey: nativeKey(thread, project)}), draftKey(thread, project)); }

/** Shows the files at once, before the app has stored them. */
export function announce(key, files) {
  const names = [...files].map(f => f.name || 'Image');
  setDraft(key, {adding: names});
  setTimeout(() => { if (getDraft(key).adding === names) { setDraft(key, {adding: []}); toast('The files could not be added. Try again.', {tone: 'error'}); } }, 60e3);
}
/** The PC bridge stores whatever is dropped on the window, so a pasted image is handed over the same way. */
export function pasteFiles(key, files) {
  const data = new DataTransfer(); for (const file of files) data.items.add(file);
  announce(key, files);
  window.dispatchEvent(new DragEvent('drop', {dataTransfer: data, cancelable: true}));
}

export function Thumb({file}) {
  const [broken, setBroken] = useState(false);
  return file.image && !broken ? html`<img src=${'/images/' + (typeof file.image === 'string' ? file.image : file.id)} alt="" onError=${() => setBroken(true)}/>` : html`<span class="file-chip-icon"><${Icon} name=${file.image ? 'image' : 'file'}/></span>`;
}
export function Attachments({draft, onRemove}) {
  if (!draft.files.length && !draft.adding.length) return null;
  return html`<ul class="file-chips" aria-label=${plural(draft.files.length + draft.adding.length, 'attachment')}>
    ${draft.files.map(file => html`<li key=${file.id} class="file-chip"><${Thumb} file=${file}/><span class="file-chip-name"><span class="truncate" title=${file.name}>${file.name}</span><small>${bytes(file.size)}</small></span>
      <button type="button" class="file-chip-remove" aria-label=${'Remove ' + file.name} title="Remove" onClick=${() => onRemove(file.id)}><${Icon} name="close" size="sm"/></button></li>`)}
    ${draft.adding.map(name => html`<li key=${'adding ' + name} class="file-chip adding"><span class="file-chip-icon"><span class="spinner"/></span><span class="file-chip-name"><span class="truncate">${name}</span><small>Adding…</small></span></li>`)}</ul>`;
}
