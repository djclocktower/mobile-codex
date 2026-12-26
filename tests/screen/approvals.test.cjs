'use strict';
const test = require('node:test'), assert = require('node:assert/strict'), screen = require('./composer-kit.cjs')(test);
const settled = page => page.locator('.ask-card:not(.settling)').waitFor();

screen('requests are answered oldest first, and the composer stays usable', {scene: 'approval'}, async ({page, field, called}) => {
  const card = page.locator('.ask-card');
  await card.getByRole('heading', {name: 'Claude wants to run a command'}).waitFor(); await card.getByText('1 of 2').waitFor();
  await card.getByText('git commit -am').waitFor(); await card.getByText('Saves the change to your repository.').waitFor();
  await field.fill('and then push'); await page.keyboard.press('Enter');
  assert.equal((await called('chat.send')).text, 'and then push');
  await settled(page); await card.getByRole('button', {name: 'Allow once'}).click();
  assert.deepEqual(await called('approval.respond'), {id: 'ap1', decision: 'once', answers: {}, note: ''});
  await card.getByRole('heading', {name: 'Codex wants to change geocode.js'}).waitFor(); await card.getByText('src/geocode.js', {exact: true}).waitFor(); await card.getByText('AbortSignal').waitFor();
  await settled(page); await card.getByRole('button', {name: 'Always in this chat'}).click();
  assert.equal((await called('approval.respond', 2)).decision, 'always'); await card.waitFor({state: 'detached'});
});
screen('an edit outside the project says where it really lands', {scene: 'approval', device: 'small'}, async ({page, engine}) => {
  await engine(`state.approvals = [{...state.approvals[1], path: 'docs/key.txt', outside: '/home/me/.ssh/key.txt', canAlways: false}];`);
  const card = page.locator('.ask-card'); await card.getByRole('note').getByText('Outside this project: /home/me/.ssh/key.txt').waitFor(); await card.getByText('docs/key.txt', {exact: true}).waitFor();
  assert.equal(await card.getByRole('button', {name: 'Always in this chat'}).count(), 0);
});
screen('a double click cannot answer the request that comes next', {scene: 'approval'}, async ({page, calls}) => {
  await settled(page); await page.getByRole('button', {name: 'Allow once'}).dblclick();
  await page.getByText('Codex wants to change geocode.js').waitFor(); await page.getByRole('button', {name: 'Allow once'}).click({force: true}); await page.waitForTimeout(80);
  assert.deepEqual((await calls('approval.respond')).map(a => a.id), ['ap1']);
});
screen('a card that changes under the finger has to settle again', {scene: 'approval'}, async ({page, engine, calls}) => {
  await settled(page); await engine(`state.approvals[0] = {...state.approvals[0], command: 'rm -rf build'};`);
  await page.getByRole('button', {name: 'Allow once'}).click({force: true}); await page.waitForTimeout(60); assert.equal((await calls('approval.respond')).length, 0);
});
screen('the keyboard: Enter in the card allows, Escape never denies', {scene: 'approval'}, async ({page, called, calls}) => {
  await settled(page); await page.locator('.ask-card').focus();
  await page.keyboard.press('Escape'); await page.waitForTimeout(60); assert.equal((await calls('approval.respond')).length, 0);
  await page.keyboard.press('Enter'); assert.equal((await called('approval.respond')).decision, 'once');
});
screen('deny, or say what to do instead', {scene: 'approval', device: 'android'}, async ({page, called}) => {
  await settled(page); await page.getByRole('button', {name: 'Tell Claude what to do instead'}).tap();
  await page.getByRole('textbox', {name: 'What Claude should do instead'}).fill('Use a branch'); await page.getByRole('button', {name: 'Deny and send'}).tap();
  assert.deepEqual(await called('approval.respond'), {id: 'ap1', decision: 'deny', answers: {}, note: 'Use a branch'});
  await page.getByText('Codex wants to change geocode.js').waitFor(); await settled(page); await page.getByRole('button', {name: 'Deny', exact: true}).tap();
  assert.deepEqual(await called('approval.respond', 2), {id: 'ap2', decision: 'deny', answers: {}, note: ''});
});
screen('a long command can be read to the end, with the buttons still in view', {scene: 'approval', device: 'small'}, async ({page, engine}) => {
  await engine(`state.approvals = [{...state.approvals[0], command: Array.from({length: 40}, (_, i) => 'step ' + i).join('\\n') + '\\nLAST'}];`);
  await page.getByRole('button', {name: 'Show all'}).tap();
  await page.getByText('LAST').scrollIntoViewIfNeeded(); assert.equal(await page.getByText('LAST').isVisible(), true);
  const view = await page.evaluate(() => { const allow = [...document.querySelectorAll('.ask-foot .btn')].pop().getBoundingClientRect(), field = document.querySelector('.composer').getBoundingClientRect(); return allow.bottom <= field.top && field.bottom <= innerHeight && document.documentElement.scrollWidth === 320; });
  assert.equal(view, true);
});
screen('questions: options, free text, several pages, secrets', {scene: 'question'}, async ({page, engine, called, calls}) => {
  await engine(`state.approvals[0].questions.push({id: 'q2', header: 'Checks', question: 'What should run first?', options: [{label: 'Tests', description: ''}, {label: 'Lint', description: ''}], multiple: true, secret: false, other: true}, {id: 'q3', header: 'Key', question: 'What is the deploy key?', options: [], multiple: false, secret: true, other: false});`);
  const card = page.locator('.ask-card'); await settled(page); await card.getByText('Question 1 of 3').waitFor();
  assert.equal(await card.getByRole('button', {name: 'Next'}).isDisabled(), true);
  await card.getByRole('radio', {name: /Vercel/}).check(); await card.getByPlaceholder('Something else…').fill('Netlify');
  assert.equal(await card.getByRole('radio', {name: /Vercel/}).isChecked(), false);
  await page.keyboard.press('Enter'); await card.getByText('What should run first?').waitFor();
  await card.getByRole('checkbox', {name: 'Tests'}).check(); await card.getByRole('checkbox', {name: 'Lint'}).check(); await card.getByRole('button', {name: 'Next'}).click();
  const key = card.getByLabel('Key'); assert.equal(await key.getAttribute('type'), 'password'); await key.fill('s3cret');
  await card.getByRole('button', {name: 'Back'}).click(); assert.equal(await card.getByRole('checkbox', {name: 'Lint'}).isChecked(), true); await card.getByRole('button', {name: 'Next'}).click();
  assert.equal((await calls('approval.respond')).length, 0);
  await card.getByRole('button', {name: 'Send 3 answers'}).click();
  assert.deepEqual((await called('approval.respond')).answers, {q1: ['Netlify'], q2: ['Tests', 'Lint'], q3: ['s3cret']});
});
screen('a request in another chat is one line that opens it', {scene: 'solo'}, async ({page, engine, called}) => {
  await engine(`state.approvals = [{id: 'z', threadId: 'th4', agent: 'codex', taskId: '', kind: 'command', title: 'Run a command', command: 'ls', questions: []}];`);
  assert.equal(await page.locator('.ask-card').count(), 0);
  await page.getByRole('button', {name: /Codex is waiting in “Landing page copy”/}).click();
  assert.deepEqual(await called('chat.open'), {id: 'th4'}); await page.locator('.ask-card').getByText('Codex wants to run a command').waitFor();
});
screen('an answer that did not arrive can be given again', {scene: 'approval'}, async ({page, called}) => {
  await page.evaluate(() => { window.__mock.actions['approval.respond'] = () => { throw new Error('Codex is not answering.'); }; });
  await settled(page); await page.getByRole('button', {name: 'Allow once'}).click(); await page.getByText('Codex is not answering.').waitFor();
  await page.getByRole('button', {name: 'Allow once'}).click(); await called('approval.respond', 2);
});
