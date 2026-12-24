/* What the timeline draws, worked out from the thread. No screen code, so it is easy to test.
   The idea of one stable list of rows is adapted from T3 Code (MIT), MessagesTimeline.logic. */

/** One row per message, except that the work of a team is one row for the whole run. */
export function buildRows({messages = [], runs = [], working = false, lead = '', members = []}) {
  const teams = new Map(runs.filter(run => run.tasks?.length).map(run => [run.id, run])), byStart = new Map([...teams.values()].map(run => [run.messageId, run]));
  const work = new Map(), reports = new Set(), rows = [], placed = new Set();
  for (const message of messages) if (teams.has(message.runId) && message.role === 'assistant') {
    if (message.phase === 'report') reports.add(message.runId);
    else work.set(message.runId, [...(work.get(message.runId) || []), message]);
  }
  const place = run => { if (!run || placed.has(run.id)) return; placed.add(run.id); rows.push({kind: 'team', key: run.id, run, messages: work.get(run.id) || [], reported: reports.has(run.id)}); };
  for (const message of messages) {
    const run = teams.get(message.runId);
    if (message.role === 'user') { rows.push({kind: 'user', key: message.id, message}); place(byStart.get(message.id)); }
    else if (message.role === 'system') rows.push({kind: 'system', key: message.id, message});
    else if (!run) rows.push({kind: 'reply', key: message.id, message, checkpoint: message.checkpoint || null});
    else { place(run); if (message.phase === 'report') rows.push({kind: 'reply', key: message.id, message, checkpoint: run.checkpoint || message.checkpoint || null}); }
  }
  // The engine has started, but nobody has said anything yet.
  const last = rows[rows.length - 1], busy = messages.some(message => message.status === 'streaming') || [...teams.values()].some(run => !run.endedAt);
  if (working && !busy) rows.push({kind: 'starting', key: 'starting', agent: (last?.kind === 'user' && last.message.to?.[0]) || lead || members[0] || ''});
  return rows;
}

/** A message in the order it happened: text, pictures, and steps and thoughts gathered in groups. */
export function segments(message) {
  const parts = message.parts?.length ? message.parts : message.text ? [{id: 'text', type: 'text', text: message.text}] : [], out = [];
  for (const [i, part] of parts.entries()) {
    const thinking = message.status === 'streaming' && i === parts.length - 1;
    if (part.type === 'step' || (part.type === 'thinking' && (part.text?.trim() || thinking))) {
      const group = out[out.length - 1];
      if (group?.type === 'work') group.parts.push(part); else out.push({type: 'work', key: part.id, parts: [part]});
    } else if (part.type === 'image' || (part.type === 'text' && part.text?.trim())) out.push({type: part.type, key: part.id, part});
  }
  return out;
}
/** The answer as text, without the steps. */
export const answerText = message => (message.parts?.length ? message.parts.filter(part => part.type === 'text' && part.text?.trim()).map(part => part.text.trim()).join('\n\n') : message.text) || message.text || '';
