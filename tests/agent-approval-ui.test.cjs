const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs'),path=require('node:path');
const {JSDOM}=require('jsdom');
const root=path.join(__dirname,'../app/src/main/assets/web');
const tick=()=>new Promise(resolve=>setImmediate(resolve));

test('participants show only their actual approval modes and independent running states',async t=>{
 const dom=new JSDOM(fs.readFileSync(path.join(root,'index.html'),'utf8'),{runScripts:'outside-only'});
 t.after(()=>dom.window.close());const w=dom.window,d=w.document,calls=[];
 const state={approvalMode:'auto-review',agents:[
  {id:'claude',provider:'claude',name:'Claude',model:'m',mode:'write',approvalMode:'ask'},
  {id:'gemini',provider:'agy',name:'Gemini',model:'g',mode:'write',approvalMode:'ask'}],
  agentProviders:[{id:'claude',state:'ready',nativeAutoReview:true,models:[{id:'m'}]},
   {id:'agy',state:'ready',models:[{id:'g'}]}],
  agentRun:{active:['codex','claude','gemini'],states:{codex:'responding',claude:'working',gemini:'waiting'},queue:[]}};
 w.eval(fs.readFileSync(path.join(root,'agents-ui.js'),'utf8'));
 const ui=w.MobileCodexAgents.init({getState:()=>state,call:async(action,args)=>{calls.push({action,args});return {};},
  agentAvatar:(id,name)=>{const avatar=w.document.createElement('span');avatar.textContent=name;return avatar;},closeFilePanel:()=>{},usageGauge:()=>d.createElement('div')});
 d.querySelector('#agents-toggle').click();
 for(const id of ['codex','claude','gemini'])d.querySelector('.agent-card[data-agent='+id+'] .agent-row').click();
 const options=label=>[...d.querySelector('select[aria-label="'+label+'"]').options].map(o=>o.value);
 assert.deepEqual(options('Claude Approval handling'),['ask','auto-review','allow-all']);
 assert.deepEqual(options('Gemini Approval handling'),['ask','allow-all']);
 assert.deepEqual(options('Codex approval mode'),['ask','auto-review','allow-all']);
 assert.equal(d.querySelector('[data-agent=claude].agent-card').dataset.status,'working');
 assert.equal(d.querySelector('[data-agent=gemini].agent-card').dataset.status,'waiting');
 const approval=d.querySelector('select[aria-label="Claude Approval handling"]');
 approval.value='auto-review';approval.dispatchEvent(new w.Event('change'));await tick();
 assert.deepEqual(JSON.parse(JSON.stringify(calls.at(-1))),{action:'chat.agents.set',args:{agents:[{id:'claude',approvalMode:'auto-review'}]}});
 state.agents[0].approvalMode='auto-review';
 state.agentProviders[0].autoReviewUnavailableModels=['m'];ui.render();
 assert.deepEqual(options('Claude Approval handling'),['','ask','allow-all']);
 assert.equal(d.querySelector('select[aria-label="Claude Approval handling"]').value,'');
 assert.equal(state.agents[0].approvalMode,'auto-review','do not silently save a manual fallback');
 state.agents[1].mode='read';ui.render();
 assert.equal(d.querySelector('select[aria-label="Gemini Approval handling"]').disabled,true);
});

test('a refused participant model change is reported instead of silently snapping back',async t=>{
 const dom=new JSDOM(fs.readFileSync(path.join(root,'index.html'),'utf8'),{runScripts:'outside-only'});
 t.after(()=>dom.window.close());const w=dom.window,d=w.document,toasts=[];
 const state={agents:[{id:'gemini',provider:'agy',name:'Gemini',model:'gemini-4-helium',mode:'chat',approvalMode:'ask'}],
  agentProviders:[{id:'agy',state:'ready',models:[{id:'gemini-4-helium',efforts:[]},{id:'gemini-4-neon',efforts:[]}]}]};
 w.eval(fs.readFileSync(path.join(root,'agents-ui.js'),'utf8'));
 w.MobileCodexAgents.init({getState:()=>state,toast:message=>toasts.push(message),
  call:async()=>{throw new Error('Participants cannot be changed while an agent is answering. Stop it first.');},
  agentAvatar:(id,name)=>{const avatar=w.document.createElement('span');avatar.textContent=name;return avatar;},closeFilePanel:()=>{},usageGauge:()=>d.createElement('div')});
 d.querySelector('#agents-toggle').click();
 d.querySelector('.agent-card[data-agent=gemini] .agent-row').click();
 const model=d.querySelector('select[aria-label="Gemini Model"]');
 model.value='gemini-4-neon';model.dispatchEvent(new w.Event('change'));await tick();await tick();
 assert.deepEqual(toasts,['Participants cannot be changed while an agent is answering. Stop it first.']);
 assert.equal(d.querySelector('select[aria-label="Gemini Model"]').value,'gemini-4-helium','the select shows the model that is really saved');
});

for(const [name,ids,shown] of [['without Neon',['gemini-4-hydrogen-high'],true],['with Neon',['gemini-4-hydrogen-high','gemini-4-neon-high'],false]])
test('a Gemini account '+name+(shown?' is told why it is missing':' gets no plan notice'),t=>{
 const dom=new JSDOM(fs.readFileSync(path.join(root,'index.html'),'utf8'),{runScripts:'outside-only'});
 t.after(()=>dom.window.close());const w=dom.window,d=w.document;
 const state={agents:[{id:'gemini',provider:'agy',name:'Gemini',model:ids[0],mode:'chat',approvalMode:'ask'}],
  agentProviders:[{id:'agy',state:'ready',auth:'signed_in',models:ids.map(id=>({id,efforts:[]}))}]};
 w.eval(fs.readFileSync(path.join(root,'agents-ui.js'),'utf8'));
 w.MobileCodexAgents.init({getState:()=>state,toast:()=>{},call:async()=>({}),
  agentAvatar:(id,label)=>{const avatar=d.createElement('span');avatar.textContent=label;return avatar;},closeFilePanel:()=>{},usageGauge:()=>d.createElement('div')});
 d.querySelector('#agents-toggle').click();
 d.querySelector('.agent-card[data-agent=gemini] .agent-row').click();
 assert.equal(/not offering Gemini 4 Neon/.test(d.querySelector('.agent-card[data-agent=gemini]').textContent),shown);
 assert.equal([...d.querySelector('select[aria-label="Gemini Model"]').options].some(o=>o.value==='gemini-4-neon-high'),!shown);
});
