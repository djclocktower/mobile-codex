/* What several areas need to know about an agent: its model, its effort and what is left of its plan. */
import {act} from './store.js';

const EFFORT = {none: 'Off', minimal: 'Minimal', low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra', max: 'Max', ultra: 'Ultra'};
export const effortName = id => EFFORT[id] || id;
export const modelOf = agent => agent.models?.find(m => m.id === agent.model) || agent.models?.find(m => m.default) || agent.models?.[0];
/** The limit that runs out first is the one worth knowing. */
export const tightest = agent => (agent?.usage || []).reduce((low, row) => row.other ? low : !low || row.remaining < low.remaining ? row : low, null);
/** Always sends the full choice, so the engine never has to guess the rest. */
export const tune = (agent, patch) => act('agent.set', {agent: agent.id, model: modelOf(agent)?.id, effort: agent.effort, fast: !!agent.fast, ...patch});
/** What it works with: the chosen effort, or the one its model has by itself. */
export const effortOf = agent => agent.effort || modelOf(agent)?.defaultEffort || '';
/** Another model keeps the chosen effort and speed where it has them. Without a choice the model's own effort counts. */
export function pickModel(agent, id) {
  const next = agent.models.find(m => m.id === id), known = next.efforts || [];
  return tune(agent, {model: id, effort: known.includes(agent.effort) ? agent.effort : next.defaultEffort ? '' : known.includes('medium') ? 'medium' : known[known.length - 1] || '', fast: !!agent.fast && !!next.fast});
}
