#!/usr/bin/env node
/* Screenshots of the preview: node tools/preview/shots.cjs <out dir> [scene…]
   Every scene in both themes on a phone and a computer. Fails on any page error. */
'use strict';
const {chromium} = require('playwright'), {createServer} = require('./server.cjs'), fs = require('node:fs'), path = require('node:path');
(async () => {
  const [out = 'artifacts/shots', ...only] = process.argv.slice(2); fs.mkdirSync(out, {recursive: true});
  const scenes = only.length ? only : ['fresh', 'home', 'solo', 'team', 'team-done', 'approval', 'question', 'errors'];
  const server = createServer(); await new Promise(done => server.listen(0, '127.0.0.1', done));
  const browser = await chromium.launch(fs.existsSync('/opt/pw-browsers/chromium') ? {executablePath: '/opt/pw-browsers/chromium'} : {}), problems = [];
  for (const scene of scenes) for (const theme of ['light', 'dark']) for (const [device, options] of Object.entries({phone: {viewport: {width: 393, height: 852}, hasTouch: true, isMobile: true}, pc: {viewport: {width: 1360, height: 860}}})) {
    const context = await browser.newContext(options), page = await context.newPage();
    page.on('pageerror', e => problems.push(`${scene}/${theme}/${device}: ${e.message}`)); page.on('console', m => m.type() === 'error' && problems.push(`${scene}/${theme}/${device}: ${m.text()}`));
    await page.goto(`http://127.0.0.1:${server.address().port}/?scene=${scene}&theme=${theme}&platform=${device === 'pc' ? 'pc' : 'android'}`);
    await page.evaluate(() => document.fonts.ready); await page.waitForTimeout(350);
    await page.screenshot({path: path.join(out, `${scene}-${device}-${theme}.png`)}); await context.close();
  }
  await browser.close(); server.close();
  if (problems.length) { console.error([...new Set(problems)].join('\n')); process.exitCode = 1; }
})();
