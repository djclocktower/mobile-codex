// Real conversations in the real PC app, driven over its own HTTP bridge with stand-ins for the agents
// (tests/fixtures/fake-agents). Needs `./gradlew -p desktop fatJar` first.
const {test,after}=require('node:test');
const assert=require('node:assert/strict');
const {execFileSync}=require('node:child_process');
const fs=require('node:fs'),os=require('node:os'),path=require('node:path');
const {launch,open,sleep}=require('../tests/fixtures/fake-agents/start.cjs');
const root=fs.mkdtempSync(path.join(process.env.TMPDIR||os.tmpdir(),'chats-')),data=path.join(root,'data'),project=path.join(root,'My project'),env={HOME:root};
const file=name=>path.join(project,name),read=name=>fs.readFileSync(file(name),'utf8');
const git=(...args)=>execFileSync('git',args,{cwd:project,encoding:'utf8',env:{...process.env,HOME:root}});
const last=state=>state.thread.messages.at(-1),steps=message=>(message.parts||[]).filter(part=>part.type==='step');
let app;
after(async()=>{await app?.close();fs.rmSync(root,{recursive:true,force:true,maxRetries:10,retryDelay:200});});

/** Sends into a new chat, or into the open one. */
const send=async(text,more={})=>(await app.call('chat.send',{text,attachments:[],threadId:(await app.state()).threadId,...more})).threadId;
const fresh=async(setup)=>{await app.call('chat.new',{projectKey:(await app.state()).project?.key||''});await app.call('chat.setup',setup);};
const done=(what='the turn ends')=>app.until(what,s=>s.thread&&!s.thread.working&&last(s).status!=='streaming');
const approval=async()=>(await app.until('an approval',s=>s.approvals.length)).approvals[0];
const answer=async(decision,more={})=>{const row=await approval();await app.call('approval.respond',{id:row.id,decision,...more});await app.until('the approval is gone',s=>!s.approvals.some(a=>a.id===row.id));return row;};

