/* The list of chats could not be read. Nothing is lost, but nothing works until the user brings back the copy the app keeps. */
import {html, useState} from '../../vendor/preact.js';
import {act, toast} from '../store.js';
import {Icon} from '../icons.js';
import {Button} from '../ui.js';
import {plural} from '../format.js';

export function Recovery({copy, chats}) {
  const [busy, setBusy] = useState(false);
  const restore = async () => { setBusy(true); if (await act('sessions.recover', {copy})) toast(copy ? 'Your chats are back.' : 'You can start again.', {tone: 'success'}); setBusy(false); };
  return html`<section class="recovery" role="alert"><${Icon} name="warn"/>
    <div class="grow"><h2>Your chats could not be read</h2>
      <p>${copy ? `The app has a good copy with ${plural(chats, 'chat')}. The last changes may be missing in it.` : 'There is no good copy to bring back, only an empty list to go on with.'} The damaged file is kept, and your projects are not touched.</p></div>
    <${Button} kind="primary" busy=${busy} onClick=${restore}>${copy ? 'Restore my chats' : 'Start with an empty list'}<//></section>`;
}
