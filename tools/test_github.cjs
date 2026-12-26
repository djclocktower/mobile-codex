// GitHub in the real PC app: signing in, copying a repository, pushing, getting, branches and pull requests.
// GitHub is the stand-in in tests/fixtures/fake-github.cjs; nothing leaves this computer.
// Needs `./gradlew -p desktop fatJar` first.
const {test,after}=require('node:test');
const assert=require('node:assert/strict');
const {execFileSync}=require('node:child_process');
const fs=require('node:fs'),os=require('node:os'),path=require('node:path');
const {launch}=require('../tests/fixtures/fake-agents/start.cjs'),fake=require('../tests/fixtures/fake-github.cjs');
const root=fs.mkdtempSync(path.join(process.env.TMPDIR||os.tmpdir(),'github-')),home=path.join(root,'home'),bin=path.join(root,'bin'),log=path.join(root,'browser.log');
fs.mkdirSync(home);fs.mkdirSync(bin);fs.writeFileSync(path.join(bin,'xdg-open'),`#!/bin/sh\necho "$1" >> "${log}"\n`,{mode:0o755});
// People often have Git rules of their own; these would send GitHub's addresses and sign-ins elsewhere.
const rules=site=>fs.writeFileSync(path.join(home,'.gitconfig'),`[url "ssh://git@nowhere.test/"]\n\tinsteadOf = ${site}/\n[credential]\n\thelper = "!touch ${root}/helper-ran; true"\n`);
let app,hub;
const clean=Object.fromEntries(Object.entries(process.env).filter(([name])=>!/_proxy$/i.test(name)));
for(const name of Object.keys(process.env))if(/_proxy$/i.test(name))delete process.env[name];
const open=(data,client='client-1')=>launch({data:path.join(root,data),agents:['claude'],env:{...clean,HOME:home,PATH:bin+path.delimiter+process.env.PATH,JAVA_TOOL_OPTIONS:`-Densemble.github.site=${hub.site} -Densemble.github.api=${hub.site}/api -Densemble.github.client=${client}`}});
after(async()=>{await app?.close();await hub?.close();fs.rmSync(root,{recursive:true,force:true,maxRetries:10,retryDelay:200});});
const file=async name=>path.join((await app.state()).project.path,name);
const git=async(...args)=>execFileSync('git',args,{cwd:(await app.state()).project.path,encoding:'utf8',env:{...clean,HOME:home}}).trim();

