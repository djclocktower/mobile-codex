'use strict';
/* Opens the screen with the mock engine for the composer and approval tests. */
const {chromium} = require('playwright'), {createServer} = require('../../tools/preview/server.cjs'), fs = require('node:fs'), assert = require('node:assert/strict');
const DEVICES = {pc: {viewport: {width: 1280, height: 820}}, android: {viewport: {width: 393, height: 852}, hasTouch: true, isMobile: true}, small: {viewport: {width: 320, height: 640}, hasTouch: true, isMobile: true}};
module.exports = function kit(test) {
  let browser, server;
  test.before(async () => {
    server = createServer(); await new Promise(done => server.listen(0, '127.0.0.1', done));
    browser = await chromium.launch(fs.existsSync('/opt/pw-browsers/chromium') ? {executablePath: '/opt/pw-browsers/chromium'} : {});
  });
  test.after(async () => { await browser?.close(); server?.close(); });
  /** Runs `body` on a fresh page and fails on any page error. */
  return (name, {scene, device = 'pc', speed = 1}, body) => test(name, async () => {
    const context = await browser.newContext(DEVICES[device]), page = await context.newPage(), problems = [];
    page.on('pageerror', e => problems.push(e.message)); page.on('console', m => m.type() === 'error' && problems.push(m.text()));
    const open = () => page.goto(`http://127.0.0.1:${server.address().port}/?scene=${scene}&speed=${speed}&platform=${device === 'pc' ? 'pc' : 'android'}`);
    const tools = {
      page, open, field: page.getByRole('textbox', {name: 'Message'}),
      calls: async action => (await page.evaluate(() => window.__mock.calls)).filter(c => c.action === action).map(c => c.args),
      /** The arguments of the first call, once it was made. */
      called: async (action, n = 1) => { await page.waitForFunction(([a, k]) => window.__mock.calls.filter(c => c.action === a).length >= k, [action, n]); return (await tools.calls(action))[n - 1]; },
      /** Changes the mock engine's state and publishes it. */
      engine: async (change, arg) => { await page.evaluate(([source, value]) => { new Function('state', 'arg', source)(window.__mock.state, value); window.__mock.publish(); }, [change, arg]); await page.waitForTimeout(60); },
    };
    try { await open(); await tools.field.waitFor(); await body(tools); assert.deepEqual(problems, []); } finally { await context.close(); }
  });
};
