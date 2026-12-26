'use strict';
/* Opens the screen with the mock engine for the composer and approval tests. */
const {screens} = require('./browser.cjs'), assert = require('node:assert/strict');
const DEVICES = {pc: {viewport: {width: 1280, height: 820}}, android: {viewport: {width: 393, height: 852}, hasTouch: true, isMobile: true}, small: {viewport: {width: 320, height: 640}, hasTouch: true, isMobile: true}};
module.exports = function kit(test) {
  const start = screens(test);
  /** Runs `body` on a fresh page and fails on any page error. */
  return (name, {scene, device = 'pc', speed = 1}, body) => test(name, async () => {
    const page = await start({scene, speed, platform: device === 'pc' ? 'pc' : 'android'}, {context: DEVICES[device]});
    const tools = {
      page, open: () => page.goto(page.url0), field: page.getByRole('textbox', {name: 'Message'}), calls: page.calls, called: page.called,
      /** `source` is a function body with `state` and `arg`. */
      engine: (source, arg) => page.engine(`({state}, arg) => { ${source} }`, arg),
    };
    try { await tools.field.waitFor(); await body(tools); assert.deepEqual(page.problems, []); } finally { await page.context().close(); }
  });
};
