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
      await page.goto('http://127.0.0.1:'+server.address().port+'/app?surface=welcome&language=en');
      await page.waitForFunction(()=>window.__uiReviewSurfaceReady);
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        s.messages=[];
        s.agents=[{id:'claude',name:'Claude',model:'a',effort:'high'},{id:'gemini',name:'Gemini',model:'b'}];
        s.agentProviders=[{id:'claude',state:'ready',models:[{id:'a',efforts:['medium','high']}],usage:[{label:'Weekly',remainingPercent:12}]},{id:'agy',state:'ready',models:[{id:'b'}]}];
        window.mobileCodexEvent('state',s);
      });
      const click=selector=>page.locator(selector).click();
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
      await click('#ens-mode');
      await page.locator('#ens-sheet button').filter({hasText:'Manager'}).click();
      await click('#ens-code');
      assert.equal(await page.locator('#ens-tools').isVisible(),true);
      await page.fill('#prompt','Check the project.');
      await click('#send');
      await page.waitForFunction(()=>window.__uiReviewCalls.some(c=>c.action==='chat.send'));
      const team=await page.evaluate(()=>window.__uiReviewCalls.find(c=>c.action==='chat.send').args.team);
      assert.deepEqual(team,{mode:'manager',code:true,limit:6,warn:80});
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        window.mobileCodexEvent('state',{...s,teamPlan:{mode:'manager',stage:'Delegating',calls:1,limit:4,status:'interrupted'}});
      });
      await click('#ens-progress');
      await page.getByText('Prepare recovery message').click();
      assert.match(await page.inputValue('#prompt'),/Check the current files/);
      assert.equal(await page.evaluate(()=>window.__uiReviewCalls.filter(c=>c.action==='chat.send').length),1);
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      console.log(width+'px passed');
    }
    assert.deepEqual(errors,[]);
  } finally {await browser.close();server.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
