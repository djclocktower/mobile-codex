/* PC bridge. The packaged UI talks to `window.Native`; here that is a local server
   instead of an Android WebView. Loaded before every other script. */
(() => {
  'use strict';
  const boot = window.__mobileCodexDesktop || {};
  const pageId = (crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + '-' + Math.random().toString(36).slice(2, 12));
  let localeJson = JSON.stringify(boot.locale || {}), textSizeJson = JSON.stringify(boot.textSize || {});
  const korean = () => { try { const l = JSON.parse(localeJson); return String(l.choice === 'system' || !l.choice ? l.systemLanguage : l.choice).toLowerCase().startsWith('ko'); } catch { return false; } };
  const say = (ko, en) => korean() ? ko : en;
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
      .then(response => { if (!response.ok) throw new Error(say('앱과의 연결이 끊어졌습니다. 앱을 다시 실행해 주세요.', 'Lost the connection to the app. Start Mobile Codex again.')); })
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
      const path = element('input', null, 'desktop-path'); path.type = 'text'; path.spellcheck = false; path.setAttribute('aria-label', say('폴더 경로', 'Folder path'));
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
          if (result.parent) place('↑ ' + say('상위 폴더', 'Up'), result.parent);
          place(say('홈', 'Home'), result.home);
          for (const root of result.roots || []) if (root.path !== result.path) place(root.name, root.path);
          list.replaceChildren();
          if (!result.entries.length) list.append(element('p', say('하위 폴더가 없습니다.', 'No folders inside.'), 'muted'));
          for (const entry of result.entries) {
            const row = action(entry.name, 'desktop-folder', () => show(entry.path));
            row.setAttribute('role', 'option'); list.append(row);
          }
          list.scrollTop = 0;
        } catch (error) { note.textContent = error.message; }
      }
      path.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); show(path.value.trim()); } });
      ui.actions.append(
        action(say('새 폴더', 'New folder'), 'secondary-button', async () => {
          const name = prompt(say('새 폴더 이름', 'Name of the new folder'));
          if (!name || !current) return;
          try { await ask('desktop.mkdir', {path: current.path, name}); await show(current.path + (current.path.endsWith('/') || current.path.endsWith('\\') ? '' : (current.path.includes('\\') ? '\\' : '/')) + name.trim()); }
          catch (error) { note.textContent = error.message; }
        }),
        action(say('취소', 'Cancel'), 'secondary-button', () => finish('')),
        action(say('이 폴더 선택', 'Choose this folder'), 'primary-button', () => { if (current) finish(current.path); }));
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
  async function pickAttachments(id, args) {
    const files = await chooseFiles({multiple: true}), attachments = [], errors = [];
    for (const file of files) {
      try {
        const response = await fetch('/upload?page=' + pageId + '&name=' + encodeURIComponent(file.name), {method: 'POST', headers: {'Content-Type': file.type || 'application/octet-stream', 'X-Mobile-Codex': '1'}, body: file});
        const result = await response.json();
        if (!response.ok) throw new Error(result.error || say('파일을 읽지 못했습니다.', 'Could not read the file.'));
        attachments.push(result);
      } catch (error) { errors.push(file.name + ': ' + error.message); }
    }
    answer(id, {receiptId: pageId + '-' + Date.now(), draftKey: args.draftKey, attachments, errors, cancelled: !files.length});
  }
  async function importProjectFile(id) {
    const [file] = await chooseFiles({accept: '.json,application/json'});
    if (!file) return answer(id, {cancelled: true});
    if (file.size > 1048576) return answer(id, null, say('프로젝트 파일이 너무 큽니다.', 'The project file is too large.'));
    try { answer(id, {content: await file.text()}); } catch (error) { answer(id, null, error.message); }
  }

  let approvalOpen = null;
  function showApproval(data) {
    if (approvalOpen && approvalOpen.id === data.id) return;
    closeApproval(approvalOpen && approvalOpen.id);
    const ui = sheet(data.title || say('승인 필요', 'Approval needed'));
    ui.body.append(element('pre', data.message || '', 'desktop-approval'));
    const decide = approved => { ask('desktop.approval', {id: data.id, approved}).catch(() => {}); closeApproval(data.id); };
    ui.actions.append(action(say('취소', 'Cancel'), 'secondary-button', () => decide(false)), action(say('적용', 'Apply'), 'primary-button', () => decide(true)));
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
    const shown = new Notification(data.title || 'Mobile Codex', {body: data.message || '', tag: data.threadId || 'mobile-codex'});
    shown.onclick = () => { window.focus(); shown.close(); deliver('notification.open', {threadId: data.threadId || '', approvalId: data.approvalId || ''}); };
  }

  window.Native = {
    locale: () => localeJson,
    textSize: () => textSizeJson,
    postMessage(raw) {
      let message;
      try { message = JSON.parse(raw); } catch { return; }
      const {id, action: name, args = {}} = message;
      if (name === 'attachments.pick') return void pickAttachments(id, args);
      if (name === 'ui.projects.importFile') return void importProjectFile(id);
      if ((name === 'files.pick' || name === 'skills.import') && !args.path) {
        const title = name === 'files.pick' ? say('프로젝트 폴더 선택', 'Choose a project folder') : say('스킬 폴더 선택', 'Choose a skill folder');
        return void chooseFolder(title).then(path => path ? post({id, action: name, args: {...args, path}}) : answer(id, {cancelled: true}));
      }
      if (name === 'ui.copyCode') return void navigator.clipboard.writeText(String(args.code || '')).then(() => answer(id, {ok: true}), error => answer(id, null, error.message));
      // Ask once, on the user's own action, so finished tasks can notify while the window is in the background.
      if (name === 'chat.send' && 'Notification' in window && Notification.permission === 'default') Notification.requestPermission().catch(() => {});
      post(message);
    }
  };

  /* A few packaged texts describe the phone. Each is kept on its PC wording, including after a language change. */
  const retitled = [];
  function retitle(target, ko, en) {
    if (!target) return;
    const apply = () => { const text = say(ko, en); if (target.textContent !== text) target.textContent = text; };
    new MutationObserver(apply).observe(target, {childList: true, characterData: true, subtree: true});
    retitled.push(apply); apply();
  }
  function describe() {
    const id = name => document.getElementById(name);
    retitle(id('devtools-title'), '이 컴퓨터의 개발 도구', 'Developer tools on this computer');
    retitle(id('devtools-status'), '이 컴퓨터에 설치된 Codex, Git, Node.js, Python을 사용합니다.', 'Uses the Codex, Git, Node.js and Python installed on this computer.');
    retitle(id('terminal-tools-note'), '현재 프로젝트 폴더에서 이 컴퓨터의 셸로 명령을 실행합니다.', "Runs commands with this computer's shell in the current project folder.");
    retitle(id('notifications-toggle')?.closest('.settings-row')?.querySelector('small'), '답변이 끝나거나 승인이 필요할 때 알림을 표시합니다.', 'Show a notification when a reply finishes or approval is needed.');
    // The footer credits the Android port of Codex; this build runs the CLI installed here.
    for (const line of document.querySelectorAll('#settings-dialog p, #settings-dialog small, #settings-dialog span')) if (!line.children.length && /termux/i.test(line.textContent)) line.hidden = true;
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
      const language = name === 'response' && data && data.result && data.result.systemLanguage && data.result.choice;
      if (language) localeJson = JSON.stringify(data.result);
      deliver(name, data);
      // The app relabels itself after this response settles; the PC wording follows it.
      if (language) setTimeout(() => retitled.forEach(apply => apply()), 0);
    };
  }
  connect();
  document.addEventListener('DOMContentLoaded', () => {
    // Deferred scripts have run: hand over anything that arrived early, then announce the page.
    for (const [name, data] of backlog.splice(0)) window.mobileCodexEvent?.(name, data);
    const banner = element('div', say('앱과의 연결이 끊어졌습니다. Mobile Codex를 다시 실행해 주세요.', 'Disconnected from the app. Start Mobile Codex again.'), 'desktop-offline-banner');
    banner.setAttribute('role', 'status'); document.body.append(banner);
    describe();
    ready();
  });
})();
