/* The panel beside the chat, in a real browser against the mock engine. */
'use strict';
const test = require('node:test'), assert = require('node:assert/strict');
const {screens} = require('./browser.cjs');

const PHONE = {viewport: {width: 393, height: 852}, hasTouch: true, isMobile: true}, PC = {viewport: {width: 1360, height: 860}};
const start = screens(test);

/** Runs `run(page)` and fails on any error the page reports. */
async function screen(scene, device, run) {
  const page = await start({scene, platform: device === PC ? 'pc' : 'android', speed: 4}, {context: device});
  await page.waitForSelector('.app');
  page.open = (panel, panelArg = null) => page.evaluate(async patch => (await import('/app/store.js')).setUi(patch), {panel, panelArg}).then(() => page.waitForSelector(panel ? '.panel' : 'body'));
  try {
    await run(page);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true, 'no horizontal scroll');
  } finally { await page.context().close(); }
  assert.deepEqual(page.problems, []);
}
const text = (page, selector) => page.locator(selector).innerText();

test('the board shows who does what, who waits for whom, held files and verdicts', () => screen('team', PHONE, async page => {
  await page.open('team');
  const members = page.locator('.board-member');
  assert.match(await members.nth(0).innerText(), /Claude\s+Lead[\s\S]*Send the notification[\s\S]*Running node --test test\/notify\.test\.js[\s\S]*notify\.js/);
  assert.match(await members.nth(1).innerText(), /Checking Gemini’s work: Alert settings screen/);
  assert.match(await members.nth(2).innerText(), /Waiting for Codex to check “Alert settings screen”/);
  assert.match(await text(page, '.board-head'), /Working[\s\S]*1 of 4 tasks done/);
  // Order of dependency: two side by side, then what needs one of them, then what needs the rest.
  assert.deepEqual(await page.locator('.board-stage-label').allInnerTexts(), ['First, side by side', 'Then', 'Then']);
  assert.match(await page.locator('.board-task').nth(0).innerText(), /Codex · approved by Claude/);
  assert.match(await page.locator('.board-task').nth(3).innerText(), /waits for “Alert settings screen” and “Send the notification”/);
  assert.match(await text(page, '.board-talk'), /Claude\s+to Codex[\s\S]*Approved “Alert rules and storage”[\s\S]*Gemini\s+to everyone/);
  assert.match(await text(page, '.board-agreed'), /alert rule\s+Claude\s+\{kind:[\s\S]*evaluate\(\)\s+Codex changed it\s+evaluate\(forecast, rules\)/);

  await page.engine(m => { m.state.approvals = [{id: 'a', threadId: 'th1', agent: 'gemini', kind: 'command', title: 'Run', command: 'npm i', questions: []}]; });
  await page.waitForSelector('.board-member:has-text("Waiting for your answer")');
}));

test('the user stops a task, starts it again and writes to one agent', () => screen('team', PHONE, async page => {
  await page.open('team');
  await page.click('.board-task-row >> nth=2');
  await page.click('text=Stop this task');
  await page.click('.board-task.skipped >> text=Try again');
  assert.deepEqual([...await page.calls('team.stopTask'), ...await page.calls('team.retryTask')], [{runId: 'run1', taskId: 't3'}, {runId: 'run1', taskId: 't3'}]);
  await page.click('.board-tell-to'); await page.click('.menu-item:has-text("Gemini")');
  await page.fill('.board-tell textarea', 'Use a slider with a label'); await page.click('.board-tell .send');
  await page.waitForSelector('.said.mine:has-text("You to Gemini")');
  assert.deepEqual(await page.calls('team.note'), [{runId: 'run1', to: 'gemini', text: 'Use a slider with a label'}]);
  assert.equal(await page.inputValue('.board-tell textarea'), '');
}));

test('a review without a verdict is not called an approval', () => screen('team', PHONE, async page => {
  await page.engine(m => { const [a, b] = m.state.thread.runs[0].tasks; a.reviewNote = 'Not checked: nobody else was available.'; b.status = 'changes'; b.reviewNote = 'The slider has no label.'; });
  await page.open('team');
  assert.match(await page.locator('.board-task').nth(0).innerText(), /not checked/);
  assert.match(await page.locator('.board-task').nth(1).innerText(), /fixing what Codex found/);
  assert.equal(await page.locator('.verdict.approved').count(), 0);
  assert.match(await text(page, '.verdict.changes'), /Asked for changes to “Alert settings screen”/);
}));

test('streaming text leaves the board alone', () => screen('team', PC, async page => {
  await page.open('team');
  const changes = await page.evaluate(async () => {
    const {state, send} = window.__mock, message = state.thread.messages.find(m => m.status === 'streaming'); let count = 0;
    send('message.delta', {threadId: state.thread.id, id: message.id, partId: 'new', delta: 'a'}); await new Promise(done => setTimeout(done, 100));
    const watch = new MutationObserver(rows => { count += rows.filter(r => !r.target.parentElement?.closest('.time')).length; }); watch.observe(document.querySelector('.board'), {subtree: true, childList: true, characterData: true});
    for (let i = 0; i < 40; i++) { send('message.delta', {threadId: state.thread.id, id: message.id, partId: 'new', delta: 'word '}); await new Promise(requestAnimationFrame); }
    return count;
  });
  assert.equal(changes, 0);
}));

test('a finished run shows the result, who did what, and leads to the changes', () => screen('team-done', PHONE, async page => {
  await page.engine(m => { const [run] = m.state.thread.runs; m.state.thread.runs.unshift({...run, id: 'run0', messageId: 'gone', status: 'stopped', note: 'You stopped the team.', checkpoint: null}); });
  await page.open('team');
  assert.match(await text(page, '.board-head'), /Done\s+7m 50s[\s\S]*4 tasks/);
  assert.match(await text(page, '.board-result'), /Weather alerts are in/);
  assert.match(await page.locator('.board-member').nth(1).innerText(), /Codex[\s\S]*\+96[\s\S]*Alert rules and storage, Try it end to end\. Checked Gemini’s work/);
  assert.equal(await page.locator('.board-tell').count(), 0);
  await page.click('.board-head .chip'); await page.click('.menu-item:has-text("Stopped")');
  await page.waitForSelector('.board-note:has-text("You stopped the team.")');
  await page.click('.board-head .chip'); await page.click('.menu-item:has-text("Done")');
  await page.click('.board-files >> text=notify.js');
  await page.waitForSelector('.change.open[data-path="src/alerts/notify.js"] .diff-row');
  assert.deepEqual(await page.calls('checkpoint.diff'), [{id: 'cp-run', path: 'src/alerts/notify.js'}]);
}));

test('a turn is undone after a question, and brought back', () => screen('team-done', PHONE, async page => {
  await page.open('changes');
  assert.match(await text(page, '.changes-total'), /4 files changed/);
  await page.click('.turn-head .btn'); await page.click('.dialog >> text=Cancel');
  assert.deepEqual(await page.calls('checkpoint.undo'), []);
  await page.click('.turn-head .btn'); await page.click('.dialog >> text=Undo changes');
  await page.waitForSelector('.turn-note:has-text("These changes were undone")');
  await page.click('.turn-head >> text=Bring back');
  await page.waitForSelector('.turn-head >> text=Undo');
  assert.deepEqual([...await page.calls('checkpoint.undo'), ...await page.calls('checkpoint.redo')], [{id: 'cp-run'}, {id: 'cp-run'}]);
}));

test('everything not committed: read again after a change, then committed', () => screen('solo', PC, async page => {
  await page.open('changes'); await page.click('text=Not committed');
  await page.waitForSelector('.changes-commit');
  assert.match(await text(page, '.changes-total'), /3 files changed[\s\S]*main/);
  await page.click('.change-row >> nth=1'); await page.waitForSelector('.change.open .diff-row');
  assert.deepEqual(await page.calls('git.diff'), [{path: 'src/errors.js'}]);
  const before = (await page.calls('git.status')).length;
  await page.evaluate(() => { window.__mock.actions['git.status'] = () => ({git: true, branch: 'main', files: [{path: 'new.js', status: 'added', additions: 1, deletions: 0}]}); window.__mock.send('files.changed', {}); window.__mock.send('files.changed', {}); });
  await page.waitForSelector('.change:has-text("new.js")');
  assert.equal((await page.calls('git.status')).length, before + 1, 'a burst of events is one read');
  assert.equal(await page.locator('.changes-commit .btn').isDisabled(), true);
  await page.evaluate(() => { window.__mock.actions['git.status'] = () => ({git: true, branch: 'main', files: []}); });
  await page.fill('.changes-commit input', 'Add timeouts'); await page.keyboard.press('Enter');
  await page.waitForSelector('text=Everything is committed');
  assert.deepEqual(await page.calls('git.commit'), [{message: 'Add timeouts'}]);
}));

test('scripts of the project: asked once in plain words, and closing the question commits nothing', () => screen('solo', PHONE, async page => {
  await page.evaluate(() => { const plain = window.__mock.actions['git.status']; let asked = false; window.__mock.actions['git.status'] = () => ({...plain(), askScripts: !asked}); window.__mock.actions['git.commit'] = a => { asked = asked || 'scripts' in a; return {ok: true}; }; });
  await page.open('changes'); await page.click('text=Not committed');
  await page.fill('.changes-commit input', 'One'); await page.click('.changes-commit .btn');
  const dialog = page.getByRole('dialog', {name: 'Run this project’s scripts?'}); await dialog.waitFor(); await page.keyboard.press('Escape'); await dialog.waitFor({state: 'detached'});
  assert.deepEqual(await page.calls('git.commit'), []);
  await page.click('.changes-commit .btn'); await dialog.getByRole('button', {name: 'Commit without them'}).click(); await page.called('git.commit');
  await page.waitForFunction(() => !document.querySelector('.changes-commit input').value);
  await page.fill('.changes-commit input', 'Two'); await page.click('.changes-commit .btn'); await page.called('git.commit', 2);
  assert.deepEqual(await page.calls('git.commit'), [{message: 'One', scripts: false}, {message: 'Two'}]);
}));

test('without Git only the turn is shown, and a running turn shows its edits so far', () => screen('team', PHONE, async page => {
  await page.engine(m => { m.state.project.git = false; });
  await page.open('changes');
  await page.waitForSelector('text=Changes so far');
  assert.equal(await page.locator('.panel .segmented').count(), 0);
  assert.equal(await page.locator('.change').count(), 3);
  assert.deepEqual(await page.calls('git.status'), []);
}));

test('files: the tree by keyboard, reading, and going back to the same place', () => screen('solo', PC, async page => {
  await page.open('files');
  await page.focus('.tree-row >> nth=0');
  await page.keyboard.press('ArrowRight'); await page.waitForSelector('.tree-row[data-path="src/forecast.js"]');
  await page.keyboard.press('ArrowDown'); await page.keyboard.press('ArrowDown'); await page.keyboard.press('ArrowDown');
  assert.equal(await page.evaluate(() => document.activeElement.dataset.path), 'src/forecast.js');
  await page.keyboard.press('Enter'); await page.waitForSelector('.code-line');
  assert.equal(await page.locator('.code-line').count(), 7);
  await page.keyboard.press('Escape');
  await page.waitForFunction(() => document.activeElement.dataset.path === 'src/forecast.js');
  // Another tab and back: the folder is still open.
  await page.click('[data-tab=terminal]'); await page.click('[data-tab=files]');
  await page.waitForSelector('.tree-row[data-path="src/forecast.js"]');
}));

test('files: search in names and contents, and jump to the line', () => screen('solo', PHONE, async page => {
  await page.evaluate(() => { window.__mock.actions['files.read'] = a => ({path: a.path, content: Array.from({length: 9000}, (_, i) => 'line ' + (i + 1)).join('\n')}); window.__mock.actions['files.grep'] = () => ({matches: [{path: 'src/long.js', line: 6543, text: '  fetch it'}]}); });
  await page.open('files'); await page.fill('.panel-search input', 'fetch');
  await page.click('.files-found-line');
  await page.waitForSelector('.code-line.marked');
  assert.equal(await text(page, '.code-line.marked code'), 'line 6543');
  assert.equal(await page.evaluate(() => { const row = document.querySelector('.marked').getBoundingClientRect(); return row.top > 100 && row.bottom < innerHeight; }), true);
  assert.ok(await page.locator('.code-line').count() < 1200, 'only the lines near the screen exist');
  await page.keyboard.press('Escape'); await page.waitForSelector('.files:not([hidden])');
  assert.equal(await page.inputValue('.panel-search input'), 'fetch');
}));

test('files: mention goes to the chat, pictures show, other files are explained', () => screen('solo', PHONE, async page => {
  const field = page.getByRole('textbox', {name: 'Message'}); await field.fill('Look at  first'); await field.evaluate(el => el.setSelectionRange(8, 8));
  await page.open('files', {path: 'art/sky.svg'}); await page.waitForSelector('.reader-image img');
  await page.open('files', {path: 'app.apk'}); await page.waitForSelector('text=This file cannot be shown here');
  await page.click('text=Save a copy'); await page.waitForFunction(() => window.__mock.calls.some(c => c.action === 'attachments.export'));
  assert.deepEqual(await page.calls('outputs.prepare'), [{path: 'app.apk', workspaceKey: 'weather', expectedThreadId: 'th1'}]);
  await page.open('files', {path: 'README.md'}); await page.waitForSelector('.reader-text h2, .reader-text h1');
  await page.click('.reader >> text=Source'); await page.waitForSelector('.code-line');
  await page.click('[aria-label="Mention in chat"]'); await page.waitForSelector('.panel', {state: 'detached'});
  await page.waitForFunction(() => document.activeElement.value === 'Look at @README.md first'); assert.equal(await field.evaluate(el => el.selectionStart), 'Look at @README.md '.length);
}));

test('terminal: run, colours, failure, history, answer, stop, and a transcript that stays', () => screen('solo', PC, async page => {
  const input = '.term-form input', enter = async line => { await page.fill(input, line); await page.keyboard.press('Enter'); };
  await page.open('terminal');
  await enter('npm test'); await page.waitForSelector('.term-entry .ansi-2');
  await page.waitForSelector('.term-form [aria-label="Run"]');
  await enter('false'); await page.waitForSelector('text=Failed with code 1');
  await page.keyboard.press('ArrowUp'); await page.keyboard.press('ArrowUp');
  assert.equal(await page.inputValue(input), 'npm test');
  await enter('ask'); await page.waitForSelector('.term-line:has-text("Your name:")');
  await enter('Sam'); await page.waitForSelector('.term-line:has-text("Hello Sam")');
  assert.equal((await page.calls('terminal.input'))[0].text, 'Sam');
  await enter('ask'); await page.waitForSelector('.term-form >> text=Stop'); await page.waitForTimeout(150);
  await page.click('.term-form >> text=Stop'); await page.waitForSelector('.term-command:has-text("Stopped")');
  await page.open(null); await page.open('terminal');
  assert.equal(await page.locator('.term-entry').count(), 4);
  await page.click('[aria-label="Clear"]');
  await page.waitForSelector('text=Run your own commands');
  assert.deepEqual((await page.calls('terminal.run')).map(a => a.command), ['npm test', 'false', 'ask', 'ask']);
}));

test('terminal output: colour codes, progress lines, split chunks and a limit', () => screen('home', PC, async page => {
  const out = await page.evaluate(async () => {
    const {createOutput, appendOutput} = await import('/app/panel/Terminal.js'), out = createOutput();
    for (const chunk of ['a\x1b[3', '1mred\x1b[0m b\r\n', '10%\r', '99%\r100%\n', '\x1b]0;title\x07\x1b[1;38;5;2mok\nstill\x1b[m plain\n']) appendOutput(out, chunk);
    const lines = out.blocks.flatMap(b => b.lines);
    appendOutput(out, 'x\n'.repeat(20000));
    return {lines, kept: out.blocks.flatMap(b => b.lines).length, dropped: out.dropped};
  });
  assert.deepEqual(out.lines, [[['', 'a'], ['ansi-1', 'red'], ['', ' b']], [['', '100%']], [['ansi-2 bold', 'ok']], [['ansi-2 bold', 'still'], ['', ' plain']]]);
  assert.ok(out.kept <= 5000 && out.kept > 4800); assert.equal(out.dropped, true);
}));

test('on a phone the panel keeps the focus, back closes it step by step', () => screen('team', {...PHONE, viewport: {width: 320, height: 700}}, async page => {
  await page.open('files', {path: 'README.md'}); await page.waitForSelector('.reader');
  assert.equal(await page.getAttribute('.panel', 'aria-modal'), 'true');
  for (let i = 0; i < 12; i++) await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => !!document.activeElement.closest('.panel')), true);
  assert.equal(await page.evaluate(() => window.ensembleBack()), true); await page.waitForSelector('.reader', {state: 'detached'}); await page.waitForTimeout(100);
  assert.equal(await page.evaluate(() => window.ensembleBack()), true); await page.waitForSelector('.panel', {state: 'detached'});
}));

test('on a computer the width is changed with the mouse or keys and remembered', () => screen('team', PC, async page => {
  await page.open('team');
  const width = () => page.evaluate(() => Math.round(document.querySelector('.panel').getBoundingClientRect().width)), before = await width();
  await page.focus('.panel-resizer'); await page.keyboard.press('ArrowLeft'); await page.keyboard.press('ArrowLeft');
  assert.equal(await width(), before + 48);
  const box = await page.locator('.panel-resizer').boundingBox();
  await page.mouse.move(box.x + 4, 400); await page.mouse.down(); await page.mouse.move(box.x + 84, 400); await page.mouse.up();
  assert.ok(Math.abs(await width() - (before - 32)) <= 2);
  const saved = await width(); await page.reload(); await page.waitForSelector('.app'); await page.open('team');
  assert.equal(await width(), saved);
  await page.focus('[data-tab=team]'); await page.keyboard.press('ArrowRight');
  await page.waitForSelector('[data-tab=changes][aria-selected=true]:focus');
  await page.click('[aria-label="Close panel"]'); await page.waitForSelector('.panel', {state: 'detached'});
}));
