'use strict';
/* One preview server and one browser for a test file. The kits and tests open their pages with it. */
const fs = require('node:fs'), {chromium} = require('playwright'), {createServer} = require('../../tools/preview/server.cjs');
const CHROMIUM = '/opt/pw-browsers/chromium';
const launch = () => chromium.launch(fs.existsSync(CHROMIUM) ? {executablePath: CHROMIUM} : {});
/** `open(query, {context, before, prepare})` → a page with the mock engine. `page.problems` collects every error on it. */
function screens(test) {
  let server, browser;
  test.before(async () => { server = createServer(); await new Promise(done => server.listen(0, '127.0.0.1', done)); browser = await launch(); });
  test.after(async () => { await browser?.close(); server?.close(); });
  return async function open(query, {context: options, before, prepare} = {}) {
    const context = await browser.newContext(options), page = await context.newPage();
    page.setDefaultTimeout(8000); page.problems = []; page.url0 = `http://127.0.0.1:${server.address().port}/?${new URLSearchParams(query)}`;
    page.on('pageerror', error => page.problems.push(error.stack || error.message)); page.on('console', m => m.type() === 'error' && page.problems.push(m.text()));
    if (before) await page.addInitScript(before);
    await prepare?.(page); await page.goto(page.url0);
    page.calls = action => page.evaluate(name => window.__mock.calls.filter(c => c.action === name).map(c => c.args), action);
    /** The arguments of the nth call of an action, once it has happened. */
    page.called = async (action, nth = 1) => { await page.waitForFunction(([a, n]) => window.__mock.calls.filter(c => c.action === a).length >= n, [action, nth]); return (await page.calls(action))[nth - 1]; };
    /** Runs `change(mock, arg)` in the page, publishes the state and waits until it is drawn. */
    page.engine = (change, arg) => page.evaluate(`(${change})(window.__mock, ${JSON.stringify(arg ?? null)}); window.__mock.publish(); new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(done))))`);
    return page;
  };
}
module.exports = {launch, screens};
