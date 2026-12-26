/* The window around the chat, with the mock engine: `check(name, {scene, phone, …}, async ({page, called, engine}) => …)`. */
const assert = require('node:assert/strict'), {screens} = require('./browser.cjs');
module.exports = test => {
  const start = screens(test);
  return (name, {scene = 'home', phone = false, width = phone ? 393 : 1360, height = 852, speed = 4, before, ...query}, run) => test(name, async () => {
    const page = await start({scene, speed, platform: phone ? 'android' : 'pc', ...query}, {context: {viewport: {width, height}, hasTouch: phone, isMobile: phone, reducedMotion: 'reduce'}, before});
    try {
      await page.waitForSelector('.app, .connect');
      await run({page, calls: page.calls, called: page.called, engine: change => page.engine(`({state}) => {${change}}`), button: (label, exact = true) => page.getByRole('button', {name: label, exact}), wide: () => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)});
      assert.deepEqual(page.problems, []);
    } finally { await page.context().close(); }
  });
};
