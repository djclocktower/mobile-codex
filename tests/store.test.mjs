/* The screen's store: what keeps long, streaming chats cheap to draw. */
import {test} from 'node:test';
import assert from 'node:assert/strict';
globalThis.window = {matchMedia: () => null};
globalThis.localStorage = {getItem: () => null, setItem() {}};
globalThis.document = {hidden: true, documentElement: {dataset: {}}};
const {reconcile, patchPart, patchCheckpoint, boot, get, loadOlder} = await import('../app/src/main/assets/web/app/store.js');
const {plural, duration, bytes, few} = await import('../app/src/main/assets/web/app/format.js');

const chat = () => [{id: 'a', role: 'user', text: 'Hi'}, {id: 'b', role: 'assistant', parts: [{id: 'p', type: 'text', text: 'He'}]}];
test('an identical snapshot keeps every object, so nothing is drawn again', () => {
  const before = {messages: chat(), ready: true};
  assert.equal(reconcile(before, {messages: chat(), ready: true}), before);
});
test('only the changed message and its parents are replaced', () => {
  const before = {messages: chat()}, after = {messages: chat()};
  after.messages[1].parts[0].text = 'Hello';
  const next = reconcile(before, after);
  assert.notEqual(next, before); assert.equal(next.messages[0], before.messages[0]); assert.equal(next.messages[1].parts[0].text, 'Hello');
});
test('messages are matched by id when older ones are dropped from the front', () => {
  const before = chat(), next = reconcile(before, [chat()[1]]);
  assert.equal(next.length, 1); assert.equal(next[0], before[1]);
});
test('removed fields and shorter lists do not survive', () => {
  assert.deepEqual(reconcile({a: 1, b: 2}, {a: 1}), {a: 1});
  assert.deepEqual(reconcile([1, 2], [1]), [1]);
  assert.deepEqual(reconcile({a: [1]}, {a: null}), {a: null});
});
test('streamed text is appended to its part and other messages are untouched', () => {
  const before = chat(), next = patchPart(before, {id: 'b', partId: 'p', delta: 'llo'}, 'text');
  assert.equal(next[1].parts[0].text, 'Hello'); assert.equal(next[0], before[0]); assert.equal(before[1].parts[0].text, 'He');
});
test('a part that is not known yet is created at the end', () => {
  const next = patchPart(chat(), {id: 'b', partId: 'new', delta: 'x'}, 'text');
  assert.deepEqual(next[1].parts.at(-1).text, 'x'); assert.equal(next[1].parts.length, 2);
});
test('text for a message that is not on screen is ignored', () => {
  const before = chat(); assert.equal(patchPart(before, {id: 'gone', partId: 'p', delta: 'x'}, 'text'), before);
});
test('undoing an older turn shows on its message too', () => {
  const before = [{id: 'a', checkpoint: {id: 'c1', undone: false, files: []}}, {id: 'b', checkpoint: {id: 'c2', undone: false, files: []}}, {id: 'c'}];
  const next = patchCheckpoint(before, {id: 'c1', undone: true, files: []});
  assert.equal(next[0].checkpoint.undone, true); assert.equal(next[0].checkpoint.files, before[0].checkpoint.files); assert.equal(next[1], before[1]);
  assert.equal(patchCheckpoint(before, {id: 'gone', undone: true}), before);
});
test('a message the reader scrolled back to learns that its turn was undone', async () => {
  const all = Array.from({length: 6}, (_, i) => ({id: 'm' + i, role: 'assistant', text: 't', checkpoint: i ? null : {id: 'c', files: [{path: 'a'}], undone: false, canUndo: true}}));
  // Like the engine: a snapshot has only the last messages.
  const snapshot = () => structuredClone({agents: {}, projects: [], threads: [], approvals: [], thread: {id: 't', messages: all.slice(3), history: {hasMore: true, beforeId: 'm3'}, runs: [], members: []}});
  window.Native = {postMessage(text) {
    const {id, action} = JSON.parse(text), result = action === 'state' ? snapshot() : {messages: structuredClone(all.slice(0, 3)), hasMore: false, beforeId: ''};
    queueMicrotask(() => window.mobileCodexEvent('response', {id, result}));
  }};
  boot(); while (!get().engine?.thread) await new Promise(next => setTimeout(next, 5)); await loadOlder();
  all[0].checkpoint.undone = true; window.mobileCodexEvent('checkpoint.changed', {threadId: 'other', checkpoint: all[0].checkpoint}); assert.equal(get().engine.thread.messages[0].checkpoint.undone, false);
  window.mobileCodexEvent('checkpoint.changed', {threadId: 't', checkpoint: all[0].checkpoint}); window.mobileCodexEvent('state', snapshot());
  assert.equal(get().engine.thread.messages.length, 6); assert.equal(get().engine.thread.messages[0].checkpoint.undone, true);
});
test('numbers read naturally', () => {
  assert.equal(plural(1, 'file'), '1 file'); assert.equal(plural(3, 'file'), '3 files');
  assert.equal(few(['a']), 'a'); assert.equal(few(['a', 'b', 'c', 'd']), 'a, b, c and d'); assert.equal(few(['a', 'b', 'c', 'd', 'e']), 'a, b, c and 2 more');
  assert.match(duration(4200), /4/); assert.match(bytes(2048), /2/);
});

test('previews show the words of an answer, not its marks', async () => {
  const {plain} = await import('../app/src/main/assets/web/app/format.js');
  assert.equal(plain('## Done\n\n- The map shows a **rain layer**, see [the map](src/map.js)\n- `levels` is new'), 'Done The map shows a rain layer, see the map levels is new');
  assert.equal(plain('a * b ** c, snake_case_name and 2 * 3'), 'a * b ** c, snake_case_name and 2 * 3');
  assert.equal(plain(undefined), '');
});
