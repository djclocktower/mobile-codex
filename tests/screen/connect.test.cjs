'use strict';
const test = require('node:test'), assert = require('node:assert/strict'), check = require('./shell-kit.cjs')(test);

check('one press connects an agent, then a folder, then the first chat', {scene: 'fresh', phone: true, speed: 1}, async ({page, called, calls, button, wide}) => {
  await page.getByRole('heading', {name: 'Connect your agents'}).waitFor(); assert.equal(await button('Start').count(), 0);
  await button('Connect Claude').click(); assert.deepEqual(await called('connect.start'), {agent: 'claude'});
  await page.getByText('Installing Claude. This happens once.').waitFor(); await page.getByText('%').first().waitFor();
  await page.getByText('Finish signing in in your browser.').waitFor(); assert.equal(await page.locator('[aria-current="step"]').innerText(), 'Sign in');
  await button('Open the page again').click(); assert.deepEqual(await called('connect.open'), {agent: 'claude'});
  await button('Show details').click(); await page.locator('.agent-log').getByText('85%').waitFor();
  await page.getByText('sam@example.com · Max').waitFor(); await page.getByText('Codex and Gemini can join later.').waitFor();
  await button('Start').click(); await page.getByRole('heading', {name: 'Where should they work?'}).waitFor();
  await page.getByRole('button', {name: 'Open a folder'}).click(); await called('project.pick');
  await page.locator('.app').waitFor(); assert.equal((await calls('connect.start')).length, 1); assert.ok(await wide() <= 0);
});
check('the pasted code, an error and cancelling', {scene: 'fresh'}, async ({page, called, engine, button}) => {
  await engine(`Object.assign(state.agents.claude, {state: 'connecting', step: 'waiting', needsCode: true, url: 'https://example.com'}); Object.assign(state.agents.gemini, {state: 'error', error: 'Google did not accept this account.', log: 'denied'})`);
  await page.getByLabel('Paste the code your browser shows. If there is none, paste the whole address of the page it ended on.').fill(' abc#def '); await page.keyboard.press('Enter');
  assert.deepEqual(await called('connect.code'), {agent: 'claude', code: 'abc#def'});
  await page.getByRole('alert').getByText('Google did not accept this account.').waitFor();
  await button('Cancel Claude').click(); assert.deepEqual(await called('connect.cancel'), {agent: 'claude'}); await button('Connect Claude').waitFor();
  await button('Try again: Gemini').click(); assert.deepEqual(await called('connect.start'), {agent: 'gemini'});
});
check('a browser that does not come back: the address or a code can be pasted', {scene: 'fresh', speed: 20}, async ({page, called, button}) => {
  await button('Connect Codex').click(); await button('Browser did not come back?').click(); assert.deepEqual(await called('connect.open'), {agent: 'codex', manual: true});
  await page.getByLabel(/^Paste the code/).fill('http://localhost:1455/auth/callback?code=x'); await button('Continue').click();
  assert.deepEqual(await called('connect.code'), {agent: 'codex', code: 'http://localhost:1455/auth/callback?code=x'}); await page.getByText('sam@example.com · Pro').waitFor();
});
check('sign-ins that are found a moment after the start change nothing on the screen but the usage', {late: 1, speed: 2}, async ({page}) => {
  await page.locator('.home').waitFor(); assert.equal(await page.locator('.connect, .composer-notice, .invite').count(), 0); assert.equal(await page.getByText('Connect an agent').count(), 0);
  const at = () => page.locator('.composer').boundingBox(), before = await at(); await page.locator('.usage-item', {hasText: '41%'}).waitFor(); assert.deepEqual(await at(), before);
});
check('Android asks for access to files before a folder', {scene: 'fresh', phone: true}, async ({page, called, engine, button}) => {
  await engine(`state.permissions.allFilesAccess = false`); await button('Connect Codex').click(); await button('Start').click();
  await button('Allow').click(); await called('ui.storageAccess'); assert.equal(await page.getByRole('button', {name: 'Open a folder'}).count(), 0);
  await engine(`state.permissions.allFilesAccess = true`); await page.getByRole('button', {name: 'New project'}).click();
  await page.getByLabel('Project name').fill('garden'); await page.keyboard.press('Enter');
  assert.deepEqual(await called('project.create'), {name: 'garden'}); await page.locator('.app').waitFor();
});
check('works on a small phone, and can be opened again later', {scene: 'fresh', phone: true, width: 320, height: 568}, async ({page, engine, button, wide}) => {
  await engine(`Object.assign(state.agents.claude, {state: 'connecting', step: 'waiting', needsCode: true, url: 'https://example.com', log: 'x'.repeat(300)})`);
  assert.ok(await wide() <= 0); await button('Cancel Claude').click(); await button('Connect Codex').click(); await button('Start').click(); await button('Start without a project').click(); await page.locator('.app').waitFor();
  await page.keyboard.press('Control+k'); await page.getByRole('combobox').waitFor(); await page.keyboard.type('connect an'); await page.keyboard.press('Enter');
  await button('Connect Gemini').waitFor(); await button('Back').click(); await page.locator('.app').waitFor();
});
check('fits with text at twice the size', {scene: 'fresh', phone: true}, async ({page, engine, wide}) => {
  await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; }); await engine(`Object.assign(state.agents.codex, {state: 'error', error: 'No connection.'})`);
  assert.ok(await wide() <= 0); for (const who of await page.locator('.agent-who').all()) assert.ok((await who.boundingBox()).width > 150);
});
