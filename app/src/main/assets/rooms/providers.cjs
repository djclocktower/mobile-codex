'use strict';
const fs=require('node:fs');
const path=require('node:path');
const http=require('node:http');
const {spawn}=require('node:child_process');
const {randomBytes}=require('node:crypto');
const {normalize}=require('./provider-events.cjs');

const limit=2*1024*1024;
const probeLimit=120000; // Above PROBE_SECONDS in provider-runtime.py, which bounds its own steps.
const probeFresh=300000; // Every probe starts several CLIs that share one credential file.
function lines(stream, receive, failure) {
  let pending='';stream.setEncoding('utf8');
  stream.on('data',chunk=>{pending+=chunk;if(Buffer.byteLength(pending)>limit){failure(new Error('The CLI output exceeded the limit.'));return;}
    let at;while((at=pending.indexOf('\n'))>=0){const line=pending.slice(0,at);pending=pending.slice(at+1);if(line.trim())try{receive(JSON.parse(line));}catch(error){failure(new Error('Could not read the structured CLI response.'));}}});
}
const visionTypes=new Set(['image/png','image/jpeg','image/webp']);
const imageTool={name:'read_attached_images',description:'View the images explicitly attached to the current user message. Returns image content, not filenames. Uses no external files.',
  inputSchema:{type:'object',properties:{key:{type:'string',description:'Attachment key from the current message'}},required:['key'],additionalProperties:false}};
function turnImages(images) {
  if(images===undefined)return [];
  if(!Array.isArray(images)||images.length>6)throw new Error('Invalid image attachment data.');
  let total=0;
  for(const image of images) {
    if(!visionTypes.has(image?.mime)||typeof image.data!=='string'||!image.data.length||image.data.length%4||
       /[^0-9a-zA-Z+/=]/.test(image.data)||image.data.indexOf('=')>=0&&!/^[^=]+={1,2}$/.test(image.data))
      throw new Error('Unsupported image attachment format.');
    total+=image.data.length;
  }
  if(total>1024*1024+24)throw new Error('The image attachments are too large.');
  return images;
}
function providerInput(provider,prompt,images,imageKey) {
  if(provider==='claude')return {type:'user',message:{role:'user',content:images.length?
    [{type:'text',text:prompt},...images.map(({mime,data})=>({type:'image',source:{type:'base64',media_type:mime,data}}))]:prompt}};
  const content=images.length?prompt+'\n\nThe current user message includes '+images.length+
    ' image attachment(s). Use the attachments server tool read_attached_images with key '+imageKey+' to view them before answering about their contents.':prompt;
  return {event:'user',message:{content}};
}
function choice(member,cap) {
  // Without a choice the CLI uses its own default.
  if(!member.model&&!member.effort)return;
  if(!cap.models?.length)throw new Error('Could not load the model list. Fetch it again from the account.');
  if(member.model && !cap.models.some(m=>m.id===member.model))throw new Error('This model is not in the provider\'s list. Check the status again.');
  const m=cap.models.find(m=>m.id===member.model);
  if(member.effort && !(m?.efforts||[]).includes(member.effort))throw new Error('This model does not offer that reasoning setting.');
}
// CLIs run as Node → PRoot → sh → provider-runtime.py → CLI. PRoot ignores SIGTERM and its
// tracees can outlive it while holding our pipes, so a stop must never wait on the pipes:
// close stdin first (provider-runtime.py stops its CLI on EOF), then signal the whole group.
const groups=process.platform!=='win32';
function signalGroup(child,signal) {
  try{if(groups&&child.pid){process.kill(-child.pid,signal);return;}}catch{}
  // Windows has no process groups: end the whole tree, or the CLI outlives its runner.
  if(!groups&&child.pid&&!exited(child)){try{spawn('taskkill',['/pid',String(child.pid),'/T','/F'],{stdio:'ignore',windowsHide:true}).on('error',()=>{});return;}catch{}}
  try{child.kill(signal);}catch{}
}
function exited(child){return child.exitCode!==null||child.signalCode!==null;}
function waitExit(child,ms) {
  if(exited(child))return Promise.resolve(true);
  return new Promise(resolve=>{const done=()=>{clearTimeout(timer);resolve(true);};const timer=setTimeout(()=>{child.off('exit',done);resolve(false);},ms);child.once('exit',done);});
}
/** Ends leftovers of an exited process group and releases its pipes so 'close' always fires. */
function release(child) {
  if(groups&&child.pid)try{process.kill(-child.pid,'SIGKILL');}catch{}
  for(const stream of [child.stdin,child.stdout,child.stderr])stream?.destroy();
}
async function terminate(child,grace=3000,termGrace=500) {
  if(!child)return true;
  if(!exited(child)) {
    try{child.stdin?.end();}catch{}
    if(!await waitExit(child,grace)){signalGroup(child,'SIGTERM');if(!await waitExit(child,termGrace)){signalGroup(child,'SIGKILL');await waitExit(child,3000);}}
  }
  const confirmed=exited(child);
  release(child);return confirmed;
}
/** A process that exits by itself may leave a child holding stdout; settle it shortly after. */
function settleOnExit(child) {
  let closed=false;child.once('close',()=>{closed=true;});
  child.once('exit',()=>setTimeout(()=>{if(!closed)release(child);},1000).unref());
  return child;
}

