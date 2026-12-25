/* The only way to the engine. See docs/architecture.md, "Bridge". */
const waiting = new Map(), listeners = new Map();
let seq = 0;
const page = Math.random().toString(36).slice(2, 8);

export function call(action, args = {}) {
  return new Promise((resolve, reject) => {
    const id = page + '-' + (++seq);
    waiting.set(id, {resolve, reject, action});
    try { window.Native.postMessage(JSON.stringify({id, action, args})); }
    catch (error) { waiting.delete(id); reject(error); }
  });
}
export function on(name, fn) {
  if (!listeners.has(name)) listeners.set(name, new Set());
  listeners.get(name).add(fn);
  return () => listeners.get(name).delete(fn);
}
function emit(name, data) { for (const fn of [...listeners.get(name) || []]) try { fn(data); } catch (error) { console.error(name, error); } }

const early = [];
let open = false;
/** Called once the app has subscribed. Events that came first are replayed in order. */
export function start() { open = true; for (const [name, data] of early.splice(0)) receive(name, data); }
function receive(name, data) {
  if (name === 'response') {
    const request = waiting.get(data.id);
    if (!request) return;
    waiting.delete(data.id);
    if (data.error) { const error = new Error(data.error); error.action = request.action; request.reject(error); } else request.resolve(data.result);
    return;
  }
  if (!open) { early.push([name, data]); return; }
  emit(name, data);
}
window.mobileCodexEvent = receive;
