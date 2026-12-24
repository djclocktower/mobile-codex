/* The window around the chat, with the mock engine: `check(name, {scene, phone, …}, async ({page, called, engine}) => …)`. */
const {chromium} = require('playwright'), assert = require('node:assert/strict'), fs = require('node:fs'), {createServer} = require('../../tools/preview/server.cjs');
module.exports = test => {
  let server, browser;
  test.before(async () => {
    server = createServer(); await new Promise(done => server.listen(0, '127.0.0.1', done));
    browser = await chromium.launch(fs.existsSync('/opt/pw-browsers/chromium') ? {executablePath: '/opt/pw-browsers/chromium'} : {});
  });
  test.after(async () => { await browser?.close(); server?.close(); });
  return (name, {scene = 'home', phone = false, width = phone ? 393 : 1360, height = 852, speed = 4, before}, run) => test(name, async () => {
    const context = await browser.newContext({viewport: {width, height}, hasTouch: phone, isMobile: phone, reducedMotion: 'reduce'}), page = await context.newPage(), problems = [];
    page.setDefaultTimeout(6000); page.on('pageerror', e => problems.push(e.message)); page.on('console', m => m.type() === 'error' && problems.push(m.text()));
    if (before) await page.addInitScript(before);
    await page.goto(`http://127.0.0.1:${server.address().port}/?scene=${scene}&speed=${speed}&platform=${phone ? 'android' : 'pc'}`);
    await page.waitForSelector('.app, .connect');
    const calls = action => page.evaluate(a => window.__mock.calls.filter(c => c.action === a).map(c => c.args), action);
    /** The arguments of the nth call of an action, once it has happened. */
    const called = async (action, nth = 1) => { await page.waitForFunction(([a, n]) => window.__mock.calls.filter(c => c.action === a).length >= n, [action, nth]); return (await calls(action))[nth - 1]; };
    const engine = change => page.evaluate(`(({state}) => {${change}})(window.__mock); window.__mock.publish(); new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))`);
    const button = (label, exact = true) => page.getByRole('button', {name: label, exact});
    const wide = () => page.evaluate(() => document.documentElement.scrollWidth - innerWidth);
    await run({page, calls, called, engine, button, wide});
    await context.close();
    assert.deepEqual(problems, []);
  });
};
