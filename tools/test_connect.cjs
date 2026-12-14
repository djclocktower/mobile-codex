// Exercise the real account sheets against a simulated Android bridge. No credentials or external navigation.
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const {createReviewServer}=require('./ui_review_server.cjs');
(async()=>{
  const server=createReviewServer().listen(0,'127.0.0.1');
  const browser=await chromium.launch({headless:true});
  try{
    const page=await browser.newPage();
    page.setDefaultTimeout(4500);
    const errors=[];
    page.on('pageerror',e=>errors.push(e.message));
    const click=text=>page.locator('#ens-sheet').getByRole('button',{name:text,exact:true}).click();
    const snap=async name=>{
      await page.evaluate(()=>Promise.all([...document.querySelectorAll("dialog[open]")].flatMap(d=>d.getAnimations()).filter(a=>a.effect.getTiming().iterations===1).map(a=>a.finished.catch(()=>{}))));
      if(process.env.ENSEMBLE_SHOTS)await page.screenshot({path:process.env.ENSEMBLE_SHOTS+'/'+name+'.png'});
      for(const d of await page.evaluate(()=>[...document.querySelectorAll('dialog[open]')].map(d=>[d.id||d.className,d.scrollWidth,d.clientWidth])))assert.ok(d[1]<=d[2]+1,name+' overflow in '+d[0]);
    };
    for(const width of [320,393,720]){
      await page.setViewportSize({width,height:width===320?680:860});
      await page.goto('http://127.0.0.1:'+server.address().port+'/app?surface=welcome');
      await page.waitForFunction(()=>window.__uiReviewSurfaceReady);
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        Object.assign(s,{messages:[],threadId:'',agents:[],account:{},accounts:[],agentProviders:[],authState:'signed_out'});
        window.tokens={claude:'missing',agy:innerWidth===320?'login_required':'missing'};
        window.actions=[];
        const native=window.Native.postMessage.bind(window.Native);
        window.Native.postMessage=raw=>{
          const {action,id,args}=JSON.parse(raw);
          window.actions.push({action,args});
          let result={};
          if(action==='auth.login')result={loginId:'one',userCode:'SAMPLE',verificationUrl:'https://auth.openai.com/codex/device'};
          else if(action==='linux.install')result={...s.linux,busy:true,state:'downloading'};
          else if(action==='linux.repairAgents')result={...s.linux,busy:true,state:'downloading'};
          else if(action==='linux.enable')result={...s.linux,enabled:true};
          else if(action==='agents.providers.check'){
            s.agentProviders=Object.entries(window.tokens).map(([id,state])=>({id,state,auth:state==='ready'?'signed_in':'signed_out',models:[{id:'sample'}]}));
            result={providers:s.agentProviders};
          }else if(action==='chat.agents.set'){s.agents.push(...args.agents);result=s;}
          else if(!action.startsWith('agents.provider.')&&!action.startsWith('ui.'))return native(raw);
          setTimeout(()=>window.mobileCodexEvent('response',{id,result}),5);
        };
        window.mobileCodexEvent('state',s);
      });
      await snap('welcome'+width);
      await page.click('#connect');
      await snap('accounts'+width);
      await click('Sign in with ChatGPT');
      await page.waitForSelector('#open-login:enabled');
      await snap('login'+width);
      await page.click('#open-login');
      await page.waitForFunction(()=>window.actions.some(x=>x.action==='ui.loginBrowser'));
      assert.deepEqual(await page.evaluate(()=>window.actions.filter(x=>['ui.copyCode','ui.loginBrowser'].includes(x.action)).map(x=>x.action)),['ui.copyCode','ui.loginBrowser']);
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        Object.assign(s,{account:{type:'chatgpt'},accounts:[{key:'me',active:true}],authState:'signed_in'});
        window.mobileCodexEvent('state',s);
      });
      await snap('tools'+width);
      await click('Download and enable tools');
      await page.waitForSelector('#ens-sheet progress');
      await page.evaluate(()=>{
        const s=window.UiReview.state;
        s.linux={...s.linux,busy:false,installed:true,state:'ready'};
        window.mobileCodexEvent('linux.changed',s.linux);
      });
      await page.waitForSelector('[data-account="claude"] button');
      await snap('providers'+width);
      if(width===393){
        await click('Install Claude Code');
        await page.waitForSelector('.ens-provider');
        await page.evaluate(()=>{
          window.mobileCodexEvent('agents.setup',{provider:'claude',kind:'output',text:'warning: could not fully load metadata for package openssl-4.1.1-1'});
          window.mobileCodexEvent('agents.setup',{provider:'claude',kind:'exit',code:1});
        });
        await page.locator('.ens-provider').getByText(/failed before sign-in/).waitFor();
        await page.click('.ens-provider .dialog-head button');
        await click('Repair agent tools');
        await click('Download fresh tools');
        await page.waitForSelector('#ens-sheet progress');
        await page.evaluate(()=>{
          const s=window.UiReview.state;
          s.linux={...s.linux,busy:false,installed:true,enabled:true,separateAgents:true,state:'ready'};
          window.mobileCodexEvent('linux.changed',s.linux);
        });
      }
      await click('Install Claude Code');
      await page.waitForSelector('.ens-provider');
      await page.evaluate(()=>{
        window.tokens.claude='login_required';
        window.mobileCodexEvent('agents.setup',{provider:'claude',kind:'exit',code:0});
      });
      await click('Sign in with Claude');
      await page.evaluate(()=>window.mobileCodexEvent('agents.setup',{provider:'claude',kind:'output',text:'https://claude.ai/oauth/authorize?example=1\n'}));
      await page.waitForSelector('.provider-login-link');
      await snap('claude'+width);
      await page.click('.provider-login-link button.primary-button');
      await page.evaluate(()=>{
        window.tokens.claude='ready';
        window.mobileCodexEvent('agents.setup',{provider:'claude',kind:'exit',code:0});
      });
      await click('Add Claude to chat');
      if(width===320)await click('Sign in with Google');
      else{
        await click('Install Google Antigravity');
        await page.waitForSelector('.ens-provider');
        await page.evaluate(()=>{
          window.tokens.agy=innerWidth===393?'login_required':'unverified';
          window.mobileCodexEvent('agents.setup',{provider:'agy',kind:'output',text:"Notice: 'agy' is already installed at /root/mobile-codex/agy/.local/bin/agy."});
          window.mobileCodexEvent('agents.setup',{provider:'agy',kind:'exit',code:1});
        });
        const setup=page.locator('.ens-provider');
        await setup.getByRole('button',{name:'Sign in with Google'}).waitFor();
        assert.equal(await setup.getByText('Try again').isVisible(),false);
        await setup.getByRole('button',{name:'Sign in with Google'}).click();
      }
      await page.evaluate(()=>{
        const emit=window.mobileCodexEvent;
        emit('agents.setup',{provider:'agy',kind:'screen',text:'Select sign-in method\n> Google'});
        const query=new URLSearchParams({client_id:'example',response_type:'code',code_challenge_method:'S256',code_challenge:'example',state:'one',scope:'openid',redirect_uri:'https://antigravity.google/oauth-callback'});
        emit('agents.setup',{provider:'agy',kind:'loginLink',url:'https://accounts.google.com/o/oauth2/auth?'+query});
      });
      await snap('google'+width);
      await page.click('.provider-login-link button.primary-button');
      await page.fill('.ens-provider input','test-code');
      await page.keyboard.press('Enter');
      await page.click('.ens-provider .agent-finish');
      await page.evaluate(()=>{
        window.tokens.agy='ready';
        window.mobileCodexEvent('agents.setup',{provider:'agy',kind:'exit',code:0});
      });
      await click('Add Gemini to chat');
      await page.waitForFunction(()=>document.querySelectorAll('.ens-badge').length===3&&document.querySelector('#ens-count').textContent.includes('3'));
      await snap('done'+width);
      await click('Back to chat');
      await page.click('#ens-menu');
      await page.click('#ens-invite');
      await page.waitForFunction(()=>document.querySelectorAll('.ens-badge').length===3);
      const calls=await page.evaluate(()=>window.actions);
      assert.equal(calls.filter(c=>c.action==='linux.install').length,1);
      assert.equal(calls.filter(c=>c.action==='linux.enable').length,1);
      assert.equal(calls.filter(c=>c.action==='agents.provider.login').length,2);
      assert.equal(calls.filter(c=>c.action==='agents.provider.install').length,(width===393?2:1)+(width===320?0:1));
      assert.equal(calls.filter(c=>c.action==='chat.send').length,0);
      assert.deepEqual(calls.filter(c=>c.action==='chat.agents.set').map(c=>c.args.agents[0].mode),['chat','chat']);
      assert.ok(await page.evaluate(()=>!Object.values(localStorage).includes('test-code')));
      console.log(width+'px account setup passed');
    }
    assert.deepEqual(errors,[]);
  }finally{await browser.close();server.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
