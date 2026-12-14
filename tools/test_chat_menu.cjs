const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {createReviewServer}=require('./ui_review_server.cjs');
(async()=>{
  const server=createReviewServer().listen(0,'127.0.0.1');
  const browser=await chromium.launch({headless:true});
  try{
    for(const [width,height] of [[320,744],[393,852],[720,780]]){
      const page=await browser.newPage({viewport:{width,height}});
      page.setDefaultTimeout(5000);
      const errors=[];
      page.on('pageerror',err=>errors.push(err.message));
      const snap=async name=>{
        if(!process.env.ENSEMBLE_SHOTS)return;
        await page.waitForTimeout(350);
        await page.screenshot({path:process.env.ENSEMBLE_SHOTS+'/'+name+width+'.png'});
      };
      await page.goto('http://127.0.0.1:'+server.address().port+'/app?surface=welcome&theme=dark');
      await page.waitForFunction(()=>window.__uiReviewSurfaceReady);
      await page.evaluate(()=>{
        const s=window.UiReview.state,base=window.Native.postMessage.bind(window.Native);
        window.joins=[];
        window.Native.postMessage=raw=>{
          const m=JSON.parse(raw);
          if(m.action==='team.access.set'){
            s.fullTeamAccess=m.args.enabled;
            setTimeout(()=>window.mobileCodexEvent('response',{id:m.id,result:s}),10);
            return;
          }
          if(m.action!=='chat.agents.set'&&m.action!=='agents.providers.check')return base(raw);
          let result;
          if(m.action==='agents.providers.check'){
            s.agentProviders=['claude','agy'].map(id=>({id,state:'ready',auth:'signed_in',models:[{id:'sample'}]}));
            result={providers:s.agentProviders};
          }else{
            window.joins.push(m.args.agents);
            s.agents=m.args.agents.map(a=>({...a,name:a.id==='claude'?'Claude':'Gemini'}));result=s;
          }
          setTimeout(()=>window.mobileCodexEvent('response',{id:m.id,result}),5);
        };
        Object.assign(s,{fullTeamAccess:true,workspace:{selected:false},agents:[],agentProviders:[],linux:{enabled:true,installed:true},messages:[],threadId:''});
        window.mobileCodexEvent('state',s);
      });
      await page.waitForFunction(()=>document.querySelector('#ens-members').textContent==='3 agents');
      assert.deepEqual(await page.evaluate(()=>window.joins[0].map(a=>[a.id,a.mode])),[['claude','chat'],['gemini','chat']]);
      await snap('welcome');
      await page.click('#ens-menu');
      const access=page.getByRole('switch',{name:'Full tool access'});
      assert.ok(await access.isChecked());
      await snap('access');
      for(const enabled of [false,true]){
        await access.click();
        await page.waitForFunction(value=>!document.querySelector('#ens-access').disabled&&window.UiReview.state.fullTeamAccess===value,enabled);
        assert.equal(await access.isChecked(),enabled);
        assert.ok(await page.isVisible('#chat-menu'));
      }
      await page.click('#chat-menu [data-close]');

      await page.evaluate(()=>{
        const s=window.UiReview.state;
        Object.assign(s,{threadId:'new-conversation',busy:true,turnId:'1',agentRun:{active:['codex'],states:{}},messages:[
          {id:'1',role:'user',text:'What can we do in General chat?'},
          {id:'2',role:'assistant',agent:'claude',agentName:'Claude',text:'Ask a question, compare ideas, or research a topic together.',callers:['user']},
          {id:'3',role:'assistant',text:'Use @claude for a single reply, or ask the whole team.'}
        ]});
        window.mobileCodexEvent('state',s);
      });
      assert.equal(await page.isVisible('#send'),false);
      assert.equal(await page.isVisible('#stop'),true);
      await snap('chat');
      await page.fill('#prompt','Help me plan a weekend trip');
      assert.equal(await page.isVisible('#send'),true);
      for(const id of ['send','stop']){
        const box=await page.locator('#'+id).boundingBox();
        assert.ok(box.width===box.height&&box.x>=0&&box.x+box.width<=width);
      }
      await snap('typing');
      await page.click('#ens-menu');
      assert.equal(await page.getAttribute('#ens-general','aria-pressed'),'true');
      await snap('menu');
      assert.ok(await access.isDisabled());
      await page.click('#ens-code');
      await page.click('#ens-menu');
      await page.click('#ens-general');
      assert.equal(await page.innerText('#header-project'),'General chat');
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        Object.assign(s,{busy:false,agentRun:null,agents:[],threadId:'old-chat'});
        window.mobileCodexEvent('state',s);
        s.threadId='';s.messages=[];s.agents=[{id:'claude',enabled:false},{id:'gemini',enabled:true,name:'Gemini'}];
        window.mobileCodexEvent('state',s);
      });
      assert.equal(await page.evaluate(()=>window.joins.length),1);
      assert.deepEqual(errors,[]);
      console.log(width+'px defaults and chat menu passed');
      await page.close();
    }
  }finally{await browser.close();server.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
