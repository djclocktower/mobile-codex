/* Code mode and GitHub, against the mock engine. */
'use strict';
const test = require('node:test'), assert = require('node:assert/strict'), check = require('./shell-kit.cjs')(test);
const pickRow = (page, name) => page.getByRole('dialog').getByRole('button', {name}).click();

check('Chat and Code: one tap between a plain conversation and the project used last', {phone: true}, async ({page, called, calls, wide}) => {
  const code = page.getByRole('radio', {name: 'Code'}), chat = page.getByRole('radio', {name: 'Chat'});
  assert.equal(await code.getAttribute('aria-checked'), 'true'); await chat.click(); assert.deepEqual(await called('project.open'), {key: ''});
  await page.locator('.home-project').waitFor({state: 'detached'}); await page.locator('.composer').waitFor();
  await code.click(); assert.deepEqual(await called('project.open', 2), {key: 'weather'}); await page.locator('.home-project', {hasText: 'weather-app'}).waitFor(); assert.equal((await calls('chat.send')).length, 0); await wide();
});
check('Code without a project asks where: sign in with a code, choose, and it opens', {scene: 'fresh', phone: true}, async ({page, called, calls, engine, button, wide}) => {
  await engine(`state.agents.claude.state = 'connected'; state.draft.members = ['claude']; state.threads = [{id: 'x', title: 'Old', projectKey: '', updatedAt: 1, members: ['claude'], status: 'idle'}];`);
  await page.evaluate(() => import('/app/store.js').then(s => s.setUi({page: null})));
  await page.getByRole('radio', {name: 'Code'}).click(); await page.locator('.home-start').waitFor(); assert.equal(await page.locator('.composer').count(), 0);
  await page.getByRole('button', {name: /GitHub repository/}).click(); await button('Connect GitHub').click();
  await page.locator('.gh-code', {hasText: 'WDJB-MJHT'}).waitFor(); await wide(); await button('Copy the code and open GitHub').click(); await called('github.open');
  await page.getByRole('dialog', {name: 'Choose a repository'}).waitFor(); await pickRow(page, /portfolio/);
  assert.deepEqual(await called('github.copy'), {repo: 'sam/portfolio'}); await page.getByRole('dialog', {name: 'Getting the repository'}).waitFor();
  await page.locator('.home-project', {hasText: 'portfolio'}).waitFor(); assert.equal(await page.getByRole('dialog').count(), 0); assert.equal((await calls('github.connect')).length, 1);
});
check('a token: made on a page that is filled in, pasted, and a wrong one is explained', {token: 1}, async ({page, called, button}) => {
  await button('Add a project').click(); await page.getByRole('menuitem', {name: 'GitHub repository'}).click();
  await button('Open GitHub').click(); await called('github.tokenPage'); const field = page.getByLabel('GitHub token'); assert.equal(await field.getAttribute('type'), 'password');
  await field.fill('hello'); await button('Connect').click(); await page.getByText('This does not look like a GitHub token.').waitFor();
  await field.fill('ghp_abc'); await page.keyboard.press('Enter'); await page.getByRole('dialog', {name: 'Choose a repository'}).waitFor();
});
check('repositories: searched, private ones marked, any address works, and a copy can be stopped', {github: 'connected', speed: 1}, async ({page, called, calls, button}) => {
  await button('Add a project').click(); await page.getByRole('menuitem', {name: 'GitHub repository'}).click();
  const search = page.getByLabel('Search repositories'), rows = page.locator('.gh-repo'); await rows.nth(2).waitFor(); assert.equal(await page.locator('.gh-name .icon').count(), 2);
  await search.fill('hand'); await page.waitForFunction(() => document.querySelectorAll('.gh-repo').length === 1); assert.match(await rows.innerText(), /handbook/);
  await search.fill('nothing like it'); await page.getByText('Nothing found.').waitFor();
  await search.fill('https://github.com/someone/tool'); await page.getByText('Open this one from GitHub').waitFor(); await page.keyboard.press('Enter'); assert.deepEqual(await called('github.copy'), {repo: 'https://github.com/someone/tool'});
  await button('Stop').click(); await page.getByRole('dialog', {name: 'Choose a repository'}).waitFor(); assert.equal((await calls('github.stopCopy')).length, 1); assert.equal(await page.locator('.home-project', {hasText: 'tool'}).count(), 0);
});
check('changes of a repository: get, push, and a pull request with one button', {github: 'connected', repo: 1, phone: true}, async ({page, called, calls, engine, button, wide}) => {
  await page.evaluate(() => import('/app/store.js').then(s => s.setUi({panel: 'changes'}))); await called('github.check'); await wide();
  await button('Push 1').click(); await called('github.push'); await page.getByText('Pushed to GitHub.').waitFor(); await button('Push 1').waitFor({state: 'detached'});
  await button('Create pull request').click(); const dialog = page.getByRole('dialog', {name: 'Create a pull request'}); await dialog.getByText('3 changed files will be committed first. Your work goes on a new branch, so main stays as it is until you merge.').waitFor(); await wide();
  assert.equal(await dialog.getByRole('button', {name: 'Create'}).isDisabled(), true); await dialog.getByLabel('Title').fill('Rain alerts'); await dialog.getByLabel('Description').fill('Warns before rain.'); await dialog.getByRole('button', {name: 'Create'}).click();
  assert.deepEqual(await called('github.propose'), {title: 'Rain alerts', body: 'Warns before rain.'}); await page.getByText('Pull request #7 is on GitHub.').waitFor(); await dialog.waitFor({state: 'detached'});
  await page.locator('.sync').getByRole('button', {name: 'Pull request #7'}).click(); assert.deepEqual(await called('ui.openLink'), {url: 'https://github.com/sam/weather-app/pull/7'}); assert.equal((await calls('git.commit')).length, 0);
});
check('branches: another one, or a new one', {github: 'connected', repo: 1}, async ({page, called, button}) => {
  await button('Branch main').click(); await page.getByRole('menuitemradio', {name: /radar/}).click(); assert.deepEqual(await called('git.switch'), {branch: 'radar'});
  await button('Branch radar').click(); await page.getByRole('menuitem', {name: 'New branch'}).click(); await page.getByLabel('Branch name').fill('dark mode'); await page.keyboard.press('Enter'); assert.deepEqual(await called('git.switch', 2), {branch: 'dark-mode', create: true});
});
check('Settings shows the account and disconnects it after a question', {github: 'connected'}, async ({page, called, button}) => {
  await page.evaluate(() => import('/app/shell/actions.js').then(s => s.openSettings('agents', {at: 'github'}))); await button('Disconnect').click(); await page.getByRole('dialog', {name: 'Disconnect GitHub?'}).getByRole('button', {name: 'Disconnect'}).click(); await called('github.signOut'); await page.getByText('Not connected').waitFor();
});
