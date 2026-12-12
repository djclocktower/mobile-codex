/* Ensemble Android workspace. No provider credentials or transcript copies in web storage. */
(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const make = (tag,text,cls) => {
    const e=document.createElement(tag);
    if (text!=null) e.textContent=text;
    if (cls) e.className=cls;
    return e;
  };
  const names={codex:'Codex',claude:'Claude',gemini:'Gemini',local:'Local'};
  const modes={
    chat:['Chat','Everyone answers, or mention one agent. Follow-ups count toward the call limit.'],
    manager:['Manager','Codex assigns work, teammates execute in parallel, then Codex delivers the report.'],
    review:['Peer review','Codex drafts, teammates critique independently, then Codex revises.'],
    consensus:['Consensus','Everyone proposes a solution and compares findings. Codex summarizes agreement and dissent.']
  };
  function init({getState,agentUi,show,close,toast,copyText,selectProject,newChat,usageRows,refresh,openAccountSettings}) {
    const sheet=$('ens-sheet'), dialog=$('ensemble-dialog');
    let page='', scope='', prefs, signature='', modelKey='', refreshing=false, runningThread='';
    const peers=()=>agentUi?.agents()||[];
    const roster=()=>[{id:'codex',name:'Codex'},...peers()];
    const button=(text,fn,cls='')=>{
      const b=make('button',text,cls);
      b.type='button';
      b.onclick=()=>Promise.resolve().then(fn).catch(e=>toast(e.message));
      return b;
    };
    const dismiss=()=>{ if (dialog.open) close(dialog.id); };
    function go(id){dismiss(); $(id).click();}
    const options=()=>({...prefs});
    function set(next) {
      prefs={...prefs,...next};
      try { localStorage.setItem(scope,JSON.stringify(prefs)); } catch { toast('Could not save project preferences.'); }
      render();
    }
    function usage() {
      const state=getState();
      return roster().map(a=>{
        const cap=agentUi.cap(a.id);
        const rows=a.id==='codex'?usageRows(state.rateLimits).filter(r=>!r.resetEpoch||r.resetEpoch*1000>Date.now()).map(r=>({value:r.used,label:r.label,reset:r.resetTime})):
          cap.state==='ready'?(cap.usage||[]).filter(r=>Number.isFinite(r.remainingPercent)&&(!Date.parse(r.resetsAt)||Date.parse(r.resetsAt)>Date.now()))
            .map(r=>({value:100-r.remainingPercent,label:r.label,reset:Date.parse(r.resetsAt)?new Date(r.resetsAt).toLocaleString():''})):[];
        const high=rows.sort((a,b)=>b.value-a.value)[0];
        return {...a,used:high?Math.round(Math.min(100,Math.max(0,high.value))):null,window:high};
      });
    }
    const calls=mode=>mode==='chat'?prefs.limit:mode==='consensus'?2*roster().length+1:roster().length+1;
    function canSend() {
      if (prefs.mode!=='chat' && !peers().length) {
        toast('Invite a teammate to run this workflow.'); go('composer-invite'); return false;
      }
      return true;
    }
    function open(key) {
      page=key;
      $('ens-heading').textContent={board:'Team activity',projects:'Projects',mode:'Workflow',models:'Models & effort'}[key];
      sheet.replaceChildren();
      if(key==='mode') {
        for(const [id,[name,description]] of Object.entries(modes)){
          const row=button('',()=>{set({mode:id});dismiss();},'ens-row');
          const chosen=prefs.mode===id;
          row.setAttribute('aria-pressed',String(chosen));
          const count=id!=='chat'&&!peers().length?'Invite teammates':(id==='chat'?'Up to ':'')+calls(id)+' calls';
          row.append(make('strong',name),make('span',count),make('small',description));
          sheet.append(row);
        }
        sheet.append(make('p','Managed workflows include all invited agents. Chat respects individual mentions. Each call can use a different amount of your plan.'));
        for(const [label,key,choices] of [['Chat call limit','limit',[4,6,8,12,16]],['Warn at usage','warn',[60,70,80,90,95]]]){
          const field=make('label',label), select=make('select');
          for(const n of choices) select.add(new Option(n+(key==='warn'?'%':''),n));
          select.value=prefs[key];
          select.onchange=()=>{set({[key]:Number(select.value)});open('mode');};
          field.append(select); sheet.append(field);
        }
        sheet.append(make('p','Saved for '+(getState().workspace?.name||'general chats')+' on this phone.'));
      } else if(key==='projects') {
        sheet.append(button('+  New project',()=>go('add-project'),'ens-action'));
        for(const p of getState().projects||[]){
          const keys=p.workspaceKeys||[p.key], history=(getState().sessions||[]).filter(s=>keys.includes(s.workspaceKey));
          const b=button('',()=>{dismiss();return selectProject(p.key);},'ens-row');
          b.append(make('strong',p.name),make('span',p.selected?'Current':history.length+' chats'),make('small',p.available===false?'Reconnect the folder in the sidebar':history[0]?.title||'Open project'));
          sheet.append(b);
        }
        sheet.append(button('New general chat',()=>{dismiss();return newChat('');},'ens-action'));
        sheet.append(make('p','Each project keeps its own chats, folder, workflow, Code Mode and usage warning preferences.'));
      } else if(key==='models') {
        modelKey='';drawModels();
      } else {
        signature='';drawBoard();
      }
      show(dialog.id);sheet.scrollTop=0;
    }
    function drawModels() {
      const key=JSON.stringify([roster(),roster().map(a=>agentUi.cap(a.id).models),$('model').value,$('effort').value,getState().busy,getState().models]);
      if (modelKey===key) return;
      modelKey=key;
      sheet.replaceChildren();
      for(const a of roster()) {
        const settings=a.id==='codex'?agentUi.codexSettings():agentUi.agentSettings(a);
        const line=make('div',null,'ens-pair');
        for (const field of [...settings.querySelectorAll('label')].slice(0,a.id==='local'?1:2)) {
          const select=field.querySelector('select');
          if (select.disabled && field !== settings.querySelector('label') && select.options.length===1)
            select.options[0].textContent='Default';
          if (getState().busy) select.disabled=true;
          const handler=select.onchange;
          select.onchange=async e=>{
            try { await handler.call(select,e); } catch(err) { toast(err.message); }
            modelKey='';drawModels();
          };
          line.append(field);
        }
        sheet.append(make('h3',a.name||names[a.id]),line);
      }
      sheet.append(button('Invite agents',()=>go('composer-invite'),'ens-action'),button('Accounts & sign-in',()=>{dismiss();openAccountSettings();},'ens-action'));
      sheet.append(make('p','Options come from your accounts. Some models have a fixed effort level.'));
    }
    function drawBoard(){
      const s=getState(), plan=s.teamPlan, rows=usage(), active=s.agentRun?.states||{};
      const key=JSON.stringify([rows,active,plan,s.busy,s.invocations?.slice(0,8),refreshing]);
      if(signature===key) return;
      signature=key;
      const top=sheet.scrollTop;sheet.replaceChildren();
      if(plan) {
        sheet.append(make('h3',modes[plan.mode]?.[0]+' · '+plan.status),make('p',plan.stage+' · '+plan.calls+' / '+plan.limit+' calls'));
        if (['interrupted','failed','stopped','limited'].includes(plan.status)&&!s.busy) {
          sheet.append(button('Prepare recovery message',()=>{
            dismiss();
            const input=$('prompt');
            if(input.value.trim()) return toast('Save your draft first.');
            set({mode:'chat'});
            input.value='@codex Review the last request and saved work through “'+plan.stage+'”. Check the current files and results before continuing. Finish only missing work. Ask before retrying an uncertain operation, then give me one consolidated report.';
            input.dispatchEvent(new Event('input',{bubbles:true}));input.focus();
          },'ens-action'));
        }
        if(plan.status==='completed' && plan.mode!=='chat'&&!s.busy) {
          const report=s.messages?.find(m=>m.id===plan.reportId && m.text);
          if(report) {
            const copy=button('Copy final report',()=>copyText(report.text,copy,'Copy final report','Copied'),'ens-action');
            sheet.append(copy);
          }
        }
      }
      sheet.append(make('h3','Latest reported usage'));
      for (const a of rows) {
        const last=s.invocations?.find(i=>i.agent===a.id);
        const row=make('div',null,'ens-row');
        row.append(make('strong',a.name||names[a.id]),make('span',active[a.id]||(a.id==='codex'&&s.busy&&!s.agentRun?'working':last?.status||'idle')));
        if(a.used!=null){
          const meter=make('progress');meter.max=100;meter.value=a.used;meter.setAttribute('aria-label',a.name+' usage');
          row.classList.toggle('ens-high',a.used>=prefs.warn);
          row.append(meter,make('small',a.used+'% used · '+(a.window.label||'Limit')+(a.window.reset?' · Resets '+a.window.reset:'')));
        } else row.append(make('small','Usage unavailable'));
        sheet.append(row);
      }
      const refreshBtn=button(refreshing?'Checking…':'Refresh limits',async()=>{
        refreshing=true;drawBoard();
        try{ await refresh(); }finally{refreshing=false;render();}
      },'ens-action');
      refreshBtn.disabled=refreshing;
      sheet.append(refreshBtn,button('Workflow & warnings',()=>open('mode'),'ens-action'),button(peers().length?'Participant settings':'Invite teammates',()=>go(peers().length?'agents-toggle':'composer-invite'),'ens-action'));
      if (s.invocations?.length) {
        sheet.append(make('h3','Recent calls'));
        for (const i of s.invocations.slice(0,8)) sheet.append(make('p',(names[i.agent]||i.agent)+' · '+i.status+(i.workMs?' · '+(i.workMs/1000).toFixed(1)+'s':'')));
      }
      sheet.scrollTop=top;
    }
    function render(){
      const s=getState(), next='ensemble:v1:'+JSON.stringify([s.accounts?.find(a=>a.active)?.key||'',s.workspace?.key||'']);
      if (next!==scope){
        scope=next;
        let v;
        try { v=JSON.parse(localStorage.getItem(scope)); }catch{}
        prefs={mode:Object.hasOwn(modes,v?.mode)?v.mode:'chat',limit:[4,6,8,12,16].includes(v?.limit)?v.limit:6,warn:[60,70,80,90,95].includes(v?.warn)?v.warn:80,code:v?.code===true};
      }
      $('ens-count').textContent='Team · '+roster().length;
      $('ens-code').setAttribute('aria-pressed',String(prefs.code));
      $('ens-tools').hidden=!prefs.code;
      $('ens-mode').textContent=modes[prefs.mode][0];
      $('prompt').placeholder=prefs.code?'Describe a change…':peers().length?'Message the team…':'Message Codex…';
      $('welcome-title').textContent=prefs.code?'What shall we build?':'What shall we work on?';
      $('welcome-description').textContent=prefs.code?'Inspect files, run checks and review changes.':peers().length?roster().map(a=>a.name).join('  ·  '):'Choose a project or invite your team.';
      const high=usage().filter(a=>a.used!=null&&a.used>=prefs.warn);
      const warning=$('ens-warning');
      warning.hidden=!high.length;
      warning.textContent=high.map(a=>a.name+' '+a.used+'% used').join(' · ')+'   ›';
      const plan=s.teamPlan, bar=$('ens-progress');
      bar.hidden=!plan || (plan.status==='completed'&&plan.mode==='chat');
      if (plan) bar.textContent=(plan.status==='running'?plan.stage:plan.status==='completed'?'Report ready':plan.status)+' · '+plan.calls+'/'+plan.limit+' calls  ›';
      if (s.agentRun) runningThread=s.threadId;
      else if (runningThread && !s.busy) {
        const same=runningThread===s.threadId;
        runningThread='';
        if (same && peers().some(a=>a.id!=='local'))
          agentUi.refreshProviders(true).then(()=>render()).catch(()=>{});
      }
      if(dialog.open&&page==='board')drawBoard();
      if(dialog.open&&page==='models')drawModels();
    }
    for (const [id,key] of Object.entries({mode:'mode',board:'board',progress:'board',warning:'board',model:'models',projects:'projects'})) $('ens-'+id).onclick=()=>open(key);
    $('ens-code').onclick=()=>set({code:!prefs.code});
    $('ens-invite').onclick=()=>go('composer-invite');
    $('ens-tools').onclick=e=>{const id=e.target.dataset.tool;if(id==='model-picker-permissions')show('options-dialog');else if(id)go(id);};
    return {options,canSend,render};
  }
  window.Ensemble={init};
})();
