/* The conversation: messages, steps, checkpoints, team runs, following and scrolling. */
const {test} = require('node:test'), assert = require('node:assert/strict'), open = require('./chat-kit.cjs')();
const place = page => page.evaluate(() => { const el = document.querySelector('.timeline'); return {top: Math.round(el.scrollTop), gap: Math.round(el.scrollHeight - el.scrollTop - el.clientHeight)}; });
/** The first message on the screen and its distance from the top. */
const looking = page => page.evaluate(() => { const box = document.querySelector('.timeline').getBoundingClientRect(), el = [...document.querySelectorAll('.tl-row')].find(row => row.getBoundingClientRect().bottom > box.top + 1); return [el.dataset.row, Math.round(el.getBoundingClientRect().top - box.top)]; });
const startAnswer = page => page.engine(({state}) => { state.thread.working = true; state.thread.messages.push({id: 'live', role: 'assistant', agent: 'claude', createdAt: Date.now() - 5000, endedAt: 0, status: 'streaming', error: '', text: '', parts: [{id: 'p', type: 'text', text: 'Hello'}], checkpoint: null}); });
const say = (page, times) => page.evaluate(async times => { for (let i = 0; i < times; i++) { window.__mock.send('message.delta', {threadId: window.__mock.state.thread.id, id: 'live', partId: 'p', delta: '\n\nParagraph ' + i}); await new Promise(done => requestAnimationFrame(done)); } await new Promise(done => setTimeout(done, 60)); }, times);

