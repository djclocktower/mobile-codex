/* Words and actions for what agents did, shared by the conversation and the side panel. */
import {html, useState} from '../vendor/preact.js';
import {NAMES, act, toast} from './store.js';
import {ask} from './ui.js';
import {plural} from './format.js';

export const RUN_STATUS = {planning: 'Planning', working: 'Working', reviewing: 'Checking the work', reporting: 'Writing the summary', done: 'Done', stopped: 'Stopped', failed: 'Did not finish'};
export const towards = to => to === 'all' ? 'everyone' : to === 'user' ? 'you' : NAMES[to];

async function restore(checkpoint, back) {
  if (await act(back ? 'checkpoint.redo' : 'checkpoint.undo', {id: checkpoint.id}) === undefined) return;
  toast(back ? 'The changes are back.' : 'Changes undone.', {tone: 'success', action: back ? null : {label: 'Bring back', run: () => restore(checkpoint, true)}});
}
/** `const [busy, change] = useUndo(checkpoint, 'the team')`. Asks first, except when it brings changes back. */
export function useUndo(checkpoint, who) {
  const [busy, setBusy] = useState(false), {files, undone} = checkpoint;
  return [busy, async () => {
    if (!undone && !await ask({title: 'Undo these changes?', message: `${plural(files.length, 'file')} will go back to how ${files.length === 1 ? 'it was' : 'they were'} before ${who} started. You can bring the changes back.`, confirm: 'Undo changes', danger: true})) return;
    setBusy(true); await restore(checkpoint, undone); setBusy(false);
  }];
}
const LETTER = {added: 'A', modified: 'M', deleted: 'D', renamed: 'R', untracked: 'A'}, WORD = {added: 'New file', modified: 'Changed', deleted: 'Deleted', renamed: 'Renamed', untracked: 'New file'};
export const FileStatus = ({status}) => html`<span class=${'file-status ' + status} title=${WORD[status]}>${LETTER[status] || 'M'}<span class="sr-only"> ${WORD[status] || 'Changed'}</span></span>`;
