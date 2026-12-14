/* Packaged UI only. Native.postMessage is the sole transport; no remote scripts. */
(() => {
  'use strict';
  const L = window.MobileCodexLocale, t = L.t;
  const LEGACY_PRO_MODEL = 'chatgpt-web:gpt-6-pro', LEGACY_PRO_LABEL = 'GPT-6-Pro';
  const $ = id => document.getElementById(id), C = window.UiCore;
  const pending = new Map(), requestQueue = new Map();
  let agentUi = null, ensemble = null, sidebarKey = null;
  let queueSignature='', queueSteerNow=false, queueRequest=null, codexClockReceivedAt=0;
  let liveUi = null;
  let reportsUi = null;
  let terminalState = {id:'', revision:-1, running:false, stopping:false}, terminalSending = false;
  const dialogs = [], frame = fn => (window.requestAnimationFrame || (cb => setTimeout(cb, 0)))(fn);
  let following = true, draftScope = '', draftConsultAccount = '', sending = null, configOriginal = '', sidebarFocus = null, openedImage = null;
  let historyView = {threadId:'', hasMore:false, beforeId:'', total:0, loading:false, loaded:false, top:0};
  const imageReads = new Map();
  let viewerImages = [], viewerIndex = 0, viewerGroup = null;
  let seq = 0, state = {messages: [], sessions: [], projects: [], models: [], accounts: [], account: {}, authState:'unknown', rateLimits: {}, workspace: {}}, folder = '', openedFile = null, login = null, inputResolve = null, toastTimer, fileSeq = 0, modelKey = '', modelRefreshGeneration = 0, displayedRequest = null, projectMenuFocus = null, projectMenuActionClosing = false;
  let fileContextGeneration = 0, fileReadSeq = 0, fileInputContext = null, searchTimer;
  const fileDrafts = new Map();
  let draftContext = {attachments: [], mentions: [], skills: [], consultPro:false}, draftOptions = {model:'', effort:''}, autocomplete = {items: [], index: -1, token: '', type: '', version: 0};
  const handledReceipts = new Set(), handledVoiceReceipts = new Set();
  let dictationState = {phase:'idle'}, dictationTimer = null;
  let voiceStarting = false, voiceActive = false, voiceRecoveryGeneration = 0;
  let instructionsOriginal = '', instructionsLoaded = false, instructionsSaving = false, devtoolsCheckResult = null, devtoolsCheckSummary = '', devtoolsChecking = false, usageLoading = false, accountActionStatus = {text:'', error:false};
  let resetCredits = null, resetCreditBusy = false, resetCreditScope = '', resetCreditIdempotencyKey = '', resetCreditSelectedId = '', usageGeneration = 0;
  const toolCache = [null, null, null];
  let updateState = {}, updateSourceDirty = false, updateRequestPending = false;
  let linuxStatusError = '', linuxRequestPending = false;
  let textSizePercent = 100;
  function call(action, args = {}) {
    return new Promise((resolve, reject) => {
      if (!window.Native) return reject(new Error(t('Please run this inside the Android app.')));
      const id = String(++seq);
      const timer = setTimeout(() => { pending.delete(id); reject(new Error(t('The request timed out. Check the status and try again.'))); }, ['files.mutate','recovery.restore','updates.install','agents.providers.check'].includes(action) ? 610000 : 150000);
      pending.set(id, {resolve, reject, timer});
      window.Native.postMessage(JSON.stringify({id, action, args}));
    });
  }
  const rpc = (method, params = {}) => call('rpc', {method, params});
  const on = (id, fn, event = 'click') => $(id).addEventListener(event, e => { if (event === 'submit') e.preventDefault(); Promise.resolve().then(() => fn(e)).catch(error => toast(error.message)); });
  function node(tag, text, cls) { const n = document.createElement(tag); if (text != null) n.textContent = text; if (cls) n.className = cls; return n; }
  function button(text, fn, cls = 'secondary-button') { const b = node('button', text, cls); b.type = 'button'; b.addEventListener('click', () => { b.disabled = true; Promise.resolve().then(fn).catch(e => toast(e.message)).finally(() => { b.disabled = false; if (b.dataset.restoreFocus === 'true') b.focus(); }); }); return b; }
  function icon(name) { const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg'); const use = document.createElementNS(svg.namespaceURI, 'use'); use.setAttribute('href', '#i-' + name); svg.append(use); return svg; }
  // Network failures may contain a full HTML response or a multi-line diagnostic.
  // Keep those payloads out of user-facing status text.
  function errorText(error, fallback = t('Could not complete the request. Please try again shortly.')) {
    const message = String(error?.message ?? error ?? '').trim();
    return message && message.length <= 240 && !/[\r\n<>]/.test(message)
      && !/(?:bearer\s|gh[pousr]_|github_pat_|access_token|refresh_token|client_secret)/i.test(message) ? message : fallback;
  }
  function toast(message) {
    // A body-level toast is behind modal dialogs, regardless of its z-index.
    const dialog = dialogs.map(id => $(id)).filter(item => item?.open).at(-1);
    const target = $('toast');
    if (dialog) dialog.prepend(target); else document.body.append(target);
    target.textContent = errorText(message); target.hidden = false;
    clearTimeout(toastTimer); toastTimer = setTimeout(() => { target.hidden = true; }, 5500);
  }

  function ensureNotificationSettings() {
    const anchor = $('theme')?.closest('.settings-row');
    if (!anchor) return;
    const make = (id, title, description) => { const row = node('div', null, 'settings-row'), copy = node('span'), strong = node('strong', title), small = node('small', description), label = node('label', null, 'toggle-switch'), input = node('input'); input.id = id; input.type = 'checkbox'; input.setAttribute('role', 'switch'); input.checked = localStorage.getItem(id) !== 'off'; input.addEventListener('change', () => { try { localStorage.setItem(id, input.checked ? 'on' : 'off'); } catch {} call('notifications.configure', {enabled: $('notifications-toggle')?.checked !== false, vibration: $('notification-vibration-toggle')?.checked !== false}).catch(error => toast(error.message)); }); label.append(input, node('span', null, 'toggle-track')); copy.append(strong, small); row.append(copy, label); return row; };
    const parent = anchor.parentElement;
    if (!$('notifications-toggle')) {
      const notifications = make('notifications-toggle', t('Task notifications'), t('Show Android notifications when a reply finishes or approval is needed.'));
      const vibration = make('notification-vibration-toggle', t('Notification vibration'), t('Vibrate when a task notification arrives.'));
      const permission = node('div', null, 'settings-row notification-permission-row');
      const copy = node('span'), title = node('strong', t('Android notification permission')), help = node('small', t('System permission is off, so top-bar notifications cannot be delivered.'));
      const open = button(t('Android notification settings'), async () => { await call('notifications.openSettings'); setTimeout(refreshNotificationSettings, 250); }, 'secondary-button');
      open.id = 'notification-settings-button'; copy.append(title, help); permission.append(copy, open);
      parent.append(notifications, vibration, permission);
    }
    function apply(value) {
      if (!value) return;
      $('notifications-toggle').checked = value.enabled !== false;
      $('notification-vibration-toggle').checked = value.vibration !== false;
      const permission = document.querySelector('.notification-permission-row');
      if (permission) permission.hidden = value.permission !== false;
    }
    function refreshNotificationSettings() { return call('notifications.state').then(apply).catch(() => {}); }
    window.refreshNotificationSettings = refreshNotificationSettings;
    refreshNotificationSettings();
  }
  function show(id) {
    sidebar(false);
    if (!$(id).open) { dialogs.push(id); $(id).showModal(); }
  }
  function close(id) { $(id).close(); }
  function dismiss(id) {
    if (id === 'report-dialog' && reportsUi) { reportsUi.cancel(); return; }
    const dirty = (id === 'editor-dialog' && openedFile && $('editor').value !== openedFile.content)
      || (id === 'config-dialog' && $('config-editor').value !== configOriginal)
      || (id === 'settings-dialog' && instructionsLoaded && $('instructions-editor').value !== instructionsOriginal);
    if (dirty && !confirm(t('Close without saving your changes?'))) return;
    if (id === 'editor-dialog' && openedFile) {
      fileDrafts.delete(fileDraftKey(openedFile.context, openedFile.path));
      $('editor').value = openedFile.content;
    }
    // Keep the request in the queue; selecting its conversation can show it again.
    if (id === 'request-dialog') displayedRequest = null;
    close(id);
  }
  function wireSheetGestures() {
    const mobile = matchMedia('(max-width:760px)');
    document.querySelectorAll('dialog .sheet-grip').forEach(grip => {
      const sheet = grip.closest('dialog');
      let drag = null, suppressClickUntil = 0;
      function reset() {
        const previous = drag; drag = null;
        sheet.classList.remove('sheet-dragging'); sheet.style.removeProperty('--sheet-offset');
        if (previous && grip.hasPointerCapture?.(previous.id)) grip.releasePointerCapture(previous.id);
      }
      grip.addEventListener('pointerdown', e => {
        if (!mobile.matches || !sheet.open || e.isPrimary === false || e.button !== 0) return;
        suppressClickUntil = 0;
        sheet.getAnimations?.().forEach(animation => animation.finish());
        drag = {id:e.pointerId, x:e.clientX, y:e.clientY, dx:0, dy:0};
        grip.setPointerCapture?.(e.pointerId); sheet.classList.add('sheet-dragging');
      });
      grip.addEventListener('pointermove', e => {
        if (!drag || drag.id !== e.pointerId) return;
        drag.dx = e.clientX - drag.x; drag.dy = Math.max(0, e.clientY - drag.y);
        const offset = Math.abs(drag.dx) > drag.dy ? 0 : drag.dy;
        sheet.style.setProperty('--sheet-offset', Math.min(offset, sheet.clientHeight * .85 || offset) + 'px');
      });
      grip.addEventListener('pointerup', e => {
        if (!drag || drag.id !== e.pointerId) return;
        const dx = e.clientX - drag.x, dy = e.clientY - drag.y;
        const threshold = Math.min(112, Math.max(72, sheet.clientHeight * .22));
        const moved = Math.hypot(dx, dy) > 8;
        if (moved) suppressClickUntil = performance.now() + 500;
        reset();
        // Reuse the close path so unsaved instructions still require confirmation.
        if (mobile.matches && sheet.open && dy >= threshold && dy > Math.abs(dx) * 1.25) dismiss(sheet.id);
      });
      grip.addEventListener('pointercancel', () => { suppressClickUntil = performance.now() + 500; reset(); });
      grip.addEventListener('lostpointercapture', reset);
      grip.addEventListener('click', e => {
        // A drag is followed by a synthetic click on some WebViews; keep a short drag open.
        if (e.detail > 0 && performance.now() < suppressClickUntil) { e.preventDefault(); e.stopImmediatePropagation(); }
      }, true);
      sheet.addEventListener('close', reset);
      window.addEventListener('resize', reset);
      window.addEventListener('blur', reset);
    });
  }
  function sidebar(open) {
    const wasOpen = document.body.classList.contains('sidebar-open');
    document.body.classList.toggle('sidebar-open', open); $('scrim').hidden = !open;
    if (matchMedia('(max-width:760px)').matches) {
      $('sidebar').inert = !open; document.querySelector('main').inert = open;
      if (open && !wasOpen) { sidebarFocus = document.activeElement; $('new-chat').focus(); }
      else if (!open && wasOpen) sidebarFocus?.focus({preventScroll:true});
    }
    document.querySelectorAll('.sidebar-toggle').forEach(b => b.setAttribute('aria-expanded', String(open)));
  }
  function setTheme() {
    const choice = $('theme').value;
    try { localStorage.setItem('theme', choice); } catch {}
    document.documentElement.dataset.theme = choice === 'system' ? (matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light') : choice;
    call('ui.theme', {theme:choice}).catch(() => {});
  }
  function applyTextSize(value) {
    const percent = Number(value);
    if (![75,85,100,115,130,150].includes(percent)) return false;
    textSizePercent = percent;
    document.documentElement.dataset.textSize = String(percent);
    // Native text zoom scales glyphs. This factor only reserves layout space;
    // applying it to font-size as well would enlarge every glyph twice.
    document.documentElement.style.setProperty('--text-size-factor', String(percent / 100));
    if ($('text-size')) $('text-size').value = String(percent);
    return true;
  }
  function ensureTextSizeSettings() {
    const themeRow = $('theme').closest('.settings-row');
    const row = node('div', null, 'settings-row text-size-row'), label = node('label');
    label.htmlFor = 'text-size'; label.append(node('strong', t('Text size')), node('small', t('Applies to app screens on phones and tablets.')));
    const select = node('select'); select.id = 'text-size'; select.setAttribute('aria-label', t('Text size'));
    for (const value of [75,85,100,115,130,150]) select.append(new Option(value === 100 ? t('Default · 100%') : value + '%', String(value)));
    row.append(label, select); themeRow.after(row);
    try { applyTextSize(JSON.parse(window.Native?.textSize?.() || '{}').percent); } catch {}
    applyTextSize(textSizePercent);
    select.addEventListener('change', async () => {
      const requested = Number(select.value), previous = textSizePercent;
      if (![75,85,100,115,130,150].includes(requested)) { select.value = String(previous); return; }
      select.disabled = true;
      try {
        const result = await call('ui.textSize', {percent:requested});
        if (result.percent !== requested) throw new Error(t('Could not save text size.'));
        applyTextSize(result.percent); viewportChanged();
      } catch (error) { applyTextSize(previous); toast(error.message); }
      finally { select.disabled = false; }
    });
  }
  function contextScope(scope = draftScope) { return scope ? scope + ':context' : ''; }
  function optionsScope(scope = draftScope) { return scope ? scope + ':options' : ''; }
  function restoreOptions(scope,next=state) { try { const saved=localStorage.getItem(optionsScope(scope)); if(saved===null){const preferred=next.threadId?{model:next.sessionModel||'',effort:next.sessionEffort||'',fastMode:next.fastMode===true}:next.providerDefaults?.codex||{};return {model:preferred.model||'',effort:preferred.effort||'',fastMode:preferred.fastMode===true};} const value = JSON.parse(saved); if (value.model === LEGACY_PRO_MODEL) { value.model = ''; value.effort = ''; localStorage.setItem(optionsScope(scope), JSON.stringify(value)); } return {model:value.model || '', effort:value.effort || '', fastMode:typeof value.fastMode === 'boolean' ? value.fastMode : undefined}; } catch { return {model:'', effort:''}; } }
  function consultAccountScope(snapshot = state) { return (snapshot.accounts || []).find(account => account.active)?.key || snapshot.account?.id || snapshot.account?.email || accountScope(snapshot.account); }
  function consultScope(scope = draftScope, account = draftConsultAccount) { return contextScope(scope) + ':consult-pro:' + JSON.stringify(account); }
  function saveOptions() { if (!draftScope) return; draftOptions = {model:$('model').value, effort:$('effort').value, fastMode:draftOptions.fastMode === true}; try { localStorage.setItem(optionsScope(), JSON.stringify(draftOptions)); } catch {} }
  function saveDraft() {
    if (!draftScope) return;
    try {
      if ($('prompt').value) localStorage.setItem(draftScope, $('prompt').value); else localStorage.removeItem(draftScope);
      const context = {attachments:draftContext.attachments || [], mentions:draftContext.mentions || [], skills:draftContext.skills || []};
      if (context.attachments.length || context.mentions.length || context.skills.length) localStorage.setItem(contextScope(), JSON.stringify(context)); else localStorage.removeItem(contextScope());
      if (draftContext.consultPro) localStorage.setItem(consultScope(), 'true'); else localStorage.removeItem(consultScope());
    } catch {}
  }
  function restoreContext(scope, account = draftConsultAccount) {
    try { const value = JSON.parse(localStorage.getItem(contextScope(scope)) || '{}'); return {attachments:Array.isArray(value.attachments) ? value.attachments : [], mentions:Array.isArray(value.mentions) ? value.mentions : [], skills:Array.isArray(value.skills) ? value.skills : [], consultPro:false}; }
    catch { return {attachments:[], mentions:[], skills:[], consultPro:false}; }
  }
  function migrateDraftToGeneral(sourceScope, targetScope) {
    try {
      const targetHasContent = localStorage.getItem(targetScope) !== null || localStorage.getItem(contextScope(targetScope)) !== null;
      if (localStorage.getItem(targetScope) === null) {
        const text = localStorage.getItem(sourceScope);
        if (text !== null) localStorage.setItem(targetScope, text);
      }
      if (localStorage.getItem(optionsScope(targetScope)) === null) {
        const options = localStorage.getItem(optionsScope(sourceScope));
        if (options !== null) localStorage.setItem(optionsScope(targetScope), options);
      }
      if (localStorage.getItem(contextScope(targetScope)) === null) {
        const context = restoreContext(sourceScope), safe = {attachments:context.attachments, mentions:[], skills:context.skills};
        if (safe.attachments.length || safe.skills.length) localStorage.setItem(contextScope(targetScope), JSON.stringify(safe));
        if (context.mentions.length) toast(t('Project file mentions remain in the original draft.'));
      }
      if (!targetHasContent && localStorage.getItem(consultScope(targetScope)) === null && localStorage.getItem(consultScope(sourceScope)) === 'true') localStorage.setItem(consultScope(targetScope), 'true');
    } catch {}
  }
  function draftKeyFor(scope = draftScope) { return scope.replace(/^draft:/, ''); }
  function removeContext(type, value) {
    draftContext[type] = (draftContext[type] || []).filter(item => item.id !== value && item.path !== value && item.name !== value); renderDraftContext(); saveDraft(); updateSend();
  }
  function renderDraftContext() {
    const target = $('draft-context'); target.replaceChildren();
    const items = [
      ...(draftContext.attachments || []).map(item => ({type:'attachments', value:item, label:item.name || t('Attachment')})),
      ...(draftContext.mentions || []).map(item => ({type:'mentions', value:item, label:'@' + (item.name || item.path)})),
      ...(draftContext.skills || []).map(item => ({type:'skills', value:item, label:'$' + item.name}))
    ];
    for (const item of items) {
      const chip = node('span', null, 'context-chip'), image = item.value.image || item.value;
      if (item.type === 'attachments' && C.safeImageUrl(image.url)) { const preview = button('', () => previewImage(image), 'context-image'); preview.setAttribute('aria-label', item.label + t(' preview')); const img = node('img'); img.src = image.url; img.alt = item.label; preview.append(img); chip.append(preview); }
      chip.append(node('span', item.label)); const remove = button('×', () => removeContext(item.type, item.value.id || item.value.path || item.value.name), 'chip-remove'); remove.setAttribute('aria-label', item.label + t(' remove')); chip.append(remove); target.append(chip);
    }
    target.hidden = !items.length;
    updateComposerExpansion();
  }
  function setDraftScope(next) {
    const workspaceKey = Object.prototype.hasOwnProperty.call(next.workspace || {}, 'key') ? next.workspace.key : (next.cwd || '');
    const scope = 'draft:' + C.draftKey(workspaceKey || '', next.threadId || 'new');
    const consultAccount = consultAccountScope(next);
    if (scope === draftScope && consultAccount === draftConsultAccount) return;
    const previousScope = draftScope, previousWorkspaceKey = state.workspace?.key || '';
    saveDraft();
    if (consultAccount === draftConsultAccount && !workspaceKey && next.workspace?.selected === false && state.threadId && state.threadId === next.threadId && previousWorkspaceKey && previousScope) migrateDraftToGeneral(previousScope, scope);
    const createdBySend = sending && consultAccount === sending.consultAccount && consultAccount === draftConsultAccount && !state.threadId && next.threadId && state.cwd === next.cwd && state.workspace?.key === next.workspace?.key;
    draftScope = scope; draftConsultAccount = consultAccount; hideAutocomplete(); closeComposerAddMenu(false);
    if (createdBySend) { sending.scopes.add(scope); saveDraft(); saveOptions(); }
    else { try { $('prompt').value = localStorage.getItem(scope) || ''; } catch { $('prompt').value = ''; } draftContext = restoreContext(scope); renderDraftContext(); }
    if (!createdBySend) draftOptions = restoreOptions(scope,next);
    modelKey = '';
    if (draftOptions.fastMode === undefined) draftOptions.fastMode = next.fastMode === true;
    $('model').value = [...$('model').options].some(o => o.value === draftOptions.model) ? draftOptions.model : '';
    efforts(); if ([...$('effort').options].some(o => o.value === draftOptions.effort)) $('effort').value = draftOptions.effort;
    sizeComposer();
  }
  const projectWorkBusy = () => !!state.busy || !!state.proBusy || (state.sessions || []).some(session => !!session.busy);
  const generalFolderAvailable = (workspace = state.workspace) => !workspace?.selected && (workspace?.hasLocalFolder === true || workspace?.available === true);
  const workspaceFilesAvailable = (workspace = state.workspace) => workspace?.selected ? workspace.available !== false : generalFolderAvailable(workspace);
  const workspaceFolderLabel = (workspace = state.workspace) => workspace?.selected ? (workspace.name || t('Choose work folder')) : (workspace.name || 'Codex');
  function fastTier() {
    const selected = $('model').value;
    const model = selected ? state.models.find(m => (m.model || m.id) === selected) : state.models.find(m => m.isDefault);
    const tiers = model?.serviceTiers?.length ? model.serviceTiers : (model?.additionalSpeedTiers || []);
    return tiers.map(tier => typeof tier === 'string' ? tier : tier.id).find(id => id === 'fast' || id === 'priority') || '';
  }
  function updateFastButton() {
    const supported = !!fastTier(), enabled = supported && draftOptions.fastMode === true, control = $('fast-mode');
    control.disabled = !supported || !!state.busy || !!state.proBusy || !!sending;
    control.setAttribute('aria-pressed', String(enabled));
    const title = !supported ? t('The selected model does not support Fast mode.')
      : state.busy || state.proBusy ? t('Fast mode can be changed for the next request.')
      : enabled ? t('Fast mode on · Usage and costs may be higher.') : t('Enable Fast mode · Usage and costs may be higher.');
    control.title = title; control.setAttribute('aria-label', title);
  }
  const queueScope=()=>({expectedThreadId:state.threadId||'',workspaceKey:state.workspace?.key||''});
  const groupBusy=()=>!!state.busy && !!state.agentRun;
  function queueHasContext() {return !!(draftContext.attachments.length||draftContext.skills.length||draftContext.mentions.length||draftContext.consultPro);}
  function renderChatQueue() {
    const rows=Array.isArray(state.queuedMessages)?state.queuedMessages:[];
    const host=$('chat-queue'), list=$('chat-queue-list'), header=$('chat-queue-title'), run=$('chat-queue-run');
    host.hidden=!rows.length;
    header.textContent=t('{count} queued messages',{count:rows.length})+(rows.length&&!state.queueArmed?' · '+t('Automatic sending paused'):'');
    run.hidden=!rows.length||!!state.busy||!!state.proBusy;
    run.disabled=rows[0]?.status!=='queued'||!!sending;
    run.textContent=t('Run queue');
    const key=JSON.stringify([state.threadId,state.workspace?.key,rows,L.language()]);
    if(key===queueSignature)return;
    queueSignature=key;list.replaceChildren();
    for(const row of rows){
      const item=node('div',null,'chat-queue-row');
      const content=node('span',row.text||'','chat-queue-text');content.title=row.text||'';
      const uncertain=row.status!=='queued';
      if(uncertain)content.append(node('small',t('Delivery needs verification'),'chat-queue-uncertain'));
      const copy=button(t('Copy'),()=>copyText(row.text||'',copy),'secondary-button');
      const remove=button(t('Remove'),async()=>{
        if(uncertain&&!confirm(t('This may already have been sent. Remove only the queued record?')))return;
        const scope=queueScope();
        if(key!==queueSignature)return;
        await call('chat.queue.remove',{...scope,id:row.id});
      },'secondary-button');
      item.append(content,copy,remove);list.append(item);
    }
  }
  function formatWorkClock(ms) {
    const sec=Math.max(0,Math.floor((Number(ms)||0)/1000));
    return Math.floor(sec/60)+':'+String(sec%60).padStart(2,'0');
  }
  function updateCodexClock() {
    const host=$('codex-clock'),clock=state.codexClock;
    host.hidden=!clock||!state.busy;
    if(!host.hidden)host.textContent=t('Elapsed {time}',{time:formatWorkClock(Number(clock.ms)+(clock.running?Math.max(0,performance.now()-codexClockReceivedAt):0))});
  }
  function updateSend() {
    $('voice-input').disabled = !draftScope || voiceStarting || voiceActive || !!sending || !!liveUi?.active();
    liveUi?.update();
    $('voice-input').setAttribute('aria-busy', String(voiceStarting || voiceActive));
    $('send').disabled = ((!$('prompt').value.trim() && !(draftContext.attachments || []).length) || !!sending || voiceStarting || voiceActive || (state.workspace?.selected && state.workspace.available === false));
    $('send').hidden = $('send').disabled && !$('stop').hidden;
    const queued=groupBusy(), steering=state.busy && !!state.turnId && !queued;
    const immediate=$('queue-steer-now');
    immediate.hidden=!$('prompt').value.trim()||!queued||!state.turnId||!state.agentRun?.active?.includes('codex');
    immediate.disabled=!!sending||!$('prompt').value.trim()||voiceStarting||voiceActive;
    immediate.textContent=t('Steer Codex now');
    $('send').setAttribute('aria-label',queued?t('Add message to queue'):steering?t('Send instructions to the current task'):t('Send message'));
    $('send').title=queued?t('Add to queue'):steering?t('Add instructions'):t('Send'); $('composer-attach').disabled=!!sending; updateFastButton();
    renderChatQueue(); syncComposerExpansion();
  }
  function closeComposerAddMenu(restoreFocus = true) {
    if ($('composer-add-menu').hidden) return false;
    $('composer-add-menu').hidden = true; $('add-attachment').setAttribute('aria-expanded', 'false');
    if (restoreFocus) $('add-attachment').focus();
    return true;
  }
  function openComposerAddMenu(last = false) {
    hideAutocomplete(); updateSend(); $('composer-add-menu').hidden = false; $('add-attachment').setAttribute('aria-expanded', 'true');
    const choices = [...$('composer-add-menu').querySelectorAll('button:not(:disabled)')];
    (last ? choices.at(-1) : choices[0])?.focus();
  }
  function scrollLatest() { following = true; $('chat-scroll').scrollTop = $('chat-scroll').scrollHeight; historyView.top = $('chat-scroll').scrollTop; $('jump-latest').hidden = true; }
  function updateComposerExpansion() { syncComposerExpansion(); sizeComposer(); }
  function syncComposerExpansion() {
    const composer = $('composer');
    // Keep task controls reachable while reading messages outside the input.
    composer.classList.toggle('composer-expanded', !!ensemble || !!state.busy || !!state.proBusy || !$('dictation').hidden || !$('draft-context').hidden || !$('chat-queue').hidden || $('model-picker').open || composer.contains(document.activeElement));
  }
  function sizeComposer() {
    const field = $('prompt'), cap = Math.max(60, Math.min(160, window.innerHeight * .24));
    field.style.height = '0px';
    field.style.height = Math.max(36, Math.min(field.scrollHeight, cap)) + 'px';
    field.style.overflowY = field.scrollHeight > cap ? 'auto' : 'hidden';
    updateSend();
    if (following) scrollLatest();
  }
  function viewportChanged() {
    // Native already excludes the IME. min() also handles older visual-viewport-only resizing.
    const visual = window.visualViewport, height = visual && visual.scale === 1 ? Math.min(window.innerHeight, visual.height) : window.innerHeight;
    document.documentElement.style.setProperty('--app-height', height + 'px');
    sizeComposer();
    positionModelPicker();
    if (following) frame(() => { if (following) scrollLatest(); });
    if (!matchMedia('(max-width:760px)').matches) {
      document.body.classList.remove('sidebar-open'); $('scrim').hidden = true;
      $('sidebar').inert = false; document.querySelector('main').inert = false;
    } else $('sidebar').inert = !document.body.classList.contains('sidebar-open');
  }
  function optionsSummary() {
    updateFastButton();
    const model = $('model').selectedOptions[0]?.textContent || t('Load model list');
    const effort = $('effort').selectedOptions[0]?.textContent || t('Reasoning settings unavailable');
    const approval = $('approval-mode').selectedOptions[0]?.textContent || t('Auto review');
    $('model-summary').textContent = model;
    $('effort-summary').textContent = $('effort').value ? effort : '';
    $('composer-options').setAttribute('aria-label', t('Task settings: ') + model + t(', reasoning ') + effort + t(', approvals ') + approval);
    $('composer-options').title = model + ' · ' + effort;
    $('approval-mode').title = t('Codex approval mode') + ': ' + approval;
    $('approval-mode').setAttribute('aria-label', t('Codex approval mode'));
    $('permission-help').textContent = state.fullTeamAccess ? t('Turn off Full tool access in the chat menu to adjust individual settings.') : state.busy ? t('You can change permissions when the task finishes.') : ({'read-only':t('Read and review files.'), 'workspace-write':t('Allow changes to files in the selected project.'), 'danger-full-access':t('Access device files and commands allowed by Android app permissions.')}[$('permissions').value] || '');
    const current = state.models.find(m => (m.model || m.id) === $('model').value) || state.models.find(m => m.isDefault);
    $('model-help').textContent = current?.description || (current ? t('A model available to the connected account.') : t('Refresh the model list.'));
    syncReasoningPicker();
  }
  function positionModelPicker() {
    const picker = $('model-picker'); if (!picker.open) return;
    const anchor = $('agents-toggle').getBoundingClientRect(), viewport = window.visualViewport;
    const left = viewport?.offsetLeft || 0, top = viewport?.offsetTop || 0;
    const width = viewport?.width || innerWidth, height = viewport?.height || innerHeight;
    const availableAbove = anchor.top - top - 20, availableBelow = top + height - anchor.bottom - 20;
    const below = availableAbove < 220 && availableBelow > availableAbove;
    picker.style.left = Math.max(left + 12, Math.min(anchor.left, left + width - picker.offsetWidth - 12)) + 'px';
    picker.style.top = below ? anchor.bottom + 8 + 'px' : 'auto';
    picker.style.bottom = below ? 'auto' : innerHeight - anchor.top + 8 + 'px';
    picker.style.maxHeight = Math.max(100, below ? availableBelow : availableAbove) + 'px';
  }
  function sizeModelPicker() {
    if (!$('model-picker').open) return;
    const panel = $('model-picker').classList.contains('show-models') ? $('model-panel') : $('reasoning-panel');
    $('model-picker-panels').style.height = panel.scrollHeight + 'px';
    positionModelPicker();
  }
  function showModelPanel(models, focus = true) {
    $('model-picker').classList.toggle('show-models', models);
    $('reasoning-panel').inert = models; $('model-panel').inert = !models;
    $('reasoning-panel').setAttribute('aria-hidden', String(models)); $('model-panel').setAttribute('aria-hidden', String(!models));
    $('model-picker-model').setAttribute('aria-expanded', String(models));
    $('model-picker-title').textContent = t(models ? 'Model' : 'Reasoning effort');
    sizeModelPicker();
    if (focus) (models ? $('model-list').querySelector('input:checked, input') || $('model-picker-back') : $('model-picker-model')).focus({preventScroll:true});
  }
  function previewReasoning() {
    const options = [...$('effort').options].filter(option => option.value), slider = $('effort-slider');
    const option = options[Number(slider.value)];
    if (option) $('effort-heading').textContent = option.textContent;
    slider.setAttribute('aria-valuetext', option?.textContent || t('Reasoning level not adjustable'));
    slider.style.setProperty('--effort-fill', (options.length > 1 ? Number(slider.value) / (options.length - 1) * 100 : 0) + '%');
  }
  function syncReasoningPicker() {
    const options = [...$('effort').options].filter(option => option.value), slider = $('effort-slider');
    $('model-heading').textContent = $('model').selectedOptions[0]?.textContent || t('Load model list');
    $('effort-heading').textContent = $('effort').value ? $('effort').selectedOptions[0].textContent : t('Model');
    slider.max = String(Math.max(0, options.length - 1));
    slider.value = String(Math.max(0, options.findIndex(option => option.value === $('effort').value)));
    slider.disabled = options.length < 2;
    $('reasoning-control').hidden = !options.length; $('effort-unavailable').hidden = !!options.length;
    previewReasoning(); sizeModelPicker();
  }
  function refreshPickerModels() {
    const generation = ++modelRefreshGeneration, status = $('model-refresh-status');
    status.textContent = t('Checking available models…'); status.hidden = false;
    call('models.refresh').then(() => {
      if (generation === modelRefreshGeneration) status.hidden = true;
    }).catch(() => {
      if (generation !== modelRefreshGeneration) return;
      status.textContent = t('Could not refresh models. Showing the previous list.');
    });
  }
  function syncPermissionControls(mode, disabled = !!state.busy) {
    const value = ['read-only','workspace-write','danger-full-access'].includes(mode) ? mode : 'workspace-write';
    disabled ||= !!state.fullTeamAccess;
    $('permissions').value = value; $('permissions').disabled = disabled;
    document.querySelectorAll('input[name="permission"]').forEach(r => { r.checked = r.value === value; r.disabled = disabled; });
  }
  function syncApprovalControl(disabled = !!state.busy) {
    disabled ||= !!state.fullTeamAccess;
    const select = $('approval-mode'); select.value = state.approvalMode || 'auto-review'; select.disabled = disabled;
  }
  async function setApprovalMode(mode) {
    const previous = state.approvalMode || 'auto-review';
    $('approval-mode').disabled = true;
    try { await call('approvals.set', {mode}); state.approvalMode = mode; }
    catch (error) { $('approval-mode').value = previous; throw error; }
    finally { $('approval-mode').value = state.approvalMode || previous; $('approval-mode').disabled = !!state.busy; optionsSummary(); }
  }
  async function setPermissionMode(mode) {
    const previous = state.permissions || 'workspace-write';
    syncPermissionControls(mode, true); optionsSummary();
    try { await call('permissions.set', {mode}); state.permissions = mode; }
    catch (error) { syncPermissionControls(previous, !!state.busy); throw error; }
    finally { syncPermissionControls(state.permissions, !!state.busy); optionsSummary(); }
  }
  async function insertToken(token, item) {
    const scope = draftScope, field = $('prompt'), start = field.selectionStart, end = field.selectionEnd, original = field.value, selectedToken = (item.kind === 'skill' ? '$' : '@') + item.name, before = original.slice(0, start).replace(/(?:^|\s)[@$][^\s@#$]*$/, m => m.slice(0, m.lastIndexOf(token)) + selectedToken);
    let mention = null;
    if (item.kind === 'mention' && !draftContext.mentions.some(x => x.path === item.path)) {
      mention = item.path.startsWith('app://') ? {name:item.name, path:item.path} : await call('files.mention', {path:item.path});
    }
    if (scope !== draftScope || field.value !== original) return;
    field.value = before + ' ' + original.slice(end); field.selectionStart = field.selectionEnd = before.length + 1;
    if (item.kind === 'skill' && !draftContext.skills.some(x => x.path === item.path || x.name === item.name)) draftContext.skills.push({name:item.name, path:item.path});
    if (mention) draftContext.mentions.push({name:mention.name || item.name, path:mention.path || item.path});
    hideAutocomplete(); renderDraftContext(); saveDraft(); sizeComposer(); field.focus();
  }
  function insertParticipant(id) {
    const field = $('prompt'), start = field.selectionStart, original = field.value;
    const before = original.slice(0, start).replace(/@[^\s@#$]*$/, '@' + id);
    field.value = before + ' ' + original.slice(field.selectionEnd).replace(/^ /, ''); field.selectionStart = field.selectionEnd = before.length + 1;
    hideAutocomplete(); saveDraft(); sizeComposer(); updateSend(); field.focus();
  }
  function hideAutocomplete() {
    autocomplete = {...autocomplete, version:autocomplete.version + 1, items:[], index:-1};
    $('autocomplete').hidden = true; $('autocomplete').replaceChildren(); $('prompt').setAttribute('aria-expanded', 'false');
  }
  function chooseAutocomplete(item) {
    if (item.run) return item.run();
    return insertToken(autocomplete.token, item);
  }
  function drawAutocomplete(items, messages = []) {
    const target = $('autocomplete'); target.replaceChildren(); autocomplete.items = items; autocomplete.index = items.length ? 0 : -1;
    target.append(node('div', autocomplete.type === '$' ? t('Skills') : t('Files and apps'), 'autocomplete-heading'));
    for (const [index, item] of items.entries()) {
      const row = button('', () => chooseAutocomplete(item), 'autocomplete-item'); row.setAttribute('role', 'option');
      row.id = 'context-option-' + index; row.dataset.index = String(index);
      row.append(node('strong', item.label || item.name), node('small', item.detail || item.path || ''));
      target.append(row);
    }
    for (const message of messages) { const status = node('p', message, 'autocomplete-status'); status.setAttribute('role', 'status'); target.append(status); }
    target.hidden = false; $('prompt').setAttribute('aria-expanded', 'true'); updateAutocompleteActive();
  }
  function updateAutocompleteActive() {
    $('autocomplete').querySelectorAll('.autocomplete-item').forEach((el, i) => el.setAttribute('aria-selected', String(i === autocomplete.index)));
    if (autocomplete.index >= 0) $('prompt').setAttribute('aria-activedescendant', 'context-option-' + autocomplete.index);
    else $('prompt').removeAttribute('aria-activedescendant');
  }
  async function queryAutocomplete(directory = '') {
    const field = $('prompt'), before = field.value.slice(0, field.selectionStart), match = before.match(/(?:^|\s)([@$])([^\s@#$]*)$/);
    if (!match) return hideAutocomplete();
    const type = match[1], query = directory ? '' : match[2], version = ++autocomplete.version, scope = draftScope;
    autocomplete.type = type; autocomplete.token = type + query;
    const current = () => version === autocomplete.version && scope === draftScope;
    const retry = {label:t('Reload'), detail:t('Check the available list again.'), run:() => queryAutocomplete(directory)};
    drawAutocomplete([], [t('Loading available ') + (type === '$' ? t('Skills') : t('Files and apps')) + t('…')]);
    if (type === '$') {
      try {
        const result = await rpc('skills/list', {cwds:state.cwd ? [state.cwd] : [], forceReload:true});
        if (!current()) return;
        const items = [], seen = new Set(), messages = [];
        for (const group of result.data || []) {
          for (const error of group.errors || []) messages.push(error.message || t('Some skills could not be read.'));
          for (const skill of group.skills || []) {
            if (skill.enabled === false || !skill.name || !skill.path || seen.has(skill.path)) continue;
            if (query && !(skill.name + ' ' + (skill.description || '')).toLowerCase().includes(query.toLowerCase())) continue;
            seen.add(skill.path); items.push({kind:'skill', name:skill.name, path:skill.path, label:'$' + skill.name, detail:skill.description || skill.path});
          }
        }
        if (!items.length) messages.push(query ? t('No matching skills.') : t('No skills available. Import a skill folder to add one.'));
        drawAutocomplete([...items, {label:t('Import skill'), detail:t('Choose a folder containing SKILL.md'), run:() => { hideAutocomplete(); $('skill-import').click(); }}], messages);
      } catch (error) {
        if (current()) drawAutocomplete([retry], [t('Could not load skills. ') + error.message]);
      }
      return;
    }
    const sections = {files:[], apps:[]}, messages = {files:t('Loading files…'), apps:t('Loading apps…')};
    // Calling a participant is plain text in the message; Engine reads it to pick who answers.
    const people = directory ? [] : (agentUi?.mentionChoices(query) || []).map(p => ({label:'@' + p.id, detail:p.id === 'all' ? t('Call every participant') : t('Call {name}', {name:p.name}), run:() => insertParticipant(p.id)}));
    const render = () => { if (current()) drawAutocomplete([...people, ...sections.files, ...sections.apps], Object.values(messages).filter(Boolean)); };
    // Render each source when ready: a slow app connection must not hide local files.
    const filesRequest = state.workspace?.selected
      ? call(query ? 'files.search' : 'files.list', query ? {query} : {path:directory})
      : Promise.resolve({entries:[]});
    filesRequest.then(result => {
      if (!current()) return;
      sections.files = (result.entries || []).filter(x => x.path).map(x => x.directory
        ? {label:x.name + '/', detail:t('Open folder'), run:() => queryAutocomplete(x.path)}
        : {kind:'mention', name:x.name || C.basename(x.path), path:x.path, label:'@' + (x.name || C.basename(x.path)), detail:t('File · ') + x.path});
      if (directory && !query) sections.files.unshift({label:t('Parent folder'), detail:directory, run:() => queryAutocomplete(directory.split('/').slice(0,-1).join('/'))});
      messages.files = !state.workspace?.selected ? t('Select a project to see its files.') : sections.files.length ? '' : t('No matching files.');
      render();
    }).catch(error => { if (current()) { messages.files = t('Could not load files. ') + error.message; sections.files = [retry]; render(); } });
    rpc('app/list', {}).then(result => {
      if (!current()) return;
      sections.apps = (result.data || result.apps || []).filter(x => x.isAccessible && x.isEnabled && (!query || (x.name || x.id || '').toLowerCase().includes(query.toLowerCase())))
        .map(x => ({kind:'mention', name:x.name || x.id, path:'app://' + x.id, label:'@' + (x.name || x.id), detail:t('Connected app')}));
      messages.apps = sections.apps.length ? '' : t('No connected apps available.'); render();
    }).catch(error => { if (current()) { messages.apps = t('Could not load apps. ') + error.message; if (!sections.files.includes(retry)) sections.apps = [retry]; render(); } });
  }
  async function chooseAttachment() {
    const key = draftKeyFor(), result = await call('attachments.pick', {draftKey:key});
    acceptPickedAttachments(result, key);
  }
  function acceptPickedAttachments(result, receiptKey) {
    if (!result) return;
    const key = result.draftKey || receiptKey || draftKeyFor(), receipt = result.receiptId || '';
    if (receipt && handledReceipts.has(receipt)) return;
    const scope = 'draft:' + key, context = scope === draftScope ? draftContext : restoreContext(scope), ids = new Set(context.attachments.map(x => x.id));
    context.attachments.push(...(result.attachments || []).filter(x => x?.id && !ids.has(x.id)));
    try { if (context.attachments.length || context.mentions.length || context.skills.length) localStorage.setItem(contextScope(scope), JSON.stringify(context)); }
    catch { toast(t('Not enough space to save the attachment draft. Remove some attachments and try again.')); return; }
    if (scope === draftScope) { draftContext = context; renderDraftContext(); updateSend(); }
    if (result.errors?.length && !result.cancelled) toast(result.errors.join('\n'));
    if (receipt) { handledReceipts.add(receipt); call('attachments.ack', {receiptId:receipt}).catch(() => {}); }
  }
  async function startVoiceInput() {
    if (voiceStarting || voiceActive || !draftScope || sending) return;
    const field = $('prompt'); saveDraft(); hideAutocomplete();
    const draft = {scope:draftKeyFor(), original:field.value, start:field.selectionStart, end:field.selectionEnd};
    field.blur(); voiceStarting = true; updateSend();
    try { await call('voice.start', draft); }
    finally { voiceStarting = false; updateSend(); await recoverVoiceInput(); }
  }
  function drawDictation(value) {
    dictationState = value || {phase:'idle'};
    const phase = dictationState.phase || 'idle', active = phase !== 'idle';
    $('dictation').hidden = !active;
    $('prompt').readOnly = active;
    $('dictation-status').textContent = ({permission:t('Waiting for microphone permission'), starting:t('Preparing microphone…'), listening:t('Listening…'), transcribing:t('Transcribing…')})[phase] || '';
    $('dictation-preview').textContent = dictationState.partial || '';
    $('dictation-level').value = Number(dictationState.level) || 0;
    $('dictation-done').disabled = phase !== 'listening';
    clearInterval(dictationTimer); dictationTimer = null;
    const base = Date.now(), elapsed = Number(dictationState.elapsedMs) || 0;
    const tick = () => { const seconds = Math.floor((elapsed + (phase === 'listening' ? Date.now() - base : 0)) / 1000); $('dictation-time').textContent = Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2,'0'); };
    tick(); if (phase === 'listening') dictationTimer = setInterval(tick, 1000);
    voiceActive = active; updateComposerExpansion(); updateSend(); viewportChanged();
  }
  function mergeVoiceText(current, result) {
    if (!result.text) return current;
    if (current === result.original) {
      const start = Math.max(0, Math.min(current.length, Number.isInteger(result.start) ? result.start : current.length));
      const end = Math.max(start, Math.min(current.length, Number.isInteger(result.end) ? result.end : start));
      return current.slice(0, start) + result.text + current.slice(end);
    }
    return current + (!current || /\s$/.test(current) ? '' : '\n') + result.text;
  }
  function acceptVoiceReceipt(result) {
    if (!result || result.origin !== 'main' || !result.receiptId || !result.scope || handledVoiceReceipts.has(result.receiptId)) return;
    const scope = 'draft:' + result.scope, marker = 'voice-receipt:' + result.receiptId;
    try {
      let journal = JSON.parse(localStorage.getItem(marker) || 'null');
      if (!journal?.done) {
        const current = scope === draftScope ? $('prompt').value : localStorage.getItem(scope) || '';
        if (!journal) {
          journal = {before:current, after:mergeVoiceText(current, result)};
          localStorage.setItem(marker, JSON.stringify(journal));
        }
        // A process restart between saving the draft and its completion marker must not append twice.
        const merged = current === journal.before || current === journal.after ? journal.after : mergeVoiceText(current, {...result, original:null});
        localStorage.setItem(scope, merged);
        localStorage.setItem(marker, JSON.stringify({done:true}));
        if (scope === draftScope) { $('prompt').value = merged; sizeComposer(); }
        if (result.error) toast(result.error);
        else if (result.text && scope !== draftScope) toast(t('Saved the voice draft in its original conversation.'));
      }
      handledVoiceReceipts.add(result.receiptId);
      call('voice.ack', {receiptId:result.receiptId}).then(() => localStorage.removeItem(marker)).catch(() => {});
    } catch { toast(t('Could not save the voice draft. Check storage space and reopen the app.')); }
  }
  async function recoverVoiceInput() {
    const generation = ++voiceRecoveryGeneration;
    try {
      const result = await call('voice.recover');
      if (generation !== voiceRecoveryGeneration) return;
      if (result.dictation) drawDictation(result.dictation);
      voiceActive = !!result.active; updateSend();
      for (const receipt of result.receipts || []) acceptVoiceReceipt(receipt);
    } catch { /* Receipts remain native until the next resume or startup. */ }
  }
  function drawUpdates(value) {
    if (!value || (Number.isFinite(value.revision) && value.revision < (updateState.revision || 0))) return;
    updateState = value;
    const busy = !!value.busy || updateRequestPending, release = value.candidate;
    if (value.versionName) { $('update-current').textContent = t('Current ') + value.versionName + t(' · build ') + value.versionCode; $('app-version').textContent = value.versionName; }
    if (!updateSourceDirty) { if (value.repository) $('update-repository').value = value.repository; if (typeof value.prereleases === 'boolean') $('update-prereleases').checked = value.prereleases; }
    $('update-repository').disabled = busy; $('update-prereleases').disabled = busy; $('update-check').disabled = busy;
    $('update-status').textContent = value.message || t('Official updates are checked when you open the app.');
    $('update-cancel').hidden = !value.canCancel; $('update-cancel').disabled = updateRequestPending;
    $('update-progress').hidden = !['downloading','verifying'].includes(value.status);
    const percent = release?.size ? Math.max(0, Math.min(100, 100 * (value.received || 0) / release.size)) : 0;
    $('update-progress').value = percent;
    $('update-release').hidden = !release;
    $('update-version').textContent = release ? t('Public release ') + release.versionName : '';
    $('update-size').textContent = release ? (release.size / 1048576).toFixed(1) + ' MiB' + (value.status === 'downloading' ? ' · ' + Math.floor(percent) + '%' : '') : '';
    $('update-notes').textContent = release?.notes || '';
    $('update-download').hidden = !value.available || !!value.ready; $('update-download').disabled = busy || updateSourceDirty;
    $('update-permission').hidden = !value.ready || !!value.canInstall; $('update-permission').disabled = busy;
    $('update-install').hidden = !value.ready; $('update-install').disabled = busy || updateSourceDirty || !value.canInstall || state.busy;
    $('update-clear').hidden = !value.ready && !value.hasDownload; $('update-clear').disabled = busy;
  }
  async function loadUpdates() { try { drawUpdates(await call('updates.state')); } catch(error) { $('update-status').textContent = error.message; } }
  async function updateAction(action) {
    if (updateRequestPending) return;
    updateRequestPending = true; drawUpdates(updateState);
    try {
      if (action === 'check' && updateSourceDirty) {
        const result = await call('updates.configure', {repository:$('update-repository').value.trim(), prereleases:$('update-prereleases').checked});
        updateSourceDirty = false; drawUpdates(result);
      }
      const result = await call('updates.' + action, ['download','install'].includes(action) ? {sha256:updateState.candidate?.sha256 || ''} : {});
      if (result.status) drawUpdates(result);
    } finally { updateRequestPending = false; drawUpdates(updateState); }
  }
  const picturePath=/\.(png|jpe?g|webp|gif|bmp|heic|heif|avif|svg)$/i;
  const deliverable=/\.(pdf|docx|xlsx|pptx|zip|stp|step|glb|obj|stl|dxf|mp4|webm|mov|mp3|wav)$/i;
  function outputReference(value) {
    return C.localFileReference(value.replace(/^<(.+)>$/,'$1').replace(/^sandbox:(?=\/)/,''));
  }
  async function saveOutput(path,scope=queueScope()) {
    const file=await call('outputs.prepare',{path,...scope});
    if (scope.workspaceKey!==queueScope().workspaceKey || scope.expectedThreadId!==queueScope().expectedThreadId) return;
    return call('attachments.export',{id:file.id});
  }
  function picture(path,scope=queueScope()) {
    const key=JSON.stringify([scope,path]);
    if(!imageReads.has(key)){
      const request=call('images.read',{path,...scope}).then(a=>a.svg?{...a,outputPath:path,scope}:a)
        .finally(()=>imageReads.delete(key));
      imageReads.set(key,request);
    }
    return imageReads.get(key);
  }
  function validPicture(a) {
    return C.safeImageUrl(a.url)||(a.svg===true && a.outputPath && /^data:image\/svg\+xml;base64,[a-zA-Z0-9+/]+=*$/.test(a.url));
  }
  function savePicture(a) {
    return a.svg?saveOutput(a.outputPath,a.scope):call('images.export',{id:a.id,name:a.name});
  }
  function outputButton(path,label) {
    const scope=queueScope(),download=/^(download|save)\b/i.test(label);
    const link=button(label,async()=>{
      if(download||!picturePath.test(path))return saveOutput(path,scope);
      const a=await picture(path,scope);
      if(link.isConnected)previewImage(a);
    },'inline-link local-file-link output-link');
    link.title=path;return link;
  }
  function inline(target,text) {
    const pattern = /(`+)([^`\n]+?)\1|\*\*([^*\n]+)\*\*|\[([^\]\r\n]+)\]\((<[^>\r\n]+>|[^)\r\n]+)\)|~~([^~\n]+)~~|(?<!\*)\*([^*\n]+)\*(?!\*)|(?<![\w_])_([^_\n]+)_(?![\w_])/g;
    let position=0;
    for(const m of text.matchAll(pattern)){
      target.append(document.createTextNode(text.slice(position,m.index)));
      if(m[2]!=null){
        const ref=outputReference(m[2]);
        if(ref&&!ref.line&&(picturePath.test(ref.path)||deliverable.test(ref.path)))target.append(outputButton(ref.path,m[2]));
        else target.append(node('code',m[2]));
      }
      else if(m[3]!=null)target.append(node('strong',m[3]));
      else if(m[4]!=null&&m[5]!=null){
        const dest=m[5].trim();
        const local=outputReference(dest);
        if(/^https?:\/\/[^\s]+$/i.test(dest)){
          const link=button(m[4],()=>call('ui.openLink',{url:dest}),'inline-link');
          link.title=dest;target.append(link);
        } else if(local&&!local.line&&(picturePath.test(local.path)||/^\/(tmp|mnt\/data|workspace)\//.test(local.path)
            ||/^(download|save)\b/i.test(m[4])||deliverable.test(local.path)&&!(/\.(pdf|xlsx)$/i.test(local.path)&&ensemble))){
          target.append(outputButton(local.path,m[4]));
        } else if(local){
          const scope=fileContext(),thread=state.threadId||'';
          const link=button(m[4],()=>openLocalLink(local,scope,thread),'inline-link local-file-link');
          link.title=local.path+(local.line?':'+local.line:'');target.append(link);
        }else target.append(document.createTextNode(m[0]));
      }else if(m[6]!=null)target.append(node('s',m[6]));
      else target.append(node('em',m[7]??m[8]));
      position=m.index+m[0].length;
    }
    target.append(document.createTextNode(text.slice(position)));
  }
  function imageCard(attachment, label = '', gallery = [attachment], group = null) {
    const figure = node('figure', null, 'image-card');
    if (!validPicture(attachment)) { figure.append(node('p', t('Cannot read the image URL.'), 'muted')); return figure; }
    const open = button('', () => previewImage(attachment, gallery, group), 'image-open');
    open.setAttribute('aria-label', (label || attachment.name || t('Generated image')) + t(' enlarge'));
    const img = node('img'); img.src = attachment.url; img.alt = label || attachment.name || t('Generated image'); img.loading = 'lazy'; img.decoding = 'async';
    if (attachment.width && attachment.height) { img.width = attachment.width; img.height = attachment.height; }
    const error = node('p', t('Could not load the image.'), 'muted'); error.hidden = true;
    img.addEventListener('load', () => { if (following) scrollLatest(); });
    img.addEventListener('error', () => { error.hidden = false; });
    open.append(img); figure.append(open, error);
    const caption = node('figcaption'); caption.append(node('span', attachment.name || label || t('Image')));
    if (attachment.id||attachment.svg) caption.append(button(t('Save'), () => savePicture(attachment)));
    figure.append(caption); return figure;
  }
  function previewImage(attachment, gallery = [attachment], group = null) {
    if (!validPicture(attachment)) return;
    viewerImages = gallery.filter(a => a && validPicture(a)); viewerIndex = Math.max(0, viewerImages.indexOf(attachment)); viewerGroup = group;
    updateViewer(); show('image-dialog');
  }
  function updateViewer(reset = true) {
    const attachment = viewerImages[viewerIndex]; if (!attachment) return; openedImage = attachment;
    $('image-title').textContent = attachment.name || t('Image'); $('image-preview').src = attachment.url;
    $('image-preview').alt = attachment.name || t('Image'); $('image-save').hidden = !(attachment.id||attachment.svg);
    $('image-counter').textContent = (viewerIndex + 1) + ' / ' + viewerImages.length;
    $('image-navigation').hidden = viewerImages.length < 2;
    $('image-prev').disabled = viewerIndex === 0; $('image-next').disabled = viewerIndex === viewerImages.length - 1;
    $('image-thumbnails').replaceChildren(); $('image-thumbnails').hidden = viewerImages.length < 2;
    viewerImages.forEach((item, i) => {
      const b = button('', () => { viewerIndex = i; updateViewer(); }, 'image-thumbnail');
      b.setAttribute('aria-label', (i+1) + t(' image')); b.setAttribute('aria-current', String(i === viewerIndex));
      const img = node('img'); img.src = item.url; img.alt = ''; img.loading = 'lazy'; b.append(img); $('image-thumbnails').append(b);
    });
    if (reset) { $('image-stage').classList.remove('zoomed'); $('image-stage').scrollTop = 0; $('image-stage').scrollLeft = 0; $('image-zoom').setAttribute('aria-pressed', 'false'); }
  }
  function changeImage(delta) {
    const next = viewerIndex + delta;
    if (next < 0 || next >= viewerImages.length) return;
    viewerIndex = next; updateViewer();
  }
  function imageGallery(attachments, group) {
    const gallery = node('div', null, 'image-gallery'); gallery.classList.toggle('multiple', attachments.length > 1);
    gallery.setAttribute('aria-label', t('Images: ') + attachments.length + t(' total'));
    for (const attachment of attachments) gallery.append(imageCard(attachment, '', attachments, group));
    if (viewerGroup === group && $('image-dialog').open) {
      viewerImages = attachments.filter(a => C.safeImageUrl(a.url));
      viewerIndex = Math.max(0, viewerImages.findIndex(a => a.id === openedImage?.id)); updateViewer(false);
    }
    return gallery;
  }
  function sentAttachments(attachments) {
    const wrap = node('div', null, 'sent-attachments');
    for (const attachment of attachments || []) {
      if (attachment.image?.url || attachment.url) wrap.append(imageCard(attachment.image || attachment, attachment.name));
      else {
        const b = button(attachment.name || t('Attachment'), () => call('attachments.export', {id:attachment.id, name:attachment.name}), 'attachment-download');
        b.prepend(icon('file')); wrap.append(b);
      }
    }
    return wrap;
  }
  function imageReference(target, path, label) {
    const ref=outputReference(path);
    if (!ref||ref.line||!C.localImagePath(path)) { target.append(node('span', label || path)); return; }
    let gallery = target.lastElementChild;
    if (!gallery?.classList.contains('markdown-gallery')) { gallery = node('div', null, 'image-gallery markdown-gallery'); gallery.attachments = []; target.append(gallery); }
    const index = gallery.attachments.length; gallery.attachments.push(null); gallery.classList.toggle('multiple', gallery.attachments.length > 1);
    const placeholder = node('div', t('Loading image…'), 'image-placeholder'); gallery.append(placeholder);
    const scope=queueScope();
    picture(ref.path,scope).then(attachment => {
      if (placeholder.isConnected) { gallery.attachments[index] = attachment; placeholder.replaceWith(imageCard(attachment, label, gallery.attachments)); }
    }).catch(e => { if (placeholder.isConnected) {
        placeholder.replaceChildren(node('p',e.message),button(t('Save original'),()=>saveOutput(ref.path,scope)));
      } });
  }
  async function copyText(text, btn, normalText = t('Copy'), copiedText = t('Copied!')) {
    const finish = () => {
      clearTimeout(btn._copyResetTimer);
      btn.classList.add('copied');
      btn.textContent = copiedText;
      btn.prepend(icon('check'));
      btn._copyResetTimer = setTimeout(() => {
        if (btn.isConnected) {
          btn.classList.remove('copied');
          btn.textContent = normalText;
          btn.prepend(icon('copy'));
        }
      }, 2000);
    };
    try {
      let copied = false;
      if (navigator.clipboard?.writeText) {
        try { await navigator.clipboard.writeText(text); copied = true; } catch { /* Try the native clipboard below. */ }
      }
      if (!copied && window.Native) {
        await call('ui.copyCode', {code: text}); copied = true;
      } else if (!copied && document.execCommand) {
        const ta = document.createElement('textarea');
        const focused = document.activeElement;
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        try { copied = document.execCommand('copy'); }
        finally { ta.remove(); focused?.focus(); }
      }
      if (!copied) throw new Error('Clipboard unavailable');
      finish();
    } catch {
      toast(t('Could not copy to the clipboard.'));
    }
  }
  function codeCard(lang, codeText) {
    const card = node('div', null, 'code-card');
    const head = node('div', null, 'code-head');
    const langSpan = node('span', (lang || 'code').trim().toLowerCase(), 'code-lang');
    const copy = button(t('Copy'), () => copyText(codeText, copy), 'code-copy-btn');
    copy.setAttribute('aria-label', t('Copy code'));
    copy.prepend(icon('copy'));
    head.append(langSpan, copy);
    const pre = node('pre');
    pre.append(node('code', codeText));
    card.append(head, pre);
    return card;
  }
  const widgetValues=new Map();
  function renderMobileWidget(raw,messageId,blockIndex){
    const spec=C.parseMobileWidget(raw);if(!spec)return null;
    const key=JSON.stringify([state.threadId||'',messageId,blockIndex,raw]);
    let remembered=widgetValues.get(key);
    if(!remembered){remembered=Object.create(null);widgetValues.set(key,remembered);while(widgetValues.size>64)widgetValues.delete(widgetValues.keys().next().value);}
    const section=node('section',null,'mobile-widget');section.append(node('strong',spec.title,'mobile-widget-title'));
    if(spec.kind==='calculator'){
      const values=Object.create(null),outputs=node('div',null,'mobile-widget-results');
      const resultNodes=spec.outputs.map(result=>{const row=node('div',null,'mobile-widget-result'),value=node('output','');row.append(node('span',result.label),value);outputs.append(row);return {result,value};});
      const update=()=>{for(const {result,value} of resultNodes){const n=C.mobileWidgetValue(result.expr,values);value.textContent=n===null?'—':n.toLocaleString(L.language(),{maximumFractionDigits:4})+(result.unit?' '+result.unit:'');}};
      for(const input of spec.inputs){
        const field=node('label',null,'mobile-widget-input'),heading=node('span',null,'mobile-widget-input-label'),amount=node('output',''),slider=node('input');
        slider.type='range';slider.min=String(input.min);slider.max=String(input.max);slider.step=String(input.step);slider.value=String(typeof remembered[input.id]==='number'?remembered[input.id]:input.value);
        slider.setAttribute('aria-label',input.label);heading.append(node('span',input.label),amount);field.append(heading,slider);section.append(field);
        const sync=()=>{values[input.id]=Number(slider.value);remembered[input.id]=values[input.id];amount.textContent=values[input.id].toLocaleString(L.language(),{maximumFractionDigits:4})+(input.unit?' '+input.unit:'');update();};
        slider.addEventListener('input',sync);sync();
      }
      section.append(outputs);update();
    }else if(spec.kind==='checklist'){
      const progress=node('small',''),items=[];
      const update=()=>{progress.textContent=t('Completed {done}/{total}',{done:items.filter(x=>x.checked).length,total:items.length});};
      section.append(progress);
      spec.items.forEach((item,i)=>{
        const row=node('label',null,'mobile-widget-check'),check=node('input');check.type='checkbox';check.checked=remembered['check'+i]===true;
        check.addEventListener('change',()=>{remembered['check'+i]=check.checked;update();});items.push(check);row.append(check,node('span',item));section.append(row);
      });update();
    }else if(spec.kind==='choice'){
      const select=node('select'),detail=node('p','','mobile-widget-detail');
      spec.options.forEach((option,i)=>select.add(new Option(option.label,String(i))));
      select.setAttribute('aria-label',spec.title);select.value=String(Number.isInteger(remembered.choice)?remembered.choice:0);
      const update=()=>{remembered.choice=Number(select.value)||0;detail.textContent=spec.options[remembered.choice]?.detail||'';};
      select.addEventListener('change',update);section.append(select,detail);update();
    }else if(spec.kind==='bar'){
      const maximum=Math.max(1,...spec.rows.map(row=>row.value));
      for(const item of spec.rows){const row=node('div',null,'mobile-widget-bar'),heading=node('span',null,'mobile-widget-input-label'),bar=node('progress');
        heading.append(node('span',item.label),node('strong',item.value.toLocaleString(L.language(),{maximumFractionDigits:4})));
        bar.max=maximum;bar.value=item.value;bar.setAttribute('aria-label',item.label);row.append(heading,bar);section.append(row);}
    }
    return section;
  }
  function parseMarkdownBlocks(text) {
    const blocks = [];
    const codeFence = /```([^\n]*)\n([\s\S]*?)(?:```|$)/g;
    let lastIndex = 0, match;
    while ((match = codeFence.exec(text)) !== null) {
      if (match.index > lastIndex) {
        blocks.push({type:'prose', content: text.slice(lastIndex, match.index)});
      }
      blocks.push({type:'code',lang:match[1],content:match[2],closed:match[0].endsWith('```')});
      lastIndex = codeFence.lastIndex;
    }
    if (lastIndex < text.length) {
      blocks.push({type:'prose', content: text.slice(lastIndex)});
    }
    return blocks;
  }
  function tableCells(line){
    const s=line.trim(),cells=[''];let hasPipe=false,lastSeparator=-1;
    for(let i=0;i<s.length;i++){
      const ch=s[i];
      if(ch==='\\'&&(s[i+1]==='|'||s[i+1]==='\\')){cells[cells.length-1]+=s[++i];continue;}
      if(ch==='`'){
        let end=i+1;while(s[end]==='`')end++;
        const ticks=s.slice(i,end);let close=end;
        while((close=s.indexOf(ticks,close))!==-1){
          if(s[close-1]!=='`'&&s[close+ticks.length]!=='`')break;
          close+=ticks.length;
        }
        if(close>=0){cells[cells.length-1]+=s.slice(i,close+ticks.length).replace(/\\\|/g,'|');i=close+ticks.length-1;continue;}
        cells[cells.length-1]+=ticks;i=end-1;continue;
      }
      if(ch==='|'){hasPipe=true;lastSeparator=i;cells.push('');}
      else cells[cells.length-1]+=ch;
    }
    if(s.startsWith('|'))cells.shift();
    if(lastSeparator===s.length-1)cells.pop();
    return {cells:cells.map(c=>c.trim()),hasPipe};
  }
  function renderProseLines(target, content) {
    let paragraph = null, list = null;
    const lines = content.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (!line.trim()) { paragraph = null; list = null; continue; }
      const image = line.match(/^\s*!\[([^\]]*)\]\((?:<([^>]+)>|([^\n]+))\)\s*$/);
      if (image) { imageReference(target, image[2] || image[3], image[1]); paragraph = null; list = null; continue; }
      const header = tableCells(line);
      const delimiter = tableCells(lines[i + 1] || '');
      if (header.hasPipe && header.cells.length > 0 && header.cells.length <= 20 &&
          header.cells.length === delimiter.cells.length &&
          delimiter.cells.every(cell => /^:?-{3,}:?$/.test(cell))) {
        paragraph = null; list = null;
        const wrap = node('div', null, 'table-wrap');
        const table = node('table', null, 'markdown-table');
        const thead = node('thead'), headerRow = node('tr');
        const alignments = delimiter.cells.map(cell => cell.endsWith(':') ? (cell.startsWith(':') ? 'center' : 'right') : 'left');
        header.cells.forEach((cell, c) => {
          const th = node('th'); th.style.textAlign = alignments[c]; inline(th, cell); headerRow.append(th);
        });
        thead.append(headerRow); table.append(thead);
        i++;
        const tbody = node('tbody');
        while (i + 1 < lines.length && lines[i + 1].trim()) {
          const row = tableCells(lines[i + 1]);
          if (!row.hasPipe) break;
          i++;
          const tr = node('tr');
          for (let c = 0; c < header.cells.length; c++) {
            const td = node('td'); td.style.textAlign = alignments[c]; inline(td, row.cells[c] || ''); tr.append(td);
          }
          tbody.append(tr);
        }
        table.append(tbody); wrap.append(table);
        target.append(wrap);
        continue;
      }
      if (/^\s*(?:---+|\*\*\*+|___+)\s*$/.test(line)) {
        target.append(node('hr', null, 'prose-hr'));
        paragraph = null; list = null;
        continue;
      }
      const item = line.match(/^\s*(?:[-*+] |\d+[.)] )(.*)$/), heading = line.match(/^#{1,6} (.*)$/);
      if (item) {
        const tag = /^\s*\d/.test(line) ? 'ol' : 'ul';
        if (!list || list.tagName.toLowerCase() !== tag) { list = node(tag); target.append(list); }
        const li = node('li'); inline(li, item[1]); list.append(li); paragraph = null;
      } else if (heading || line.startsWith('> ')) {
        const block = node(heading ? 'h3' : 'blockquote'); inline(block, heading ? heading[1] : line.slice(2)); target.append(block); paragraph = null; list = null;
      } else {
        list = null;
        if (!paragraph) { paragraph = node('p', null, 'prose-line'); target.append(paragraph); }
        else paragraph.append(document.createTextNode('\n'));
        inline(paragraph, line);
      }
    }
  }
  function prose(target,text,messageId,streaming){
    target.replaceChildren();
    // Render only complete declarative widget fences in completed assistant messages.
    const blocks=parseMarkdownBlocks(text);
    blocks.forEach((block,index)=>{
      if(block.type==='code'){
        const widget=state.widgetsEnabled!==false&&!streaming&&block.closed&&block.lang.trim().toLowerCase()==='mobile-widget'?renderMobileWidget(block.content,messageId,index):null;
        target.append(widget||codeCard(block.lang,block.content));
      }else renderProseLines(target,block.content);
    });
  }
  function stripMessageIconTags(target, streaming) {
    // Older replies may still hold [[icon:...]] tokens; hide them in prose. Code keeps its literal text.
    const walker = document.createTreeWalker(target, NodeFilter.SHOW_TEXT);
    const nodes = [];
    while (walker.nextNode()) {
      const textNode = walker.currentNode;
      if (!textNode.parentElement?.closest('code,pre,button,.mobile-widget')) nodes.push(textNode);
    }
    for (const textNode of nodes) {
      const text = textNode.nodeValue || '';
      const pattern = streaming
        ? /\[\[\s*(icon|codepet_emote)\s*:\s*([^\]\r\n]*?)\s*\]\]|\[\[\s*(?:(?:icon|codepet_emote)(?:\s*:\s*[^\]\r\n]*\]?)?|codepet_emot|codepet_emo|codepet_em|codepet_e|codepet_|codepet|codepe|codep|code|ico|cod|ic|co|i|c)?$/gi
        : /\[\[\s*(icon|codepet_emote)\s*:\s*([^\]\r\n]*?)\s*\]\]|\[\[\s*(?:(?:icon|codepet_emote)(?:\s*:\s*[^\]\r\n]*\]?)?|codepet_emot|codepet_emo|codepet_em|codepet_e|codepet_|codepet|codepe|codep|code|ico|cod|ic|co|i|c)$/gi;
      let match, cursor = 0, changed = false;
      const fragment = document.createDocumentFragment();
      while ((match = pattern.exec(text))) {
        changed = true;
        fragment.append(document.createTextNode(text.slice(cursor, match.index)));
        cursor = match.index + match[0].length;
      }
      if (changed) {
        fragment.append(document.createTextNode(text.slice(cursor)));
        textNode.replaceWith(fragment);
      }
    }
    for (const paragraph of target.querySelectorAll('p.prose-line')) {
      if (!paragraph.textContent.trim() && !paragraph.querySelector('img,button')) paragraph.remove();
    }
  }
  function historyStatus(message = '') {
    let status = $('history-status');
    if (!status) { status = node('p', '', 'history-status'); status.id = 'history-status'; status.setAttribute('role','status'); $('messages').before(status); }
    status.textContent = message; status.hidden = !message;
  }
  function historySnapshot(next, changedThread) {
    const incoming = next.messages || [], meta = next.messageHistory;
    const total = Number(meta?.total) || incoming.length;
    const overlap = incoming.length ? (state.messages || []).findIndex(m => m.id === incoming[0].id) : -1;
    const retain = !changedThread && meta && historyView.loaded && total >= historyView.total && overlap >= 0;
    if (retain) {
      const ids = new Set(incoming.map(m => m.id));
      next = {...next, messages:[...(state.messages || []).slice(0,overlap).filter(m => !ids.has(m.id)), ...incoming]};
      historyView.total = total;
    } else {
      historyView = {threadId:next.threadId || '', hasMore:meta?.hasMore === true, beforeId:meta?.beforeId || '', total,
        loading:false, loaded:false, top:changedThread ? 0 : $('chat-scroll').scrollTop};
      historyStatus();
    }
    return next;
  }
  function visibleMessageAnchor() {
    const area = $('chat-scroll'), top = area.getBoundingClientRect().top;
    const element = [...$('messages').children].find(el => el.getBoundingClientRect().bottom > top);
    return {id:element?.dataset.id, offset:element ? element.getBoundingClientRect().top - top : 0,
      scrollTop:area.scrollTop, height:area.scrollHeight};
  }
  async function loadEarlierMessages() {
    const view = historyView;
    if (view.loading || !view.hasMore || !view.beforeId || !state.threadId) return;
    const hadHistory = view.loaded;
    view.loading = true; view.loaded = true;
    historyStatus(t('Loading earlier messages…'));
    try {
      const result = await call('chat.history', {threadId:state.threadId, beforeId:view.beforeId, limit:40});
      if (view !== historyView || view.threadId !== state.threadId) return;
      if (result.threadId !== state.threadId || !Array.isArray(result.messages) || !result.messageHistory)
        throw new Error(t('Could not load earlier messages. Scroll up to try again.'));
      // Capture at response time so scrolling while the request is pending is respected.
      const anchor = visibleMessageAnchor(), preservePosition = !following;
      const ids = new Set(state.messages.map(m => m.id)), older = [];
      for (const message of result.messages) if (message.id && !ids.has(message.id)) { ids.add(message.id); older.push(message); }
      state.messages = [...older,...state.messages];
      view.beforeId = result.messageHistory.beforeId || '';
      view.hasMore = result.messageHistory.hasMore === true;
      view.total = Math.max(Number(result.messageHistory.total) || 0, view.total);
      historyStatus(); drawMessages();
      if (preservePosition) {
        const area = $('chat-scroll'), element = [...$('messages').children].find(el => el.dataset.id === anchor.id);
        const adjustment = element ? element.getBoundingClientRect().top - area.getBoundingClientRect().top - anchor.offset : area.scrollHeight - anchor.height;
        const behavior = area.style.scrollBehavior; area.style.scrollBehavior = 'auto';
        area.scrollTop = anchor.scrollTop + adjustment; area.style.scrollBehavior = behavior;
        view.top = area.scrollTop;
      }
    } catch (_) {
      if (view !== historyView || view.threadId !== state.threadId) return;
      view.loaded = hadHistory;
      historyStatus(t('Could not load earlier messages. Scroll up to try again.'));
    } finally { if (view === historyView) view.loading = false; }
  }
  function messageDate(value) {
    if (value === undefined || value === null || value === '') return null;
    const date = new Date(value);
    if (!Number.isFinite(date.getTime()) || date.getTime() <= 0) return null;
    const pad = value => String(value).padStart(2,'0');
    const time = node('time', `${pad(date.getMonth()+1)}.${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`, 'message-time');
    time.dateTime = date.toISOString(); time.title = date.toLocaleString(L.language());
    time.setAttribute('aria-label', time.title); return time;
  }
  function agentAvatar(id, name) {
    // Codex shows the app logo (agents.css); other agents show their first letter.
    const avatar = node('span', String(name || id || '?').slice(0,1), 'agent-avatar');
    avatar.dataset.agent = id || 'codex'; avatar.setAttribute('aria-hidden', 'true');
    return avatar;
  }
  function agentSpeaker(m) {
    const name = m.agentName || m.agent || 'Codex', label = node('div', null, 'agent-speaker');
    const avatar = agentAvatar(m.agent || 'codex', name);
    label.append(avatar, node('strong', name));
    const callers = Array.isArray(m.callers) ? [...new Set(m.callers)].map(id => ({user:t('User'),codex:'Codex',claude:'Claude',gemini:'Gemini',local:'Local'})[id]).filter(Boolean) : [];
    if (callers.length && !(m.callers.length===1 && m.callers[0]==='user')) label.append(node('span',t('Called by {name}',{name:callers.join(', ')}),'agent-call-source'));
    if (typeof m.workMs === 'number' && Number.isFinite(m.workMs) && m.workMs >= 0) {
      const sec=Math.floor(m.workMs/1000),time=Math.floor(sec/60)+':'+String(sec%60).padStart(2,'0');
      label.append(node('span',t(m.workClock==='elapsed'?'Elapsed {time}':'Work time {time}',{time}),'agent-work-time'));
    }
    return label;
  }
  function drawMessages() {
    const messages = state.messages || [];
    const elements = new Map(Array.from($('messages').children).map(n => [n.dataset.id, n]));
    const keep = new Set();
    let previous = null;
    const grouped = !!agentUi?.grouped() || messages.some(m => m.agent);
    C.groupImageMessages(messages).forEach(m => {
      keep.add(m.id); let el = elements.get(m.id);
      if (!el) { el = node('article', null, 'message ' + (m.role === 'user' ? 'user' : 'assistant')); el.dataset.id = m.id; }
      const position = previous ? previous.nextSibling : $('messages').firstChild;
      if (el !== position) $('messages').insertBefore(el, position);
      previous = el;
      el.classList.toggle('pro-consultation-message', m.kind === 'proConsultation');
      el.classList.toggle('agent-message', !!m.agent);
      el.classList.toggle('quota-handoff-message',m.kind==='quotaDelegation');
      const streaming = m.status === 'streaming' || (state.busy && m.id === messages[messages.length - 1]?.id);
      const signature = JSON.stringify([m.agent, m.agentName, m.callers, m.workMs, m.workClock, grouped, m.text, m.kind, m.prompt, m.createdAt, m.status, m.source, m.backend, m.displayModel, m.error, m.images, m.attachments, m.imageStatus, m.imageError, L.language(), streaming, fileWorkspaceScope(),state.widgetsEnabled]);
      if (el.dataset.signature !== signature) {
        el.dataset.signature = signature;
        if(m.kind==='quotaDelegation'){
          el.replaceChildren(node('strong',t('Automatic handoff')),node('p',m.text||''));
        }else if (m.role === 'user') {
          const text = m.text || '';
          const body = node('div', text, 'user-message-text');
          el.replaceChildren(body);
          const date = messageDate(m.createdAt); el.classList.toggle('has-date', !!date); if (date) el.append(date);
          if (m.attachments?.length) el.append(sentAttachments(m.attachments));
          if (m.source === 'ChatGPT Pro' || m.backend === 'chatgpt-web') el.prepend(node('span', m.displayModel || LEGACY_PRO_LABEL, 'message-source-badge'));
          if (['not_sent','uncertain','failed'].includes(m.status)) el.append(node('p', m.status === 'uncertain' ? t('Check the ChatGPT web conversation before resending this message.') : (m.error || t('Could not send the message.')), 'message-transport-status'));
        }
        else {
          prose(el,m.text||'',m.id,streaming);
          stripMessageIconTags(el, streaming);
          if (m.kind === 'proConsultation') {
            const status = {completed:t('Review completed'),failed:t('Review failed'),cancelled:t('Review cancelled'),timeout:t('Review timed out')}[m.status];
            el.prepend(node('span', t('Pro review response'), 'message-source-badge'));
            if (status) { const label = node('p', status, 'message-transport-status'); label.setAttribute('role', 'status'); el.append(label); }
            if (m.prompt?.trim()) { const detail = node('details', null, 'pro-consultation-prompt'); detail.append(node('summary', t('Question sent to Pro')), node('pre', m.prompt, 'console')); el.append(detail); }
          } else if (m.source === 'ChatGPT Pro' || m.backend === 'chatgpt-web') el.prepend(node('span', 'ChatGPT Pro', 'message-source-badge'));
          if (grouped) el.prepend(agentSpeaker(m));
          else if (Number.isFinite(m.workMs)) el.append(node('small',t(m.workClock==='elapsed'?'Elapsed {time}':'Work time {time}',{time:formatWorkClock(m.workMs)}),'agent-work-time'));
          if (m.agent && m.status === 'streaming' && !m.text) el.append(node('p', t('Responding…'), 'agent-pending'));
          if (m.agent && ['error','interrupted'].includes(m.status)) el.append(node('p', m.status === 'interrupted' ? t('This answer was interrupted.') + (m.error ? ' ' + m.error : '') : (m.error || t('Could not answer.')), 'message-transport-status'));
          if (m.images?.length) el.append(imageGallery(m.images, m.id));
          if (m.imageStatus === 'generating') el.append(node('p', t('Generating image…'), 'image-placeholder'));
          if (m.imageError) el.append(node('p', m.imageError, 'image-error'));
          if (m.text?.trim() && m.imageStatus !== 'generating') {
            const actions = node('div', null, 'message-actions');
            const copy = button(t('Copy'), () => copyText(m.text, copy), 'msg-copy-btn');
            copy.setAttribute('aria-label', t('Copy message'));
            copy.prepend(icon('copy'));
            actions.append(copy);
            el.append(actions);
          }
        }
      }
      const canFork=m.kind!=='quotaDelegation'&&!!state.threadId&&!!m.id&&!streaming&&m.imageStatus!=='generating'&&!['streaming','sending','pending','uncertain'].includes(m.status);
      let fork=el.querySelector('.message-fork');
      if(canFork&&!fork){
        const thread=state.threadId,scope=queueScope();
        fork=button(t('Fork here'),()=>forkChat(thread,m.id,scope),'message-fork secondary-button');
        let actions=el.querySelector('.message-actions');if(!actions){actions=node('div',null,'message-actions');el.append(actions);}
        actions.append(fork);
      }else if(!canFork&&fork){fork.remove();fork=null;}
      if(fork)fork.disabled=projectWorkBusy();
    });
    for (const [id, el] of elements) if (!keep.has(id)) el.remove();
    if (following) scrollLatest();
    else $('jump-latest').hidden = !messages.length;
  }
  function efforts() {
    const selected = state.models.find(m => (m.model || m.id) === $('model').value);
    const previous = $('effort').value, values = selected?.supportedReasoningEfforts || [];
    $('effort').replaceChildren(); $('effort').disabled = !values.length;
    for (const e of values) $('effort').add(new Option(({none:'None',minimal:'Minimal',low:'Light',medium:'Medium',high:'High',xhigh:'Extra High',max:'Max',ultra:'Ultra'})[e.reasoningEffort] || e.reasoningEffort, e.reasoningEffort));
    if (!values.length) $('effort').add(new Option(t('Reasoning settings unavailable'), ''));
    $('effort').value = values.some(e => e.reasoningEffort === previous) ? previous : (values.some(e => e.reasoningEffort === selected?.defaultReasoningEffort) ? selected.defaultReasoningEffort : values[0]?.reasoningEffort || '');
    optionsSummary();
  }
  function renderModelList() {
    const target = $('model-list'), focused = target.contains(document.activeElement) ? document.activeElement.value : null;
    target.replaceChildren();
    const choices = state.models.filter(m => (m.model || m.id) !== LEGACY_PRO_MODEL).map(m => ({id:m.model || m.id, label:m.displayName || m.model || m.id, description:m.description || m.model || m.id}));
    if ($('model').value && !choices.some(m => m.id === $('model').value)) target.append(node('p', $('model').value + ' · ' + t('Check model list'), 'muted'));
    if (!choices.length) target.append(node('p',t('Refresh the model list.'),'muted'));
    for (const choice of choices) {
      const label = node('label', null, 'model-choice'); const input = node('input'); input.type = 'radio'; input.name = 'model-choice'; input.value = choice.id; input.checked = $('model').value === choice.id;
      input.addEventListener('change', () => { $('model').value = choice.id; $('model').dispatchEvent(new Event('change')); showModelPanel(false); });
      label.addEventListener('click', e => { if ($('model').value === choice.id) { e.preventDefault(); showModelPanel(false); } });
      label.title = choice.description;
      const check = icon('check'); check.setAttribute('aria-hidden', 'true');
      label.append(input, node('strong', choice.label), check); target.append(label);
    }
    if (focused) [...target.querySelectorAll('input')].find(input => input.value === focused)?.focus({preventScroll:true});
    sizeModelPicker();
  }
  function renderDevtools() {
    const info = state.devtools;
    const versions = $('devtools-versions'); versions.replaceChildren();
    if (!info || typeof info !== 'object') {
      $('devtools-status').textContent = t('This app version does not provide development-tool information. Run the tool checks to inspect it.');
      $('terminal-tools-note').textContent = t('Run shell commands in the current project folder. Check development tools under Settings > Tools.');
    } else {
      if (info.error) $('devtools-status').textContent = t('Setup error: ') + info.error;
      else if (!info.bundled) $('devtools-status').textContent = t('No bundled development tools.');
      else if (info.prepared) $('devtools-status').textContent = t('Bundle ready. Run the checks below to verify the tools.');
      else $('devtools-status').textContent = t('The development-tool bundle is being prepared or has not been checked yet.');
      for (const tool of Array.isArray(info.tools) ? info.tools : []) {
        const row = node('span', (tool?.name || t('Tool')) + (tool?.version ? ' ' + tool.version : t(' version not checked')), 'devtools-version');
        versions.append(row);
      }
      const names = (Array.isArray(info.tools) ? info.tools.map(tool => tool?.name).filter(Boolean) : []).join(' · ');
      $('terminal-tools-note').textContent = info.bundled
        ? t('Run {tools} commands in the current project folder.', {tools:names || 'Python · Node.js · Git · npm · pip'})
        : t('Run shell commands in the current project folder. Bundled development tools are unavailable.');
    }
    if (devtoolsCheckSummary) $('devtools-status').textContent = devtoolsCheckSummary;
    const output = $('devtools-output');
    output.hidden = !devtoolsCheckResult;
    output.textContent = devtoolsCheckResult || '';
    $('devtools-check').disabled = devtoolsChecking;
    $('devtools-check').textContent = devtoolsChecking ? t('Checking tools…') : t('Check tool execution');
  }
  function linuxStatus(value) {
    return value && typeof value === 'object' ? value : null;
  }
  function linuxBytes(value) { return Number.isFinite(Number(value)) && Number(value) >= 0 ? C.size(Number(value)) : ''; }
  function linuxPhase(info) {
    const phases = {not_installed:t('Not installed'), downloading:t('Downloading…'), verifying:t('Verifying…'), extracting:t('Extracting…'), checking:t('Checking…'), ready:t('Ready'), error:t('Installation failed'), cancelled:t('Installation cancelled')};
    return phases[info?.state] || '';
  }
  function ensureLinuxUi() {
    if ($('linux-environment-card')) return;
    const tools = document.querySelector('[data-settings-panel="tools"]'); if (!tools) return;
    const card = node('section', null, 'devtools-card linux-environment-card'); card.id = 'linux-environment-card';
    const heading = node('div', null, 'card-heading'); const copy = node('span'), title = node('strong', t('Linux environment')), description = node('small', t('Download it only when needed for Codex and terminal commands. Project files stay unchanged.')); title.id = 'linux-environment-title'; description.id = 'linux-environment-description'; copy.append(title, description); heading.append(copy);
    const details = node('p', '', 'muted'); details.id = 'linux-environment-details';
    const status = node('p', '', 'muted'); status.id = 'linux-environment-status'; status.setAttribute('role', 'status'); status.setAttribute('aria-live', 'polite');
    const progress = node('progress'); progress.id = 'linux-environment-progress'; progress.hidden = true; progress.setAttribute('aria-label', t('Linux environment installation progress'));
    const actions = node('div', null, 'linux-environment-actions');
    const install = node('button', t('Install'), 'primary-button'); install.id = 'linux-install'; install.type = 'button';
    const cancel = node('button', t('Cancel'), 'secondary-button'); cancel.id = 'linux-cancel'; cancel.type = 'button'; cancel.hidden = true;
    const remove = node('button', t('Remove Linux environment'), 'secondary-button subtle-danger'); remove.id = 'linux-remove'; remove.type = 'button'; remove.hidden = true;
    actions.append(install, cancel, remove);
    const enabled = node('input'); enabled.id = 'linux-enabled'; enabled.type = 'checkbox'; enabled.setAttribute('role', 'switch');
    const toggle = node('label', null, 'toggle-switch linux-environment-toggle'); toggle.append(enabled, node('span', null, 'toggle-track'));
    const enableRow = node('div', null, 'settings-row linux-enable-row'); const enableCopy = node('span'), enableTitle = node('strong', t('Use Linux environment')), enableDescription = node('small', t('Run Linux commands in Codex and the primary terminal.')); enableTitle.id = 'linux-enable-title'; enableDescription.id = 'linux-enable-description'; enableCopy.append(enableTitle, enableDescription); enableRow.append(enableCopy, toggle);
    const voice = node('input'); voice.id = 'linux-voice-enabled'; voice.type = 'checkbox';
    voice.setAttribute('role', 'switch'); voice.setAttribute('aria-labelledby', 'linux-voice-title');
    const voiceToggle = node('label', null, 'toggle-switch linux-environment-toggle');
    voiceToggle.append(voice, node('span', null, 'toggle-track'));
    const voiceRow = node('div', null, 'settings-row'); voiceRow.id = 'linux-voice-row'; voiceRow.hidden = true;
    const voiceCopy = node('span'), voiceTitle = node('strong', t('Use Linux Codex for Live'));
    voiceTitle.id = 'linux-voice-title'; voiceCopy.append(voiceTitle);
    voiceRow.append(voiceCopy, voiceToggle);
    card.append(heading, details, status, progress, actions, enableRow, voiceRow); tools.append(card);
    voice.addEventListener('change', async () => {
      if (linuxRequestPending) return;
      const wanted = voice.checked;
      linuxRequestPending = true;
      try {
        linuxStatusError = ''; renderLinux();
        const result = await call('linux.voice', {enabled: wanted});
        if (linuxStatus(result)) state.linux = result;
      } catch (error) {
        linuxStatusError = error.message || t('Could not change the Linux voice setting.');
      } finally {
        linuxRequestPending = false; renderLinux();
      }
    });
    install.addEventListener('click', async () => { if (linuxRequestPending) return; linuxRequestPending = true; try { linuxStatusError = ''; renderLinux(); const result = await call('linux.install'); if (linuxStatus(result)) state.linux = result; } catch (error) { linuxStatusError = error.message || t('Could not install the Linux environment. Try again.'); } finally { linuxRequestPending = false; renderLinux(); } });
    cancel.addEventListener('click', async () => { try { await call('linux.cancel'); } catch (error) { linuxStatusError = error.message; renderLinux(); } });
    enabled.addEventListener('change', async () => { if (linuxRequestPending) return; const wanted = enabled.checked; linuxRequestPending = true; try { linuxStatusError = ''; renderLinux(); enabled.checked = wanted; const result = await call('linux.enable', {enabled:wanted}); if (linuxStatus(result)) state.linux = result; } catch (error) { linuxStatusError = error.message || t('Could not change the Linux environment setting.'); } finally { linuxRequestPending = false; renderLinux(); } });
    remove.addEventListener('click', async () => { if (linuxRequestPending || !confirm(t('Remove the Linux environment and installed packages? Project files will be kept.'))) return; linuxRequestPending = true; try { linuxStatusError = ''; renderLinux(); const result = await call('linux.remove'); if (linuxStatus(result)) state.linux = result; } catch (error) { linuxStatusError = error.message; } finally { linuxRequestPending = false; renderLinux(); } });
  }
  function renderLinux() {
    ensureLinuxUi(); const card = $('linux-environment-card'); if (!card) return;
    const info = linuxStatus(state.linux), supported = !!info && info.supported !== false;
    card.hidden = false;
    const voice = $('linux-voice-enabled');
    const canUseLinuxVoice = supported && info.installed;
    $('linux-voice-title').textContent = t('Use Linux Codex for Live');
    voice.checked = !!info?.voiceEnabled;
    $('linux-voice-row').hidden = !info || !Object.hasOwn(info, 'voiceEnabled') || (!voice.checked && !canUseLinuxVoice);
    voice.disabled = !!info?.busy || linuxRequestPending || (!voice.checked && !(canUseLinuxVoice && info.enabled));
    const details = $('linux-environment-details'), status = $('linux-environment-status'), progress = $('linux-environment-progress'), install = $('linux-install'), cancel = $('linux-cancel'), remove = $('linux-remove'), enabled = $('linux-enabled'), enableRow = card.querySelector('.linux-enable-row');
    $('linux-environment-title').textContent = t('Linux environment'); $('linux-environment-description').textContent = t('Download it only when needed for Codex and terminal commands. Project files stay unchanged.'); $('linux-enable-title').textContent = t('Use Linux environment'); $('linux-enable-description').textContent = t('Run Linux commands in Codex and the primary terminal.'); cancel.textContent = t('Cancel'); remove.textContent = t('Remove Linux environment');
    if (!supported) {
      const error = linuxStatusError || info?.error || '';
      details.textContent = t('This app version does not support the Linux environment.'); status.textContent = error; status.classList.toggle('error', !!error); progress.hidden = true; install.hidden = true; cancel.hidden = true; remove.hidden = true; enableRow.hidden = true; return;
    }
    const total = Number(info.totalBytes ?? info.downloadBytes), downloaded = Number(info.downloadedBytes);
    const parts = [info.label || t('Linux environment')];
    if (Number.isFinite(total) && total > 0) parts.push(t('Download {size}', {size:linuxBytes(total)}));
    if (Number.isFinite(Number(info.requiredFreeBytes))) parts.push(t('Space needed {size}', {size:linuxBytes(info.requiredFreeBytes)}));
    if (Number.isFinite(Number(info.availableBytes))) parts.push(t('Available {size}', {size:linuxBytes(info.availableBytes)}));
    details.textContent = parts.join(' · ');
    const busy = !!info.busy, ready = !!info.installed && info.state === 'ready';
    const progressState = ['downloading','verifying','extracting','checking'].includes(info.state);
    progress.hidden = !progressState;
    if (progressState) { if (info.state === 'downloading' && Number.isFinite(total) && total > 0) { progress.max = total; progress.value = Math.min(Math.max(downloaded || 0, 0), total); } else progress.removeAttribute('value'); }
    status.textContent = linuxStatusError || info.error || linuxPhase(info);
    status.classList.toggle('error', !!(linuxStatusError || info.error || info.state === 'error'));
    install.hidden = !!info.installed || busy;
    install.textContent = info.state === 'error' || info.state === 'cancelled' ? t('Try again') : t('Install');
    install.disabled = busy || linuxRequestPending;
    cancel.hidden = !busy; cancel.disabled = !busy;
    remove.hidden = !info.installed && !info.hasFiles; remove.disabled = busy || linuxRequestPending;
    enableRow.hidden = !ready; enabled.checked = !!info.enabled; enabled.disabled = !ready || busy || linuxRequestPending;
    $('terminal-tools-note').textContent = info.enabled && ready
      ? t('Run Linux commands in the current project folder with {label}.', {label:info.label || t('Linux environment')})
      : terminalDefaultNote();
  }
  function terminalDefaultNote() {
    const info = state.devtools;
    if (!info || typeof info !== 'object') return t('Run shell commands in the current project folder. Check development tools under Settings > Tools.');
    const names = (Array.isArray(info.tools) ? info.tools.map(tool => tool?.name).filter(Boolean) : []).join(' · ');
    return info.bundled ? t('Run {tools} commands in the current project folder.', {tools:names || 'Python · Node.js · Git · npm · pip'}) : t('Run shell commands in the current project folder. Bundled development tools are unavailable.');
  }
  async function refreshLinuxStatus() {
    if (!linuxStatus(state.linux) || state.linux.supported === false) return;
    try { const result = await call('linux.status'); if (linuxStatus(result)) { state.linux = result; linuxStatusError = ''; renderLinux(); } }
    catch (_) { /* Older native apps can omit this optional API. */ }
  }
  async function checkDevtools() {
    devtoolsChecking = true; renderDevtools();
    try {
      const result = await call('devtools.check');
      const checks = Array.isArray(result?.checks) ? result.checks : [];
      devtoolsCheckResult = checks.length
        ? checks.map(check => `${check?.ok ? '✓' : '✕'} ${check?.name || t('Tool')}\n${check?.output || ''}`).join('\n\n')
        : (result?.ok ? t('Tool checks finished.') : t('No execution results received. Please try again.'));
      devtoolsCheckSummary = result?.ok ? t('Tool checks complete.') : t('Some tools could not run. Check the output for details and try again.');
    } catch (error) {
      devtoolsCheckResult = t('Tool checks failed\n') + (error?.message || t('Unknown error'));
      devtoolsCheckSummary = t('Tool checks failed. You can try again.');
    } finally {
      devtoolsChecking = false; renderDevtools();
    }
  }
  async function selectProject(key) {
    await call('projects.select', {key:key || ''}); sidebar(false);
  }
  async function newChat(workspaceKey) {
    ensemble?.resetDraft();
    await call('chat.new', {workspaceKey:workspaceKey || ''}); sidebar(false);
  }
  async function removeProject(project) {
    const question = project.bindings?.length > 1 ? t('Unlink the default local connection? Other connections and files stay unchanged.') : t('Remove this project? Its conversations move to General chat.\nFiles stay unchanged.');
    if (projectRemovalBusy(project) || !confirm(question)) return;
    if (projectRemovalBusy(project)) return;
    await call('projects.remove', {key:project.key});
    toast(t(project.bindings?.length > 1 ? 'Local connection unlinked.' : 'Project removed. Its conversations are in General chat.'));
  }
  async function renameProject(project) {
    const name = await input(t('Rename project'), t('Enter a new display name for this project.'), project.name || '');
    if (!name || !name.trim() || (name.trim() === project.name && !project.nameConflicts?.length)) return;
    const result = await call('projects.rename', {key:project.key, name:name.trim()});
    const projects = (state.projects || []).map(value => value.key === project.key ? {...value, name:result.name || name.trim(), nameConflicts:[]} : value);
    const workspace = projectKeys(project).includes(state.workspace?.key) ? {...state.workspace, name:result.name || name.trim()} : state.workspace;
    render({...state, projects, workspace});
    toast(t('Project name changed.'));
  }
  function projectKeys(project) { return project.workspaceKeys || [project.key]; }
  function sessionWorkBusy(session) {
    return !!session.busy || (session.id === state.threadId && (!!state.busy || !!state.proBusy));
  }
  function projectRemovalBusy(project) {
    return (state.sessions || []).some(session => session.workspaceKey === project.key && sessionWorkBusy(session))
      || (state.workspace?.key === project.key && (!!state.busy || !!state.proBusy));
  }
  let projectLinkReturnKey = '', projectLinkPending = false;
  function projectChoices(title, description, choices, returnKey = '') {
    projectLinkReturnKey = returnKey;
    $('project-link-title').textContent = title;
    $('project-link-description').textContent = description;
    $('project-link-choices').replaceChildren(...choices.map(choice => {
      const item = button('', async () => {
        if (projectLinkPending || projectWorkBusy()) return;
        projectLinkPending = true;
        $('project-link-choices').querySelectorAll('button').forEach(b => { b.disabled = true; });
        try { await choice.run(); }
        finally { projectLinkPending = false; $('project-link-choices').querySelectorAll('button').forEach(b => { b.disabled = projectWorkBusy(); }); }
      }, 'secondary-button project-choice');
      item.append(node('span', choice.label));
      if (choice.detail) item.append(node('small', choice.detail, 'muted'));
      item.disabled = projectWorkBusy();
      return item;
    }));
    show('project-link-dialog');
  }
  function addProject() {
    if (projectLinkPending || projectWorkBusy()) return;
    projectChoices(t('Add project'), '', [
      {label:t('Link local folder'), run:async () => { close('project-link-dialog'); await pickFolder(); }},
      {label:t('Import projects'), run:importProjects},
      {label:t('Create project without a folder'), run:async () => {
        close('project-link-dialog');
        const name = await input(t('Create project'), t('Enter a project name.'));
        if (name?.trim() && !projectWorkBusy()) await call('projects.create', {name:name.trim()});
      }}
    ]);
  }
  async function importProjects() {
    if (projectWorkBusy()) return;
    const picked = await call('ui.projects.importFile');
    if (picked.cancelled) return;
    if (projectWorkBusy()) return;
    const preview = await call('projects.import.preview', {content:picked.content});
    const summary = preview.result.summary;
    const names = summary.projects.map(p => p.name + (p.nameConflicts?.length ? '\n' + t('Name conflict') + ': ' + p.nameConflicts.join(' / ') : '')).join('\n');
    projectChoices(t('Import projects'), t('{count} new changes · {links} merge events', {count:preview.result.addedEvents, links:summary.linkCount}) + '\n\n' + names, [
      {label:t('Import'), detail:t('Matching project IDs update existing entries. Included merge history also applies.'), run:async () => {
        if (projectWorkBusy()) return;
        const result = await call('projects.import.apply', {content:picked.content, token:preview.token});
        render({...state, ...result}); close('project-link-dialog'); toast(t('Project information imported.'));
      }}
    ]);
  }
  async function exportProject(project) {
    const bundle = await call('projects.export', {key:project.key});
    if (!confirm(t('Export the project ID, name, and merge history for “{name}”?\n\nConversations, files, local paths, and credentials are excluded.', {name:project.name}))) return;
    await call('ui.projects.exportFile', {content:JSON.stringify(bundle)});
  }
  function resolveProjectName(project) {
    if (projectLinkPending || projectWorkBusy()) return;
    projectChoices(t('Resolve name conflict'), t('These names were changed concurrently on different devices. Choose the name to use.'), project.nameConflicts.map(name => ({label:name, run:async () => {
      if (projectWorkBusy()) return;
      await call('projects.rename', {key:project.key, name}); close('project-link-dialog');
    }})), project.key);
  }
  function mergeProject(project) {
    if (projectLinkPending || projectWorkBusy()) return;
    const candidates = (state.projects || []).filter(p => p.projectId && p.projectId !== project.projectId);
    projectChoices(t('Merge projects'), t('Choose the same project to link. Folders and files stay unchanged.'), candidates.map(target => ({
      label:target.name,
      detail:(target.bindings || []).map(b => b.uri || t('No local folder')).join('\n'),
      run:async () => {
        if (projectWorkBusy()) return;
        if (!confirm(t('Link “{source}” and “{target}” as the same project?\n\nUse the target project\'s name and default folder. Existing conversations keep their own folder bindings.', {source:project.name, target:target.name}))) return;
        const result = await call('projects.merge', {sourceKey:project.key, targetKey:target.key});
        if (result.projects) render({...state, projects:result.projects});
        projectLinkReturnKey = target.key;
        close('project-link-dialog');
        toast(t('Projects merged.'));
      }
    })), project.key);
  }
  function chooseProjectBinding(project) {
    if (projectLinkPending || projectWorkBusy()) return;
    projectChoices(t('Default local folder'), t('Choose the folder for new conversations. Existing conversations keep their folders.'), (project.bindings || []).map(binding => ({
      label:binding.name,
      detail:(binding.uri || t('No local folder')) + (binding.key === project.key ? '\n' + t('Default folder') : ''),
      run:async () => {
        if (projectWorkBusy()) return;
        const result = await call('projects.prefer', {key:binding.key});
        if (result.projects) render({...state, projects:result.projects});
        projectLinkReturnKey = binding.key;
        close('project-link-dialog');
      }
    })), project.key);
  }
  function createWorktree(source) {
    if(projectWorkBusy()||state.permissions==='read-only')return;
    const scope=queueScope();
    const others=(state.projects||[]).filter(p=>p.key!==source.key&&p.available!==false&&p.hasLocalFolder!==false);
    if(!others.length){toast(t('First connect a separate empty folder as a project.'));return;}
    projectChoices(t('Create worktree'),t('Create a new branch at the source\'s current commit. Choose a separate empty local project folder. Uncommitted changes are not copied.'),others.map(destination=>({label:destination.name||destination.key,
      run:async()=>{
        if(projectWorkBusy()||state.permissions==='read-only'||scope.expectedThreadId!==(state.threadId||'')||scope.workspaceKey!==(state.workspace?.key||''))return;
        if(!confirm(t('Create a worktree in this empty folder?')+'\n'+destination.name))return;
        close('project-link-dialog');
        const result=await call('projects.worktree.create',{...scope,sourceKey:source.key,destinationKey:destination.key});
        sidebar(false);toast(t('Worktree created: {branch}',{branch:result.branch}));
      }
    })),source.key);
  }
  function projectAction(project, trigger) {
    projectMenuFocus = trigger;
    $('project-actions-title').textContent = project.name || t('Project');
    const action = (label, fn, cls, blocked = projectWorkBusy) => { const item = button(label, async () => { if (blocked()) return; projectMenuActionClosing = true; close('project-actions-dialog'); await fn(); }, cls); item.projectBlocked = blocked; item.disabled = blocked(); return item; };
    const actions = [
      action(t('Rename'), () => renameProject(project), undefined, () => false)
    ];
    if (project.projectId) actions.push(action(t('Export project'), () => exportProject(project), undefined, () => false));
    if (project.nameConflicts?.length) actions.push(action(t('Resolve name conflict'), () => resolveProjectName(project)));
    if (project.available !== false) {
      actions.unshift(action(t('New chat'), () => newChat(project.key), undefined, () => false));
      if(project.hasLocalFolder!==false)actions.push(action(t('Create worktree'),()=>createWorktree(project),undefined,()=>projectWorkBusy()||state.permissions==='read-only'));
    }
    if (project.available === false) actions.push(action(t(project.hasLocalFolder === false ? 'Link local folder' : 'Reconnect folder'), () => pickFolder(project.key)));
    else if (project.hasLocalFolder !== false) actions.push(action(t('Change folder'), async () => {
      if (confirm(t('This changes the working folder for existing chats too. Change folder?'))) await pickFolder(project.key);
    }));
    if (project.projectId && (state.projects || []).some(p => p.projectId && p.projectId !== project.projectId)) actions.push(action(t('Merge projects'), () => mergeProject(project)));
    if (project.bindings?.length > 1) actions.push(action(t('Default local folder'), () => chooseProjectBinding(project)));
    actions.push(action(t(project.bindings?.length > 1 ? 'Unlink default local connection' : 'Remove from project list'), () => removeProject(project), 'secondary-button danger', () => projectRemovalBusy(project)));
    $('project-actions').replaceChildren(...actions);
    show('project-actions-dialog');
  }
  async function forkChat(id,untilMessageId='',scope=queueScope()) {
    if(projectWorkBusy()||state.sessionStorage?.recoveryRequired)return;
    if(scope.expectedThreadId!==(state.threadId||'')||scope.workspaceKey!==(state.workspace?.key||''))return;
    await call('chat.fork',{...scope,id,untilMessageId});sidebar(false);toast(t('Conversation forked.'));
  }
  function sessionAction(session) {
    $('session-actions-title').textContent = session.title || t('Manage conversation');
    const action = (label, fn, cls) => button(label, async () => { close('session-actions-dialog'); await fn(); }, cls);
    $('session-actions').replaceChildren(
      action(t('Rename'), async () => {
        const title = await input(t('Rename conversation'), t('Enter a new title.'), session.title || '');
        if (title && title.trim()) {
          await call('chat.rename', {id: session.id, title: title.trim()});
          toast(t('Conversation renamed.'));
        }
      }),
      action(t('Fork conversation'),async()=>{if(!session.busy)await forkChat(session.id);}),
      action(t('Remove'), async () => {
        if (confirm('"' + (session.title || t('Conversation')) + t('" — delete this conversation?'))) {
          const result = await call('chat.delete', {id: session.id});
          toast(result.deletionPending ? t('Deletion request saved. The original record will be deleted when Codex connects.') : t('Conversation deleted.'));
        }
      }, 'secondary-button danger')
    );
    show('session-actions-dialog');
  }
  function sessionRow(session) {
    const active = session.id === state.threadId;
    const row = node('div', null, 'session-row' + (active ? ' active' : ''));
    const b = button('', async () => { await call('chat.resume', {id:session.id}); sidebar(false); nextRequest(); }, 'session' + (active ? ' active' : ''));
    b.append(node('span', session.title || t('Untitled conversation'), 'session-title'));
    if (session.approvalPending) b.append(node('span', '!', 'session-approval-indicator'));
    else if (session.busy) b.append(node('span', '', 'session-progress-indicator'));
    b.title = session.workspace || t('General chat');
    const menu = button('', () => sessionAction(session), 'icon-button session-more');
    menu.setAttribute('aria-label', (session.title || t('Conversation')) + t(' actions'));
    menu.append(icon('more'));
    row.append(b, menu);
    return row;
  }
  function renderProjects() {
    const target = $('projects'); target.replaceChildren();
    const projects = state.projects || [];
    const workBusy = projectWorkBusy();
    $('add-project').disabled = workBusy;
    const byKey = new Map();
    for (const session of state.sessions || []) {
      if (!byKey.has(session.workspaceKey)) byKey.set(session.workspaceKey,[]);
      byKey.get(session.workspaceKey).push(session);
    }
    for (const project of projects) {
      const expandedKey = 'project-expanded:' + (project.projectId || project.key), expanded = localStorage.getItem(expandedKey) !== 'false';
      const section = node('section', null, 'project-tree' + (project.selected ? ' selected' : ''));
      const row = node('div', null, 'project-row');
      const toggle = button('', () => { const expandedNow = section.classList.toggle('collapsed') === false; localStorage.setItem(expandedKey, String(expandedNow)); toggle.setAttribute('aria-expanded', String(expandedNow)); }, 'tree-toggle'); toggle.setAttribute('aria-label', project.name + t(' expand conversations')); toggle.setAttribute('aria-expanded', String(expanded)); toggle.append(icon('down'));
      const select = button('', () => selectProject(project.key), 'project-button'); select.append(icon('folder'), node('span', project.name || t('Unnamed project'))); select.setAttribute('aria-current', String(!!project.selected));
       const menu = button('', () => projectAction(project, menu), 'icon-button project-more'); menu.setAttribute('aria-label', project.name + t(' menu')); menu.dataset.projectMenuKey = project.key; menu.append(icon('more'));
       const projectNew = button('', () => newChat(project.key), 'icon-button project-new'); projectNew.disabled = project.available === false; projectNew.setAttribute('aria-label', project.name + t(' new chat')); projectNew.append(icon('plus'));
       row.append(toggle, select, projectNew, menu); section.append(row);
      const children = node('div', null, 'project-sessions');
      if (project.nameConflicts?.length) { const resolve = button(t('Resolve name conflict'), () => resolveProjectName(project), 'new-thread'); resolve.disabled = workBusy; children.append(resolve); }
      if (project.available === false) { const bind = button(t(project.hasLocalFolder === false ? 'Link local folder' : 'Reconnect folder'), () => pickFolder(project.key), 'new-thread'); bind.disabled = workBusy; children.append(bind); }
      if (project.bindings?.length > 1) { const choose = button(t('Default local folder'), () => chooseProjectBinding(project), 'new-thread'); choose.disabled = workBusy; children.append(choose); }
      const keys = projectKeys(project);
      const rows = keys.length === 1 ? byKey.get(keys[0]) || [] : (state.sessions || []).filter(s=>keys.includes(s.workspaceKey));
      for (const session of rows) children.append(sessionRow(session));
      section.append(children); if (!expanded) section.classList.add('collapsed'); target.append(section);
    }
    if (!projects.length && !generalFolderAvailable()) target.append(button(t('Choose work folder'), pickFolder, 'project-button'));
  }
  function renderPhone() {
    const phone = state.phone || {};
    $('phone-status').textContent = phone.status || t('Enable Mobile Codex phone control in accessibility settings.');
    $('phone-enable').disabled = !phone.connected || !!phone.enabled; $('floating-chat').disabled = !phone.connected;
    $('phone-enable').hidden = !!phone.enabled;
    $('phone-disable').hidden = !phone.enabled;
    $('phone-stop-banner').hidden = !phone.enabled;
    $('phone-thread-note').hidden = state.phoneToolsAvailable !== false;
    $('phone-screenshot-note').textContent = phone.screenshotsSupported === false ? t('Android 10 uses screen elements for control. Screenshots require Android 11 or later.') : t('Use the on-screen stop button at any time. Control turns off when the app process restarts.');
  }
  async function enablePhone() {
    const result = await call('ui.phoneEnable');
    if (!result.cancelled) { state.phone = result; renderPhone(); }
  }
  async function stopPhone() {
    await call('phone.stop');
    state.phone = {...state.phone, enabled:false, status:t('Phone control off')}; renderPhone();
  }
  // Debug-build ADB task intake. Release builds report supported:false and never show the card.
  function renderDelegation() {
    const delegation = state.delegation || {};
    $('delegation-card').hidden = !delegation.supported;
    if (!delegation.supported) return;
    $('delegation-status').textContent = delegation.enabled ? (delegation.busy ? t('Task intake on · task running') : t('Task intake on · waiting')) : t('Off');
    $('delegation-enable').hidden = !!delegation.enabled;
    $('delegation-disable').hidden = !delegation.enabled;
  }
  async function enableDelegation() {
    const result = await call('ui.delegationEnable');
    if (!result.cancelled) { state.delegation = result; renderDelegation(); }
  }
  async function disableDelegation() {
    state.delegation = await call('delegation.disable'); renderDelegation();
  }
  function accountNeedsLogin() { return state.authState ? state.authState === 'signed_out' : !!state.ready && !C.isLoggedIn(state.account); }
  function render(next) {
    const previousAccountScope = accountScope(state.account), nextAccountScope = accountScope(next.account);
    if (previousAccountScope !== nextAccountScope) { usageGeneration++; resetCredits = null; resetCreditBusy = false; resetCreditIdempotencyKey = ''; resetCreditSelectedId = ''; resetCreditScope = nextAccountScope; }
    const changedThread = state.threadId !== next.threadId;
    const changedFileContext = fileWorkspaceScope(state) !== fileWorkspaceScope(next);
    if (changedFileContext) resetFileContext();
    setDraftScope(next);
    if(!next.threadId&&!sending&&JSON.stringify(state.providerDefaults?.codex)!==JSON.stringify(next.providerDefaults?.codex)){
      try{if(localStorage.getItem(optionsScope())===null){draftOptions=restoreOptions(draftScope,next);modelKey='';}}catch{}
    }
    state = historySnapshot(next, changedThread); codexClockReceivedAt=performance.now();
    state.models ||= []; state.messages ||= []; state.projects ||= []; state.accounts ||= []; state.workspace ||= {}; state.account ||= {}; state.rateLimits ||= {}; 
    const logged = C.isLoggedIn(state.account), selected = state.workspace.selected;
    const name = selected ? state.workspace.name : t('General chat');
    $('project-label').textContent = workspaceFolderLabel(); $('context-folder').textContent = workspaceFolderLabel(); $('header-project').textContent = name;
    $('header-title').textContent = (state.sessions || []).find(s => s.id === state.threadId)?.title || t('New chat');
    $('welcome').hidden = state.messages.length > 0; $('onboarding').hidden = !accountNeedsLogin(); $('suggestions').hidden = accountNeedsLogin();
    $('logout').hidden = !logged && !accountNeedsLogin(); $('logout').textContent = logged ? t('Sign out') : t('Sign in');
    const generalPrompts = [t('Plan the task and organize the information needed.'),t('Structure the idea and suggest the next steps.'),t('Tell me what you can help with.')];
    document.querySelectorAll('[data-prompt]').forEach((button, i) => { button.dataset.prompt = selected ? [t('Look through the files in this folder and summarize them.'),t('Explore this project and explain how to run it and what could be improved.'),t('Review this project’s changes and look for bugs.')][i] : generalPrompts[i]; if (button.lastChild?.nodeType === Node.TEXT_NODE) button.lastChild.textContent = selected ? [t('Explore folder'),t('Understand project'),t('Review changes')][i] : [t('Plan a task'),t('Organize ideas'),t('See what I can do')][i]; });
    $('login-step').textContent = logged ? '✓' : '1'; $('login-step').classList.toggle('done', logged);
    const folderReady = workspaceFilesAvailable();
    $('folder-step').textContent = folderReady ? '✓' : '2'; $('folder-step').classList.toggle('done', folderReady);
    renderQuota(); renderAccounts(); renderResetCredits(resetCredits);
    $('settings-status').textContent = state.status; $('settings-indicator').textContent = state.ready ? t('Connected') : t('Disconnected'); $('settings-indicator').classList.toggle('online', !!state.ready);
    const pendingDeletes = Number(state.pendingDeletionCount) || 0;
    $('pending-deletions').hidden = pendingDeletes === 0;
    $('pending-deletions').textContent = pendingDeletes ? t(pendingDeletes === 1 ? '1 original chat pending deletion. Use ‘Start / reconnect Codex’ below to retry.' : '{count} original chats pending deletion. Use ‘Start / reconnect Codex’ below to retry.', {count:pendingDeletes}) : '';
    const anyBusy = !!state.busy || !!state.proBusy;
    $('send').hidden = false; $('stop').hidden = !anyBusy; $('activity').hidden = !anyBusy;
    updateComposerExpansion();
    if (changedThread || !anyBusy)
      $('activity-text').textContent = state.proBusy ? t('Pro is responding') : t('Waiting for Codex');
    if (state.proBusy) $('activity-text').textContent = t('Pro is responding');
    updateCodexClock();
    $('terminal-cwd').textContent = state.cwd || '';
    if (state.terminal) renderTerminal(state.terminal);
    $('storage-status').textContent = state.directWorkspace ? t('Run shell commands in the selected folder.') : t('Shell access requires device file permissions. Use file tools for document-provider folders.');
    $('storage-access').textContent = state.allFilesAccess ? t('Device file access settings') : t('Allow device file access');
    renderDevtools();
    renderLinux();
    renderPhone();
    renderDelegation();
    if (changesScope !== reviewScope()) { changesGeneration++; changesScope = reviewScope(); selectedChange = null; resetHunks(); $('change-preview').hidden = true; $('change-restore').disabled = true; $('changes-list').replaceChildren(); if ($('changes-dialog').open) $('changes-status').textContent = t('The conversation or project changed. Please refresh.'); }
    $('changes-turn-diff').textContent = state.turnDiff || t('No task diff recorded in this conversation.');
    if (selectedChange) $('change-restore').disabled = restoringChange || hunkApplying || !selectedChange.data.canRestore || projectWorkBusy() || state.permissions === 'read-only';
    updateHunkControls();
    // Streaming deltas rarely change navigation. Keep DOM nodes and focus intact.
    const navKey = JSON.stringify([state.projects,state.sessions,state.threadId,state.workspace,projectWorkBusy(),L.language()]);
    if (navKey !== sidebarKey) renderProjects();
    if ($('project-actions-dialog')?.open) $('project-actions').querySelectorAll('button').forEach(button => { button.disabled = button.projectBlocked(); });
    if ($('project-link-dialog')?.open) $('project-link-choices').querySelectorAll('button').forEach(button => { button.disabled = projectWorkBusy() || projectLinkPending; });
    if (navKey !== sidebarKey) {
      sidebarKey = navKey;
      $('sessions').replaceChildren();
      const projectWorkspaceKeys = new Set((state.projects || []).flatMap(projectKeys));
      const sessionWorkspaceKey = session => session.workspaceKey || (typeof session.workspace === 'string' ? session.workspace : '');
      for (const session of (state.sessions || []).filter(session => !projectWorkspaceKeys.has(sessionWorkspaceKey(session)))) $('sessions').append(sessionRow(session));
      if (!state.sessions?.length) $('sessions').append(node('p', t('Your conversations will appear here.'), 'sidebar-empty'));
    }
    const key = JSON.stringify(state.models);
    if (key !== modelKey) {
      modelKey = key; const value = draftOptions.model || $('model').value, choices = state.models.filter(m => (m.model || m.id) !== LEGACY_PRO_MODEL);
      $('model').replaceChildren(); for (const m of choices) $('model').add(new Option(m.displayName || m.model || m.id, m.model || m.id));
      if (!choices.length) $('model').add(new Option(t('Load model list'), ''));
      const savedMissing = draftOptions.model && value !== LEGACY_PRO_MODEL && !choices.some(m => (m.model || m.id) === value);
      if (savedMissing) $('model').add(new Option(value + ' · ' + t('Check model list'), value));
      $('model').value = savedMissing || choices.some(m => (m.model || m.id) === value) ? value : ((choices.find(m => m.isDefault)?.model || choices.find(m => m.isDefault)?.id) || choices[0]?.model || choices[0]?.id || '');
      efforts(); if (draftOptions.effort && [...$('effort').options].some(o => o.value === draftOptions.effort)) $('effort').value = draftOptions.effort;
    }
    syncPermissionControls(state.permissions, anyBusy);
    syncApprovalControl(anyBusy);
    renderModelList();
    if (changedThread) { following = true; $('event-log').replaceChildren(); $('messages').replaceChildren(); }
    updateSend(); optionsSummary(); drawUpdates(updateState);
    drawMessages();
    agentUi?.render();renderProviderSettings();
    $('prompt').placeholder = agentUi?.grouped() ? t('Send to everyone · @ to call one') : t('Ask Codex');
    ensemble?.render();
    // A request can arrive while another conversation is visible. Once the
    // selected session is restored, show only that session's pending request.
    nextRequest();
    if (logged && $('login-dialog').open) { login = null; close('login-dialog'); }
    if (changedFileContext && !$('file-panel').hidden) listFiles().catch(error => toast(error.message));
  }
  function logEvent(title, data) {
    const detail = node('details', null, 'event-card'); detail.append(node('summary', title), node('pre', typeof data === 'string' ? data : JSON.stringify(data, null, 2), 'console'));
    $('event-log').append(detail);
    while ($('event-log').children.length > 150) $('event-log').firstChild.remove();
  }
  async function startLogin(add = false) {
    if (C.isLoggedIn(state.account) && !add) return openAccountSettings();
    if (!add && !accountNeedsLogin()) return openAccountSettings();
    show('login-dialog'); $('device-code').textContent = t('Preparing connection'); $('open-login').disabled = true;
    $('login-help').textContent=t('Return to Ensemble after signing in.');
    let result;
    try{result=await call(add ? 'auth.add' : 'auth.login');}
    catch(e){$('device-code').textContent=t('Sign-in unavailable');$('login-help').textContent=e.message+' '+t('Close and try again.');return;}
    if(!$('login-dialog').open){
      if(result?.loginId)call('auth.cancel',{loginId:result.loginId}).catch(()=>{});
      return;
    }
    login=result;
    if (!C.safeLoginUrl(login?.verificationUrl) || typeof login.userCode !== 'string' || !login.userCode.trim()) {
      call('reports.invalidLoginResponse').catch(() => {});
      $('device-code').textContent=t('Try again');$('login-help').textContent=t('Could not verify the sign-in link. Close and try again.');return;
    }
    $('device-code').textContent = login.userCode; $('open-login').disabled = false;
  }
  function fileWorkspaceScope(snapshot = state) {
    return JSON.stringify([accountScope(snapshot.account), snapshot.workspace?.key || '', !!snapshot.workspace?.selected, snapshot.workspace?.available !== false, snapshot.cwd || '']);
  }
  function fileContext() { return {scope:fileWorkspaceScope(), workspaceKey:state.workspace?.key || '', generation:fileContextGeneration}; }
  function sameFileContext(context) { return !!context && context.scope === fileWorkspaceScope() && context.generation === fileContextGeneration; }
  function requireFileContext(context) { if (!sameFileContext(context)) throw new Error(t('The project changed. Open it again.')); }
  function fileDraftKey(context, path) { return JSON.stringify([context.scope, path]); }
  function rememberFileDraft() {
    if (!openedFile) return;
    const key = fileDraftKey(openedFile.context, openedFile.path);
    if ($('editor').value !== openedFile.content) fileDrafts.set(key, {content:$('editor').value, originalContent:openedFile.content, sha256:openedFile.sha256});
    else fileDrafts.delete(key);
  }
  function relocateFileDraft(context, source, destination) {
    if (source === destination) return;
    const relocated = [];
    for (const [key, draft] of fileDrafts) {
      const [scope, path] = JSON.parse(key);
      if (scope === context.scope && (path === source || path.startsWith(source + '/')))
        relocated.push({previousKey:key, nextKey:fileDraftKey(context, destination + path.slice(source.length)), draft});
    }
    // Snapshot first so a directory move cannot remap its own newly written keys.
    for (const entry of relocated) fileDrafts.delete(entry.previousKey);
    for (const entry of relocated) fileDrafts.set(entry.nextKey, entry.draft);
  }
  function resetFileContext() {
    rememberFileDraft(); fileContextGeneration++; fileSeq++; fileReadSeq++;
    clearTimeout(searchTimer); folder = ''; $('file-query').value = '';
    $('breadcrumbs').textContent = ''; $('file-up').disabled = true; $('file-list').replaceChildren();
    openedFile = null; $('editor').value = ''; $('editor-title').textContent = t('Files');
    if ($('editor-dialog').open) close('editor-dialog');
    if ($('file-actions-dialog').open) close('file-actions-dialog');
    if (fileInputContext && $('input-dialog').open) close('input-dialog');
  }
  async function fileInput(context, title, description, value = '') {
    requireFileContext(context); fileInputContext = context;
    try { const result = await input(title, description, value); requireFileContext(context); return result; }
    finally { if (fileInputContext === context) fileInputContext = null; }
  }
  async function pickFolder(projectKey = '') { if (projectWorkBusy()) return; const result = await call('files.pick', projectKey ? {projectKey} : {}); if (!result.cancelled) { folder = ''; $('file-query').value = ''; if (!$('file-panel').hidden) await listFiles(); } }
  async function listFiles(query = '') {
    const context = fileContext(), requestedFolder = folder, version = ++fileSeq;
    if (!workspaceFilesAvailable()) { $('file-list').replaceChildren(button(t('Choose work folder'), pickFolder)); return; }
    $('file-list').replaceChildren(node('p', t('Loading…'), 'empty-note'));
    const result = await call(query ? 'files.search' : 'files.list', {workspaceKey:context.workspaceKey, ...(query ? {query} : {path:requestedFolder})});
    if (version !== fileSeq || !sameFileContext(context)) return;
    $('breadcrumbs').textContent = query ? t('Search: ') + query : workspaceFolderLabel() + (requestedFolder ? ' / ' + requestedFolder : '');
    $('file-up').disabled = !requestedFolder || !!query; $('file-list').replaceChildren();
    for (const entry of result.entries || []) {
      const row = node('div', null, 'file-entry');
      const b = button('', async () => { requireFileContext(context); if (entry.directory) { folder = entry.path; $('file-query').value = ''; await listFiles(); } else await openFile(entry.path, context); }, 'file-row');
      b.append(icon(entry.directory ? 'folder' : 'file'), node('span', entry.name), node('small', entry.directory ? '' : C.size(entry.size))); row.append(b);
      const menu = button('⋯', () => fileAction(entry, context), 'icon-button'); menu.setAttribute('aria-label', entry.name + t(' actions')); row.append(menu); $('file-list').append(row);
    }
    if (!result.entries?.length) $('file-list').append(node('p', t('No items.'), 'empty-note'));
    if (result.truncated) $('file-list').append(node('p', t('Showing partial search results. Try a more specific name.'), 'empty-note'));
  }
  async function openLocalLink(link,context,thread) {
    requireFileContext(context);
    if(thread!==(state.threadId||''))throw new Error(t('The conversation changed. Send again in the current conversation.'));
    const result=await call('files.resolveLink',{path:link.path,workspaceKey:context.workspaceKey,expectedThreadId:thread});
    requireFileContext(context);
    if(thread!==(state.threadId||''))return;
    if(result.directory){
      setFilePanelOpen(true);sidebar(false);folder=result.path;$('file-query').value='';await listFiles();return;
    }
    if(ensemble&&!link.line&&/\.(pdf|xlsx|csv|tsv|markdown|md|png|webp|jpe?g|gif|bmp)$/i.test(result.path))return ensemble.preview(result.path);
    await openFile(result.path,context);
    if(link.line&&thread===(state.threadId||'')&&sameFileContext(context)&&openedFile?.path===result.path&&$('editor-dialog').open){
      const editor=$('editor'),lines=editor.value.split('\n');
      const line=Math.min(link.line,lines.length);
      const offset=lines.slice(0,line-1).reduce((sum,text)=>sum+text.length+1,0);
      editor.focus();editor.setSelectionRange(offset,offset+lines[line-1].length);
      const lineHeight=parseFloat(getComputedStyle(editor).lineHeight)||20;
      editor.scrollTop=Math.max(0,(line-2)*lineHeight);
    }
  }
  async function openFile(path, context = fileContext()) {
    requireFileContext(context); const version = ++fileReadSeq;
    if (/\.(png|jpe?g|webp|gif|bmp|heic|heif|avif)$/i.test(path)) {
      const image = await call('images.read', {path, workspaceKey:context.workspaceKey});
      if (version === fileReadSeq && sameFileContext(context)) previewImage(image);
      return;
    }
    const result = await call('files.read', {path, workspaceKey:context.workspaceKey});
    if (version !== fileReadSeq || !sameFileContext(context)) return;
    rememberFileDraft();
    const draft = fileDrafts.get(fileDraftKey(context, result.path || path));
    openedFile = {...result, context, ...(draft ? {content:draft.originalContent, sha256:draft.sha256} : {})};
    $('editor-title').textContent = openedFile.path; $('editor').value = draft ? draft.content : openedFile.content; show('editor-dialog');
  }
  function input(title, description, value = '') {
    if (inputResolve) inputResolve(null);
    $('input-title').textContent = title; $('input-description').textContent = description; $('input-value').value = value; show('input-dialog'); $('input-value').focus();
    return new Promise(resolve => inputResolve = resolve);
  }
  async function mutate(operation, args, context = fileContext(), applied) {
    requireFileContext(context);
    const result = await call('files.mutate', {operation, arguments:args, workspaceKey:context.workspaceKey});
    if (applied) applied(result);
    requireFileContext(context); toast(t('Applied.'));
    if (!$('file-panel').hidden) {
      try { await listFiles($('file-query').value.trim()); }
      catch (error) { if (sameFileContext(context)) toast(error.message); }
    }
    // A failed panel refresh must not hide a completed move from the editor.
    requireFileContext(context); return result;
  }
  function fileAction(entry, context = fileContext()) {
    requireFileContext(context);
    $('file-actions-title').textContent = entry.name;
    const action = (label, fn, cls) => button(label, async () => { close('file-actions-dialog'); await fn(); }, cls);
    $('file-actions').replaceChildren(
      action(t('Rename'), async () => { const name = await fileInput(context, t('Rename'), t('New name'), entry.name); if (name) await mutate('mobile_rename', {path:entry.path, name}, context, result => relocateFileDraft(context, entry.path, result.path || C.join(C.parent(entry.path), name))); }),
      action(t('Move'), async () => { const destination = await fileInput(context, t('Move'), t('Destination folder relative to the workspace (leave empty for root)')); if (destination !== null) await mutate('mobile_move', {path:entry.path, destination}, context, result => relocateFileDraft(context, entry.path, result.path || C.join(destination, C.basename(entry.path)))); }),
      action(t('Remove'), () => mutate('mobile_delete', {path:entry.path}, context), 'secondary-button danger')
    );
    show('file-actions-dialog');
  }
  function currentEditor() {
    if (!openedFile) throw new Error(t('Cannot read the file.'));
    requireFileContext(openedFile.context); return openedFile;
  }
  async function saveEditor() {
    const file = currentEditor(), content = $('editor').value;
    const result = await mutate('mobile_write', {path:file.path, expectedSha256:file.sha256, content}, file.context);
    if (openedFile !== file) return;
    const saved = await call('files.read', {path:result.path || file.path, workspaceKey:file.context.workspaceKey});
    if (openedFile !== file || !sameFileContext(file.context)) return;
    openedFile = {...saved, context:file.context}; rememberFileDraft();
  }
  async function relocateEditor(operation) {
    const file = currentEditor();
    const value = await fileInput(file.context, t(operation === 'mobile_rename' ? 'Rename' : 'Move'), t(operation === 'mobile_rename' ? 'New file name' : 'Destination folder path (leave empty for root)'), operation === 'mobile_rename' ? C.basename(file.path) : '');
    if (value === null || (operation === 'mobile_rename' && !value)) return;
    if (openedFile !== file) return;
    const args = operation === 'mobile_rename' ? {path:file.path, name:value} : {path:file.path, destination:value};
    await mutate(operation, args, file.context, result => {
      const requestedPath = C.join(operation === 'mobile_rename' ? C.parent(file.path) : value, operation === 'mobile_rename' ? value : C.basename(file.path));
      const path = result.path || requestedPath;
      relocateFileDraft(file.context, file.path, path);
      // Record the successful relocation before refreshing. If the user has
      // switched projects, only migrate that project's draft; never paint it here.
      if (openedFile !== file || !sameFileContext(file.context)) return;
      openedFile = {...file, path}; $('editor-title').textContent = path; rememberFileDraft();
    });
  }
  async function loadInstructions() {
    if (instructionsSaving) return;
    if (instructionsLoaded && $('instructions-editor').value !== instructionsOriginal && !confirm(t('Reload instructions and discard unsaved changes?'))) return;
    $('instructions-status').textContent = t('Loading instructions…');
    $('instructions-editor').disabled = true; $('instructions-save').disabled = true;
    try {
      const result = await call('instructions.read');
      instructionsOriginal = result.content || ''; $('instructions-editor').value = instructionsOriginal;
      instructionsLoaded = true; $('instructions-path').textContent = t('Saved at: ') + (result.activePath || result.path || '.codex/AGENTS.md');
      $('instructions-status').textContent = result.notice || t('You can edit the saved instructions.');
    } catch (error) { $('instructions-status').textContent = t('Could not load instructions. ') + error.message; }
    finally { $('instructions-editor').disabled = !instructionsLoaded; $('instructions-save').disabled = !instructionsLoaded; }
  }
  async function saveInstructions() {
    if (!instructionsLoaded || instructionsSaving) return;
    const content = $('instructions-editor').value; instructionsSaving = true;
    $('instructions-save').disabled = true; $('instructions-status').textContent = t('Saving…');
    try {
      const result = await call('instructions.save', {content});
      instructionsOriginal = typeof result.content === 'string' ? result.content : content;
      if ($('instructions-editor').value === content) $('instructions-editor').value = instructionsOriginal;
      if (result.activePath || result.path) $('instructions-path').textContent = t('Saved at: ') + (result.activePath || result.path);
      $('instructions-status').textContent = t('Saved. Applies from the next request.') + (result.notice ? ' ' + result.notice : '');
    } catch (error) { $('instructions-status').textContent = t('Could not save. Your changes are still here. ') + error.message; }
    finally { instructionsSaving = false; $('instructions-save').disabled = false; }
  }
  async function config() { const result = await call('config.read'); configOriginal = result.content; $('config-editor').value = result.content; show('config-dialog'); }
  let changesGeneration = 0, changesScope = '', selectedChange = null, restoringChange = false;
  let hunkGeneration=0,hunkApplying=false,hunkKind='unstaged';
  function resetHunks(visible=false){
    hunkGeneration++;
    $('change-hunks').hidden=!visible;
    $('hunk-list').replaceChildren();
    $('hunk-status').textContent='';
    $('hunk-unstaged').setAttribute('aria-pressed','false');
    $('hunk-staged').setAttribute('aria-pressed','false');
  }
  function updateHunkControls(){
    const blocked=hunkApplying||restoringChange||projectWorkBusy()||state.permissions==='read-only'||!!state.terminal?.running;
    $('hunk-list').querySelectorAll('[data-hunk-action]').forEach(b=>{b.disabled=blocked;});
  }
  async function applyHunk(selection,row,kind,action){
    if(hunkApplying||restoringChange||projectWorkBusy()||state.permissions==='read-only'||selectedChange!==selection)return;
    const scope=reviewScope(),label=t({stage:'Stage hunk',unstage:'Unstage hunk',revert:'Revert hunk'}[action]);
    if(!confirm(selection.data.path+'\n'+label+'?'))return;
    if(scope!==reviewScope()||selection!==selectedChange)return;
    hunkApplying=true;updateHunkControls();
    try{
      await call('changes.hunk.apply',{workspaceKey:selection.workspaceKey,token:row.token,action});
      toast(t('Applied to selected hunk.'));
      if(scope===reviewScope()&&selectedChange===selection){
        hunkApplying=false; await previewChange('git',selection.data.path);
        if(selectedChange?.kind==='git'&&selectedChange.data.path===selection.data.path)await loadHunks(kind);
      }
      if(scope===reviewScope()&&!$('file-panel').hidden)await listFiles();
    }catch(error){
      if(scope===reviewScope()&&selectedChange===selection){$('hunk-status').textContent=error.message;$('hunk-list').replaceChildren();}
      else toast(error.message);
    }finally{hunkApplying=false;updateHunkControls();}
  }
  async function loadHunks(kind){
    const selection=selectedChange;if(selection?.kind!=='git'||hunkApplying)return;
    const generation=++hunkGeneration,scope=reviewScope();hunkKind=kind;
    $('hunk-unstaged').setAttribute('aria-pressed',String(kind==='unstaged'));
    $('hunk-staged').setAttribute('aria-pressed',String(kind==='staged'));
    $('hunk-list').replaceChildren();$('hunk-status').textContent=t('Loading…');
    try{
      const result=await call('changes.hunks',{workspaceKey:selection.workspaceKey,path:selection.data.path,kind});
      if(generation!==hunkGeneration||scope!==reviewScope()||selection!==selectedChange)return;
      $('hunk-status').textContent=result.note||(!result.hunks?.length?t('No hunks.'):t('Applies to the selected hunk only.'));
      for(const row of result.hunks||[]){
        const item=node('section',null,'git-hunk'),code=node('pre',row.text,'change-diff'),actions=node('div',null,'git-hunk-actions');
        for(const action of kind==='staged'?['unstage']:row.canRevert?['stage','revert']:['stage']){
          const b=button(t({stage:'Stage hunk',unstage:'Unstage hunk',revert:'Revert hunk'}[action]),()=>applyHunk(selection,row,kind,action),action==='revert'?'secondary-button subtle-danger':'secondary-button');
          b.dataset.hunkAction=action;actions.append(b);
        }
        item.append(code,actions);$('hunk-list').append(item);
      }
      updateHunkControls();
    }catch(error){if(generation===hunkGeneration&&scope===reviewScope())$('hunk-status').textContent=error.message;}
  }
  const reviewScope = () => fileWorkspaceScope() + '\0' + (state.threadId || '');
  const reviewArgs = extra => ({workspaceKey:state.workspace?.key || '', ...extra});
  function commentOnDiffLine(selection,line,scope){
    const number=line.kind==='+'?line.newLine:line.oldLine;
    const where=selection.data.path+' · '+line.kind+number;
    return input(t('Comment on changed line'),where).then(note=>{
      if(note===null||!note.trim())return;
      if(selectedChange!==selection||scope!==reviewScope())throw new Error(t('Reopen the changes view.'));
      const block=where+'\n'+line.kind+' '+String(line.text||'').slice(0,500)+'\n'+note.trim();
      const prompt=$('prompt');
      prompt.value=[prompt.value,block].filter(Boolean).join('\n\n');
      close('changes-dialog');saveDraft();sizeComposer();prompt.focus();
    });
  }
  function showFileDiff(before, after) {
    const diff=C.fileDiff(before,after),box=$('change-diff');box.replaceChildren();
    if(diff.identical){box.textContent=t('No content differences.');return;}
    for(const hunk of diff.hunks){
      box.append(node('span',`@@ -${hunk.oldStart},${hunk.oldCount} +${hunk.newStart},${hunk.newCount} @@\n`,'diff-context'));
      for(const line of hunk.lines){
        if(line.kind==='omitted'){box.append(node('span',`… ${line.count} …\n`,'diff-context'));continue;}
        const oldNumber=line.kind==='+'?'':String(line.oldLine),newNumber=line.kind==='-'?'':String(line.newLine);
        if (selectedChange?.kind === 'git' && (line.kind === '+' || line.kind === '-')) {
          const selection=selectedChange,scope=reviewScope();
          const note=button('+',()=>commentOnDiffLine(selection,line,scope),'diff-note-button');
          note.setAttribute('aria-label',t('Comment on changed line')+' '+line.kind+(line.kind==='+'?line.newLine:line.oldLine));
          box.append(note);
        }
        box.append(node('span',oldNumber.padStart(5)+' '+newNumber.padStart(5)+' '+line.kind+' '+line.text+'\n',line.kind==='-'?'diff-removed':line.kind==='+'?'diff-added':'diff-context'));
        if(line.noNewline)box.append(node('span',t('\\ No newline at end of file')+'\n','diff-context'));
      }
    }
    if(diff.approximate)box.append(node('span',t('Large changed sections are shown in a compact comparison. Also review changes outside the displayed context.')+'\n','diff-context'));
    if(diff.truncated)box.append(node('span',t('… Some changes were omitted. View the complete content in the file explorer.')+'\n','diff-context'));
  }
  async function previewChange(kind, value) {
    const generation=++changesGeneration, scope=reviewScope(), args=reviewArgs(kind==='git'?{path:value}:{id:value});
    selectedChange=null; resetHunks(); $('change-restore').disabled=true; $('changes-status').textContent=t('Checking file content…');
    const action=kind==='git'?'changes.preview':kind==='backup'?'changes.backupPreview':'recovery.preview';
    try {
      const data=await call(action,args); if(generation!==changesGeneration || scope!==reviewScope())return;
      selectedChange={kind,data,workspaceKey:args.workspaceKey}; resetHunks(kind==='git');
      $('change-path').textContent=data.path; $('change-note').textContent=data.note || '';
      if (data.previewLimited) $('change-diff').textContent = t('This file cannot be displayed fully as text.\nBefore: ') + data.before + '\nSHA-256: ' + data.beforeSha256 + t('\nCurrent: ') + data.after + '\nSHA-256: ' + data.afterSha256;
      else showFileDiff(data.before,data.after);
      $('change-preview').hidden=false;
      $('change-restore').textContent=data.actionLabel || t('Restore'); $('change-restore').disabled=!data.canRestore || state.busy || state.permissions==='read-only';
      $('changes-status').textContent=(data.beforeExists===false?t('No previous file · '):'')+(data.afterExists===false?t('No current file'):'');
    } catch(error) { if(generation===changesGeneration) $('changes-status').textContent=error.message; }
  }
  async function loadChanges(history=false) {
    const generation=++changesGeneration, scope=reviewScope(), args=reviewArgs({}); changesScope=scope;
    selectedChange=null; resetHunks(); $('change-preview').hidden=true; $('change-restore').disabled=true;
    show('changes-dialog'); sidebar(false); $('changes-list').replaceChildren(); $('changes-status').textContent=t('Loading…');
    try {
      const result=await call(history?'changes.history':'changes.list',args);
      if(generation!==changesGeneration || scope!==reviewScope())return;
      $('changes-status').textContent=result.note || (history?t('A copy from just before restoration. Files changed afterwards will not be overwritten automatically.'):'');
      for(const entry of result.entries || []) {
        const row=node('div',null,'recovery-item'), desc=node('div'); desc.append(node('strong',entry.path),node('small',history?new Date(entry.timestamp).toLocaleString(L.language()):entry.status));
        row.append(desc,button(t('Compare'),()=>previewChange(history?'backup':'git',history?entry.id:entry.path))); $('changes-list').append(row);
      }
      if(!result.entries?.length) $('changes-list').append(node('p',history?t('No restoration copies.'):t('No Git changes.'),'empty-note'));
    } catch(error) { if(generation===changesGeneration) $('changes-status').textContent=error.message+t(' Check document-provider files in recovery copies.'); }
  }
  async function restoreChange() {
    const selected=selectedChange; if(!selected || !selected.data.canRestore || restoringChange || hunkApplying || projectWorkBusy())return;
    if(selected.workspaceKey!==(state.workspace?.key || ''))throw new Error(t('The project changed.'));
    if(!confirm(selected.data.path+'\n'+(selected.data.actionLabel || t('Restore'))+t('?')))return;
    restoringChange=true; $('change-restore').disabled=true;
    try {
      const args={workspaceKey:selected.workspaceKey};
      if(selected.kind==='saf')args.id=selected.data.id;else args.token=selected.data.token;
      await call(selected.kind==='saf'?'recovery.restore':'changes.restore',args);
      toast(t('File content restored.'));
      if(selected.workspaceKey===(state.workspace?.key || '')) { if(selected.kind==='saf'){close('changes-dialog');await recovery();}else await loadChanges(); if(!$('file-panel').hidden)await listFiles(); }
    } finally { restoringChange=false; if(selectedChange===selected)$('change-restore').disabled=false; }
  }
  async function recovery() {
    show('recovery-dialog'); const {entries} = await call('recovery.list'); $('recovery-list').replaceChildren();
    for (const entry of entries || []) { const row = node('div', null, 'recovery-item'), desc = node('div'); desc.append(node('strong', entry.path), node('small', new Date(entry.timestamp).toLocaleString(L.language()))); row.append(desc, button(t('Compare / restore'), async () => { close('recovery-dialog'); show('changes-dialog'); await previewChange('saf',entry.id); }), button(t('Save elsewhere'), () => call('recovery.export', {id: entry.id, name: C.basename(entry.path)}))); $('recovery-list').append(row); }
    if (!entries?.length) $('recovery-list').append(node('p', t('No saved recovery copies.'), 'empty-note'));
  }
  let toolsScope = "", toolsGeneration = 0, toolsTab = 0, toolsQuery = "";
  const currentToolsScope = () => JSON.stringify([state.cwd, state.threadId, state.account]);
  function usageTime(value) {
    if (!Number.isSafeInteger(value) || value <= 0 || value > 8640000000000) return '';
    const date = new Date(value * 1000); if (!Number.isFinite(date.getTime())) return '';
    const options = {month:'short', day:'numeric', hour:'numeric', minute:'2-digit'};
    if (date.getFullYear() !== new Date().getFullYear()) options.year = 'numeric';
    return date.toLocaleString('en-US', options);
  }
  function usageDuration(value) {
    if (value === 10080) return t('Weekly limit');
    if (value === 300) return t('5-hour limit');
    return t('Usage limits');
  }
  function usageRows(result) {
    const buckets = result?.rateLimitsByLimitId && Object.keys(result.rateLimitsByLimitId).length ? Object.entries(result.rateLimitsByLimitId) : [['codex', result?.rateLimits]];
    return buckets.filter(([, value]) => value && (value.primary || value.secondary)).flatMap(([key, value]) => [[t('Default'), value.primary], [t('Secondary'), value.secondary]].filter(([, window]) => window && Number.isFinite(window.usedPercent)).map(([label, window]) => {
      const remaining = Math.max(0, Math.min(100, 100 - window.usedPercent));
      const resetTime = usageTime(window.resetsAt);
      return {resetEpoch:window.resetsAt,label:(value.limitName || value.normalModelSlug || key) + ' · ' + label, used:window.usedPercent, remaining,
        duration:usageDuration(window.windowDurationMins), resetTime, reset:resetTime || t('Reset time unavailable'),
        text:t('Used ') + window.usedPercent + t('% · remaining ') + remaining + '% · ' + usageDuration(window.windowDurationMins) + t(' · resets ') + (resetTime || t('Reset time unavailable'))};
    }));
  }
  function quotaRing(remaining, label, large = false) {
    const ring = node('span', null, 'quota-ring'); ring.style.setProperty('--remaining', String(remaining)); ring.setAttribute('role','img'); ring.setAttribute('aria-label', label);
    ring.append(node('span', large ? Math.round(remaining) + '%' : '')); return ring;
  }
  function renderQuota() {
    const logged = C.isLoggedIn(state.account), rows = usageRows(state.rateLimits), row = rows[0];
    const ring = $('quota-ring'), value = $('quota-ring-value'), percent = $('quota-percent'), caption = $('quota-caption');
    if (!logged) {
      // Saved display metadata is not authentication. Only signed_out invites login.
      const saved = (state.accounts || []).find(profile => profile.active);
      ring.style.setProperty('--remaining','0'); ring.setAttribute('aria-label',t('Usage limit unavailable')); value.textContent='';
      percent.textContent = accountNeedsLogin() ? t('Connect account') : (saved?.email || 'Codex');
      caption.textContent = accountNeedsLogin() ? t('Sign in with ChatGPT') : (saved?.planType || t('Account settings')); return;
    }
    if (!row) {
      ring.style.setProperty('--remaining','0'); ring.setAttribute('aria-label',t('Usage limit unavailable')); value.textContent=''; percent.textContent='–%'; caption.textContent=state.account.email || state.account.planType || t('Usage not checked'); return;
    }
    const remaining = Math.round(row.remaining);
    ring.style.setProperty('--remaining',String(remaining)); ring.setAttribute('aria-label',t('Remaining ') + remaining + '%'); value.textContent='';
    percent.textContent=remaining + '%'; caption.textContent=row.resetTime ? t('Resets {time}', {time:row.resetTime}) : t('Reset time unavailable');
  }
  /** One usage limit as a ring gauge; shared by Codex and the invited agents' accounts. */
  function usageGauge(row) {
    const card = node('div', null, 'usage-gauge'), copy = node('span', null, 'usage-gauge-copy');
    const reset = row.resetTime ? t('Resets {time}', {time:row.resetTime}) : row.reset;
    copy.append(node('strong', row.label), node('small', reset + '\n' + t('Remaining ') + Math.round(row.remaining) + '% · ' + row.duration));
    card.append(quotaRing(row.remaining, row.label + ' ' + t('Remaining ') + Math.round(row.remaining) + '%', true), copy); return card;
  }
  function renderUsage(rows) { $('usage-limits').replaceChildren(...rows.map(usageGauge)); }
  function accountScope(account = state.account) { return JSON.stringify(account || {}); }
  function resetResetCreditRequest(scope = accountScope()) {
    if (resetCreditScope !== scope) { resetCreditScope = scope; resetCreditIdempotencyKey = ''; resetCreditSelectedId = ''; }
  }
  function earliestResetCredit(data) {
    const count = data?.availableCount, credits = data?.credits;
    // The server can omit or cap details. In that case no client-side choice
    // can guarantee that a hidden credit does not expire sooner.
    if (!Number.isInteger(count) || count <= 0 || !Array.isArray(credits)) return null;
    const available = credits.filter(credit => credit?.status === 'available' && credit.resetType === 'codexRateLimits');
    if (available.length !== count || available.some(credit =>
      typeof credit.id !== 'string' || !credit.id ||
      !Object.prototype.hasOwnProperty.call(credit, 'expiresAt') ||
      (credit.expiresAt !== null && !Number.isSafeInteger(credit.expiresAt)))) return null;
    return available.slice().sort((a, b) =>
      (a.expiresAt ?? Infinity) - (b.expiresAt ?? Infinity) ||
      (a.grantedAt ?? Infinity) - (b.grantedAt ?? Infinity) || a.id.localeCompare(b.id))[0];
  }
  function renderResetCredits(data = resetCredits, status = '') {
    const target = $('reset-credits'); if (!target) return;
    target.replaceChildren(); target.hidden = !C.isLoggedIn(state.account);
    if (target.hidden) return;
    const available = Number.isInteger(data?.availableCount) && data.availableCount >= 0 ? data.availableCount : null;
    const head = node('div', null, 'reset-credits-head'), copy = node('span', null, 'reset-credits-copy');
    const title = node('strong', t('Rate-limit reset credits')); title.id = 'reset-credits-title';
    const choice = earliestResetCredit(data), canRetry = !!(resetCreditIdempotencyKey && resetCreditSelectedId);
    copy.append(title, node('small', available === null ? t('Reset credit information is unavailable.') : (available ? t('{count} available', {count:available}) : t('No reset credits are available.'))));
    if (available > 0 && !choice && !canRetry) copy.append(node('small', t('Cannot use a credit until all expiry dates are available.')));
    else if (choice?.expiresAt != null && !canRetry) copy.append(node('small', t('Expires first: ') + (usageTime(choice.expiresAt) || t('Unknown'))));
    head.append(copy);
    if (available > 0) {
      const use = button(t('Use one'), consumeResetCredit, 'secondary-button'); use.id = 'reset-credit-use'; use.disabled = resetCreditBusy || (!choice && !canRetry); head.append(use);
    }
    target.append(head);
    if (status) { const message = node('p', status.text || status, 'reset-credits-status' + (status.error ? ' error' : '')); message.id = 'reset-credits-status'; message.setAttribute('role','status'); target.append(message); }
  }
  async function consumeResetCredit() {
    if (resetCreditBusy || !Number.isInteger(resetCredits?.availableCount) || resetCredits.availableCount <= 0 || !C.isLoggedIn(state.account)) return;
    const choice = earliestResetCredit(resetCredits);
    if (!choice && !resetCreditSelectedId) return;
    if (!confirm(t('Use one rate-limit reset credit?'))) return;
    const scope = accountScope(); resetResetCreditRequest(scope); resetCreditBusy = true; renderResetCredits(resetCredits, {text:t('Using reset credit…')});
    if (!resetCreditIdempotencyKey) {
      resetCreditIdempotencyKey = (crypto.randomUUID ? crypto.randomUUID() : `${Date.now()}-${Math.random().toString(36).slice(2)}`);
      resetCreditSelectedId = choice.id;
    }
    const key = resetCreditIdempotencyKey, creditId = resetCreditSelectedId, generation = usageGeneration;
    try {
      const params = {idempotencyKey:key, creditId};
      const result = await rpc('account/rateLimitResetCredit/consume', params);
      if (generation !== usageGeneration || scope !== accountScope()) return;
      const outcome = result?.outcome || result?.status;
      if (!['reset','alreadyRedeemed','noCredit','nothingToReset'].includes(outcome)) throw new Error(t('Could not confirm the reset credit result.'));
      resetCreditIdempotencyKey = ''; resetCreditSelectedId = '';
      const message = ['reset','alreadyRedeemed'].includes(outcome) ? t('Rate limit reset.') : outcome === 'noCredit' ? t('No reset credits are available.') : t('There is no rate limit to reset right now.');
      if (['reset','alreadyRedeemed','noCredit'].includes(outcome)) resetCredits = null;
      resetCreditBusy = false; renderResetCredits(resetCredits, {text:message});
      if (['reset','noCredit','nothingToReset','alreadyRedeemed'].includes(outcome)) {
        await loadUsage();
        if (scope === accountScope()) renderResetCredits(resetCredits, {text:message});
      }
    } catch (error) {
      if (generation === usageGeneration && scope === accountScope()) { resetCreditBusy = false; renderResetCredits(resetCredits, {text:t('Could not use the reset credit. Try again.'), error:true}); }
    }
    finally { if (generation === usageGeneration && scope === accountScope()) resetCreditBusy = false; }
  }
  function renderAccounts() {
    const target = $('accounts-list'); if (!target) return; target.replaceChildren();
    const statusText = accountActionStatus.text || state.authError || '';
    const status = node('p', statusText, 'muted account-action-status' + (accountActionStatus.error || state.authError ? ' error' : ''));
    status.id = 'accounts-status'; status.setAttribute('role', 'status'); status.setAttribute('aria-live', 'polite'); status.hidden = !statusText; target.append(status);
    const profiles = Array.isArray(state.accounts) ? state.accounts : [];
    for (const profile of profiles) {
      const row = node('div', null, 'account-profile' + (profile.active ? ' active' : ''));
      const mark = node('span', profile.active ? '✓' : (profile.email || 'C').charAt(0).toUpperCase(), 'account-profile-mark');
      const copy = node('span', null, 'account-profile-copy'); copy.append(node('strong', profile.email || profile.label || t('ChatGPT account')), node('small', profile.needsLogin ? t('Sign-in is required again') : (profile.planType || (profile.active ? t('Currently active') : t('Saved account')))));
      const actions = node('span', null, 'account-profile-actions');
      if (profile.needsLogin) actions.append(button(t('Sign in again'), () => startLogin(true), 'secondary-button'));
      else if (profile.active) actions.append(node('span', t('Active'), 'status-pill online'));
      else {
        actions.append(button(t('Switch'), async () => {
          accountActionStatus = {text:t('Switching account…'), error:false}; renderAccounts();
          try {
            const result = await call('auth.switch', {key:profile.key});
            if (result && Array.isArray(result.accounts)) { state = result; render(result); }
            const active = (state.accounts || []).find(value => value.active) || profile;
            accountActionStatus = {text:t('Account switched.') + (active.email ? ' · ' + active.email : ''), error:false}; renderAccounts();
          } catch (error) {
            // The settings dialog is a top-layer modal; the global toast is
            // hidden behind it. Refresh the authoritative state first so a
            // revoked target can expose its needsLogin marker inline.
            try { const latest = await call('state'); if (latest) { state = latest; render(latest); } } catch (_) {}
            accountActionStatus = {text:t('Could not switch accounts. ') + (error?.message || t('Something went wrong.')), error:true}; renderAccounts();
          }
        }, 'secondary-button'));
        actions.append(button(t('Remove'), async () => { if (!confirm((profile.email || profile.label) + '\n' + t('Remove this saved account from the device?'))) return; await call('auth.remove',{key:profile.key}); }, 'secondary-button subtle-danger'));
      }
      row.append(mark,copy,actions); target.append(row);
    }
    if (!profiles.length) target.append(node('p',t('No saved accounts.'),'empty-note'));
  }
  let providerSettingsSignature='', peerInstructionRevision='', peerInstructionOriginal='', peerInstructionProvider='claude', peerInstructionLoaded=false, peerInstructionBusy=false;
  function providerCatalog(id){
    if(id==='codex')return (state.models||[]).filter(m=>!m.hidden&&(m.model||m.id)!==LEGACY_PRO_MODEL).map(m=>({id:m.model||m.id,label:m.displayName||m.model||m.id,efforts:(m.supportedReasoningEfforts||[]).map(e=>e.reasoningEffort),fast:[...(m.serviceTiers||[]),...(m.additionalSpeedTiers||[])].some(x=>['fast','priority'].includes(typeof x==='string'?x:x.id))}));
    if(id==='local')return (state.localModels||[]).map(m=>({id:m.key,label:m.label+' · '+m.model,efforts:[]}));
    return (state.agentProviders||[]).find(p=>p.id===id)?.models||[];
  }
  function settingsField(label,control){const field=node('label',null,'option-field');field.append(node('span',label),control);return field;}
  function makeSelect(choices,value){
    const select=node('select');
    for(const choice of choices)select.add(new Option(choice.label,choice.id));
    if(value&&!choices.some(x=>x.id===value))select.add(new Option(value+' · '+t('Check model list'),value));
    select.value=value||'';return select;
  }
  function renderProviderSettings(){
    const host=$('provider-defaults-list'),panel=host.closest('[data-settings-panel]');
    if(panel.hidden)return;
    const key=JSON.stringify([state.providerDefaults,state.localModels,state.models,state.agentProviders,L.language()]);
    if(key!==providerSettingsSignature){
      providerSettingsSignature=key;host.replaceChildren();
      for(const [id,title] of [['codex','Codex'],['claude','Claude Code'],['agy','Gemini / Antigravity'],['local','Local']]){
        const pref=state.providerDefaults?.[id]||{},card=node('section',null,'devtools-card provider-default-card');
        card.dataset.provider=id;card.append(node('strong',title));
        const name=node('input');name.type='text';name.maxLength=40;name.value=pref.name||({codex:'Codex',claude:'Claude',agy:'Gemini',local:'Local'})[id];
        const alias=node('input');alias.type='text';alias.maxLength=32;alias.value=pref.alias||'';alias.placeholder='my_agent';
        const catalog=providerCatalog(id),model=makeSelect([{id:'',label:t('Automatic')},...catalog.map(m=>({id:m.id,label:m.label||m.id}))],pref.model||'');
        const effort=node('select'),fast=node('input');fast.type='checkbox';fast.checked=pref.fastMode===true;
        function levels(value){
          const chosen=catalog.find(m=>m.id===model.value),items=chosen?.efforts||[];
          effort.replaceChildren(new Option(t('Automatic'),''));
          for(const e of items)effort.add(new Option(e,e));
          if(value&&!items.includes(value))effort.add(new Option(value+' · '+t('Check model list'),value));
          effort.value=value||'';effort.disabled=id==='local'||!items.length;
          fast.disabled=id!=='codex'||!chosen?.fast;
        }
        levels(pref.effort||'');model.onchange=()=>{fast.checked=false;levels('');};
        card.append(settingsField(t('Display name'),name),settingsField(t('Mention alias (optional)'),alias),settingsField(t('Default model'),model));
        if(id!=='local')card.append(settingsField(t('Default effort'),effort));
        if(id==='codex')card.append(settingsField(t('Default Fast mode'),fast));
        const save=button(t('Save defaults'),async()=>{
          await call('settings.provider.save',{provider:id,name:name.value,alias:alias.value,model:model.value,effort:id==='local'?'':effort.value,fastMode:id==='codex'&&fast.checked});
          toast(t('Saved defaults for new chats.'));
        },'secondary-button');
        save.dataset.providerSave=id;card.append(save);host.append(card);
      }
      const rows=$('local-model-list');rows.replaceChildren();
      for(const profile of state.localModels||[]){
        const card=node('div',null,'recovery-item'),desc=node('div');desc.append(node('strong',profile.label),node('small',profile.model+' · '+profile.baseUrl));
        const remove=button(t('Remove'),async()=>{if(confirm(t('Remove this local profile? Existing chats will not switch to another model automatically.')))await call('settings.local.remove',{key:profile.key});});
        remove.dataset.providerSave='local';card.append(desc,remove);rows.append(card);
      }
      if(!rows.childElementCount)rows.append(node('p',t('No local models registered.'),'muted'));
    }
    $('widget-enabled').checked=state.widgetsEnabled!==false;
    const delegation=state.quotaDelegation||{enabled:false,threshold:10};
    const signature=JSON.stringify(delegation);
    if($('quota-delegation-enabled').dataset.saved!==signature){
      $('quota-delegation-enabled').dataset.saved=signature;
      $('quota-delegation-enabled').checked=delegation.enabled===true;
      $('quota-delegation-threshold').value=String(delegation.threshold||10);
    }
    const busy=projectWorkBusy();
    $('quota-delegation-enabled').disabled=busy;
    $('quota-delegation-threshold').disabled=busy;
    $('quota-delegation-save').disabled=busy;
    panel.querySelectorAll('[data-provider-save]').forEach(b=>b.disabled=busy);
    $('widget-enabled').disabled=busy;
  }
  async function loadPeerInstructions(provider=peerInstructionProvider){
    if(peerInstructionBusy)return;
    if(peerInstructionLoaded&&$('peer-instructions-editor').value!==peerInstructionOriginal&&!confirm(t('Reload instructions and discard unsaved changes?'))){$('peer-instructions-provider').value=peerInstructionProvider;return;}
    peerInstructionBusy=true;peerInstructionLoaded=false;peerInstructionProvider=provider;
    const editor=$('peer-instructions-editor');editor.disabled=true;$('peer-instructions-save').disabled=true;
    $('peer-instructions-provider').disabled=true;
    $('peer-instructions-status').textContent=t('Loading instructions…');
    try{const result=await call('instructions.provider.read',{provider});
      peerInstructionRevision=result.revision;peerInstructionOriginal=result.content||'';editor.value=peerInstructionOriginal;peerInstructionLoaded=true;
      $('peer-instructions-path').textContent=result.path||'';$('peer-instructions-status').textContent=t('You can edit the saved instructions.');
    }catch(error){$('peer-instructions-status').textContent=error.message;editor.value='';$('peer-instructions-path').textContent='';}
    finally{peerInstructionBusy=false;$('peer-instructions-provider').disabled=false;editor.disabled=!peerInstructionLoaded;$('peer-instructions-save').disabled=!peerInstructionLoaded;}
  }
  async function savePeerInstructions(){
    if(peerInstructionBusy||!peerInstructionLoaded)return;
    peerInstructionBusy=true;const editor=$('peer-instructions-editor'),content=editor.value;
    $('peer-instructions-save').disabled=true;$('peer-instructions-provider').disabled=true;
    try{const result=await call('instructions.provider.save',{provider:peerInstructionProvider,revision:peerInstructionRevision,content});
      peerInstructionRevision=result.revision;peerInstructionOriginal=result.content||'';$('peer-instructions-status').textContent=t('Saved. Applies from the next request.');
    }catch(error){$('peer-instructions-status').textContent=error.message;}
    finally{peerInstructionBusy=false;$('peer-instructions-provider').disabled=false;$('peer-instructions-save').disabled=false;}
  }
  function selectSettingsTab(name) {
    if (name === 'account') agentUi?.refreshProviders();
    document.querySelectorAll('[data-settings-tab]').forEach(button => {
      const selected = button.dataset.settingsTab === name;
      button.classList.toggle('active', selected);
      if (selected) button.setAttribute('aria-current', 'page');
      else button.removeAttribute('aria-current');
    });
    document.querySelectorAll('[data-settings-panel]').forEach(panel => panel.hidden = panel.dataset.settingsPanel !== name);
    if(name==='ai')renderProviderSettings();
    $('settings-dialog').scrollTop = 0;
    const content = document.querySelector('.settings-content'); if (content) content.scrollTop = 0;
    frame(() => {
      const selected = document.querySelector('.settings-nav button.active'), nav = selected?.parentElement;
      if (!$('settings-dialog').open || !selected || !nav) return;
      const item = selected.getBoundingClientRect(), bounds = nav.getBoundingClientRect();
      if (item.left < bounds.left) nav.scrollLeft -= bounds.left - item.left;
      else if (item.right > bounds.right) nav.scrollLeft += item.right - bounds.right;
    });
  }
  function setFilePanelOpen(open) {
    $('file-panel').hidden = !open;
    $('files-toggle').setAttribute('aria-controls', 'file-panel');
    $('files-toggle').setAttribute('aria-expanded', String(open));
  }
  function openAccountSettings() { selectSettingsTab('account'); show('settings-dialog'); sidebar(false); loadUsage(); }
  async function loadUsage() {
    if (usageLoading || resetCreditBusy) return;
    const status = $('usage-status'), target = $('usage-limits');
    if (accountNeedsLogin()) { status.textContent = t('Sign in to check usage limits.'); target.replaceChildren(); resetCredits = null; renderResetCredits(); return; }
    usageLoading = true; $('usage-refresh').disabled = true; status.textContent = '';
    try {
      let restoredLimits;
      if (!C.isLoggedIn(state.account)) {
        const restored = await call('auth.refresh'); render(restored);
        if (!C.isLoggedIn(state.account)) { status.textContent = t('Sign in to check usage limits.'); return; }
        restoredLimits = restored.rateLimits;
      }
      const scope = accountScope(), generation = ++usageGeneration; resetResetCreditRequest(scope);
      const result = restoredLimits || await rpc('account/rateLimits/read', {}), rows = usageRows(result);
      if (generation !== usageGeneration || accountScope() !== scope) { target.replaceChildren(); status.textContent = t('The account changed. Please check again.'); return; }
      resetCredits = result?.rateLimitResetCredits ?? null; state.rateLimits = result || {}; renderUsage(rows); renderQuota(); renderResetCredits(resetCredits);
      status.textContent = rows.length ? t('Codex usage limits for the current account.') : t('No usage-limit information was provided.');
    } catch (error) { target.replaceChildren(); status.textContent = t('Could not check usage limits. ') + error.message; }
    finally { usageLoading = false; $('usage-refresh').disabled = false; }
  }
  async function loadTools(force = false) {
    show('tools-dialog'); const target = $('tools-list');
    const scope = currentToolsScope(), generation = ++toolsGeneration;
    if (toolsScope !== scope) { toolCache.fill(null); toolsScope = scope; }
    if (!toolCache.some(Boolean)) target.replaceChildren(node('p', t('Loading…'), 'muted'));
    const cwds = state.cwd ? [state.cwd] : [];
    const results = await Promise.allSettled([rpc('plugin/list', {cwds, ...(force ? {forceRefetch:true} : {})}), rpc('skills/list', {cwds, ...(force ? {forceReload:true} : {})}), rpc('mcpServerStatus/list', {limit: 100, ...(state.threadId ? {threadId: state.threadId} : {})})]);
    if (generation !== toolsGeneration || scope !== currentToolsScope()) return;
    target.replaceChildren();
    // Plugins, skills and MCP servers each get a tab; long lists stay searchable instead of one long scroll.
    const titles = [t('Plugins'), t('Skills'), t('MCP servers')], counts = [0, 0, 0];
    const tabs = node('div', null, 'tools-tabs'); tabs.setAttribute('role', 'tablist'); tabs.setAttribute('aria-label', t('Tool types'));
    const search = node('input', null, 'tools-search'); search.type = 'search'; search.placeholder = t('Search names or descriptions'); search.setAttribute('aria-label', t('Search tools')); search.value = toolsQuery;
    const panels = titles.map((title, i) => { const panel = node('section', null, 'tools-panel'); panel.dataset.toolsPanel = String(i); panel.setAttribute('role', 'tabpanel'); panel.setAttribute('aria-label', title); return panel; });
    const empty = node('p', t('No matches.'), 'empty-note tools-no-match'); empty.hidden = true;
    const card = (name, description, parent) => {
      const c = node('div', null, 'tool-card'), main = node('div', null, 'tool-card-main');
      main.append(node('strong', name), node('p', description || '', 'muted')); c.append(main); parent.append(c); return c;
    };
    const actions = (c, ...buttons) => { let row = c.querySelector('.tool-card-actions'); if (!row) { row = node('div', null, 'tool-card-actions'); c.append(row); } row.append(...buttons); return row; };
    const group = (title, parent) => { const g = node('div', null, 'tools-group'); g.append(node('h4', title, 'tools-group-title')); parent.append(g); return g; };
    titles.forEach((title, i) => {
      const panel = panels[i], result = results[i];
      if (result.status === 'fulfilled') toolCache[i] = result.value;
      const data = result.status === 'fulfilled' ? result.value : toolCache[i];
      if (result.status === 'rejected') { card(t('Could not load'), errorText(result.reason) + (data ? t(' Showing the previous list.') : ''), panel).classList.add('tool-card-notice'); if (!data) return; }
      if (i === 0) {
        for (const market of data.marketplaces || []) {
          const parent = group(market.interface?.displayName || market.name, panel);
          for (const plugin of market.plugins || []) {
            counts[0]++;
            const c = card(plugin.interface?.displayName || plugin.name, plugin.interface?.shortDescription || plugin.id, parent);
            if (plugin.installed) c.classList.add(plugin.enabled ? 'is-enabled' : 'is-disabled');
            const params = {pluginName: plugin.name, ...(market.path ? {marketplacePath: market.path} : {remoteMarketplaceName: market.name})};
            actions(c, button(t('Details'), async () => { const detail = await rpc('plugin/read', params); logEvent(t('Plugin: ') + plugin.name, detail.plugin); show('activity-dialog'); }));
            if (plugin.installed) {
              actions(c, button(plugin.enabled ? t('Disable') : t('Enable'), async () => { await rpc('config/value/write', {keyPath: 'plugins.' + JSON.stringify(plugin.id) + '.enabled', value: !plugin.enabled, mergeStrategy: 'replace'}); await loadTools(); }),
                button(t('Remove'), async () => { if (!confirm(plugin.name + t(' — remove this plugin?'))) return; await rpc('plugin/uninstall', {pluginId: plugin.id}); await loadTools(); }, 'secondary-button subtle-danger'));
            } else actions(c, button(t('Install'), async () => {
              const detail = await rpc('plugin/read', params);
              const summary = detail.plugin;
              if (!confirm(plugin.name + t(' — install\n\n') + (summary.description || '') + t('\n\nSkills: ') + (summary.skills?.length || 0) + t(' · MCP: ') + (summary.mcpServers?.length || 0) + t(' · hooks: ') + (summary.hooks?.length || 0) + t(' total'))) return;
              const result = await rpc('plugin/install', params);
              for (const app of result.appsNeedingAuth || []) if (app.installUrl) { const c = card(app.name + t(' account connection'), t('Connect an account to use this plugin.'), panel); actions(c, button(t('Connect'), () => call('ui.externalBrowser', {url: app.installUrl}))); }
              toast(t('Plugin installed.')); if (!result.appsNeedingAuth?.length) await loadTools();
            }, 'primary-button'));
          }
        }
        for (const e of data.marketplaceLoadErrors || []) card(t('Marketplace error'), errorText(e.message), panel).classList.add('tool-card-notice');
        if (!data.marketplaces?.length) card(t('No plugins registered'), t('Add a marketplace or check your account connection.'), panel).classList.add('tool-card-notice');
      } else if (i === 1) {
        for (const entry of data.data || []) {
          for (const skill of entry.skills || []) {
            counts[1]++; const c = card(skill.interface?.displayName || skill.name, skill.description, panel);
            c.classList.add(skill.enabled === false ? 'is-disabled' : 'is-enabled');
            c.querySelector('.tool-card-main').append(node('small', skill.path, 'tool-card-path'));
            actions(c, button(t('Use in chat'), () => { $('prompt').value += '$' + skill.name + ' '; close('tools-dialog'); $('prompt').focus(); }),
              button(skill.enabled ? t('Disable') : t('Enable'), async () => { await rpc('skills/config/write', {path: skill.path, enabled: !skill.enabled}); await loadTools(); }));
          }
          for (const e of entry.errors || []) card(t('Skill loading error'), errorText(e.message), panel).classList.add('tool-card-notice');
        }
        if (!counts[1]) card(t('No skills installed'), t('Import a folder containing SKILL.md, or ask Codex to create a skill.'), panel).classList.add('tool-card-notice');
      } else {
        for (const server of data.data || []) {
          counts[2]++;
          const c = card(server.name, (server.runtimeStatus?.status || server.authStatus) + t(' · tools: ') + Object.keys(server.tools || {}).length + t(' total'), panel);
          if (server.toolsError) c.querySelector('.tool-card-main').append(node('p', errorText(server.toolsError), 'muted tool-card-error'));
          actions(c, button(t('View tools'), () => { logEvent('MCP: ' + server.name, server); show('activity-dialog'); }), button(t('Sign in'), async () => { const r = await rpc('mcpServer/oauth/login', {name: server.name}); await call('ui.externalBrowser', {url: r.authorizationUrl}); }));
        }
        if (!data.data?.length) card(t('No MCP servers configured'), t('Add an HTTP or stdio server in server settings.'), panel).classList.add('tool-card-notice');
        if (data.nextCursor) panel.append(node('p', t('Showing the first 100 servers'), 'muted'));
      }
    });
    const tabButtons = titles.map((title, i) => {
      const b = node('button', null, 'tools-tab'); b.type = 'button'; b.id = 'tools-tab-' + i; b.setAttribute('role', 'tab'); b.dataset.toolsTab = String(i);
      b.append(node('span', title), node('span', String(counts[i]), 'tools-count')); panels[i].setAttribute('aria-labelledby', b.id);
      b.addEventListener('click', () => { toolsTab = i; applyTools(); });
      b.addEventListener('keydown', event => { const step = event.key === 'ArrowRight' ? 1 : event.key === 'ArrowLeft' ? -1 : 0; if (!step) return; event.preventDefault(); toolsTab = (toolsTab + step + titles.length) % titles.length; applyTools(); tabButtons[toolsTab].focus(); });
      tabs.append(b); return b;
    });
    function applyTools() {
      const query = search.value.trim().toLowerCase(); toolsQuery = search.value;
      tabButtons.forEach((b, i) => { const selected = i === toolsTab; b.setAttribute('aria-selected', String(selected)); b.tabIndex = selected ? 0 : -1; panels[i].hidden = !selected; });
      const panel = panels[toolsTab]; let visible = 0;
      for (const c of panel.querySelectorAll('.tool-card:not(.tool-card-notice)')) { const match = !query || c.textContent.toLowerCase().includes(query); c.hidden = !match; if (match) visible++; }
      for (const g of panel.querySelectorAll('.tools-group')) g.hidden = !!query && !g.querySelector('.tool-card:not([hidden])');
      empty.hidden = !query || visible > 0;
    }
    search.addEventListener('input', applyTools);
    target.append(tabs, search, ...panels, empty);
    applyTools();
  }
  function elicitationForm(schema, target) {
    const fields = [];
    for (const [key, spec] of Object.entries(schema.properties || {})) {
      const box = node('div', null, 'question'), label = node('label', spec.title || key);
      const type = Array.isArray(spec.type) ? spec.type.find(t => t !== 'null') : spec.type;
      const choices = spec.enum || spec.oneOf?.map(o => o.const);
      let field, read;
      if (type === 'object') {
        box.append(label); read = elicitationForm(spec, box);
      } else {
        if (choices) {
          field = node('select'); field.add(new Option(t('Choose an option'), ''));
          choices.forEach((value, i) => field.add(new Option(spec.enumNames?.[i] || spec.oneOf?.[i]?.title || String(value), String(i))));
          if (spec.default !== undefined) field.value = String(choices.indexOf(spec.default));
          read = () => field.value === '' ? undefined : choices[Number(field.value)];
        } else if (type === 'boolean') {
          field = node('input'); field.type = 'checkbox'; field.checked = !!spec.default; read = () => field.checked;
        } else if (type === 'array') {
          const values = spec.items?.enum;
          if (values) {
            field = node('select'); field.multiple = true; values.forEach((value, i) => field.add(new Option(spec.items.enumNames?.[i] || String(value), String(i))));
            for (const option of field.options) option.selected = (spec.default || []).includes(values[Number(option.value)]);
            read = () => [...field.selectedOptions].map(o => values[Number(o.value)]);
          } else {
            field = node('textarea'); field.placeholder = t('Enter one item per line'); field.value = (spec.default || []).join('\n');
            read = () => field.value.split('\n').filter(value => value.length > 0);
          }
        } else {
          field = node('input'); field.type = ['number', 'integer'].includes(type) ? 'number' : spec.format === 'email' ? 'email' : 'text';
          field.value = spec.default ?? ''; field.step = type === 'integer' ? '1' : 'any';
          if (spec.minimum !== undefined) field.min = spec.minimum;
          if (spec.maximum !== undefined) field.max = spec.maximum;
          if (spec.minLength !== undefined) field.minLength = spec.minLength;
          if (spec.maxLength !== undefined) field.maxLength = spec.maxLength;
          read = () => field.value === '' ? undefined : field.type === 'number' ? Number(field.value) : field.value;
        }
        field.required = (schema.required || []).includes(key) && type !== 'boolean';
        field.setAttribute('aria-label', spec.title || key); label.append(field); box.append(label);
      }
      if (spec.description) box.append(node('p', spec.description, 'muted'));
      target.append(box); fields.push({key, field, read});
    }
    return () => {
      const entries = [];
      for (const entry of fields) {
        if (entry.field && !entry.field.reportValidity()) throw new Error(t('Please check your input.'));
        const value = entry.read(); if (value !== undefined) entries.push([entry.key, value]);
      }
      return Object.fromEntries(entries);
    };
  }
  function requestThread(req) { return String(req?.params?.threadId || ''); }
  function closeBackgroundRequest() {
    if (!displayedRequest) return;
    const req = requestQueue.get(displayedRequest), thread = requestThread(req);
    if (thread && thread !== state.threadId) {
      displayedRequest = null;
      if ($('request-dialog').open) close('request-dialog');
    }
  }
  function nextRequest() {
    closeBackgroundRequest();
    if (displayedRequest || !requestQueue.size) return;
    let entry;
    for (const candidate of requestQueue.entries()) {
      const thread = requestThread(candidate[1]);
      if (!thread || thread === state.threadId) { entry = candidate; break; }
    }
    if (!entry) return;
    const [key, req] = entry; displayedRequest = key;
    $('request-title').textContent = req.method.includes('requestUserInput') ? t('Codex question') : req.method.includes('requestApproval') ? t('Approve action') : t('Codex request');
    $('request-reason').textContent = req.params.reason || req.params.message || req.method;
    $('request-detail').textContent = JSON.stringify(req.params, null, 2); $('request-fields').replaceChildren(); $('request-actions').replaceChildren();
    const complete = async result => { result = await result; await call('rpc.respond', {key, result}); requestQueue.delete(key); displayedRequest = null; close('request-dialog'); nextRequest(); };
    const add = (text, result, cls) => $('request-actions').append(button(text, () => complete(typeof result === 'function' ? result() : result), cls));
    if (req.method === 'item/commandExecution/requestApproval' || req.method === 'item/fileChange/requestApproval') {
      add(t('Decline'), {decision: 'decline'}); add(t('Allow for this conversation'), {decision: 'acceptForSession'}); add(t('Allow'), {decision: 'accept'}, 'primary-button');
    } else if (req.method === 'item/permissions/requestApproval') {
      add(t('Decline'), {permissions: {}, scope: 'turn'}); add(t('Allow'), {permissions: req.params.permissions, scope: 'turn'}, 'primary-button');
    } else if (req.method === 'item/tool/requestUserInput') {
      const answers = [];
      for (const question of req.params.questions || []) {
        const wrap = node('div', null, 'question'), label = node('label', question.question), field = node('input'); field.type = question.isSecret ? 'password' : 'text'; field.setAttribute('aria-label', question.question); label.append(field); wrap.append(label);
        if (question.options?.length) { const select = node('select'); select.setAttribute('aria-label', question.header || question.question); select.add(new Option(t('Choose or type an answer'), '')); for (const o of question.options) select.add(new Option(o.label + (o.description ? ' — ' + o.description : ''), o.label)); select.addEventListener('change', () => field.value = select.value); wrap.append(select); }
        answers.push([question.id, field]); $('request-fields').append(wrap);
      }
      add(t('Send answers'), () => ({answers: Object.fromEntries(answers.map(([id, field]) => [id, {answers: [field.value]}]))}), 'primary-button');
    } else if (req.method === 'mcpServer/elicitation/request') {
      add(t('Cancel'), {action: 'decline'});
      if (req.params.mode === 'url') {
        $('request-fields').append(button(t('Open connection page'), () => call('ui.externalBrowser', {url: req.params.url})));
        add(t('Done'), {action: 'accept'}, 'primary-button');
      } else {
        const read = elicitationForm(req.params.requestedSchema || {}, $('request-fields'));
        add(t('Submit'), () => ({action: 'accept', content: read()}), 'primary-button');
      }
    } else {
      const field = node('textarea'); field.setAttribute('aria-label', t('Protocol response JSON')); field.value = '{}'; $('request-fields').append(node('p', t('This is an extension protocol request. You can enter response JSON.'), 'muted'), field);
      $('request-actions').append(button(t('Stop task'), async () => { await call('chat.stop'); requestQueue.delete(key); displayedRequest = null; close('request-dialog'); nextRequest(); })); add(t('Send response'), () => JSON.parse(field.value), 'primary-button');
    }
    show('request-dialog');
  }
  reportsUi = window.MobileCodexReports?.({document, call, t, show, close});
  window.mobileCodexEvent = (name, data) => {
    if (name === 'reports.available') { reportsUi?.available(data); return; }
    if (name.startsWith('live.')) { liveUi?.event(name, data); return; }
    if (name.startsWith('agents.')) { agentUi?.event(name, data); ensemble?.syncGuide(); return; }
    if (name === 'response') { const p = pending.get(data.id); if (p) { clearTimeout(p.timer); pending.delete(data.id); data.error ? p.reject(new Error(data.error)) : p.resolve(data.result || {}); } return; }
    if (name === 'state') render(data);
    else if (name === 'error') { if (!data.threadId || data.threadId === state.threadId) toast(data.message); }
    else if (name === 'notice') toast(data.message);
    else if (name === 'message.delta') { if (data.threadId && data.threadId !== state.threadId) return; C.appendDelta(state.messages, data.id, data.delta); drawMessages(); }
    else if (name === 'tool') { if (data.threadId && data.threadId !== state.threadId) return; $('activity-text').textContent = data.name.replace('mobile_', '') + ' · ' + data.path; logEvent(data.name, data); }
    else if (name === 'agent.event') { if (data.threadId && data.threadId !== state.threadId) return; if (!data.method.endsWith('/delta')) logEvent(data.method, data.params); if (data.method === 'turn/diff/updated') logEvent(t('Changes'), data.params.diff); }
    else if (name === 'files.changed' && (!data.threadId || data.threadId === state.threadId) && !$('file-panel').hidden) listFiles().catch(e => toast(e.message));
    else if (name === 'updates.changed') drawUpdates(data);
    else if (name === 'linux.changed') { state.linux = linuxStatus(data); linuxStatusError = ''; renderDevtools(); renderLinux(); ensemble?.syncGuide(); }
    else if (name === 'voice.state') drawDictation(data);
    else if (name === 'voice.changed') recoverVoiceInput();
    else if (name === 'attachments.picked') acceptPickedAttachments(data, data.draftKey || '');
    else if (name === 'login.completed') { if (data.success) { login = null; close('login-dialog'); toast(t('ChatGPT account connected.')); } else $('login-help').textContent = data.error || t('Login was cancelled. Please connect again.'); }
    else if (name === 'terminal.state') renderTerminal(data);
    else if (name === 'terminal.inputError' && data.id === terminalState.id && data.revision > terminalState.revision && terminalState.running && !terminalState.stopping) {
      terminalState.revision = data.revision;
      terminalState.inputError = data.reason;
      terminalControls();
    }
    else if (name === 'terminal.output' && data.id === terminalState.id && data.revision > terminalState.revision) {
      terminalState.revision = data.revision;
      $('terminal-output').textContent = ($('terminal-output').textContent + data.text).slice(-1000000);
      $('terminal-output').scrollTop = $('terminal-output').scrollHeight;
    }
    else if (name === 'server.request') { requestQueue.set(data.key, data); nextRequest(); }
    else if (name === 'server.resolved') { requestQueue.delete(data.key); if (displayedRequest === data.key) { displayedRequest = null; close('request-dialog'); } nextRequest(); }
    else if (name === 'viewport') { document.body.classList.toggle('keyboard-open', !!data.keyboardVisible); viewportChanged(); }
    else if (name === 'theme') document.documentElement.dataset.theme = data.theme === 'dark' ? 'dark' : 'light';
    else if (name === 'notification.open') { const resume = data.threadId ? call('chat.resume', {id:data.threadId}) : Promise.resolve(); resume.then(() => nextRequest()).catch(error => toast(error.message)); }
    else if (name === 'widget.open') {
      if (data.provider === 'claude' || data.provider === 'agy') {
        selectSettingsTab('account'); show('settings-dialog'); sidebar(false);
        document.querySelector('.provider-account[data-provider="' + data.provider + '"]')?.scrollIntoView({block:'start'});
        agentUi?.refreshProviders();
      } else openAccountSettings();
    }
    else if (name === 'notifications.changed') { window.refreshNotificationSettings?.(); }
    else if (name === 'back') window.mobileCodexBack();
  };
  reportsUi?.refresh();
  window.mobileCodexBack = () => {
    const roomDialog = document.querySelector('.room-dialog[open]');
    if (roomDialog) { roomDialog.close(); return true; }
    if (closeComposerAddMenu()) return true;
    if (dictationState.phase !== 'idle') { call('voice.cancel').catch(error => toast(error.message)); return true; }
    const id = dialogs.at(-1);
    if (id) { dismiss(id); return true; }
    if (document.body.classList.contains('sidebar-open')) { sidebar(false); return true; }
    if (!$('file-panel').hidden) { setFilePanelOpen(false); return true; }
    saveDraft(); return false;
  };
  document.querySelectorAll('dialog').forEach(d => {
    let backdropPointer = null;
    const onBackdrop = e => {
      if (e.target !== d || dialogs.at(-1) !== d.id) return false;
      const rect = d.getBoundingClientRect();
      return e.clientX < rect.left || e.clientX > rect.right || e.clientY < rect.top || e.clientY > rect.bottom;
    };
    d.addEventListener('pointerdown', e => {
      backdropPointer = e.isPrimary !== false && e.button === 0 && onBackdrop(e) ? e.pointerId : null;
    });
    d.addEventListener('pointerup', e => {
      const outside = backdropPointer === e.pointerId && onBackdrop(e);
      backdropPointer = null;
      if (outside) dismiss(d.id);
    });
    d.addEventListener('pointercancel', () => { backdropPointer = null; });
    d.addEventListener('close', () => {
      backdropPointer = null;
      const i = dialogs.indexOf(d.id); if (i !== -1) dialogs.splice(i, 1);
      const actionClosing = projectMenuActionClosing;
      if (d.id === 'project-actions-dialog' && projectMenuFocus && !projectMenuActionClosing) {
        const trigger = projectMenuFocus;
        projectMenuFocus = null;
        if (matchMedia('(max-width:760px)').matches && !document.body.classList.contains('sidebar-open')) sidebar(true);
        const replacement = trigger.isConnected ? trigger : [...document.querySelectorAll('[data-project-menu-key]')].find(button => button.dataset.projectMenuKey === trigger.dataset.projectMenuKey);
        replacement?.focus({preventScroll:true});
      }
      if (d.id === 'project-actions-dialog') { projectMenuActionClosing = false; if (actionClosing) projectMenuFocus = null; }
    });
    d.addEventListener('cancel', e => { e.preventDefault(); dismiss(d.id); });
  });
  wireSheetGestures();
  document.querySelectorAll('[data-close]').forEach(b => b.addEventListener('click', () => dismiss(b.dataset.close)));
  document.querySelectorAll('.sidebar-toggle').forEach(b => b.addEventListener('click', () => { if (matchMedia('(max-width:760px)').matches) sidebar(!document.body.classList.contains('sidebar-open')); else document.body.classList.toggle('sidebar-collapsed'); }));
  document.querySelectorAll('[data-prompt]').forEach(b => b.addEventListener('click', () => { $('prompt').value = b.dataset.prompt; saveDraft(); sizeComposer(); $('prompt').focus(); }));
  const sidebarSections = [
    ['toggle-projects', 'projects', 'Collapse projects', 'Expand projects'],
    ['toggle-history', 'sessions', 'Collapse general chats', 'Expand general chats'],
  ];
  const labelSidebarSection = (button, collapseLabel, expandLabel) =>
    button.setAttribute('aria-label', t(button.getAttribute('aria-expanded') === 'true' ? collapseLabel : expandLabel));
  for (const [buttonId, listId, collapseLabel, expandLabel] of sidebarSections) {
    const button = $(buttonId), list = $(listId);
    const key = 'sidebar-section-' + listId;
    const apply = expanded => {
      button.setAttribute('aria-expanded', String(expanded));
      labelSidebarSection(button, collapseLabel, expandLabel);
      list.hidden = !expanded;
    };
    apply(localStorage.getItem(key) !== 'collapsed');
    on(buttonId, () => { const expanded = button.getAttribute('aria-expanded') !== 'true'; apply(expanded); localStorage.setItem(key, expanded ? 'expanded' : 'collapsed'); });
  }
  on('scrim', () => sidebar(false)); on('new-chat', async () => newChat(''));
  on('add-project', addProject);
  ['choose-folder', 'composer-folder'].forEach(id => on(id, () => pickFolder()));
  $('project-link-dialog').addEventListener('close', () => {
    if (document.querySelector('dialog[open]')) return;
    const key = projectLinkReturnKey;
    const trigger = key ? [...document.querySelectorAll('[data-project-menu-key]')].find(b => b.dataset.projectMenuKey === key) : $('add-project');
    if (matchMedia('(max-width:760px)').matches && !document.body.classList.contains('sidebar-open')) sidebar(true);
    trigger?.focus({preventScroll:true});
  });
   const closeToolMenu = () => { if ($('tool-menu-dialog').open) close('tool-menu-dialog'); };
   setFilePanelOpen(false);
   ['files-toggle'].forEach(id => on(id, async () => { closeToolMenu(); setFilePanelOpen($('file-panel').hidden); sidebar(false); if (!$('file-panel').hidden) await listFiles(); }));
  on('file-close', () => setFilePanelOpen(false)); on('file-up', async () => { folder = C.parent(folder); await listFiles(); });
  on('file-query', () => { clearTimeout(searchTimer); searchTimer = setTimeout(() => listFiles($('file-query').value.trim()).catch(e => toast(e.message)), 300); }, 'input');
  ['file-new', 'folder-new'].forEach(id => on(id, async () => { const context = fileContext(), destination = folder; const name = await fileInput(context, id === 'file-new' ? t('New file') : t('New folder'), t('Enter a name.')); if (name) await mutate(id === 'file-new' ? 'mobile_create' : 'mobile_mkdir', {path:C.join(destination, name), content:''}, context); }));
  on('show-changes', () => { closeToolMenu(); return loadChanges(); }); on('changes-refresh', () => loadChanges()); on('changes-history', () => loadChanges(true)); on('change-restore', restoreChange); on('hunk-unstaged',()=>loadHunks('unstaged')); on('hunk-staged',()=>loadHunks('staged'));
  on('editor-save', saveEditor);
  on('editor-delete', async () => { const file = currentEditor(); await mutate('mobile_delete', {path:file.path}, file.context); if (openedFile === file) { fileDrafts.delete(fileDraftKey(file.context, file.path)); openedFile = null; close('editor-dialog'); } });
  on('editor-rename', () => relocateEditor('mobile_rename'));
  on('editor-move', () => relocateEditor('mobile_move'));
  on('input-confirm', () => { const r = inputResolve; inputResolve = null; const value = $('input-value').value; close('input-dialog'); if (r) r(value); });
  $('input-dialog').addEventListener('close', () => { if (inputResolve) { const r = inputResolve; inputResolve = null; r(null); } });
  on('input-value', e => { if (e.key === 'Enter' && !e.isComposing && e.keyCode !== 229) $('input-confirm').click(); }, 'keydown');
  on('chat-queue-run',()=>call('chat.queue.run',queueScope()));
  on('queue-steer-now',()=>{queueSteerNow=true;$('composer').requestSubmit();});
  window.setInterval(updateCodexClock,1000);
  on('composer', async () => {
    const immediate=queueSteerNow;queueSteerNow=false;
    if (state.workspace?.selected && state.workspace.available === false) { toast(t('Link a local folder first.')); return; }
    const value = $('prompt').value, text = value.trim();
    if ((!text && !draftContext.attachments.length) || sending || voiceStarting || voiceActive) return;
    if (!state.models.some(m => (m.model || m.id) === $('model').value)) { toast(t('Refresh the model list.')); return; }
    if (ensemble?.joining()) { toast(t('Checking who can join. Send again when the team is ready.')); return; }
    const team = ensemble?.options();
    if (team && !immediate && !(state.busy && !groupBusy()) && !ensemble.canSend()) return;
    const queueKey=JSON.stringify([team,state.threadId||'',state.workspace?.key||'',text,$('model').value,$('effort').value,!!draftOptions.fastMode]);
    const retryQueue=queueRequest?.key===queueKey;
    const queue=(groupBusy()||retryQueue)&&!immediate;
    if(immediate&&(!groupBusy()||!state.turnId||!state.agentRun?.active?.includes('codex'))){toast(t('There is no active Codex turn.'));return;}
    if(queue&&(!text||queueHasContext())){toast(t('The queue supports text messages only.'));return;}
    const steer=!!state.busy&&!!state.turnId&&!queue, expectedTurnId=state.turnId||'',expectedThreadId=state.threadId||'',workspaceKey=state.workspace?.key||'';
    if(queue&&queueRequest?.key!==queueKey)queueRequest={key:queueKey,id:window.crypto?.randomUUID?.()||Date.now().toString(36)+'-'+Math.random().toString(36).slice(2)};
    const submitted = {value, context:JSON.parse(JSON.stringify(draftContext)), consultAccount:draftConsultAccount, scopes:new Set([draftScope])}; sending = submitted;
    closeComposerAddMenu(false);
    saveDraft(); updateSend(); scrollLatest();
    try {
      await call(queue?'chat.queue.add':steer?'chat.steer':'chat.send',{text,...(team&&!steer?{team}:{}),expectedTurnId,expectedThreadId,workspaceKey,model:$('model').value,effort:$('effort').value,
        ...(queue?{queueId:queueRequest.id}:{}),...(immediate?{keepPeers:true}:{}),
        ...(!steer?{fastMode:!!fastTier()&&draftOptions.fastMode===true}:{}),
        attachments:submitted.context.attachments.map(x=>x.id),skills:submitted.context.skills,mentions:submitted.context.mentions});
      if(queue)queueRequest=null;
      // Keep text typed during the request, or drafts from a different conversation.
      if (submitted.scopes.has(draftScope) && $('prompt').value === value) {
        $('prompt').value = '';
        for (const type of ['attachments','mentions','skills']) {
          const sentIds = new Set(submitted.context[type].map(x => x.id || x.path));
          draftContext[type] = draftContext[type].filter(x => !sentIds.has(x.id || x.path));
        }
        renderDraftContext();
      }
      for (const scope of submitted.scopes) {
        try { if (localStorage.getItem(scope) === value) localStorage.removeItem(scope); const submittedContext = {attachments:submitted.context.attachments, mentions:submitted.context.mentions, skills:submitted.context.skills}; if (localStorage.getItem(contextScope(scope)) === JSON.stringify(submittedContext)) localStorage.removeItem(contextScope(scope)); if (submitted.context.consultPro) localStorage.removeItem(consultScope(scope, submitted.consultAccount)); } catch {}
      }
      if (submitted.context.consultPro && submitted.scopes.has(draftScope) && draftConsultAccount === submitted.consultAccount) { draftContext.consultPro = false; renderDraftContext(); }
      saveDraft();
    } catch(error) {
      // A definite rejection after the group finished leaves a normal draft.
      // Other errors keep the receipt key for a safe explicit retry.
      if(queue&&String(error.message).includes(t('The group has finished. Send a new message.')))queueRequest=null;
      throw error;
    } finally { sending = null; sizeComposer(); }
  }, 'submit');
  // Physical keyboards: Ctrl/Cmd+Enter sends, Enter remains useful on touch keyboards.
  $('prompt').addEventListener('keydown', e => {
    if (!e.isComposing && e.keyCode !== 229 && !$('autocomplete').hidden && ['ArrowDown','ArrowUp','Enter','Escape'].includes(e.key)) {
      e.preventDefault();
      if (e.key === 'Escape') hideAutocomplete();
      else if (e.key === 'Enter') { const item = autocomplete.items[autocomplete.index]; if (item) Promise.resolve(chooseAutocomplete(item)).catch(error => toast(error.message)); }
      else if (autocomplete.items.length) { autocomplete.index = (autocomplete.index + (e.key === 'ArrowDown' ? 1 : -1) + autocomplete.items.length) % autocomplete.items.length; updateAutocompleteActive(); }
      return;
    }
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey) && !e.isComposing && e.keyCode !== 229) { e.preventDefault(); $('composer').requestSubmit(); }
  });
  let autocompleteTimer; $('prompt').addEventListener('input', () => { saveDraft(); sizeComposer(); clearTimeout(autocompleteTimer); hideAutocomplete(); if (/[@$]$/.test($('prompt').value.slice(0, $('prompt').selectionStart))) queryAutocomplete(); else autocompleteTimer = setTimeout(queryAutocomplete, 120); });
  $('prompt').addEventListener('focus', () => { if (following) frame(() => { if (following) scrollLatest(); }); });
  $('composer').addEventListener('focusin', updateComposerExpansion);
  $('composer').addEventListener('focusout', () => frame(updateComposerExpansion));
  $('composer').addEventListener('click', e => { if (!$('composer').classList.contains('composer-expanded') && !e.target.closest('button')) $('prompt').focus(); });
  $('prompt').addEventListener('click', () => queryAutocomplete());
  const topbarEl = document.querySelector('.topbar');
  function syncTopbarElevation() { topbarEl?.classList.toggle('scrolled', $('chat-scroll').scrollTop > 8); }
  $('chat-scroll').addEventListener('scroll', () => {
    const area = $('chat-scroll'), upward = area.scrollTop < historyView.top;
    historyView.top = area.scrollTop; following = area.scrollHeight - area.scrollTop - area.clientHeight < 80;
    $('jump-latest').hidden = following || !state.messages.length;
    syncTopbarElevation();
    if (upward && area.scrollTop <= 160) loadEarlierMessages();
  }, {passive:true});
  $('chat-scroll').addEventListener('wheel', e => { if (e.deltaY < 0 && $('chat-scroll').scrollTop <= 160) { following = false; loadEarlierMessages(); } }, {passive:true});
  on('fast-mode', () => { if ($('fast-mode').disabled) return; draftOptions.fastMode = draftOptions.fastMode !== true; saveOptions(); updateFastButton(); });
  liveUi = window.MobileCodexLive?.create({call, getState:() => state,
    getOptions:() => ({model:$('model').value, effort:$('effort').value, fastMode:draftOptions.fastMode === true}),
    show, close, t, errorText, changed:() => { $('voice-input').disabled = !!liveUi?.active() || voiceStarting || voiceActive; }});
  on('voice-input', startVoiceInput);
  on('dictation-done', () => call('voice.stop'));
  on('dictation-cancel', () => call('voice.cancel'));
  on('jump-latest', () => {
    const area = $('chat-scroll');
    if (matchMedia('(prefers-reduced-motion: reduce)').matches || typeof area.scrollTo !== 'function') scrollLatest();
    else area.scrollTo({top: area.scrollHeight, behavior: 'smooth'});
  });
  on('composer-options', () => {
    optionsSummary(); showModelPanel(false, false); show('model-picker');
    $('composer-options').setAttribute('aria-expanded', 'true');
    updateComposerExpansion(); sizeModelPicker(); $('model-picker-model').focus({preventScroll:true});
    refreshPickerModels();
  });
  on('model-picker-model', () => { showModelPanel(true); refreshPickerModels(); });
  on('model-picker-back', () => showModelPanel(false));
  on('model-picker-permissions', () => { close('model-picker'); show('options-dialog'); });
  on('effort-slider', previewReasoning, 'input');
  on('effort-slider', () => {
    const option = [...$('effort').options].filter(option => option.value)[Number($('effort-slider').value)];
    if (option) { $('effort').value = option.value; $('effort').dispatchEvent(new Event('change')); }
  }, 'change');
  $('model-picker').addEventListener('close', () => { $('composer-options').setAttribute('aria-expanded', 'false'); updateComposerExpansion(); });
  if (window.ResizeObserver) {
    const pickerObserver = new ResizeObserver(sizeModelPicker);
    ['reasoning-panel', 'model-panel', 'composer'].forEach(id => pickerObserver.observe($(id)));
  }
  on('image-save', () => openedImage && savePicture(openedImage));
  on('image-zoom', () => { const zoomed = $('image-stage').classList.toggle('zoomed'); $('image-zoom').setAttribute('aria-pressed', String(zoomed)); });
  on('image-prev', () => changeImage(-1)); on('image-next', () => changeImage(1));
  let imageTouch = null;
  $('image-stage').addEventListener('touchstart', e => { imageTouch = e.touches.length === 1 ? {x:e.touches[0].clientX,y:e.touches[0].clientY,time:Date.now()} : null; }, {passive:true});
  $('image-stage').addEventListener('touchend', e => {
    if (imageTouch && !$('image-stage').classList.contains('zoomed') && e.changedTouches.length === 1) {
      const dx = e.changedTouches[0].clientX - imageTouch.x, dy = e.changedTouches[0].clientY - imageTouch.y;
      if (Math.abs(dx) > 60 && Math.abs(dx) > Math.abs(dy) * 1.5 && Date.now() - imageTouch.time < 800) changeImage(dx < 0 ? 1 : -1);
    }
    imageTouch = null;
  }, {passive:true});
  $('image-stage').addEventListener('touchcancel', () => imageTouch = null, {passive:true});
  on('stop', () => call('chat.stop')); on('model', () => { efforts(); syncPermissionControls(state.permissions, !!state.busy || !!state.proBusy); syncApprovalControl(!!state.busy || !!state.proBusy); saveOptions(); updateSend(); renderModelList(); }, 'change'); on('effort', () => { optionsSummary(); saveOptions(); }, 'change');
  $('add-attachment').addEventListener('click', () => { if (!closeComposerAddMenu()) openComposerAddMenu(); });
  // Focusing the compact plus before pointerup moves it to the expanded row.
  // Keep its target still until the click opens and focuses the menu.
  $('add-attachment').addEventListener('pointerdown', e => { if (e.button === 0) e.preventDefault(); });
  on('composer-attach', () => { closeComposerAddMenu(false); return chooseAttachment(); });
  $('add-attachment').addEventListener('keydown', e => { if (e.key === 'ArrowDown' || e.key === 'ArrowUp') { e.preventDefault(); openComposerAddMenu(e.key === 'ArrowUp'); } });
  $('composer-add-menu').addEventListener('keydown', e => {
    const choices = [...$('composer-add-menu').querySelectorAll('button:not(:disabled)')], current = choices.indexOf(document.activeElement);
    if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); closeComposerAddMenu(); }
    else if (e.key === 'Tab') closeComposerAddMenu(false);
    else if (['ArrowDown','ArrowUp','Home','End'].includes(e.key)) { e.preventDefault(); const index = e.key === 'Home' ? 0 : e.key === 'End' ? choices.length - 1 : (current + (e.key === 'ArrowDown' ? 1 : -1) + choices.length) % choices.length; choices[index]?.focus(); }
    else if ((e.key === 'Enter' || e.key === ' ') && choices.includes(e.target)) { e.preventDefault(); e.target.click(); }
  });
  document.addEventListener('pointerdown', e => { if (!e.target.closest('.composer-add-wrap')) closeComposerAddMenu(false); });
  document.addEventListener('focusin', e => { if (!e.target.closest('.composer-add-wrap')) closeComposerAddMenu(false); });
  on('permissions', () => setPermissionMode($('permissions').value), 'change');
  on('approval-mode', () => setApprovalMode($('approval-mode').value), 'change');
  document.querySelectorAll('input[name="permission"]').forEach(r => r.addEventListener('change', () => setPermissionMode(r.value).catch(error => toast(error.message))));
  ensureNotificationSettings();
  selectSettingsTab('general');
  on('connect', () => ensemble ? ensemble.connectAgents() : startLogin(false)); on('account-button', openAccountSettings); on('settings', () => { ensureNotificationSettings(); show('settings-dialog'); sidebar(false); if (document.querySelector('[data-settings-tab="account"].active')) agentUi?.refreshProviders(); });
  document.querySelectorAll('[data-settings-tab]').forEach(tab => tab.addEventListener('click', () => {
    const selected = tab.dataset.settingsTab; selectSettingsTab(selected);
    if (selected === 'personal' && !instructionsLoaded) loadInstructions();
    if (selected === 'account') loadUsage();
    if (selected === 'tools') refreshLinuxStatus();
    if (selected === 'updates') loadUpdates();
  }));
  on('device-code', async () => { if (login) { await call('ui.copyCode', {code: login.userCode}); toast(t('Code copied.')); } });
  on('open-login', async () => {
    if(!login||!C.safeLoginUrl(login.verificationUrl)||!login.userCode)return;
    const current=login;
    try{await call('ui.copyCode',{code:current.userCode});}
    catch{ $('login-help').textContent=t('Copy the code above manually, then enter it in the browser.'); }
    if(login===current)await call('ui.loginBrowser',{url:current.verificationUrl});
  });
  $('login-dialog').addEventListener('close', () => { if (login?.loginId) call('auth.cancel', {loginId: login.loginId}).catch(() => {}); login = null; });
  on('account-add', () => startLogin(true));
  on('restart', async () => { await call('runtime.stop'); await call('runtime.start'); }); on('engine-stop', () => call('runtime.stop')); on('logout', async () => { if (!C.isLoggedIn(state.account)) return startLogin(false); if (!confirm(t('Sign out the current account on this device?'))) return; await call('auth.logout'); });
  on('usage-refresh', loadUsage);
  ['check','download','cancel','clear','permission','install'].forEach(action => on('update-' + action, () => updateAction(action)));
  $('update-repository').addEventListener('input', () => { updateSourceDirty = true; drawUpdates(updateState); });
  $('update-prereleases').addEventListener('change', () => { updateSourceDirty = true; drawUpdates(updateState); });
  ensureTextSizeSettings();
  on('instructions-reload', loadInstructions); on('instructions-save', saveInstructions);
  on('peer-instructions-reload',()=>loadPeerInstructions($('peer-instructions-provider').value));
  on('peer-instructions-provider',()=>loadPeerInstructions($('peer-instructions-provider').value),'change');
  on('peer-instructions-save',savePeerInstructions);
  on('provider-model-refresh',()=>agentUi?.refreshProviders(true));
  on('local-model-discover',async()=>{
    const baseUrl=$('local-model-url').value.trim();const result=await call('agents.local.models',{baseUrl});
    if($('local-model-url').value.trim()!==baseUrl)return;
    $('local-model-options').replaceChildren(...(result.models||[]).map(id=>{const o=node('option');o.value=id;return o;}));
    $('local-model-status').textContent=t('Found {count} models',{count:result.models?.length||0});
  });
  on('local-model-add',async()=>{
    await call('settings.local.add',{baseUrl:$('local-model-url').value,model:$('local-model-id').value,label:$('local-model-label').value});
    $('local-model-id').value='';$('local-model-label').value='';$('local-model-status').textContent=t('Local model registered.');
  });
  on('quota-delegation-save',async()=>{
    const enabled=$('quota-delegation-enabled').checked,threshold=Number($('quota-delegation-threshold').value);
    if(!Number.isInteger(threshold)||threshold<1||threshold>50)throw new Error(t('The handoff threshold must be between 1 and 50 percent.'));
    await call('settings.delegation.save',{enabled,threshold});
    toast(t('Automatic handoff settings saved.'));
    if(enabled){agentUi?.refreshProviders(true);if(state.ready)call('rpc',{method:'account/rateLimits/read',params:{}}).catch(()=>{});}
  });
  on('widget-enabled',async()=>{const enabled=$('widget-enabled').checked;try{await call('settings.widgets.set',{enabled});}catch(error){$('widget-enabled').checked=state.widgetsEnabled!==false;throw error;}},'change');
  $('settings-dialog').addEventListener('cancel', event => { event.preventDefault(); dismiss('settings-dialog'); });
  on('storage-access', () => call('ui.storageAccess')); on('theme', setTheme, 'change');
  on('devtools-check', checkDevtools);
  on('floating-chat', () => call('ui.floatingChat')); on('phone-settings', () => call('ui.phoneSettings')); on('phone-enable', enablePhone);
  on('phone-disable', stopPhone); on('phone-stop-banner', stopPhone);
  on('delegation-enable', enableDelegation); on('delegation-disable', disableDelegation);
  ['edit-config', 'tools-config'].forEach(id => on(id, config)); on('config-save', async () => { await call('config.save', {content: $('config-editor').value}); configOriginal = $('config-editor').value; await call('runtime.start'); close('config-dialog'); toast(t('Settings applied.')); });
  function terminalControls() {
    const running = terminalState.running, input = $('terminal-command');
    const inputFailed = running && !!terminalState.inputError;
    $('terminal-submit').textContent = t(running ? 'Send input' : 'Run');
    $('terminal-submit').disabled = terminalSending || terminalState.stopping || inputFailed;
    $('terminal-stop').disabled = !running || terminalState.stopping;
    input.disabled = terminalSending || terminalState.stopping || inputFailed;
    input.type = running ? 'password' : 'text';
    input.placeholder = t(running ? 'Send input · leave blank for Enter' : 'Enter a command');
    input.setAttribute('aria-label', t(running ? 'Program input' : 'Shell command'));
    if (inputFailed && !terminalState.stopping) $('terminal-status').textContent = t('Could not send input to the terminal.');
  }
  function renderTerminal(value) {
    if (typeof value.revision !== 'number' || value.revision < terminalState.revision) return;
    if (value.id !== terminalState.id || value.running !== terminalState.running) $('terminal-command').value = '';
    terminalState = {...value};
    $('terminal-output').textContent = (value.output || '') + (value.exitCode == null ? '' : t('\n[Exit code ') + value.exitCode + ']\n');
    $('terminal-output').scrollTop = $('terminal-output').scrollHeight;
    $('terminal-status').textContent = t(value.stopping ? 'Stopping…' : value.running ? 'Input goes to the running program.' : '');
    terminalControls();
  }
  on('show-recovery', () => { closeToolMenu(); return recovery(); });
  on('show-terminal', async () => { closeToolMenu(); show('terminal-dialog'); sidebar(false); renderTerminal(await call('terminal.state')); });
  on('terminal-stop', async () => { renderTerminal(await call('terminal.stop', {id:terminalState.id})); });
  on('terminal-form', async e => {
    e.preventDefault();
    if (terminalSending || terminalState.stopping || (terminalState.running && terminalState.inputError)) return;
    const text = $('terminal-command').value, session = {...terminalState};
    if (!session.running && !text.trim()) return;
    terminalSending = true; terminalControls();
    try {
      if (session.running) {
        const result = await call('terminal.input', {id:session.id, text});
        if (terminalState.id !== session.id || !terminalState.running || terminalState.stopping) return;
        if (result.ok === false) {
          if (result.reason === 'input_closed') {
            terminalState.inputError = result.reason;
            if (result.revision > terminalState.revision) terminalState.revision = result.revision;
          }
          throw new Error(t(result.reason === 'input_queue_full' ? 'Terminal input queue is full. Try again shortly.' : 'Could not send input to the terminal.'));
        }
        if (terminalState.inputError) return;
        $('terminal-status').textContent = t('Input sent.');
      } else renderTerminal(await call('terminal.run', {command:text}));
      $('terminal-command').value = '';
    } catch (error) {
      // A stale reply must never be retried as a fresh shell command.
      try { const current = await call('terminal.state'); renderTerminal(current); } catch {}
      if (terminalState.id === session.id && !terminalState.stopping) $('terminal-status').textContent = errorText(error.message);
    } finally { terminalSending = false; terminalControls(); $('terminal-command').focus(); }
  }, 'submit');
  on('show-tools', () => show('tool-menu-dialog')); on('show-tools-panel', () => { closeToolMenu(); return loadTools(false); }); on('refresh-tools', () => loadTools(true));
  on('marketplace-add', async () => { const source = await input(t('Add marketplace'), t('Git URL or a local path on this device')); if (source) { const result = await rpc('marketplace/add', {source}); toast(result.marketplaceName + t(' added')); await loadTools(); } });
  on('skill-import', async () => { const r = await call('skills.import'); if (!r.cancelled) { toast(t('Skill folder imported.')); await loadTools(); } });
  $('request-dialog').addEventListener('cancel', e => e.preventDefault());
  $('theme').value = localStorage.getItem('theme') || 'system'; setTheme(); matchMedia('(prefers-color-scheme: dark)').addEventListener('change', setTheme);
  window.addEventListener('resize', viewportChanged);
  window.visualViewport?.addEventListener('resize', viewportChanged);
  window.addEventListener('pagehide', saveDraft);
  document.addEventListener('visibilitychange', () => { if (document.hidden) saveDraft(); else recoverVoiceInput(); });
  let edgeSwipe = null;
  document.addEventListener('touchstart', e => {
    if (e.touches.length !== 1 || dialogs.length || !matchMedia('(max-width:760px)').matches) { edgeSwipe = null; return; }
    if (e.target.closest('pre, .table-wrap, input[type="range"]')) { edgeSwipe = null; return; }
    const t0 = e.touches[0], open = document.body.classList.contains('sidebar-open');
    if ((!open && t0.clientX <= 28) || open) edgeSwipe = {x: t0.clientX, y: t0.clientY, open, time: Date.now()};
    else edgeSwipe = null;
  }, {passive:true});
  document.addEventListener('touchend', e => {
    if (!edgeSwipe || e.changedTouches.length !== 1) { edgeSwipe = null; return; }
    const t1 = e.changedTouches[0], dx = t1.clientX - edgeSwipe.x, dy = t1.clientY - edgeSwipe.y, dt = Date.now() - edgeSwipe.time;
    const gesture = edgeSwipe; edgeSwipe = null;
    if (dt > 550 || Math.abs(dx) < 48 || Math.abs(dx) < Math.abs(dy) * 1.4) return;
    if (!gesture.open && dx > 0) sidebar(true);
    else if (gesture.open && dx < 0) sidebar(false);
  }, {passive:true});
  document.addEventListener('touchcancel', () => { edgeSwipe = null; }, {passive:true});
  document.addEventListener('keydown', e => {
    if (dialogs.at(-1) === 'image-dialog' && !$('image-stage').classList.contains('zoomed') && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) { e.preventDefault(); changeImage(e.key === 'ArrowRight' ? 1 : -1); }
    if (e.key === 'Escape' && !dialogs.length) window.mobileCodexBack();
    const editing = /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement?.tagName || '') || document.activeElement?.isContentEditable;
    if (!dialogs.length && !e.isComposing && e.keyCode !== 229) {
      if ((e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey && e.key.toLowerCase() === 'b') {
        e.preventDefault();
        if (!e.repeat) {
          if (matchMedia('(max-width:760px)').matches) sidebar(!document.body.classList.contains('sidebar-open'));
          else document.body.classList.toggle('sidebar-collapsed');
        }
        return;
      }
      if ((e.ctrlKey || e.metaKey) && !e.altKey && e.shiftKey && e.key.toLowerCase() === 'o') {
        e.preventDefault();
        if (!e.repeat) newChat('');
        return;
      }
      if (!editing && !e.ctrlKey && !e.metaKey && !e.altKey && e.key === '/') {
        e.preventDefault(); $('prompt').focus(); return;
      }
    }
    if (e.key !== 'Tab' || !document.body.classList.contains('sidebar-open')) return;
    const controls = [...$('sidebar').querySelectorAll('button:not(:disabled)')], first = controls[0], last = controls.at(-1);
    if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
    else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
  });
  const resetCreditPanel = $('reset-credits');
  agentUi = window.MobileCodexAgents?.init({call, getState:()=>state, toast, show, close, closeAddMenu:()=>closeComposerAddMenu(false), closeFilePanel:()=>setFilePanelOpen(false), openAccounts:openAccountSettings, usageGauge, usageTime, agentAvatar, openLinuxSettings:()=>{ensureLinuxUi();selectSettingsTab('tools');show('settings-dialog');refreshLinuxStatus();$('linux-environment-card')?.scrollIntoView({block:'start'});}});
  ensemble = window.Ensemble?.init({call,openFile,picture,saveOutput,prose,startLogin,renderState:render,getState:()=>state, agentUi, show, close, toast, copyText, selectProject, newChat, usageRows,
    refresh:async()=>{await Promise.all([loadUsage(),agentUi.refreshProviders(true)]);},openAccountSettings,
    linuxChanged:value=>{state.linux=linuxStatus(value);linuxStatusError='';renderDevtools();renderLinux();}});
  $('usage-limits').after(resetCreditPanel);
  viewportChanged();
  call('state').then(async initial => { render(initial); recoverVoiceInput(); loadUpdates(); try { acceptPickedAttachments(await call('attachments.recover'), ''); } catch {} }).catch(e => toast(e.message));
})();
