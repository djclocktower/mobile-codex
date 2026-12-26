/* Words and numbers for people. */
export const plural = (n, one, many = one + 's') => n + ' ' + (n === 1 ? one : many);
export function duration(ms) {
  if (!(ms >= 0)) return '';
  const s = Math.round(ms / 1000);
  if (ms < 950) return '';
  if (s < 60) return s + 's';
  if (s < 3600) return Math.floor(s / 60) + 'm' + (s % 60 ? ' ' + (s % 60) + 's' : '');
  return Math.floor(s / 3600) + 'h' + (Math.floor(s % 3600 / 60) ? ' ' + Math.floor(s % 3600 / 60) + 'm' : '');
}
export function ago(at, now = Date.now()) {
  if (!at) return '';
  const s = Math.max(0, (now - at) / 1000);
  if (s < 60) return 'now';
  if (s < 3600) return Math.floor(s / 60) + 'm';
  if (s < 86400) return Math.floor(s / 3600) + 'h';
  if (s < 604800) return Math.floor(s / 86400) + 'd';
  return new Date(at).toLocaleDateString(undefined, {month: 'short', day: 'numeric'});
}
export const clock = at => at ? new Date(at).toLocaleTimeString(undefined, {hour: 'numeric', minute: '2-digit'}) : '';
export function resets(at, now = Date.now()) {
  if (!at) return '';
  const ms = at - now;
  if (ms <= 0) return 'resets now';
  if (ms < 3600e3) return 'resets in ' + Math.max(1, Math.round(ms / 60e3)) + ' min';
  if (ms < 86400e3) return 'resets ' + clock(at);
  return 'resets ' + new Date(at).toLocaleDateString(undefined, {weekday: 'short', month: 'short', day: 'numeric'});
}
export function bytes(n) {
  if (!(n >= 0)) return '';
  if (n < 1024) return n + ' B';
  if (n < 1048576) return (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB';
  return (n / 1048576).toFixed(1) + ' MB';
}
/** "a.js, b.js and 3 more". */
export const few = (names, most = 3) => names.length > most + 1 ? `${names.slice(0, most).join(', ')} and ${names.length - most} more` : names.length > 1 ? `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}` : names[0] || '';
export const basename = path => String(path || '').split(/[\\/]/).filter(Boolean).pop() || '';
export const dirname = path => { const at = Math.max(String(path || '').lastIndexOf('/'), String(path || '').lastIndexOf('\\')); return at > 0 ? path.slice(0, at) : ''; };
/** "Claude", "Claude and Codex", "Claude, Codex and Gemini" */
export const list = words => words.length < 2 ? words.join('') : words.slice(0, -1).join(', ') + ' and ' + words[words.length - 1];
export const cls = (...parts) => parts.filter(Boolean).join(' ');
/** Markdown as one line of plain words, for previews. */
export const plain = text => String(text || '').replace(/```[^\n]*/g, ' ').replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1').replace(/^\s*(?:#{1,6}|[-*+>]|\d+\.)\s+/gm, '').replace(/(\*\*|__|`)(?=\S)([^\n]*?\S)\1/g, '$2').replace(/\s+/g, ' ').trim();
