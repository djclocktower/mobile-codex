'use strict';
// Runs invited Claude/Antigravity turns for the Engine. The Engine owns the
// conversation, its order and its history; this process only drives the CLIs.
const {CliProvider,lines,turnImages}=require('./providers.cjs');
const {listLocalModels,runLocalModel}=require('./local-models.cjs');
const pending=new Map();let seq=0,closed=false;
const write=value=>{if(!closed)process.stdout.write(JSON.stringify(value)+'\n');};
const emit=(method,params)=>write({method,params});
const host=(method,params)=>new Promise((resolve,reject)=>{
  if(closed){reject(new Error('The Android connection was closed.'));return;}
  // Only the user ends a question, and only the app ends a command: neither has a time limit here.
  const id='host-'+(++seq);const timer=method==='approve'||method==='tool'?null:setTimeout(()=>{pending.delete(id);reject(new Error('The Android connection timed out.'));},240000);
  pending.set(id,{resolve:v=>{clearTimeout(timer);resolve(v);},reject:e=>{clearTimeout(timer);reject(e);}});
  write({id,method:'host.'+method,params});
});
const root=process.argv[2];
const providers={claude:new CliProvider('claude',{root,host,emit}),agy:new CliProvider('agy',{root,host,emit})};
const runs=new Map();
let providerChecks=Promise.resolve();

function start(p) {
  const local=p.provider==='local',provider=providers[p.provider];if(!local&&!provider)throw new Error('Unsupported agent.');
  if(local&&(p.mode!=='chat'||p.images?.length))throw new Error('Local models are chat-only.');
  const runId=String(p.runId||'');if(!/^[A-Za-z0-9-]{1,64}$/.test(runId)||runs.has(runId))throw new Error('Invalid agent run ID.');
  if(!/^[A-Za-z0-9_-]{1,80}$/.test(String(p.sessionId||'')))throw new Error('Invalid chat ID.');
  const prompt=String(p.prompt||'');if(!prompt||prompt.length>200000)throw new Error('The context for the agent is empty or too long.');
  const images=turnImages(p.images);
  // The CLI provider calls this pair a room and a member; here the room is one chat.
  const room={id:p.sessionId,runId,mode:p.mode||'chat',team:p.team===true,projectKey:p.projectKey||''};
  const member={id:p.memberId,model:String(p.model||''),effort:String(p.effort||''),approvalMode:p.approvalMode||'ask',session:{id:String(p.nativeSession||'')}};
  const controller=new AbortController(),signal=controller.signal;let text='';
  const send=(kind,data={})=>emit('agents.event',{runId,kind,...data});
  runs.set(runId,controller);
  (async()=>{
    if(local){
      send('status',{status:'working'});
      const final=await runLocalModel(p.localProfile,prompt,signal);
      if(signal.aborted)throw new Error('The reply was stopped.');
      send('final',{text:final,sessionId:''});return;
    }
    await provider.validate(member);
    if(signal.aborted)throw new Error('The reply was stopped.');
    const result=await provider.run({room,member,prompt,images,signal,
      approve:async(title,detail,callId)=>{if(signal.aborted)return {allow:false};return host('approve',{runId,sessionId:room.id,memberId:member.id,title,detail,callId});},
      event:e=>{if(signal.aborted)return;
        if(e.kind==='session')send('session',{id:e.id});
        if(e.kind==='delta'){const delta=String(e.text||'');if(text.length+delta.length>1000000){controller.abort();return;}text+=delta;send('delta',{text:delta});}
        if(e.kind==='thinking')send('thinking',{text:String(e.text||'')});
        if(e.kind==='step')send('step',{update:e.update===true,step:{...e.step,...(e.step.output?{output:e.step.output.slice(-65536)}:{}),...(e.step.diff?{diff:e.step.diff.slice(0,131072)}:{})}});
        if(e.kind==='status')send('status',{status:e.status||'working'});}});
    if(signal.aborted)throw new Error('The reply was stopped.');
    const final=String(result.text||text);
    if(final.length>1000000)throw new Error('The reply exceeded the 1,000,000-character limit.');
    if(!result.sessionId)throw new Error('The provider did not return a session ID.');
    send('final',{text:final,sessionId:result.sessionId});
  })().catch(error=>send('error',{message:String(error?.message||error).slice(0,1000),interrupted:signal.aborted,resetsAt:error?.resetsAt||0,terminationConfirmed:error?.terminationConfirmed===true}))
    .finally(()=>runs.delete(runId));
  return {ok:true};
}
function stop(runId){const controller=runs.get(String(runId||''));controller?.abort();return {ok:true};}

async function action(method,p={}) {
  if(shuttingDown)throw new Error('The agent connection is shutting down.');
  const provider=()=>{if(!providers[p.provider])throw new Error('Choose an agent.');return providers[p.provider];};
  switch(method) {
    case 'agents.providers':return {providers:Object.values(providers).map(p=>p.cap)};
    case 'agents.providers.check': {
      // One at a time: PRoot CLIs started together slow each other past their time limits.
      const selected=p.provider?[provider()]:Object.values(providers);
      const task=providerChecks.then(async()=>{
        const checked=[];for(const item of selected)checked.push(await item.check({force:p.force===true}));
        return {providers:checked};
      });
      providerChecks=task.catch(()=>{});return task;
    }
    case 'agents.local.models':return {models:await listLocalModels(p.baseUrl)};
    case 'agents.run':return start(p);
    case 'agents.stop':return stop(p.runId);
    case 'agents.stopAll':for(const controller of runs.values())controller.abort();return {ok:true};
    case 'agents.shutdown':await shutdown();setTimeout(()=>process.exit(),20);return {ok:true};
    case 'agents.provider.connect':return provider().setupStart('connect');
    case 'agents.provider.logout':return provider().setupStart('logout');
    case 'agents.provider.input':return provider().setupInput(p.text);
    case 'agents.provider.stop':return provider().setupStop();
    default:throw new Error('This agent request is not supported.');
  }
}
lines(process.stdin,async message=>{
  if(!message.method){const callback=pending.get(message.id);if(callback){pending.delete(message.id);message.error?callback.reject(new Error(message.error.message)):callback.resolve(message.result||{});}return;}
  try {const result=await action(message.method,message.params);if(message.id!=null)write({id:message.id,result});}
  catch(error){if(message.id!=null)write({id:message.id,error:{code:-32000,message:error.message}});else emit('agents.error',{message:error.message});}
},error=>{emit('agents.error',{message:error.message});detach();});
let shuttingDown=false,shutdownTask;
function shutdown(detached=false){
  if(detached){closed=true;for(const callback of pending.values())callback.reject(new Error('The Android connection was closed.'));pending.clear();}
  if(shutdownTask)return shutdownTask;
  shuttingDown=true;for(const controller of runs.values())controller.abort();
  shutdownTask=Promise.allSettled([providers.claude.dispose(),providers.agy.dispose()]);return shutdownTask;
}
const detach=()=>shutdown(true).finally(()=>process.exit());
process.stdin.once('end',detach);process.once('SIGTERM',detach);process.once('SIGINT',detach);
