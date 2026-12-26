// A team of agents at work in the real PC app, driven over its own HTTP bridge with stand-ins for the agents
// (tests/fixtures/fake-agents; turns.py explains the "## task" sections). Needs `./gradlew -p desktop fatJar` first.
const {test,after}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs'),os=require('node:os'),path=require('node:path');
const {launch,sleep}=require('../tests/fixtures/fake-agents/start.cjs');
const root=fs.mkdtempSync(path.join(process.env.TMPDIR||os.tmpdir(),'team-')),data=path.join(root,'data'),project=path.join(root,'My project'),flags=path.join(root,'flags'),env={HOME:root};
const file=name=>path.join(project,name),read=name=>fs.readFileSync(file(name),'utf8'),flag=name=>path.join(flags,name);
const last=state=>state.thread.messages.at(-1),said=message=>message.text.trim(),run=state=>state.thread?.runs.at(-1),steps=message=>(message.parts||[]).filter(part=>part.type==='step');
const task=(state,title)=>run(state)?.tasks.find(t=>t.title===title),of=(state,title,phase='task')=>state.thread.messages.filter(m=>m.taskId===task(state,title).id&&m.phase===phase);
let app;
after(async()=>{await app?.close();fs.rmSync(root,{recursive:true,force:true,maxRetries:10,retryDelay:200});});

const send=async(text,more={})=>(await app.call('chat.send',{text,attachments:[],threadId:(await app.state()).threadId,...more})).threadId;
const fresh=async(setup={})=>{
  await app.call('chat.new',{projectKey:(await app.state()).project?.key||''});await app.call('chat.setup',{members:['claude','codex','gemini'],lead:'claude',access:'full',...setup});
  fs.rmSync(flags,{recursive:true,force:true});fs.mkdirSync(flags,{recursive:true});
};
const plan=(...tasks)=>`## plan\ntool team_assign ${JSON.stringify({tasks:tasks.map(([title,owner,files=[],more={}])=>({title,owner,brief:'Please do '+title,files,...more}))})}\nsay I split the work.`;
/** Commands that raise a flag, or wait until someone else raised one: two agents that wait for each other must be at work together. */
const up=name=>`run touch '${flag(name)}'`,until=name=>`run for i in $(seq 200); do [ -e '${flag(name)}' ] && exit 0; sleep 0.05; done; exit 1`;
const over=(what='the team is done')=>app.until(what,s=>run(s)?.endedAt&&!s.thread.working,60);

