/* Highlighted code as Preact nodes, never as HTML. */
import {html, memo, useEffect, useMemo, useRef, useState} from '../../vendor/preact.js';
import hljs from '../../vendor/highlight.js';
import {Icon} from '../icons.js';
import {IconButton} from '../ui.js';
import {basename, cls} from '../format.js';
import {toast} from '../store.js';

const EXTENSIONS = {js: 'javascript', mjs: 'javascript', cjs: 'javascript', jsx: 'javascript', ts: 'typescript', tsx: 'typescript', mts: 'typescript', py: 'python', kt: 'kotlin', kts: 'kotlin', gradle: 'kotlin', rs: 'rust', h: 'cpp', cc: 'cpp', hpp: 'cpp', cs: 'csharp', rb: 'ruby', sh: 'bash', zsh: 'bash', shell: 'bash', console: 'bash', yml: 'yaml', html: 'xml', htm: 'xml', svg: 'xml', vue: 'xml', svelte: 'xml', plist: 'xml', scss: 'css', less: 'css', md: 'markdown', toml: 'ini', conf: 'ini', env: 'ini', properties: 'ini', patch: 'diff', ps1: 'powershell', jsonc: 'json', jsonl: 'json', json5: 'json'};
const LABELS = {javascript: 'JavaScript', typescript: 'TypeScript', python: 'Python', java: 'Java', kotlin: 'Kotlin', swift: 'Swift', go: 'Go', rust: 'Rust', c: 'C', cpp: 'C++', csharp: 'C#', php: 'PHP', ruby: 'Ruby', bash: 'Shell', json: 'JSON', yaml: 'YAML', xml: 'HTML', css: 'CSS', sql: 'SQL', markdown: 'Markdown', diff: 'Diff', ini: 'Config', dockerfile: 'Dockerfile', powershell: 'PowerShell', dart: 'Dart'};
/** The language of a file name, or of the word after ```. Empty when it is not known. */
export function language(name) {
  const word = basename(name).toLowerCase().trim();
  if (word.startsWith('dockerfile')) return 'dockerfile';
  const ext = word.split('.').pop(), id = EXTENSIONS[ext] || ext;
  return hljs.getLanguage(id) ? id : '';
}

/* highlight.js scopes → the few colours the screen uses. */
const TOKENS = {keyword: 'keyword', built_in: 'type', type: 'type', class: 'type', literal: 'number', number: 'number', string: 'string', regexp: 'string', subst: '', symbol: 'number', comment: 'comment', quote: 'comment', doctag: 'keyword', title: 'title', section: 'title', attr: 'attr', attribute: 'attr', property: 'attr', params: '', variable: 'attr', 'template-variable': 'attr', name: 'keyword', tag: '', selector: 'title', 'selector-tag': 'keyword', 'selector-class': 'title', 'selector-id': 'title', 'selector-attr': 'attr', 'selector-pseudo': 'keyword', meta: 'comment', addition: 'add', deletion: 'del', bullet: 'number', code: 'string', link: 'string', strong: 'keyword', emphasis: 'string'};
const LIMIT = 200_000, cache = new Map();
/** The code as lines of [kind, text] pairs. Unknown languages and huge files come back plain. */
export function tokenLines(code, lang) {
  const id = language(lang || ''), key = id + '\n' + code, known = cache.get(key);
  if (known) return known;
  const lines = [[]];
  const push = (kind, text) => text.split('\n').forEach((piece, i) => { if (i) lines.push([]); if (piece) lines[lines.length - 1].push([kind, piece]); });
  const walk = (node, kind) => {
    if (typeof node === 'string') return push(kind, node);
    const mapped = node.scope && TOKENS[node.scope.split('.')[0]];
    for (const child of node.children) walk(child, mapped ?? kind);
  };
  if (id && code.length < LIMIT) walk(hljs.highlight(code, {language: id, ignoreIllegals: true})._emitter.rootNode, ''); else push('', code);
  cache.set(key, lines);
  if (cache.size > 200) cache.delete(cache.keys().next().value);
  return lines;
}
export const spans = tokens => tokens.map(([kind, text]) => kind ? html`<span class=${'tok-' + kind}>${text}</span>` : text);
export function highlight(code, lang) {
  return tokenLines(String(code ?? ''), lang).flatMap((line, i) => i ? ['\n', ...spans(line)] : spans(line));
}

export async function copyText(text) {
  try { await navigator.clipboard.writeText(text); return true; } catch { /* no permission or an old web view */ }
  const area = document.createElement('textarea'), before = document.activeElement;
  area.value = text; area.className = 'sr-only'; document.body.append(area); area.select();
  const ok = document.execCommand('copy'); area.remove(); before?.focus?.({preventScroll: true});
  if (!ok) toast('Could not copy. Select the text instead.', {tone: 'error'});
  return ok;
}
/** `text` may be a function, so a long answer is only put together when it is needed. */
export function CopyButton({text, label = 'Copy', size = 'sm', class: extra}) {
  const [done, setDone] = useState(false), timer = useRef();
  useEffect(() => () => clearTimeout(timer.current), []);
  const copy = async event => {
    event.stopPropagation();
    if (!await copyText(typeof text === 'function' ? text() : text)) return;
    setDone(true); clearTimeout(timer.current); timer.current = setTimeout(() => setDone(false), 1600);
  };
  return html`<${IconButton} icon=${done ? 'check' : 'copy'} label=${done ? 'Copied' : label} size=${size} class=${extra} onClick=${copy}/>`;
}

/** `streaming`: the last line is still being written, so it stays plain until it is finished. */
export const CodeBlock = memo(function CodeBlock({code, lang = '', path = '', streaming = false}) {
  const [wrap, setWrap] = useState(false), source = String(code ?? '').replace(/\n$/, '');
  const id = language(path || lang), at = streaming ? source.lastIndexOf('\n') + 1 : source.length;
  const body = useMemo(() => highlight(source.slice(0, at), id), [source.slice(0, at), id]);
  return html`<figure class=${cls('code', wrap && 'wrap')}>
    <figcaption class="code-head"><span class=${cls('truncate', path && 'mono')} title=${path || undefined}>${path || LABELS[id] || lang || 'Text'}</span>
      <${IconButton} size="sm" label=${wrap ? 'Do not wrap lines' : 'Wrap lines'} aria-pressed=${String(wrap)} onClick=${() => setWrap(!wrap)}><${Icon} name="wrap"/><//><${CopyButton} text=${source} label="Copy code"/></figcaption>
    <pre tabindex="0" aria-label="Code"><code>${body}${source.slice(at)}</code></pre></figure>`;
});
