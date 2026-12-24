/* Lays the areas out and routes between them. */
import {html, render, useEffect, useErrorBoundary} from '../vendor/preact.js';
import {boot, connected, get, setUi, useStore} from './store.js';
import {call, on} from './bridge.js';
import {AskHost, Button, Empty, Toasts, closeTopLayer, useWide} from './ui.js';
import {Sidebar} from './shell/Sidebar.js';
import {Topbar} from './shell/Topbar.js';
import {Palette} from './shell/Palette.js';
import {Home} from './chat/Home.js';
import {Timeline} from './chat/Timeline.js';
import {Composer} from './chat/Composer.js';
import {Panel} from './panel/Panel.js';
import {Connect} from './connect/Connect.js';
import {Settings} from './settings/Settings.js';

/** One broken area must not take the rest of the app down. */
export function Guard({name, children}) {
  const [error, reset] = useErrorBoundary(e => console.error(name, e));
  if (error) return html`<${Empty} icon="warn" title="This part of the screen stopped working"><p>${String(error.message || error)}</p><${Button} size="sm" icon="retry" onClick=${reset}>Try again<//><//>`;
  return children;
}
function App() {
  const s = useStore(({loaded, engine, ui}) => ({
    loaded, chat: !!engine.thread, any: connected(engine).length > 0, history: engine.threads.length > 0,
    sidebar: ui.sidebar, sidebarHidden: ui.sidebarHidden, panel: ui.panel, page: ui.page, palette: ui.palette,
  }));
  const wide = useWide();
  if (!s.loaded) return html`<div class="splash" aria-label="Starting Ensemble"/>`;
  const page = s.page?.name;
  // Nothing connected and nothing to read: connecting is the only thing to do.
  if (page === 'connect' || (!s.any && !s.history && page !== 'settings')) return html`<${Guard} name="connect"><${Connect} first=${!s.any && !s.history}/><//>`;
  return html`<div class=${`app ${s.sidebarHidden ? 'sidebar-hidden' : ''} ${s.panel ? 'with-panel' : ''}`}>
    <${Guard} name="sidebar"><${Sidebar} wide=${wide} open=${s.sidebar}/><//>
    <main class="main"><${Topbar} wide=${wide}/>
      ${s.chat ? html`<${Guard} name="timeline"><${Timeline}/><//><${Guard} name="composer"><${Composer}/><//>` : html`<${Guard} name="home"><${Home}/><//>`}
    </main>
    ${s.panel && html`<${Guard} name="panel"><${Panel} wide=${wide}/><//>`}
    ${page === 'settings' && html`<${Guard} name="settings"><${Settings} ...${s.page}/><//>`}
    ${s.palette && html`<${Palette}/>`}
  </div>`;
}
function Root() {
  useEffect(() => {
    const off = on('notification.open', data => data.threadId && call('chat.open', {id: data.threadId}));
    const keys = event => {
      if (!(event.ctrlKey || event.metaKey) || event.altKey) return;
      const key = event.key.toLowerCase(), {ui} = get();
      if (key === 'k') { event.preventDefault(); setUi({palette: !ui.palette}); }
      else if (key === 'b' && !event.shiftKey) { event.preventDefault(); setUi({sidebarHidden: !ui.sidebarHidden}); }
    };
    addEventListener('keydown', keys);
    return () => { off(); removeEventListener('keydown', keys); };
  }, []);
  return html`<${App}/><${AskHost}/><${Toasts}/>`;
}
/** Android's back gesture. False lets the system leave the app. */
window.ensembleBack = () => {
  if (closeTopLayer()) return true;
  const {ui} = get();
  if (ui.page) { setUi({page: null}); return true; }
  if (ui.panel) { setUi({panel: null}); return true; }
  if (ui.sidebar) { setUi({sidebar: false}); return true; }
  return false;
};
render(html`<${Root}/>`, document.getElementById('app'));
boot();
