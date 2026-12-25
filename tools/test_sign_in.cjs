// Connects all three agents in the real PC app, driven over its own HTTP bridge. The agents and the
// browser are the stand-ins in tests/fixtures/fake-agents; nothing leaves this computer.
// Needs `./gradlew -p desktop fatJar` first.
const {spawn}=require('node:child_process');
const assert=require('node:assert/strict');
const fs=require('node:fs'),net=require('node:net'),os=require('node:os'),path=require('node:path'),{signIn}=require('../tests/fixtures/fake-agents/start.cjs');
const jar=path.join(__dirname,'../desktop/build/libs/ensemble-desktop.jar'),fake=path.join(__dirname,'../tests/fixtures/fake-agents/agent.py');
const root=fs.mkdtempSync(path.join(process.env.TMPDIR||os.tmpdir(),'sign-in-')),tools=path.join(root,'tools'),log=path.join(root,'browser.log');
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const running=new Set();

fs.mkdirSync(tools);
for(const name of ['codex','xdg-open'])fs.symlinkSync(fake,path.join(tools,name));
// The official installers are replaced by one that puts the stand-in where the real CLI would go.
fs.writeFileSync(path.join(tools,'curl'),`#!/bin/sh
[ -e ${root}/offline ] && exit 7
while [ $# -gt 1 ]; do [ "$1" = --output ] && out=$2; shift; done
case $1 in *claude*) name=claude;; *) name=agy;; esac
printf '#!/bin/bash\\necho Installing\\nmkdir -p "$HOME/.local/bin"\\nln -sf "${fake}" "$HOME/.local/bin/%s"\\necho "$1" >> "${root}/%s-wanted"\\n' $name $name > "$out"
`,{mode:0o755});
const opened=()=>fs.existsSync(log)?fs.readFileSync(log,'utf8').trim().split('\n'):[];

async function launch(data,extra={}) {
  const {DISPLAY,WAYLAND_DISPLAY,BROWSER,...env}=process.env;
  const child=spawn('java',['-jar',jar,'--no-window','--port','0','--data-dir',path.join(root,data)],{stdio:['ignore','pipe','inherit'],
    env:{...env,PATH:tools+path.delimiter+env.PATH,ENSEMBLE_CLI:path.join(tools,'codex'),FAKE_BROWSER_LOG:log,...extra}});
  running.add(child);child.once('exit',()=>running.delete(child));
  const entry=await new Promise((resolve,reject)=>{let text='';child.stdout.on('data',part=>{text+=part;const found=/Open: (\S+)/.exec(text);if(found)resolve(new URL(found[1]));});child.once('exit',code=>reject(new Error('The app ended: '+code+' '+text)));});
  const {cookie,token}=await signIn(entry),page='sign-in-page-0001';
  const events=[],stream=await fetch(new URL('/events?page='+page+'&token='+token,entry),{headers:{cookie}});
  (async()=>{let text='';for await(const part of stream.body){text+=Buffer.from(part).toString();const rows=text.split('\n');text=rows.pop();for(const row of rows)if(row.startsWith('data: '))events.push(JSON.parse(row.slice(6)));}})().catch(()=>{});
  let sequence=0;
  const call=async(action,args={})=>{
    const id='call-'+(++sequence);
    assert.equal((await fetch(new URL('/bridge?page='+page,entry),{method:'POST',headers:{cookie,'X-Mobile-Codex':token,'Content-Type':'application/json'},body:JSON.stringify({id,action,args})})).status,204);
    for(let i=0;i<1200;i++){const found=events.find(e=>e.name==='response'&&e.data.id===id);if(found){if(found.data.error)throw new Error(found.data.error);return found.data.result;}await sleep(25);}
    throw new Error(action+' was not answered');
  };
  const until=async(id,what,test)=>{
    let agent;
    for(let i=0;i<400;i++){agent=(await call('state')).agents[id];if(test(agent))return agent;await sleep(100);}
    throw new Error(id+' never became '+what+': '+JSON.stringify(agent));
  };
  await call('desktop.ready');
  return {call,until,events,child,state:(id,state)=>until(id,state,a=>a.state===state),waiting:id=>until(id,'waiting',a=>a.step==='waiting'),
    async close(signal='SIGTERM'){const done=new Promise(resolve=>child.once('exit',resolve));child.kill(signal);await done;}};
}
const portOf=url=>Number(new URL(new URL(url).searchParams.get('redirect_uri')).port);
const listening=port=>new Promise(resolve=>{const s=net.connect(port,'127.0.0.1');s.once('connect',()=>{s.destroy();resolve(true);});s.once('error',()=>resolve(false));});
const ids=['claude','codex','gemini'];

