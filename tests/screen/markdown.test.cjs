/* Answers, code and diffs as the conversation draws them. */
const {test} = require('node:test'), assert = require('node:assert/strict'), open = require('./chat-kit.cjs')();
/** Shows one finished or growing answer and nothing else. */
const show = (page, text, status = 'complete') => page.engine(({state}, [text, status]) => {
  const live = status === 'streaming'; state.thread.working = live;
  state.thread.messages = [{id: 'm', role: 'assistant', agent: 'claude', createdAt: Date.now(), endedAt: live ? 0 : Date.now(), status, error: '', text, parts: [{id: 'p', type: 'text', text}], checkpoint: null}];
}, [text, status]);

test('draws the usual Markdown and never runs what is in it', async () => {
  const page = await open('solo');
  await show(page, '# Title\n\nA **bold** *word* and `code`.\n\n- [x] done\n- [ ] open\n\n3. three\n4. four\n\n> quoted\n\n| A | B |\n| --- | ---: |\n| 1 | 2 |\n\n<img src=x onerror="window.hacked=1"><script>window.hacked=1</script>\n\n<b>raw</b> &amp; done');
  const md = page.locator('.md');
  assert.equal(await md.locator('h2').textContent(), 'Title');
  assert.equal(await md.locator('p strong').first().textContent(), 'bold');
  assert.deepEqual(await md.locator('.md-check').evaluateAll(all => all.map(el => el.getAttribute('aria-label'))), ['Done', 'Not done']);
  assert.equal(await md.locator('ol').getAttribute('start'), '3');
  assert.equal(await md.locator('blockquote').textContent(), 'quoted');
  assert.equal(await md.locator('td[data-align=right]').textContent(), '2');
  assert.match(await md.textContent(), /<b>raw<\/b> & done/);
  assert.equal(await md.locator('img, script').count(), 0);
  assert.equal(await page.evaluate(() => window.hacked), undefined);
  assert.deepEqual(page.problems, []);
});

test('opens secure links in the browser and files in the Files panel', async () => {
  const page = await open('solo');
  await show(page, 'See [the docs](https://example.com/docs), [local](http://localhost:5173), [plain](http://example.com), [bad](javascript:alert(1)), src/app.js:12 and `forecast.js`. Not a file: Node.js or 1.5/2.0.');
  assert.deepEqual(await page.locator('.md a').allTextContents(), ['the docs', 'local', 'src/app.js:12', 'forecast.js']);
  await page.click('.md a >> nth=0'); await page.click('.md a >> nth=1');
  assert.deepEqual((await page.calls('ui.openLink')).map(a => a.url), ['https://example.com/docs', 'http://localhost:5173/']);
  assert.match(page.url(), /scene=solo/, 'the app itself stays where it is');
  await page.click('.file-ref >> nth=0');
  assert.deepEqual(await page.ui(), {panel: 'files', panelArg: {path: 'src/app.js', line: 12}});
  assert.deepEqual(page.problems, []);
});

test('finds the project path of a file, also of one the chat already touched', async () => {
  const page = await open('solo');
  const paths = await page.evaluate(async () => { const {projectPath} = await import('/app/chat/Markdown.js'); return ['forecast.js', '/storage/emulated/0/Projects/weather-app/src/a.js', './b.js'].map(projectPath); });
  assert.deepEqual(paths, ['src/forecast.js', 'src/a.js', 'b.js']);
});

