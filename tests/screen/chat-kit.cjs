/* Opens the conversation in the preview, with the mock engine. */
const {before, after} = require('node:test'), {chromium} = require('playwright'), {createServer} = require('../../tools/preview/server.cjs'), fs = require('node:fs');
module.exports = function kit() {
  let server, browser, context;
  const PIXEL = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64');
  before(async () => {
    server = createServer(); await new Promise(done => server.listen(0, '127.0.0.1', done));
    browser = await chromium.launch(fs.existsSync('/opt/pw-browsers/chromium') ? {executablePath: '/opt/pw-browsers/chromium'} : {});
  });
  after(async () => { await browser?.close(); server?.close(); });
  /** `page.problems` collects everything that went wrong on the page. */
  async function open(scene, {phone = false, width = phone ? 393 : 1200, height = phone ? 852 : 800} = {}) {
    await context?.close();
    context = await browser.newContext({viewport: {width, height}, hasTouch: phone, isMobile: phone});
    const page = await context.newPage(); page.setDefaultTimeout(5000); page.problems = [];
    page.on('pageerror', e => page.problems.push(e.message)); page.on('console', m => m.type() === 'error' && page.problems.push(m.text()));
    await page.route('**/images/**', route => route.fulfill({contentType: 'image/png', body: PIXEL}));
    await page.goto(`http://127.0.0.1:${server.address().port}/?scene=${scene}&platform=${phone ? 'android' : 'pc'}`); await page.waitForSelector('.tl-row');
    page.calls = action => page.evaluate(action => window.__mock.calls.filter(c => c.action === action).map(c => c.args), action);
    /** Changes the engine's state and publishes it: `change(mock, arg)` runs in the page. */
    page.engine = async (change, arg) => { await page.evaluate(`(${change})(window.__mock, ${JSON.stringify(arg ?? null)}); window.__mock.publish()`); await page.waitForTimeout(60); };
    page.ui = () => page.evaluate(async () => { const {panel, panelArg} = (await import('/app/store.js')).get().ui; return {panel, panelArg}; });
    return page;
  }
  return open;
};
