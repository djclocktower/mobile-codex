/* Opens the conversation in the preview, with the mock engine. */
const test = require('node:test'), {screens} = require('./browser.cjs');
const PIXEL = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64');
module.exports = function kit() {
  const start = screens(test); let last;
  return async function open(scene, {phone = false, width = phone ? 393 : 1200, height = phone ? 852 : 800} = {}) {
    await last?.context().close();
    const page = last = await start({scene, platform: phone ? 'android' : 'pc'}, {context: {viewport: {width, height}, hasTouch: phone, isMobile: phone}, prepare: page => page.route('**/images/**', route => route.fulfill({contentType: 'image/png', body: PIXEL}))});
    await page.waitForSelector('.tl-row');
    page.ui = () => page.evaluate(async () => { const {panel, panelArg} = (await import('/app/store.js')).get().ui; return {panel, panelArg}; });
    return page;
  };
};
