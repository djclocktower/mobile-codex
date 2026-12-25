'use strict';
/* Answers that come late, and what the user does meanwhile. */
const test = require('node:test'), assert = require('node:assert/strict'), screen = require('./composer-kit.cjs')(test);
const chat = (page, title) => page.locator('.sidebar .chat-link', {hasText: title});
/** Holds the answer to an action until `page.evaluate(() => release())`. */
const hold = (page, action, result = {}) => page.evaluate(([action, result]) => { window.__mock.actions[action] = () => new Promise((done, fail) => { window.release = error => error ? fail(Error(error)) : done(result); }); }, [action, result]);

screen('a chat works on while another one is read, and says when it is done', {scene: 'solo'}, async ({page, engine, called}) => {
  const state = to => engine("state.threads.find(t => t.id === 'th1').status = arg", to), row = page.locator('.chat-row', {hasText: 'Forecast timeout'});
  const last = await page.evaluate(() => { const m = window.__mock.state.thread.messages.at(-1); return {id: m.id, partId: m.parts.findLast(p => p.type === 'text').id}; });
  await chat(page, 'Why is the build slow?').click(); await page.getByRole('heading', {name: 'Why is the build slow?'}).waitFor(); await state('working'); await row.locator('.spinner').waitFor();
  const shown = await page.locator('.timeline').innerText();
  await page.evaluate(last => window.__mock.send('message.delta', {threadId: 'th1', ...last, delta: ' Written in the background.'}), last); await state('unread'); await row.locator('.dot').waitFor();
  assert.equal(await page.locator('.timeline').innerText(), shown); assert.equal(await page.locator('.composer .stop-square').count(), 0);
  await row.locator('.chat-link').click(); await page.getByRole('heading', {name: 'Forecast timeout'}).waitFor(); assert.deepEqual(await called('chat.open', 2), {id: 'th1'});
});
screen('the first message of a chat is answered after its field made way for the chat', {scene: 'solo'}, async ({page, engine, field}) => {
  const thread = await page.evaluate(() => window.__mock.state.thread); await engine('state.thread = null');
  await page.locator('.timeline').waitFor({state: 'detached'}); await hold(page, 'chat.send'); await field.fill('First'); await field.press('Enter'); await page.waitForFunction(() => window.release);
  await engine('state.thread = arg', thread); await page.locator('.timeline').waitFor();
  await page.evaluate(() => { document.activeElement?.blur(); window.release(); }); await page.waitForTimeout(150);
});
screen('sending is quick to leave: the other chat keeps its text, and a failure goes back where it came from', {scene: 'solo'}, async ({page, field, calls}) => {
  await chat(page, 'Why is the build slow?').click(); await page.getByPlaceholder('Reply to Gemini').fill('Written for later');
  await chat(page, 'Forecast timeout').click(); await page.getByPlaceholder('Reply to Claude').fill('First'); await hold(page, 'chat.send');
  await field.evaluate(el => { for (let i = 0; i < 3; i++) el.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true, cancelable: true})); });
  await page.waitForFunction(() => window.release); assert.equal((await calls('chat.send')).length, 1);
  await field.fill('Second');
  await chat(page, 'Why is the build slow?').click(); await page.getByPlaceholder('Reply to Gemini').waitFor();
  assert.equal(await field.inputValue(), 'Written for later'); assert.equal(await page.getByRole('button', {name: 'Send', exact: true}).isEnabled(), true);
  await page.locator('.side-row', {hasText: 'Search'}).click(); await page.getByRole('combobox').waitFor();
  await page.evaluate(() => window.release('No connection.')); await page.getByText('No connection.').waitFor();
  assert.equal(await page.getByRole('combobox').evaluate(el => el === document.activeElement), true); await page.keyboard.press('Escape');
  assert.equal(await field.inputValue(), 'Written for later'); await chat(page, 'Forecast timeout').click(); await page.getByPlaceholder('Reply to Claude').waitFor();
  assert.equal(await field.inputValue(), 'First\nSecond');
});
screen('files picked for one chat do not land in the next', {scene: 'solo'}, async ({page}) => {
  await hold(page, 'attachments.pick', {draftKey: JSON.stringify(['weather', 'th1']), receiptId: 'r1', attachments: [{id: 'f1', name: 'map.png', mime: 'image/png', size: 9, image: true}], errors: [], cancelled: false});
  await page.route('**/images/**', route => route.fulfill({contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg"/>'}));
  await page.getByRole('button', {name: 'Attach files'}).click(); await page.waitForFunction(() => window.release);
  await chat(page, 'Why is the build slow?').click(); await page.getByPlaceholder('Reply to Gemini').waitFor(); await page.evaluate(() => window.release()); await page.waitForTimeout(80);
  assert.equal(await page.locator('.file-chip').count(), 0); await chat(page, 'Forecast timeout').click(); await page.locator('.file-chip', {hasText: 'map.png'}).waitFor();
});
screen('earlier messages of a chat that was left are thrown away', {scene: 'long'}, async ({page}) => {
  await hold(page, 'chat.history', {messages: [{id: 'old', role: 'user', text: 'From the other chat', createdAt: 1, status: 'complete'}], hasMore: false, beforeId: ''});
  await page.locator('.timeline').evaluate(el => { el.dispatchEvent(new WheelEvent('wheel', {deltaY: -1})); el.scrollTop = 0; }); await page.waitForFunction(() => window.release);
  await chat(page, 'Why is the build slow?').click(); await page.getByRole('heading', {name: 'Why is the build slow?'}).waitFor(); await page.evaluate(() => window.release()); await page.waitForTimeout(80);
  assert.equal(await page.getByText('From the other chat').count(), 0);
});
screen('a slow file does not replace the one opened after it', {scene: 'solo'}, async ({page}) => {
  const open = path => page.evaluate(async path => (await import('/app/store.js')).setUi({panel: 'files', panelArg: {path}}), path);
  await page.evaluate(() => { const read = window.__mock.actions['files.read']; window.__mock.actions['files.read'] = a => a.path === 'slow.js' ? new Promise(done => { window.release = () => done({path: a.path, content: 'slow()'}); }) : read(a); });
  await open('slow.js'); await page.waitForFunction(() => window.release); await open('src/forecast.js'); await page.getByText('endpoint(city)').first().waitFor();
  await page.evaluate(() => window.release()); await page.waitForTimeout(60); assert.equal(await page.getByText('slow()').count(), 0);
});
screen('a starter does not throw away what was written', {scene: 'home'}, async ({page, field}) => {
  await field.fill('My own words'); await page.getByRole('button', {name: 'Add something new'}).click(); assert.equal(await field.inputValue(), 'I want to add ');
  await page.getByRole('button', {name: 'Undo'}).click(); assert.equal(await field.inputValue(), 'My own words');
});
screen('a notification opens its chat, whatever is on top of it', {scene: 'solo', device: 'android'}, async ({page, called}) => {
  await page.evaluate(async () => (await import('/app/store.js')).setUi({panel: 'files', page: {name: 'settings'}})); await page.getByRole('dialog', {name: 'Settings'}).waitFor();
  await page.evaluate(() => window.mobileCodexEvent('notification.open', {threadId: 'th3'}));
  assert.deepEqual(await called('chat.open'), {id: 'th3'}); await page.getByRole('heading', {name: 'Why is the build slow?'}).waitFor(); assert.equal(await page.locator('.dialog, .panel').count(), 0);
});
screen('tapping a usage widget shows that agent in Settings', {scene: 'solo', device: 'android'}, async ({page}) => {
  await page.evaluate(() => window.mobileCodexEvent('widget.open', {provider: 'agy'}));
  const gemini = page.locator('.dialog').getByRole('heading', {name: 'Gemini'}); await gemini.waitFor();
  await page.waitForFunction(node => { const at = node.getBoundingClientRect(); return at.top >= 0 && at.bottom <= innerHeight; }, await gemini.elementHandle());
});
screen('Android decides between light and dark when the theme follows the system', {scene: 'solo', device: 'android'}, async ({page}) => {
  for (const theme of ['dark', 'light']) {
    await page.evaluate(theme => window.mobileCodexEvent('theme', {theme}), theme);
    assert.equal(await page.evaluate(() => document.documentElement.dataset.theme), theme);
  }
});
screen('a menu on a phone is swiped away', {scene: 'solo', device: 'android'}, async ({page}) => {
  await page.getByRole('button', {name: 'Access: Ask first'}).tap(); const menu = page.getByRole('menu', {name: 'What agents may do'}); await menu.waitFor();
  const swipe = to => menu.evaluate((n, to) => { const at = (type, y) => n.dispatchEvent(new TouchEvent(type, {bubbles: true, touches: type === 'touchend' ? [] : [new Touch({identifier: 1, target: n, clientX: 100, clientY: y})]})); at('touchstart', 600); at('touchmove', 610); at('touchmove', to); at('touchend'); }, to);
  await swipe(640); await page.waitForTimeout(60); assert.equal(await menu.count(), 1); await swipe(720); await menu.waitFor({state: 'detached'});
});
