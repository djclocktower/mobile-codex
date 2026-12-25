// The first minutes with the app, clicked through in the real screen on the real PC app: nothing installed,
// one press to connect, a folder, a question, an approval and undo. The agents and the browser are stand-ins.
// Needs `./gradlew -p desktop fatJar` first. FIRST_RUN_SHOTS=<dir> also saves a picture of each step.
const {spawn}=require('node:child_process'),{chromium}=require('playwright');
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
  const child=spawn('java',['-jar',jar,'--no-window','--port','0','--data-dir',path.join(root,'data')],{stdio:['ignore','pipe','ignore'],env:{...env,PATH:tools+path.delimiter+env.PATH,ENSEMBLE_CLI:path.join(tools,'codex'),FAKE_BROWSER_LOG:path.join(root,'browser.log')}});
  let browser;
  try {
    const address=await new Promise((resolve,reject)=>{let text='';child.stdout.on('data',part=>{text+=part;const found=/Open: (\S+)/.exec(text);if(found)resolve(found[1]);});child.once('exit',code=>reject(new Error('The app ended: '+code)));});
    browser=await chromium.launch(fs.existsSync('/opt/pw-browsers/chromium')?{executablePath:'/opt/pw-browsers/chromium'}:{});
    const page=await browser.newPage({viewport:{width:1100,height:760}}),problems=[];let n=0;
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
    assert.deepEqual(problems,[]);
    console.log('ok: connected, asked, approved and undone, from nothing');
  } finally {await browser?.close();child.kill();fs.rmSync(root,{recursive:true,force:true,maxRetries:5,retryDelay:200});}
})().catch(error=>{console.error(error);process.exit(1);});