test('an answer reads as text with quiet steps that open to their output and diff', async () => {
  const page = await open('solo'); await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
  assert.equal(await page.locator('.author strong').textContent(), 'Claude');
  assert.deepEqual(await page.locator('.steps-group .step-verb').allTextContents(), ['Searched the project, read 2 files', 'Edited 1 file, created 1, ran 1 command']);
  assert.equal(await page.locator('.output').count(), 0);
  await page.locator('.steps-group > button').nth(1).focus(); await page.keyboard.press('Enter');
  await page.getByRole('button', {name: /Ran npm test/}).click();
  assert.match(await page.locator('.output pre').textContent(), /ok 3 - reports a server error/);
  await page.locator('.output').getByLabel('Copy output').click();
  assert.match(await page.evaluate(() => navigator.clipboard.readText()), /# pass 3/);
  await page.getByRole('button', {name: /Edited src\/forecast\.js/}).click();
  assert.equal(await page.locator('.diff-row.added').count(), 7);
  await page.locator('.reply').getByLabel('Copy answer').click();
  const copied = await page.evaluate(() => navigator.clipboard.readText());
  assert.match(copied, /^I'll look at how/); assert.doesNotMatch(copied, /npm test/);
  assert.deepEqual(page.problems, []);
});

test('a step without output opens its file', async () => {
  const page = await open('solo');
  await page.locator('.steps-group > button').first().click(); await page.getByRole('button', {name: /Read src\/ui\/ForecastPage\.js/}).click();
  assert.deepEqual(await page.ui(), {panel: 'files', panelArg: {path: 'src/ui/ForecastPage.js', line: 0}});
});

test('says what was searched on the web, and nothing when that is unknown', async () => {
  const page = await open('solo');
  await startAnswer(page);
  const line = async (title, state) => {
    await page.engine(({state: now}, step) => { now.thread.messages.at(-1).parts = [{id: 'w', type: 'step', kind: 'web', at: 1, ms: 1, ...step}]; }, {title, state});
    return (await page.locator('.reply').last().locator('.step-line').textContent()).replace(/\s+/g, ' ').trim();
  };
  assert.equal(await line('clocktower rules', 'done'), 'Searched the web for clocktower rules');
  for (const title of ['', 'Search the web']) assert.equal(await line(title, 'done'), 'Searched the web');
  assert.equal(await line('https://example.test/a', 'done'), 'Opened https://example.test/a');
});

test('shows what runs now, then what it came to', async () => {
  const page = await open('solo');
  await startAnswer(page);
  await page.engine(({state}) => { state.thread.messages.at(-1).parts = [{id: 'r', type: 'step', kind: 'read', title: 'a.js', path: 'a.js', state: 'done', at: 1, ms: 1}, {id: 'c', type: 'step', kind: 'command', title: 'npm run build', state: 'running', at: Date.now() - 6000, ms: 0, output: ''}]; });
  const row = page.locator('.reply').last();
  assert.match(await row.locator('.step-line').textContent(), /Running npm run build\s*[67]s/);
  assert.match(await row.locator('.activity').textContent(), /Working\s*\d+s/);
  assert.equal(await page.locator('[role=status]').filter({hasText: 'Claude is working'}).count(), 1);
  await row.locator('.steps-group > button').click(); await row.getByRole('button', {name: /Running npm run build/}).last().click();
  await page.evaluate(() => window.__mock.send('step.delta', {threadId: 'th1', id: 'live', partId: 'c', delta: '\u001b[32m' + Array.from({length: 60}, (_, i) => 'line ' + i).join('\n') + '\u001b[0m\n10%\r100%\n'})); await page.waitForTimeout(80);
  const out = row.locator('.output pre');
  assert.match(await out.textContent(), /^line 0[^]*line 59\n100%$/);
  assert.equal(await out.evaluate(el => el.scrollHeight - el.scrollTop - el.clientHeight < 2), true, 'the end is in view');
  await page.engine(({state}) => { const m = state.thread.messages.at(-1); Object.assign(m.parts[1], {state: 'failed', exitCode: 2, ms: 6000}); m.parts.push({id: 't', type: 'text', text: 'It failed.'}); Object.assign(m, {status: 'complete', endedAt: Date.now()}); state.thread.working = false; });
  assert.match(await row.locator('.steps-group > button').textContent(), /Read 1 file, ran 1 command\s*1 failed/);
  assert.equal(await row.locator('.activity').count(), 0);
  assert.deepEqual(page.problems, []);
});

test('says when the user has to answer', async () => {
  const page = await open('approval');
  assert.equal(await page.locator('.activity.waiting span').first().textContent(), 'Waiting for your answer');
});

test('undoes a turn after asking, and brings it back', async () => {
  const page = await open('solo'), changed = page.locator('.changed');
  assert.match(await changed.locator('.changed-toggle').textContent(), /3 files changed\+34−6/);
  await changed.locator('.changed-toggle').click();
  assert.equal(await changed.locator('li').count(), 3);
  await changed.getByRole('button', {name: /errors\.js/}).click();
  assert.deepEqual(await page.ui(), {panel: 'changes', panelArg: {checkpoint: 'cp1', path: 'src/errors.js'}});
  await changed.getByRole('button', {name: 'Undo'}).click(); await page.getByRole('button', {name: 'Cancel'}).click();
  assert.deepEqual(await page.calls('checkpoint.undo'), []);
  await changed.getByRole('button', {name: 'Undo'}).click(); await page.getByRole('button', {name: 'Undo changes'}).click();
  await changed.getByText('3 files put back').waitFor();
  assert.deepEqual(await page.calls('checkpoint.undo'), [{id: 'cp1'}]);
  await changed.getByRole('button', {name: 'Bring back'}).click(); await changed.getByText('3 files changed').waitFor();
  assert.deepEqual(await page.calls('checkpoint.redo'), [{id: 'cp1'}]);
  await page.engine(({state}) => { state.thread.messages.at(-1).checkpoint.canUndo = false; });
  assert.equal(await changed.getByRole('button', {name: 'Undo'}).count(), 0);
  await changed.getByText('can no longer be undone').waitFor();
  assert.deepEqual(page.problems, []);
});

test('names files that nobody explains, and leaves them alone unless asked', async () => {
  const page = await open('solo'), changed = page.locator('.changed'), undo = async () => { await changed.getByRole('button', {name: 'Undo'}).click(); };
  await page.engine(({state}) => { const c = state.thread.messages.at(-1).checkpoint; c.files[1].unsure = true; c.left = ['data.csv', 'sub/']; });
  await changed.getByText('data.csv and sub/ changed too. Undo leaves them as they are.').waitFor();
  const name = await page.evaluate(() => window.__mock.state.thread.messages.at(-1).checkpoint.files[1].path);
  await undo(); const dialog = page.getByRole('dialog');
  assert.match(await dialog.textContent(), /2 files will go back/); assert.ok((await dialog.textContent()).includes(`Also undo ${name}. No step here changed it, so it may be yours.`));
  await dialog.getByRole('button', {name: 'Undo changes'}).click(); await changed.getByText('2 files put back').waitFor();
  await changed.getByRole('button', {name: 'Bring back'}).click(); await undo(); assert.equal(await dialog.getByRole('checkbox').isChecked(), false, 'asked anew each time');
  await dialog.getByRole('checkbox').check(); await dialog.getByRole('button', {name: 'Undo changes'}).click(); await changed.getByText('3 files put back').waitFor();
  assert.deepEqual(await page.calls('checkpoint.undo'), [{id: 'cp1'}, {id: 'cp1', all: true}]);
  await page.engine(({state}) => { const c = state.thread.messages.at(-1).checkpoint; Object.assign(c, {undone: false, all: false, canUndo: false, files: [], left: ['data.csv']}); });
  await page.getByText('data.csv changed, but cannot be undone here.').waitFor();
  assert.deepEqual(page.problems, []);
});

test('continues in a new chat from an answer', async () => {
  const page = await open('solo'), id = await page.evaluate(() => window.__mock.state.thread.messages.at(-1).id);
  await page.getByLabel('Continue in a new chat from here').click();
  assert.deepEqual(await page.calls('chat.fork'), [{id: 'th1', messageId: id}]);
});

test('asks an earlier question again with other words, in a new chat', async () => {
  const page = await open('errors'), before = await page.evaluate(() => window.__mock.state.thread.messages[1].id);
  await page.getByLabel('Edit and ask again in a new chat').nth(1).click();
  await page.waitForFunction(() => document.querySelector('.composer textarea')?.value === 'Claude, take over please');
  assert.deepEqual(await page.calls('chat.fork'), [{id: 'th1', messageId: before}]);
  assert.deepEqual(await page.calls('chat.send'), []);
  const first = await open('errors');
  await first.getByLabel('Edit and ask again in a new chat').first().click();
  await first.waitForFunction(() => document.querySelector('.composer textarea')?.value === 'Refactor the map layer.');
  assert.deepEqual(await first.calls('chat.new'), [{projectKey: 'weather'}]);
  assert.deepEqual([...page.problems, ...first.problems], []);
});

test('an error says what to do next, only at the end of the chat', async () => {
  const page = await open('errors');
  assert.equal(await page.getByRole('button', {name: 'Try again'}).count(), 0);
  await page.getByRole('button', {name: 'Continue', exact: true}).click();
  assert.deepEqual((await page.calls('chat.send'))[0], {threadId: 'th1', text: 'Continue where you stopped.', to: ['claude'], attachments: []});
  const again = await open('errors');
  await again.engine(({state}) => { state.thread.messages.length = 2; });
  await again.getByText('reached its weekly limit').waitFor();
  await again.getByRole('button', {name: 'Ask Gemini'}).click(); await again.waitForTimeout(50);
  assert.deepEqual((await again.calls('chat.send'))[0].to, ['gemini']);
  const retry = await open('errors');
  await retry.engine(({state}) => { state.thread.messages.length = 2; });
  await retry.getByRole('button', {name: 'Try again'}).click(); await retry.waitForTimeout(50);
  assert.deepEqual((await retry.calls('chat.send'))[0], {threadId: 'th1', text: 'Refactor the map layer.', to: ['codex'], attachments: []});
});

test('a team run is one card that shows who does what', async () => {
  const page = await open('team');
  assert.deepEqual(await page.locator('.reply').evaluateAll(all => all.map(el => el.className)), ['reply team']);
  await page.getByText('Three parts can be built side by side').waitFor();
  assert.match(await page.locator('.team-head').textContent(), /Working · 1 of 4 done · 8m/);
  assert.deepEqual(await page.locator('.team-title').allTextContents(), ['Alert rules and storage', 'Alert settings screen', 'Send the notification', 'Try it end to end']);
  const tasks = page.locator('.team-task');
  assert.match(await tasks.nth(0).textContent(), /Claude: Good\. Clean API/);
  assert.match(await tasks.nth(1).textContent(), /Codex is checking the work/);
  assert.match(await tasks.nth(2).textContent(), /Running node --test test\/notify\.test\.js\s*\ds/);
  assert.match(await tasks.nth(3).textContent(), /Starts after “Alert settings screen” and “Send the notification”/);
  await tasks.nth(0).locator('.team-line').click();
  await tasks.nth(0).getByText('Rules are ready.').waitFor(); await tasks.nth(0).getByText('checked the work').waitFor();
  assert.deepEqual(await tasks.nth(0).locator('.note-names').allTextContents(), ['Claude to Codex', 'Codex to Claude']);
  await page.getByRole('button', {name: /3 notes/}).click();
  assert.equal(await page.locator('.team-talk li').count(), 3);
  await tasks.nth(2).locator('.team-line').click(); await tasks.nth(2).getByRole('button', {name: 'Stop this task'}).click();
  await tasks.nth(2).getByRole('button', {name: 'Try again'}).click();
  assert.deepEqual([await page.calls('team.stopTask'), await page.calls('team.retryTask')], [[{runId: 'run1', taskId: 't3'}], [{runId: 'run1', taskId: 't3'}]]);
  await page.getByRole('button', {name: 'Show team'}).click();
  assert.deepEqual(await page.ui(), {panel: 'team', panelArg: {runId: 'run1'}});
  assert.deepEqual(page.problems, []);
});

test('a finished run ends with the lead\'s answer and one checkpoint; a run without tasks is a normal answer', async () => {
  const page = await open('team-done');
  assert.deepEqual(await page.locator('.reply').evaluateAll(all => all.map(el => el.className)), ['reply team', 'reply']);
  assert.equal(await page.locator('.changed').count(), 1);
  assert.match(await page.locator('.reply').last().textContent(), /Weather alerts are in\.[^]*4 files changed/);
  await page.engine(({state}) => { state.thread.messages.pop(); Object.assign(state.thread.runs[0], {status: 'stopped', note: 'You stopped the team.'}); });
  assert.match(await page.locator('.reply.team').textContent(), /Stopped[^]*You stopped the team\.[^]*4 files changed/);
  await page.engine(({state}) => { state.thread.runs[0].tasks = []; state.thread.messages.length = 2; });
  assert.equal(await page.locator('.team-card').count(), 0); assert.equal(await page.locator('.reply').count(), 1);
});

test('follows a growing answer until the reader scrolls up', async () => {
  const page = await open('long'); await startAnswer(page);
  await say(page, 30); assert.equal((await place(page)).gap, 0);
  await page.mouse.move(600, 300); await page.mouse.wheel(0, -90);
  // The browser may take a moment to scroll: all of it has to be over before the position counts.
  for (let i = 0; i < 100 && (await place(page)).gap < 90; i++) await page.waitForTimeout(20);
  const {top, gap} = await place(page); assert.equal(gap, 90); await say(page, 30);
  assert.equal((await place(page)).top, top, 'the text the reader looks at does not move');
  await page.getByRole('button', {name: 'Jump to latest'}).click(); await page.waitForTimeout(700);
  assert.equal((await place(page)).gap, 0); assert.equal(await page.locator('.jump').count(), 0);
  await say(page, 10); assert.equal((await place(page)).gap, 0);
  assert.deepEqual(page.problems, []);
});

test('streaming does not redraw the messages before it', async () => {
  const page = await open('long'); await startAnswer(page);
  const touched = await page.evaluate(async () => {
    const rows = [...document.querySelectorAll('.tl-row')].slice(0, -1), records = []; new MutationObserver(all => records.push(...all)).observe(document.querySelector('.timeline-inner'), {childList: true, subtree: true, characterData: true, attributes: true});
    for (let i = 0; i < 20; i++) { window.__mock.send('message.delta', {threadId: window.__mock.state.thread.id, id: 'live', partId: 'p', delta: ' word'}); await new Promise(done => requestAnimationFrame(done)); }
    await new Promise(done => setTimeout(done, 50));
    return [records.length > 0, records.filter(record => rows.some(row => row.contains(record.target))).length];
  });
  assert.deepEqual(touched, [true, 0]);
});

test('opening a step keeps it in place, also at the end of the chat', async () => {
  const page = await open('long'), button = page.locator('.steps-group > button').last();
  await button.scrollIntoViewIfNeeded(); await page.waitForTimeout(50);
  const before = (await button.boundingBox()).y; await button.click(); await page.waitForTimeout(80);
  assert.ok(Math.abs((await button.boundingBox()).y - before) <= 1);
});

test('older messages load above without moving what is read, and a chat reopens where it was left', async () => {
  const page = await open('long');
  assert.equal(await page.locator('.tl-row').count(), 120);
  await page.evaluate(() => { document.querySelector('.timeline').scrollTop = 1500; }); await page.waitForTimeout(50);
  assert.deepEqual(await page.calls('chat.history'), []);
  await page.evaluate(() => { document.querySelector('.timeline').scrollTop = 300; });
  const before = await page.evaluate(() => new Promise(done => requestAnimationFrame(done))).then(() => looking(page));
  await page.waitForFunction(() => document.querySelectorAll('.tl-row').length === 122); await page.waitForTimeout(80);
  const after = await looking(page);
  assert.equal(after[0], before[0]); assert.ok(Math.abs(after[1] - before[1]) <= 1, JSON.stringify([before, after]));
  assert.equal(await page.locator('.older').count(), 0);

  await page.evaluate(() => { const {state, publish} = window.__mock; window.first = state.thread; state.thread = {...state.thread, id: 'other', messages: state.thread.messages.slice(0, 2)}; publish(); }); await page.waitForTimeout(100);
  assert.equal((await place(page)).gap, 0);
  await page.evaluate(() => { window.__mock.state.thread = window.first; window.__mock.publish(); }); await page.waitForTimeout(100);
  const back = await looking(page);
  assert.equal(back[0], before[0]); assert.ok(Math.abs(back[1] - before[1]) <= 1);
});

test('pictures open full screen and close with Escape or back', async () => {
  const page = await open('solo', {phone: true});
  await page.engine(({state}) => { state.thread.messages = [{id: 'u', role: 'user', text: 'Like this', createdAt: 1, status: 'complete', to: [], attachments: [{id: 'i1', name: 'one.png', mime: 'image/png', size: 10, image: true}, {id: 'i2', name: 'two.png', mime: 'image/png', size: 10, image: true}, {id: 'f', name: 'notes.pdf', mime: 'application/pdf', size: 2048, image: false}]},
    {id: 'm', role: 'assistant', agent: 'codex', createdAt: 1, endedAt: 2, status: 'complete', text: '', parts: [{id: 'g', type: 'image', state: 'completed', images: [{id: 'made', name: 'made.png', mime: 'image/png'}]}], checkpoint: null}]; });
  await page.getByRole('button', {name: 'Open one.png'}).click();
  const viewer = page.getByRole('dialog'); await viewer.getByText('1 of 2').waitFor();
  await page.keyboard.press('ArrowRight'); assert.equal(await viewer.locator('img').getAttribute('src'), '/images/i2');
  await viewer.getByLabel('Save image').click();
  assert.deepEqual((await page.calls('attachments.export')).map(a => a.id), ['i2']);
  await page.keyboard.press('Escape'); assert.equal(await viewer.count(), 0);
  await page.getByRole('button', {name: 'Open made.png'}).click(); await viewer.waitFor(); await page.waitForTimeout(50);
  assert.equal(await page.evaluate(() => window.ensembleBack()), true); await page.waitForTimeout(50);
  assert.equal(await viewer.count(), 0);
  await page.getByRole('button', {name: /notes\.pdf/}).click();
  assert.equal((await page.calls('attachments.export')).at(-1).id, 'f');
  assert.deepEqual(page.problems, []);
});

test('a long question is shortened and can be opened', async () => {
  const page = await open('solo', {phone: true});
  await page.engine(({state}) => { state.thread.messages[0].text = 'line\n'.repeat(60); });
  const box = page.locator('.bubble-text'), short = (await box.boundingBox()).height;
  await page.getByRole('button', {name: 'Show all'}).click();
  assert.ok((await box.boundingBox()).height > short * 3);
});

test('everything fits a 320 px phone, also with a team at work', async () => {
  for (const scene of ['team-done', 'solo', 'errors']) {
    const page = await open(scene, {phone: true, width: 320, height: 640});
    for (const button of await page.locator('.team-line, .steps-group > button, .changed-toggle').all()) await button.click();
    assert.equal(await page.evaluate(() => { const el = document.querySelector('.timeline'); return el.scrollWidth <= el.clientWidth; }), true, scene);
  }
});
