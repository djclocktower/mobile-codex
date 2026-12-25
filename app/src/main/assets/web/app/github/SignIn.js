/* Connecting GitHub: with a code where the app is known there, otherwise with a token the user makes. */
import {html, useState} from '../../vendor/preact.js';
import {act, toast, useStore} from '../store.js';
import {Button} from '../ui.js';
import {Icon} from '../icons.js';
import {copyText} from '../chat/Code.js';

function Code({code}) {
  const [opened, setOpened] = useState(false);
  const go = async () => { const copied = await copyText(code); if (await act('github.open') !== undefined) { setOpened(true); if (copied) toast('Code copied. Paste it on GitHub’s page.'); } };
  return html`<div class="gh-sign">
    ${code ? html`<p>Enter this code on GitHub’s page, then allow Ensemble. This screen goes on by itself.</p><output class="gh-code" aria-label="Your code">${code}</output>` : html`<p role="status"><span class="shimmer">Asking GitHub for a code</span></p>`}
    <${Button} kind="primary" wide icon="external" disabled=${!code} onClick=${go}>${opened ? 'Open GitHub again' : 'Copy the code and open GitHub'}<//><${Button} kind="ghost" wide onClick=${() => act('github.cancel')}>Cancel<//></div>`;
}
function Token({onBack}) {
  const [token, setToken] = useState(''), [busy, setBusy] = useState(false);
  const connect = async event => { event.preventDefault(); if (!token.trim() || busy) return; setBusy(true); if (await act('github.token', {token: token.trim()}) === undefined) setBusy(false); };
  return html`<form class="gh-sign" onSubmit=${connect}>
    <ol class="gh-steps"><li><p>Make a token on GitHub. The page is already filled in: choose how long it lasts, press <b>Generate token</b> at the bottom, and copy it.</p>
        <${Button} icon="external" onClick=${() => act('github.tokenPage')}>Open GitHub<//></li>
      <li><p>Paste it here.</p><div class="gh-token"><input class="input" type="password" autocomplete="off" autocapitalize="off" spellcheck=${false} placeholder="ghp_…" aria-label="GitHub token" value=${token} onInput=${e => setToken(e.target.value)}/>
        <${Button} kind="primary" type="submit" busy=${busy} disabled=${!token.trim()}>Connect<//></div></li></ol>
    ${onBack && html`<button type="button" class="link" onClick=${onBack}>Sign in with a code instead</button>`}</form>`;
}
export function SignIn() {
  const github = useStore(s => s.engine.github), [token, setToken] = useState(false);
  if (github.state === 'connecting') return html`<${Code} code=${github.code}/>`;
  return html`${github.error && html`<p class="set-problem" role="alert">${github.error}</p>`}
    ${token || !github.oneClick ? html`<${Token} onBack=${github.oneClick && (() => setToken(false))}/>`
      : html`<div class="gh-sign"><${Button} kind="primary" wide onClick=${() => act('github.connect')}>Connect GitHub<//><button type="button" class="link" onClick=${() => setToken(true)}>Use a token instead</button></div>`}
    <p class="gh-safe"><${Icon} name="lock" size="sm"/><span>The app uses this sign-in only when you press a button. It is not given to the agents.</span></p>`;
}
