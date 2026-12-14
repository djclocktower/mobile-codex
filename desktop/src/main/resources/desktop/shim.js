/* PC bridge. The packaged UI talks to `window.Native`; here that is a local server
   instead of an Android WebView. Loaded before every other script. */
(() => {
  'use strict';
  const boot = window.__mobileCodexDesktop || {};
  const pageId = (crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + '-' + Math.random().toString(36).slice(2, 12));
  const textSizeJson = JSON.stringify(boot.textSize || {});
  document.documentElement.classList.add('desktop');

  /* Events may arrive before the app has installed its handler. */
  const backlog = [];
  function deliver(name, data) {
    if (typeof window.mobileCodexEvent === 'function') window.mobileCodexEvent(name, data);
    else backlog.push([name, data]);
  }
  const answer = (id, result, error) => deliver('response', {id, result: result === undefined ? null : result, error: error || null});

  /* Requests are sent one at a time so the engine sees them in the order the app made them. */
  let outbox = Promise.resolve();
  function post(message) {
    outbox = outbox.then(() => fetch('/bridge?page=' + pageId, {method: 'POST', headers: {'Content-Type': 'application/json', 'X-Mobile-Codex': '1'}, body: JSON.stringify(message)}))
      .then(response => { if (!response.ok) throw new Error('Lost the connection to the app. Start Ensemble again.'); })
      .catch(error => answer(message.id, null, error.message));
  }
  let ownSeq = 0;
  const waiting = new Map();
  function ask(action, args = {}) {
    return new Promise((resolve, reject) => { const id = 'desktop-' + (++ownSeq); waiting.set(id, {resolve, reject}); post({id, action, args}); });
  }

  function element(tag, text, cls) { const n = document.createElement(tag); if (text != null) n.textContent = text; if (cls) n.className = cls; return n; }
  function sheet(title) {
    const dialog = element('dialog', null, 'desktop-dialog');
    const head = element('div', null, 'dialog-head'); head.append(element('h2', title));
    const body = element('div', null, 'desktop-dialog-body'), actions = element('div', null, 'desktop-dialog-actions');
    dialog.append(head, body, actions); document.body.append(dialog);
    return {dialog, body, actions, head};
  }
  function action(label, cls, fn) { const b = element('button', label, cls); b.type = 'button'; b.addEventListener('click', fn); return b; }

  /* A browser page cannot learn a folder's path from the system picker, so folders are chosen here. */
  function chooseFolder(title) {
    return new Promise(resolve => {
      const ui = sheet(title);
      const path = element('input', null, 'desktop-path'); path.type = 'text'; path.spellcheck = false; path.setAttribute('aria-label', 'Folder path');
      const places = element('div', null, 'desktop-places'), list = element('div', null, 'desktop-folders'), note = element('p', null, 'muted desktop-note');
      list.setAttribute('role', 'listbox');
      ui.body.append(path, places, list, note);
      let current = null, done = false;
      const finish = value => { if (done) return; done = true; ui.dialog.close(); ui.dialog.remove(); resolve(value); };
      async function show(target) {
        try {
          const result = await ask('desktop.browse', {path: target || ''});
          current = result; path.value = result.path; note.textContent = '';
          places.replaceChildren();
          const place = (label, to) => places.append(action(label, 'secondary-button', () => show(to)));
          if (result.parent) place('↑ Up', result.parent);
          place('Home', result.home);
          for (const root of result.roots || []) if (root.path !== result.path) place(root.name, root.path);
          list.replaceChildren();
          if (!result.entries.length) list.append(element('p', 'No folders inside.', 'muted'));
          for (const entry of result.entries) {
            const row = action(entry.name, 'desktop-folder', () => show(entry.path));
            row.setAttribute('role', 'option'); list.append(row);
          }
          list.scrollTop = 0;
        } catch (error) { note.textContent = error.message; }
      }
      path.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); show(path.value.trim()); } });
      ui.actions.append(
        action('New folder', 'secondary-button', async () => {
          const name = prompt('Name of the new folder');
          if (!name || !current) return;
          try { await ask('desktop.mkdir', {path: current.path, name}); await show(current.path + (current.path.endsWith('/') || current.path.endsWith('\\') ? '' : (current.path.includes('\\') ? '\\' : '/')) + name.trim()); }
          catch (error) { note.textContent = error.message; }
        }),
        action('Cancel', 'secondary-button', () => finish('')),
        action('Choose this folder', 'primary-button', () => { if (current) finish(current.path); }));
      ui.dialog.addEventListener('cancel', e => { e.preventDefault(); finish(''); });
      ui.dialog.showModal(); show('');
    });
  }

  /* Files come from the system's own picker; the bytes are handed to the app's attachment store. */
  function chooseFiles(options) {
    return new Promise(resolve => {
      const input = element('input'); input.type = 'file'; input.hidden = true;
      if (options.multiple) input.multiple = true;
      if (options.accept) input.accept = options.accept;
      let settled = false;
      const finish = files => { if (settled) return; settled = true; input.remove(); resolve(files); };
      input.addEventListener('change', () => finish([...input.files]));
      input.addEventListener('cancel', () => finish([]));
      document.body.append(input); input.click();
    });
  }
  async function uploadAll(files) {
    const attachments = [], errors = [];
    for (const file of files) {
      try {
        const response = await fetch('/upload?page=' + pageId + '&name=' + encodeURIComponent(file.name), {method: 'POST', headers: {'Content-Type': file.type || 'application/octet-stream', 'X-Mobile-Codex': '1'}, body: file});
        const result = await response.json();
        if (!response.ok) throw new Error(result.error || 'Could not read the file.');
        attachments.push(result);
      } catch (error) { errors.push(file.name + ': ' + error.message); }
    }
    return {attachments, errors};
  }
  async function pickAttachments(id, args) {
    const files = await chooseFiles({multiple: true}), {attachments, errors} = await uploadAll(files);
    answer(id, {receiptId: pageId + '-' + Date.now(), draftKey: args.draftKey, attachments, errors, cancelled: !files.length});
  }
  async function importProjectFile(id) {
    const [file] = await chooseFiles({accept: '.json,application/json'});
    if (!file) return answer(id, {cancelled: true});
    if (file.size > 1048576) return answer(id, null, 'The project file is too large.');
    try { answer(id, {content: await file.text()}); } catch (error) { answer(id, null, error.message); }
  }

  let approvalOpen = null;
  function showApproval(data) {
    if (approvalOpen && approvalOpen.id === data.id) return;
    closeApproval(approvalOpen && approvalOpen.id);
    const ui = sheet(data.title || 'Approval needed');
    ui.body.append(element('pre', data.message || '', 'desktop-approval'));
    const decide = approved => { ask('desktop.approval', {id: data.id, approved}).catch(() => {}); closeApproval(data.id); };
    ui.actions.append(action('Cancel', 'secondary-button', () => decide(false)), action('Apply', 'primary-button', () => decide(true)));
    ui.dialog.addEventListener('cancel', e => { e.preventDefault(); decide(false); });
    approvalOpen = {id: data.id, dialog: ui.dialog};
    ui.dialog.showModal();
  }
  function closeApproval(id) {
    if (!approvalOpen || approvalOpen.id !== id) return;
    approvalOpen.dialog.close(); approvalOpen.dialog.remove(); approvalOpen = null;
  }
  function save(data) {
    const link = element('a'); link.href = data.url; link.download = data.name || ''; link.hidden = true;
    document.body.append(link); link.click(); link.remove();
  }
  function notify(data) {
    if (!document.hidden || !('Notification' in window) || Notification.permission !== 'granted') return;
    const shown = new Notification(data.title || 'Ensemble', {body: data.message || '', tag: data.threadId || 'ensemble'});
    shown.onclick = () => { window.focus(); shown.close(); deliver('notification.open', {threadId: data.threadId || '', approvalId: data.approvalId || ''}); };
  }

  window.Native = {
    textSize: () => textSizeJson,
    postMessage(raw) {
      let message;
      try { message = JSON.parse(raw); } catch { return; }
      const {id, action: name, args = {}} = message;
      if (name === 'attachments.pick') return void pickAttachments(id, args);
      if (name === 'ui.projects.importFile') return void importProjectFile(id);
      if ((name === 'files.pick' || name === 'skills.import') && !args.path) {
        const title = name === 'files.pick' ? 'Choose a project folder' : 'Choose a skill folder';
        return void chooseFolder(title).then(path => path ? post({id, action: name, args: {...args, path}}) : answer(id, {cancelled: true}));
      }
      if (name === 'ui.copyCode') return void navigator.clipboard.writeText(String(args.code || '')).then(() => answer(id, {ok: true}), error => answer(id, null, error.message));
      // Ask once, on the user's own action, so finished tasks can notify while the window is in the background.
      if (name === 'chat.send' && 'Notification' in window && Notification.permission === 'default') Notification.requestPermission().catch(() => {});
      post(message);
    }
  };

  /* A few packaged texts describe the phone. Each is kept on its PC wording when the app rewrites it. */
  function retitle(target, text) {
    if (!target) return;
    const apply = () => { if (target.textContent !== text) target.textContent = text; };
    new MutationObserver(apply).observe(target, {childList: true, characterData: true, subtree: true});
    apply();
  }
  function describe() {
    const id = name => document.getElementById(name);
    retitle(id('devtools-title'), 'Developer tools on this computer');
    retitle(id('devtools-status'), 'Uses the Codex, Git, Node.js and Python installed on this computer.');
    retitle(id('terminal-tools-note'), "Runs commands with this computer's shell in the current project folder.");
    retitle(id('notifications-toggle')?.closest('.settings-row')?.querySelector('small'), 'Show a notification when a reply finishes or approval is needed.');
    // The footer credits the Android port of Codex; this build runs the CLI installed here.
    const walker = document.createTreeWalker(document.getElementById('settings-dialog') || document.body, NodeFilter.SHOW_TEXT);
    for (let node; (node = walker.nextNode());) if (/termux/i.test(node.nodeValue)) node.nodeValue = 'Runs the Codex CLI installed on this computer';
  }

  let connectedBefore = false;
  function ready() { ask('desktop.ready').then(info => { window.__mobileCodexDesktop.info = info; }).catch(() => {}); }
  function connect() {
    const stream = new EventSource('/events?page=' + pageId);
    stream.onopen = () => { if (connectedBefore) ready(); connectedBefore = true; document.documentElement.classList.remove('desktop-offline'); };
    stream.onerror = () => document.documentElement.classList.add('desktop-offline');
    stream.onmessage = event => {
      let payload; try { payload = JSON.parse(event.data); } catch { return; }
      const {name, data} = payload;
      if (name === 'response' && waiting.has(data.id)) {
        const request = waiting.get(data.id); waiting.delete(data.id);
        return data.error ? request.reject(new Error(data.error)) : request.resolve(data.result);
      }
      if (name === 'desktop.approval') return showApproval(data);
      if (name === 'desktop.approval.closed') return closeApproval(data.id);
      if (name === 'desktop.download') return save(data);
      if (name === 'desktop.notification') return notify(data);
      deliver(name, data);
    };
  }
  /* Files dropped on the window are attached to the open chat, as on Android. */
  const carriesFiles = event => [...(event.dataTransfer?.types || [])].includes('Files');
  addEventListener('dragover', event => { if (carriesFiles(event)) event.preventDefault(); });
  addEventListener('drop', async event => {
    if (!carriesFiles(event)) return;
    event.preventDefault();
    const files = [...event.dataTransfer.files].slice(0, 12);
    if (!files.length) return;
    try {
      const {draftKey} = await ask('desktop.draft');
      deliver('attachments.picked', {draftKey, ...(await uploadAll(files))});
    } catch (error) { console.error(error); }
  });
  connect();
  document.addEventListener('DOMContentLoaded', () => {
    // Deferred scripts have run: hand over anything that arrived early, then announce the page.
    for (const [name, data] of backlog.splice(0)) window.mobileCodexEvent?.(name, data);
    const banner = element('div', 'Disconnected from the app. Start Ensemble again.', 'desktop-offline-banner');
    banner.setAttribute('role', 'status'); document.body.append(banner);
    describe();
    ready();
  });
})();
