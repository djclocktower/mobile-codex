'use strict';
const test = require('node:test'), assert = require('node:assert/strict'), check = require('./shell-kit.cjs')(test);
const open = async (page, name) => { await page.keyboard.press('Control+,'); await page.getByRole('navigation', {name: 'Settings'}).getByRole('button', {name, exact: true}).click(); };

check('agents: model, effort, accounts and signing out', {}, async ({page, called, button}) => {
  await page.getByRole('button', {name: 'Agents and usage'}).click();
  await button('Claude model: Opus').click(); await page.getByRole('menuitemradio', {name: 'Haiku'}).click(); assert.deepEqual(await called('agent.set'), {agent: 'claude', model: 'haiku', effort: '', fast: false});
  await page.getByRole('button', {name: /^Claude effort/}).waitFor({state: 'detached'});
  await button('Codex effort: Medium').click(); await page.getByRole('menuitemradio', {name: 'Extra'}).click(); assert.deepEqual(await called('agent.set', 2), {agent: 'codex', model: 'gpt-codex', effort: 'xhigh', fast: false});
  await page.getByRole('switch', {name: 'Codex fast mode'}).click(); assert.equal((await called('agent.set', 3)).fast, true);
  assert.equal(await page.getByRole('meter', {name: 'Week left'}).nth(1).getAttribute('aria-valuenow'), '9');
  await page.getByRole('radio', {name: 'work@example.com'}).click(); assert.deepEqual(await called('connect.switch'), {agent: 'codex', key: 'b'});
  await button('Remove sam@example.com').click(); await button('Remove').click(); assert.deepEqual(await called('connect.remove'), {agent: 'codex', key: 'a'});
  await button('Use one').click(); await button('Refill').click(); await page.getByText('Your Codex limit is full again.').waitFor();
  await button('Claude account').click(); await page.getByRole('menuitem', {name: 'Update Claude'}).click(); await button('Update').click(); assert.deepEqual(await called('connect.start'), {agent: 'claude', update: true});
  await button('Codex account').click(); assert.equal(await page.getByRole('menuitem', {name: /^Update/}).count(), 0); await page.keyboard.press('Escape');
  await button('Gemini account').click(); await page.getByRole('menuitem', {name: 'Sign out'}).click(); await button('Sign out').click(); assert.deepEqual(await called('connect.signOut'), {agent: 'gemini'}); await button('Connect Gemini').waitFor();
  await page.keyboard.press('Escape'); await page.getByRole('dialog').waitFor({state: 'detached'});
});
check('a missing Gemini 4 Neon is explained, and another Google account is one press away', {}, async ({page, called, button}) => {
  await page.getByRole('button', {name: 'Agents and usage'}).click(); await page.getByText('Gemini 4 Neon is missing').waitFor();
  await button('Use another account').click(); await button('Continue').click(); assert.deepEqual(await called('connect.signOut'), {agent: 'gemini'}); assert.deepEqual(await called('connect.start'), {agent: 'gemini'});
});
check('a model works at its own effort until one is chosen', {before: () => addEventListener('DOMContentLoaded', () => { window.__mock.state.agents.codex.effort = ''; })}, async ({page, called, button}) => {
  await page.getByRole('button', {name: 'Agents and usage'}).click();
  await button('Codex effort: Low').waitFor(); await page.getByText('Our most capable and intuitive model.').waitFor();
  await button('Codex model: GPT Codex').click(); await page.getByRole('menuitemradio', {name: 'GPT Codex mini'}).click();
  assert.deepEqual(await called('agent.set'), {agent: 'codex', model: 'gpt-codex-mini', effort: '', fast: false});
  await button('Codex effort: Low').waitFor(); await page.getByText('Fast and affordable model for easier tasks.').waitFor();
});
check('nothing is said about Neon where Google offers it', {before: () => addEventListener('DOMContentLoaded', () => { window.__mock.state.agents.gemini.models.push({id: 'gemini-4-neon-high', label: 'Gemini 4 Neon (High)', efforts: []}); })}, async ({page, button}) => {
  await page.getByRole('button', {name: 'Agents and usage'}).click(); await button(/^Gemini model/).click(); await page.getByRole('menuitemradio', {name: 'Gemini 4 Neon (High)'}).waitFor(); assert.equal(await page.getByText('Neon is missing').count(), 0);
});
check('general: theme, text size, notifications, instructions for everyone', {}, async ({page, called, button}) => {
  await open(page, 'General'); await page.getByRole('radio', {name: 'Dark'}).click(); await page.waitForFunction(() => document.documentElement.dataset.theme === 'dark');
  await button('Text size: Normal').click(); await page.getByRole('menuitemradio', {name: 'Larger'}).click(); assert.deepEqual(await called('ui.textSize', 2), {percent: 130}); await button('Text size: Larger').waitFor();
  await page.getByRole('switch', {name: 'Notifications'}).click(); assert.deepEqual(await called('notifications.configure'), {enabled: false, vibration: true});
  const box = page.getByLabel('Instructions for all chats'); await page.waitForFunction(() => document.querySelector('.set-page textarea')?.value.startsWith('Prefer')); assert.equal(await button('Save').isDisabled(), true);
  await box.fill('Answer in Korean.'); await button('Save').click(); assert.equal((await called('instructions.save')).content, 'Answer in Korean.'); assert.deepEqual((await called('instructions.provider.save', 2)), {provider: 'agy', content: 'Answer in Korean.', revision: 'r1'});
});
check('different instructions are kept apart until someone joins them', {before: () => addEventListener('DOMContentLoaded', () => { window.__mock.actions['instructions.provider.read'] = a => { if (a.provider === 'agy') throw new Error('Not installed'); return {content: 'Only for Claude.', revision: 'r7'}; }; })}, async ({page, called, calls, button}) => {
  await open(page, 'General'); await page.getByRole('radio', {name: 'Codex'}).click(); assert.equal(await page.getByLabel('Instructions for all chats').inputValue(), 'Prefer small changes. Run the tests.'); assert.equal(await page.getByRole('radio', {name: 'Gemini'}).count(), 0);
  await button('Use this for every agent').click(); assert.deepEqual(await called('instructions.provider.save'), {provider: 'claude', content: 'Prefer small changes. Run the tests.', revision: 'r7'}); await called('instructions.save'); assert.equal((await calls('instructions.provider.save')).length, 1);
});
check('instructions that were not saved are still there after Settings was closed', {}, async ({page, button, calls}) => {
  const open = async () => { await button('Settings').click(); await button('General').click(); }, field = page.getByLabel('Instructions for all chats');
  await open(); await field.fill('Answer in Korean.'); await page.keyboard.press('Escape'); await page.getByRole('dialog').waitFor({state: 'detached'});
  await open(); assert.equal(await field.inputValue(), 'Answer in Korean.'); assert.equal((await calls('instructions.save')).length, 0); await button('Save').click(); await page.getByText('Saved.').waitFor();
});
check('a text size that could not be saved is not shown as chosen', {}, async ({page, button}) => {
  await open(page, 'General'); await button('Text size: Normal').waitFor(); await page.evaluate(() => { window.__mock.actions['ui.textSize'] = () => { throw Error('Not saved.'); }; });
  await button('Text size: Normal').click(); await page.getByRole('menuitemradio', {name: 'Larger'}).click(); await page.getByText('Not saved.').waitFor(); await button('Text size: Normal').waitFor();
});
check('tools: skills, plugins and connectors', {}, async ({page, calls, called, button}) => {
  const sent = async method => { await page.waitForFunction(m => window.__mock.calls.some(c => c.action === 'rpc' && c.args.method === m), method); return (await calls('rpc')).filter(c => c.method === method).at(-1).params; };
  await open(page, 'Tools'); await page.getByRole('switch', {name: 'pdf'}).click(); assert.deepEqual(await sent('skills/config/write'), {path: '/skills/pdf', enabled: true});
  await button('Add').first().click(); await called('skills.import'); await page.getByText('release-notes').waitFor();
  await button('Browse').click(); await page.keyboard.type('sentry'); await button('Add Sentry').click(); await page.getByText('It adds 2 skills, 1 connector.').waitFor(); await page.getByRole('dialog', {name: 'Add Sentry?'}).getByRole('button', {name: 'Add'}).click();
  await page.getByText('Sentry added.').waitFor(); assert.deepEqual(await sent('plugin/install'), {pluginName: 'sentry', remoteMarketplaceName: 'store'}); await page.keyboard.press('Escape'); await page.getByRole('switch', {name: 'Sentry'}).waitFor();
  await button('Sign in').click(); assert.deepEqual(await called('ui.openLink'), {url: 'https://example.com/sign-in'});
  await page.locator('.set-section', {hasText: 'Connectors'}).last().getByRole('button', {name: 'Add', exact: true}).click(); await page.getByLabel('Name').fill('docs'); await page.getByLabel('Address or command').fill('npx docs-server --fast'); await page.getByRole('dialog', {name: 'Add a connector'}).getByRole('button', {name: 'Add'}).click();
  await sent('config/mcpServer/reload'); assert.deepEqual(await sent('config/value/write'), {keyPath: 'mcp_servers.docs', value: {command: 'npx', args: ['docs-server', '--fast']}, mergeStrategy: 'replace'});
  assert.equal(await button('Remove github').count(), 0); await button('Remove linear').click(); await button('Remove').click(); await page.waitForFunction(() => window.__mock.calls.some(c => c.args.params?.value === null));
  await button('Check').click(); await page.getByText('git version').waitFor(); assert.equal(await page.getByText('Linux tools').count(), 0);
});
check('on a phone: pages, back, phone control, Linux, updates', {phone: true, width: 320, height: 640}, async ({page, called, button, wide}) => {
  await button('Chats, one needs you').tap(); await button('Settings').tap();
  for (const name of ['Agents', 'General', 'Tools', 'About']) { await page.getByRole('navigation', {name: 'Settings'}).getByRole('button', {name: new RegExp('^' + name)}).tap(); await page.getByRole('dialog', {name}).waitFor(); await page.waitForTimeout(80); assert.ok(await wide() <= 0, name); assert.ok(await page.locator('.settings .dialog-body').evaluate(n => n.scrollWidth <= n.clientWidth), name);
    if (name === 'Tools') { await page.getByRole('switch', {name: 'Phone control'}).tap(); await called('ui.phoneEnable'); await page.getByRole('switch', {name: 'Phone control', checked: true}).waitFor(); await page.getByText('Installed. Claude and Gemini run in them.').waitFor(); }
    if (name === 'About') { await button('Check').tap(); await button('Download').tap(); assert.deepEqual(await called('updates.download'), {sha256: 'abc'}); await button('Report a problem').tap(); assert.match((await called('ui.openLink')).url, /issues\/new$/); }
    assert.equal(await page.evaluate(() => window.ensembleBack()), true); await page.getByRole('dialog', {name: 'Settings'}).waitFor(); }
  await page.waitForTimeout(80); await page.evaluate(() => window.ensembleBack()); await page.getByRole('dialog').waitFor({state: 'detached'});
});
check('nothing is cut off with text at twice the size', {phone: true}, async ({page}) => {
  await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; });
  for (const name of ['Agents', 'General', 'Tools', 'About']) { await open(page, new RegExp('^' + name)); await page.getByRole('dialog', {name}).waitFor(); await page.waitForTimeout(150);
    assert.deepEqual(await page.locator('.settings .dialog-body').evaluate(n => [...n.querySelectorAll('button, input, textarea, h3, p')].filter(e => e.getBoundingClientRect().width && e.getBoundingClientRect().right > innerWidth).map(e => e.outerHTML.slice(0, 90))), [], name);
    await page.waitForTimeout(80); await page.evaluate(() => window.ensembleBack()); await page.getByRole('dialog', {name: 'Settings'}).waitFor(); await page.waitForTimeout(80); await page.evaluate(() => window.ensembleBack()); await page.getByRole('dialog').waitFor({state: 'detached'}); }
});