test('an unfinished answer never shows half a marker and keeps the finished blocks', async () => {
  const page = await open('solo');
  await show(page, 'First', 'streaming');
  const seen = await page.evaluate(async text => {
    const {send, state} = window.__mock, bad = [], frame = () => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)));
    let first, code, table;
    for (let i = 5; i < text.length; i++) {
      send('message.delta', {threadId: state.thread.id, id: 'm', partId: 'p', delta: text[i]}); await frame();
      const md = document.querySelector('.md'), words = [...md.children].filter(el => !el.matches('.code')).map(el => el.textContent).join('\n');
      if (/[*`|[\]]|---/.test(words)) bad.push([text.slice(0, i + 1).slice(-12), words.slice(-30)]);
      if (i === 60) [first, code] = md.children;
      table ||= md.querySelector('table');
    }
    const md = document.querySelector('.md');
    return {bad, kept: md.children[0] === first && md.children[1] === code && md.querySelector('table') === table, text: md.lastElementChild.textContent};
  }, 'First **paragraph** here.\n\n```js\nconst a = 1;\n```\n\n| Name | Count |\n| --- | --- |\n| one | 1 |\n\nLast *line* with `code` and [a link](https://example.com).');
  assert.deepEqual(seen, {bad: [], kept: true, text: 'Last line with code and a link.'});
  assert.deepEqual(page.problems, []);
});

test('code blocks name the file or language, wrap and copy', async () => {
  const page = await open('solo'); await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
  await show(page, '```ts title="src/a.ts"\nconst answer: number = 42; // ' + 'long '.repeat(60) + '\n```\n\n```\nplain\n```');
  const code = page.locator('.code').first(), wide = () => code.locator('pre').evaluate(el => el.scrollWidth > el.clientWidth + 1);
  assert.equal(await code.locator('figcaption > span').textContent(), 'src/a.ts');
  assert.equal(await code.locator('.tok-keyword').first().textContent(), 'const');
  assert.equal(await wide(), true); await code.getByLabel('Wrap lines', {exact: true}).click(); assert.equal(await wide(), false);
  await code.getByLabel('Copy code').click(); await code.getByLabel('Copied').waitFor();
  assert.match(await page.evaluate(() => navigator.clipboard.readText()), /^const answer: number = 42;/);
  assert.equal(await page.locator('.code').nth(1).locator('figcaption > span').textContent(), 'Text');
});

test('reads every shape of unified diff', async () => {
  const page = await open('solo');
  const files = await page.evaluate(async text => (await import('/app/chat/Diff.js')).parseDiff(text), [
    'diff --git a/src/a.sql b/src/a.sql', '--- a/src/a.sql', '+++ b/src/a.sql', '@@ -1,3 +1,3 @@ top', ' keep', '--- a comment', '-old', '+++ counter', '+new', '\\ No newline at end of file',
    'diff --git a/gone.txt b/gone.txt', 'deleted file mode 100644', '--- a/gone.txt', '+++ /dev/null', '@@ -1 +0,0 @@', '-bye',
    'diff --git a/pic.png b/pic.png', 'new file mode 100644', 'Binary files /dev/null and b/pic.png differ', ''].join('\n'));
  assert.deepEqual(files.map(f => [f.path, f.status, f.additions, f.deletions, f.binary]), [['src/a.sql', 'modified', 2, 2, false], ['gone.txt', 'deleted', 0, 1, false], ['pic.png', 'added', 0, 0, true]]);
  assert.deepEqual(files[0].hunks[0].rows.map(r => [r.type, r.old, r.now, r.text]), [['same', 1, 1, 'keep'], ['del', 2, 0, '-- a comment'], ['del', 3, 0, 'old'], ['add', 0, 2, '++ counter'], ['add', 0, 3, 'new']]);
});

test('a diff shows line numbers and the changed words, folds what did not change and shortens long ones', async () => {
  const page = await open('solo');
  const same = Array.from({length: 30}, (_, i) => ' line ' + i), added = from => `@@ -0,0 +${from},50 @@\n` + Array.from({length: 50}, (_, i) => '+row ' + i).join('\n');
  await page.engine(({state}, [one, two]) => {
    const step = (id, diff) => ({id, type: 'step', kind: 'edit', title: 'src/' + id + '.js', path: 'src/' + id + '.js', state: 'done', at: 1, ms: 1, additions: 1, deletions: 1, diff});
    state.thread.messages = [{id: 'm', role: 'assistant', agent: 'claude', createdAt: 1, endedAt: 2, status: 'complete', text: '', parts: [step('a', one), {id: 't', type: 'text', text: 'x'}, step('b', two)], checkpoint: null}];
  }, [['@@ -1,31 +1,31 @@', '-const speed = 1;', '+const speed = 2;', ...same].join('\n'), added(1) + '\n' + added(101)]);
  await page.click('.step-line >> nth=0');
  const first = page.locator('.diff').first();
  assert.equal(await first.locator('.removed mark').textContent(), '1'); assert.equal(await first.locator('.added mark').textContent(), '2');
  assert.equal(await first.locator('.diff-row').count(), 5);
  await first.getByText('Show 27 unchanged lines').click();
  assert.equal(await first.locator('.diff-row').count(), 32);
  assert.equal(await first.locator('.diff-row').last().locator('.now').getAttribute('data-n'), '31');
  await page.click('.step-line >> nth=1');
  const second = page.locator('.diff').nth(1);
  assert.equal(await second.locator('.diff-row').count(), 79); // 80 rows with the gap between the two parts
  await second.getByText('Show 21 more lines').click();
  assert.equal(await second.locator('.diff-row').count(), 100);
  assert.deepEqual(page.problems, []);
});

test('nothing makes a narrow phone scroll sideways', async () => {
  const page = await open('solo', {phone: true, width: 320, height: 700});
  await show(page, '| A long heading | Another long heading | A third one | And more |\n| --- | --- | --- | --- |\n| 1 | 2 | 3 | 4 |\n\n```js\n' + 'x'.repeat(200) + '\n```\n\n`' + 'y'.repeat(120) + '` ' + 'https://example.com/' + 'z'.repeat(120));
  assert.equal(await page.evaluate(() => { const el = document.querySelector('.timeline'); return el.scrollWidth <= el.clientWidth && document.documentElement.scrollWidth <= innerWidth; }), true);
  assert.equal(await page.locator('.md-table').evaluate(el => el.scrollWidth > el.clientWidth), true);
});
