/* Markdown as Preact nodes. A finished block is never parsed or drawn again while the answer grows. */
import {html, memo, useRef} from '../../vendor/preact.js';
import {Lexer} from '../../vendor/marked.js';
import {Icon} from '../icons.js';
import {act, get, setUi} from '../store.js';
import {basename, cls} from '../format.js';
import {CodeBlock} from './Code.js';

const ENTITIES = {amp: '&', lt: '<', gt: '>', quot: '"', apos: '\'', nbsp: '\u00a0', copy: '©', reg: '®', trade: '™', hellip: '…', mdash: '—', ndash: '–', larr: '←', rarr: '→', times: '×', middot: '·', bull: '•'};
const plain = text => String(text ?? '').replace(/&(?:#(\d{1,7})|#x([\da-f]{1,6})|([a-z]+));/gi, (all, dec, hex, name) => {
  if (name) return ENTITIES[name] ?? all;
  const code = dec ? +dec : parseInt(hex, 16);
  return code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : all;
});

/* References to files: src/app.js:12, ./app.js#L12, "app.js" in code. */
const TYPES = 'jsx?|tsx?|[cm]js|mts|json[cl5]?|html?|s?css|less|vue|svelte|mdx?|txt|py|java|kts?|gradle|swift|go|rs|c|cc|cpp|h|hpp|cs|php|rb|sh|bash|ps1|bat|ya?ml|toml|ini|cfg|conf|env|properties|xml|svg|png|jpe?g|webp|gif|pdf|sql|dart|lua|r|csv|lock|log|patch|diff';
const LINE = '(?::(\\d+)(?:[:-]\\d+)*|#L(\\d+)(?:-L?\\d+)?)?';
const WHOLE = new RegExp(`^((?:[a-z]:)?(?:[\\w.@~()\\[\\]+-]*[\\\\/])*[\\w.@+()\\[\\]-]*\\.(?:${TYPES})|(?:[\\w.@-]+/)*(?:Dockerfile|Makefile|LICENSE|\\.gitignore))${LINE}$`, 'i');
const IN_TEXT = new RegExp(`(?<![\\w/\\\\.:@-])((?:\\.{0,2}/)?(?:[\\w.@()\\[\\]-]+/)+[\\w.@()\\[\\]-]*\\.(?:${TYPES}))${LINE}(?![\\w/-])`, 'gi');
export function fileRef(text) {
  const match = /^[a-z]+:\/\//i.test(text) ? null : WHOLE.exec(text);
  return match && {path: match[1], line: +(match[2] || match[3]) || 0};
}
/** Agents write whole paths, project paths or just a name. The Files panel wants a project path. */
export function projectPath(path) {
  const {engine} = get(), root = (engine.project?.path || '').replaceAll('\\', '/').replace(/\/$/, '');
  let name = path.replaceAll('\\', '/').replace(/^\.\//, '');
  if (root && name.startsWith(root + '/')) name = name.slice(root.length + 1);
  if (name.includes('/')) return name;
  // A bare name: this chat probably touched the file already.
  for (const message of [...(engine.thread?.messages || [])].reverse()) for (const row of [...(message.parts || []), ...(message.checkpoint?.files || [])]) if (row.path?.endsWith('/' + name)) return projectPath(row.path);
  return name;
}
export const openFile = (path, line = 0) => setUi({panel: 'files', panelArg: {path: projectPath(path), line}});
export function FileLink({path, line, children}) {
  const open = event => { event.preventDefault(); event.stopPropagation(); if (event.type === 'click') openFile(path, line); };
  return html`<a class="file-ref" href="#file" title=${'Open ' + path + (line ? ', line ' + line : '')} onClick=${open} onAuxClick=${open}>${children}</a>`;
}

const web = href => { try { const url = new URL(href); return url.protocol === 'https:' || (url.protocol === 'http:' && /^(localhost|127\.0\.0\.1|\[::1\])$/.test(url.hostname)) ? url.href : ''; } catch { return ''; } };
function Link({href, title, children, autolink}) {
  // "www.example.com" gets http from the parser. Only secure pages open, and pages served on this device.
  const url = web(autolink ? href.replace(/^http:\/\/www\./, 'https://www.') : href), file = !url && fileRef(plain(decode(href)));
  if (file) return html`<${FileLink} ...${file}>${children}<//>`;
  if (!url) return html`<span title=${href}>${children}</span>`;
  const open = event => { event.preventDefault(); if (event.button < 2) act('ui.openLink', {url}); };
  return html`<a href=${url} title=${title || undefined} rel="noopener noreferrer" onClick=${open} onAuxClick=${open}>${children}</a>`;
}
const decode = href => { try { return decodeURI(href); } catch { return href; } };

function withFiles(text) {
  const out = []; let at = 0;
  for (const match of text.matchAll(IN_TEXT)) {
    out.push(text.slice(at, match.index), html`<${FileLink} path=${match[1]} line=${+(match[2] || match[3]) || 0}>${match[0]}<//>`);
    at = match.index + match[0].length;
  }
  return out.length ? [...out, text.slice(at)] : text;
}
const inline = (tokens = [], inLink = false) => tokens.map(token => {
  switch (token.type) {
    case 'text': case 'escape': return token.tokens ? inline(token.tokens, inLink) : inLink ? plain(token.text) : withFiles(plain(token.text));
    case 'strong': return html`<strong>${inline(token.tokens, inLink)}</strong>`;
    case 'em': return html`<em>${inline(token.tokens, inLink)}</em>`;
    case 'del': return html`<del>${inline(token.tokens, inLink)}</del>`;
    case 'codespan': { const file = !inLink && fileRef(token.text), code = html`<code>${token.text}</code>`; return file ? html`<${FileLink} ...${file}>${code}<//>` : code; }
    case 'br': return html`<br/>`;
    case 'link': return html`<${Link} href=${token.href} title=${token.title} autolink=${token.autolink}>${inline(token.tokens, true)}<//>`;
    // Pictures on the web would tell their server who is reading, so they stay links.
    case 'image': return html`<${Link} href=${token.href} title=${token.title}>${plain(token.text) || basename(token.href) || 'Image'}<//>`;
    case 'html': return /^<br\s*\/?>$/i.test(token.raw.trim()) ? html`<br/>` : token.raw.startsWith('<!--') ? null : token.raw;
    case 'checkbox': return null;
    default: return plain(token.text ?? token.raw);
  }
});

function blocks(tokens, tail = false) { return tokens.map((token, i) => html`<${Block} key=${i} token=${token} tail=${tail && i === tokens.length - 1}/>`); }
function Item({item, tail}) {
  const body = item.tokens.filter(token => token.type !== 'checkbox');
  return html`<li class=${item.task ? 'task' : undefined}>${item.task && html`<span class=${cls('md-check', item.checked && 'on')} role="img" aria-label=${item.checked ? 'Done' : 'Not done'}>${item.checked && html`<${Icon} name="check" size="sm"/>`}</span>`}
    ${item.task ? html`<div>${blocks(body, tail)}</div>` : blocks(body, tail)}</li>`;
}
/** `tail`: this block is still being written. */
const Block = memo(function Block({token, tail}) {
  switch (token.type) {
    case 'space': case 'def': return null;
    case 'heading': return html`<${'h' + Math.min(6, token.depth + 1)} class=${'md-h' + token.depth}>${inline(token.tokens)}<//>`;
    case 'paragraph': return html`<p>${inline(token.tokens)}</p>`;
    case 'text': return token.tokens ? inline(token.tokens) : withFiles(plain(token.text));
    case 'code': return html`<${CodeBlock} code=${token.text} lang=${(token.lang || '').split(/[\s{:]/)[0]} path=${fenceName(token.lang)} streaming=${tail}/>`;
    case 'blockquote': return html`<blockquote>${blocks(token.tokens, tail)}</blockquote>`;
    case 'hr': return html`<hr/>`;
    case 'list': {
      const items = token.items.map((item, i) => html`<${Item} key=${i} item=${item} tail=${tail && i === token.items.length - 1}/>`), kind = cls(token.loose && 'loose', token.items.some(item => item.task) && 'tasks') || undefined;
      return token.ordered ? html`<ol class=${kind} start=${token.start || 1}>${items}</ol>` : html`<ul class=${kind}>${items}</ul>`;
    }
    case 'table': return html`<div class="md-table" tabindex="0" role="region" aria-label="Table"><table><thead><tr>${token.header.map((cell, i) => html`<th key=${i} data-align=${cell.align || undefined}>${inline(cell.tokens)}</th>`)}</tr></thead>
      <tbody>${token.rows.map((row, r) => html`<tr key=${r}>${row.map((cell, i) => html`<td key=${i} data-align=${cell.align || undefined}>${inline(cell.tokens)}</td>`)}</tr>`)}</tbody></table></div>`;
    default: return token.raw.startsWith('<!--') ? null : html`<p>${token.raw}</p>`;
  }
}, (a, b) => a.tail === b.tail && a.token.type === b.token.type && a.token.raw === b.token.raw);
/** ```js title="src/app.js"  or  ```src/app.js */
function fenceName(info = '') {
  const named = /(?:title|file(?:name)?|path)=["']?([^"'\s}]+)/.exec(info);
  return named ? named[1] : /[\\/]/.test(info) && fileRef(info.trim()) ? info.trim() : '';
}

/**
 * Makes the end of an unfinished answer look the way it will look when it is finished:
 * markers without their other half are completed or held back, instead of showing and then vanishing.
 */
export function settle(text) {
  const lines = text.split('\n'); let fence = '';
  for (const line of lines.slice(0, -1)) {
    const mark = /^\s*(`{3,}|~{3,})(.*)$/.exec(line);
    if (mark && !fence) fence = mark[1]; else if (mark && mark[1][0] === fence[0] && mark[1].length >= fence.length && !mark[2].trim()) fence = '';
  }
  const last = lines.pop();
  if (/^\s*(`+|~+)[^`]*$/.test(last) && (/^\s*(```|~~~)/.test(last) || !last.trim().replace(/[`~]/g, ''))) return lines.join('\n') + (lines.length ? '\n' : '');
  if (fence) return text;
  // A lone marker could become a list, a rule or a heading.
  if (/^\s*([-=*+_#>]+|\d{1,3}[.)]?)\s*$/.test(last)) return lines.join('\n');
  // A table is only a table once its second line is there.
  const table = [last]; while (lines.length && /^\s*\|/.test(lines[lines.length - 1])) table.unshift(lines.pop());
  if (/^\s*\|/.test(table[0])) {
    const ready = table.length > 2 || (table.length === 2 && /^\s*\|(\s*:?-+:?\s*\|)+\s*$/.test(table[1]) && table[1].split('|').length >= table[0].trim().replace(/\|?$/, '|').split('|').length);
    return ready ? [...lines, ...table].join('\n') : lines.join('\n');
  }
  let start = lines.length; while (start && lines[start - 1].trim()) start--;
  const before = lines.slice(0, start), paragraph = [...lines.slice(start), last].join('\n');
  return [...before, close(paragraph)].join('\n');
}
function close(text) {
  let out = text.replace(/!?\[([^\]\n]*)(?:\](?:\([^)\n]*)?)?$/, (all, label) => /^[ xX]?$/.test(label) ? '' : label);
  out = out.replace(/(^|\s)(\*{1,3}|_{1,3}|~~?|`+)$/, '$1');
  const code = out.split('`').length - 1;
  if (code % 2) return out + '`';
  const words = out.replace(/`[^`]*`/g, '');
  for (const mark of ['**', '~~']) if ((words.split(mark).length - 1) % 2) out = out.replace(mark === '**' ? /\*$/ : /~$/, '').trimEnd() + mark;
  const single = words.replace(/\*\*/g, '').replace(/^\s*\*\s/gm, '');
  if ((single.match(/\*/g) || []).length % 2 && /(^|[\s(])\*[^\s*][^*]*$/.test(single)) out = out.trimEnd() + '*';
  return out;
}

/** Parses again only from the last block on. */
function parse(text, before) {
  if (before?.text === text) return before;
  const kept = []; let at = 0, last = (before?.tokens.length || 0) - 1;
  while (last > 0 && before.tokens[last].type === 'space') last--;
  for (const token of before?.tokens.slice(0, Math.max(0, last)) || []) { if (!text.startsWith(token.raw, at)) break; kept.push(token); at += token.raw.length; }
  return {text, tokens: [...kept, ...Lexer.lex(text.slice(at), {gfm: true})]};
}
export const Markdown = memo(function Markdown({text = '', streaming = false, class: extra}) {
  const ref = useRef(null), source = String(text ?? '').replace(/\r\n?/g, '\n');
  ref.current = parse(streaming ? settle(source) : source, ref.current);
  return html`<div class=${cls('md', extra)}>${blocks(ref.current.tokens, streaming)}</div>`;
});
