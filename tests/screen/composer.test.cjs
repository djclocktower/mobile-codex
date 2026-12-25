'use strict';
const test = require('node:test'), assert = require('node:assert/strict'), screen = require('./composer-kit.cjs')(test);

screen('a new chat is written and sent with the keyboard', {scene: 'home', speed: 20}, async ({page, field, called}) => {
  assert.equal(await field.evaluate(el => el === document.activeElement), true);
  await page.keyboard.type('Add a map'); await page.keyboard.press('Shift+Enter'); await page.keyboard.type('and a legend');
  assert.equal(await field.inputValue(), 'Add a map\nand a legend');
  await page.keyboard.press('Enter');
  assert.deepEqual(await called('chat.send'), {text: 'Add a map\nand a legend', attachments: [], to: [], threadId: ''});
  await page.getByText('Everything passes.').waitFor();
  assert.equal(await field.inputValue(), '');
});
screen('on a phone Enter is a new line and the button sends', {scene: 'home', device: 'android', speed: 20}, async ({page, field, called, calls}) => {
  const send = page.getByRole('button', {name: 'Send', exact: true});
  await page.getByRole('button', {name: 'Dictate'}).waitFor(); assert.equal(await send.count(), 0);   // an empty field offers dictation in its place
  await field.tap(); await page.keyboard.type('One'); await page.keyboard.press('Enter'); await page.keyboard.type('two');
  assert.equal((await calls('chat.send')).length, 0);
  await send.tap();
  assert.equal((await called('chat.send')).text, 'One\ntwo');
});
screen('Enter that ends a composed word does not send', {scene: 'home'}, async ({page, field, calls}) => {
  await field.fill('안녕');
  await field.evaluate(el => el.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', isComposing: true, bubbles: true, cancelable: true})));
  await page.waitForTimeout(80);
  assert.equal((await calls('chat.send')).length, 0); assert.equal(await field.inputValue(), '안녕');
});
screen('@ addresses one agent, finds files, and a mention is removed as a whole', {scene: 'home', speed: 20}, async ({page, field, called, calls}) => {
  await page.keyboard.type('@co');
  const list = page.getByRole('listbox', {name: 'Agents and files'});
  await list.getByRole('option', {name: /Codex/}).waitFor();
  await page.keyboard.press('Enter');
  assert.equal(await field.inputValue(), '@Codex '); assert.equal(await list.count(), 0);
  await page.getByRole('button', {name: /^Only Codex/}).waitFor();
  await page.keyboard.type('look at @fore');
  await list.getByRole('option', {name: /forecast\.js/}).click();
  assert.equal(await field.inputValue(), '@Codex look at @src/forecast.js ');
  assert.deepEqual((await calls('files.search')).at(-1), {query: 'fore'});
  await page.keyboard.press('Backspace'); await page.keyboard.press('Backspace');
  assert.equal(await field.inputValue(), '@Codex look at ');
  await page.keyboard.press('Control+z');
  assert.match(await field.inputValue(), /@src\/forecast\.js/);
  await field.fill('@Codex, look at @"my notes.md"'); await page.keyboard.press('Enter');
  assert.deepEqual(await called('chat.send'), {text: 'look at @"my notes.md"', attachments: [], to: ['codex'], threadId: ''});
});
screen('Escape closes the suggestions and keeps the text', {scene: 'home'}, async ({page, field}) => {
  await page.keyboard.type('mail @g'); await page.getByRole('listbox').waitFor(); await page.keyboard.press('Escape');
  await page.getByRole('listbox').waitFor({state: 'detached'}); assert.equal(await field.inputValue(), 'mail @g');
});
screen('who works on it is chosen in one place', {scene: 'home', device: 'android'}, async ({page, called, calls}) => {
  await page.getByRole('button', {name: /Claude leads, with Codex and Gemini/}).tap();
  const picker = page.getByRole('dialog', {name: 'Who works on this'});
  await picker.getByText('Week: 9% left', {exact: false}).waitFor();
  await picker.getByRole('radio', {name: 'Codex'}).tap();
  assert.deepEqual(await called('chat.setup'), {lead: 'codex'});
  await picker.getByRole('checkbox', {name: /Codex/}).tap();
  assert.deepEqual(await called('chat.setup', 2), {members: ['claude', 'gemini'], lead: 'claude'});
  await picker.getByRole('checkbox', {name: /Gemini/}).tap(); await called('chat.setup', 3);
  await picker.getByText('Add another agent and they work as a team.').waitFor();
  await picker.getByRole('checkbox', {name: /Claude/}).tap({force: true}); await page.waitForTimeout(80);
  assert.equal((await calls('chat.setup')).length, 3, 'the last agent stays');
  await picker.getByRole('button', {name: 'Claude model and effort'}).tap();
  await picker.getByRole('radio', {name: 'Max'}).tap();
  assert.deepEqual(await called('agent.set'), {agent: 'claude', model: 'opus', effort: 'max', fast: false}); await picker.getByRole('radio', {name: 'Max', checked: true}).waitFor();
  await picker.getByRole('combobox').selectOption('sonnet');
  assert.deepEqual(await called('agent.set', 2), {agent: 'claude', model: 'sonnet', effort: 'medium', fast: false});
});
screen('an agent is connected without leaving the chat', {scene: 'home', speed: 2}, async ({page, engine, called}) => {
  await engine(`Object.assign(state.agents.gemini, {state: 'disconnected'}); state.draft.members = ['claude']; state.draft.lead = 'claude';`);
  await page.getByRole('button', {name: /^Claude\. Change who/}).click();
  const picker = page.getByRole('dialog', {name: 'Who works on this'});
  await picker.getByRole('button', {name: 'Connect'}).click();
  assert.deepEqual(await called('connect.start'), {agent: 'gemini'});
  await picker.getByText('Installing Gemini', {exact: false}).waitFor(); await picker.getByRole('progressbar').waitFor();
  await picker.getByRole('checkbox', {name: /Gemini/, checked: true}).waitFor();
});
screen('access is one choice of three', {scene: 'solo'}, async ({page, called}) => {
  await page.getByRole('button', {name: 'Access: Ask first'}).click();
  await page.getByRole('menuitemradio', {name: /Full access/}).click();
  assert.deepEqual(await called('chat.setup'), {access: 'full'});
  await page.getByRole('button', {name: 'Access: Full access'}).waitFor();
});
screen('while they work a message is queued, edited, sent now or removed, and Stop stops', {scene: 'team'}, async ({page, field, called, calls, engine}) => {
  await field.click(); await page.keyboard.type('Update the README'); await page.keyboard.press('Enter');
  assert.deepEqual(await called('chat.send'), {text: 'Update the README', attachments: [], to: [], threadId: 'th1'});
  const queue = page.getByRole('list', {name: 'Queued messages'});
  await queue.getByText('Update the README').waitFor();
  await field.click(); await page.keyboard.press('ArrowUp');
  await page.waitForFunction(() => document.querySelector('.composer textarea').value === 'Update the README');
  assert.equal(await queue.count(), 0);
  await page.getByRole('button', {name: 'Send now'}).click();
  assert.deepEqual(await called('chat.send', 2), {text: 'Update the README', attachments: [], to: [], threadId: 'th1', now: true});
  await engine(`state.thread.working = true; state.thread.queued = [{id: 'qa', text: 'one', to: ['gemini']}, {id: 'qb', text: 'two', to: []}];`);
  await queue.getByRole('button', {name: 'Send now'}).first().click();
  assert.deepEqual(await called('chat.send', 3), {text: 'one', attachments: [], to: ['gemini'], threadId: 'th1', now: true});
  await queue.getByText('one').waitFor({state: 'detached'}); await queue.getByRole('button', {name: 'Remove from the queue'}).click(); await queue.waitFor({state: 'detached'});
  assert.deepEqual((await calls('chat.unqueue')).slice(1), [{id: 'qa'}, {id: 'qb'}]);
  await engine('state.thread.working = true;');
  await page.getByRole('button', {name: 'Stop', exact: true}).click();
  assert.deepEqual(await called('chat.stop'), {threadId: 'th1'});
});
screen('drafts belong to a chat and survive switching and a restart', {scene: 'home'}, async ({page, open, field, engine, called}) => {
  await field.fill('For a new chat'); await page.getByRole('button', {name: 'Attach files'}).click();
  assert.deepEqual(await called('attachments.pick'), {draftKey: '["weather","new"]'});
  await page.getByText('screenshot.png').waitFor();
  await page.locator('.home-more').getByText('Dark mode for the radar map').click();
  await page.waitForFunction(() => document.querySelector('.composer textarea')?.placeholder.startsWith('Reply')); assert.equal(await field.inputValue(), '');
  await field.fill('For the radar chat');
  await open(); await field.waitFor();
  assert.equal(await field.inputValue(), 'For a new chat'); assert.equal(await page.getByText('screenshot.png').count(), 1);
  await page.getByRole('button', {name: 'Remove screenshot.png'}).click(); await page.getByText('screenshot.png').waitFor({state: 'detached'});
  await page.locator('.home-more').getByText('Dark mode for the radar map').click();
  await page.waitForFunction(() => document.querySelector('.composer textarea')?.value === 'For the radar chat');
});
screen('a message that could not be sent comes back', {scene: 'solo'}, async ({page, field}) => {
  await page.evaluate(() => { window.__mock.actions['chat.send'] = () => { throw new Error('The project folder is gone.'); }; });
  await field.fill('Do it'); await page.keyboard.press('Enter');
  await page.getByText('The project folder is gone.').waitFor(); assert.equal(await field.inputValue(), 'Do it');
});
screen('pasted and dropped files reach the PC bridge once and are sent by id', {scene: 'solo'}, async ({page, field, called}) => {
  // What desktop/shim.js does with files dropped on the window.
  await page.evaluate(() => addEventListener('drop', e => { const names = [...e.dataTransfer.files].map(f => f.name); setTimeout(() => window.__mock.send('attachments.picked', {draftKey: '["weather","th1"]', attachments: names.map(name => ({id: 'id-' + name, name, mime: 'image/png', size: 2048, image: {id: 'id-' + name}})), errors: []}), 150); }));
  await field.evaluate(el => { const data = new DataTransfer(); data.items.add(new File(['x'], 'pasted.png', {type: 'image/png'})); el.dispatchEvent(new ClipboardEvent('paste', {clipboardData: data, bubbles: true, cancelable: true})); });
  await page.getByText('Adding…').waitFor(); assert.equal(await page.getByRole('button', {name: 'Send', exact: true}).isDisabled(), true);
  await page.getByRole('button', {name: 'Remove pasted.png'}).waitFor(); assert.equal(await page.getByText('Adding…').count(), 0);
  await page.locator('.composer').evaluate(el => { const data = new DataTransfer(); data.items.add(new File(['x'], 'dropped.png')); el.dispatchEvent(new DragEvent('dragenter', {dataTransfer: data, bubbles: true})); el.dispatchEvent(new DragEvent('drop', {dataTransfer: data, bubbles: true, cancelable: true})); });
  await page.getByRole('button', {name: 'Remove dropped.png'}).waitFor();
  await page.keyboard.press('Enter');
  assert.deepEqual(await called('chat.send'), {text: '', attachments: ['id-pasted.png', 'id-dropped.png'], to: [], threadId: 'th1'});
});
screen('a picked file is taken once, also when the phone restarted the screen', {scene: 'solo', device: 'android'}, async ({page, called}) => {
  const receipt = {receiptId: 'r1', draftKey: '["weather","th1"]', attachments: [{id: 'f1', name: 'plan.pdf', mime: 'application/pdf', size: 99}], errors: [], cancelled: false};
  await page.evaluate(r => { window.__mock.send('attachments.picked', r); window.__mock.send('attachments.picked', r); }, receipt);
  assert.deepEqual(await called('attachments.ack'), {receiptId: 'r1'});
  assert.equal(await page.getByText('plan.pdf').count(), 1);
});
screen('dictation shows what it hears and puts it where the caret was', {scene: 'solo', device: 'android'}, async ({page, field, called}) => {
  await page.evaluate(() => { window.__mock.receipts = []; Object.assign(window.__mock.actions, {'voice.recover': () => ({receipts: window.__mock.receipts, active: false}), 'voice.start': a => { window.__mock.scope = a; return {requestId: 'v1'}; }}); });
  await page.getByRole('button', {name: 'Dictate'}).tap();
  assert.deepEqual(await called('voice.start'), {scope: '["weather","th1"]', original: '', start: 0, end: 0});
  await page.evaluate(() => window.__mock.send('voice.state', {phase: 'listening', partial: 'add a dark', level: .5, elapsedMs: 3000}));
  await page.getByText('add a dark').waitFor(); await page.getByText('0:03').waitFor();
  await page.getByRole('button', {name: 'Finish dictation'}).tap(); await called('voice.stop');
  await page.evaluate(() => { window.__mock.receipts = [{...window.__mock.scope, receiptId: 'v1', origin: 'main', text: 'add a dark mode', error: ''}]; window.__mock.send('voice.state', {phase: 'idle'}); window.__mock.send('voice.changed', {}); });
  assert.deepEqual(await called('voice.ack'), {receiptId: 'v1'}); assert.equal(await field.inputValue(), 'add a dark mode');
});
screen('a computer has no dictation button', {scene: 'solo'}, async ({page, calls}) => {
  assert.equal(await page.getByRole('button', {name: 'Dictate'}).count(), 0); assert.equal((await calls('voice.recover')).length, 0);
});
screen('what stands in the way is said in one line with the button that fixes it', {scene: 'solo', device: 'android'}, async ({page, field, engine, called}) => {
  const send = page.getByRole('button', {name: 'Send', exact: true}), line = page.locator('.composer-notice');
  await field.fill('Go');
  await engine(`state.permissions.allFilesAccess = false;`);
  assert.match(await line.innerText(), /may not open your files/); assert.equal(await send.isDisabled(), true);
  await line.getByRole('button', {name: 'Allow'}).tap(); await called('ui.storageAccess');
  await engine(`state.permissions.allFilesAccess = true; state.projects[0].available = false;`);
  await line.getByRole('button', {name: 'Open folder'}).tap(); await called('project.pick');
});
screen('agents that are signed out are named before sending', {scene: 'solo'}, async ({page, field, engine, called}) => {
  const line = page.locator('.composer-notice'), send = page.getByRole('button', {name: 'Send', exact: true});
  await field.fill('Go');
  await engine(`state.agents.claude.state = 'disconnected';`);
  await line.getByText('Claude is not connected.').waitFor(); assert.equal(await send.isDisabled(), true);
  await field.fill('@Codex go'); assert.equal(await line.count(), 0); assert.equal(await send.isDisabled(), false);
  await field.fill('go'); await line.getByRole('button', {name: 'Connect'}).click(); assert.deepEqual(await called('connect.start'), {agent: 'claude'});
  await engine(`for (const a of Object.values(state.agents)) a.state = 'disconnected';`);
  await line.getByText('Connect an agent to start.').waitFor();
});
screen('home: starting points fill the composer, projects switch, recent chats open', {scene: 'home'}, async ({page, field, calls, called}) => {
  await page.getByRole('button', {name: 'Review the 3 changed files'}).click();
  await page.waitForFunction(() => document.querySelector('.composer textarea').value.startsWith('Review my uncommitted changes')); assert.equal((await calls('chat.send')).length, 0);
  assert.ok(await page.locator('.starters li').count() <= 3);
  await page.locator('.home-project').click(); await page.getByRole('menuitemradio', {name: /portfolio/}).click();
  assert.deepEqual(await called('project.open'), {key: 'site'});
  await page.locator('.home-more').getByText('Landing page copy').waitFor(); assert.equal(await field.inputValue(), '');
  await page.locator('.home-project').click(); await page.getByRole('menuitem', {name: /New project/}).click();
  await page.getByRole('dialog').getByRole('textbox').fill('shop'); await page.keyboard.press('Enter');
  assert.deepEqual(await called('project.create'), {name: 'shop'});
  await page.locator('.home-project', {hasText: 'shop'}).waitFor();
  await page.locator('.home-project').click(); await page.getByRole('menuitemradio', {name: /No project/}).click();
  await page.locator('.home-more').getByText('Explain CRDTs simply').click(); assert.deepEqual(await called('chat.open'), {id: 'th5'});
});
screen('nothing is cut off or wraps on a 320 px phone', {scene: 'team', device: 'small'}, async ({page, field}) => {
  const layout = () => page.evaluate(() => {
    const row = [...document.querySelectorAll('.composer-row > *')].filter(el => el.offsetWidth && !el.classList.contains('grow')).map(el => el.getBoundingClientRect());
    return {scroll: document.documentElement.scrollWidth, oneRow: Math.max(...row.map(r => r.top)) - Math.min(...row.map(r => r.top)) < 8, apart: row.every((r, i) => !i || r.left >= row[i - 1].right - 1), right: Math.max(...row.map(r => r.right)), small: row.filter(r => r.height < 44).length};
  });
  for (const text of ['', 'Something to add']) { await field.fill(text); const l = await layout(); assert.deepEqual({...l, right: l.right <= 320}, {scroll: 320, oneRow: true, apart: true, right: true, small: 0}); }
  await field.fill('line\n'.repeat(60));
  assert.ok(await page.locator('.composer-scroll').evaluate(el => el.clientHeight <= innerHeight * .4 + 1 && el.scrollHeight > el.clientHeight));
});