test('starts with a project and three agents',async()=>{
  fs.mkdirSync(project,{recursive:true});fs.writeFileSync(file('app.js'),'let a = 1\n');
  app=await launch({data,env});await app.until('all agents are connected',s=>Object.values(s.agents).every(a=>a.state==='connected'));await app.call('project.pick',{path:project});
});
test('a quick question is answered by the lead alone, and no team shows up',async()=>{
  await fresh();await send('prompt');
  const s=await app.until('an answer',x=>x.thread&&!x.thread.working&&last(x).status==='complete');
  assert.equal(s.thread.messages.length,2);assert.equal(last(s).agent,'claude');assert.equal(last(s).runId,undefined);assert.deepEqual(s.thread.runs,[]);
  const told=last(s).text;assert.match(told,/You lead the team/);assert.match(told,/- claude \(you\): good at .*; uses Opus, 72% of its usage limit is left/);assert.match(told,/- codex: .*uses GPT-9, 88% of its usage limit is left/);
  await send('write quick.txt done');const after=await app.until('the change',x=>last(x).checkpoint);assert.deepEqual(last(after).checkpoint.files.map(f=>f.path),['quick.txt']);assert.deepEqual(after.thread.runs,[]);
  await app.call('checkpoint.undo',{id:last(after).checkpoint.id});assert.equal(fs.existsSync(file('quick.txt')),false);
});
test('a team splits the work, works at the same time, keeps out of each other\'s files, talks, checks and reports',async()=>{
  await fresh();
  const id=await send(['Build alerts',plan(['Rules','codex',['rules.js']],['Screen','gemini',['screen.js']]),
    '## task Rules',up('rules'),until('screen'),'write rules.js one','tool team_note {"to":"gemini","text":"The list is called levels."}',up('noted'),until('refused'),'say The rules work.',
    '## task Screen',up('screen'),until('rules'),'write screen.js two',until('noted'),'edit rules.js one => stolen','tool team_note {"to":"codex","text":"I read levels from rules.js."}',up('refused'),'say The screen works.',
    '## review Rules','read rules.js','tool team_review {"verdict":"changes","notes":"The name levels is missing."}','say Sent back.',
    '## fix Rules','edit rules.js one => levels','say Now it is called levels.',
    '## recheck Rules','tool team_review {"verdict":"approve","notes":"Correct now."}','say Good.',
    '## report','say Alerts work now.'].join('\n'));
  await app.until('the plan',s=>run(s)?.tasks.length===2);
  const busy=await app.until('both are at work',s=>s.thread.messages.filter(m=>m.status==='streaming'&&m.phase==='task').length===2);
  assert.equal(run(busy).status,'working');assert.equal(busy.threads.find(t=>t.id===id).status,'working');
  await send('say And after that');assert.equal((await app.state()).thread.queued.length,1);
  let s=await over();
  assert.equal(read('rules.js'),'levels\n');assert.equal(read('screen.js'),'two\n');
  const [rules]=of(s,'Rules'),[screen]=of(s,'Screen');
  assert.equal(rules.agent,'codex');assert.equal(screen.agent,'gemini');assert.ok(rules.createdAt<screen.endedAt&&screen.createdAt<rules.endedAt,'they worked side by side');
  assert.match(screen.text+JSON.stringify(screen.parts),/rules\.js is being changed by Codex for “Rules” \(t1\)/);assert.match(JSON.stringify(screen.parts),/Heard: The list is called levels\./,'a note comes with a tool result');
  assert.match(JSON.stringify(rules.parts),/Heard: I read levels from rules\.js\./,'Codex hears it while it works');
  assert.deepEqual(run(s).tasks.map(t=>[t.title,t.status,t.owner,t.verdict,t.files]),[['Rules','done','codex','approved',['rules.js']],['Screen','done','gemini','approved',['screen.js']]]);
  assert.equal(task(s,'Rules').rounds,2);assert.equal(task(s,'Rules').summary,'Now it is called levels.');assert.notEqual(task(s,'Rules').reviewer,'codex');assert.notEqual(task(s,'Screen').reviewer,'gemini');
  assert.deepEqual(run(s).notes.filter(n=>n.taskId===task(s,'Rules').id&&n.verdict).map(n=>[n.verdict,n.text]),[['changes','The name levels is missing.'],['approved','Correct now.']]);
  assert.equal(of(s,'Rules').length,2);assert.equal(of(s,'Rules','review').length,2);assert.deepEqual(run(s).claims,[]);assert.equal(run(s).status,'done');assert.equal(run(s).note,'');
  const report=s.thread.messages.find(m=>m.phase==='report');assert.equal(said(report),'Alerts work now.');assert.equal(report.agent,'claude');assert.equal(s.thread.messages.find(m=>m.phase==='plan').runId,run(s).id);
  // The queued message was a quick one again; one undo covers everything the team did.
  s=await app.until('the queue ran and the checkpoint is there',x=>x.thread.runs[0].checkpoint&&!x.thread.queued.length&&!x.thread.working&&/after that/.test(last(x).text));
  const {checkpoint}=s.thread.runs[0];assert.deepEqual(checkpoint.files.map(f=>[f.path,f.status]),[['rules.js','added'],['screen.js','added']]);assert.equal(checkpoint.canUndo,true);
  assert.ok(s.thread.messages.every(m=>!m.checkpoint));
  await app.call('checkpoint.undo',{id:checkpoint.id});assert.equal(fs.existsSync(file('rules.js')),false);assert.equal(fs.existsSync(file('screen.js')),false);
  await app.call('checkpoint.redo',{id:checkpoint.id});assert.equal(read('rules.js'),'levels\n');await app.call('checkpoint.undo',{id:checkpoint.id});
  assert.equal(s.thread.messages.filter(m=>m.role==='user').length,2);
});
test('what is agreed is written once, a check sees exactly what changed, and a second one only what is new',async()=>{
  await fresh();fs.writeFileSync(file('long.js'),Array.from({length:400},(_,i)=>`const line${i} = ${i}`).join('\n')+'\n');
  const tasks=[{title:'Levels',owner:'codex',brief:'Do it',files:['long.js'],uses:['alert level']},{title:'Show',owner:'gemini',brief:'Do it',uses:['Alert level','colour']}];
  await send(['Agree. '+'Details of the request. '.repeat(60),`## plan\ntool team_assign ${JSON.stringify({tasks,agreements:[{name:'alert level',value:'low | high'}]})}\nsay Split.`,
    '## task Levels','edit long.js line200 => level200','tool team_agree {"name":"colour","value":"red for high"}',up('agreed'),until('shown'),'say Levels work.',
    '## task Show',until('agreed'),'tool team_board {"show":"t1"}','tool team_board {}','tool team_board {}',up('shown'),'say Shown.',
    '## review Levels','prompt','tool team_review {"verdict":"changes","findings":[{"file":"long.js","line":201,"problem":"Wrong name","expected":"alert200"}]}',
    '## fix Levels','prompt','edit long.js level200 => alert200','say Renamed.','## recheck Levels','prompt','tool team_review {"verdict":"approve"}','## report','say Agreed and done.'].join('\n'));
  const s=await over(),[work]=of(s,'Levels'),[show]=of(s,'Show'),[check,again]=of(s,'Levels','review'),fix=of(s,'Levels')[1],all=m=>m.parts.map(p=>p.text||p.output||'').join('\n'),heard=JSON.stringify(show.parts);
  assert.equal(run(s).status,'done');assert.equal(task(s,'Levels').verdict,'approved');assert.match(read('long.js'),/alert200/);
  assert.match(JSON.stringify(work.parts),/Agreed\. Gemini gets it with the next step\./);assert.match(heard,/Agreed in the team: - colour \(Codex\): red for high/);
  assert.match(show.parts.find(p=>/What changed so far/.test(p.output)).output,/<changes>\nlong\.js\n@@ [^\n]+ @@\n const line197[^]*\n-const line200 = 200\n\+const level200 = 200\n[^]*<\/changes>/);assert.match(heard,/Nothing has changed on the board since you last looked/);
  assert.match(all(check),/# Agreed in the team\n- alert level \(Claude\): low \| high/);assert.match(all(check),/# What changed\nTaken from the project[^]*\+const level200 = 200/);assert.ok(!all(check).includes('line300'),'the rest of the file is not sent');
  assert.match(all(fix),/1\. `long\.js:201` Wrong name → alert200/);
  assert.match(all(again),/# What changed since your first check[^]*-const level200 = 200\n\+const alert200 = 200/);assert.ok(!all(again).includes('-const line200'),'what was checked before is not sent again');
  for(const later of [fix,again])if(s.thread.messages.some(m=>m.runId===run(s).id&&m.agent===later.agent&&m.createdAt<later.createdAt))assert.match(all(later),/It has not changed\. The rest is earlier in this conversation/);
  assert.deepEqual(run(s).agreements.map(a=>[a.name,a.value,a.by]),[['alert level','low | high','claude'],['colour','red for high','codex']]);
  await app.call('checkpoint.undo',{id:(await app.until('checkpoint',x=>run(x).checkpoint)).thread.runs[0].checkpoint.id});fs.rmSync(file('long.js'));
});
test('one member waits for the user while the others go on',async()=>{
  await fresh({access:'ask'});
  await send(['Two things',plan(['Slow','codex'],['Quick','gemini'],['Other','claude']),'## task Slow','write slow.txt codex','run echo hi','say Slow is ready.','## task Quick','say Quick is ready.','## task Other','write slow.txt claude','say Other is ready.'].join('\n'));
  let s=await app.until('requests of two members',x=>x.approvals.length===1&&run(x)?.tasks.length===3&&['Quick'].every(t=>task(x,t).status==='done')&&run(x).tasks.filter(t=>t.status!=='done').length===1);
  const [ask]=s.approvals,mine=run(s).tasks.find(t=>t.id===ask.taskId);
  assert.equal(ask.kind,'edit');assert.equal(ask.path,'slow.txt');assert.equal(mine.owner,ask.agent);assert.equal(s.threads[0].status,'approval');
  await app.call('approval.respond',{id:ask.id,decision:'once'});
  if(ask.agent==='codex'){s=await app.until('its command',x=>x.approvals[0]?.kind==='command');await app.call('approval.respond',{id:s.approvals[0].id,decision:'once'});}
  s=await over();assert.equal(s.approvals.length,0);assert.equal(run(s).status,'done');assert.equal(read('slow.txt'),ask.agent+'\n');
  // Whoever came second was told whose file it is, and the user was not asked about it.
  const other=of(s,ask.agent==='codex'?'Other':'Slow')[0];assert.match(JSON.stringify(other.parts),new RegExp('slow\\.txt is being changed by '+(ask.agent==='codex'?'Codex':'Claude')));
  await app.call('checkpoint.undo',{id:(await app.until('checkpoint',x=>run(x).checkpoint)).thread.runs[0].checkpoint.id});
});
test('what commands change counts too: it is checked, and the owner of a file hears about it',async()=>{
  await fresh();
  await send(['Commands',plan(['Style','claude',['style.css']],['Tools','codex']),'## task Style','write style.css mine','wait '+flag('format'),'read style.css','say Styled.',
    '## task Tools','wait '+flag('styled'),"run printf x > C:notes.txt; printf 'made\\n' > made.txt; printf 'theirs\\n' > style.css",'wait '+flag('format'),'say Formatted.'].join('\n'));
  await app.until('the file is there',x=>task(x,'Style')?.files.includes('style.css'));fs.writeFileSync(flag('styled'),'');
  await app.until('the change is noticed',x=>task(x,'Tools')?.files.includes('made.txt'));fs.writeFileSync(flag('format'),'');
  const s=await over();
  assert.ok(task(s,'Tools').files.includes('made.txt'));assert.equal(task(s,'Tools').verdict,'approved');
  assert.match(JSON.stringify(of(s,'Style')[0].parts),/A command from Codex changed files you are working on: style\.css/);
  assert.match(JSON.stringify(of(s,'Tools')[0].parts),/Your command also changed files Claude is working on: style\.css/);
  const cp=(await app.until('checkpoint',x=>run(x).checkpoint)).thread.runs[0].checkpoint;assert.ok(!app.events.some(e=>e.name==='error'));assert.deepEqual(cp.files.map(f=>f.path),['C:notes.txt','made.txt','style.css']);await app.call('checkpoint.undo',{id:cp.id});
});
test('a used-up limit hands the task, and the lead, to someone else',async()=>{
  await fresh({lead:'gemini'});
  await send(['Limits',plan(['One','gemini'],['Two','claude']),'## task One','write one.txt half','limit','## again One','write one.txt whole','say One is whole.','## task Two','wait 1','say Two.','## report','say Both are there.'].join('\n'));
  const s=await over();assert.equal(run(s).status,'done');assert.notEqual(task(s,'One').owner,'gemini');assert.equal(task(s,'One').status,'done');assert.equal(read('one.txt'),'whole\n');
  assert.notEqual(run(s).lead,'gemini');assert.equal(last(s).phase,'report');assert.equal(last(s).agent,run(s).lead);assert.equal(said(last(s)),'Both are there.');
  const failed=of(s,'One')[0];assert.equal(failed.status,'error');assert.match(failed.error,/Gemini has reached its limit/);
  await app.call('checkpoint.undo',{id:(await app.until('checkpoint',x=>run(x).checkpoint)).thread.runs[0].checkpoint.id});
});
test('the user talks to the team, stops one task, and Send now reaches the lead',async()=>{
  await fresh();
  await send(['Talk',plan(['Long','codex'],['Longer','gemini']),'## task Long',until('go'),'say Long done.','## task Longer','wait 30','say never','## reply claude','say I will tell them.','## report','say Finished.'].join('\n'));
  let s=await app.until('both work',x=>x.thread&&x.thread.messages.filter(m=>m.status==='streaming'&&m.phase==='task').length===2);const {id}=run(s);
  await send('Use blue',{to:['codex']});await app.call('team.note',{runId:id,to:'all',text:'Keep it small'});
  await send('How far are you?',{now:true});
  s=await app.until('the lead answers',x=>x.thread.messages.some(m=>m.phase==='reply'&&m.status==='complete'));
  assert.equal(s.thread.messages.find(m=>m.phase==='reply').agent,'claude');assert.equal(s.thread.queued.length,0);assert.equal(s.thread.messages.filter(m=>m.role==='user').length,1);
  assert.deepEqual(run(s).notes.filter(n=>n.from==='user').map(n=>[n.to,n.text]),[['codex','Use blue'],['all','Keep it small'],['claude','How far are you?']]);
  await app.call('team.stopTask',{runId:id,taskId:task(s,'Longer').id});fs.writeFileSync(flag('go'),'');
  s=await over();assert.equal(task(s,'Longer').status,'skipped');assert.equal(task(s,'Long').status,'done');assert.match(JSON.stringify(of(s,'Long')[0].parts),/Heard: Use blue/);
  await assert.rejects(app.call('team.note',{runId:id,to:'all',text:'Too late'}),/already finished/);
});
test('stop ends all members at once, and a stopped task can be tried again',async()=>{
  await fresh();
  const slow=name=>[`write ${name}.txt ${name}`,`run echo running; sleep 30`,'say never'];
  await send(['Stop',plan(['A','claude'],['B','codex'],['C','gemini']),'## task A',...slow('a'),'## again A','write a.txt again','say A is there.','## task B',...slow('b'),'## task C',...slow('c'),'## report','say Only A.'].join('\n'));
  await app.until('three commands run',s=>s.thread&&s.thread.messages.filter(m=>m.status==='streaming'&&steps(m).some(p=>/^running/.test(p.output))).length===3,60);
  const began=Date.now();await app.call('chat.stop',{threadId:(await app.state()).threadId});let s=await app.until('all have stopped',x=>!x.thread.working);
  assert.ok(Date.now()-began<5000);assert.equal(run(s).status,'stopped');assert.ok(run(s).endedAt);assert.deepEqual(run(s).tasks.map(t=>t.status),['skipped','skipped','skipped']);assert.ok(s.thread.messages.every(m=>m.status!=='streaming'));
  const first=(await app.until('one checkpoint for all',x=>run(x).checkpoint)).thread.runs[0].checkpoint;assert.deepEqual(first.files.map(f=>f.path),['a.txt','b.txt','c.txt']);
  await app.call('team.retryTask',{runId:run(s).id,taskId:task(s,'A').id});assert.equal((await app.state()).thread.working,true);
  s=await over('the task was tried again');assert.equal(s.thread.runs.length,1);assert.equal(task(s,'A').status,'done');assert.equal(read('a.txt'),'again\n');assert.equal(said(last(s)),'Only A.');
  s=await app.until('its checkpoint',x=>run(x).checkpoint);assert.equal(run(s).checkpoint.id,first.id,'undo still goes back to before the team started');
  await app.call('checkpoint.undo',{id:first.id});for(const name of ['a','b','c'])assert.equal(fs.existsSync(file(name+'.txt')),false);
});
test('a message to one agent is a plain turn, also right after a team',async()=>{
  await fresh();await send(['Pair',plan(['X','codex'],['Y','gemini']),'## report','say Pair done.'].join('\n'));await over();
  await send('prompt',{to:['gemini']});const s=await app.until('its answer',x=>!x.thread.working&&last(x).agent==='gemini'&&last(x).status==='complete');
  assert.equal(last(s).runId,undefined);assert.equal(s.thread.runs.length,1);assert.match(last(s).text,/Claude: Pair done\./);assert.doesNotMatch(last(s).text,/working in a team/);
  await send('tool team_board {}',{to:['codex']});assert.match(last(await app.until('Codex answers',x=>!x.thread.working&&last(x).agent==='codex'&&last(x).status==='complete')).text,/No team is working/);
});
test('Codex joins a team with its own memory of the chat, and a copied chat keeps the finished work',async()=>{
  await fresh({members:['codex'],lead:'codex'});await send('say Remember the word banana');await app.until('an answer',x=>x.thread&&!x.thread.working&&last(x).status==='complete');
  await app.call('chat.setup',{members:['codex','claude'],lead:'codex'});await send(['Go',plan(['Lonely','claude']),'## report','prompt'].join('\n'));
  let s=await over();assert.equal(last(s).agent,'codex');assert.equal(run(s).status,'done');
  await app.call('chat.fork',{id:s.threadId,messageId:last(s).id});s=await app.state();assert.equal(s.thread.runs.length,1);assert.equal(s.thread.runs[0].status,'done');assert.ok(!s.thread.runs[0].checkpoint);assert.equal(said(last(s)),said(s.thread.messages.find(m=>m.phase==='report')));
});
test('after a crash the team shows as stopped, and its tasks can be tried again',async()=>{
  await fresh();await send(['Crash',plan(['Half','gemini'],['Rest','claude']),'## task Half','write half.txt 1','wait 30','## again Half','edit half.txt 1 => 2','say Whole now.','## task Rest','wait 30','## again Rest','say Rest.'].join('\n'));
  let s=await app.until('a file is there',x=>x.thread&&fs.existsSync(file('half.txt'))&&run(x)?.tasks[0]?.files.length);const id=s.threadId;
  await sleep(11000);await app.close('SIGKILL');app=await launch({data,env});await app.until('connected again',x=>Object.values(x.agents).every(a=>a.state==='connected'));await app.call('chat.open',{id});
  s=await app.state();assert.equal(run(s).status,'stopped');assert.equal(run(s).note,'The app closed while the team was working.');assert.equal(s.thread.working,false);assert.ok(s.thread.messages.every(m=>m.status!=='streaming'));
  const cut=run(await app.until('the checkpoint of the interrupted team',x=>run(x).checkpoint)).checkpoint;assert.deepEqual(cut.files.map(f=>[f.path,!!f.unsure]),[['half.txt',false]]);
  await app.call('team.retryTask',{runId:run(s).id,taskId:task(s,'Half').id});s=await over('tried again after the restart');
  assert.equal(task(s,'Half').status,'done');assert.equal(read('half.txt'),'2\n');assert.equal(run(s).status,'done');
});
test('nobody in a read-only team can change anything, and a new team can be started at once',async()=>{
  await fresh({access:'read'});await send(['Look',plan(['Read it','codex'],['Read more','gemini']),'## task Read it','write app.js no','read app.js','## task Read more','run touch no.txt','read app.js'].join('\n'));
  const s=await over();assert.match(read('app.js'),/^let a/);assert.equal(fs.existsSync(file('no.txt')),false);assert.equal(s.approvals.length,0);assert.equal(run(s).status,'done');assert.ok(run(s).tasks.every(t=>/let a/.test(t.summary)&&!t.files.length));
});