test('starts with a project and three agents',async()=>{
  fs.mkdirSync(file('src'),{recursive:true});fs.writeFileSync(file('src/app.js'),'let a = 1\n');fs.writeFileSync(file('.gitignore'),'secret.txt\n');fs.writeFileSync(file('my notes.md'),'remember\n');
  git('init','-q','-b','main');git('add','.');git('-c','user.name=Kim','-c','user.email=kim@example.test','commit','-qm','Start');
  app=await launch({data,env});
  await app.until('all agents are connected',s=>Object.values(s.agents).every(a=>a.state==='connected'));
  assert.deepEqual(await app.call('project.pick'),{cancelled:true});
  const picked=await app.call('project.pick',{path:project});
  assert.equal(picked.name,'My project');assert.equal(picked.git,true);assert.equal(picked.branch,'main');
  const s=await app.state();
  assert.equal(s.platform,'pc');assert.equal(s.project.key,picked.key);assert.equal(s.thread,null);assert.deepEqual(s.draft,{members:['claude','codex','gemini'],lead:'claude',access:'ask'});
});
for(const agent of ['claude','gemini','codex'])test(agent+' streams, asks, edits and can be undone',async()=>{
  await fresh({members:[agent],lead:agent,access:'ask'});
  const from=app.events.length,name=agent+'.txt';
  await send(`think Let me look at this\nsay First I run something\nrun printf 'one\\n'; sleep 0.4; printf 'two\\n'\nwrite ${name} hello\\nworld\nedit src/app.js a = 1 => ${agent} = 1\nweb map libraries\nsay All done`);
  const command=await answer('once');assert.equal(command.kind,'command');assert.match(command.command,/^printf 'one/);assert.equal(command.agent,agent);
  const write=await answer('always');assert.equal(write.kind,'edit');assert.equal(write.path,name);assert.match(write.diff,/\+hello\n\+world/);assert.equal(fs.existsSync(file(name)),true);
  const s=await done();assert.equal(s.approvals.length,0,'edits are allowed in this chat now');
  const message=last(s);
  assert.equal(message.status,'complete',message.error);assert.equal(message.agent,agent);
  const thought=message.parts.find(p=>p.type==='thinking');
  assert.equal(thought?.text,agent==='gemini'?undefined:'Let me look at this','Gemini does not say what it thinks');
  assert.deepEqual(steps(message).map(p=>[p.type,p.kind,p.title,p.state]),[['step','command',"printf 'one\\n'; sleep 0.4; printf 'two\\n'",'done'],['step','create',name,'done'],['step','edit','src/app.js','done'],['step','web','map libraries','done']]);
  assert.equal(steps(message)[0].output,'one\ntwo\n');assert.equal(steps(message)[0].exitCode,0);
  assert.match(steps(message)[2].diff,new RegExp(`-let \\w+ = 1\\n\\+let ${agent} = 1`));assert.equal(steps(message)[2].additions,1);assert.equal(steps(message)[2].deletions,1);
  assert.deepEqual(message.parts.filter(p=>p.type==='text').map(p=>p.text.trim()),['First I run something','All done']);
  // What the screen builds from events alone is what the snapshot says.
  const seen=app.events.slice(from),live=new Map();
  for(const e of seen) {
    if(e.name==='state')for(const p of e.data.thread?.messages.at(-1)?.parts||[])live.set(p.id,p.text??p.output??'');
    if(e.name==='message.delta')live.set(e.data.partId,(live.get(e.data.partId)||'')+e.data.delta);
    if(e.name==='step.delta'){assert.ok(live.has(e.data.partId),'a step is known before its output');}
  }
  assert.ok(seen.some(e=>e.name==='message.delta'),'text streams');assert.ok(seen.some(e=>e.name==='step.delta'),'output streams');
  for(const part of message.parts)if(part.type!=='step')assert.equal(live.get(part.id).trim(),part.text.trim());
  const ready=await app.until('the checkpoint',x=>last(x).checkpoint),checkpoint=last(ready).checkpoint;
  assert.deepEqual(checkpoint.files.map(f=>f.path).sort(),[name,'src/app.js'].sort());assert.equal(checkpoint.canUndo,true);
  assert.match((await app.call('checkpoint.diff',{id:checkpoint.id,path:name})).diff,/\+hello/);
  await app.call('checkpoint.undo',{id:checkpoint.id});assert.equal(fs.existsSync(file(name)),false);assert.doesNotMatch(read('src/app.js'),new RegExp(agent));
  await app.call('checkpoint.redo',{id:checkpoint.id});assert.equal(read(name),'hello\nworld\n');
  await app.call('checkpoint.undo',{id:checkpoint.id});assert.equal(read('src/app.js'),'let a = 1\n');
});
test('declining tells the agent why and changes nothing',async()=>{
  for(const agent of ['claude','gemini','codex']) {
    await fresh({members:[agent],access:'ask'});const text='run touch declined.txt\nwait 0.5';
    await send(text);await answer('deny',{note:'say Understood, no files'});const s=await done();
    assert.equal(fs.existsSync(file('declined.txt')),false);assert.equal(steps(last(s))[0].state,'denied');
    assert.match(last(s).text,/no files/,agent+' heard the reason');
  }
});
test('read-only chats cannot change anything, full access never asks',async()=>{
  for(const agent of ['claude','gemini','codex']) {
    await fresh({members:[agent],access:'read'});await send('run touch forbidden.txt\nwrite forbidden.txt no\nedit src/app.js let => var\nread my notes.md');
    const s=await done();assert.equal(fs.existsSync(file('forbidden.txt')),false);assert.match(read('src/app.js'),/^let/);assert.match(last(s).text,/remember/);assert.equal(s.approvals.length,0);assert.ok(!last(s).checkpoint);
    await fresh({members:[agent],access:'full'});await send(`run echo ${agent} > allowed.txt`);await done();assert.equal(read('allowed.txt'),agent+'\n');
  }
});
test('messages wait in order with their files, and can jump the queue',async()=>{
  await fresh({members:['claude'],access:'full'});await send('say Working\nwait 1.5\nsay finished');
  const added=(await app.upload('list.txt','milk and bread')).id;
  await send('prompt',{attachments:[added]});await send('say third');await send('say fourth');
  let s=await app.state();assert.deepEqual(s.thread.queued.map(q=>q.text),['prompt','say third','say fourth']);assert.deepEqual(s.thread.queued[0].attachments,[{id:added,name:'list.txt',mime:'text/plain',size:14,image:false}]);
  await app.call('chat.unqueue',{id:s.thread.queued[1].id});
  s=await app.until('the queue ran',x=>!x.thread.working&&!x.thread.queued.length&&last(x).status==='complete'&&/fourth/.test(last(x).text));
  assert.deepEqual(s.thread.messages.filter(m=>m.role==='user').map(m=>m.text.split('\n')[0]),['say Working','prompt','say fourth']);
  assert.match(s.thread.messages[3].text,/milk and bread/);
  // "Send now" interrupts Claude and steers Codex.
  await send('say Long work\nwait 20\nsay never said');await app.until('it works',x=>/Long/.test(last(x).text));
  await send('memory',{now:true});s=await done();
  assert.equal(s.thread.messages.at(-3).status,'interrupted');assert.match(last(s).text,/Long work \/ memory/,'the same session goes on');
  await fresh({members:['codex'],access:'full'});await send('say Long work\nwait 2\nsay the end');await app.until('it works',x=>/Long/.test(last(x).text));
  await send('say steered',{now:true});s=await done();
  assert.deepEqual(s.thread.messages.map(m=>m.role),['user','assistant','user','assistant']);assert.match(last(s).text,/the end[^]*steered/);
});
test('stop ends a command, keeps the answer and refuses what was asked',async()=>{
  for(const agent of ['claude','codex']) {
    await fresh({members:[agent],access:'full'});const id=await send(`say Started\nrun echo running; sleep 20; touch late-${agent}`);
    await app.until('the command runs',s=>/running/.test(steps(last(s))[0]?.output));const began=Date.now();
    await app.call('chat.stop',{threadId:id});const s=await done();assert.ok(Date.now()-began<4000);
    assert.equal(last(s).status,'interrupted');assert.match(last(s).text,/Started/);assert.equal(steps(last(s))[0].state,'failed');
  }
  await fresh({members:['gemini'],access:'ask'});const id=await send('run ls');await approval();await app.call('chat.stop',{threadId:id});await app.until('nothing to decide',s=>!s.approvals.length&&!s.thread.working);
  assert.equal(execFileSync('sh',['-c','ps -eo args | grep "touch late-[cg]" | grep -v "grep" || true'],{encoding:'utf8'}),'','nothing keeps running');
});
test('the next agent knows what happened, also after a limit',async()=>{
  await fresh({members:['claude','gemini','codex'],lead:'claude',access:'full'});
  await send('write bee.txt buzz\nlimit',{to:['claude']});let s=await done();
  assert.equal(last(s).status,'error');assert.match(last(s).error,/^Claude has reached its limit\. It resets at \d\d:\d\d\./);assert.ok(!app.events.some(e=>e.name==='error'));
  await send('prompt',{to:['gemini']});s=await done();assert.equal(last(s).agent,'gemini');assert.deepEqual(s.thread.messages.at(-2).to,['gemini']);assert.match(last(s).text,/write bee\.txt buzz[^]*failed before finishing[^]*changed: bee\.txt/);
  await send('prompt',{to:['codex']});s=await done();assert.match(last(s).text,/bee\.txt/);
  await send('Look at @"my notes.md" and @src/app.js',{to:['claude','gemini','codex']});s=await app.until('all three answered',x=>!x.thread.working&&x.thread.messages.length===10);
  assert.deepEqual(s.thread.messages.slice(-3).map(m=>[m.agent,m.status]),[['claude','complete'],['gemini','complete'],['codex','complete']]);
  await app.call('chat.setup',{members:['codex','claude'],lead:'codex'});s=await app.state();assert.deepEqual([s.thread.members,s.thread.lead],[['codex','claude'],'codex']);
});
test('a page can be reloaded and the app restarted at any moment',async()=>{
  await fresh({members:['claude'],access:'ask'});const id=await send('say Before\nrun echo hi\nsay After');const row=await approval();
  app.leave();Object.assign(app,await open(app.entry));let s=await app.state();
  assert.deepEqual(s.approvals.map(a=>a.id),[row.id]);assert.equal(s.thread.id,id);await answer('once');s=await done();assert.match(last(s).text,/After/);
  await send('say Going\nwrite cut.txt 1\nrun sleep 30');await answer('once');await approval();await send('memory');
  await app.close('SIGKILL');app=await launch({data,env});await app.call('chat.open',{id});s=await app.state();
  assert.equal(last(s).status,'interrupted');assert.equal(s.thread.working,false);assert.equal(s.approvals.length,0);assert.deepEqual(s.thread.queued.map(q=>q.text),['memory']);
  const cut=last(await app.until('the checkpoint of the interrupted turn',x=>last(x).checkpoint)).checkpoint;assert.deepEqual(cut.files.map(f=>f.path),['cut.txt']);await app.call('checkpoint.undo',{id:cut.id,all:true});assert.equal(fs.existsSync(file('cut.txt')),false);
  await app.call('chat.unqueue',{id:s.thread.queued[0].id});await send('memory');s=await done();assert.match(last(s).text,/Before \/ Going \/ memory/,'the conversation goes on where it was');
  assert.ok(s.threads.length>10);
});
test('undo leaves alone what the user and another chat did meanwhile, and what has no saved copy',async()=>{
  const names=['mine.txt','other.txt','own.txt','flag','private.txt'];for(const name of names)fs.rmSync(file(name),{force:true});
  fs.writeFileSync(file('secret.txt'),'SECRET=1');const old=new Date(Date.now()-60e3);fs.utimesSync(file('secret.txt'),old,old);await sleep(2500);
  await fresh({members:['claude'],access:'full'});const first=await send(`write own.txt 1\nwrite .gitignore flag\nrun echo 2 >> own.txt\nwait 3\nwait ${file('flag')}\nsay First`);
  await app.until('the command ran',s=>steps(last(s)).some(p=>p.kind==='command'&&p.state==='done'));await sleep(1500);fs.writeFileSync(file('mine.txt'),'my work');await sleep(1500);
  await fresh({members:['gemini'],access:'full'});await send('run echo b > other.txt\nsay Second');await done();await sleep(1200);fs.writeFileSync(file('flag'),'');
  await app.call('chat.open',{id:first});await done();const c=last(await app.until('the checkpoint',s=>last(s).checkpoint)).checkpoint;
  assert.deepEqual(c.files.map(f=>[f.path,!!f.unsure]).sort(),[['.gitignore',false],['mine.txt',true],['own.txt',false]]);
  await app.call('checkpoint.undo',{id:c.id});assert.equal(read('mine.txt'),'my work');assert.equal(read('other.txt'),'b\n');assert.equal(read('secret.txt'),'SECRET=1');assert.equal(fs.existsSync(file('own.txt')),false);assert.equal(read('.gitignore'),'secret.txt\n');
  await app.call('checkpoint.redo',{id:c.id});await app.call('checkpoint.undo',{id:c.id,all:true});assert.equal(fs.existsSync(file('mine.txt')),false);assert.equal(read('other.txt'),'b\n');
  for(const name of names)fs.rmSync(file(name),{force:true});
});
test('pictures reach the agent and the page',async()=>{
  await fresh({members:['claude'],access:'ask'});
  const png=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==','base64');
  const picture=await app.upload('dot.png',png,'image/png');await send('say A dot',{attachments:[picture.id]});const s=await done();
  assert.equal(s.thread.messages[0].attachments[0].image,true);assert.equal(last(s).status,'complete',last(s).error);
  const shown=await fetch(new URL('/images/'+picture.id,app.entry),{headers:{cookie:app.cookie}});assert.equal(shown.status,200);assert.match(shown.headers.get('content-type'),/^image\//);assert.ok((await shown.arrayBuffer()).byteLength>0);
  assert.equal((await fetch(new URL('/images/'+picture.id,app.entry))).status>=400,true,'only for this app');
  const copy=await app.call('chat.fork',{id:s.thread.id,messageId:last(s).id});await send('say Again',{threadId:copy.id,attachments:[picture.id]});const forked=await done();
  assert.equal(forked.thread.id,copy.id);assert.equal(forked.thread.messages.length,4);assert.equal(forked.thread.messages[2].attachments[0].id,picture.id,'the same file can be sent again');
});
test('changes are shown and committed as the user',async()=>{
  let status=await app.call('git.status');assert.equal(status.branch,'main');assert.ok(status.files.some(f=>f.path==='bee.txt'));
  assert.match((await app.call('git.diff',{path:'bee.txt'})).diff,/\+buzz/);
  await assert.rejects(app.call('git.commit',{message:'Add files'}),/name/i);
  git('config','user.name','Kim');git('config','user.email','kim@example.test');
  await app.call('git.commit',{message:'Add files'});assert.equal(git('log','-1','--format=%an %s').trim(),'Kim Add files');assert.equal((await app.call('git.status')).files.length,0);
  await app.call('project.open',{key:''});assert.deepEqual(await app.call('git.status'),{git:false,branch:'',files:[],askScripts:false});
});
test('a single agent is enough',async()=>{
  await app.close();app=await launch({data:path.join(root,'alone'),agents:['gemini'],env});
  await app.until('Gemini is connected',s=>s.agents.gemini.state==='connected');
  const made=await app.call('project.create',{name:'Fresh start',parent:root});assert.equal(fs.existsSync(path.join(root,'Fresh start')),true);assert.equal(made.git,false);
  assert.deepEqual((await app.state()).draft.members,['gemini']);await app.call('chat.setup',{access:'full'});
  await send('write a.txt hi\nsay ok');const s=await done();assert.equal(last(s).status,'complete',last(s).error);const c=last(await app.until('a checkpoint without Git',x=>last(x).checkpoint)).checkpoint;
  assert.equal(fs.existsSync(path.join(root,'Fresh start/.git')),false);await app.call('checkpoint.undo',{id:c.id});assert.equal(fs.existsSync(path.join(root,'Fresh start/a.txt')),false);
});