class CliProvider {
  constructor(id,{root,host,emit}) {this.id=id;this.root=root;this.host=host;this.emit=emit;this.sessions=new Map();this.setup=null;this.checkedAt=0;this.cap={id,name:id==='agy'?'Antigravity':'Claude Code',state:'unchecked',auth:'unknown',models:[],resume:true,streaming:true,approval:'mobile-mcp',nativeApproval:false};}
  async launch(action,config={},key='setup') {
    if(this.disposed)throw new Error('The provider connection was closed.');
    const dir=path.join(this.root,'work',this.id,key);fs.mkdirSync(dir,{recursive:true,mode:0o700});
    for(const name of ['provider-runtime.py','terminal_io.py','mobile-mcp.py'])fs.copyFileSync(path.join(__dirname,name),path.join(dir,name));
    fs.writeFileSync(path.join(dir,'run.json'),JSON.stringify(config),{mode:0o600});
    const launch=await this.host('launch',{provider:this.id,action,directory:dir});
    if(this.disposed)throw new Error('The provider connection was closed.');
    // Own process group, so a stop reaches PRoot's children too.
    return settleOnExit(spawn(launch.argv[0],launch.argv.slice(1),{cwd:dir,env:process.env,stdio:['pipe','pipe','pipe'],windowsHide:true,detached:groups}));
  }
  async check({force=false}={}) {
    if(this.setup||this.preparing||this.disposed)return this.cap;
    if(this.checking)return this.checking;
    // A running turn already uses the account; a second CLI would only compete for its token.
    if(this.cap.state==='ready'&&([...this.sessions.values()].some(s=>s.turn)||(!force&&Date.now()-this.checkedAt<probeFresh)))return this.cap;
    this.checking=this.probe().finally(()=>{this.checking=null;});return this.checking;
  }
  async probe() {
    let child,timer;
    try {
      child=await this.launch('probe');this.probeChild=child;
      if(this.preparing)throw new Error('The check was interrupted by an install or sign-in.');
      const data=await new Promise((resolve,reject)=>{
        let result;timer=setTimeout(()=>reject(new Error('The status check timed out.')),probeLimit);
        lines(child.stdout,e=>{if(e.kind==='probe')result=e;},reject);child.stderr.resume();
        child.once('error',reject);child.once('close',code=>{clearTimeout(timer);result?resolve(result):reject(new Error('The CLI check failed ('+code+'). Install and enable the Linux tools.'));});child.stdin.end();
      });
      this.settle(data);
    }catch(e){
      // Once the CLI could start, a failed check says nothing about the account. Not starting
      // at all means Linux itself is unavailable. A login that cancelled this check owns the state.
      if(!this.preparing&&!this.disposed)this.settle({state:child?'unverified':'unavailable',auth:'unknown',reason:e.message,models:[]});
    }
    finally{clearTimeout(timer);await terminate(child);if(this.probeChild===child)this.probeChild=null;}
    this.emit('agents.providers',{providers:[this.cap]});return this.cap;
  }
  settle({kind,steps,...data}) {
    if(data.state==='ready'&&data.auth!=='signed_in')data={...data,state:'unverified',auth:'unknown'};
    this.checkedAt=data.state==='ready'?Date.now():0;
    // Retained quota rows keep their original observation time after a failed probe.
    const usageUpdatedAt=data.state==='ready'&&data.usage?.length?Date.now():this.cap.usageUpdatedAt||0;
    // Only a signed-in or unanswered check may keep the lists from the last good one.
    const keep=['ready','unverified'].includes(data.state);
    this.cap={...this.cap,...data,id:this.id,nativeAutoReview:data.nativeAutoReview===true,autoReviewUnavailableModels:[],
      models:keep&&!data.models?.length?this.cap.models:data.models||[],usage:keep&&!data.usage?.length?this.cap.usage:data.usage||[],usageUpdatedAt:keep?usageUpdatedAt:0};
  }
  async validate(member) {
    if(this.setup||this.preparing||this.disposed)throw new Error('Wait for the provider\'s install, sign-in or shutdown to finish first.');
    if(this.cap.state!=='ready')await this.check();
    if(this.cap.state!=='ready')throw new Error(this.cap.reason||'Check the provider\'s installation and sign-in.');
    choice(member,this.cap);
    const approval=member.approvalMode||'ask';
    if(!['ask','allow-all','auto-review'].includes(approval))throw new Error('Unsupported approval mode.');
    if(approval==='auto-review'&&(this.id!=='claude'||!this.cap.nativeAutoReview||this.cap.autoReviewUnavailableModels?.includes(member.model)))
      throw new Error('Auto-review is not available for this CLI or model. Choose another approval mode for the participant.');
  }
  async setupStart(action) {
    if(!['connect','update','logout'].includes(action))throw new Error('Unsupported setup action.');
    if(this.setup||this.preparing)throw new Error('Finish the installation or sign-in already in progress first.');
    if([...this.sessions.values()].some(s=>s.turn))throw new Error('Stop the provider\'s reply first.');
    this.preparing=true;
    let child;
    try{if(this.checking){terminate(this.probeChild);await this.checking;}await this.close();child=await this.launch(action);this.setup=child;}
    finally{this.preparing=false;}
    this.cap.state='login';
    this.emit('agents.setup',{provider:this.id,kind:'started',action});
    lines(child.stdout,e=>this.emit('agents.setup',{provider:this.id,...e,...(e.kind==='runtime-error'?{kind:'error',text:e.message}:{})}),()=>this.emit('agents.setup',{provider:this.id,kind:'output',text:'Could not read the CLI output.'}));
    child.stderr.setEncoding('utf8');child.stderr.on('data',text=>this.emit('agents.setup',{provider:this.id,kind:'output',text:text.slice(0,4000)}));
    child.stdin.on('error',()=>{});
    child.once('error',e=>this.emit('agents.setup',{provider:this.id,kind:'error',text:e.message}));
    child.once('close',code=>{if(this.setup===child)this.setup=null;this.emit('agents.setup',{provider:this.id,kind:'exit',code});if(!this.disposed)this.check().catch(()=>{});});
    return {ok:true};
  }
  setupInput(text) {
    const child=this.setup;
    if(!child||child.exitCode!==null||child.signalCode||child.stdin.destroyed||!child.stdin.writable)throw new Error('No install or sign-in is in progress.');
    if(String(text).length>16000)throw new Error('The input is too long.');
    return new Promise((resolve,reject)=>child.stdin.write(JSON.stringify({text:String(text)})+'\n',error=>error?reject(new Error('Could not send the input. Check the install or sign-in status.')):resolve({ok:true})));
  }
  // Setup may be inside pacman, which removes its db.lck on SIGTERM once it reaches a safe point.
  // A quick SIGKILL there leaves the lock behind and breaks the next install or sign-in.
  async setupStop() {const child=this.setup;this.setup=null;await terminate(child,3000,15000);return {ok:true};}
  async run(input) {
    const {room,member,signal}=input, key=room.id+'-'+member.id;
    // CLIs read the tool list once, so joining or leaving a team needs a fresh one.
    const signatureFor=id=>JSON.stringify([room.mode,room.team===true,room.projectKey,member.model,member.effort,member.approvalMode||'ask',id]);
    const signature=signatureFor(member.session.id);
    let s=this.sessions.get(key);
    // Stop and immediate resend can arrive before the previous process exits.
    // Never replace its turn callbacks or write the new prompt into a dying CLI.
    if(s?.ending || s?.turn?.signal.aborted){await this.end(s);s=null;}
    if(s?.turn)throw new Error('This participant is already replying. Stop it first.');
    if(s){clearTimeout(s.idleTimer);s.idleTimer=null;}
    if(s && (s.signature!==signature||s.child.exitCode!==null||s.child.signalCode)){await this.end(s);s=null;}
    if(!s) {
      // Keep hot sessions without accumulating a CLI process for every room.
      if(this.sessions.size>=2){const idle=[...this.sessions.values()].find(value=>!value.turn);if(idle)await this.end(idle);}
      s={key,signature,turn:null,nativeAutoReview:false,token:randomBytes(32).toString('hex'),server:null,child:null};
      s.server=http.createServer((req,res)=>this.mcp(s,req,res));
      await new Promise((resolve,reject)=>{s.server.once('error',reject);s.server.listen(0,'127.0.0.1',resolve);});
      try{s.child=await this.launch('run',{sessionId:member.session.id,model:member.model,effort:member.effort,mode:room.mode,approvalMode:member.approvalMode||'ask',
        mcp:{port:s.server.address().port,token:s.token}},key);}catch(e){s.server.close();throw e;}
      this.sessions.set(key,s);
      lines(s.child.stdout,e=>{
        const turn=s.turn;if(!turn)return;
        turn.touch();
        if(this.id==='claude'&&e.type==='system'&&e.subtype==='init') {
          s.nativeAutoReview=e.permissionMode==='auto';
          if(turn.member.approvalMode==='auto-review'&&!s.nativeAutoReview) {
            this.cap.autoReviewUnavailableModels=[...new Set([...(this.cap.autoReviewUnavailableModels||[]),turn.member.model])];
            this.emit('agents.providers',{providers:[this.cap]});
            turn.reject(new Error('Claude could not turn on auto-review. Check the CLI, model and account settings, or choose another approval mode.'));
            this.end(s);return;
          }
        }
        if(e.kind==='runtime-error'){turn.reject(new Error(e.message));return;}
        for(const n of normalize(this.id,e)) {
          if(n.kind==='session'){s.sessionId=n.id;turn.event(n);}
          else if(n.kind==='final'){s.signature=signatureFor(n.sessionId||s.sessionId);turn.resolve({text:n.text,sessionId:n.sessionId||s.sessionId});}
          else if(n.kind==='limit')turn.resetsAt=n.resetsAt;
          else if(n.kind==='error')turn.reject(Object.assign(new Error(n.message),{resetsAt:turn.resetsAt}));else turn.event(n);
        }
      },error=>{s.turn?.reject(error);terminate(s.child);});
      // The start of the diagnostics is kept in the turn's private work folder. Only one line of them,
      // without anything that looks like a credential, is shown: why a CLI stopped by itself.
      {const file=path.join(this.root,'work',this.id,key,'cli-stderr.txt');let kept=0;try{fs.writeFileSync(file,'',{mode:0o600});}catch{}
        s.child.stderr.on('data',chunk=>{s.said=(s.said||'').slice(-8192)+chunk;if(kept>=65536)return;const part=chunk.subarray(0,65536-kept);kept+=part.length;fs.appendFile(file,part,()=>{});});}
      s.child.stdin.on('error',e=>s.turn?.reject(e));
      s.child.once('error',e=>s.turn?.reject(new Error('Could not run the CLI: '+e.message)));
      s.child.once('close',code=>{s.turn?.reject(new Error(exitReason(this.id,code,s.said)));s.server.close();if(this.sessions.get(key)===s)this.sessions.delete(key);});
    }
    if(signal.aborted){await this.end(s);throw new Error('The reply was stopped.');}
    return new Promise((resolve,reject)=>{
      let settled=false,calls=0,timer;
      const finish=(error,value)=>{if(settled)return;settled=true;clearTimeout(timer);signal.removeEventListener('abort',cancel);s.turn=null;
        // A failed turn may be the first sign of a lost login: don't answer the next check from cache.
        if(error&&!signal.aborted)this.checkedAt=0;
        if(error){
          // A terminal error is delivered only after this exact CLI process exits.
          // Failure to confirm termination must never let another agent take over.
          this.end(s).then(confirmed=>{error.terminationConfirmed=confirmed===true;reject(error);},()=>reject(error));
        }else{s.idleTimer=setTimeout(()=>this.end(s),300000).unref();resolve(value);}};
      const cancel=()=>finish(new Error('The reply was stopped.'));
      // Work may take hours, but a CLI that says nothing for ten minutes is stuck. Tools and questions to the user don't count.
      const touch=(change=0)=>{calls+=change;clearTimeout(timer);if(!settled&&!calls)timer=setTimeout(()=>finish(new Error('No answer for 10 minutes.')),600000);};
      touch();
      const imageKey=this.id==='agy'&&input.images?.length?randomBytes(16).toString('hex'):null;
      s.turn={...input,imageKey,touch,resolve:value=>finish(null,value),reject:error=>finish(error)};
      signal.addEventListener('abort',cancel,{once:true});
      const data=providerInput(this.id,input.prompt,input.images||[],imageKey);
      s.child.stdin.write(JSON.stringify(data)+'\n',error=>{if(error)finish(error);});
    });
  }
  async mcp(s,req,res) {
    let body='';req.on('data',d=>{body+=d;if(body.length>limit)req.destroy();});
    req.on('end',async()=>{
      try {
        if(req.method!=='POST'||req.headers.authorization!=='Bearer '+s.token)throw new Error('Access denied.');
        const p=JSON.parse(body),turn=s.turn;
        let result;
        // MCP clients can cache the catalog at session startup. Only the call, not
        // discovery, requires the active turn and its unguessable image key.
        if(p.attachmentServer===true) {
          if(this.id!=='agy')throw new Error('Unsupported attachment tool.');
          if(p.action==='list')result={tools:[imageTool]};
          else if(p.action==='call'&&p.name===imageTool.name&&turn&&!turn.signal.aborted&&
            turn.imageKey&&p.arguments?.key===turn.imageKey&&Object.keys(p.arguments).length===1)
            result={content:turn.images.map(({mime,data})=>({type:'image',mimeType:mime,data}))};
          else throw new Error('The current message has no image to open.');
          res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(result));return;
        }
        if(!turn||turn.signal.aborted)throw new Error('The speaking turn has ended.');
        const {room,member}=turn;
        if(p.action==='list')result=await this.host('tools',{roomId:room.id,runId:room.runId,mode:room.mode});
        else {
          if(room.mode==='chat')throw new Error('Tools are not available in a chat-only room.');
          const team=String(p.name).startsWith('team_');
          if(team && !room.team)throw new Error('Team tools are only available while working in a team.');
          const read=['mobile_read','mobile_list','mobile_search','mobile_grep','mobile_phone_status','mobile_phone_apps','mobile_phone_screen'];
          const mutating=!team&&!read.includes(p.name);
          if(mutating && room.mode!=='write')throw new Error('A read-only room cannot edit files or run commands.');
          if(mutating && member.approvalMode==='auto-review' && (this.id!=='claude'||!s.nativeAutoReview))
            throw new Error('The provider\'s auto-review is not turned on.');
          const callId='call-'+randomBytes(8).toString('hex');
          turn.touch(1);
          try {
            if(mutating) {
              const answer=await turn.approve(p.name,JSON.stringify(p.arguments||{},null,2),callId);
              if(!answer.allow)throw new Error('The user declined the action.'+(answer.note?' They said: '+answer.note:''));
            }
            if(turn.signal.aborted||s.turn!==turn)throw new Error('The action was stopped.');
            turn.event({kind:'status',status:'working'});
            result=await this.host('tool',{roomId:room.id,runId:room.runId,projectKey:room.projectKey,mode:room.mode,name:p.name,arguments:p.arguments||{},callId});
          } finally {turn.touch(-1);}
        }
        res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(result));
      }catch(error){res.writeHead(403,{'Content-Type':'application/json'});res.end(JSON.stringify({error:error.message}));}
    });
  }
  end(s) {
    if(s.ending)return s.ending;
    clearTimeout(s.idleTimer);
    s.ending=(async()=>{const confirmed=await terminate(s.child);s.server?.close();if(this.sessions.get(s.key)===s)this.sessions.delete(s.key);return confirmed;})();
    return s.ending;
  }
  async close(){await Promise.all([...this.sessions.values()].map(s=>this.end(s)));}
  async dispose(){this.disposed=true;await Promise.all([this.close(),this.setupStop(),terminate(this.probeChild)]);}
}

