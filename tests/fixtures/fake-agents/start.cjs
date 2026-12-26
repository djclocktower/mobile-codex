// Starts the real PC app with stand-ins for Claude, Codex and Gemini; nothing leaves this computer.
//
//   ./gradlew -p desktop fatJar
//   node tests/fixtures/fake-agents/start.cjs [--data-dir DIR] [--agents claude,codex,gemini]
//
// It prints the address to open. All agents are signed in unless --agents names fewer. What they do is
// up to the message, one instruction a line, for example "think Hmm", "run npm test" or "write a.txt Hello";
// turns.py lists them all. The data stays in DIR, so starting again with it continues where you left off.
//
// Tests call launch({data, agents, env}) and get {call, state, until, upload, events, entry, cookie, close}.
const {spawn}=require('node:child_process');
const fs=require('node:fs'),os=require('node:os'),path=require('node:path');
const jar=path.join(__dirname,'../../../desktop/build/libs/ensemble-desktop.jar'),fake=path.join(__dirname,'agent.py');
const homes={claude:'claude',gemini:'agy'};
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const write=(file,text)=>{fs.mkdirSync(path.dirname(file),{recursive:true});fs.writeFileSync(file,text);};
const link=file=>{fs.mkdirSync(path.dirname(file),{recursive:true});if(!fs.existsSync(file))fs.symlinkSync(fake,file);};

/** Puts the stand-ins where the app looks for the real programs, and signs them in. */
function install(data,agents) {
  link(path.join(data,'tools/codex'));
  if(agents.includes('codex')){const auth=path.join(data,'files/.codex/auth.json');if(!fs.existsSync(auth))write(auth,JSON.stringify({tokens:{access_token:'fake',account_id:'sam@example.test'}}));}
  for(const agent of agents)if(homes[agent]) {
    const home=path.join(data,'files/linux/rootfs/root/mobile-codex',homes[agent]);
    link(path.join(home,'.local/bin',homes[agent]));write(path.join(home,'session'),'signed in');
  }
}
async function launch({data,agents=['claude','codex','gemini'],env={}}) {
  install(data,agents);
  const child=spawn('java',['-jar',jar,'--no-window','--port','0','--data-dir',data],{stdio:['ignore','pipe','inherit'],env:{...process.env,ENSEMBLE_CLI:path.join(data,'tools/codex'),...env}});
  const entry=await new Promise((resolve,reject)=>{let text='';child.stdout.on('data',part=>{text+=part;const found=/Open: (\S+)/.exec(text);if(found)resolve(new URL(found[1]));});child.once('exit',code=>reject(new Error('The app ended: '+code+' '+text)));});
  const app={entry,child,close(signal='SIGTERM'){return new Promise(resolve=>{if(child.exitCode!==null||child.signalCode)return resolve();child.once('exit',resolve);child.kill(signal);});}};
  return Object.assign(app,await open(entry));
}
/** What the address gives a browser: the cookie, and the token its pages keep for themselves. */
async function signIn(entry) {
  const answer=await fetch(entry);
  return {cookie:answer.headers.get('set-cookie').split(';')[0],token:/'ensemble-page', '(\w+)'/.exec(await answer.text())[1]};
}
/** One page of the app: like a browser tab, with its own events. */
async function open(entry) {
  const {cookie,token}=await signIn(entry),page='fake-page-'+Math.random().toString(36).slice(2,12);
  const events=[],leave=new AbortController(),stream=await fetch(new URL('/events?page='+page+'&token='+token,entry),{headers:{cookie},signal:leave.signal});
  (async()=>{let text='';const decoder=new TextDecoder();for await(const part of stream.body){text+=decoder.decode(part,{stream:true});const rows=text.split('\n');text=rows.pop();for(const row of rows)if(row.startsWith('data: '))events.push(JSON.parse(row.slice(6)));}})().catch(()=>{});
  let sequence=0;
  const call=async(action,args={})=>{
    const id='call-'+(++sequence),sent=await fetch(new URL('/bridge?page='+page,entry),{method:'POST',headers:{cookie,'X-Mobile-Codex':token,'Content-Type':'application/json'},body:JSON.stringify({id,action,args})});
    if(sent.status!==204)throw new Error(action+': '+sent.status);
    for(let i=0;i<3000;i++){const found=events.find(e=>e.name==='response'&&e.data.id===id);if(found){if(found.data.error)throw new Error(found.data.error);return found.data.result;}await sleep(20);}
    throw new Error(action+' was not answered');
  };
  const state=()=>call('state');
  const until=async(what,test,seconds=30)=>{
    let last;
    for(const end=Date.now()+seconds*1000;Date.now()<end;await sleep(50)){last=await state();if(test(last))return last;}
    throw new Error('Never happened: '+what+'\n'+JSON.stringify({thread:last.thread,approvals:last.approvals},null,1).slice(-4000));
  };
  /** Attaches a file; the result has its id. */
  const upload=async(name,body,type='text/plain')=>{
    const sent=await fetch(new URL('/upload?page='+page+'&name='+encodeURIComponent(name),entry),{method:'POST',headers:{cookie,'X-Mobile-Codex':token,'Content-Type':type},body});
    if(!sent.ok)throw new Error(name+': '+await sent.text());return sent.json();
  };
  await call('desktop.ready');
  return {call,state,until,upload,events,cookie,leave:()=>leave.abort()};
}
module.exports={launch,open,signIn,sleep};

if(require.main===module) {
  const option=(name,fallback)=>{const at=process.argv.indexOf(name);return at<0?fallback:process.argv[at+1];};
  const data=path.resolve(option('--data-dir',path.join(os.tmpdir(),'ensemble-fake-agents')));
  launch({data,agents:option('--agents','claude,codex,gemini').split(',')}).then(app=>{
    console.log('Open '+app.entry+'\nData in '+data);
    app.leave();process.on('SIGINT',()=>app.close().then(()=>process.exit()));process.on('SIGTERM',()=>app.close().then(()=>process.exit()));
  }).catch(error=>{console.error(error.message);process.exitCode=1;});
}
