/* Pictures and files in the conversation, and the full-screen viewer. */
import {html, createPortal, useRef, useState} from '../../vendor/preact.js';
import {Icon} from '../icons.js';
import {IconButton, useFocusTrap, useLayer} from '../ui.js';
import {act} from '../store.js';
import {bytes, cls} from '../format.js';

const source = image => '/images/' + encodeURIComponent(image.id);
function Viewer({images, start, attached, onClose}) {
  const ref = useRef(), [at, setAt] = useState(start), [large, setLarge] = useState(false), image = images[at];
  useLayer(true, onClose); useFocusTrap(ref);
  const go = step => { setLarge(false); setAt((at + step + images.length) % images.length); };
  const keys = event => { if (images.length > 1 && (event.key === 'ArrowRight' || event.key === 'ArrowLeft')) { event.preventDefault(); go(event.key === 'ArrowRight' ? 1 : -1); } };
  return createPortal(html`<div ref=${ref} class="viewer" role="dialog" aria-modal="true" aria-label=${image.name || 'Image'} tabindex="-1" onKeyDown=${keys}>
    <div class="viewer-bar"><span class="truncate grow">${image.name}</span>${images.length > 1 && html`<span class="tnum muted">${at + 1} of ${images.length}</span>`}
      <${IconButton} icon="download" label="Save image" onClick=${() => act(attached ? 'attachments.export' : 'images.export', {id: image.id, name: image.name})}/><${IconButton} icon="close" label="Close" onClick=${onClose}/></div>
    <div class=${cls('viewer-stage', large && 'large')} onClick=${event => event.target === event.currentTarget && onClose()}><img src=${source(image)} alt=${image.name || 'Image'} title=${large ? 'Fit to the screen' : 'Show at full size'} onClick=${() => setLarge(!large)}/></div>
    ${images.length > 1 && html`<${IconButton} class="viewer-step before" icon="back" label="Previous image" onClick=${() => go(-1)}/><${IconButton} class="viewer-step after" icon="right" label="Next image" onClick=${() => go(1)}/>`}
  </div>`, document.body);
}
function Picture({image, onOpen}) {
  const [gone, setGone] = useState(false);
  if (gone) return html`<div class="picture gone"><${Icon} name="image"/><span>This image is no longer available</span></div>`;
  return html`<button type="button" class="picture" aria-label=${'Open ' + (image.name || 'image')} onClick=${onOpen}><img src=${source(image)} alt=${image.name || ''} loading="lazy" decoding="async" onError=${() => setGone(true)}/></button>`;
}
/** `attached`: the user's own files; the engine keeps those apart from images an agent made. */
export function Pictures({images, attached = false}) {
  const [open, setOpen] = useState(-1);
  return html`<div class=${cls('pictures', images.length > 1 && 'several', attached && 'attached')}>${images.map((image, i) => html`<${Picture} key=${image.id} image=${image} onOpen=${() => setOpen(i)}/>`)}</div>
    ${open >= 0 && html`<${Viewer} images=${images} start=${open} attached=${attached} onClose=${() => setOpen(-1)}/>`}`;
}
export function Attachments({items}) {
  const images = items.filter(item => item.image), files = items.filter(item => !item.image);
  return html`${images.length > 0 && html`<${Pictures} images=${images} attached/>`}
    ${files.length > 0 && html`<ul class="attached-files">${files.map(file => html`<li key=${file.id}><button type="button" title=${'Save ' + file.name} onClick=${() => act('attachments.export', {id: file.id})}><${Icon} name="file" size="sm"/><span class="truncate">${file.name}</span><small class="tnum">${bytes(file.size)}</small></button></li>`)}</ul>`}`;
}
export function Drawing({part}) {
  if (part.state === 'failed') return html`<p class="inline-note"><${Icon} name="warn" size="sm"/>${part.error || 'The image could not be made.'}</p>`;
  if (part.state === 'generating' && !part.images?.length) return html`<div class="picture making" role="status"><${Icon} name="image"/><span class="shimmer">Creating an image</span></div>`;
  return html`<${Pictures} images=${part.images || []}/>`;
}
