/* App updates. Android downloads and installs them itself; the PC app only knows its version. */
import {useEffect, useReducer} from '../../vendor/preact.js';
import {call, on} from '../bridge.js';

let value = {}, asked = false;
const views = new Set();
const set = next => { if (next?.status && !(next.revision < value.revision)) { value = next; for (const redraw of views) redraw(); } };
on('updates.changed', set);
export function useUpdates() {
  const [, redraw] = useReducer(n => n + 1, 0);
  useEffect(() => { views.add(redraw); if (!asked) { asked = true; call('updates.state').then(set, () => {}); } return () => views.delete(redraw); }, []);
  return value;
}
export const update = async (action, args) => set(await call('updates.' + action, args));
