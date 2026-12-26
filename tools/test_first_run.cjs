// The first minutes with the app, clicked through in the real screen on the real PC app: nothing installed,
// one press to connect, a folder, a question, an approval and undo. The agents and the browser are stand-ins.
// Needs `./gradlew -p desktop fatJar` first. FIRST_RUN_SHOTS=<dir> also saves a picture of each step.
const http=require('node:http'),{spawn}=require('node:child_process'),{chromium}=require('playwright');
const assert=require('node:assert/strict'),fs=require('node:fs'),os=require('node:os'),path=require('node:path');
const jar=path.join(__dirname,'../desktop/build/libs/ensemble-desktop.jar'),fake=path.join(__dirname,'../tests/fixtures/fake-agents/agent.py');
const root=fs.mkdtempSync(path.join(os.tmpdir(),'first-run-')),tools=path.join(root,'tools'),shots=process.env.FIRST_RUN_SHOTS;
fs.mkdirSync(tools);
for(const name of ['codex','xdg-open'])fs.symlinkSync(fake,path.join(tools,name));
fs.writeFileSync(path.join(tools,'curl'),`#!/bin/sh
while [ $# -gt 1 ]; do [ "$1" = --output ] && out=$2; shift; done
case $1 in *claude*) name=claude;; *) name=agy;; esac
printf '#!/bin/bash\\necho Installing\\nmkdir -p "$HOME/.local/bin"\\nln -s "${fake}" "$HOME/.local/bin/%s"\\n' $name > "$out"
`,{mode:0o755});
(async()=>{
  const project=path.join(root,'demo');fs.mkdirSync(project);fs.writeFileSync(path.join(project,'notes.txt'),'first\n');
  const {DISPLAY,WAYLAND_DISPLAY,BROWSER,...env}=process.env;
  let child,browser;
  const stop=()=>new Promise(resolve=>{if(child.exitCode!==null||child.signalCode)return resolve();child.once('exit',resolve);child.kill();});
  const start=port=>{
    child=spawn('java',['-jar',jar,'--no-window','--port',port,'--data-dir',path.join(root,'data')],{stdio:['ignore','pipe','ignore'],env:{...env,PATH:tools+path.delimiter+env.PATH,ENSEMBLE_CLI:path.join(tools,'codex'),FAKE_BROWSER_LOG:path.join(root,'browser.log')}});
    return new Promise((resolve,reject)=>{let text='';child.stdout.on('data',part=>{text+=part;const found=/Open: (\S+)/.exec(text);if(found)resolve(found[1]);});child.once('exit',code=>reject(new Error('The app ended: '+code)));});
  };
  try {
    let address=await start('0');
    browser=await chromium.launch(fs.existsSync('/opt/pw-browsers/chromium')?{executablePath:'/opt/pw-browsers/chromium'}:{});
    const page=await (await browser.newContext({viewport:{width:1100,height:760}})).newPage(),problems=[];let n=0;
    page.on('pageerror',e=>problems.push(e.message));page.on('console',m=>m.type()==='error'&&problems.push(m.text()));
    const shot=async name=>{if(shots){fs.mkdirSync(shots,{recursive:true});await page.screenshot({path:path.join(shots,`${++n}-${name}.png`)});}};
    const button=name=>page.getByRole('button',{name});
    await page.goto(address);
    await page.getByRole('heading',{name:'Connect your agents'}).waitFor();
    await button(/^Connect\b/).first().waitFor();await shot('welcome');
    // The one press.
    await button(/^Connect\b.*Claude|^Connect$/).first().click();
    await page.waitForTimeout(400);await shot('connecting');
    await button('Start').waitFor({timeout:30000});await shot('connected');
    await button('Start').click();await page.waitForTimeout(400);await shot('folder');
    // The folder: chosen in the app's own dialog, as a browser page cannot see paths.
    await button(/choose a folder|open a folder/i).first().click();
    const where=page.getByLabel('Folder path');await where.fill(project);await where.press('Enter');
    await page.waitForTimeout(300);await shot('chooser');
    await button('Choose this folder').click();
    const field=page.locator('.composer textarea');await field.waitFor();await page.getByText('demo').first().waitFor();await shot('ready');
    await field.fill('edit notes.txt first => second\nsay Done.');await field.press('Enter');
    await button(/^Allow once/).waitFor({timeout:30000});await page.waitForTimeout(600);await shot('approval');
    assert.equal(fs.readFileSync(path.join(project,'notes.txt'),'utf8'),'first\n','nothing changes before the answer');
    await button(/^Allow once/).click();
    await page.getByText('1 file changed').waitFor({timeout:30000});await shot('answer');
    assert.equal(fs.readFileSync(path.join(project,'notes.txt'),'utf8'),'second\n');
    await button('Undo').first().click();await button('Undo changes').click();
    await page.getByText('1 file put back').waitFor();await shot('undone');
    assert.equal(fs.readFileSync(path.join(project,'notes.txt'),'utf8'),'first\n');
    // A reload and a second window go on. A page of another program on this computer gets the cookie, but cannot use it.
    await page.reload();await page.getByText('Done.',{exact:true}).first().waitFor();
    const second=await page.context().newPage();await second.goto(new URL('/index.html',address).href);await second.locator('.composer textarea').waitFor();
    let stolen='';const other=http.createServer((req,res)=>{stolen=req.headers.cookie||stolen;res.setHeader('Content-Type','text/html');res.end('<title>Other</title>');});
    await new Promise(done=>other.listen(0,'127.0.0.1',done));await second.goto(`http://127.0.0.1:${other.address().port}/`);
    assert.match(stolen,/mobile_codex_session=/);assert.equal(await second.evaluate(()=>localStorage.length),0);other.close();
    for(const header of [{},{'X-Mobile-Codex':'1'}])assert.equal((await fetch(new URL('/bridge?page=other-page-1',address),{method:'POST',headers:{cookie:stolen,...header},body:JSON.stringify({id:'1',action:'state'})})).status,403);
    assert.deepEqual(problems,[]);
    // Started again on the same port, the windows of before work once the browser has been signed in again.
    const port=new URL(address).port;await stop();address=await start(port);
    await second.goto(address);await second.locator('.composer textarea').waitFor();
    await page.reload();await page.locator('.composer textarea').waitFor();
    await page.locator('.composer textarea').fill('say Again.');await page.locator('.composer textarea').press('Enter');await page.getByText('Again.',{exact:true}).waitFor({timeout:30000});
    console.log('ok: connected, asked, approved and undone, from nothing; a reload, a second window and a restart go on');
  } finally {await browser?.close();await stop();fs.rmSync(root,{recursive:true,force:true,maxRetries:5,retryDelay:200});}
})().catch(error=>{console.error(error);process.exit(1);});
