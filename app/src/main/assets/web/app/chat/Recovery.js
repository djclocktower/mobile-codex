/* Chats that could not be read: single ones beside all the others, or the whole list of an earlier version. Nothing is lost, and one button goes on. */
import {html, useState} from '../../vendor/preact.js';
import {act, toast} from '../store.js';
import {Icon} from '../icons.js';
import {Button} from '../ui.js';
import {few, plural} from '../format.js';

const KEPT = 'What is damaged is kept, and your projects are not touched.';
function words({reason, copy, chats, damaged = []}) {
  if (reason === 'space') return ['Your chats need more free space', 'This version stores them in a new way. Free some space on this device, then try again. Your chats are safe.', 'Try again', 'Your chats are back.'];
  if (reason === 'list') return copy
    ? ['Your chats could not be read', `The app has a good copy with ${plural(chats, 'chat')}. The last changes may be missing in it. ${KEPT}`, 'Restore my chats', 'Your chats are back.']
    : ['Your chats could not be read', `There is no good copy to bring back, only an empty list to go on with. ${KEPT}`, 'Start with an empty list', 'You can start again.'];
  const one = damaged.length === 1, names = few(damaged.map(title => `“${title || 'Untitled'}”`)), title = `${plural(damaged.length, 'chat')} could not be read`;
  if (!chats) return [title, `There is no good copy of ${names}. ${one ? 'It goes' : 'They go'} from the list. ${KEPT}`, 'Go on without', 'Done.'];
  return [title, `The app has a good copy of ${chats === damaged.length ? names : `${chats} of them`}. The last changes may be missing in it. ${KEPT}`, one ? 'Restore this chat' : 'Restore these chats', one ? 'Your chat is back.' : 'Your chats are back.'];
}
export function Recovery(props) {
  const [busy, setBusy] = useState(false), [title, text, button, done] = words(props);
  const restore = async () => { setBusy(true); if (await act('sessions.recover', {copy: props.copy})) toast(done, {tone: 'success'}); setBusy(false); };
  return html`<section class="recovery" role="alert"><${Icon} name="warn"/>
    <div class="grow"><h2>${title}</h2><p>${text}</p></div>
    <${Button} kind="primary" busy=${busy} onClick=${restore}>${button}<//></section>`;
}