(async()=>{
  try {
    let app=await launch('main');
    for(const id of ids)await app.state(id,'disconnected');
    assert.deepEqual(opened(),[],'starting the app opens nothing');
    // One press each, all at once.
    await Promise.all(ids.map(agent=>app.call('connect.start',{agent})));
    for(const id of ids){const agent=await app.state(id,'connected');assert.equal(agent.account,'sam@example.test');assert.equal(agent.models.length,1);assert.equal(agent.usage.length,1);assert.equal(agent.needsCode,false);}
    assert.deepEqual(opened().map(url=>new URL(url).hostname).sort(),['accounts.google.com','auth.openai.com','claude.com']);
    const steps=id=>[...new Set(app.events.filter(e=>e.name==='state'&&e.data.agents[id].state==='connecting').map(e=>e.data.agents[id].step))];
    for(const id of ['claude','gemini'])assert.deepEqual(steps(id),['preparing','installing','opening','waiting','finishing']);
    assert.deepEqual(app.events.filter(e=>e.name==='notice').map(e=>e.data.message).sort(),['Claude is connected','Codex is connected','Gemini is connected']);
    for(const id of ids)assert.ok(!/one-time-code|https?:/.test((await app.state(id,'connected')).log),'no address or code in the details');
    console.log('ok: one press connects each agent, installing what is missing');
    await app.close();app=await launch('main');
    for(const id of ids)await app.state(id,'connected');
    assert.equal(opened().length,3);
    const notices=()=>app.events.filter(e=>e.name==='notice').map(e=>e.data.message),wanted=()=>fs.readFileSync(path.join(root,'claude-wanted'),'utf8').trim().split('\n');
    const update=async what=>{const before=notices().length;await app.call('connect.start',{agent:'claude',update:true});await app.until('claude',what,()=>notices().length>before);return notices().at(-1);};
    assert.deepEqual(wanted(),['latest'],'a stable version would lack the newest models');
    assert.equal(await update('updated'),'Claude is up to date');assert.equal((await app.state('claude','connected')).account,'sam@example.test');assert.deepEqual(wanted(),['latest','latest']);
    fs.writeFileSync(path.join(root,'offline'),'');assert.match(await update('not updated'),/^Could not reach claude.ai/);
    assert.equal((await app.state('claude','connected')).error,'','the old version still works');fs.rmSync(path.join(root,'offline'));
    await assert.rejects(app.call('connect.start',{agent:'codex',update:true}),/together with the app/);assert.equal(opened().length,3,'an update asks nobody to sign in');
    console.log('ok: a connected agent is updated and stays signed in, also when that fails');
    await app.call('connect.signOut',{agent:'gemini'});await app.call('connect.start',{agent:'gemini'});await app.state('gemini','connected');assert.equal(opened().length,4,'another Google account is chosen in the browser');
    for(const agent of ids){await app.call('connect.signOut',{agent});await app.state(agent,'disconnected');}
    console.log('ok: accounts survive a restart and can be signed out');
    await app.close();

    fs.rmSync(log);app=await launch('main',{FAKE_BROWSER:'idle'});
    for(const id of ids)await app.state(id,'disconnected');
    const ports=[];
    for(const agent of ids){await app.call('connect.start',{agent});await app.call('connect.start',{agent});const row=await app.waiting(agent);ports.push(portOf(row.url));assert.equal(await listening(ports.at(-1)),true);}
    // The browser is its own program and may need a moment; a page opened twice would show up in that time too.
    for(let i=0;i<50&&opened().length<3;i++)await sleep(100);
    await sleep(1000);
    assert.equal(opened().length,3,'pressing twice opens one page');
    for(const [index,agent] of ids.entries()){
      await app.call('connect.cancel',{agent});await app.state(agent,'disconnected');
      for(let i=0;i<100&&await listening(ports[index]);i++)await sleep(100);
      assert.equal(await listening(ports[index]),false,agent+' left its port open');
    }
    console.log('ok: cancel ends every sign-in and frees its port');
    // The browser signed in but could not come back: the pasted address finishes it.
    for(const agent of ['codex','gemini']){
      await app.call('connect.start',{agent});await app.waiting(agent);await app.call('connect.open',{agent,manual:true});
      const row=await app.until(agent,'asking for the address',a=>a.needsCode),target=new URL(row.url).searchParams;
      await assert.rejects(app.call('connect.code',{agent,code:target.get('redirect_uri')+'?code=one-time-code&state=forged'}),/not from this sign-in/);
      await app.call('connect.code',{agent,code:target.get('redirect_uri')+'?code=one-time-code&state='+target.get('state')});await app.state(agent,'connected');
    }
    // Another Codex account beside the first one.
    await app.call('connect.start',{agent:'codex'});await app.state('codex','connected');
    await app.call('connect.start',{agent:'codex',add:true});await app.waiting('codex');await app.call('connect.cancel',{agent:'codex'});
    assert.equal((await app.state('codex','connected')).account,'sam@example.test','cancel keeps the account');
    await app.call('connect.start',{agent:'codex',add:true});
    const target=new URL((await app.waiting('codex')).url).searchParams;
    await app.call('connect.open',{agent:'codex',manual:true});
    await app.call('connect.code',{agent:'codex',code:target.get('redirect_uri')+'?code=one-time-code&account=kim&state='+target.get('state')});
    const both=await app.state('codex','connected');assert.equal(both.account,'kim@example.test');
    assert.deepEqual(both.accounts.map(a=>[a.email,a.active]).sort(),[['kim@example.test',true],['sam@example.test',false]]);
    await app.call('connect.switch',{agent:'codex',key:both.accounts.find(a=>!a.active).key});
    assert.equal((await app.state('codex','connected')).account,'sam@example.test');
    await app.call('connect.remove',{agent:'codex',key:both.accounts.find(a=>a.active).key});
    assert.equal((await app.state('codex','connected')).accounts.length,1);
    console.log('ok: another Codex account can be added, switched to and removed');
    await app.call('connect.start',{agent:'claude'});await app.waiting('claude');await app.until('claude','ready for a code',a=>a.log.includes("didn't open"));
    await app.call('connect.open',{agent:'claude',manual:true});await app.call('connect.code',{agent:'claude',code:'one-time-code'});await app.state('claude','connected');
    console.log('ok: a failed return is finished by pasting');
    await app.close();

    app=await launch('crash',{FAKE_BROWSER:'idle'});
    await app.call('connect.start',{agent:'claude'});await app.waiting('claude');
    await app.close('SIGKILL');app=await launch('crash');
    await app.state('claude','disconnected');await app.call('connect.start',{agent:'claude'});await app.state('claude','connected');
    console.log('ok: a crash in the middle leaves the agent disconnected, and Connect works again');
    await app.close();

    app=await launch('codes',{FAKE_SIGN_IN:'code',FAKE_BROWSER:'idle'});
    for(const agent of ['claude','gemini']){await app.call('connect.start',{agent});assert.equal((await app.waiting(agent)).needsCode,true);await app.call('connect.code',{agent,code:'one-time-code'});await app.state(agent,'connected');}
    await app.close();
    app=await launch('port',{FAKE_SIGN_IN:'busy',FAKE_BROWSER:'idle'});
    await app.call('connect.start',{agent:'codex'});assert.match((await app.until('codex','showing a code',a=>/FAKE-CODE/.test(a.detail))).detail,/^Enter the code FAKE-CODE/);
    await app.close();
    console.log('ok: agents that need a code ask for it');
  } finally {
    await Promise.all([...running].map(child=>new Promise(resolve=>{child.once('exit',resolve);child.kill();})));
    fs.rmSync(root,{recursive:true,force:true,maxRetries:10,retryDelay:200});
  }
})().catch(error=>{console.error(error);process.exitCode=1;});
