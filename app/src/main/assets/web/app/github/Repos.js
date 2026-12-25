/* Choosing a repository from GitHub. It is copied to this device and opens as a project. */
import {html, useEffect, useMemo, useState} from '../../vendor/preact.js';
import {act, setUi, useStore} from '../store.js';
import {call} from '../bridge.js';
import {Button, Dialog, Skeleton} from '../ui.js';
import {Icon} from '../icons.js';
import {ago} from '../format.js';
import {rank} from '../shell/search.js';
import {SignIn} from './SignIn.js';

const PAGES = 10, SHOWN = 60;
let show = null;
/** Opens the picker. Resolves to true when a project was opened. */
export const pickRepo = () => new Promise(resolve => { setUi({sidebar: false}); if (show) show({resolve}); else resolve(false); });

/** All repositories, the ones worked on last first. The first page shows at once. */
function useRepos(on) {
  const [state, set] = useState({repos: null, error: ''}), [again, retry] = useState(0);
  useEffect(() => {
    if (!on) return;
    let live = true;
    (async () => {
      const all = [];
      try {
        for (let page = 1; page <= PAGES; page++) { const {repos, more} = await call('github.repos', {page}); if (!live) return; all.push(...repos); set({repos: [...all], error: ''}); if (!more) break; }
      } catch (error) { if (live) set({repos: all.length ? all : null, error: error.message}); }
    })();
    return () => { live = false; };
  }, [on, again]);
  return [state, () => { set({repos: null, error: ''}); retry(again + 1); }];
}
/** "owner/name" when that is what was typed or pasted. The engine checks it properly. */
const address = text => { const found = /^(?:(?:https?:\/\/)?(?:www\.)?github\.com\/|git@github\.com:)?([\w-]+\/[\w.-]+?)(?:\.git)?(?:\/.*)?$/i.exec(text.trim()); return found ? found[1] : ''; };

function Repo({repo, onPick}) {
  const [owner, name] = repo.name.split('/');
  return html`<li><button type="button" class="gh-repo" onClick=${() => onPick(repo.name)}><span class="grow"><span class="gh-name"><span class="truncate">${name}</span>${repo.private && html`<${Icon} name="lock" size="sm"/><span class="sr-only">private</span>`}</span>
    <small class="truncate">${repo.about ? `${owner} · ${repo.about}` : owner}</small></span>${repo.pushedAt && html`<time>${ago(Date.parse(repo.pushedAt))}</time>`}</button></li>`;
}
function Picker({onDone}) {
  const {state, copy, login} = useStore(s => s.engine.github), signedIn = state === 'connected', [query, setQuery] = useState(''), [{repos, error}, retry] = useRepos(signedIn);
  const typed = query.trim(), found = useMemo(() => { const rows = (repos || []).map(r => ({...r, label: r.name, words: r.about})); return typed ? rank(address(typed) || typed, rows) : rows; }, [repos, typed]);
  const other = address(typed), known = other && found.some(r => r.name.toLowerCase() === other.toLowerCase());
  const pick = async repo => { const project = await act('github.copy', {repo}); if (project && !project.cancelled) onDone(true); };
  const enter = event => { event.preventDefault(); if (other && !known) pick(typed); else if (typed && found.length) pick(found[0].name); };
  if (copy) return html`<${Dialog} title="Getting the repository" width="30rem" dismissable=${false} foot=${html`<${Button} kind="ghost" onClick=${() => act('github.stopCopy')}>Stop<//>`}>
    <div class="gh-copy" role="status"><b>${copy.repo}</b><progress max="100" value=${copy.percent}>${copy.percent}%</progress><p class="hint">${copy.percent ? copy.percent + '% done' : 'Asking GitHub'}. Large ones can take a few minutes.</p></div><//>`;
  return html`<${Dialog} title=${signedIn ? 'Choose a repository' : 'Connect GitHub'} width="32rem" full=${signedIn} onClose=${() => onDone(false)}>
    ${!signedIn && html`<${SignIn}/>`}
    <form class="gh-find" onSubmit=${enter}><input class="input" type="search" enterkeyhint="go" autocapitalize="off" spellcheck=${false} placeholder=${signedIn ? 'Search, or paste an address' : 'Or paste the address of a public repository'} aria-label=${signedIn ? 'Search repositories' : 'Address of a public repository'} value=${query} onInput=${e => setQuery(e.target.value)}/></form>
    <ul class="gh-repos">${other && !known && html`<${Repo} repo=${{name: other, about: 'Open this one from GitHub'}} onPick=${() => pick(typed)}/>`}${found.slice(0, SHOWN).map(r => html`<${Repo} key=${r.name} repo=${r} onPick=${pick}/>`)}</ul>
    ${signedIn && !repos && !error && html`<${Skeleton} lines=${5}/>`}
    ${error && html`<p class="set-problem" role="alert">${error} <button type="button" class="link" onClick=${retry}>Try again</button></p>`}
    ${found.length > SHOWN && html`<p class="hint">Search to find the other ${found.length - SHOWN}.</p>`}
    ${repos && !found.length && !other && html`<p class="hint">${typed ? 'Nothing found. You can also paste the address of any repository.' : `${login} has no repositories yet.`}</p>`}<//>`;
}
export function RepoHost() {
  const [request, set] = useState(null);
  useEffect(() => { show = set; return () => { show = null; }; }, []);
  return request && html`<${Picker} onDone=${opened => { set(null); request.resolve(opened); }}/>`;
}
