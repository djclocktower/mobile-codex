/* Regression checks for Ensemble review fixes, using the upstream fake Android bridge. */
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
    await page.setViewportSize({width:393,height:852});
    const load=async()=>{
      await page.goto('http://127.0.0.1:'+server.address().port+'/app?surface=welcome');
      await page.waitForFunction(()=>window.__uiReviewSurfaceReady);
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        s.messages=[];s.threadId='thread-a';
        s.agents=[{id:'claude',name:'Claude',model:'a'},{id:'gemini',name:'Gemini',model:'b'}];
        s.agentProviders=[{id:'claude',state:'ready',models:[{id:'a'}]},{id:'agy',state:'ready',models:[{id:'b'}]}];
        const base=window.Native.postMessage.bind(window.Native);
        window.Native.postMessage=raw=>{
          const m=JSON.parse(raw);
          if(!m.action.startsWith('ensemble.'))return base(raw);
          window.__uiReviewCalls.push(m);
          const result={
            'ensemble.tasks':{rows:[]},
            'ensemble.notes':{rows:[],matches:m.args.query?[{chat:'c1',title:'Old chat',text:'x'.repeat(3000)}]:[]},
            'ensemble.agent':{},
            'ensemble.files':{files:[{path:'data.csv',name:'data.csv',type:'Table'}]},
            'ensemble.preview':{type:'Table',text:'A,B\n1,2\n'},
          }[m.action]||{};
          setTimeout(()=>window.mobileCodexEvent('response',{id:m.id,result}),0);
        };
        window.mobileCodexEvent('state',s);
      });
    };
    const close=()=>page.evaluate(()=>document.querySelector('#ensemble-dialog').close());

    // A group chat addresses the whole team in the composer.
    await load();
    assert.equal(await page.getAttribute('#prompt','placeholder'),'Message the team…');

    // The warning button keeps button semantics; a separate live region announces it.
    assert.equal(await page.getAttribute('#ens-warning','role'),null);
    assert.equal(await page.getAttribute('#ens-announce','role'),'status');

    // Slider keys: Left/Right follow the handle, Up/Down change the handle's share, Home/End reach the limits.
    await page.click('#ens-menu');
    await page.locator('#ens-workflow').click();
    const gemini=page.getByRole('slider',{name:'Gemini share'});
    const share=async()=>Number(await gemini.getAttribute('aria-valuenow'));
    const left=async()=>parseFloat(await gemini.evaluate(k=>k.style.left));
    assert.equal(await share(),20);
    const before=await left();
    await gemini.press('ArrowRight');
    assert.equal(await share(),19);assert.ok(await left()>before);
    await gemini.press('ArrowUp');
    assert.equal(await share(),20);
    await gemini.press('Home');
    assert.equal(await share(),0);
    await gemini.press('End');
    assert.equal(await share(),40); // Claude keeps 60%
    await close();

    // A redirect being typed survives state updates during a running team.
    await page.evaluate(()=>{
      const s=window.UiReview.state;
      s.teamPlan={mode:'manager',status:'running',stage:'Assignments',step:2,steps:3,calls:2,limit:4,paused:[],redirected:[]};
      window.mobileCodexEvent('state',s);
    });
    await page.click('#ens-menu');
    await page.locator('#ens-board').click();
    await page.locator('#ens-sheet').getByText('Redirect',{exact:true}).first().click();
    const note=page.locator('#ens-sheet textarea');
    await note.fill('Focus on the tests');
    await page.evaluate(()=>{
      const s=window.UiReview.state;
      s.teamPlan={...s.teamPlan,calls:3};
      window.mobileCodexEvent('state',s);
    });
    assert.equal(await note.inputValue(),'Focus on the tests');
    await page.locator('#ens-sheet').getByText('Apply',{exact:true}).click();
    await page.waitForFunction(()=>window.__uiReviewCalls.some(c=>c.action==='ensemble.agent'&&c.args.text==='Focus on the tests'));
    await page.waitForFunction(()=>!document.querySelector('#ens-sheet textarea'));
    await close();
    await page.evaluate(()=>{const s=window.UiReview.state;s.teamPlan=null;window.mobileCodexEvent('state',s);});

    // Saved excerpts fit the 2,000-character note limit; deleting needs a confirmation.
    await page.click('#ens-menu');
    await page.locator('#ens-desk').click();
    await page.locator('.ens-tabs').getByText('Memory').click();
    await page.getByPlaceholder('Search chats in this project').fill('x');
    await page.getByText('Find references').click();
    await page.locator('#ens-sheet .ens-row').filter({hasText:'Old chat'}).click();
    assert.ok((await page.locator('#ens-sheet textarea').inputValue()).length<=2000);
    await close();

    // A CSV ending with a newline has no extra empty row.
    await page.click('#ens-menu');
    await page.locator('#ens-desk').click();
    await page.locator('.ens-tabs').getByText('Files').click();
    await page.locator('#ens-sheet .ens-row').filter({hasText:'data.csv'}).click();
    await page.waitForFunction(()=>document.querySelector('#ens-sheet table'));
    assert.equal(await page.locator('#ens-sheet tr').count(),2);
    await close();
    console.log('review fixes passed');
    assert.deepEqual(errors,[]);
  } finally {await browser.close();server.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
