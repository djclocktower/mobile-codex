/* Ranks what was typed against names. Lower is better, null is no match.
   Adapted from T3 Code (MIT), packages/shared/src/searchRanking.ts. */
export const fold = text => String(text || '').normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase().replace(/\s+/g, ' ').trim();

function boundary(value, query, at) {
  for (; at >= 0; at = value.indexOf(query, at + 1)) if (/[ \-_/.]/.test(value[at - 1])) return at;
  return -1;
}
/** Letters in order, but not all over the place: "rdar" finds "radar", not every long sentence. */
function letters(value, query) {
  let best = null;
  for (let first = value.indexOf(query[0]); first >= 0; first = value.indexOf(query[0], first + 1)) {
    let last = first, gaps = 0;
    for (const letter of query.slice(1)) {
      const at = value.indexOf(letter, last + 1);
      if (at < 0) return best;
      gaps += at - last - 1; last = at;
    }
    if (gaps <= query.length + 2) best = Math.min(best ?? Infinity, first * 2 + gaps * 3);
  }
  return best;
}
function one(value, term) {
  if (value === term) return 0;
  const longer = Math.min(64, value.length - term.length), at = value.indexOf(term);
  if (at === 0) return 100 + longer;
  if (at > 0) { const word = boundary(value, term, at); return word > 0 ? 200 + word * 2 + longer : 400 + at * 2 + longer; }
  const loose = term.length > 1 ? letters(value, term) : null;
  return loose === null ? null : 700 + loose + longer;
}
/** Every word typed has to be in the name or, for less, in the other words. */
export function score(query, name, words = '') {
  let total = 0;
  for (const term of fold(query).split(' ')) {
    const direct = one(fold(name), term), other = fold(words).includes(term) ? 600 : null;
    if (direct === null && other === null) return null;
    total += Math.min(direct ?? Infinity, other ?? Infinity);
  }
  return total;
}
export const rank = (query, items) => items.map(item => ({item, value: score(query, item.label, item.words)})).filter(r => r.value !== null).sort((a, b) => a.value - b.value).map(r => r.item);
