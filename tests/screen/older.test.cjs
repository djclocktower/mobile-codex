'use strict';
/* The screen on Android WebView 88, the oldest version UpdateWebViewActivity lets through: everything newer is taken away from the browser here. */
const test = require('node:test'), assert = require('node:assert/strict'), start = require('./browser.cjs').screens(test);
const NEWER = /\b(oklch|oklab|lch|lab|color-mix|color|light-dark|round)\(|[\d.](dvh|svh|lvh|dvw|svw|lvw|lh|rlh|cqw|cqi|cqh|cqb)\b/;
const older = css => css.replace(/\/\*[^]*?\*\//g, '').replace(/([{;]\s*)[\w-]+\s*:\s*[^;{}]+/g, (declaration, before) => NEWER.test(declaration) ? before : declaration);
function forget() {
  for (const type of [Array.prototype, String.prototype, Object.getPrototypeOf(Int8Array.prototype)]) for (const name of ['at', 'findLast', 'findLastIndex', 'toSorted', 'toReversed', 'toSpliced', 'with', 'isWellFormed', 'toWellFormed']) delete type[name];
  for (const name of ['hasOwn', 'groupBy']) delete Object[name];
  for (const name of ['any', 'try', 'timeout']) delete AbortSignal[name];
  delete Map.groupBy; delete Promise.withResolvers; delete Array.fromAsync; delete crypto.randomUUID; delete window.structuredClone; delete HTMLElement.prototype.inert; delete HTMLElement.prototype.showPopover; delete Element.prototype.checkVisibility; delete Document.prototype.startViewTransition;
  // Rules a browser without :has() or container queries skips whole.
  const trim = rules => { for (let i = rules.cssRules.length; i--;) { const rule = rules.cssRules[i]; if (rule instanceof CSSContainerRule || /:has\(/.test((rule.selectorText || '').replace(/:is\([^]*\)/g, ''))) rules.deleteRule(i); else if (rule instanceof CSSMediaRule) trim(rule); } };
  addEventListener('DOMContentLoaded', () => [...document.styleSheets].forEach(trim));
}
const open = (scene, theme) => start({scene, platform: 'android', theme}, {context: {viewport: {width: 393, height: 852}, hasTouch: true, isMobile: true, reducedMotion: 'reduce'}, before: forget,
  prepare: page => page.route('**/*.css', async route => { const response = await route.fetch(); await route.fulfill({response, body: older(await response.text())}); })});
const PAGE = {light: 'rgb(250, 251, 252)', dark: 'rgb(17, 19, 21)'};
const LOOK = process.env.SHOTS; // a folder for screenshots, to look at them
for (const theme of ['light', 'dark']) test(`the oldest WebView shows conversations and dialogs in the app's colours (${theme})`, async () => {
  for (const scene of ['home', 'solo', 'team', 'question', 'approval', 'errors']) {
    const page = await open(scene, theme), shot = name => LOOK && page.screenshot({path: `${LOOK}/older-${name}-${theme}.png`}), size = selector => page.locator(selector).evaluate(el => { const {width, height} = el.getBoundingClientRect(); return [width, height]; });
    try {
      await page.waitForSelector(scene === 'home' ? '.composer' : '.tl-row'); await page.waitForTimeout(300);
      assert.equal(await page.evaluate(() => [].at === undefined || !/native/.test([].at)), true, 'the browser is older than the app needs');
      assert.equal(await page.evaluate(() => getComputedStyle(document.body).backgroundColor), PAGE[theme]); await shot(scene);
      if (scene === 'solo') {
        await page.getByRole('button', {name: /^Chats/}).click(); await page.waitForTimeout(200); assert.equal(await page.locator('.sidebar.drawer').isVisible(), true); await shot('drawer');
        await page.locator('.sidebar').getByRole('button', {name: /^Settings/}).click(); await page.waitForTimeout(200); assert.deepEqual(await size('.dialog.settings'), [393, 852]); await shot('settings'); await page.keyboard.press('Escape');
        await page.getByRole('textbox', {name: 'Message'}).fill('Hello'); await page.getByRole('button', {name: 'Send', exact: true}).click(); assert.equal((await page.called('chat.send')).text, 'Hello');
      }
      assert.deepEqual(page.problems, []);
    } finally { await page.context().close(); }
  }
});