test('signs in with one button and a code',async()=>{
  hub=await fake.start(path.join(root,'hub'));rules(hub.site);app=await open('data');
  assert.equal((await app.state()).github.state,'disconnected');assert.equal((await app.state()).github.oneClick,true);
  await assert.rejects(app.call('github.repos'),/Connect GitHub first/);
  await app.call('github.connect');
  const waiting=await app.until('a code to enter',s=>s.github.code);assert.equal(waiting.github.code,'WDJB-MJHT');assert.equal(waiting.github.state,'connecting');
  await app.call('github.cancel');await assert.rejects(app.call('github.open'),/has ended/);assert.equal((await app.state()).github.state,'disconnected');
  await app.call('github.connect');await app.until('a code again',s=>s.github.code);await app.call('github.open');hub.agreed=true;
  const s=await app.until('the account',x=>x.github.state==='connected');assert.equal(s.github.login,'kim');assert.equal(s.github.code,'');
  assert.match(fs.readFileSync(log,'utf8'),/\/login\/device\n/);
  const saved=path.join(root,'data/files/github.json');assert.equal(fs.statSync(saved).mode&0o777,0o600);
  assert.ok(!JSON.stringify(app.events).includes(hub.token),'the screen never sees the sign-in');
});
test('lists repositories and copies one as a project, once',async()=>{
  const {repos,more}=await app.call('github.repos');assert.deepEqual(repos.map(r=>[r.name,r.private]),[['kim/weather',true],['kim/notes',false]]);assert.equal(more,false);
  const project=await app.call('github.copy',{repo:'https://github.com/kim/nothing'}).catch(error=>error.message);assert.match(project,/Enter a repository/,'an address of another site');
  await assert.rejects(app.call('github.copy',{repo:'kim/nothing'}),/does not show this to you/);
  const got=await app.call('github.copy',{repo:hub.site+'/kim/weather'});
  assert.equal(got.name,'weather');assert.equal(got.repo,'kim/weather');assert.equal(got.branch,'main');assert.equal(fs.readFileSync(path.join(got.path,'README.md'),'utf8'),'# kim/weather\n');
  assert.equal((await app.state()).github.copy,null);assert.equal((await app.call('github.copy',{repo:'KIM/weather'})).key,got.key,'it is here already');assert.equal((await app.state()).projects.length,1);
  assert.deepEqual(fs.readdirSync(path.dirname(got.path)),['weather'],'nothing is left over');
  assert.ok(!fs.readFileSync(path.join(got.path,'.git/config'),'utf8').includes(hub.token.slice(4)),'the sign-in is not in the project');
  assert.ok(!fs.existsSync(path.join(root,'helper-ran')));
});
test('commits under the name from GitHub, and pushes',async()=>{
  fs.writeFileSync(await file('a.txt'),'one\n');await app.call('git.commit',{message:'Add a'});
  assert.equal(await git('log','-1','--format=%an <%ae>'),'Kim Park <42+kim@users.noreply.github.com>');
  assert.deepEqual((await app.call('git.status')).github,{ahead:1,behind:0,published:true,base:'main'});
  await app.call('github.push');assert.equal((await app.call('git.status')).github.ahead,0);assert.equal(hub.git('kim/weather','log','-1','--format=%s','main'),'Add a');
});
test('gets newer work, and touches nothing when both sides changed the same lines',async()=>{
  hub.elsewhere('kim/weather','b.txt','theirs\n');fs.writeFileSync(await file('c.txt'),'mine\n');await app.call('git.commit',{message:'Add c'});
  await assert.rejects(app.call('github.push'),/newer work on this branch/);
  assert.deepEqual(await app.call('github.check'),{pull:null});assert.deepEqual((await app.call('git.status')).github,{ahead:1,behind:1,published:true,base:'main'});
  await app.call('github.pull');assert.equal(fs.readFileSync(await file('b.txt'),'utf8'),'theirs\n');await app.call('github.push');
  hub.elsewhere('kim/weather','a.txt','theirs\n');fs.writeFileSync(await file('a.txt'),'mine\n');await app.call('git.commit',{message:'Mine'});const before=await git('rev-parse','HEAD');
  await assert.rejects(app.call('github.pull'),/both changed the same lines.*Merge origin\/main/s);
  assert.equal(await git('rev-parse','HEAD'),before);assert.equal(await git('status','--porcelain'),'');assert.equal(fs.readFileSync(await file('a.txt'),'utf8'),'mine\n');
  await git('reset','-q','--hard','origin/main');
});
test('goes to branches that are here or only on GitHub',async()=>{
  const {current,branches}=await app.call('git.branches');assert.equal(current,'main');assert.deepEqual(branches.map(b=>[b.name,b.here]).sort(),[['main',true],['old-idea',false]]);
  await app.call('git.switch',{branch:'old-idea'});assert.equal((await app.until('the branch',s=>s.project.branch==='old-idea')).project.branch,'old-idea');assert.ok(!fs.existsSync(await file('a.txt')));
  await app.call('git.switch',{branch:'main'});
  await app.call('chat.setup',{members:['claude'],access:'full'});await app.call('chat.send',{text:'prompt\nwait 2',attachments:[],threadId:''});
  await assert.rejects(app.call('git.switch',{branch:'old-idea'}),/An agent is working/);const done=await app.until('it is done',s=>!s.thread.working);assert.match(done.thread.messages.at(-1).text,/copy of kim\/weather on GitHub/);assert.ok(!JSON.stringify(done).includes(hub.token));
});
test('one button makes a branch, commits, pushes and opens the pull request; the next push goes to it',async()=>{
  await assert.rejects(app.call('github.propose',{title:'Nothing'}),/nothing to propose/);
  fs.writeFileSync(await file('alerts.txt'),'rain\n');const pull=await app.call('github.propose',{title:'Add rain alerts!',body:'Warns before rain.'});
  assert.equal(pull.number,1);assert.deepEqual(hub.pulls.map(p=>[p.head,p.base,p.title,p.body]),[['ensemble/add-rain-alerts','main','Add rain alerts!','Warns before rain.']]);
  assert.equal(hub.git('kim/weather','show','ensemble/add-rain-alerts:alerts.txt'),'rain');assert.notEqual(hub.git('kim/weather','log','-1','--format=%s','main'),'Add rain alerts!');
  assert.equal((await app.call('github.check')).pull.number,1);
  fs.writeFileSync(await file('alerts.txt'),'rain and wind\n');assert.equal((await app.call('github.propose',{title:'Wind too'})).number,1);assert.equal(hub.pulls.length,1);assert.equal(hub.git('kim/weather','show','ensemble/add-rain-alerts:alerts.txt'),'rain and wind');
  hub.push=false;await app.call('git.switch',{branch:'main'});fs.writeFileSync(await file('x'),'x');await assert.rejects(app.call('github.propose',{title:'No'}),/may not change this repository/);assert.equal(await git('branch','--show-current'),'main','nothing was done');hub.push=true;fs.rmSync(await file('x'));
});
test('a project that leads connections elsewhere does not get the sign-in',async()=>{
  const from=hub.seen.length;await git('config','http.proxy',hub.site);fs.writeFileSync(await file('y'),'y');await app.call('git.commit',{message:'y'});
  await assert.rejects(app.call('github.push'),/own settings for connecting \(http\.proxy\)/);await assert.rejects(app.call('github.check'),/own settings/);assert.equal(hub.seen.length,from);
  await git('config','--unset','http.proxy');
});
test('stays signed in after a restart, and says so when GitHub ends it',async()=>{
  const half=path.join(root,'data/files/projects/.copy-old');fs.mkdirSync(path.join(half,'x'),{recursive:true});
  await app.close();app=await open('data');assert.equal((await app.state()).github.login,'kim');
  for(let i=0;fs.existsSync(half)&&i<100;i++)await new Promise(r=>setTimeout(r,50));assert.ok(!fs.existsSync(half),'half a copy is removed');
  hub.revoked=true;await assert.rejects(app.call('github.repos'),/no longer accepts/);
  const s=await app.until('it is disconnected',x=>x.github.state==='disconnected');assert.match(s.github.error,/Connect GitHub again/);assert.ok(!fs.existsSync(path.join(root,'data/files/github.json')));hub.revoked=false;
});
test('signs in with a token where the app has no name at GitHub, and copies public ones without',async()=>{
  await app.close();app=await open('other','');assert.equal((await app.state()).github.oneClick,false);
  assert.equal((await app.call('github.copy',{repo:'kim/notes'})).name,'notes');await assert.rejects(app.call('github.copy',{repo:'kim/weather'}),/does not show this to you/);
  await app.call('github.tokenPage');assert.match(fs.readFileSync(log,'utf8'),/\/settings\/tokens\/new\?description=Ensemble&scopes=repo,workflow\n/);
  await assert.rejects(app.call('github.token',{token:'hello'}),/does not look like/);await assert.rejects(app.call('github.token',{token:'ghp_'+'x'.repeat(36)}),/does not know this token/);
  assert.equal((await app.call('github.token',{token:hub.token+'\n'})).login,'kim');assert.equal((await app.state()).github.state,'connected');
  await app.call('github.signOut');assert.equal((await app.state()).github.state,'disconnected');assert.ok(!fs.existsSync(path.join(root,'other/files/github.json')));
});
