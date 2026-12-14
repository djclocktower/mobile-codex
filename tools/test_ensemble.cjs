/* Run the installed app's web assets with the upstream fake Android bridge. */
const assert=require('node:assert/strict');
const {chromium}=require('playwright');
const {createReviewServer}=require('./ui_review_server.cjs');
(async()=>{
  const server=createReviewServer().listen(0,'127.0.0.1');
  const browser=await chromium.launch({headless:true});
  try {
    const page=await browser.newPage();
    const errors=[];
    page.on('pageerror',error=>errors.push(error.message));
    page.setDefaultTimeout(3500);
    for(const [width,height] of [[320,668],[393,852],[720,780]]) {
      await page.setViewportSize({width,height});
      await page.goto('http://127.0.0.1:'+server.address().port+'/app?surface=welcome');
      await page.waitForFunction(()=>window.__uiReviewSurfaceReady);
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        s.messages=[];
        s.agents=[{id:'claude',name:'Claude',model:'a',effort:'high'},{id:'gemini',name:'Gemini',model:'b'}];
        s.agentProviders=[{id:'claude',state:'ready',models:[{id:'a',efforts:['medium','high']}],usage:[{label:'Weekly',remainingPercent:12}]},{id:'agy',state:'ready',models:[{id:'b'}]}];
        window.mobileCodexEvent('state',s);
      });
      const click=async selector=>{
        if(selector.startsWith('#ens-'))await page.click('#ens-menu');
        await page.locator(selector).click();
      };
      const close=()=>page.evaluate(()=>document.querySelector('#ensemble-dialog').close());
      assert.match(await page.locator('#ens-warning').innerText(),/Claude 88%/);
      await click('#ens-board');
      assert.match(await page.locator('#ens-sheet').innerText(),/Usage unavailable/);
      await close();
      await click('#ens-projects');
      assert.match(await page.locator('#ens-sheet').innerText(),/Second project/);
      await close();
      await click('#ens-model');
      assert.equal(await page.locator('#ens-sheet .ens-pair').count(),3);
      await page.locator('#ens-sheet .ens-pair').nth(1).locator('select').nth(1).selectOption('medium');
      await page.waitForFunction(()=>window.__uiReviewCalls.some(c=>c.action==='chat.agents.set'&&c.args.agents[0].effort==='medium'));
      await close();
      await click('#ens-workflow');
      const lead=page.getByLabel('Team lead',{exact:true});
      assert.equal(await lead.inputValue(),'claude');
      await lead.selectOption('gemini');
      await close();await click('#ens-workflow');
      assert.equal(await lead.inputValue(),'gemini');
      await lead.selectOption('codex');
      await page.locator('#ens-sheet button').filter({hasText:'Manager'}).click();
      await click('#ens-code');
      assert.equal(await page.locator('#header-project').innerText(),'Code mode');
      await page.fill('#prompt','Check the project.');
      await click('#send');
      await page.waitForFunction(()=>window.__uiReviewCalls.some(c=>c.action==='chat.send'));
      const team=await page.evaluate(()=>window.__uiReviewCalls.find(c=>c.action==='chat.send').args.team);
      assert.deepEqual(team,{mode:'manager',code:true,budget:6,warn:80,ceiling:85,weights:{claude:60,codex:20,gemini:20},profile:'balanced',leader:'codex',leadChosen:true,rounds:2,fallback:false});
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        window.mobileCodexEvent('state',{...s,teamPlan:{mode:'manager',stage:'Delegating',calls:1,limit:4,status:'interrupted'}});
      });
      await click('#ens-progress');
      await page.getByText('Prepare recovery message').click();
      assert.match(await page.inputValue('#prompt'),/Check the current files/);
      assert.equal(await page.evaluate(()=>window.__uiReviewCalls.filter(c=>c.action==='chat.send').length),1);
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      await close();
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        s.threadId='thread-a';s.teamPlan=null;
        const base=window.Native.postMessage.bind(window.Native);
        window.Native.postMessage=raw=>{
          const m=JSON.parse(raw);
          if(!m.action.startsWith('ensemble.'))return base(raw);
          window.__uiReviewCalls.push(m);
          const result={
            'ensemble.tasks':{rows:[]},
            'ensemble.notes':{rows:[]},
            'ensemble.files':{files:[{path:'table.csv',name:'table.csv',type:'Table'}]},
            'ensemble.preview':{type:'Table',text:'A,B\n"one,two",3'},
          }[m.action]||{};
          setTimeout(()=>window.mobileCodexEvent('response',{id:m.id,result}),0);
        };
        window.mobileCodexEvent('state',s);
      });
      await click('#ens-workflow');
      const rail=await page.locator('.ens-rail').boundingBox();
      await page.mouse.move(rail.x+rail.width*.6,rail.y+21);
      await page.mouse.down();await page.mouse.move(rail.x+rail.width*.7,rail.y+21);await page.mouse.up();
      await page.getByLabel('Call budget').fill('3');
      await page.getByLabel('Stop at reported usage').fill('72');
      await page.getByText('Use Auto',{exact:true}).click();
      const switchChat=id=>page.evaluate(threadId=>{
        const s=window.UiReview.state;s.threadId=threadId;window.mobileCodexEvent('state',s);
      },id);
      await switchChat('thread-b');
      assert.equal(await page.locator('#ens-mode').innerText(),'Chat');
      await switchChat('thread-a');
      assert.equal(await page.locator('#ens-mode').innerText(),'Auto');
      await click('#ens-desk');
      await page.getByText('+ New task').click();
      await page.getByPlaceholder('What should the team do?').fill('Inspect the sample');
      await page.getByText('Save draft',{exact:true}).click();
      const task=await page.evaluate(()=>window.__uiReviewCalls.find(c=>c.action==='ensemble.tasks'&&c.args.action==='add').args);
      assert.equal(task.team.ceiling,72);
      assert.equal(task.team.budget,3);
      assert.equal(task.expectedThreadId,'thread-a');
      assert.deepEqual(task.team.weights,{claude:70,codex:10,gemini:20});
      await page.locator('.ens-tabs').getByText('Memory').click();
      await page.getByText('+ Add memory').click();
      await page.getByPlaceholder('Save a fact, instruction or decision').fill('Review in millimeters');
      await page.locator('#ens-sheet').getByText('Save',{exact:true}).click();
      await page.waitForFunction(()=>window.__uiReviewCalls.some(c=>c.action==='ensemble.notes'&&c.args.text==='Review in millimeters'));
      await page.locator('.ens-tabs').getByText('Files').click();
      await page.locator('#ens-sheet .ens-row').filter({hasText:'table.csv'}).click();
      assert.equal(await page.locator('#ens-sheet td').nth(2).innerText(),'one,two');
      await close();
      console.log(width+'px passed');
    }
    assert.deepEqual(errors,[]);
  } finally {await browser.close();server.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
