'use strict';
const test = require('node:test'), assert = require('node:assert/strict'), check = require('./shell-kit.cjs')(test);
const many = `for (let i = 0; i < 30; i++) { state.projects.push({key: 'p' + i, name: 'project-' + i, path: '/x/' + i, available: i !== 3, git: true, branch: 'main'}); for (let k = 0; k < 9; k++) state.threads.push({id: i + '-' + k, title: 'Chat ' + i + '.' + k, projectKey: 'p' + i, updatedAt: Date.now() - (i * 24 + k) * 36e5, members: ['claude'], status: i === 20 && k === 0 ? 'approval' : 'idle'}); }`;

check('chats are grouped by project and can be opened, renamed and deleted', {}, async ({page, called, calls, button}) => {
  const side = page.getByRole('navigation', {name: 'Chats'}); assert.deepEqual(await side.locator('section').evaluateAll(all => all.map(s => s.getAttribute('aria-label'))), ['weather-app', 'portfolio', 'No project']);
  await side.getByRole('button', {name: /Dark mode for the radar map.*New reply/}).click(); assert.deepEqual(await called('chat.open'), {id: 'th2'});
  await page.locator('.chat-row', {hasText: 'Dark mode'}).locator('[aria-current="page"]').waitFor();
  await side.getByText('Landing page copy').click({button: 'right'}); await page.getByRole('menuitem', {name: 'Rename'}).click();
  await page.getByRole('textbox', {name: 'Chat name'}).fill('Launch copy'); await page.keyboard.press('Enter'); assert.deepEqual(await called('chat.rename'), {id: 'th4', title: 'Launch copy'});
  await side.getByText('Launch copy').hover(); await button('Options for Launch copy').click(); await page.getByRole('menuitem', {name: 'Delete'}).click();
  await button('Cancel').click(); await page.waitForTimeout(80); assert.equal((await calls('chat.delete')).length, 0);
  await button('Options for Launch copy').click(); await page.getByRole('menuitem', {name: 'Delete'}).click(); await button('Delete').click(); assert.deepEqual(await called('chat.delete'), {id: 'th4'});
  // Files that wait in a message which is not sent yet must survive the chat they may come from.
  await page.evaluate(() => window.__mock.send('attachments.picked', {draftKey: '["weather","new"]', attachments: [{id: 'a1', name: 'plan.txt', size: 1}]}));
  await button('Options for Dark mode for the radar map').click(); await page.getByRole('menuitem', {name: 'Delete'}).click(); await button('Delete').click(); assert.deepEqual(await called('chat.delete', 2), {id: 'th2', keep: ['a1']});
  await button('New chat in portfolio').click(); assert.deepEqual(await called('chat.new'), {projectKey: 'site'});
});
check('thirty projects stay readable: old ones are closed, long ones are short, a waiting chat shows', {}, async ({page, engine, button}) => {
  await engine(many); const group = name => page.locator(`.group[aria-label="${name}"]`);
  assert.equal(await group('project-0').locator('.chat-row').count(), 6); await group('project-0').getByText('Show 3 more').click(); assert.equal(await group('project-0').locator('.chat-row').count(), 9);
  assert.equal(await group('project-20').locator('.chat-row').count(), 0); await group('project-20').getByText('Needs you').waitFor({state: 'attached'});
  await group('project-20').locator('.group-head').click(); await group('project-20').locator('.chat-row').first().waitFor();
  await page.reload(); await engine(many); await group('project-20').locator('.chat-row').first().waitFor();
  await group('project-3').getByText('Folder not found').waitFor(); assert.equal(await button('New chat in project-3').count(), 0);
  assert.match(await page.title(), /^\(2\) Ensemble$/);
});
check('a project leaves the list only after a question', {}, async ({page, called, calls, button}) => {
  const remove = async answer => { await button('Options for portfolio').click(); await page.getByRole('menuitem', {name: 'Remove from list'}).click(); await button(answer).click(); await page.getByRole('dialog').waitFor({state: 'detached'}); };
  await remove('Cancel'); assert.deepEqual(await calls('project.remove'), []); await remove('Remove'); assert.deepEqual(await called('project.remove'), {key: 'site'});
});
check('the palette finds chats, projects, actions and settings from the keyboard', {scene: 'solo'}, async ({page, called}) => {
  const top = () => page.locator('[role="option"][aria-selected="true"] .palette-label').innerText(), find = async () => { await page.keyboard.press('Control+k'); await page.getByRole('combobox').waitFor(); };
  await find();
  await page.keyboard.type('rdar'); assert.equal(await top(), 'Dark mode for the radar map'); await page.keyboard.press('Enter'); assert.deepEqual(await called('chat.open'), {id: 'th2'});
  await page.getByRole('combobox').waitFor({state: 'detached'}); await find(); await page.keyboard.type('zzzz'); await page.getByText('Nothing matches “zzzz”.').waitFor();
  await page.getByRole('combobox').fill('portf'); assert.equal(await top(), 'portfolio'); await page.getByRole('combobox').fill('');
  const first = await top(); await page.keyboard.press('ArrowDown'); assert.notEqual(await top(), first); await page.keyboard.press('ArrowUp'); assert.equal(await top(), first);
  await page.getByRole('combobox').fill('dark'); await page.getByRole('option', {name: 'Use the dark theme'}).click(); await page.waitForFunction(() => document.documentElement.dataset.theme === 'dark');
  await find(); await page.keyboard.type('text size'); await page.keyboard.press('Enter'); await page.getByRole('dialog', {name: 'Settings'}).getByRole('button', {name: 'Text size: Normal'}).waitFor();
});
check('what the user does shows at once, also when the machine is too busy to draw', {scene: 'solo'}, async ({page}) => {
  await page.evaluate(() => { const frame = requestAnimationFrame; window.requestAnimationFrame = fn => setTimeout(() => frame(fn), 400); });
  await page.keyboard.press('Control+k'); await page.getByRole('combobox').fill('dark'); await page.getByRole('option', {name: 'Use the dark theme'}).click();
  await page.keyboard.press('Control+k'); assert.equal(await page.getByRole('combobox').inputValue(), '');
  await page.keyboard.type('text size'); await page.keyboard.press('Enter'); await page.getByRole('dialog', {name: 'Settings'}).waitFor();
});
check('shortcuts, the list of them, and a sidebar that can go away or change width', {scene: 'team'}, async ({page, called, button}) => {
  const ui = key => page.evaluate(async key => (await import('/app/store.js')).get().ui[key], key);
  await page.keyboard.press('Control+/'); await page.getByRole('dialog', {name: 'Keyboard shortcuts'}).waitFor();
  await page.keyboard.press('Control+Shift+O'); await page.waitForTimeout(60); await page.keyboard.press('Escape'); await page.getByRole('dialog').waitFor({state: 'detached'});
  assert.equal(await page.evaluate(() => window.__mock.calls.some(c => c.action === 'chat.new')), false);
  await page.keyboard.press('Control+j'); assert.equal(await ui('panel'), 'terminal'); await page.keyboard.press('Control+Shift+D'); assert.equal(await ui('panel'), 'changes'); await button('Changes').first().click(); assert.equal(await ui('panel'), null);
  await button('Team, 1 of 4 tasks done').click(); assert.equal(await ui('panel'), 'team');
  const edge = page.getByRole('separator', {name: 'Sidebar width'}), width = () => page.locator('.sidebar').evaluate(n => Math.round(n.getBoundingClientRect().width)), before = await width();
  await edge.focus(); await page.keyboard.press('ArrowRight'); await page.waitForTimeout(40); assert.equal(await width(), before + 16);
  const box = await edge.boundingBox(); await page.mouse.move(box.x + 4, 300); await page.mouse.down(); await page.mouse.move(380, 300); await page.mouse.up(); await page.waitForTimeout(40); assert.equal(await width(), 380);
  await page.keyboard.press('Control+b'); await page.locator('.sidebar').waitFor({state: 'detached'}); await button('Show the sidebar (Ctrl+B)').click(); await page.locator('.sidebar').waitFor();
  await page.keyboard.press('Control+Shift+O'); await called('chat.new');
});
check('the chat name is changed in place, and shown in the window title', {scene: 'solo'}, async ({page, called, calls, button}) => {
  await page.waitForFunction(() => document.title === '(1) Forecast timeout · Ensemble');
  await page.getByRole('heading', {name: 'Forecast timeout'}).getByRole('button').click(); await page.keyboard.type('Something else'); await page.keyboard.press('Escape'); await page.waitForTimeout(60); assert.equal((await calls('chat.rename')).length, 0);
  await page.getByRole('heading', {name: 'Forecast timeout'}).getByRole('button').click(); await page.keyboard.type('Slow forecasts'); await page.keyboard.press('Enter');
  assert.deepEqual(await called('chat.rename'), {id: 'th1', title: 'Slow forecasts'}); await page.waitForFunction(() => document.title.includes('Slow forecasts')); assert.equal((await calls('chat.rename')).length, 1);
});
check('on a phone the drawer opens, holds its menus, and closes by back, scrim and swipe', {scene: 'team', phone: true}, async ({page, called, button, wide}) => {
  const drawer = page.locator('.drawer'), open = async () => { await button('Chats, one needs you').tap(); await page.waitForFunction(() => document.querySelector('.drawer.open')); }, closed = () => page.waitForFunction(() => !document.querySelector('.drawer.open'));
  assert.equal(await drawer.evaluate(n => n.inert), true);
  await open(); assert.equal(await page.evaluate(() => window.ensembleBack()), true); await closed(); await open(); await page.touchscreen.tap(380, 400); await closed(); await open();
  await drawer.evaluate(n => { const at = (type, x) => n.dispatchEvent(new TouchEvent(type, {bubbles: true, touches: type === 'touchend' ? [] : [new Touch({identifier: 1, target: n, clientX: x, clientY: 300})]})); at('touchstart', 250); at('touchmove', 220); at('touchmove', 90); at('touchend'); }); await closed();
  await open(); await page.locator('.chat-row', {hasText: 'Why is the build slow?'}).locator('.chat-link').evaluate(n => n.dispatchEvent(new PointerEvent('pointerdown', {bubbles: true, pointerType: 'touch', clientX: 60, clientY: 60})));
  await page.getByRole('menuitem', {name: 'Rename'}).waitFor(); assert.equal(await page.evaluate(() => window.ensembleBack()), true); await page.getByRole('menuitem', {name: 'Rename'}).waitFor({state: 'detached'});
  await page.locator('.chat-row', {hasText: 'Landing page copy'}).locator('.chat-link').tap(); assert.deepEqual(await called('chat.open'), {id: 'th4'}); await closed();
  await button('More').tap(); await page.getByRole('menuitem', {name: 'Files'}).tap(); assert.equal(await page.evaluate(async () => (await import('/app/store.js')).get().ui.panel), 'files'); assert.ok(await wide() <= 0);
});
check('phone control can be stopped from the top bar', {scene: 'solo', phone: true, width: 320}, async ({engine, called, button, wide}) => {
  await engine('state.phone.enabled = true'); assert.ok(await wide() <= 0); await button('Stop phone control').tap(); await called('phone.stop'); await button('Stop phone control').waitFor({state: 'detached'});
});
check('a snapshot with fields missing does not break the window', {}, async ({page}) => {
  await page.evaluate(() => window.mobileCodexEvent('state', {ready: true, sessions: [], agents: [], messages: []}));
  await page.getByRole('heading', {name: 'Connect your agents'}).waitFor();
});
for (const phone of [false, true]) check(`damaged chats are said once, across the chat area, and one press brings them back ${phone ? 'on a phone' : 'on a computer'}`, {scene: 'damaged', phone}, async ({page, called, calls, engine, button}) => {
  const notice = page.getByRole('alert'), text = await notice.innerText(); assert.match(text, /Your chats could not be read/); assert.match(text, /good copy with 5 chats/);
  assert.equal(await notice.getByRole('button').count(), 1);
  assert.deepEqual(await notice.evaluate(n => { const at = n.getBoundingClientRect(), area = n.parentElement.getBoundingClientRect(); return [at.left - area.left, at.width - area.width]; }), [0, 0]);
  await button('Restore my chats').click(); assert.deepEqual(await called('sessions.recover'), {copy: 'c0py'});
  await notice.waitFor({state: 'detached'}); await page.getByText('Your chats are back.').waitFor(); await page.getByText('Forecast timeout').first().waitFor({state: 'attached'});
  // Also with nothing connected and nothing else here, and without a copy.
  await engine(`Object.assign(state, {threads: [], projects: [], project: null, recovery: {reason: 'list', copy: '', chats: 0}}); for (const a of Object.values(state.agents)) a.state = 'disconnected';`);
  await button('Start with an empty list').click(); await notice.waitFor({state: 'detached'}); assert.deepEqual(await calls('sessions.recover'), [{copy: 'c0py'}, {copy: ''}]);
});
check('a damaged chat is named and the others stay usable', {scene: 'damaged-chat'}, async ({page, called, engine, button}) => {
  const notice = page.getByRole('alert'); assert.match(await notice.innerText(), /1 chat could not be read[^]*good copy of “[^”]+”/); await page.locator('.chat-row').nth(1).click(); await called('chat.open');
  await button('Restore this chat').click(); assert.deepEqual(await called('sessions.recover'), {copy: 'c0py'}); await page.getByText('Your chat is back.').waitFor();
  await engine(`state.recovery = {reason: 'chats', copy: 'x', chats: 1, damaged: ['One', 'Two']};`); assert.match(await notice.innerText(), /2 chats could not be read[^]*good copy of 1 of them/);
  await engine(`state.recovery = {reason: 'chats', copy: 'x', chats: 0, damaged: ['One', '']};`); assert.match(await notice.innerText(), /no good copy of “One” and “Untitled”\. They go from the list/); await button('Go on without').waitFor();
  await engine(`state.recovery = {reason: 'space', copy: '', chats: 0};`); assert.match(await notice.innerText(), /need more free space/); await button('Try again').waitFor();
});