/** Why a CLI ended in the middle of a turn, in its own words when it said any. */
function exitReason(id,code,said='') {
  const rows=said.replace(/\x1b\[[0-9;?]*[A-Za-z]/g,'').split(/\r?\n/).map(row=>row.trim()).filter(row=>/[A-Za-z]{3}/.test(row)&&!/^at .+[:(]/.test(row));
  const row=(rows.findLast(row=>/error|fail|requires|not found|denied|invalid|unable|cannot|could not/i.test(row))||rows.at(-1)||'').replace(/^(fatal )?error:\s*/i,'')
    .replace(/(Bearer\s+|(?:token|key|secret|password|code)["']?\s*[=:]\s*["']?)[^\s"',]{8,}/gi,'$1…').replace(/\b(sk-|ya29\.|eyJ|gh[a-z]_|1\/\/)[\w.\-/]+/g,'…').replace(/\?[^\s"']{16,}/g,'?…').slice(0,300);
  const name={claude:'Claude',agy:'Gemini'}[id]||'The agent';
  return row?name+' stopped: '+row:name+' stopped without saying why (exit code '+code+'). Try again, or sign in again in Settings.';
}

module.exports={CliProvider,exitReason,choice,normalize,terminate,settleOnExit,lines,turnImages,providerInput};
