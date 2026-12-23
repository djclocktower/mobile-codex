/* Invited agents: the + menu invite sheet, the right-hand participants panel and
   the Claude Code / Antigravity account cards. The chat itself stays in app.js. */
(() => {
  'use strict';
  const AGENTS = [
    {id:'claude', provider:'claude', name:'Claude', account:'Claude Code'},
    {id:'gemini', provider:'agy', name:'Gemini', account:'Antigravity (Gemini)'},
    {id:'local',provider:'local',name:'Local',account:'Local'},
  ];
  const EFFORTS = {none:'None', minimal:'Minimal', low:'Light', medium:'Medium', high:'High', xhigh:'Extra High', max:'Max', ultra:'Ultra'};
  const MODES = [{id:'chat', label:'Chat only'}, {id:'read', label:'Read project'}, {id:'write', label:'Edit project'}];
  const PROVIDER_STATE = {ready:'Connected', missing:'CLI installation required', login_required:'Sign-in required', unverified:'Status unavailable', unavailable:'Runtime check required', unsupported:'Update required', unchecked:'Not checked', installing:'Installing…', login:'Signing in…'};
  window.MobileCodexAgents = { init({call, getState, toast, show, close, closeAddMenu, closeFilePanel, openAccounts, openLinuxSettings, usageGauge, usageTime, agentAvatar}) {
    const t = window.MobileCodexLocale?.t || (text => text);
    const $ = id => document.getElementById(id);
    const el = (tag, text, cls) => { const e = document.createElement(tag); if (text != null) e.textContent = text; if (cls) e.className = cls; return e; };
    const btn = (text, fn, cls = 'secondary-button') => { const e = el('button', text, cls); e.type = 'button'; e.onclick = () => Promise.resolve().then(fn).catch(error => toast(error.message)); return e; };
    const catalog = [], expanded = new Set(), setupStates = new Map(), accountCards = new Map();
    let guide=null,updateGuide=null;
    let providerCheck = null, setupView = null, panelSignature = '', inviteSignature = '', historySignature='', clockState=null, clockReceivedAt=0;
    const providerOf = id => AGENTS.find(a => a.id === id)?.provider || id;
    const cap = id => id==='local'?{id:'local',state:(getState().localModels||[]).length?'ready':'unavailable',
      models:(getState().localModels||[]).map(m=>({id:m.key,label:m.label+' · '+m.model,efforts:[]}))}:catalog.find(c=>c.id===providerOf(id))||{};
    const inviteAgents=()=>AGENTS.filter(a=>a.id!=='local'||(getState().localModels||[]).length||agents().some(x=>x.id==='local'));
    const accountName = provider => AGENTS.find(a => a.provider === provider)?.account || provider;
    const agents = () => (getState().agents || []).filter(a => a.enabled !== false);
    const defaultsFor = id => {
      const models=cap(id).models||[],pref=getState().providerDefaults?.[providerOf(id)]||{};
      const model=pref.model?models.find(m=>m.id===pref.model):models.find(m=>m.isDefault)||models[0];
      const efforts=model?.efforts||[];
      return {model:pref.model||model?.id||'',effort:pref.effort|| (efforts.includes(model?.defaultEffort)?model.defaultEffort:efforts[0]||'')};
    };
    function mergeProviders(list) {
      for (const p of list || []) { const at = catalog.findIndex(c => c.id === p.id); if (at < 0) catalog.push(p); else catalog[at] = p; }
      renderAccounts(); renderPanel(); if (!$('invite-dialog').hidden && $('invite-dialog').open) renderInvite();
    }
    async function refreshProviders(force = false,provider) {
      if (providerCheck) return providerCheck;
      providerCheck = call('agents.providers.check', provider?{force,provider}:{force}).then(result => mergeProviders(result.providers)).catch(error => {
        for (const ui of accountCards.values()) { ui.status.textContent = t('Status check failed'); ui.detail.textContent = error.message; }
        $('invite-status').textContent = error.message;
        return error;
      }).finally(() => { providerCheck = null; renderAccounts(); });
      renderAccounts(); return providerCheck;
    }
    const setAgents = changes => call('chat.agents.set', {agents:changes});
    // A refused change (an agent still answering, live voice on, ...) must say why;
    // otherwise the next render quietly puts the old model back in the select.
    const changeAgent = changes => setAgents(changes).catch(error => { toast(error.message); panelSignature = ''; renderPanel(); });

    // ---- Selects ------------------------------------------------------------------
    function select(options, value, label) {
      const e = el('select'); e.setAttribute('aria-label', label);
      if (value && !options.some(o => o.id === value)) options = [...options, {id:value, label:value + ' · ' + t('Check model list')}];
      for (const o of options) { const opt = el('option', o.label); opt.value = o.id; e.append(opt); }
      e.addEventListener('blur', () => queueMicrotask(renderPanel));
      e.value = value || ''; return e;
    }
    function field(label, input) { const l = el('label', null, 'option-field agent-field'); l.append(el('span', label), input); return l; }
    function effortOptions(values, fallback) {
      return values.length ? values.map(id => ({id, label:EFFORTS[id] || id})) : [{id:'', label:t(fallback)}];
    }

    // ---- Participants panel ---------------------------------------------------------
    function duration(ms) {
      const sec=Math.max(0,Math.floor((Number(ms)||0)/1000));
      return Math.floor(sec/60)+':'+String(sec%60).padStart(2,'0');
    }
    function updateClocks() {
      if($('agents-panel')?.hidden)return;
      const clocks=getState().agentRun?.clocks||{};
      for(const host of document.querySelectorAll('[data-agent-clock]')){
        const id=host.dataset.agentClock,clock=clocks[id]||(id==='codex'?getState().codexClock:null);
        host.hidden=!clock;
        if(clock)host.textContent=t(id==='codex'?'Elapsed {time}':'Work time {time}',{time:duration(Number(clock.ms)+(clock.running?Math.max(0,performance.now()-clockReceivedAt):0))});
      }
    }
    window.setInterval(updateClocks,1000);
    function invocationAccount(row,state){
      const agent=row.agent==='codex'?'Codex':row.agent==='claude'?'Claude':row.agent==='gemini'?'Gemini':row.agent;
      const account=(state.accounts||[]).find(a=>a.key&&a.key===row.accountKey);
      return agent+(account?' · '+(account.label||account.email||''):row.agent==='codex'&&row.accountKey?' · '+row.accountKey.slice(0,10):'');
    }
    function renderInvocationHistory() {
      const panel=$('agents-panel'),state=getState();
      if(!panel||panel.hidden)return;
      let host=$('agent-invocation-history');
      if(!host){
        host=el('details',null,'agent-invocation-history');host.id='agent-invocation-history';
        host.append(el('summary'),el('div',null,'agent-invocation-body'));
        $('agents-list').after(host);
      }
      const rows=Array.isArray(state.invocations)?state.invocations:[];
      const key=JSON.stringify([state.threadId,rows,state.accounts,window.MobileCodexLocale?.language?.()]);
      if(key===historySignature)return;historySignature=key;
      host.querySelector('summary').textContent=t('Invocation history · last {count}',{count:rows.length});
      const body=host.querySelector('.agent-invocation-body');body.replaceChildren();
      if(!rows.length){body.append(el('p',t('No recorded invocations.'),'muted'));return;}
      const counts=new Map();
      for(const row of rows){const label=invocationAccount(row,state),key=row.agent+'|'+(row.accountKey||'');const current=counts.get(key)||{label,n:0,user:0,peer:0};current.n++;if(row.callers?.includes('user'))current.user++;else if(row.callers?.length)current.peer++;counts.set(key,current);}
      for(const v of counts.values())body.append(el('p',v.label+' · '+t('{count} invocations',{count:v.n})+' · '+t('User {user} / peer {peer}',{user:v.user,peer:v.peer}),'agent-invocation-summary'));
      const list=el('div',null,'agent-invocation-rows'),statusLabels={running:'Running',completed:'Done',failed:'Failed',interrupted:'Stop',unknown:'Outcome unknown'};
      const callers={user:t('User'),codex:'Codex',claude:'Claude',gemini:'Gemini'};
      for(const row of rows){
        const item=el('div',null,'agent-invocation-row');
        const source=(row.callers||[]).map(id=>callers[id]).filter(Boolean).join(', ');
        const date=new Date(Number(row.startedAt));const when=Number.isFinite(date.getTime())?date.toLocaleString(window.MobileCodexLocale?.language?.()):'';
        item.append(el('strong',invocationAccount(row,state)),el('small',[when,t(statusLabels[row.status]||'Outcome unknown'),source?t('Called by {name}',{name:source}):'',Number.isFinite(row.workMs)?duration(row.workMs):''].filter(Boolean).join(' · ')));
        if(row.tools?.length)item.append(el('small','Tool requests · '+row.tools.map(name=>name.replace(/^mobile_/,'').replaceAll('_',' ')).join(', ')));
        list.append(item);
      }
      body.append(list);
    }
    function status(id) {
      const run = getState().agentRun;
      if (run?.active?.includes(id) || run?.current === id) return run?.states?.[id] || 'responding';
      if (run?.queue?.includes(id)) return 'queued';
      return 'idle';
    }
    const STATUS_LABEL = {responding:'Responding', working:'Working', waiting:'Waiting to work', approval:'Awaiting approval', queued:'Waiting for turn', idle:'Idle'};
    function avatar(id, name) { return agentAvatar(id, name); }
    function codexSettings() {
      const state = getState(), box = el('div', null, 'agent-settings');
      const models = (state.models || []).filter(m => !m.hidden).map(m => ({id:m.model || m.id, label:m.displayName || m.model || m.id}));
      const model = select(models.length ? models : [{id:'', label:t('Load model list')}], $('model').value, t('Codex model'));
      model.disabled = !models.length;
      model.onchange = () => { $('model').value = model.value; $('model').dispatchEvent(new Event('change')); panelSignature = ''; renderPanel(); };
      const effort = el('select'); effort.setAttribute('aria-label', t('Codex reasoning'));
      for (const option of $('effort').options) { const copy = el('option', option.textContent); copy.value = option.value; effort.append(copy); }
      effort.value = $('effort').value; effort.disabled = $('effort').disabled;
      effort.onchange = () => { $('effort').value = effort.value; $('effort').dispatchEvent(new Event('change')); };
      const approval = select([...$('approval-mode').options].map(o => ({id:o.value, label:o.textContent})), state.approvalMode || 'auto-review', t('Codex approval mode'));
      approval.disabled = !!state.busy || !!state.fullTeamAccess;
      approval.onchange = () => { $('approval-mode').value = approval.value; $('approval-mode').dispatchEvent(new Event('change')); };
      box.append(field(t('Model'), model), field(t('Reasoning'), effort), field(t('Approval handling'), approval), el('small', state.fullTeamAccess?t('Full tool access is on in the chat menu.'):t('Applies to Codex in all chats.'), 'muted'));
      return box;
    }
    // Google decides per account which models the CLI lists, and the CLI refuses any other. A list with
    // Gemini 4's free models but no Neon means this sign-in has no paid plan as far as Google is concerned.
    function planHint(info) {
      const has = family => (info.models || []).some(m => m.id.startsWith('gemini-4-' + family));
      return info.id === 'agy' && info.state === 'ready' && (has('hydrogen') || has('helium')) && !has('neon')
        ? 'Google is not offering Gemini 4 Neon to this sign-in. It needs a paid Google AI Pro or Ultra plan on the Google account used here. If another account has the plan, choose Sign in again under Accounts and pick that one.' : '';
    }
    function agentSettings(agent) {
      const box = el('div', null, 'agent-settings'), info = cap(agent.id), available = info.models || [];
      const model = select(available.length ? available.map(m => ({id:m.id, label:agent.id==='local'?m.label:m.label && m.label !== m.id ? m.label + ' · ' + m.id : m.id}))
        : [{id:'', label:t(info.state === 'ready' ? 'Could not load models' : 'Sign in to load models')}], agent.model, agent.name + ' ' + t('Model'));
      model.disabled = !available.length;
      const chosen = available.find(m => m.id === (agent.model || model.value)), values = chosen?.efforts || [];
      const effort = select(effortOptions(values, agent.provider === 'agy' ? 'Included in the model choice' : chosen?.effortSupported === false ? 'Reasoning level not adjustable' : 'Reasoning settings unavailable'), agent.effort, agent.name + ' ' + t('Reasoning'));
      effort.disabled = !values.length;
      const mode = select((agent.id==='local'?MODES.slice(0,1):MODES).map(m => ({id:m.id, label:t(m.label)})), agent.mode || 'chat', agent.name + ' ' + t('Permission'));
      const approvalOptions = [{id:'ask', label:t('Ask me')}];
      if (agent.provider === 'claude' && info.state === 'ready' && info.nativeAutoReview && !info.autoReviewUnavailableModels?.includes(agent.model))
        approvalOptions.push({id:'auto-review', label:t('Auto review')});
      approvalOptions.push({id:'allow-all', label:t('Allow all')});
      const approvalValue = agent.approvalMode || 'ask', supported = approvalOptions.some(o => o.id === approvalValue);
      if (!supported) approvalOptions.unshift({id:'', label:t('Choose approval mode')});
      const approval = select(approvalOptions, supported ? approvalValue : '', agent.name + ' ' + t('Approval handling'));
      mode.disabled=!!getState().fullTeamAccess;
      approval.disabled = mode.disabled || agent.mode !== 'write';
      approval.onchange = () => { if (approval.value) return changeAgent([{id:agent.id, approvalMode:approval.value}]); };
      model.onchange = () => {
        const next = available.find(m => m.id === model.value), levels = next?.efforts || [];
        return changeAgent([{id:agent.id, model:model.value, effort:levels.includes(agent.effort) ? agent.effort : levels.includes(next?.defaultEffort) ? next.defaultEffort : levels[0] || ''}]);
      };
      effort.onchange = () => changeAgent([{id:agent.id, effort:effort.value}]);
      mode.onchange = () => { approval.disabled = mode.value !== 'write'; return changeAgent([{id:agent.id, mode:mode.value}]); };
      const remove = btn(t('Remove from chat'), () => setAgents([{id:agent.id, enabled:false}]), 'secondary-button agent-remove');
      box.append(field(t('Model'),model));
      if(planHint(info))box.append(el('p',t(planHint(info)),'agent-warning'),btn(t('Connect account'),openAccounts));
      if(agent.alias)box.append(el('small','@'+agent.alias,'muted'));
      if(agent.id!=='local'){
        box.append(field(t('Reasoning'),effort));
        if(getState().fullTeamAccess)box.append(el('small','Full tool access is on in the chat menu.','muted'));
        else box.append(field(t('Permission'),mode),field(t('Approval handling'),approval));
      }
      else box.append(el('small',t('Local models are chat-only.'),'muted'));
      if (info.state && info.state !== 'ready') box.append(el('p', t(PROVIDER_STATE[info.state] || 'Not checked') + (info.reason ? ' · ' + info.reason : ''), 'agent-warning'), btn(t('Connect account'), openAccounts));
      box.append(remove);
      return box;
    }
    function card(id, name, detail, settings) {
      const section = el('section', null, 'agent-card'), current = status(id);
      section.dataset.agent = id; section.dataset.status = current;
      const row = el('button', null, 'agent-row'); row.type = 'button'; row.setAttribute('aria-expanded', String(expanded.has(id)));
      const copy = el('span', null, 'agent-copy'); copy.append(el('strong', name), el('small', [t(STATUS_LABEL[current]), detail].filter(Boolean).join(' · ')));
      const clock=el('small',null,'agent-work-time');clock.dataset.agentClock=id;clock.hidden=true;copy.append(clock);
      const chevron = document.createElementNS('http://www.w3.org/2000/svg', 'svg'), use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
      use.setAttribute('href', '#i-down'); chevron.append(use); chevron.setAttribute('class', 'agent-chevron'); chevron.setAttribute('aria-hidden', 'true');
      row.append(avatar(id, name), copy, chevron);
      row.onclick = () => { if (expanded.has(id)) expanded.delete(id); else expanded.add(id); panelSignature = ''; renderPanel(); };
      section.append(row); if (expanded.has(id)) section.append(settings());
      return section;
    }
    function renderAvatars() {
      const target = $('agents-avatars'); if (!target) return;
      target.replaceChildren(avatar('codex',getState().codexName||'Codex'), ...agents().map(a => avatar(a.id, a.name)));
      $('agents-toggle').classList.toggle('grouped', agents().length > 0);
    }
    function renderPanel() {
      renderAvatars();
      const panel = $('agents-panel'); if (!panel || panel.hidden) return;
      const state = getState(); renderInvocationHistory();
      if(clockState!==state){clockState=state;clockReceivedAt=performance.now();}
      const signature = JSON.stringify([state.threadId, state.agents, state.agentRun, !!state.codexClock,state.localModels,state.codexName, state.approvalMode, state.fullTeamAccess, state.busy, catalog, state.models?.length, $('model').value, $('effort').value, [...expanded], window.MobileCodexLocale?.language?.()]);
      // Never rebuild a select the user is operating.
      if (signature === panelSignature || (panel.contains(document.activeElement) && document.activeElement.tagName === 'SELECT')) { updateClocks(); return; }
      panelSignature = signature;
      const modelName = id => (state.models || []).find(m => (m.model || m.id) === id)?.displayName || id;
      const list = [card('codex', state.codexName||'Codex', modelName($('model').value), codexSettings)];
      for (const agent of agents()) list.push(card(agent.id, agent.name, (agent.id==='local'?cap(agent.id).models?.find(m=>m.id===agent.model)?.label||t('Registered local model not found.'):agent.model) || t(PROVIDER_STATE[cap(agent.id).state] || 'Not checked'), () => agentSettings(agent)));
      $('agents-list').replaceChildren(...list); updateClocks();
      $('agents-invite').disabled = inviteAgents().every(a => agents().some(x => x.id === a.id));
    }
    function setPanelOpen(open) {
      $('agents-panel').hidden = !open; $('agents-toggle').setAttribute('aria-expanded', String(open));
      if (open) { closeFilePanel(); panelSignature = ''; renderPanel(); if (!catalog.length) refreshProviders(); }
    }

    // ---- Invite sheet -----------------------------------------------------------------
    const picks = new Map();
    function renderInvite() {
      const joined = new Set(agents().map(a => a.id)), workspace = getState().workspace;
      const signature = JSON.stringify([catalog,getState().localModels,getState().providerDefaults,[...joined],[...picks],workspace?.selected,!!providerCheck]);
      if (signature === inviteSignature) return; inviteSignature = signature;
      const rows = inviteAgents().map(agent => {
        const info = cap(agent.id), ready = info.state === 'ready' && (agent.id!=='local'||info.models.some(m=>m.id===defaultsFor(agent.id).model)), inside = joined.has(agent.id), pick = picks.get(agent.id);
        const row = el('div', null, 'invite-row'); row.dataset.agent = agent.id;
        const check = el('input'); check.type = 'checkbox'; check.id = 'invite-' + agent.id; check.checked = inside || !!pick; check.disabled = inside || !ready;
        check.onchange = () => { if (check.checked) picks.set(agent.id, {mode:agent.id==='local'?'chat':workspace?.selected ? 'read' : 'chat'}); else picks.delete(agent.id); renderInvite(); };
        const label = el('label', null, 'invite-label'); label.htmlFor = check.id;
        const copy = el('span', null, 'agent-copy');
        copy.append(el('strong',getState().providerDefaults?.[agent.provider]?.name||agent.name), el('small', inside ? t('In this chat') : ready ? ((agent.id==='local'?info.models.find(m=>m.id===defaultsFor(agent.id).model)?.label:defaultsFor(agent.id).model)||t('Load model list')) : t(providerCheck && !info.state ? 'Checking status…' : PROVIDER_STATE[info.state] || 'Not checked')));
        label.append(check, avatar(agent.id, agent.name), copy); row.append(label);
        if (!ready && !inside && agent.id!=='local') row.append(btn(t('Connect account'), () => { close('invite-dialog'); openAccounts(); }, 'secondary-button invite-connect'));
        if (pick) {
          const mode = select((agent.id==='local'?MODES.slice(0,1):MODES).map(m => ({id:m.id, label:t(m.label)})), pick.mode, agent.name + ' ' + t('Permission'));
          mode.onchange = () => { pick.mode = mode.value; };
          if(!getState().fullTeamAccess)row.append(field(t('Permission'), mode));
        }
        return row;
      });
      $('invite-list').replaceChildren(...rows);
      $('invite-confirm').disabled = !picks.size;
      if (!providerCheck) $('invite-status').textContent = picks.size ? '' : t('Choose agents to invite.');
    }
    async function openInvite() {
      closeAddMenu(); if(guide)return guide(); picks.clear(); inviteSignature = ''; $('invite-status').textContent = t('Checking connections…');
      show('invite-dialog'); renderInvite();
      await refreshProviders(); inviteSignature = ''; renderInvite();
    }
    async function confirmInvite() {
      const changes = [...picks].map(([id, pick]) => ({id, ...defaultsFor(id), mode:pick.mode, enabled:true}));
      if (!changes.length) return;
      $('invite-confirm').disabled = true;
      try { await setAgents(changes); close('invite-dialog'); toast(t('Invited {names} to the chat.', {names:changes.map(c => AGENTS.find(a => a.id === c.id).name).join(', ')})); }
      finally { $('invite-confirm').disabled = !picks.size; }
    }

    // ---- Account cards and CLI setup (Settings → Account) ------------------------------
    const providerIds = ['claude', 'agy'];
    function setupState(id) { if (!setupStates.has(id)) setupStates.set(id, {running:false, text:'', screen:null, loginLink:null, action:'login'}); return setupStates.get(id); }
    /** Claude's /usage rows are English sentences; name the common ones in the app's language. */
    function usageLabel(label) {
      if (/^current session$/i.test(label)) return t('Current session');
      const week = label.match(/^current week \((.+)\)$/i);
      if (week) return t('This week') + ' · ' + (/^all models$/i.test(week[1]) ? t('All models') : week[1]);
      return label;
    }
    /** Usage limits a provider reported while checking its status (both CLIs print them for /usage). */
    function usageRows(info) {
      if (info.state !== 'ready' || !Array.isArray(info.usage)) return [];
      return info.usage.filter(u => Number.isFinite(u.remainingPercent)).map(u => {
        const seconds = Math.floor(Date.parse(u.resetsAt) / 1000), resetTime = Number.isSafeInteger(seconds) ? usageTime(seconds) : '';
        // Claude's session is its 5-hour window.
        const limit = String(u.limit || ''), duration = /week/i.test(limit) ? t('Weekly limit') : /session|5.?hour|five.?hour/i.test(limit) ? t('5-hour limit') : /day|daily/i.test(limit) ? t('Daily limit') : t('Usage limits');
        return {label:usageLabel(String(u.label || '')), remaining:Math.max(0, Math.min(100, u.remainingPercent)), resetTime,
          reset:u.resetText ? t('Resets {time}', {time:String(u.resetText)}) : t('Reset time unavailable'), duration};
      });
    }
    function renderAccounts() { for (const [id, ui] of accountCards) {
      const info = catalog.find(c => c.id === id) || {}, progress = setupState(id), name = accountName(id);
      ui.status.textContent = t(progress.running ? (progress.action === 'install' ? 'Installing…' : 'Signing in…') : PROVIDER_STATE[info.state] || 'Not checked');
      ui.detail.textContent = info.reason || t(planHint(info)) || info.version || t('Check installation and sign-in status.');
      // The card already names the provider; the button says only what it does.
      ui.login.textContent = t(progress.running ? 'View progress' : info.state === 'ready' ? 'Sign in again' : 'Sign in');
      ui.login.setAttribute('aria-label', name + ' ' + ui.login.textContent);
      ui.install.setAttribute('aria-label', name + ' ' + t('Install / update CLI'));
      if(id==='agy')ui.install.hidden=!progress.running&&['ready','login_required'].includes(info.state);
      ui.login.disabled = !progress.running && info.state === 'missing'; ui.install.disabled = progress.running;
      ui.refresh.disabled = !!providerCheck || progress.running;
      ui.usage.replaceChildren(...usageRows(info).map(usageGauge)); ui.usage.hidden = !ui.usage.childElementCount;
    } }
    function mountAccounts() {
      const profiles = document.querySelector('.account-profiles-card'); if (!profiles) return;
      const container = el('div', null, 'provider-accounts'); container.id = 'provider-accounts'; profiles.after(container);
      for (const id of providerIds) {
        const name = accountName(id), card = el('section', null, 'devtools-card provider-account'); card.dataset.provider = id;
        const heading = el('div', null, 'card-heading'), copy = el('span'), label = el('strong', name), state = el('small');
        label.id = 'account-' + id + '-title'; state.id = 'account-' + id + '-status'; state.setAttribute('role', 'status'); copy.append(label, state);
        card.setAttribute('aria-labelledby', label.id);
        const refresh = btn(t('Check status'), () => refreshProviders(true)); refresh.setAttribute('aria-label', name + ' ' + t('Check status')); heading.append(copy, refresh);
        const detail = el('p', null, 'muted'), actions = el('div', null, 'provider-account-actions');
        const login = btn(t('Sign in'), () => setup(id, 'login'), 'primary-button'), install = btn(t('Install / update CLI'), () => setup(id, 'install'));
        login.id = 'account-' + id + '-login'; install.id = 'account-' + id + '-install'; actions.append(login, install);
        const usage = el('div', null, 'usage-limits provider-usage'); usage.id = 'account-' + id + '-usage'; usage.hidden = true;
        card.append(heading, detail, usage, actions); container.append(card); accountCards.set(id, {status:state, detail, login, install, refresh, usage});
      }
      const prerequisite = el('div', null, 'provider-account-prerequisite');
      prerequisite.append(el('p', t('Claude Code and Antigravity require the in-app Linux environment to be installed and enabled.'), 'muted'), btn(t('Linux settings'), openLinuxSettings));
      container.append(prerequisite); renderAccounts();
    }
    function setupDialog(label) {
      const d = el('dialog', null, 'agent-setup-dialog'), top = el('div', null, 'dialog-head'), h = el('h2', label);
      top.append(h, btn(t('Close'), () => d.close())); d.append(top); d.setAttribute('aria-label', label);
      document.body.append(d); d.addEventListener('close', () => d.remove()); d.showModal(); return d;
    }
    function drawSetup() {
      if (!setupView) return;
      const {id, output, links, entry, inputButtons, pageButtons, codeHint, stop, retry, summary, finish} = setupView, progress = setupState(id);
      const terminalText = progress.screen === null ? progress.text
        : progress.screen + (progress.running ? '' : '\n' + progress.text);
      if (output.textContent !== terminalText) {
        const scroll = output.scrollTop;
        output.textContent = terminalText;
        output.scrollTop = progress.screen === null || !progress.running ? output.scrollHeight : scroll;
      }
      summary.textContent = t(progress.running ? (progress.action === 'install' ? 'Respond below when the installer asks a question.' : 'Sign in through your browser and enter the code if requested. After the first-run setup, tap \'Finish sign-in\'.') : 'Finished. Check the connection status in Accounts.');
      if(setupView.guided&&progress.nextLogin){
        summary.textContent=progress.nextLogin;
        links.replaceChildren();
        for(const el of [setupView.inputField,setupView.sendInput,codeHint,stop,retry,finish,setupView.dialog.querySelector('details'),setupView.meter])el.hidden=true;
        setupView.google.hidden=false;
        return;
      }
      if(setupView.guided&&progress.verifying){
        summary.textContent='Checking your connection…';
        links.replaceChildren();
        for(const el of [setupView.inputField,setupView.sendInput,codeHint,stop,retry,finish,setupView.dialog.querySelector('details')])el.hidden=true;
        setupView.meter.hidden=false;
        return;
      }
      if(setupView.guided){
        const install=progress.action==='install',failed=!progress.running;
        summary.textContent=failed?'Setup ended. Return to Agents to check the connection.':install?'Installing on this phone. If the installer asks a question, use the controls below.':id==='agy'?'Choose Google sign-in with the arrows and Enter if asked. Open the browser link, finish setup, then tap Finish and check sign-in.':'Sign in with your Claude subscription in the browser. Return here to finish.';
        const details=setupView.dialog.querySelector('details');
        details.hidden=false;
        stop.hidden=false;
        setupView.meter.hidden=!(install&&progress.running);
        const prompt=install&&/(?:\[y\/n\]|\(y\/n\)|\?\s*$|press enter)/i.test(terminalText.trim().slice(-180));
        if(failed||prompt||(progress.screen&&id==='agy'&&!progress.loginLink))details.open=true;
        setupView.inputField.hidden=failed||install&&!details.open;
        setupView.sendInput.hidden=setupView.inputField.hidden;
        details.ontoggle=()=>{
          if(install&&setupView?.id===id&&!progress.verifying)setupView.sendInput.hidden=setupView.inputField.hidden=!progress.running||!details.open;
        };
        if(progress.running&&!install&&progress.loginLink&&!setupView.presented){
          setupView.presented=true;details.open=false;
        }
      }
      entry.disabled = !progress.running; for (const button of inputButtons) button.disabled = !progress.running; stop.disabled = !progress.running; retry.hidden = progress.running;
      // agy stays open as an agent after signing in; finishing closes it and rechecks the account.
      finish.hidden = !progress.running || progress.action !== 'login';
      const pager = progress.running && id === 'agy' && /shift\+up\/down\s+Navigate/i.test(terminalText);
      for (const button of pageButtons) button.hidden = !pager;
      // OSC links stay in memory only. Never open a guessed URL from the AGY screen.
      const urls = !progress.running || progress.action !== 'login' ? []
        : id === 'agy' ? (progress.loginLink ? [progress.loginLink] : [])
        : signInUrls(terminalText);
      codeHint.hidden = setupView.guided ? progress.action!=='login'||!progress.running : id !== 'agy' || !urls.length;
      if(setupView.guided&&progress.action==='login'&&progress.running&&!urls.length&&!progress.screen){
        summary.textContent='Preparing the browser link… Open Setup details if a choice is required.';
      }
      if(setupView.guided&&progress.running&&progress.action==='login'){
        const showEntry=urls.length>0||/paste|enter (?:the )?code/i.test(terminalText);
        setupView.sendInput.hidden=setupView.inputField.hidden=codeHint.hidden=!showEntry;
        if(showEntry)summary.textContent=id==='agy'?'Open Google sign-in. Return here with the code, then finish any remaining prompts.':'Choose your Claude subscription in the browser. Return here if you receive a code.';
        finish.hidden=!showEntry&&id!=='agy';
      }
      links.replaceChildren(...urls.slice(-2).map(url => {
        const row = el('div', null, 'provider-login-link');
        const copy = btn(t('Copy address'), async () => { await call('ui.copyCode', {code:url}); toast(t('Sign-in address copied.')); });
        const open=btn(setupView.guided?'Open sign-in page':t('Sign in through browser'), async()=>{
          try{await call('ui.providerLoginBrowser',{url});}catch(error){summary.textContent=error.message;}
        },'primary-button');
        row.append(open,copy,el('small', new URL(url).host,'muted'));
        return row;
      }));
    }
    /** Sign-in URLs in CLI output. A URL that a terminal wrapped onto the following lines is joined back. */
    function signInUrls(text) {
      const lines = String(text).replace(/\r/g, '').split('\n'), found = [];
      const separator = line => /^\s*[-─━═_]{3,}\s*$/.test(line);
      for (let i = 0; i < lines.length; i++) {
        if (separator(lines[i])) {
          let end = i + 1;
          while (end < lines.length && !separator(lines[end])) end++;
          // agy wraps its URL, including blank lines, between horizontal rules.
          // Wait for the closing rule so a partial streaming chunk cannot be opened.
          if (end === lines.length) break;
          const url = lines.slice(i + 1, end).join('').replace(/\s/g, '');
          if (/^https:\/\/[^<>"'\x1b]+$/.test(url)) {
            try { if (new URL(url).protocol === 'https:') found.push(url); } catch {}
            i = end;
          } else i = end - 1; // Adjacent rules or a heading may precede the URL block.
          continue;
        }
        const match = lines[i].match(/https:\/\/[^\s<>"'\x1b]+/); if (!match) continue;
        let part = match[0], url = part;
        // Join only while the URL ran to the end of its line and the next line holds URL characters alone.
        while (lines[i].trimEnd().endsWith(part) && /^[A-Za-z0-9\-._~:/?#[\]@!$&()*+,;=%]+$/.test(lines[i + 1] || '')) { part = lines[++i]; url += part; }
        try { if (new URL(url).protocol === 'https:') found.push(url); } catch {}
      }
      return [...new Set(found)];
    }
    function agyOAuthLink(value) {
      if (typeof value !== 'string' || value.length > 4096 ||
          !value.startsWith('https://accounts.google.com/o/oauth2/auth?') ||
          /[^!-~]|[<>"']/.test(value)) return null;
      try {
        const url = new URL(value), q = url.searchParams;
        const one = key => q.getAll(key).length === 1 && q.get(key);
        return !url.hash && one('redirect_uri') === 'https://antigravity.google/oauth-callback' &&
          one('response_type') === 'code' && one('code_challenge_method') === 'S256' &&
          ['client_id', 'state', 'code_challenge', 'scope'].every(one) ? value : null;
      } catch { return null; }
    }
    async function startSetup(id, action) {
      const progress = setupState(id); if (progress.running||progress.verifying) return;
      Object.assign(progress, {action, nextLogin:null, running:true, screen:null, loginLink:null, text:t(action === 'install' ? 'Starting CLI installation.' : 'Starting sign-in.') + '\n'}); renderAccounts(); drawSetup();
      try { await call('agents.provider.' + action, {provider:id}); }
      catch (error) { progress.running = false; progress.text += '\n' + error.message; renderAccounts(); drawSetup(); }
    }
    async function setup(id, action, guided=false) {
      if(id==='agy'&&action==='install'){
        guided=true;
        if(cap(id).state==='login_required')action='login';
        else if(cap(id).state==='ready'&&cap(id).auth==='signed_in'){
          toast('Gemini is already connected.');return;
        }
      }
      if (setupView) setupView.dialog.close();
      const progress = setupState(id), activeAction = progress.running ? progress.action : action, name = accountName(id);
      const d = setupDialog(t(activeAction === 'install' ? 'Install {provider}' : 'Sign in to {provider}', {provider:name}));
      const output = el('pre', null, 'agent-terminal'), links = el('div', null, 'provider-login-links'), summary = el('p', null, 'muted');
      output.id = 'agent-setup-output'; output.setAttribute('aria-live', 'polite'); links.id = 'agent-login-links';
      const entry = el('input'); entry.type = activeAction === 'install' ? 'text' : 'password'; entry.autocomplete = 'off'; entry.autocapitalize = 'off'; entry.spellcheck = false;
      entry.placeholder = t(activeAction === 'install' ? 'For example: y or n' : 'Sign-in code or terminal input');
      const send = text => call('agents.provider.input', {provider:id, text});
      const submit = async () => { const text = entry.value; await send(text.replace(/[\r\n]+$/, '') + '\n'); entry.value = '';
        if(guided&&activeAction==='login'&&text&&progress.running){
          summary.textContent='Code sent. Wait for confirmation and complete any remaining prompts.';
          if(id==='agy')d.querySelector('details').open=true;
        } };
      const sendInput = btn(t('Send input'), submit), enter = btn('Enter', () => send('\n')), stop = btn(t('Cancel / stop'), () => call('agents.provider.stop', {provider:id})), retry = btn(t('Try again'), () => startSetup(id, activeAction));
      const yes = btn('y', () => send('y\n')), no = btn('n', () => send('n\n'));
      const up = btn('↑', () => send('\x1b[A')), down = btn('↓', () => send('\x1b[B'));
      up.setAttribute('aria-label', t('Previous item')); down.setAttribute('aria-label', t('Next item'));
      const tab = btn('Tab', () => send('\t')), escape = btn('Esc', () => send('\x1b'));
      const pageUp = btn(t('Scroll up'), () => send('\x1b[1;2A')), pageDown = btn(t('Scroll down'), () => send('\x1b[1;2B'));
      const quickInputs = el('div', null, 'provider-terminal-keys'); quickInputs.append(yes, no, up, down, tab, enter, escape, pageUp, pageDown); yes.hidden = no.hidden = activeAction !== 'install';
      entry.onkeydown = e => {
        if (e.isComposing || e.defaultPrevented) return;
        const choice = e.key === 'ArrowUp' ? up : e.key === 'ArrowDown' ? down : null;
        if (choice && id === 'agy' && activeAction === 'login' && !entry.value &&
            !e.altKey && !e.ctrlKey && !e.metaKey) {
          const button = e.shiftKey ? (choice === up ? pageUp : pageDown) : choice;
          if (!button.hidden) { e.preventDefault(); button.click(); }
        } else if (e.key === 'Enter') {
          e.preventDefault(); submit().catch(error => toast(error.message));
        }
      };
      const inputField = el('label', null, 'option-field'); inputField.append(el('span', t(activeAction === 'install' ? 'Installer input' : 'Sign-in input')), entry);
      const finish = btn(t('Finish sign-in'), () => call('agents.provider.stop', {provider:id}), 'primary-button agent-finish');
      const codeHint = el('p', t('If your browser gives you an authorization code, paste it into the sign-in field below.'), 'muted');
      codeHint.hidden = true;
      d.append(summary, links, output, quickInputs, codeHint, inputField, sendInput, finish, stop, retry, btn(t('Linux settings'), () => { d.close(); openLinuxSettings(); }));
      if(guided){
        d.classList.add('ens-provider');
        const title=activeAction==='install'?'Install '+name:'Sign in to '+(id==='agy'?'Gemini':'Claude');
        d.querySelector('h2').textContent=title;d.setAttribute('aria-label',title);
        d.lastElementChild.remove();
        const details=el('details');details.append(el('summary','Setup details'),output,quickInputs);
        d.insertBefore(details,codeHint);
        inputField.firstElementChild.textContent=activeAction==='install'?'Only if the installer asks':'Code from the browser';
        entry.placeholder=activeAction==='install'?'Type your answer':'Paste the one-time code';
        sendInput.textContent=activeAction==='install'?'Send answer':'Submit code';
        finish.textContent='Finish and check sign-in';
        stop.textContent='Cancel setup';
        codeHint.textContent='If the browser gives you a code, paste it below. Never enter your password here.';
      }
      const meter=el('progress');meter.hidden=true;meter.setAttribute('aria-label','Setup progress');
      if(guided)summary.after(meter);
      const google=btn('Sign in with Google',()=>setup('agy','login',true),'primary-button');
      google.hidden=true;
      if(guided&&id==='agy'&&activeAction==='install')d.append(google);
      const view = {id, google, meter, guided, inputField, sendInput, dialog:d, output, links, entry, inputButtons:[sendInput, enter, yes, no, up, down, tab, escape, pageUp, pageDown], pageButtons:[pageUp, pageDown], codeHint, stop, retry, summary, finish}; setupView = view;
      d.addEventListener('close', () => { entry.value = ''; if (setupView === view) setupView = null; });
      if(progress.running||progress.verifying)drawSetup();else await startSetup(id, action);
      updateGuide?.();
    }

    // ---- Wiring -------------------------------------------------------------------------------
    $('composer-invite').addEventListener('click', () => openInvite().catch(error => toast(error.message)));
    $('agents-invite').addEventListener('click', () => openInvite().catch(error => toast(error.message)));
    $('invite-confirm').addEventListener('click', () => confirmInvite().catch(error => toast(error.message)));
    $('agents-toggle').addEventListener('click', () => setPanelOpen($('agents-panel').hidden));
    $('agents-close').addEventListener('click', () => setPanelOpen(false));
    $('files-toggle').addEventListener('click', () => { if (!$('agents-panel').hidden) setPanelOpen(false); }, true);
    $('agents-panel').addEventListener('keydown', e => { if (e.key === 'Escape') { setPanelOpen(false); $('agents-toggle').focus(); } });
    mountAccounts();
    mergeProviders(getState().agentProviders);

    function event(name, data) {
      if (name === 'agents.error') toast(data.message);
      if (name === 'agents.providers') mergeProviders(data.providers);
      if (name === 'agents.setup' && providerIds.includes(data.provider)) {
        const progress = setupState(data.provider);
        if (data.kind === 'inputResult') {
          if (data.ok === false && data.reason === 'input_queue_full' && setupView?.id === data.provider)
            toast(t('Terminal input queue is full. Try again shortly.'));
          return;
        }
        if (data.kind === 'started') { progress.running = true; progress.action = data.action; progress.loginLink = null; }
        if (data.kind === 'exit') {
          progress.running=false;progress.loginLink=null;
          const view=setupView?.id===data.provider&&setupView.guided?setupView:null;
          const installed=data.provider==='agy'&&progress.action==='install'&&
            (data.code===0||/already installed/i.test(progress.text));
          if(view){view.entry.value='';progress.verifying=true;}
          const verify=async()=>{
            if(providerCheck)await providerCheck;
            const failure=await refreshProviders(true,data.provider);
            progress.verifying=false;
            if(view&&setupView===view){
              const info=cap(data.provider);
              const state=info.state;
              const packageError=/could not fully load metadata|invalid or corrupted package|failed to prepare transaction/i.test(progress.text);
              if(!packageError&&data.provider==='agy'&&progress.action==='install'&&
                 (state==='login_required'||(installed&&!['missing','unsupported','unavailable'].includes(state)&&(failure||state!=='ready'||info.auth!=='signed_in')))){
                progress.nextLogin=state==='login_required'?'Gemini is installed. Sign in with your Google account.':'Gemini is installed. We couldn’t verify your account. Sign in with Google to continue.';
                progress.text='';progress.screen=null;drawSetup();
              }else if(!failure&&!packageError&&((state==='ready'&&info.auth==='signed_in')||(progress.action==='install'&&state==='login_required'))){
                progress.text='';progress.screen=null;
                view.dialog.close();
              }else{
                drawSetup();
                if(packageError){
                  view.retry.hidden=true;
                  view.summary.textContent=getState().linux?.separateAgents?'The fresh Linux package installation failed before sign-in. Keep the setup details for troubleshooting.':'The Linux package installation failed before sign-in. Close this window and choose Repair agent tools under Agents.';
                }else view.summary.textContent='Couldn’t confirm setup. Check the details below, then retry or close to go back to Agents.';
              }
            }
            updateGuide?.();
          };
          verify().catch(error=>toast(error.message));
        }
        if (data.kind === 'screen') progress.screen = String(data.text || '').slice(-24000);
        else if (data.kind === 'loginLink') {
          if (data.provider === 'agy' && progress.running && progress.action === 'login') {
            const link = agyOAuthLink(data.url);
            if (link) progress.loginLink = link;
          }
        } else progress.text = (progress.text + (data.text || (data.kind === 'exit' ? '\n' + t('Exit code: ') + data.code : ''))).slice(-24000);
        renderAccounts(); if (setupView?.id === data.provider) drawSetup();
      }
    }
    /** Participants in a mention autocomplete: everyone in this chat, then @all. */
    function mentionChoices(query) {
      if (!agents().length) return [];
      const members=[{id:'codex',name:getState().codexName||'Codex',alias:getState().codexAlias},...agents()];
      const people=[...members.flatMap(a=>[{id:a.id,name:a.name},...(a.alias?[{id:a.alias,name:a.name}]:[])]),{id:'all',name:t('Everyone')}];
      const q = String(query || '').toLowerCase();
      return people.filter(p => !q || p.id.startsWith(q) || p.name.toLowerCase().startsWith(q));
    }
    function render() {
      if (getState().agentProviders?.length) for (const p of getState().agentProviders) if (!catalog.some(c => c.id === p.id && JSON.stringify(c) === JSON.stringify(p))) { mergeProviders(getState().agentProviders); break; }
      renderPanel(); if($('invite-dialog')?.open)renderInvite();
    }
    function localize() { document.getElementById('provider-accounts')?.remove(); accountCards.clear(); mountAccounts(); panelSignature = ''; inviteSignature = ''; renderPanel(); }
    return {setGuide:(open,update)=>{guide=open;updateGuide=update;},
      progress:id=>setupState(providerOf(id)),setupAgent:(id,action)=>setup(providerOf(id),action,true),
      joinTeam:ids=>setAgents(ids.map(id=>({id,...defaultsFor(id),enabled:true,mode:'chat',approvalMode:'ask'}))),
      addToChat:id=>setAgents([{id,...defaultsFor(id),enabled:true,mode:'chat',approvalMode:'ask'}]),
      event, render, refreshProviders, localize, mentionChoices, codexSettings, agentSettings, cap, agents, grouped:() => agents().length > 0, closePanel:() => setPanelOpen(false)};
  }};
})();
