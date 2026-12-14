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
  const L=window.MobileCodexLocale, t=L?.t||(text=>text);
  // Follow the app's language setting, not only the device locale.
  const locale=()=>undefined;
  const names={codex:'Codex',claude:'Claude',gemini:'Gemini',local:'Local'};
  const statusLabels={draft:'Draft',queued:'Scheduled',running:'Running',paused:'Paused',failed:'Failed',stopped:'Stopped',interrupted:'Interrupted',limited:'Stopped at a limit',completed:'Completed'};
  const repeatLabels={60:'Every hour',1440:'Every day',10080:'Every week'};
  const modes={
    chat:['Chat','One reply per agent. For creation requests the team advises and your lead delivers one result. Mention a single agent to work solo.'],
    auto:['Auto','Route one plain request at a time using the split above, access and reported limits.'],
    hierarchy:['Hierarchy','A lead delegates, one teammate breaks work into subtasks, then peers execute in parallel.'],
    blind:['Blind review','Independent answers use the same starting context before the lead compares them.'],
    devil:['Challenge','Teammates try to disprove the lead’s draft before revision.'],
    debate:['Debate','Compare proposals until everyone signals agreement or the round limit is reached.'],
    gate:['Quality gate','A final report requires every reviewer to pass the draft.'],
    manager:['Manager','The lead assigns work, teammates execute in parallel, then the lead delivers the report.'],
    review:['Peer review','The lead drafts, teammates critique independently, then the lead revises.'],
    consensus:['Consensus','Everyone proposes a solution and compares findings. The lead summarizes agreement and dissent.']
  };
  function init({call,openFile,picture,saveOutput,prose,startLogin,renderState,getState,agentUi,show,close,toast,copyText,selectProject,newChat,usageRows,refresh,openAccountSettings,linuxChanged}) {
    const sheet=$('ens-sheet'), dialog=$('ensemble-dialog');
    let page='', scope='', prefs, signature='', modelKey='', refreshing=false, runningThread='', redirecting=false, announced='';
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
    const leaders=()=>roster().filter(a=>a.id!=='local');
    const options=()=>{
      const ids=leaders().map(a=>a.id);
      return {...prefs,leader:ids.includes(prefs.leader)?prefs.leader:ids.includes('claude')?'claude':'codex'};
    };
    function set(next) {
      prefs={...prefs,...next};
      try { localStorage.setItem(scope,JSON.stringify({...prefs,explicitMode:true})); } catch { toast('Could not save chat preferences.'); }
      render();
    }
    function usage() {
      const state=getState();
      return roster().map(a=>{
        const cap=agentUi.cap(a.id);
        const rows=a.id==='codex'?usageRows(state.rateLimits).filter(r=>!r.resetEpoch||r.resetEpoch*1000>Date.now()).map(r=>({value:r.used,label:r.label,reset:r.resetTime})):
          cap.state==='ready'?(cap.usage||[]).filter(r=>Number.isFinite(r.remainingPercent)&&(!Date.parse(r.resetsAt)||Date.parse(r.resetsAt)>Date.now()))
            .map(r=>({value:100-r.remainingPercent,label:r.label,reset:Date.parse(r.resetsAt)?new Date(r.resetsAt).toLocaleString(locale()):''})):[];
        const high=rows.sort((a,b)=>b.value-a.value)[0];
        const observedAt=a.id==='codex'?state.quotaObserved:cap.usageUpdatedAt;
        const stale=!observedAt||Date.now()-observedAt>300000;
        return {...a,stale,used:high?Math.round(Math.min(100,Math.max(0,high.value))):null,window:high};
      });
    }
    const calls=mode=>roster().length*(mode==='consensus'?2:mode==='debate'?prefs.rounds+1:1)+1+(mode==='hierarchy'&&peers().length>1?1:0);
    // navigate=false only reports the problem, so a form being filled in is kept.
    function canSend(navigate=true) {
      if (prefs.mode==='chat')return true;
      if (prefs.mode==='auto'){
        const ids=roster().map(a=>a.id);
        if(Object.entries(prefs.weights).some(([id,share])=>share>0&&ids.includes(id)))return true;
        toast('Every invited agent has a 0% share. Adjust the Auto split or invite another agent.');
        if(navigate)open('mode');return false;
      }
      if (!peers().length) {
        toast('Invite a teammate to run this workflow.'); if(navigate)go('composer-invite'); return false;
      }
      if(calls(prefs.mode)>prefs.budget){
        toast('This workflow needs '+calls(prefs.mode)+' calls. Raise the budget or select a shorter workflow.');if(navigate)open('mode');return false;
      }
      return true;
    }
    const heading=text=>make('h3',text), hint=text=>make('p',text);
    const action=(text,fn)=>button(text,fn,'ens-action');
    const field=(placeholder,type='text')=>{
      const e=make(type==='area'?'textarea':'input');
      if(type!=='area') e.type=type;
      e.placeholder=placeholder;e.setAttribute('aria-label',placeholder);
      return e;
    };
    function select(label,items,value,change){
      const l=make('label',label),s=make('select');
      s.setAttribute('aria-label',label);
      for(const [v,text] of items)s.add(new Option(text,v));
      s.value=value;s.onchange=()=>change(s.value);l.append(s);return l;
    }
    function toggle(label,value,change){
      const l=make('label',label),box=field(label,'checkbox');
      box.checked=value;box.onchange=()=>change(box.checked);l.append(box);return l;
    }
    function range(label,key,min,max,suffix){
      const row=make('div',null,'ens-range'),value=make('strong'),input=field(label,'range');
      input.min=min;input.max=max;input.value=prefs[key];
      const paint=()=>value.textContent=input.value+suffix;
      input.oninput=paint;input.onchange=()=>{set({[key]:Number(input.value)});if(key==='rounds')open('mode');};
      paint();row.append(make('span',label),value,input);return row;
    }
    function mixer(){
      const box=make('div',null,'ens-mixer'),rail=make('div',null,'ens-rail'),labels=make('div',null,'ens-labels');
      const track=make('div',null,'ens-track');
      rail.append(track);
      let a=prefs.weights.claude,b=100-prefs.weights.gemini;
      const parts=['Claude','Codex','Gemini'].map(n=>{const t=make('span',n);labels.append(t);return t;});
      const knobs=['Claude share','Gemini share'].map((title,i)=>{
        const k=make('button');k.type='button';k.setAttribute('role','slider');k.setAttribute('aria-label',title);
        k.onkeydown=e=>{
          // Left/Right move the handle where it appears. Up/Down and Page keys change this
          // handle's share. Home/End set the share to its minimum or maximum.
          const share=i?-1:1, pos=i?b:a;
          const next={ArrowLeft:pos-1,ArrowRight:pos+1,ArrowUp:pos+share,ArrowDown:pos-share,PageUp:pos+10*share,PageDown:pos-10*share,
            Home:i?100:0,End:i?a:b}[e.key];
          if(next===undefined)return;
          e.preventDefault();move(i,next);save();
        };
        rail.append(k);return k;
      });
      function paint(){
        parts.forEach((t,i)=>t.textContent=['Claude','Codex','Gemini'][i]+' '+[a,b-a,100-b][i]+'%');
        track.style.background='linear-gradient(to right,#cf7252 '+a+'%,#339583 '+a+'% '+b+'%,#6988d5 '+b+'%)';
        knobs.forEach((k,i)=>{
          k.style.left=(i?b:a)+'%';k.setAttribute('aria-valuenow',i?100-b:a);
          k.setAttribute('aria-valuemin',0);k.setAttribute('aria-valuemax',i?100-a:b);
        });
      }
      function move(i,x){
        if(i)b=Math.max(a,Math.min(100,x));else a=Math.min(b,Math.max(0,x));paint();
      }
      const save=()=>set({weights:{claude:a,codex:b-a,gemini:100-b}});
      const point=e=>Math.round(100*(e.clientX-rail.getBoundingClientRect().left)/rail.clientWidth);
      let active=-1;
      rail.onpointerdown=e=>{
        if(!e.isPrimary)return;
        const x=point(e);
        active=a===b?-2:knobs.includes(e.target)?knobs.indexOf(e.target):Math.abs(x-a)<Math.abs(x-b)?0:1;
        rail.setPointerCapture(e.pointerId);
        if(active!==-2)move(active,x);
      };
      rail.onpointermove=e=>{
        if(!rail.hasPointerCapture(e.pointerId))return;
        const x=point(e);if(active===-2)active=x<a?0:1;
        move(active,x);
      };
      rail.onlostpointercapture=()=>{active=-1;save();};
      paint();
      box.append(labels,rail,hint('Auto assigns one eligible agent per plain request. Shares apply over time in this chat. Mentions pick recipients directly. Attachments and skills go to Codex.'));
      return box;
    }
    function configure(){
      sheet.append(heading('This conversation'),
        select('Team lead',leaders().map(a=>[a.id,a.name]),options().leader,v=>set({leader:v,leadChosen:true})),
        hint('The lead creates the shared result. Claude leads by default when in the chat. Auto uses the workload split.'),
        heading('Auto workload'),mixer());
      if(roster().length<3)sheet.append(hint('Invite Claude and Gemini to use all three shares. Missing shares are redistributed.'));
      const shortcuts=make('div',null,'ens-controls');
      shortcuts.append(action(prefs.mode==='auto'?'Auto selected':'Use Auto',()=>{set({mode:'auto'});dismiss();}),
        action('60 / 20 / 20',()=>{set({weights:{claude:60,codex:20,gemini:20}});open('mode');}));
      sheet.append(shortcuts,heading('Limits for each run'),range('Call budget','budget',1,20,' calls'),range('Stop at reported usage','ceiling',1,100,'%'),
        range('Warn at','warn',1,100,'%'),hint('One call starts one agent turn. A single turn can cross the stop. If usage is stale or unavailable, only the call cap applies. Recurring tasks get a new budget each run.'),
        toggle('Always work together in Chat',prefs.together,v=>set({together:v})),
        toggle('Allow one quota fallback in Chat or Auto',prefs.fallback,v=>set({fallback:v})),
        select('Effort profile',[['balanced','Manual'],['economy','Economy'],['speed','Performance'],['deep','Max intelligence']],prefs.profile,v=>set({profile:v})),
        range('Debate rounds','rounds',1,4,''),heading('Team workflows'));
      for(const [id,[name,description]] of Object.entries(modes)){
        const row=button('',()=>{set({mode:id});dismiss();},'ens-row');
        row.setAttribute('aria-pressed',String(prefs.mode===id));
        const count=id==='auto'?'Weighted':id==='chat'?'Mentions':!peers().length?'Invite teammates':calls(id)+' calls';
        row.append(make('strong',name),make('span',count),make('small',description));sheet.append(row);
      }
      sheet.append(hint('Team workflows use all invited participants. Choose Manual to keep your selected efforts. The other profiles use supported effort levels when available.'));
    }
    const observed=new Map();
    function forecast(row){
      if(row.used==null||row.stale)return '';
      const key=JSON.stringify([getState().accounts?.find(a=>a.active)?.key,row.id,row.window.label,row.window.reset]);
      const prev=observed.get(key);
      if(!prev||row.used<prev.value){observed.set(key,{value:row.used,delta:0});return '';}
      if(row.used>prev.value){prev.delta=row.used-prev.value;prev.value=row.used;}
      return row.used<prefs.ceiling&&row.used+prev.delta>=prefs.ceiling?'Another increase like the last one (+'+prev.delta+'%) would hit your stop.':'';
    }
    function teamControls(a,plan){
      const controls=make('div',null,'ens-controls'),paused=plan.paused?.includes(a.id);
      const update=async patch=>{await rpc('agent',{id:a.id,...patch});toast('Applies on the next scheduled turn.');};
      controls.append(action(paused?'Resume':'Hold next turn',()=>update({paused:!paused})),action(plan.redirected?.includes(a.id)?'Replace direction':'Redirect',()=>{
        const note=field('Direction for '+a.name+'’s next turn','area');note.maxLength=2000;
        redirecting=true;
        controls.replaceChildren(note,action('Apply',async()=>{await update({text:note.value});redirecting=false;open('board');}),action('Cancel',()=>{redirecting=false;open('board');}));
        note.focus();
      }));
      return controls;
    }
    const bind=()=>({workspaceKey:getState().workspace?.key||'',expectedThreadId:getState().threadId||''});
    const rpc=(name,data={})=>call('ensemble.'+name,{...bind(),...data});
    const date=time=>new Date(time).toLocaleString(locale(),{month:'short',day:'numeric',hour:'numeric',minute:'2-digit'});
    const controls=(...items)=>{const bar=make('div',null,'ens-controls');bar.append(...items);return bar;};
    const tabs={tasks:'Tasks',notes:'Memory',files:'Files'};
    let generation=0,revision,refreshTasks,fileQuery='',filter='';
    function desk(key){
      const bar=make('div',null,'ens-tabs');
      for(const [id,label] of Object.entries(tabs)){
        const b=button(label,()=>open(id));b.setAttribute('aria-pressed',String(id===key));bar.append(b);
      }
      sheet.append(bar);
      const body=make('div',null,'ens-stack');sheet.append(body);
      const token=++generation;
      const fail=e=>{if(token===generation)body.replaceChildren(hint(e.message),action('Try again',()=>open(key)));};
      if(key==='tasks')tasks(body,token).catch(fail);
      if(key==='notes')notes(body).catch(fail);
      if(key==='files')files(body).catch(fail);
    }
    async function tasks(body,token){
      if(!getState().threadId){body.append(hint('Send a message to start a chat, then add tasks here.'));return;}
      const list=make('div',null,'ens-stack');
      const cap=field('Daily task calls','range'),daily=make('div',null,'ens-range'),used=make('strong');
      cap.min=1;cap.max=60;
      daily.append(make('span','Daily task calls'),used,cap);
      let rows=[];
      async function load(){
        const result=await rpc('tasks',{action:'list'});
        if(generation!==token)return;
        rows=result.rows||[];list.replaceChildren();
        cap.value=result.cap||12;
        cap.oninput=()=>used.textContent=(result.used||0)+' / '+cap.value;
        cap.oninput();
        cap.onchange=()=>rpc('tasks',{action:'cap',value:Number(cap.value)}).catch(e=>{toast(e.message);refreshTasks();});
        const durations=rows.filter(t=>t.elapsed&&t.done).map(t=>t.elapsed);
        const avg=durations.reduce((a,b)=>a+b,0)/durations.length;
        const lanes=make('div',null,'ens-lanes');
        for(const [title,states] of [['To do',['draft','queued']],['Running',['running']],['Review',['paused','failed','stopped','interrupted','limited']],['Done',['completed']]]){
          const items=rows.filter(t=>states.includes(t.status));
          if(!items.length)continue;
          const lane=make('div',null,'ens-stack');lane.append(heading(title+' · '+items.length));
          for(const t of items){
            const card=make('div',null,'ens-card'),buttons=controls();
            const change=async cmd=>{await rpc('tasks',{id:t.id,action:cmd});await load();};
            const dep=rows.find(d=>d.id===t.after);
            card.append(make('strong',t.milestone||modes[t.team.mode]?.[0]||'Task'),hint((statusLabels[t.status]||t.status)+' · '+t.team.budget+' calls max'),make('p',t.text,'ens-body'));
            if(dep)card.append(hint('After '+(dep.milestone||dep.text.slice(0,40))));
            if(t.status==='queued')card.append(hint('Scheduled '+date(t.due)+(t.repeat?' · '+(repeatLabels[t.repeat]||'Every '+t.repeat/60+'h'):'')));
            if(t.note)card.append(hint(t.note));
            if(t.status==='running'&&avg)card.append(hint('Estimated finish '+date(t.started+avg)+' based on past tasks'));
            if(t.status==='running')buttons.append(action('Team controls',()=>open('board')));
            else {
              if(t.status==='queued')buttons.append(action('Pause',()=>change('pause')));
              else buttons.append(action(t.status==='draft'?'Schedule':'Run now',()=>change(t.status==='draft'?'schedule':'queue')));
              if(t.status!=='completed')buttons.append(action('Mark done',()=>change('done')));
              buttons.append(action('Remove',()=>buttons.replaceChildren(action('Confirm removal',()=>change('remove')),action('Cancel',load))));
            }
            if(t.checkpoint&&t.status!=='running'&&!getState().busy)buttons.append(action('Branch before run',async()=>{
              await call('chat.fork',{...bind(),id:getState().threadId,untilMessageId:t.checkpoint});dismiss();
            }));
            card.append(buttons);lane.append(card);
          }
          lanes.append(lane);
        }
        list.append(rows.length?lanes:hint('No tasks in this conversation.'));
      }
      function create(){
        const text=field('What should the team do?','area'),milestone=field('Milestone (optional)'),due=field('Start time','datetime-local');
        text.maxLength=6000;milestone.maxLength=100;
        const args={after:'',repeat:0,retries:0,resumeQuota:false};
        const save=async arm=>{
          if(!text.value.trim())return toast('Enter a task.');
          if(!canSend(false))return;
          await rpc('tasks',{...args,action:'add',arm,text:text.value,milestone:milestone.value,due:due.value?new Date(due.value).getTime():0,
            model:$('model').value,effort:$('effort').value,team:options()});open('tasks');
        };
        const l=make('label','Start');l.append(due);
        body.replaceChildren(heading('New task'),hint(modes[prefs.mode][0]+' · '+prefs.budget+' calls max per run · stop at '+prefs.ceiling+'% when reported'),
          text,milestone,l,select('After',[['','No dependency'],...rows.map(t=>[t.id,t.milestone||t.text.slice(0,32)])],'',v=>args.after=v),
          select('Repeat',[[0,'Once'],[60,'Hourly'],[1440,'Daily'],[10080,'Weekly']],0,v=>args.repeat=+v),
          select('Startup retries',[0,1,2,3].map(n=>[n,n]),0,v=>args.retries=+v),
          toggle('Wait for a known quota reset',false,v=>args.resumeQuota=v),
          hint('Blank start time means now. Scheduling allows automatic sends using the current team and access. Only startup failures are retried. Repeats run after successful completion.'),
          controls(action('Schedule',()=>save(true)),action('Save draft',()=>save(false)),action('Cancel',()=>open('tasks'))));
        text.focus();
      }
      revision=getState().taskRevision;
      refreshTasks=()=>load().catch(e=>toast(e.message));
      body.append(action('+ New task',create),daily,hint('This cap covers scheduled calls in this chat until local midnight.'),list,hint('Tasks run in the selected chat while the phone service is alive. Android may delay or stop them. Branching restores conversation history only. Review file changes separately.'));
      await load();
    }
    async function notes(body){
      const {rows=[]}=await rpc('notes');
      const search=field('Search chats in this project','search'),results=make('div',null,'ens-stack');
      const types={project:'Project',global:'All projects',decision:'Decision',claude:'Claude only',codex:'Codex only',gemini:'Gemini only'};
      function edit(note={}){
        let scope=note.scope||'project',enabled=note.enabled!==false;
        const content=field('Save a fact, instruction or decision','area');content.value=note.text||'';content.maxLength=2000;
        const save=async remove=>{await rpc('notes',{action:'edit',id:note.id||'',scope,enabled,text:content.value,remove});open('notes');};
        body.replaceChildren(select('Share with',Object.entries(types),scope,v=>scope=v),content,toggle('Include in future prompts',enabled,v=>enabled=v),
          controls(action('Save',()=>save(false)),action('Cancel',()=>open('notes'))));
        if(note.id){
          const remove=make('div');
          const ask=()=>remove.replaceChildren(action('Delete note',()=>remove.replaceChildren(action('Confirm delete',()=>save(true)),action('Keep note',ask))));
          ask();body.append(remove);
        }
        content.focus();
      }
      let findSeq=0;
      const find=async()=>{
        if(!search.value.trim())return;
        const seq=++findSeq;
        const {matches=[]}=await rpc('notes',{query:search.value});
        if(seq!==findSeq)return;
        results.replaceChildren(hint(matches.length?'Tap an excerpt to save a reference.':'No matches.'));
        for(const hit of matches){
          // Notes hold at most 2,000 characters.
          const row=button('',()=>edit({text:('From '+hit.title+'\n'+hit.text).slice(0,2000)}),'ens-row');
          row.append(make('strong',hit.title),make('small',hit.text));results.append(row);
        }
      };
      search.onkeydown=e=>{if(e.key==='Enter')find().catch(e=>toast(e.message));};
      body.append(action('+ Add memory',()=>edit()),hint('Enabled notes go to the selected models. Agent notes stay in this project. Newest notes fit first, up to about 6,000 characters. Replies can share details with teammates.'),
        search,action('Find references',find),results);
      for(const decisions of [true,false]){
        const matches=rows.filter(n=>(n.scope==='decision')===decisions);
        if(matches.length)body.append(heading(decisions?'Decision history':'Saved memory'));
        for(const n of matches){
          const row=button('',()=>edit(n),'ens-row');row.append(make('strong',types[n.scope]),make('span',n.enabled?date(n.time):'Off'),make('small',n.text));body.append(row);
        }
      }
    }
    async function files(body){
      const query=field('Search names or small text files','search'),list=make('div',null,'ens-stack');
      query.value=fileQuery;
      let searchSeq=0;
      const search=async()=>{
        fileQuery=query.value;list.replaceChildren(hint('Looking through the project…'));
        const seq=++searchSeq;
        const {files=[],limited}=await rpc('files',{query:fileQuery});
        if(seq!==searchSeq)return;
        const groups=[...new Set(files.map(f=>f.type))].sort();
        if(!groups.includes(filter))filter='';
        const draw=()=>{
          list.replaceChildren(select('Group',[['','All types'],...groups.map(t=>[t,t])],filter,v=>{filter=v;draw();}));
          if(limited)list.append(hint('Partial results. Search covers up to 1,500 entries and 150 small text files.'));
          if(!files.length)list.append(hint('No matching files in this folder.'));
          for(const f of files.filter(f=>!filter||f.type===filter).sort((a,b)=>b.modified-a.modified)){
            const row=button('',()=>preview(f.path),'ens-row');
            row.append(make('strong',f.name),make('span',f.type),make('small',f.path+(f.modified?' · '+date(f.modified):'')));list.append(row);
          }
        };draw();
      };
      query.onkeydown=e=>{if(e.key==='Enter')search().catch(e=>toast(e.message));};
      const exportZip=async()=>{const result=await rpc('zip');if(result.saved)toast('Project ZIP saved.');};
      body.append(query,controls(action('Search',search),action('Folder',()=>go('files-toggle')),action('Export ZIP',exportZip)),hint('Export includes visible project files, up to 256 MiB. Hidden files, node_modules and common key files are skipped. Check for private content before sharing. Drop files into the chat to attach them.'),list);
      await search();
    }
    function grid(rows){
      const wrap=make('div',null,'ens-scroll'),table=make('table');
      for(const row of rows.slice(0,100)){
        const tr=make('tr');for(const cell of row.slice(0,30))tr.append(make('td',cell??''));table.append(tr);
      }
      wrap.append(table);return wrap;
    }
    function workbook(data){
      const parse=xml=>new DOMParser().parseFromString(xml,'application/xml');
      const strings=data.strings?[...parse(data.strings).querySelectorAll('si')].map(n=>n.textContent):[];
      return [...parse(data.sheet).querySelectorAll('row')].slice(0,100).map(row=>{
        const values=[];
        for(const c of row.querySelectorAll('c')){
          const letters=c.getAttribute('r')?.match(/^[A-Z]+/)?.[0];
          const col=letters?[...letters].reduce((acc,ch)=>acc*26+ch.charCodeAt(0)-64,0)-1:values.length;
          if(col>=30)continue;
          const v=c.querySelector('v')?.textContent||'';
          values[col]=c.getAttribute('t')==='s'?strings[Number(v)]:c.querySelector('is')?.textContent||v;
        }
        return values;
      });
    }
    function tableRows(text,sep){
      const rows=[];let row=[],v='',quoted=false;
      for(let i=0;i<=text.length&&rows.length<100;i++){
        const c=text[i];
        if(i===text.length&&!row.length&&v===''&&rows.length)break; // file ends with a newline
        if(i===text.length||(!quoted&&(c==='\n'||c===sep))){
          if(row.length<30)row.push(v);v='';
          if(c!==sep){rows.push(row);row=[];}
        }else if(c==='"'){
          if(quoted&&text[i+1]==='"'){i++;v+='"';}else quoted=!quoted;
        }else if(c!=='\r')v+=c;
      }
      return rows;
    }
    async function preview(path,number=0,compare=''){
      page='preview';const token=++generation;
      $('ens-heading').textContent='Preview';show(dialog.id);
      const back=action('Project files',()=>open('files'));
      const scope=bind(),save=action('Save a copy',()=>saveOutput(path,scope));
      sheet.replaceChildren(back,heading(path),hint('Opening…'));
      try{
        if(/\.svg$/i.test(path)){
          const a=await picture(path,scope);
          if(token!==generation)return;
          const img=make('img');img.alt=path;img.src=a.url;
          sheet.replaceChildren(back,heading(path),controls(save,action('Open editor',()=>{dismiss();return openFile(path);})),img);
          return;
        }
        const data=await rpc('preview',{path,page:number,compare});
        if(token!==generation)return;
        sheet.replaceChildren(back,heading(path));
        if(data.image){
          const img=make('img');img.alt=path;img.src=data.image;sheet.append(img);
          if(data.pages>1){
            const prev=action('Previous',()=>preview(path,number-1)),next=action('Next',()=>preview(path,number+1));
            prev.disabled=!number;next.disabled=number+1>=data.pages;sheet.append(controls(prev,hint((number+1)+' / '+data.pages),next));
          }
        }else if(data.type==='Workbook'||data.type==='Table'){
          sheet.append(hint('First sheet · up to 100 rows and 30 columns · stored values'),grid(data.type==='Workbook'?workbook(data):tableRows(data.text,/\.tsv$/i.test(path)?'\t':',')));
        }else if(data.type==='Markdown'){
          const body=make('div',null,'ens-prose');prose(body,data.text,'preview',true);sheet.append(body);
        }else sheet.append(make('pre',data.text));
        if(data.text!=null){
          sheet.insertBefore(action('Open editor',()=>{dismiss();return openFile(path);}),sheet.children[2]);
          if(data.versions?.length){
            sheet.insertBefore(select('Compare snapshot',[['','Choose…'],...data.versions.map(f=>[f.id,date(f.time)])],compare,id=>preview(path,0,id)),sheet.children[3]);
          }
          if(data.old!=null){
            const before=data.old.split('\n'),after=data.text.split('\n'),changes=[['Line','Earlier','Current']];
            let count=0,start=0,endB=before.length,endA=after.length;
            while(start<endB&&start<endA&&before[start]===after[start])start++;
            while(endB>start&&endA>start&&before[endB-1]===after[endA-1]){endB--;endA--;}
            for(let i=0;i<Math.max(endB,endA)-start;i++){
              const old=start+i<endB?before[start+i]:undefined,now=start+i<endA?after[start+i]:undefined;
              if(old!==now&&++count<100)changes.push([start+i+1,old,now]);
            }
            sheet.insertBefore(grid(changes),sheet.children[4]);if(count>=100)sheet.insertBefore(hint('First 99 differing lines'),sheet.children[4]);
          }
          sheet.append(hint('Up to five prior text previews are retained locally. History covers versions opened here.'));
        }
        sheet.insertBefore(save,sheet.children[2]);
      }catch(e){if(token===generation)sheet.replaceChildren(back,hint(e.message),save);}
    }
    // Setup stays in this sheet while the provider owns its browser or code prompt.
    const providers=[['claude','Claude','Claude Code'],['gemini','Gemini','Google Antigravity']];
    let preparing='',guideError='',autoEnable=false,checking=false,guideKey='',checked=false;
    const inGuide=()=>dialog.open&&page==='accounts';
    const signedIn=()=>!!getState().account?.type&&getState().authState!=='signed_out';
    const environmentReady=()=>getState().linux?.installed&&getState().linux?.enabled&&!getState().linux?.busy;
    const size=n=>n>=1e9?(n/1e9).toFixed(1)+' GB':Math.ceil(n/1e6)+' MB';
    async function checkAgents(force=false){
      if(checking||!environmentReady()||!signedIn()||getState().busy)return;
      checking=true;checked=true;guideError='';drawGuide();
      try{
        const error=await agentUi.refreshProviders(force);
        if(error)guideError=error.message;
      }finally{checking=false;drawGuide();}
    }
    async function step(label,fn){
      if(preparing)return;
      preparing=label;guideError='';drawGuide();
      try{await fn();}
      catch(e){guideError=e.message||'Setup stopped. Try again.';}
      finally{preparing='';syncGuide();}
    }
    async function runtime(action){
      const result=await call('linux.'+action,action==='enable'?{enabled:true}:{});
      if(result&&typeof result.installed==='boolean'){if(linuxChanged)linuxChanged(result);else getState().linux=result;}
    }
    function syncGuide(){
      const info=getState().linux;
      if(autoEnable&&!preparing&&info&&!info.busy){
        autoEnable=false;
        if(info.installed&&!info.enabled&&info.state==='ready'){
          step('Enabling tools…',()=>runtime('enable'));return;
        }
      }
      if(!inGuide())return;
      if(!environmentReady())checked=false;
      if(!checked&&!preparing&&environmentReady()&&signedIn()&&!getState().busy)checkAgents();
      drawGuide();
    }
    function accountTitle(parent,id,name,detail,status){
      const strip=make('div',null,'ens-account-line'),copy=make('div');
      const mark=make('span',id==='codex'?'O':name[0],'ens-letter '+id);
      mark.setAttribute('aria-hidden','true');
      copy.append(make('strong',name),make('small',detail));strip.append(mark,copy);
      if(status)strip.append(make('span',status,'ens-badge'));
      parent.append(strip);
    }
    let download=null;
    function paintDownload(info){
      if(!download||!info)return;
      const {meter,text,phase}=download,total=info.totalBytes||info.downloadBytes;
      if(total&&info.state==='downloading'){meter.max=total;meter.value=info.downloadedBytes||0;}
      text.textContent=phase+' phone tools…'+(meter.max>1?' '+Math.round(100*meter.position)+'%':'');
    }
    function drawGuide(){
      if(!inGuide())return;
      const s=getState(),info=s.linux,logged=signedIn();
      const ids=peers().map(a=>a.id);
      const busy=s.busy||s.proBusy;
      const setup=providers.map(([id])=>agentUi.progress(id));
      const {downloadedBytes,...steady}=info||{};
      const key=JSON.stringify([logged,s.ready,s.authState,s.authError,busy,info?steady:info,ids,checking,preparing,guideError,
        providers.map(([id],i)=>[agentUi.cap(id).state,agentUi.cap(id).auth,setup[i].running,setup[i].verifying,setup[i].action])]);
      if(key===guideKey){paintDownload(info);return;}
      guideKey=key;download=null;
      const scroll=dialog.scrollTop;
      sheet.replaceChildren();
      const add=(parent,label,fn,primary=true,disabled=false)=>{
        const b=button(label,fn,primary?'ens-next':'ens-action');
        b.disabled=!!(disabled||preparing);parent.append(b);return b;
      };
      if(busy)sheet.append(hint('Finish the current task before changing your team.'));
      if(guideError){
        const alert=hint(guideError);alert.setAttribute('role','alert');sheet.append(alert);
      }
      const account=make('section',null,'ens-card');
      accountTitle(account,'codex','ChatGPT','Runs Codex',logged?'✓ In chat':'');
      sheet.append(account);
      if(!logged){
        if(s.authState==='signed_out'||(!s.authState&&s.ready)){
          account.append(hint('Start here. ChatGPT runs the main chat, even when you use Claude or Gemini.'));
          add(account,'Sign in with ChatGPT',()=>step('Connecting…',()=>startLogin(false)),true,busy);
        }else{
          account.append(hint(s.authError||'Checking your saved ChatGPT sign-in…'));
          add(account,'Check ChatGPT',()=>step('Checking…',async()=>renderState(await call('auth.refresh'))),false,busy);
        }
        for(const [id,name,detail] of providers){
          const row=make('section',null,'ens-card');accountTitle(row,id,name,detail,'Next');sheet.append(row);
        }
        sheet.append(hint('After you sign in, you can add either or both accounts here. No API keys required.'));
      }else if(!environmentReady()){
        const card=make('section',null,'ens-card');
        card.append(make('strong','Set up Claude and Gemini','ens-subtitle'));
        sheet.append(card);
        if(!info){
          card.append(hint('Check which tools are already on this phone.'));
          add(card,'Check this phone',()=>step('Checking…',()=>runtime('status')));
        }else if(info.supported===false){
          card.append(hint('This device cannot run the required Linux tools. You can still chat with Codex.'));
        }else if(info.busy){
          const phase={downloading:'Downloading',verifying:'Verifying',extracting:'Unpacking',checking:'Checking'}[info.state]||'Preparing';
          const meter=make('progress');meter.setAttribute('aria-label',phase);
          const text=hint('');download={meter,text,phase};paintDownload(info);
          card.append(text,meter);
          add(card,'Cancel download',()=>step('Stopping…',async()=>{autoEnable=false;await runtime('cancel');}),false);
        }else{
          card.append(hint('Both agents use a shared Linux environment on your phone. Enabling it also makes Linux available to Codex and the terminal.'));
          if(!info.installed&&info.downloadBytes)card.append(hint(size(info.downloadBytes)+' download'+(info.requiredFreeBytes?' · '+size(info.requiredFreeBytes)+' free space needed':'')));
          if(info.error)card.append(hint(info.error));
          add(card,info.installed?'Enable phone tools':'Download and enable tools',()=>step('Preparing…',async()=>{
            if(info.installed)return runtime('enable');
            autoEnable=true;
            try{await runtime('install');}catch(e){autoEnable=false;throw e;}
          }),true,busy);
        }
      }else{
        sheet.append(hint('Connected agents join new chats automatically. Adding one here shares this conversation with it.'));
        for(const [i,[id,name,detail]] of providers.entries()){
          const row=make('section',null,'ens-card'),cap=agentUi.cap(id),progress=setup[i];
          row.dataset.account=id;
          const joined=ids.includes(id),ready=cap.state==='ready'&&cap.auth==='signed_in';
          const pending=setup.some(p=>p.running||p.verifying);
          const launch=action=>agentUi.setupAgent(id,action);
          accountTitle(row,id,name,detail,ready?(joined?'✓ In chat':'Connected'):'');
          sheet.append(row);
          if(progress.running){
            add(row,progress.action==='install'?'View installation':'Continue sign-in',()=>launch(progress.action));
          }else if(checking||progress.verifying){
            row.append(hint('Checking connection…'));
          }else if(ready){
            add(row,'Sign in again',()=>launch('login'),false,busy||pending);
            if(!joined)add(row,'Add '+name+' to chat',()=>step('Adding '+name+'…',async()=>{
              const state=await agentUi.addToChat(id);
              if(state?.agents)renderState(state);
            }),true,busy||pending);
          }else if(['missing','unsupported'].includes(cap.state)){
            row.append(hint('One-time installation on this phone. Sign in after it finishes.'));
            add(row,(cap.state==='missing'?'Install ':'Update ')+detail,()=>launch('install'),true,busy||pending);
          }else if(cap.state==='login_required'){
            row.append(hint(id==='claude'?'Use your Claude subscription in the browser.':'Use the Google account for your Gemini plan.'));
            add(row,id==='claude'?'Sign in with Claude':'Sign in with Google',()=>launch('login'),true,busy||pending);
          }else{
            row.append(hint('Sign-in unconfirmed. Check the connection or sign in below.'));
            if(cap.reason)row.append(hint(cap.reason));
            add(row,id==='gemini'?'Sign in with Google':'Sign in again',()=>launch('login'),id==='gemini',busy||pending);
            if(id!=='gemini'||cap.state==='unavailable')add(row,'Repair installation',()=>launch('install'),false,busy||pending);
          }
        }
        if(info.error)sheet.append(hint(info.error));
        if(!info.separateAgents){
          const repair=make('section',null,'ens-card');
          repair.append(heading('Setup stuck on OpenSSL?'));
          const start=()=>step('Preparing a clean environment…',async()=>{
            checked=false;
            await runtime('repairAgents');
          });
          add(repair,'Repair agent tools',()=>{
            repair.replaceChildren(heading('Set up fresh agent tools?'),
              hint('Download a separate Linux environment for Claude and Gemini. Your original Linux files, ChatGPT sign-in and chats stay in place. Both agents will need a fresh install and sign-in.'),
              hint(size(info.downloadBytes||151744988)+' download · allow at least '+size(info.requiredFreeBytes||1620172444)+' free, plus space for the agents.'));
            add(repair,'Download fresh tools',start);
            add(repair,'Cancel',()=>{guideKey='';drawGuide();},false);
          },false,checking||busy||setup.some(p=>p.running||p.verifying));
          sheet.append(repair);
        }else sheet.append(hint('Using separate agent tools. Install each agent above, then sign in.'));
        add(sheet,'Check connections',()=>checkAgents(true),false,checking||busy||setup.some(p=>p.running||p.verifying));
      }
      if(preparing)sheet.append(hint(preparing));
      if(logged)add(sheet,'Back to chat',dismiss,false);
      if(logged&&ids.length)add(sheet,'Manage access',()=>go('agents-toggle'),false);
      dialog.scrollTop=scroll;
    }
    function connectAgents(){
      checked=false;guideError='';guideKey='';open('accounts');
      if(signedIn()&&!getState().linux)step('Checking phone…',()=>runtime('status'));
    }
    agentUi.setGuide(connectAgents,syncGuide);

    function open(key) {
      generation++;refreshTasks=null;page=key;redirecting=false;
      $('ens-heading').textContent=tabs[key]||{accounts:'Connect agents',board:'Team activity',projects:'Projects',mode:'Workflow',models:'Models & effort'}[key];
      sheet.replaceChildren();
      if(tabs[key])desk(key);
      else if(key==='mode') {
        configure();
      } else if(key==='projects') {
        sheet.append(button('+  New project',()=>go('add-project'),'ens-action'));
        for(const p of getState().projects||[]){
          const keys=p.workspaceKeys||[p.key], history=(getState().sessions||[]).filter(s=>keys.includes(s.workspaceKey));
          const b=button('',()=>{dismiss();return selectProject(p.key);},'ens-row');
          b.append(make('strong',p.name),make('span',p.selected?'Current':history.length+' chats'),make('small',p.available===false?'Reconnect the folder in the sidebar':history[0]?.title||'Open project'));
          sheet.append(b);
        }
        sheet.append(button('New general chat',()=>{dismiss();return newChat('');},'ens-action'));
        sheet.append(make('p','Projects share a folder and memory. Each conversation keeps its own workload and usage controls.'));
      } else if(key==='models') {
        modelKey='';drawModels();
      } else if(key!=='accounts') {
        signature='';drawBoard();
      }
      show(dialog.id);sheet.scrollTop=0;dialog.scrollTop=0;
      if(key==='accounts')syncGuide();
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
      sheet.append(action('Connect or add agents',connectAgents),action('Advanced account settings',()=>{dismiss();openAccountSettings();}));
      sheet.append(make('p','Options come from your accounts. Some models have a fixed effort level.'));
    }
    function drawBoard(){
      const s=getState(), plan=s.teamPlan, rows=usage(), active=s.agentRun?.states||{};
      // Rebuilding would discard a redirect that is being typed. Redraw once the run ends.
      if(redirecting&&plan?.status==='running')return;
      redirecting=false;
      const key=JSON.stringify([rows,active,plan,s.busy,s.invocations?.slice(0,8),refreshing]);
      if(signature===key) return;
      signature=key;
      const top=sheet.scrollTop;sheet.replaceChildren();
      sheet.append(action('Connect or add agents',connectAgents));
      if(plan) {
        sheet.append(make('h3',modes[plan.mode]?.[0]+' · '+plan.status),make('p',plan.stage+' · '+plan.calls+' / '+plan.limit+' calls'));
        if(plan.reason)sheet.append(hint(plan.reason));
        if(plan.status==='running')sheet.append(hint('Hold and redirect apply before the next turn. Other participants can answer while someone is on hold.'));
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
          row.append(meter,make('small',a.used+'% used · '+(a.stale?'Refresh needed · ':'')+(a.window.label||'Limit')+(a.window.reset?' · Resets '+a.window.reset:'')));
        } else row.append(make('small','Usage unavailable'));
        const warning=forecast(a);
        if(warning)row.append(make('small',warning));
        if(plan?.status==='running')row.append(teamControls(a,plan));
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
    let pruned=false;
    function pruneStoredControls(account){
      const s=getState();
      if(pruned||!account||!Array.isArray(s.sessions)||!s.sessions.length)return;
      pruned=true;
      const live=new Set(s.sessions.map(x=>x.id));
      try{
        for(let i=localStorage.length-1;i>=0;i--){
          const name=localStorage.key(i);
          if(!name?.startsWith('ensemble:v2:'))continue;
          let parts;try{parts=JSON.parse(name.slice(12));}catch{continue;}
          if(Array.isArray(parts)&&parts[0]===account&&parts[2]&&!live.has(parts[2]))localStorage.removeItem(name);
        }
      }catch{}
    }
    // Only populate empty drafts. Disabled entries represent an explicit removal.
    let joining=false, checkedDraft='', attempted='', draftNumber=0, skipped='';
    const draftKey=()=>scope+'#'+draftNumber;
    const waiting=()=>joining&&!getState().threadId&&skipped!==draftKey();
    function resetDraft(){draftNumber++;scope='';}
    function fillDraft(){
      const s=getState();
      if(joining||s.threadId||s.messages?.length||!signedIn()||s.busy||s.proBusy||!environmentReady()||inGuide())return;
      const key=draftKey();
      if(skipped===key)return;
      const missing=providers.map(([id])=>id).filter(id=>!s.agents?.some(a=>a.id===id));
      if(!missing.length)return;
      const verify=checkedDraft!==key&&missing.some(id=>!agentUi.cap(id).state||agentUi.cap(id).state==='unchecked');
      const ready=missing.filter(id=>agentUi.cap(id).state==='ready'&&agentUi.cap(id).auth==='signed_in');
      if(!verify&&(!ready.length||attempted===key+ready.join()))return;
      joining=verify?'checking':'adding';
      const finish=()=>{joining=false;render();};
      if(verify){
        checkedDraft=key;
        agentUi.refreshProviders().finally(finish);
      }else{
        attempted=key+ready.join();
        agentUi.joinTeam(ready).then(snapshot=>{
          if(snapshot?.agents&&key===draftKey()&&!getState().threadId)renderState(snapshot);
        }).catch(e=>toast(e.message)).finally(finish);
      }
    }
    let changingAccess=false;
    function syncAccess(){
      const control=$('ens-access'),s=getState();
      control.disabled=changingAccess||!!s.busy||!!s.proBusy||!!s.agentRun||typeof s.fullTeamAccess!=='boolean';
      if(!changingAccess)control.checked=s.fullTeamAccess===true;
      $('ens-access-note').textContent=changingAccess?'Saving…':control.disabled?'Available when the team is idle.':
        control.checked?'All chats · Agents can change files, run commands and use permitted phone controls without asking.':'Using individual permissions and approvals in all chats.';
    }
    $('ens-access').onchange=async e=>{
      if(changingAccess)return;
      const enabled=e.target.checked;
      changingAccess=true;syncAccess();
      try{
        const result=await call('team.access.set',{enabled});
        if(result?.fullTeamAccess!==enabled)throw new Error('Could not confirm access. Check permissions.');
        renderState(result);
      }catch(error){toast(error.message);}
      finally{changingAccess=false;syncAccess();}
    };
    function render(){
      syncAccess();
      const s=getState(), keys=[s.accounts?.find(a=>a.active)?.key||'',s.workspace?.key||''];
      const next='ensemble:v2:'+JSON.stringify([...keys,s.threadId||'']);
      if (next!==scope){
        const firstTurn=scope==='ensemble:v2:'+JSON.stringify([...keys,''])&&s.threadId&&s.teamSettings?.code===true;
        if(scope&&dialog.open&&page!=='accounts')dismiss();
        if(s.threadId&&peers().length&&!s.agentProviders?.length&&!s.busy)agentUi.refreshProviders().catch(()=>{});
        scope=next;generation++;fileQuery='';filter='';
        pruneStoredControls(keys[0]);
        let v,legacy;
        try {v=JSON.parse(localStorage.getItem(scope));legacy=JSON.parse(localStorage.getItem('ensemble:v1:'+JSON.stringify(keys)));}catch{}
        v=s.threadId?(v||s.teamSettings||legacy||{}):{};
        // Beta 6 left the Code toggle sticky. Require an explicit selection in this UI.
        if(!v.explicitMode)v={...v,code:firstTurn?prefs?.code===true:false};
        prefs={...(v.together?{together:true}:{}),mode:modes[v.mode]?v.mode:'chat',budget:v.budget||v.limit||6,warn:v.warn||80,ceiling:v.ceiling||85,code:v.code===true,
          weights:v.weights||{claude:60,codex:20,gemini:20},profile:v.profile||'balanced',...(v.leadChosen?{leadChosen:true}:{}),
          leader:v.leadChosen||v.leader==='gemini'||(v.mode&&v.mode!=='chat'&&v.mode!=='auto'&&v.leader)?v.leader:'claude',rounds:v.rounds||2,fallback:v.fallback===true};
        if(firstTurn&&prefs.code)try{localStorage.setItem(scope,JSON.stringify({...prefs,explicitMode:true}));}catch{}
      }
      if(dialog.open&&page==='tasks'&&refreshTasks&&revision!==s.taskRevision){revision=s.taskRevision;refreshTasks();}
      syncGuide();
      fillDraft();
      const welcomeConnect=$('ens-welcome-agents');
      const canSkip=waiting()&&joining==='checking';
      welcomeConnect.hidden=!signedIn()||(!canSkip&&(waiting()||providers.every(([id])=>peers().some(a=>a.id===id))))||!!s.messages?.length;
      welcomeConnect.textContent=canSkip?'Skip check for this chat':'Connect agents';
      $('ens-members').textContent=waiting()?'Checking…':peers().length?roster().length+' agents':'Codex';
      $('agents-toggle').title=roster().map(a=>a.name).join(', ');
      $('header-project').textContent=prefs.code?'Code mode':s.workspace?.selected?s.workspace.name:'General chat';
      $('ens-general').setAttribute('aria-pressed',String(!prefs.code));
      $('prompt').setAttribute('aria-label',peers().length?'Message the team':'Message Codex');
      $('ens-count').textContent=signedIn()?roster().length+' in chat':'Sign in';
      $('ens-code').setAttribute('aria-pressed',String(prefs.code));

      $('ens-mode').textContent=modes[prefs.mode][0];
      $('prompt').placeholder=prefs.code?t('Describe a change…'):peers().length?t('Message the team…'):t('Message Codex…');
      $('welcome-title').textContent=prefs.code?t('What shall we build?'):t('How can I help?');
      $('welcome-description').textContent=prefs.code?t('Inspect files, run checks and review changes.'):peers().length?roster().map(a=>a.name).join('  ·  '):waiting()?'Checking accounts…':'Codex';
      if(s.authState==='signed_out'){
        $('welcome-title').textContent=t('Welcome to Ensemble');
        $('welcome-description').textContent=t('Start with ChatGPT, then add Claude or Gemini.');
      }
      const high=usage().filter(a=>forecast(a)||a.used!=null&&a.used>=Math.min(prefs.warn,prefs.ceiling));
      const warning=$('ens-warning');
      warning.hidden=!high.length;
      const summary=high.map(a=>a.name+' '+a.used+'% used'+(a.stale?' · refresh':a.used>=prefs.ceiling?' · stop':forecast(a)?' · near stop':'')).join(' · ');
      warning.textContent=summary+'   ›';
      if(summary!==announced){announced=summary;$('ens-announce').textContent=summary;}
      const plan=s.teamPlan, bar=$('ens-progress');
      bar.hidden=!plan || (plan.status==='completed'&&['chat','auto'].includes(plan.mode));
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
    for (const [id,key] of Object.entries({desk:'tasks',board:'board',progress:'board',warning:'board',model:'models',projects:'projects'})) $('ens-'+id).onclick=()=>open(key);
    const menu=$('chat-menu');
    $('ens-menu').onclick=()=>{
      syncAccess();
      $('ens-advanced').open=prefs.code;
      const fast=menu.querySelector('[data-tool="fast-mode"]');
      fast.disabled=$('fast-mode').disabled;
      fast.textContent='Fast mode · '+($('fast-mode').getAttribute('aria-pressed')==='true'?'On':'Off');
      show(menu.id);menu.scrollTop=0;
    };
    menu.addEventListener('click',e=>{
      if(e.target.closest('button:not([data-close])'))close(menu.id);
    },true);
    $('ens-general').onclick=()=>set({code:false});
    $('ens-code').onclick=()=>set({code:true});
    $('ens-new').onclick=()=>newChat('').catch(e=>toast(e.message));
    $('ens-workflow').onclick=()=>open('mode');
    dialog.addEventListener('close',()=>{if(page==='accounts')render();});
    $('ens-invite').onclick=connectAgents;
    $('ens-welcome-agents').onclick=()=>{
      if(waiting()&&joining==='checking'){skipped=draftKey();render();}
      else connectAgents();
    };
    $('ens-tools').onclick=e=>{const id=e.target.dataset.tool;if(id==='model-picker-permissions')show('options-dialog');else if(id)go(id);};
    return {options,canSend,render,joining:waiting,resetDraft,preview,connectAgents,syncGuide};
  }
  window.Ensemble={init};
})();
