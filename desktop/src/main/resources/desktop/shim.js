/* PC bridge. The packaged UI talks to `window.Native`; here that is a local server
   instead of an Android WebView. Loaded before every other script. */
(() => {
  'use strict';
  const boot = window.__mobileCodexDesktop || {};
  const pageId = (crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + '-' + Math.random().toString(36).slice(2, 12));
  /* Left here by the page that signed this browser in. Another program's page on this computer gets our cookie, but not this. */
  const token = (() => { try { return localStorage.getItem('ensemble-page') || ''; } catch { return ''; } })();
  const textSizeJson = JSON.stringify(boot.textSize || {});
  /* Everything on the page is sized in rem. */
  const applyTextSize = percent => { document.documentElement.style.fontSize = percent && percent !== 100 ? percent + '%' : ''; };
  document.documentElement.classList.add('desktop');
  applyTextSize(boot.textSize?.percent);

  /* Events may arrive before the app has installed its handler. */
  const backlog = [];
  function deliver(name, data) {
    if (typeof window.mobileCodexEvent === 'function') window.mobileCodexEvent(name, data);
    else backlog.push([name, data]);
  }
  const answer = (id, result, error) => deliver('response', {id, result: result === undefined ? null : result, error: error || null});
  const relay = (id, promise) => void promise.then(result => answer(id, result), error => answer(id, null, error.message));

  /* Requests are sent one at a time so the engine sees them in the order the app made them. */
  let outbox = Promise.resolve();
  function post(message) {
    outbox = outbox.then(() => fetch('/bridge?page=' + pageId, {method: 'POST', headers: {'Content-Type': 'application/json', 'X-Mobile-Codex': token}, body: JSON.stringify(message)}))
      .then(response => { if (!response.ok) throw new Error('Lost the connection to Ensemble. Start it again.'); })
      .catch(error => {
        const own = waiting.get(message.id), failure = error instanceof TypeError ? new Error('Ensemble is not running. Start it again.') : error;
        if (own) { waiting.delete(message.id); own.reject(failure); } else answer(message.id, null, failure.message);
      });
  }
  let ownSeq = 0;
  const waiting = new Map();
  function ask(action, args = {}) {
    return new Promise((resolve, reject) => { const id = 'desktop-' + (++ownSeq); waiting.set(id, {resolve, reject}); post({id, action, args}); });
  }

  function element(tag, text, cls) { const n = document.createElement(tag); if (text != null) n.textContent = text; if (cls) n.className = cls; return n; }
  function button(label, kind, run) { const b = element('button', label, 'btn ' + kind); b.type = 'button'; b.addEventListener('click', run); return b; }
  /** A dialog of the shim's own, above whatever the app shows. `cancel` runs when it is dismissed. */
  function sheet(title, cancel) {
    const dialog = element('dialog', null, 'desktop-dialog'), heading = element('h2', title), body = element('div', null, 'desktop-body'), foot = element('div', null, 'desktop-foot');
    heading.id = 'desktop-title-' + (++ownSeq); dialog.setAttribute('aria-labelledby', heading.id);
    dialog.append(heading, body, foot); document.body.append(dialog);
    dialog.addEventListener('cancel', event => { event.preventDefault(); cancel(); });
    // The app listens for Escape and shortcuts too; while this is open they are not meant for it.
    dialog.addEventListener('keydown', event => event.stopPropagation());
    return {dialog, body, foot, close() { dialog.close(); dialog.remove(); }};
  }

  /* A browser page cannot learn a folder's path from the system picker, so folders are chosen here. */
  function chooseFolder(title) {
    return new Promise(resolve => {
      const finish = path => { ui.close(); resolve(path); };
      const ui = sheet(title, () => finish(''));
      const path = element('input', null, 'input mono'); path.type = 'text'; path.spellcheck = false; path.setAttribute('aria-label', 'Folder path');
      const places = element('div', null, 'desktop-places'), list = element('div', null, 'desktop-folders'), note = element('p', null, 'desktop-note');
      note.setAttribute('role', 'alert'); list.setAttribute('role', 'group'); list.setAttribute('aria-label', 'Folders');
      ui.body.append(path, places, list, note);
      /* `latest` ends with whether the folder asked for last is the one on screen. */
      let current = null, latest = Promise.resolve(false);
      const say = error => { note.textContent = error.message; };
      function draw(result) {
        current = result; path.value = result.path; note.textContent = ''; choose.disabled = false;
        const place = (label, to) => button(label, 'secondary sm', () => show(to));
        places.replaceChildren(...result.parent ? [place('Up', result.parent)] : [], place('Home', result.home), ...(result.roots || []).filter(root => root.path !== result.path).map(root => place(root.name, root.path)));
        list.replaceChildren(...result.entries.map(entry => { const row = element('button', entry.name, 'desktop-folder'); row.type = 'button'; row.addEventListener('click', () => show(entry.path)); return row; }));
        if (!result.entries.length) list.append(element('p', 'No folders in here.', 'desktop-none'));
        list.scrollTop = 0;
      }
      function show(target) {
        const mine = ask('desktop.browse', {path: target || ''}).then(result => { if (mine === latest) draw(result); return true; },
          error => { if (mine === latest) { say(error); latest = Promise.resolve(!!current); } return false; });
        return latest = mine;
      }
      /** What the field says counts, also without Enter and before the list has followed. */
      async function pick() {
        const typed = path.value.trim();
        if (await (typed && typed !== current.path ? show(typed) : latest) && ui.dialog.open) finish(current.path);
      }
      path.addEventListener('keydown', event => { if (event.key === 'Enter') { event.preventDefault(); show(path.value.trim()); } });
      /** The name is typed in the row where the new folder will appear. */
      function nameFolder() {
        if (!current || list.querySelector('input')) return;
        const name = element('input', null, 'input'); name.type = 'text'; name.placeholder = 'Name of the new folder, then Enter'; name.setAttribute('aria-label', name.placeholder);
        name.addEventListener('keydown', event => {
          if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); name.remove(); }
          if (event.key === 'Enter' && name.value.trim()) { event.preventDefault(); ask('desktop.mkdir', {path: current.path, name: name.value.trim()}).then(draw, say); }
        });
        list.prepend(name); list.scrollTop = 0; name.focus();
      }
      const choose = button('Choose this folder', 'primary', pick); choose.disabled = true;
      const create = button('New folder', 'ghost', nameFolder); create.classList.add('desktop-first');
      ui.foot.append(create, button('Cancel', 'ghost', () => finish('')), choose);
      ui.dialog.showModal(); show('');
    });
  }

  /* Files come from the system's own picker; the bytes are handed to the app's attachment store. */
  function chooseFiles() {
    return new Promise(resolve => {
      const input = element('input'); input.type = 'file'; input.hidden = input.multiple = true;
      const finish = files => { input.remove(); resolve(files); };
      input.addEventListener('change', () => finish([...input.files]));
      input.addEventListener('cancel', () => finish([]));
      document.body.append(input); input.click();
    });
  }
  async function uploadAll(files) {
    const attachments = [], errors = [];
    for (const file of files) {
      try {
        const response = await fetch('/upload?page=' + pageId + '&name=' + encodeURIComponent(file.name), {method: 'POST', headers: {'Content-Type': file.type || 'application/octet-stream', 'X-Mobile-Codex': token}, body: file});
        const result = await response.json();
        if (!response.ok) throw new Error(result.error || 'Could not read the file.');
        attachments.push(result);
      } catch (error) { errors.push(file.name + ': ' + error.message); }
    }
    return {attachments, errors};
  }
  async function pickAttachments(args) {
    const files = await chooseFiles();
    return {receiptId: pageId + '-' + Date.now(), draftKey: args.draftKey, ...await uploadAll(files), cancelled: !files.length};
  }

  function save(data) {
    const link = element('a'); link.href = data.url; link.download = data.name || ''; link.hidden = true;
    document.body.append(link); link.click(); link.remove();
  }
  const canNotify = 'Notification' in window;
  function notify(data) {
    if (document.hasFocus() || !canNotify || Notification.permission !== 'granted') return;
    const shown = new Notification(data.title || 'Ensemble', {body: data.message || '', tag: data.threadId || 'ensemble'});
    shown.onclick = () => { window.focus(); shown.close(); deliver('notification.open', {threadId: data.threadId || '', approvalId: data.approvalId || ''}); };
  }
  /** Asked on the user's own action, so finished work can call them back to the window. */
  const allowNotifications = async () => { if (canNotify && Notification.permission === 'default') await Notification.requestPermission().catch(() => {}); };
  const notifications = async (name, args) => {
    if (name === 'notifications.configure' && args.enabled) await allowNotifications();
    return {...await ask(name, args), permission: canNotify && Notification.permission !== 'denied'};
  };

  window.Native = {
    textSize: () => textSizeJson,
    postMessage(raw) {
      let message;
      try { message = JSON.parse(raw); } catch { return; }
      const {id, action: name, args = {}} = message;
      if (name === 'attachments.pick') return relay(id, pickAttachments(args));
      if ((name === 'project.pick' || name === 'skills.import') && !args.path)
        return void chooseFolder(name === 'project.pick' ? 'Open a folder' : 'Choose a skill folder').then(path => path ? post({id, action: name, args: {...args, path}}) : answer(id, {cancelled: true}));
      if (name === 'ui.textSize') return relay(id, ask(name, args).then(result => { applyTextSize(result.percent); return result; }));
      if (name.startsWith('notifications.')) return relay(id, notifications(name, args));
      if (name === 'chat.send') allowNotifications();
      post(message);
    }
  };

  let connectedBefore = false;
  const ready = () => ask('desktop.ready').catch(() => {});
  function connect() {
    const stream = new EventSource('/events?page=' + pageId + '&token=' + token), offline = on => document.documentElement.classList.toggle('desktop-offline', on);
    stream.onopen = () => { if (connectedBefore) ready(); connectedBefore = true; offline(false); };
    stream.onerror = () => offline(true);
    stream.onmessage = event => {
      let payload; try { payload = JSON.parse(event.data); } catch { return; }
      const {name, data} = payload;
      if (name === 'response' && waiting.has(data.id)) {
        const request = waiting.get(data.id); waiting.delete(data.id);
        return data.error ? request.reject(new Error(data.error)) : request.resolve(data.result);
      }
      if (name === 'desktop.download') return save(data);
      if (name === 'desktop.notification') return notify(data);
      deliver(name, data);
    };
  }

  /* Files dropped on the window are attached to the open chat, as on Android. */
  const carriesFiles = event => [...(event.dataTransfer?.types || [])].includes('Files');
  let over = 0;
  const dropping = on => { if (!on) over = 0; document.documentElement.classList.toggle('desktop-drop', on); };
  addEventListener('dragenter', event => { if (carriesFiles(event) && ++over === 1) dropping(true); });
  addEventListener('dragleave', event => { if (carriesFiles(event) && --over <= 0) dropping(false); });
  addEventListener('dragover', event => { if (carriesFiles(event)) event.preventDefault(); });
  addEventListener('drop', async event => {
    if (!carriesFiles(event)) return;
    event.preventDefault(); dropping(false);
    const files = [...event.dataTransfer.files].slice(0, 12);
    if (!files.length) return;
    try {
      const {draftKey} = await ask('desktop.draft');
      deliver('attachments.picked', {draftKey, ...await uploadAll(files)});
    } catch (error) { deliver('error', {operation: 'attachments', message: error.message}); }
  });

  connect();
  document.addEventListener('DOMContentLoaded', () => {
    // Module scripts have run: hand over anything that arrived early, then announce the page.
    for (const [name, data] of backlog.splice(0)) window.mobileCodexEvent?.(name, data);
    const banner = element('div', 'Ensemble has stopped. Start it again to go on; your chats are safe.', 'desktop-banner'), hint = element('div', 'Drop to add to your message', 'desktop-hint');
    banner.setAttribute('role', 'status'); document.body.append(banner, hint);
    ready();
  });
})();
