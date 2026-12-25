/* Words and actions for what agents did, shared by the conversation and the side panel. */
import {html, useState} from '../vendor/preact.js';
import {NAMES, act, toast} from './store.js';
import {ask} from './ui.js';
import {few, plural} from './format.js';

export const RUN_STATUS = {planning: 'Planning', working: 'Working', reviewing: 'Checking the work', reporting: 'Writing the summary', done: 'Done', stopped: 'Stopped', failed: 'Did not finish'};
export const towards = to => to === 'all' ? 'everyone' : to === 'user' ? 'you' : NAMES[to];

async function restore(checkpoint, back, all) {
  if (await act(back ? 'checkpoint.redo' : 'checkpoint.undo', {id: checkpoint.id, ...(all && {all})}) === undefined) return;
  toast(back ? 'The changes are back.' : 'Changes undone.', {tone: 'success', action: back ? null : {label: 'Bring back', run: () => restore(checkpoint, true)}});
}
const own = files => files.filter(file => !file.unsure);
/** How many files an undone turn put back. */
export const putBack = ({files, all}) => (all ? files : own(files)).length;
/** `const [busy, change] = useUndo(checkpoint, 'the team')`. Asks first, except when it brings changes back. */
export function useUndo(checkpoint, who) {
  const [busy, setBusy] = useState(false), {files, undone} = checkpoint;
  return [busy, async () => {
    // Nothing the agents did explains these, so they may be the user's own work, or that of another chat.
    const sure = own(files).length, unsure = few(files.filter(file => file.unsure).map(file => file.path)), one = files.length - sure === 1;
    const answer = undone || await ask({title: 'Undo these changes?', confirm: 'Undo changes', danger: true,
      message: sure ? `${plural(sure, 'file')} will go back to how ${sure === 1 ? 'it was' : 'they were'} before ${who} started. You can bring the changes back.` : `Nothing ${who} did explains why ${unsure} changed, so this may be your own work. You can bring the changes back.`,
      check: sure > 0 && unsure && `Also undo ${unsure}. No step here changed ${one ? 'it' : 'them'}, so ${one ? 'it' : 'they'} may be yours.`});
    if (!answer) return;
    setBusy(true); await restore(checkpoint, undone, !undone && (!sure || answer.checked)); setBusy(false);
  }];
}
/** What changed too but has no saved copy to go back to. */
export const Left = ({checkpoint: {files, left = []}, class: extra}) => left.length > 0 && html`<p class=${extra}>${few(left)} ${files.length ? `changed too. Undo leaves ${left.length === 1 ? 'it' : 'them'} as ${left.length === 1 ? 'it is' : 'they are'}.` : 'changed, but cannot be undone here.'}</p>`;
const LETTER = {added: 'A', modified: 'M', deleted: 'D', renamed: 'R', untracked: 'A'}, WORD = {added: 'New file', modified: 'Changed', deleted: 'Deleted', renamed: 'Renamed', untracked: 'New file'};
export const FileStatus = ({status}) => html`<span class=${'file-status ' + status} title=${WORD[status]}>${LETTER[status] || 'M'}<span class="sr-only"> ${WORD[status] || 'Changed'}</span></span>`;
