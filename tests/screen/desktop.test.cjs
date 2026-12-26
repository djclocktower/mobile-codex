'use strict';
/* The PC page with its real bridge script, against a small stand-in for the local server. */
const test = require('node:test'), assert = require('node:assert/strict'), http = require('node:http'), fs = require('node:fs'), path = require('node:path'), {launch} = require('./browser.cjs');
const web = path.resolve(__dirname, '../../app/src/main/assets/web'), own = path.resolve(__dirname, '../../desktop/src/main/resources/desktop');
const types = {'.css': 'text/css', '.js': 'application/javascript', '.html': 'text/html', '.woff2': 'font/woff2'};
const snapshot = {ready: true, version: '1.0.0', platform: 'pc', agents: {codex: {id: 'codex', name: 'Codex', state: 'connected', accounts: [], models: [], usage: []}}, projects: [], project: null, threads: [], thread: null, draft: {members: ['codex'], lead: 'codex', access: 'ask'}, approvals: [], permissions: {allFilesAccess: true}};
const folders = {'/home/me': ['Work', 'Music'], '/home/me/Work': ['site'], '/home/me/Work/new-one': []};
const listing = at => ({path: at, parent: at === '/home/me' ? '/home' : path.dirname(at), home: '/home/me', roots: [{name: '/', path: '/'}], entries: (folders[at] || []).map(name => ({name, path: at + '/' + name}))});
let server, browser, stream, seen, uploads;
const answers = {
  state: () => snapshot, 'desktop.ready': () => ({}), 'desktop.browse': async a => { if (/slow/.test(a.path)) await new Promise(done => setTimeout(done, 500)); if (a.path === '/nowhere') throw new Error('Not a folder.'); return listing(a.path || '/home/me'); }, 'desktop.mkdir': a => listing(a.path + '/' + a.name),
  'desktop.draft': () => ({draftKey: 'd1'}), 'notifications.state': () => ({enabled: false, vibration: false, permission: true}), 'notifications.configure': a => a, 'ui.textSize': a => ({percent: a.percent || 100}), 'updates.state': () => ({status: 'idle', revision: 0}),
};
const push = (name, data) => stream.write('data: ' + JSON.stringify({name, data}) + '\n\n');
test.before(async () => {
  server = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://x'); let body = ''; if (req.method === 'POST') for await (const chunk of req) body += chunk;
    if (url.pathname === '/events') { res.writeHead(200, {'Content-Type': 'text/event-stream'}); res.write(': connected\n\n'); stream = res; return; }
    if (url.pathname === '/bridge') { const {id, action, args} = JSON.parse(body); seen.push({action, args}); res.writeHead(204).end(); let result = {}, error = null; try { result = await answers[action]?.(args) ?? {}; } catch (e) { error = e.message; } return push('response', {id, result, error}); }
    if (url.pathname === '/upload') { uploads.push({name: url.searchParams.get('name'), body}); return res.writeHead(200, {'Content-Type': 'application/json'}).end(JSON.stringify({id: 'f' + uploads.length, name: url.searchParams.get('name'), mime: 'text/plain', size: body.length, image: false})); }
    if (url.pathname.startsWith('/download/')) return res.writeHead(200, {'Content-Disposition': 'attachment'}).end('saved');
    if (url.pathname === '/') return res.writeHead(200, {'Content-Type': 'text/html'}).end(fs.readFileSync(path.join(web, 'index.html'), 'utf8').replace("connect-src 'none'", "connect-src 'self'").replace('<!-- host:styles -->', '<link rel="stylesheet" href="desktop/desktop.css">').replace('<!-- host:scripts -->', '<script src="desktop/shim.js"></script>'));
    const file = url.pathname.startsWith('/desktop/') ? path.join(own, path.basename(url.pathname)) : path.join(web, url.pathname);
    if (!fs.existsSync(file)) return res.writeHead(204).end();
    res.writeHead(200, {'Content-Type': types[path.extname(file)] || 'application/octet-stream'}).end((url.pathname === '/desktop/shim.js' ? 'window.__mobileCodexDesktop={"textSize":{"percent":115}};\n' : '') + (/js|css/.test(path.extname(file)) ? fs.readFileSync(file, 'utf8') : '') || fs.readFileSync(file));
  });
  await new Promise(done => server.listen(0, '127.0.0.1', done));
  browser = await launch();
});
test.after(async () => { await browser?.close(); stream?.end(); server?.closeAllConnections(); server?.close(); });
async function open(run) {
  seen = []; uploads = []; const origin = 'http://127.0.0.1:' + server.address().port, context = await browser.newContext({viewport: {width: 1200, height: 800}}), page = await context.newPage(), problems = [];
  await context.grantPermissions(['notifications'], {origin}); page.setDefaultTimeout(6000); page.on('pageerror', e => problems.push(e.message));
  await page.goto(origin + '/'); await page.locator('.app').waitFor();
  const called = async (action, nth = 1) => { for (let i = 0; i < 100; i++) { const rows = seen.filter(c => c.action === action); if (rows.length >= nth) return rows[nth - 1].args; await page.waitForTimeout(20); } throw new Error('Never called: ' + action); };
  await run({page, called}); await context.close(); assert.deepEqual(problems, []);
}
test('a folder is chosen in the page: browse, type a path, make a new one', () => open(async ({page, called}) => {
  await page.keyboard.press('Control+k'); await page.keyboard.type('open a folder'); await page.keyboard.press('Enter');
  const dialog = page.getByRole('dialog', {name: 'Open a folder'}); await dialog.getByRole('button', {name: 'Work', exact: true}).click(); await dialog.getByRole('button', {name: 'site'}).waitFor();
  await dialog.getByLabel('Folder path').fill('/nowhere'); await page.keyboard.press('Enter'); await dialog.getByRole('alert').getByText('Not a folder.').waitFor();
  await dialog.getByRole('button', {name: 'New folder'}).click(); await page.keyboard.type('new-one'); await page.keyboard.press('Enter'); assert.deepEqual(await called('desktop.mkdir'), {path: '/home/me/Work', name: 'new-one'}); await dialog.getByText('No folders in here.').waitFor();
  await dialog.getByRole('button', {name: 'Choose this folder'}).click(); assert.deepEqual(await called('project.pick'), {path: '/home/me/Work/new-one'});
  await page.keyboard.press('Control+k'); await page.keyboard.type('open a folder'); await page.keyboard.press('Enter'); await dialog.waitFor(); await page.keyboard.press('Escape'); await dialog.waitFor({state: 'detached'}); assert.equal(seen.filter(c => c.action === 'project.pick').length, 1);
}));
test('the folder in the field is the one chosen, without Enter, before the list follows, and never another one', () => open(async ({page, called}) => {
  const dialog = page.getByRole('dialog', {name: 'Open a folder'}), field = dialog.getByLabel('Folder path'), choose = dialog.getByRole('button', {name: 'Choose this folder'});
  const show = async () => { await page.keyboard.press('Control+k'); await page.keyboard.type('open a folder'); await page.keyboard.press('Enter'); await dialog.getByRole('button', {name: 'Work', exact: true}).waitFor(); };
  await show(); await field.fill('/home/me/Work'); await choose.click(); assert.deepEqual(await called('project.pick'), {path: '/home/me/Work'});
  await show(); await field.fill('/home/slow'); await page.keyboard.press('Enter'); await choose.click(); assert.deepEqual(await called('project.pick', 2), {path: '/home/slow'});
  await show(); await field.fill('/nowhere'); await choose.click(); await dialog.getByRole('alert').getByText('Not a folder.').waitFor(); assert.equal(seen.filter(c => c.action === 'project.pick').length, 2);
  // An answer that comes late does not replace the folder that was opened after it.
  await field.fill('/home/slow'); await page.keyboard.press('Enter'); await dialog.getByRole('button', {name: 'Music'}).click(); await page.waitForTimeout(700); assert.equal(await field.inputValue(), '/home/me/Music');
  await choose.click(); assert.deepEqual(await called('project.pick', 3), {path: '/home/me/Music'});
}));
test('dropped files are uploaded and handed to the message', () => open(async ({page}) => {
  await page.evaluate(() => { const old = window.mobileCodexEvent; window.mobileCodexEvent = (name, data) => { if (name === 'attachments.picked') window.__picked = data; old(name, data); };
    const data = new DataTransfer(); data.items.add(new File(['hello'], 'notes.txt', {type: 'text/plain'})); window.dispatchEvent(new DragEvent('dragenter', {dataTransfer: data})); window.__hint = document.documentElement.classList.contains('desktop-drop'); window.dispatchEvent(new DragEvent('drop', {dataTransfer: data, cancelable: true})); });
  await page.waitForFunction(() => window.__picked); const {picked, hint, left} = await page.evaluate(() => ({picked: window.__picked, hint: window.__hint, left: document.documentElement.classList.contains('desktop-drop')}));
  assert.deepEqual([picked.draftKey, picked.attachments[0].name, picked.errors.length, hint, left], ['d1', 'notes.txt', 0, true, false]); assert.deepEqual(uploads, [{name: 'notes.txt', body: 'hello'}]);
}));
test('saved files download, text size applies to the page, losing the app is said', () => open(async ({page}) => {
  assert.equal(await page.evaluate(() => getComputedStyle(document.documentElement).fontSize), '18.4px');
  const saved = page.waitForEvent('download'); push('desktop.download', {url: '/download/x', name: 'picture.png'}); assert.equal((await saved).suggestedFilename(), 'picture.png');
  await page.keyboard.press('Control+,'); await page.getByRole('navigation', {name: 'Settings'}).getByRole('button', {name: 'General'}).click(); await page.getByRole('button', {name: /^Text size/}).click(); await page.getByRole('menuitemradio', {name: 'Normal'}).click().catch(() => {});
  await page.getByRole('switch', {name: 'Notifications'}).click(); await page.keyboard.press('Escape');
  const banner = page.locator('.desktop-banner'); assert.equal(await banner.isVisible(), false); stream.destroy(); await banner.waitFor(); await banner.waitFor({state: 'hidden', timeout: 10000});
}));
