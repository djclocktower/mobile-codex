/* A unified diff, drawn line by line. */
import {html, memo, useMemo, useState} from '../../vendor/preact.js';
import {cls, plural} from '../format.js';
import {DiffStat} from '../ui.js';
import {spans, tokenLines} from './Code.js';

const cleanPath = value => { const path = value.split('\t')[0].trim().replace(/^"(.*)"$/, '$1'); return path === '/dev/null' ? '' : path.replace(/^[ab]\//, ''); };
/**
 * Unified diff text → [{path, oldPath, status, additions, deletions, binary, hunks: [{section, rows}]}], one per file.
 * A row is {type: 'add' | 'del' | 'same', old, now, text}; `old` and `now` are line numbers.
 */
export function parseDiff(diff) {
  const files = []; let file = null, hunk = null, old = 0, now = 0, left = 0, right = 0;
  const start = () => { file = {path: '', oldPath: '', status: 'modified', additions: 0, deletions: 0, binary: false, hunks: []}; files.push(file); hunk = null; };
  for (const line of String(diff || '').replace(/\r\n/g, '\n').split('\n')) {
    // Counting the lines of a hunk keeps a removed "-- comment" from looking like a file header.
    const inside = hunk && (left > 0 || right > 0 || hunk.open);
    const mark = line[0];
    if (inside && (mark === '+' || mark === '-' || mark === ' ' || (line === '' && !hunk.open)) && !(hunk.open && /^(---|\+\+\+) /.test(line))) {
      const type = mark === '+' ? 'add' : mark === '-' ? 'del' : 'same';
      hunk.rows.push({type, old: type === 'add' ? 0 : old++, now: type === 'del' ? 0 : now++, text: line.slice(1)});
      if (type !== 'add') left--; if (type !== 'del') right--;
      if (type === 'add') file.additions++; else if (type === 'del') file.deletions++;
    } else if (line.startsWith('diff --git ')) { start(); const names = line.match(/ "?a\/(.+?)"? "?b\/(.+?)"?$/); if (names) { file.oldPath = names[1]; file.path = names[2]; } }
    else if (line.startsWith('@@')) {
      if (!file) start();
      const at = line.match(/^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@ ?(.*)/);
      old = at ? +at[1] : old || 1; now = at ? +at[3] : now || 1; left = at ? +(at[2] ?? 1) : 0; right = at ? +(at[4] ?? 1) : 0;
      file.hunks.push(hunk = {section: at ? at[5] : line.replace(/^@@ ?| ?@@$/g, ''), rows: [], open: !at});
    } else if (line.startsWith('--- ')) { if (!file || file.hunks.length) start(); hunk = null; file.oldPath = cleanPath(line.slice(4)); if (!file.oldPath) file.status = 'added'; }
    else if (line.startsWith('+++ ')) { if (!file) start(); const path = cleanPath(line.slice(4)); if (path) file.path = path; else { file.status = 'deleted'; file.path = file.oldPath; } }
    else if (file && line.startsWith('new file')) file.status = 'added';
    else if (file && line.startsWith('deleted file')) file.status = 'deleted';
    else if (file && line.startsWith('rename to ')) { file.status = 'renamed'; file.path = line.slice(10); }
    else if (file && /^(Binary files|GIT binary patch)/.test(line)) file.binary = true;
  }
  return files;
}

/** Lines a changed block shares keep their colour; the words that differ get a stronger one. */
function changedRange(before, after) {
  let from = 0; const most = Math.min(before.length, after.length);
  while (from < most && before[from] === after[from]) from++;
  let end = 0; while (end < most - from && before[before.length - 1 - end] === after[after.length - 1 - end]) end++;
  // Lines with little in common are simply different lines.
  return from + end < Math.max(before.length, after.length) * .4 ? null : {before: [from, before.length - end], after: [from, after.length - end]};
}
function marked(tokens, [from, to]) {
  const out = []; let at = 0;
  for (const [kind, text] of tokens) {
    for (const [a, b, on] of [[at, from, false], [from, to, true], [to, Infinity, false]]) {
      const piece = text.slice(Math.max(0, a - at), Math.max(0, b - at));
      if (piece) out.push(on ? html`<mark>${spans([[kind, piece]])}</mark>` : spans([[kind, piece]]));
    }
    at += text.length;
  }
  return out;
}
/** Highlights the old and the new text of a hunk as a whole, so strings and comments over several lines are right. */
function drawn(hunk, lang) {
  const side = skip => tokenLines(hunk.rows.filter(row => row.type !== skip).map(row => row.text).join('\n'), lang);
  const before = side('add'), after = side('del'), rows = []; let o = 0, n = 0;
  for (const row of hunk.rows) { const tokens = row.type === 'del' ? before[o] : after[n]; if (row.type !== 'add') o++; if (row.type !== 'del') n++; rows.push({...row, tokens: tokens || []}); }
  for (let i = 0; i < rows.length;) {
    if (rows[i].type !== 'del') { i++; continue; }
    let middle = i; while (rows[middle]?.type === 'del') middle++;
    let end = middle; while (rows[end]?.type === 'add') end++;
    if (end - middle === middle - i) for (let k = i; k < middle; k++) {
      const twin = rows[middle + k - i], range = changedRange(rows[k].text, twin.text);
      if (range) { rows[k].range = range.before; twin.range = range.after; }
    }
    i = end;
  }
  return rows;
}
const EDGE = 3;
/** Long stretches without a change become one row that opens. */
function folded(rows, key) {
  const out = [];
  for (let i = 0; i < rows.length;) {
    let end = i; while (rows[end]?.type === 'same') end++;
    const head = i ? EDGE : 0, tail = end < rows.length ? EDGE : 0;
    if (end - i > head + tail + 4) { out.push(...rows.slice(i, i + head), {type: 'fold', id: key + ':' + i, rows: rows.slice(i + head, end - tail)}, ...rows.slice(end - tail, end)); i = end; }
    else if (end > i) { out.push(...rows.slice(i, end)); i = end; }
    else out.push(rows[i++]);
  }
  return out;
}
const Row = ({row}) => html`<div class=${cls('diff-row', {add: 'added', del: 'removed'}[row.type])}><span class="diff-num" data-n=${row.old || ''}/><span class="diff-num now" data-n=${row.now || ''}/><span class="diff-sign" aria-hidden="true">${row.type === 'add' ? '+' : row.type === 'del' ? '−' : ''}</span><code>${row.range ? marked(row.tokens, row.range) : spans(row.tokens)}${!row.text && '\n'}</code></div>`;

function FileDiff({file, path, limit, onMore}) {
  const [open, setOpen] = useState(() => new Set());
  const lang = path || file.path;
  const rows = useMemo(() => file.hunks.flatMap((hunk, i) => {
    const last = file.hunks[i - 1]?.rows.findLast(row => row.now)?.now, first = hunk.rows.find(row => row.now)?.now, hidden = last && first ? first - last - 1 : 0;
    const gap = i || hunk.section ? [{type: 'gap', text: hunk.section, hidden}] : [];
    return [...gap, ...folded(drawn(hunk, lang), i)];
  }), [file, lang]);
  const shown = rows.slice(0, limit), rest = rows.length - shown.length;
  if (file.binary) return html`<p class="diff-note">This file is not text, so its changes cannot be shown.</p>`;
  if (!rows.length) return html`<p class="diff-note">No changes to the text.</p>`;
  return html`<div class="diff-scroll" tabindex="0" role="region" aria-label=${'Changes in ' + (path || file.path || 'this file')}><div class="diff-rows">
    ${shown.map((row, i) => row.type === 'gap' ? html`<div key=${i} class="diff-gap"><span>${[row.hidden > 0 && plural(row.hidden, 'unchanged line'), row.text].filter(Boolean).join(' · ')}</span></div>`
      : row.type !== 'fold' ? html`<${Row} key=${i} row=${row}/>`
      : open.has(row.id) ? row.rows.map(inner => html`<${Row} key=${row.id + inner.now} row=${inner}/>`)
      : html`<button key=${i} type="button" class="diff-gap" onClick=${() => setOpen(new Set(open).add(row.id))}><span>Show ${plural(row.rows.length, 'unchanged line')}</span></button>`)}
  </div></div>${rest > 0 && html`<button type="button" class="more-row" onClick=${onMore}>Show ${plural(rest, 'more line')}</button>`}`;
}
/** `path` names the file when the diff does not. `maxLines` shows the start and a button for the rest. */
export const Diff = memo(function Diff({diff, path = '', wrap = false, maxLines = 400}) {
  const files = useMemo(() => parseDiff(diff), [diff]), [all, setAll] = useState(false);
  if (!String(diff || '').trim()) return html`<p class="diff-note">Nothing to show for this file.</p>`;
  if (!files.some(file => file.hunks.length || file.binary)) return html`<div class="diff"><pre class="diff-raw">${diff}</pre></div>`;
  return html`<div class=${cls('diff', wrap && 'wrap')}>${files.map((file, i) => html`<section key=${file.path || i}>
    ${files.length > 1 && html`<header class="diff-file"><span class="mono truncate" title=${file.path}>${file.path}</span><${DiffStat} ...${file}/></header>`}
    <${FileDiff} file=${file} path=${files.length > 1 ? file.path : path} limit=${all ? Infinity : maxLines} onMore=${() => setAll(true)}/></section>`)}</div>`;
});
