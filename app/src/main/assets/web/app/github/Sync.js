/* Between this device and GitHub: get what is new, push, and ask to bring work in with a pull request. */
import {html, useEffect, useState} from '../../vendor/preact.js';
import {act, toast, useStore} from '../store.js';
import {call} from '../bridge.js';
import {Button, Dialog, Field} from '../ui.js';
import {Icon} from '../icons.js';
import {plural} from '../format.js';
import {openLink} from '../shell/actions.js';
import {BranchMenu} from './Branch.js';
import {pickRepo} from './Repos.js';

/** Whether the project's own scripts may run with a commit: {} when nothing has to be asked, null when the user closed the question. */
export async function scriptsFor(status, ask) {
  if (!status.askScripts) return {};
  const answer = await ask({title: 'Run this project’s scripts?', message: 'This project comes with its own scripts that start with every commit, for example to check the files. Run them only if you trust where the project comes from. Your answer is kept for this project.', confirm: 'Commit without them', other: 'Run them'});
  return answer ? {scripts: answer === 'other'} : null;
}

function Propose({status, branch, ask, onClose, onDone}) {
  const chat = useStore(s => s.engine.thread?.title || ''), [title, setTitle] = useState(chat), [body, setBody] = useState(''), [busy, setBusy] = useState(false), n = status.files.length;
  const create = async event => {
    event.preventDefault(); if (!title.trim() || busy) return;
    const scripts = n ? await scriptsFor(status, ask) : {}; if (!scripts) return;
    setBusy(true); const pull = await act('github.propose', {title: title.trim(), body: body.trim(), ...scripts}); setBusy(false);
    if (pull) { toast(`Pull request #${pull.number} is on GitHub.`, {action: {label: 'Open', run: () => openLink(pull.url)}}); onDone(pull); }
  };
  const own = branch === status.github.base;
  return html`<${Dialog} title="Create a pull request" width="30rem" dismissable=${!busy} onClose=${onClose} foot=${html`<${Button} kind="ghost" disabled=${busy} onClick=${onClose}>Cancel<//><${Button} kind="primary" busy=${busy} disabled=${!title.trim()} onClick=${create}>Create<//>`}>
    <form class="set-form" onSubmit=${create}><${Field} label="Title"><input class="input" autofocus value=${title} onInput=${e => setTitle(e.target.value)}/><//>
      <${Field} label="Description" hint="Optional. What changed and why."><textarea class="input" rows="4" value=${body} onInput=${e => setBody(e.target.value)}/><//>
      <p class="hint">${[n > 0 && `${plural(n, 'changed file')} will be committed first.`, own ? `Your work goes on a new branch, so ${status.github.base} stays as it is until you merge.` : `It asks to bring ${branch} into ${status.github.base || 'the main branch'}.`].filter(Boolean).join(' ')}</p></form><//>`;
}

/** The bar above the changes of a project from GitHub. `reload` reads them again. */
export function Sync({status, repo, ask, reload}) {
  const signedIn = useStore(s => s.engine.github?.state === 'connected'), [pull, setPull] = useState(null), [busy, setBusy] = useState(''), [propose, setPropose] = useState(false), [offline, setOffline] = useState('');
  const {branch, github} = status;
  const check = () => call('github.check').then(found => { setPull(found.pull); setOffline(''); return reload(); }, error => setOffline(error.message));
  useEffect(() => { setPull(null); if (signedIn) check(); }, [signedIn, repo, branch]);
  const run = async (what, done) => { setBusy(what); if (await act('github.' + what) !== undefined) toast(done, {tone: 'success'}); setBusy(''); await check(); };
  const ready = status.files.length > 0 || github.ahead > 0 || github.published && branch !== github.base;
  return html`<div class="sync"><${BranchMenu} branch=${branch} onChange=${reload}/><span class="grow"/>
      ${!signedIn ? html`<${Button} size="sm" onClick=${pickRepo}>Connect GitHub<//>` : html`
        ${github.behind > 0 && html`<${Button} size="sm" icon="download" busy=${busy === 'pull'} disabled=${!!busy} onClick=${() => run('pull', 'You have the newest version.')}>Get ${plural(github.behind, 'change')}<//>`}
        ${github.ahead > 0 && html`<${Button} size="sm" icon="send" busy=${busy === 'push'} disabled=${!!busy} onClick=${() => run('push', 'Pushed to GitHub.')}>Push ${github.ahead}<//>`}
        ${pull ? html`<${Button} size="sm" icon="external" title=${pull.title} onClick=${() => openLink(pull.url)}>Pull request #${pull.number}<//>` : ready && html`<${Button} size="sm" kind="primary" disabled=${!!busy} onClick=${() => setPropose(true)}>Create pull request<//>`}`}</div>
    ${offline && html`<p class="sync-note"><${Icon} name="warn" size="sm"/><span>${offline}</span><button type="button" class="link" onClick=${check}>Try again</button></p>`}
    ${propose && html`<${Propose} status=${status} branch=${branch} ask=${ask} onClose=${() => setPropose(false)} onDone=${next => { setPropose(false); setPull(next); reload(); }}/>`}`;
}
