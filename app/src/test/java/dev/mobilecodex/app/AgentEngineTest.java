package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.File;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=29, application=Application.class)
public class AgentEngineTest {
    Context context;
    Engine engine;
    final List<JSONObject> calls = Collections.synchronizedList(new ArrayList<>());
    @Before public void setup(){
        context=RuntimeEnvironment.getApplication();
        new File(context.getFilesDir(),"sessions.json").delete();
        context.getSharedPreferences("projects",0).edit().clear().commit();
        context.getSharedPreferences("workspace",0).edit().clear().commit();
        context.getSharedPreferences("settings",0).edit().clear().putBoolean("fullTeamAccess",false).commit();
        context.getSharedPreferences("provider-defaults-v1",0).edit().clear().commit();
        engine=new Engine(context);engine.setTestTransport((m,p)->{throw new AssertionError("Unexpected RPC: "+m);});
    }
    @Test public void fullAccessIsDefaultAndRestoresRegularSettings() throws Exception {
        context.getSharedPreferences("settings",0).edit().remove("fullTeamAccess").commit();
        Method reload=Engine.class.getDeclaredMethod("loadTeamAccess");
        reload.setAccessible(true);reload.invoke(engine);
        JSONObject view=call("chat.agents.set",obj("agents",array(obj("id","claude","mode","chat"),obj("id","gemini","mode","read"))));
        assertTrue(view.getBoolean("fullTeamAccess"));
        assertEquals("danger-full-access",view.getString("permissions"));
        assertEquals("allow-all",view.getString("approvalMode"));
        for(int i=0;i<2;i++){
            assertEquals("write",view.getJSONArray("invited").getJSONObject(i).getString("mode"));
            assertEquals("allow-all",view.getJSONArray("invited").getJSONObject(i).getString("approvalMode"));
        }
        view=call("team.access.set",obj("enabled",false));
        assertFalse(view.getBoolean("fullTeamAccess"));
        assertEquals("workspace-write",view.getString("permissions"));
        assertEquals("ask",view.getString("approvalMode"));
        assertEquals("chat",view.getJSONArray("invited").getJSONObject(0).getString("mode"));
        assertEquals("read",view.getJSONArray("invited").getJSONObject(1).getString("mode"));
        reload.invoke(engine);
        assertFalse(call("state",obj()).getBoolean("fullTeamAccess"));
    }
    @Test public void fullAccessWorksInGeneralChatAndLocksDuringTurn() throws Exception {
        call("team.access.set",obj("enabled",true));
        beginGroup("@claude @gemini help");
        for(String id:List.of("claude","gemini")){
            assertEquals("write",launch(id).getString("mode"));
            assertEquals("allow-all",launch(id).getString("approvalMode"));
            assertEquals("",launch(id).getString("projectKey"));
        }
        fails(()->call("team.access.set",obj("enabled",false)));
    }
    @After public void teardown() throws Exception {
        engine.io.shutdownNow();Field f=Engine.class.getDeclaredField("approvalTimer");f.setAccessible(true);((ScheduledExecutorService)f.get(engine)).shutdownNow();
        new File(context.getFilesDir(),"sessions.json").delete();
    }
    JSONObject host(String method,JSONObject args)throws Exception{
        CompletableFuture<JSONObject> f=new CompletableFuture<>();Method m=Engine.class.getDeclaredMethod("roomHost",String.class,JSONObject.class,Engine.Reply.class);m.setAccessible(true);
        m.invoke(engine,"host."+method,args,(Engine.Reply)(r,e)->{if(e==null)f.complete(r);else f.completeExceptionally(e);});return f.get(5,TimeUnit.SECONDS);
    }
    JSONObject call(String action,JSONObject args)throws Exception{CompletableFuture<JSONObject> f=new CompletableFuture<>();engine.handle(action,args,(r,e)->{if(e==null)f.complete(r);else f.completeExceptionally(e);});return f.get(5,TimeUnit.SECONDS);}
    void fails(Callable<?> action)throws Exception{try{action.call();fail("Operation should fail closed");}catch(ExecutionException expected){assertNotNull(expected.getCause());}}
    void field(String name,Object value)throws Exception{Field f=Engine.class.getDeclaredField(name);f.setAccessible(true);f.set(engine,value);}
    @SuppressWarnings("unchecked") Map<String,JSONObject> leases()throws Exception{Field f=Engine.class.getDeclaredField("roomLeases");f.setAccessible(true);return (Map<String,JSONObject>)f.get(engine);}
    void notify(String method,JSONObject params)throws Exception{
        Method m=Engine.class.getDeclaredMethod("onNotification",String.class,JSONObject.class);m.setAccessible(true);
        engine.io.submit(()->{m.invoke(engine,method,params);return null;}).get(5,TimeUnit.SECONDS);
    }
    void codex(){
        engine.setTestTransport((method,params)->{
            calls.add(obj("method",method,"params",new JSONObject(params.toString())));
            return switch(method){
                case "thread/start"->obj("thread",obj("id","remote-1"));
                case "thread/resume"->obj();
                case "turn/start"->obj("turn",obj("id","turn-"+calls.size()));
                case "turn/interrupt","turn/steer"->obj();
                default->throw new AssertionError(method);
            };
        });
    }
    List<JSONObject> turns(){synchronized(calls){List<JSONObject> out=new ArrayList<>();for(JSONObject c:calls)if(c.optString("method").equals("turn/start"))out.add(c.optJSONObject("params"));return out;}}
    JSONObject waitFor(Callable<Boolean> done)throws Exception{for(int i=0;i<200;i++){JSONObject state=call("state",obj());if(done.call())return state;Thread.sleep(25);}fail("Condition was not reached");return null;}
    static JSONObject agentMessage(JSONObject state,String agent){JSONArray messages=state.optJSONArray("messages");for(int i=messages.length()-1;i>=0;i--)if(agent.equals(messages.optJSONObject(i).optString("agent")))return messages.optJSONObject(i);return null;}

    @Test public void chatAgentHasNoToolsAndCannotEscalateItsLease()throws Exception{
        leases().put("one",obj("runId","one","roomId","one","mode","chat","projectKey",""));
        assertEquals(0,host("tools",obj("runId","one","roomId","one")).getJSONArray("tools").length());
        fails(()->host("tool",obj("runId","one","roomId","one","mode","write","projectKey","","name","mobile_create","arguments",obj("path","bad.txt","content","bad"))));
        fails(()->host("tool",obj("runId","one","roomId","one","name","mobile_read","arguments",obj("path","secret"))));
        leases().remove("one");
        fails(()->host("tools",obj("runId","one","roomId","one")));
    }
    @Test public void answeringAgentExcludesTerminalPermissionsAndUpdates()throws Exception{
        leases().put("one",obj("runId","one","roomId","one","mode","chat","projectKey",""));
        fails(()->call("terminal.run",obj("command","echo bad")));
        fails(()->call("permissions.set",obj("mode","danger-full-access")));
        assertFalse(engine.canInstallUpdate());
        leases().remove("one");assertTrue(engine.canInstallUpdate());
    }
    @Test public void removedRoomGithubAndProActionsAreRejected()throws Exception{
        for(String action:List.of("rooms.list","rooms.create","rooms.send","sync.status","sync.login.start","sync.apply","chat.pro.prepare","chat.pro.complete"))
            fails(()->call(action,obj()));
        fails(()->call("chat.send",obj("text","hello","consultPro",true)));
        assertFalse(dev.mobilecodex.app.core.ToolCatalog.all().toString().contains("mobile_consult_pro"));
    }
    @Test public void readOnlyCatalogExcludesMutationsAndCommand()throws Exception{
        Method m=Engine.class.getDeclaredMethod("roomTools",String.class,boolean.class);m.setAccessible(true);
        JSONArray tools=(JSONArray)m.invoke(engine,"read",true);
        Set<String> names=new HashSet<>();for(int i=0;i<tools.length();i++)names.add(tools.getJSONObject(i).getString("name"));
        assertTrue(names.contains("mobile_read"));assertTrue(names.contains("mobile_phone_screen"));assertFalse(names.contains("mobile_create"));assertFalse(names.contains("mobile_exec"));assertFalse(names.contains("mobile_phone_action"));
    }
    @Test public void agentApprovalWithoutTheAnsweringRunIsRefused()throws Exception{
        assertFalse(host("approve",obj("runId","stale","memberId","claude","title","mobile_create","detail","{}")).getBoolean("allow"));
    }
    @Test public void packagedAgentAssetsAccessibleButRuntimeScriptsNotWebExposed(){
        var assets=context.getAssets();
        assertEquals(200,MainActivity.packagedUiResponse(assets,android.net.Uri.parse("https://appassets.androidplatform.net/agents-ui.js")).getStatusCode());
        assertEquals(200,MainActivity.packagedUiResponse(assets,android.net.Uri.parse("https://appassets.androidplatform.net/agents.css")).getStatusCode());
        assertEquals(403,MainActivity.packagedUiResponse(assets,android.net.Uri.parse("https://appassets.androidplatform.net/rooms-ui.js")).getStatusCode());
        assertEquals(403,MainActivity.packagedUiResponse(assets,android.net.Uri.parse("https://appassets.androidplatform.net/rooms/provider-runtime.py")).getStatusCode());
    }
    @Test public void inviteValidatesAgentAndPermission()throws Exception{
        fails(()->call("chat.agents.set",obj("agents",array(obj("id","codex")))));
        fails(()->call("chat.agents.set",obj("agents",array(obj("id","claude","mode","allow-all")))));
        fails(()->call("chat.agents.set",obj("agents",new JSONArray())));
        assertEquals(0,call("state",obj()).getJSONArray("invited").length());
    }
    @Test public void draftInviteDispatchesConcurrentlyWithSharedContext()throws Exception{
        field("account",obj("type","chatgpt"));codex();
        fakeAgents();
        JSONObject draft=call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus","effort","high","mode","chat"))));
        assertEquals("claude",draft.getJSONArray("invited").getJSONObject(0).getString("id"));
        call("chat.send",obj("text","Hello","model","gpt-test","effort","medium"));JSONObject sent=call("state",obj());
        JSONObject turn=turns().get(0);
        JSONArray input=turn.getJSONArray("input");
        assertTrue(input.getJSONObject(0).getString("text").startsWith("[Group chat]"));
        assertTrue(input.getJSONObject(0).getString("text").contains("@claude (Claude)"));
        assertEquals("Hello",input.getJSONObject(1).getString("text"));
        assertEquals("Hello",sent.getJSONArray("messages").getJSONObject(0).getString("text"));
        assertTrue(sent.getBoolean("busy"));
        assertEquals("codex",sent.getJSONObject("agentRun").getString("current"));
        assertEquals(0,sent.getJSONObject("agentRun").getJSONArray("queue").length());
        assertEquals(2,sent.getJSONObject("agentRun").getJSONArray("active").length());
        assertEquals(1,launches().size());
        assertEquals(1,sent.getJSONArray("invited").length());

        // A provider failure leaves Codex running and finishes visibly.
        notify("item/completed",obj("threadId","remote-1","turnId",turn.optString("id"),"item",obj("type","agentMessage","id","codex-reply","text","Here is my opinion.")));
        notify("turn/completed",obj("threadId","remote-1","turn",obj("id","turn-2","status","completed")));
        agentEvent("claude", "error", obj("message", "CLI unavailable"));
        JSONObject[] last=new JSONObject[1];
        JSONObject done=waitFor(()->{JSONObject s=call("state",obj());JSONObject m=agentMessage(s,"claude");last[0]=s;return m!=null&&"error".equals(m.optString("status"))&&!s.getBoolean("busy");});
        JSONObject claude=agentMessage(done,"claude");
        assertEquals("Claude",claude.getString("agentName"));
        assertFalse(claude.optString("error").isBlank());
        assertTrue(done.isNull("agentRun"));
        assertTrue(leases().isEmpty());
    }
    @Test public void mentionOnlyAgentSkipsCodexWhichReadsItOnItsNextTurn()throws Exception{
        field("account",obj("type","chatgpt"));codex();
        call("chat.send",obj("text","start","model","gpt-test"));
        notify("turn/completed",obj("threadId","remote-1","turn",obj("id","turn-2","status","completed")));
        call("chat.agents.set",obj("agents",array(obj("id","gemini","model","g","mode","chat"))));
        int before=turns().size();
        call("chat.send",obj("text","@gemini only you answer this","model","gpt-test"));
        assertEquals(before,turns().size());
        waitFor(()->{JSONObject m=agentMessage(call("state",obj()),"gemini");return m!=null&&!"streaming".equals(m.optString("status"))&&!call("state",obj()).getBoolean("busy");});
        call("chat.send",obj("text","now everyone","model","gpt-test"));
        JSONObject next=turns().get(turns().size()-1);
        String context=next.getJSONArray("input").getJSONObject(0).getString("text");
        assertTrue(context.contains("[User] @gemini only you answer this"));
        assertFalse(context.contains("[User] start"));
        assertEquals("now everyone",next.getJSONArray("input").getJSONObject(1).getString("text"));
    }
    @Test public void stopEndsTheAnsweringOrderAndRemovedAgentLeavesTheGroup()throws Exception{
        fakeAgents();
        field("account",obj("type","chatgpt"));codex();
        call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus","mode","chat"),obj("id","gemini","model","g","mode","chat"))));
        call("chat.send",obj("text","Share your opinions","model","gpt-test"));JSONObject sent=call("state",obj());
        assertEquals(3,sent.getJSONObject("agentRun").getJSONArray("active").length());
        call("chat.stop",obj());
        JSONObject stopped=call("state",obj());
        assertTrue(stopped.isNull("agentRun"));
        assertEquals(2,agentCalls.stream().filter(c->c.optString("action").equals("agents.stop")).count());
        assertTrue(calls.stream().anyMatch(c->c.optString("method").equals("turn/interrupt")));
        notify("turn/completed",obj("threadId","remote-1","turn",obj("id","turn-2","status","interrupted")));
        assertNull(agentMessage(call("state",obj()),"claude"));

        call("chat.agents.set",obj("agents",array(obj("id","claude","enabled",false),obj("id","gemini","enabled",false))));
        call("chat.send",obj("text","alone","model","gpt-test"));JSONObject alone=call("state",obj());
        JSONArray input=turns().get(turns().size()-1).getJSONArray("input");
        assertEquals("alone",input.getJSONObject(0).getString("text"));
        assertTrue(alone.isNull("agentRun"));
        assertFalse(alone.getJSONArray("invited").getJSONObject(0).getBoolean("enabled"));
    }
    @Test public void retiredProBridgeIsDisabledOnlyWhenAnOldConfigDeclaresIt()throws Exception{
        // Codex 0.162 refuses to start on `-c mcp_servers.X.enabled=false` when X has no transport.
        File config=File.createTempFile("codex-config",".toml");
        try{
            dev.mobilecodex.app.core.Utf8Files.write(config.toPath(),"cli_auth_credentials_store = \"file\"\napproval_policy = \"on-request\"\n");
            assertFalse(Engine.retiredProBridgeConfigured(config));
            dev.mobilecodex.app.core.Utf8Files.write(config.toPath(),"model = \"x\"\n[mcp_servers.mobile_codex_pro]\ncommand = \"python3\"\n");
            assertTrue(Engine.retiredProBridgeConfigured(config));
            dev.mobilecodex.app.core.Utf8Files.write(config.toPath(),"mcp_servers.\"mobile_codex_pro\".command = \"python3\"\n");
            assertTrue(Engine.retiredProBridgeConfigured(config));
            dev.mobilecodex.app.core.Utf8Files.write(config.toPath(),"# mobile_codex_pro was removed\n");
            assertFalse(Engine.retiredProBridgeConfigured(config));
        }finally{config.delete();}
        assertFalse(Engine.retiredProBridgeConfigured(new File(context.getFilesDir(),"missing.toml")));
    }
    final List<JSONObject> agentCalls = Collections.synchronizedList(new ArrayList<>());
    void fakeAgents() {
        engine.setTestAgentTransport((action,args,reply)->{
            agentCalls.add(obj("action",action,"args",args));
            reply.complete(obj("ok",true),null);
        });
    }
    List<JSONObject> launches() {
        synchronized(agentCalls){return agentCalls.stream().filter(c->c.optString("action").equals("agents.run")).map(c->c.optJSONObject("args")).toList();}
    }
    JSONObject launch(String id) {
        List<JSONObject> list=launches();
        for(int i=list.size()-1;i>=0;i--)if(id.equals(list.get(i).optString("memberId")))return list.get(i);
        throw new AssertionError("No launch for "+id);
    }
    void event(JSONObject data)throws Exception{
        Method m=Engine.class.getDeclaredMethod("agentRunEvent",JSONObject.class);m.setAccessible(true);
        engine.io.submit(()->{m.invoke(engine,data);return null;}).get(5,TimeUnit.SECONDS);
    }
    void agentEvent(String id,String kind,JSONObject data)throws Exception{
        data.put("runId",launch(id).getString("runId")).put("kind",kind);event(data);
    }
    void ensembleChat(String text,String... leader)throws Exception{
        field("account",obj("type","chatgpt"));codex();fakeAgents();
        call("team.access.set",obj("enabled",true));
        call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus"),obj("id","gemini","model","g"))));
        call("chat.send",obj("text",text,"model","gpt-test","team",obj("mode","chat","budget",6,"leader",leader.length>0?leader[0]:null)));
    }
    @Test public void claudeIsDefaultMaker()throws Exception{checkMaker("claude","gemini");}
    @Test public void geminiCanLead()throws Exception{checkMaker("gemini","claude","gemini");}
    void checkMaker(String lead,String peer,String... choice)throws Exception{
        ensembleChat("Design a wrench blueprint",choice);
        assertEquals("readOnly",turns().get(0).getJSONObject("sandboxPolicy").getString("type"));
        assertEquals("read",launch(peer).getString("mode"));
        assertEquals(1,launches().size());
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","review","text","dimension check")));
        completeCodex("completed");
        agentEvent(peer,"final",obj("text","jaw note","sessionId","reviewer"));
        assertEquals("write",launch(lead).getString("mode"));
        String prompt=launch(lead).getString("prompt");
        assertTrue(prompt.contains("dimension check")&&prompt.contains("jaw note")&&prompt.contains("sole maker"));
        agentEvent(lead,"final",obj("text","Done","sessionId","maker"));
        JSONObject result=call("state",obj()).getJSONObject("teamPlan");
        assertEquals(lead,result.getString("leader"));
        assertFalse(result.getString("reportId").isBlank());
        call("chat.send",obj("text","@codex hi","model","gpt-test","team",obj("mode","chat","budget",6)));
        assertEquals("dangerFullAccess",turns().get(1).getJSONObject("sandboxPolicy").getString("type"));
        completeCodex("completed");
    }
    @Test public void blueprintHasOneMakerWhoReceivesBothReviews()throws Exception{
        ensembleChat("Design a simple wrench blueprint","codex");
        assertEquals(0,turns().size());
        assertEquals("read",launch("claude").getString("mode"));
        assertEquals("read",launch("gemini").getString("mode"));
        agentEvent("claude","final",obj("text","jaw note","sessionId","c"));
        assertEquals(0,turns().size());
        agentEvent("gemini","final",obj("text","width note","sessionId","g"));
        assertEquals(1,turns().size());
        String input=turns().get(0).getJSONArray("input").toString();
        assertTrue(input.contains("jaw note")&&input.contains("width note")&&input.contains("Design a simple wrench blueprint"));
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","result","text","Made one.")));
        completeCodex("completed");
        assertFalse(call("state",obj()).getBoolean("busy"));
        assertEquals(1,turns().size());
    }
    @Test public void mentionsCannotCallAnAlreadyScheduledTeammateAgain()throws Exception{
        ensembleChat("Hello gentlemen");
        assertEquals(1,turns().size());
        completeCodex("completed");
        agentEvent("claude","final",obj("text","Hi! Claude here, and @codex is with us too.","sessionId","c"));
        agentEvent("gemini","final",obj("text","@codex please respond","sessionId","g"));
        assertEquals(1,turns().size());
        assertFalse(call("state",obj()).getBoolean("busy"));
    }
    void managed(String mode)throws Exception{
        field("account",obj("type","chatgpt"));codex();fakeAgents();
        call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus"),obj("id","gemini","model","g"))));
        call("chat.send",obj("text","review @claude","model","gpt-test","team",obj("mode",mode,"code",true,"leader","codex")));
    }
    @Test public void claudeManagerKeepsSkillForCodexReview()throws Exception{
        field("account",obj("type","chatgpt"));codex();fakeAgents();
        call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus"))));
        call("chat.send",obj("text","Review this","model","gpt-test",
            "skills",array(obj("name","drawing","path","drawing/SKILL.md")),
            "team",obj("mode","manager","budget",4)));
        assertEquals(0,turns().size());
        agentEvent("claude","final",obj("text","Check the drawing","sessionId","manager"));
        String input=turns().get(0).getJSONArray("input").toString();
        assertTrue(input.contains("Check the drawing")&&input.contains("SKILL.md"));
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","result","text","All dimensions checked")));
        completeCodex("completed");
        assertTrue(launch("claude").getString("prompt").contains("All dimensions checked"));
        agentEvent("claude","final",obj("text","Verified","sessionId","manager"));
        assertEquals("completed",call("state",obj()).getJSONObject("teamPlan").getString("status"));
    }
    @Test public void managerWaitsForBothAndSynthesizesOnce()throws Exception{
        managed("manager");
        assertEquals(0, launches().size());
        assertTrue(turns().get(0).toString().contains("Code Mode"));
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","lead","text","Claude check sizes, Gemini check fit")));
        completeCodex("completed");
        assertEquals(2,launches().size());
        assertTrue(launch("claude").getString("prompt").contains("Claude check sizes"));
        agentEvent("gemini","final",obj("text","fit passes @all","sessionId","g"));
        assertEquals(1,turns().size());
        agentEvent("claude","final",obj("text","sizes pass","sessionId","c"));
        assertEquals(2,turns().size());
        String input=turns().get(1).getJSONArray("input").toString();
        assertTrue(input.contains("fit passes") && input.contains("sizes pass") && input.contains("Final report"));
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","report","text","Final findings")));
        completeCodex("completed");
        JSONObject end=call("state",obj()).getJSONObject("teamPlan");
        assertFalse(end.getString("reportId").isBlank());
        assertEquals(4,end.getInt("calls")); assertEquals("completed",end.getString("status"));
        assertEquals(2,launches().size());
    }
    @Test public void consensusIsBoundedEvenWhenEveryoneMentionsEveryone()throws Exception{
        managed("consensus");
        for(int round=0;round<2;round++){
            completeCodex("completed");
            agentEvent("claude","final",obj("text","@all","sessionId","c"));
            agentEvent("gemini","final",obj("text","@all","sessionId","g"));
        }
        completeCodex("completed");
        assertEquals(7,call("state",obj()).getJSONObject("teamPlan").getInt("calls"));
        // A terminal event with no report text must never surface an earlier draft as final.
        assertEquals("failed",call("state",obj()).getJSONObject("teamPlan").getString("status"));
        assertEquals(3,turns().size());assertEquals(4,launches().size());
    }
    @Test public void reviewFailureDoesNotClaimReport()throws Exception{
        managed("review");completeCodex("completed");
        agentEvent("claude","error",obj("message","offline"));
        agentEvent("gemini","final",obj("text","@codex","sessionId","g"));
        assertEquals("failed",call("state",obj()).getJSONObject("teamPlan").getString("status"));
        assertEquals(1,turns().size());
    }
    @Test public void chatLimitBoundsChainedCalls()throws Exception{
        beginGroup("@claude");
        for(int i=0;i<6;i++)agentEvent(i%2==0?"claude":"gemini","final",obj("text",i%2==0?"@gemini":"@claude","sessionId","s"));
        assertEquals(6,launches().size());
        assertEquals("limited",call("state",obj()).getJSONObject("teamPlan").getString("status"));
    }
    void beginGroup(String text)throws Exception{ beginGroup(text,6); }
    void beginGroup(String text,int limit)throws Exception{
        field("account",obj("type","chatgpt"));codex();fakeAgents();
        call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus"),obj("id","gemini","model","g"))));
        call("chat.send",obj("text",text,"model","gpt-test","team",obj("limit",limit)));
    }
    void completeCodex(String status)throws Exception{
        Field f=Engine.class.getDeclaredField("runningTurns");f.setAccessible(true);
        String id=((Map<String,String>)f.get(engine)).values().iterator().next();
        notify("turn/completed",obj("threadId","remote-1","turn",obj("id",id,"status",status)));
    }

    private JSONObject queued(String id,String text)throws Exception{
        JSONObject state=call("state",obj());
        return obj("queueId",id,"text",text,"model","gpt-test","expectedThreadId",state.getString("threadId"),"workspaceKey","");
    }
    @Test public void queuedMessagesRunInOrderAndDuplicateReceiptsNeverReplay()throws Exception{
        beginGroup("@claude initial");
        JSONObject first=queued("queue-first","@gemini first queued");
        JSONObject second=queued("queue-second","@claude second queued");
        call("chat.queue.add",first);
        call("chat.queue.add",first);
        call("chat.queue.add",second);
        assertEquals(2,call("state",obj()).getJSONArray("queuedMessages").length());
        assertEquals(1,launches().size());
        agentEvent("claude","final",obj("text","done","sessionId","c"));
        waitFor(()->launches().size()==2);
        assertEquals("gemini",launches().get(1).getString("memberId"));
        call("chat.queue.add",first);
        assertEquals(1,call("state",obj()).getJSONArray("queuedMessages").length());
        agentEvent("gemini","final",obj("text","done","sessionId","g"));
        waitFor(()->launches().size()==3);
        assertEquals("claude",launches().get(2).getString("memberId"));
        agentEvent("claude","final",obj("text","done","sessionId","c"));
        assertEquals(0,call("state",obj()).getJSONArray("queuedMessages").length());
        call("chat.queue.add",second);
        assertEquals(3,launches().size());
        assertEquals(0,call("state",obj()).getJSONArray("queuedMessages").length());
    }
    @Test public void queuePausesOnFailureAndRejectsStaleScopeOrAttachments()throws Exception{
        beginGroup("@claude initial");
        JSONObject request=queued("queue-failure","@gemini next");
        JSONObject stale=new JSONObject(request.toString()).put("expectedThreadId","other");
        fails(()->call("chat.queue.add",stale));
        JSONObject attachment=new JSONObject(request.toString()).put("attachments",array("file"));
        fails(()->call("chat.queue.add",attachment));
        call("chat.queue.add",request);
        agentEvent("claude","error",obj("message","CLI failed"));
        JSONObject paused=call("state",obj());
        assertFalse(paused.getBoolean("queueArmed"));
        assertEquals(1,paused.getJSONArray("queuedMessages").length());
        assertEquals(1,launches().size());
        call("chat.queue.run",obj("expectedThreadId",paused.getString("threadId"),"workspaceKey",""));
        waitFor(()->launches().size()==2);
        assertEquals("gemini",launches().get(1).getString("memberId"));
    }
    @Test public void explicitCodexSteeringPreservesPeerTurnsAndRecordsInvocations()throws Exception{
        beginGroup("question");
        JSONObject state=call("state",obj());
        assertEquals(3,state.getJSONObject("agentRun").getJSONObject("clocks").length());
        assertEquals(3,state.getJSONArray("invocations").length());
        JSONObject args=obj("text","@codex refine","expectedThreadId",state.getString("threadId"),
            "expectedTurnId",state.getString("turnId"),"workspaceKey","","keepPeers",true);
        fails(()->call("chat.steer",new JSONObject(args.toString()).put("text","@gemini refine")));
        call("chat.steer",args);
        assertEquals(3,call("state",obj()).getJSONObject("agentRun").getJSONArray("active").length());
        assertFalse(agentCalls.stream().anyMatch(c->"agents.stop".equals(c.optString("action"))));
        notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","steered-codex","text","done")));
        completeCodex("completed");
        agentEvent("claude","final",obj("text","done","sessionId","c"));
        agentEvent("gemini","final",obj("text","done","sessionId","g"));
        JSONArray rows=call("state",obj()).getJSONArray("invocations");
        assertEquals(3,rows.length());
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);assertEquals("completed",row.getString("status"));assertTrue(row.getLong("workMs")>=0);
        }
    }


    @Test public void forkCopiesOnlySelectedHistoryAndUsesFreshCodexSession()throws Exception{
        field("account",obj("type","chatgpt"));codex();
        call("chat.send",obj("text","first original question","model","gpt-test"));
        notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","fork-point","text","first original answer")));
        completeCodex("completed");
        call("chat.send",obj("text","later original question","model","gpt-test"));
        completeCodex("completed");
        JSONObject original=call("state",obj());String source=original.getString("threadId");int before=calls.size();
        fails(()->call("chat.fork",obj("id",source,"untilMessageId","missing","expectedThreadId",source,"workspaceKey","")));
        call("chat.fork",obj("id",source,"untilMessageId","fork-point","expectedThreadId",source,"workspaceKey",""));
        JSONObject fork=call("state",obj());String branch=fork.getString("threadId");
        assertNotEquals(source,branch);assertEquals(2,fork.getJSONArray("messages").length());
        assertEquals(before,calls.size());
        assertEquals(0,fork.getJSONArray("queuedMessages").length());
        assertEquals(0,fork.getJSONArray("invocations").length());
        engine.setTestTransport((method,params)->{
            calls.add(obj("method",method,"params",new JSONObject(params.toString())));
            return switch(method){
                case "thread/start"->obj("thread",obj("id","remote-fork"));
                case "thread/resume"->obj();
                case "turn/start"->obj("turn",obj("id","fork-turn"));
                default->throw new AssertionError(method);
            };
        });
        call("chat.send",obj("text","new fork question","model","gpt-test"));
        JSONObject turn=turns().get(turns().size()-1);
        assertEquals("remote-fork",turn.getString("threadId"));
        String input=turn.getJSONArray("input").toString();
        assertTrue(input.contains("first original answer"));assertTrue(input.contains("new fork question"));
        assertFalse(input.contains("later original question"));
        notify("turn/completed",obj("threadId","remote-fork","turn",obj("id","fork-turn","status","completed")));
        call("chat.resume",obj("id",source));assertEquals(3,call("state",obj()).getJSONArray("messages").length());
    }


    @Test public void localModelUsesRegisteredProfileAndCannotRunToolsOrAutomaticallyCallCodex()throws Exception{
        field("account",obj("type","chatgpt"));codex();fakeAgents();
        JSONObject saved=call("settings.local.add",obj("baseUrl","http://127.0.0.1:11434/v1","model","local-test"));
        String key=saved.getJSONArray("localModels").getJSONObject(0).getString("key");
        fails(()->call("chat.agents.set",obj("agents",array(obj("id","local","model",key,"mode","write")))));
        call("chat.agents.set",obj("agents",array(obj("id","local","model",key,"mode","chat"))));
        call("chat.send",obj("text","@local local question","model","gpt-test"));
        JSONObject run=launch("local");assertEquals("local",run.getString("provider"));
        assertEquals("local-test",run.getJSONObject("localProfile").getString("model"));
        assertTrue(run.getString("prompt").contains("local question"));
        assertTrue(leases().isEmpty());assertEquals(0,turns().size());
        agentEvent("local","final",obj("text","@codex this is just text","sessionId",""));
        assertEquals(0,turns().size());assertFalse(call("state",obj()).getBoolean("busy"));
        assertEquals("local",agentMessage(call("state",obj()),"local").getString("agent"));
    }

    @Test public void steeringStopsOtherParticipantsAndPendingFollowUps()throws Exception{
        beginGroup("question");
        agentEvent("gemini","final",obj("text","Opinion for reference @codex continue the review","sessionId","g"));
        JSONObject state=call("state",obj());
        assertEquals("codex",state.getJSONObject("agentRun").getJSONArray("queue").getString(0));
        call("chat.steer",obj("text","change direction","expectedThreadId",state.getString("threadId"),"expectedTurnId",state.getString("turnId"),"workspaceKey",""));
        assertTrue(call("state",obj()).isNull("agentRun"));
        assertTrue(leases().isEmpty());
        assertEquals(1,agentCalls.stream().filter(c->c.optString("action").equals("agents.stop")).count());
        assertFalse(calls.stream().anyMatch(c->c.optString("method").equals("turn/interrupt")));
        JSONObject steering=calls.stream().filter(c->c.optString("method").equals("turn/steer")).findFirst().get().getJSONObject("params");
        assertTrue(steering.getJSONArray("input").getJSONObject(0).getString("text").contains("Opinion for reference"));
        assertFalse(steering.getJSONArray("input").getJSONObject(0).getString("text").contains("[User] question"));
        completeCodex("completed");
        assertEquals(2,launches().size());
    }
    @Test public void inputCursorNativeSessionAndPolicySurviveAppRestart()throws Exception{
        beginGroup("@claude first question");
        agentEvent("claude","final",obj("text","first answer","sessionId","native-persisted"));
        call("chat.agents.set",obj("agents",array(obj("id","claude","approvalMode","auto-review"))));
        String local=call("state",obj()).getString("threadId");
        engine.io.shutdownNow();Field timer=Engine.class.getDeclaredField("approvalTimer");timer.setAccessible(true);
        ((ScheduledExecutorService)timer.get(engine)).shutdownNow();
        engine=new Engine(context);field("account",obj("type","chatgpt"));codex();fakeAgents();
        call("chat.resume",obj("id",local));
        assertEquals("auto-review",call("state",obj()).getJSONArray("invited").getJSONObject(0).getString("approvalMode"));
        call("chat.send",obj("text","@claude second question","model","gpt-test"));
        assertEquals("native-persisted",launch("claude").getString("nativeSession"));
        assertFalse(launch("claude").getString("prompt").contains("first question"));
        assertFalse(launch("claude").getString("prompt").contains("first answer"));
        assertTrue(launch("claude").getString("prompt").contains("second question"));
        call("chat.stop",obj());
    }
    @Test public void streamsAppearInArrivalOrderAndNextRoundIncludesAllPeers()throws Exception{
        beginGroup("first question");
        assertEquals(2,launches().size());
        assertEquals(1,call("state",obj()).getJSONArray("messages").length());
        assertTrue(launch("claude").getString("prompt").contains("first question"));
        assertTrue(launch("gemini").getString("prompt").contains("first question"));
        assertFalse(launch("claude").getString("prompt").contains("[[icon:"));
        agentEvent("gemini","delta",obj("text","Gemini goes first"));
        notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","c1","text","Codex opinion")));
        agentEvent("claude","delta",obj("text","Claude answers later"));
        agentEvent("claude","final",obj("text","Claude answers later","sessionId","claude-native"));
        completeCodex("completed");
        agentEvent("gemini","final",obj("text","Gemini goes first","sessionId","gemini-native"));
        JSONObject done=call("state",obj());JSONArray messages=done.getJSONArray("messages");
        assertEquals("gemini",messages.getJSONObject(1).getString("agent"));
        assertEquals("c1",messages.getJSONObject(2).getString("id"));
        assertEquals("claude",messages.getJSONObject(3).getString("agent"));
        assertEquals("user",messages.getJSONObject(1).getJSONArray("callers").getString(0));
        assertEquals("user",messages.getJSONObject(3).getJSONArray("callers").getString(0));
        assertTrue(messages.getJSONObject(1).getLong("workMs") >= 0);
        assertTrue(messages.getJSONObject(3).getLong("workMs") >= 0);
        assertFalse(done.getBoolean("busy"));assertTrue(leases().isEmpty());
        call("chat.send",obj("text","second question","model","gpt-test"));
        String claude=launch("claude").getString("prompt"),gemini=launch("gemini").getString("prompt");
        assertTrue(claude.contains("Gemini goes first"));assertTrue(claude.contains("Codex opinion"));assertFalse(claude.contains("Claude answers later"));
        assertTrue(gemini.contains("Claude answers later"));assertTrue(gemini.contains("Codex opinion"));assertFalse(gemini.contains("Gemini goes first"));
        assertFalse(claude.contains("first question"));assertTrue(claude.contains("second question"));
        assertEquals("claude-native",launch("claude").getString("nativeSession"));
        String codex=turns().get(1).getJSONArray("input").getJSONObject(0).getString("text");
        assertTrue(codex.contains("Claude answers later"));assertTrue(codex.contains("Gemini goes first"));assertFalse(codex.contains("Codex opinion"));
        call("chat.stop",obj());
    }
    @Test public void lastClaudeReplyCanRecallCodexAfterEveryoneHasAnswered()throws Exception{
        beginGroup("Please call each other and review this");
        notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","initial-codex","text","Codex initial opinion")));
        completeCodex("completed");
        agentEvent("gemini","final",obj("text","Gemini review result","sessionId","g-native"));
        agentEvent("claude","final",obj("text","Claude review result. @codex please check","sessionId","c-native"));
        assertEquals("A completed initial reply must not suppress a later explicit handoff",2,turns().size());
        String prompt=turns().get(1).getJSONArray("input").getJSONObject(0).getString("text");
        assertTrue(prompt.contains("Claude review result"));assertTrue(prompt.contains("Gemini review result"));
        assertFalse(prompt.contains("Codex initial opinion"));
        assertEquals("codex",call("state",obj()).getJSONObject("agentRun").getJSONArray("active").getString(0));
        completeCodex("completed");
        assertFalse(call("state",obj()).getBoolean("busy"));assertTrue(leases().isEmpty());
    }
    @Test public void recalledCodexWaitsForCurrentTurnAndCoalescesRequests()throws Exception{
        beginGroup("Everyone please review this",8);
        agentEvent("claude","final",obj("text","Claude opinion @codex @codex check","sessionId","c-native"));
        agentEvent("gemini","final",obj("text","Gemini opinion @codex check","sessionId","g-native"));
        assertEquals(1,turns().size());
        assertEquals(1,call("state",obj()).getJSONObject("agentRun").getJSONArray("queue").length());
        completeCodex("completed");
        assertEquals(2,turns().size());
        String prompt=turns().get(1).getJSONArray("input").getJSONObject(0).getString("text");
        assertTrue(prompt.contains("Claude opinion"));assertTrue(prompt.contains("Gemini opinion"));
        completeCodex("completed");
        assertEquals(2,turns().size());assertFalse(call("state",obj()).getBoolean("busy"));
    }
    @Test public void followUpsWaitForBatchAndAllowRepliesToEarlierParticipants()throws Exception{
        beginGroup("@claude @gemini opinions",8);
        assertEquals(0,turns().size());
        agentEvent("claude","final",obj("text","first opinion @codex check @claude self-call","sessionId","c-native"));
        assertEquals(0,turns().size());
        agentEvent("gemini","final",obj("text","second opinion @codex call again","sessionId","g-native"));
        assertEquals(1,turns().size());
        String prompt=turns().get(0).getJSONArray("input").getJSONObject(0).getString("text");
        assertTrue(prompt.contains("first opinion"));assertTrue(prompt.contains("second opinion"));
        notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","chain","text","@claude @gemini again")));
        completeCodex("completed");
        assertEquals(4,launches().size());
        assertEquals("c-native",launch("claude").getString("nativeSession"));
        assertTrue(launch("claude").getString("prompt").contains("@claude @gemini again"));
        assertTrue(launch("claude").getString("prompt").contains("second opinion"));
        assertFalse(launch("claude").getString("prompt").contains("first opinion"));
        agentEvent("claude","final",obj("text","@gemini review more","sessionId","c-native"));
        agentEvent("gemini","final",obj("text","@claude review more","sessionId","g-native"));
        assertEquals(6,launches().size());assertEquals(1,turns().size());
        agentEvent("claude","final",obj("text","Review completed","sessionId","c-native"));
        agentEvent("gemini","final",obj("text","Review completed","sessionId","g-native"));
        assertFalse(call("state",obj()).getBoolean("busy"));assertTrue(leases().isEmpty());
    }
    @Test public void newRepliesCanRepeatHandoffsButCompletedEventsCannot()throws Exception{
        beginGroup("Everyone please review this",8);
        notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","calls","text","@claude @gemini review")));
        completeCodex("completed");
        agentEvent("claude","final",obj("text","@gemini review","sessionId","c-native"));
        agentEvent("gemini","final",obj("text","@claude review","sessionId","g-native"));
        assertEquals(4,launches().size());
        String previous=launch("claude").getString("runId");
        agentEvent("claude","final",obj("text","@gemini review again","sessionId","c-native"));
        agentEvent("gemini","final",obj("text","@claude review again","sessionId","g-native"));
        assertEquals(6,launches().size());
        event(obj("runId",previous,"kind","final","text","@codex @gemini duplicate event","sessionId","c-native"));
        assertEquals(0,call("state",obj()).getJSONObject("agentRun").getJSONArray("queue").length());
        agentEvent("claude","final",obj("text","Done","sessionId","c-native"));
        agentEvent("gemini","final",obj("text","Done","sessionId","g-native"));
        assertEquals(6,launches().size());assertEquals(1,turns().size());
        assertFalse(call("state",obj()).getBoolean("busy"));
    }
    @Test public void collaborationContinuesBeyondFormerDepthAndTurnCaps()throws Exception{
        beginGroup("@claude start review",16);
        for(int round=0;round<5;round++){
            agentEvent("claude","final",obj("text","Claude result "+round+" @gemini @gemini review","sessionId","c-native"));
            assertTrue(launch("gemini").getString("prompt").contains("Claude result "+round));
            agentEvent("gemini","final",obj("text","Gemini result "+round+" @codex review","sessionId","g-native"));
            assertEquals(round+1,turns().size());
            assertTrue(turns().get(round).getJSONArray("input").getJSONObject(0).getString("text").contains("Gemini result "+round));
            notify("item/completed",obj("threadId","remote-1","item",obj("type","agentMessage","id","round-"+round,"text","Codex result "+round+" @claude re-review")));
            completeCodex("completed");
            assertEquals(3*(round+1)+1,turns().size()+launches().size());
            assertTrue(launch("claude").getString("prompt").contains("Codex result "+round));
            assertEquals("c-native",launch("claude").getString("nativeSession"));
        }
        agentEvent("claude","final",obj("text","Review completed","sessionId","c-native"));
        assertEquals(16,turns().size()+launches().size());
        assertFalse(call("state",obj()).getBoolean("busy"));assertTrue(leases().isEmpty());
    }
    @Test public void providerFailureAndLateCancelledEventsCannotStopOrChangePeers()throws Exception{
        beginGroup("question");
        String stale=launch("gemini").getString("runId");
        agentEvent("claude","error",obj("message","provider unavailable"));
        assertEquals(2,call("state",obj()).getJSONObject("agentRun").getJSONArray("active").length());
        completeCodex("failed");
        assertTrue(call("state",obj()).getBoolean("busy"));
        agentEvent("gemini","delta",obj("text","live answer"));
        call("chat.stop",obj());
        event(obj("runId",stale,"kind","final","text","late reply","sessionId","late"));
        JSONObject msg=agentMessage(call("state",obj()),"gemini");
        assertEquals("live answer",msg.getString("text"));assertEquals("interrupted",msg.getString("status"));
        assertTrue(leases().isEmpty());
    }
    CompletableFuture<JSONObject> requestHost(String action,JSONObject args)throws Exception{
        CompletableFuture<JSONObject> future=new CompletableFuture<>();
        Method m=Engine.class.getDeclaredMethod("roomHost",String.class,JSONObject.class,Engine.Reply.class);m.setAccessible(true);
        m.invoke(engine,"host."+action,args,(Engine.Reply)(r,e)->{if(e==null)future.complete(r);else future.completeExceptionally(e);});
        call("state",obj());return future;
    }
    JSONObject consent(String id)throws Exception{
        JSONObject launch=launch(id);
        return obj("runId",launch.getString("runId"),"sessionId",launch.getString("sessionId"),"memberId",id,"title","mobile_create","detail","{\"path\":\"x.txt\",\"content\":\"one\"}");
    }
    void writeLease(String id,String policy)throws Exception{
        // Isolate the host gate using an issued live turn; no external CLI is required.
        JSONObject lease=leases().get(launch(id).getString("runId"));lease.put("mode","write").put("approvalMode",policy);
    }
    @Test public void allAllowedStillSerializesProjectWritersAndRevokesQueuedWorkOnStop()throws Exception{
        beginGroup("task");writeLease("claude","allow-all");writeLease("gemini","allow-all");
        CompletableFuture<JSONObject> c=requestHost("approve",consent("claude")),g=requestHost("approve",consent("gemini"));
        assertFalse(c.isDone());assertFalse(g.isDone()); // Codex owns the project first.
        completeCodex("completed");
        assertTrue(c.get(2,TimeUnit.SECONDS).getBoolean("allow"));assertFalse(g.isDone());
        JSONObject lease=leases().get(launch("claude").getString("runId"));
        JSONObject wrong=obj("runId",lease.getString("runId"),"roomId",lease.getString("roomId"),"mode","write",
            "name","mobile_create","arguments",obj("path","different.txt","content","wrong"));
        fails(()->host("tool",wrong)); // An approved call cannot be changed.
        call("chat.stop",obj());assertFalse(g.get(2,TimeUnit.SECONDS).getBoolean("allow"));
        assertFalse(host("approve",consent("claude")).getBoolean("allow"));
    }
    @Test public void writerSlotTransfersAfterCompletionAndReadOnlyOverridesAllAllowed()throws Exception{
        beginGroup("@claude @gemini task");writeLease("claude","allow-all");writeLease("gemini","allow-all");
        assertTrue(host("approve",consent("claude")).getBoolean("allow"));
        CompletableFuture<JSONObject> pending=requestHost("approve",consent("gemini"));assertFalse(pending.isDone());
        agentEvent("claude","final",obj("text","finished","sessionId","c"));
        assertTrue(pending.get(2,TimeUnit.SECONDS).getBoolean("allow"));
        field("permissionMode","read-only");
        assertFalse(host("approve",consent("gemini")).getBoolean("allow"));
        call("chat.stop",obj());
    }
    @Test public void automaticPoliciesGrantOnlyTheExactCallOnce()throws Exception{
        for(String policy:List.of("allow-all","auto-review")){
            beginGroup("@claude task");writeLease("claude",policy);
            String name="agent-"+UUID.randomUUID()+".txt";
            JSONObject args=obj("path",name,"content","approved contents");
            JSONObject approval=consent("claude").put("detail",args.toString(2));
            JSONObject request=obj("runId",launch("claude").getString("runId"),"roomId",launch("claude").getString("sessionId"),
                "mode","write","projectKey","","name","mobile_create","arguments",args);
            File output=new File(new File(context.getFilesDir(),"workspace"),name);
            try{
                assertTrue(host("approve",approval).getBoolean("allow"));
                host("tool",request);
                assertEquals("approved contents",new String(java.nio.file.Files.readAllBytes(output.toPath()),java.nio.charset.StandardCharsets.UTF_8));
                fails(()->host("tool",request));
                assertEquals("approved contents",new String(java.nio.file.Files.readAllBytes(output.toPath()),java.nio.charset.StandardCharsets.UTF_8));
            }finally{output.delete();call("chat.stop",obj());}
        }
    }
    @Test public void manualApprovalIsDisplayedAndCanBeDeniedAndUnsupportedModesAreRejected()throws Exception{
        beginGroup("@claude @gemini task");writeLease("claude","ask");writeLease("gemini","auto-review");
        final List<Engine.Approval> prompts=new ArrayList<>();
        Engine.Ui observer=new Engine.Ui(){
            public void event(String name,JSONObject data){}
            public void approval(Engine.Approval approval){prompts.add(approval);}
        };
        engine.attach(observer);
        CompletableFuture<JSONObject> manual=requestHost("approve",consent("claude"));
        assertEquals(1,prompts.size());assertFalse(manual.isDone());
        prompts.get(0).decision.complete(false);
        assertFalse(manual.get(2,TimeUnit.SECONDS).getBoolean("allow"));
        // AGY cannot choose auto-review through the public settings boundary.
        call("chat.stop",obj());
        fails(()->call("chat.agents.set",obj("agents",array(obj("id","gemini","approvalMode","auto-review")))));
        JSONObject result=call("chat.agents.set",obj("agents",array(obj("id","claude","approvalMode","auto-review"))));
        assertEquals("auto-review",result.getJSONArray("invited").getJSONObject(0).getString("approvalMode"));
    }
    private JSONObject quotaProvider(String id,String model,double remaining)throws Exception{
        return obj("id",id,"state","ready","auth","signed_in","usageUpdatedAt",System.currentTimeMillis(),
            "models",array(obj("id",model)),"usage",array(obj("label","All models","limit","session","remainingPercent",remaining)));
    }
    private void setupQuotaGroup(double claude,double gemini)throws Exception{
        field("account",obj("type","chatgpt"));codex();fakeAgents();
        call("settings.delegation.save",obj("enabled",true,"threshold",10));
        field("agentProviders",array(quotaProvider("claude","opus",claude),quotaProvider("agy","g",gemini)));
        call("chat.agents.set",obj("agents",array(obj("id","claude","model","opus"),obj("id","gemini","model","g"))));
    }
    @Test public void quotaLowDelegatesBeforeLaunchingAndNeverChains()throws Exception{
        setupQuotaGroup(5,80);
        call("chat.send",obj("text","@claude check this","model","gpt-test"));
        assertEquals(1,launches().size());assertEquals("gemini",launches().get(0).getString("memberId"));
        assertTrue(launch("gemini").getString("prompt").contains("[Automatic handoff]"));
        assertEquals(0,turns().size());
        agentEvent("gemini","final",obj("text","@codex continue","sessionId","g"));
        assertEquals(1,launches().size());assertEquals(0,turns().size());
        JSONArray messages=call("state",obj()).getJSONArray("messages");
        boolean recorded=false;for(int i=0;i<messages.length();i++)if("quotaDelegation".equals(messages.getJSONObject(i).optString("kind")))recorded=true;
        assertTrue(recorded);
    }
    @Test public void quotaExhaustionOnlyHandsOffAfterConfirmedTermination()throws Exception{
        setupQuotaGroup(60,80);
        call("chat.send",obj("text","@claude review this","model","gpt-test"));
        assertEquals(1,launches().size());
        agentEvent("claude","error",obj("message","HTTP 429 usage limit","terminationConfirmed",true));
        assertEquals(2,launches().size());assertEquals("gemini",launches().get(1).getString("memberId"));
        agentEvent("gemini","error",obj("message","usage limit","terminationConfirmed",true));
        assertEquals(2,launches().size());assertEquals(0,turns().size());
    }
    @Test public void uncertainExitDoesNotReplayEvenOnQuotaError()throws Exception{
        setupQuotaGroup(60,80);
        call("chat.send",obj("text","@claude review this","model","gpt-test"));
        agentEvent("claude","error",obj("message","HTTP 429","terminationConfirmed",false));
        assertEquals(1,launches().size());assertEquals(0,turns().size());
    }
    @Test public void runningCodexWaitsForMatchingInterruptedTurnBeforeHandingOff()throws Exception{
        setupQuotaGroup(80,70);
        call("chat.send",obj("text","@codex investigate","model","gpt-test"));
        assertEquals(1,turns().size());assertEquals(0,launches().size());
        notify("account/rateLimits/updated",obj("rateLimits",obj("primary",obj("usedPercent",95))));
        assertTrue(calls.stream().anyMatch(c->"turn/interrupt".equals(c.optString("method"))));
        assertEquals(0,launches().size());
        completeCodex("interrupted");
        assertEquals(1,launches().size());assertEquals("claude",launches().get(0).getString("memberId"));
    }
    @Test public void quotaHandoffIsOffByDefaultAndDisabledForBroadcastRecipients()throws Exception{
        setupQuotaGroup(4,85);
        call("chat.send",obj("text","@claude @gemini both answer","model","gpt-test"));
        assertEquals(2,launches().size());
        assertEquals("claude",launches().get(0).getString("memberId"));
        assertEquals("gemini",launches().get(1).getString("memberId"));
        agentEvent("claude","final",obj("text","a","sessionId","c"));
        agentEvent("gemini","final",obj("text","b","sessionId","g"));
        call("settings.delegation.save",obj("enabled",false,"threshold",10));
        call("chat.send",obj("text","@claude explicit","model","gpt-test"));
        assertEquals("claude",launches().get(2).getString("memberId"));
    }

    @Test public void autoUsesOnlySelectedEligibleProviderAndScopesMemory()throws Exception{
        setupQuotaGroup(80,80);
        call("ensemble.notes",obj("action","edit","scope","claude","text","Private project detail"));
        JSONObject team=obj("mode","auto","budget",2,"ceiling",85,"fallback",false,"weights",obj("claude",60,"codex",20,"gemini",20));
        call("chat.send",obj("text","Check this","model","gpt-test","team",team));
        assertTrue(launch("claude").getString("prompt").contains("Private project detail"));
        assertEquals(1,launches().size());assertTrue(turns().isEmpty());
        agentEvent("claude","final",obj("text","Done @all","sessionId","c"));
        assertEquals(1,launches().size());assertTrue(turns().isEmpty());
        call("chat.send",obj("text","@gemini Have another look","model","gpt-test","team",team));
        assertFalse(launch("gemini").getString("prompt").contains("Private project detail"));
        agentEvent("gemini","final",obj("text","Reviewed","sessionId","g"));
        assertEquals("completed",call("state",obj()).getJSONObject("teamPlan").getString("status"));
    }
    @Test public void freshQuotaPreventsLaunchAndZeroWeightDoesNotReceiveWork()throws Exception{
        setupQuotaGroup(10,75);
        JSONObject team=obj("mode","auto","budget",2,"ceiling",85,"fallback",false,"weights",obj("claude",80,"codex",0,"gemini",20));
        call("chat.send",obj("text","Check","model","gpt-test","team",team));
        assertEquals("gemini",launches().get(0).getString("memberId"));
        agentEvent("gemini","final",obj("text","Done","sessionId","g"));
        call("chat.send",obj("text","@claude test","model","gpt-test","team",team));
        assertEquals(1,launches().size());assertTrue(turns().isEmpty());
        assertEquals("limited",call("state",obj()).getJSONObject("teamPlan").getString("status"));
    }
    @Test public void gateHoldsAndRedirectsThenRequiresUnanimity()throws Exception{
        managed("gate");
        call("ensemble.agent",obj("id","claude","paused",true));
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","lead","text","Draft")));
        completeCodex("completed");
        assertEquals(1,launches().size());
        agentEvent("gemini","final",obj("text","FAIL\nMissing length","sessionId","g"));
        call("ensemble.agent",obj("id","claude","text","Verify the width"));
        call("ensemble.agent",obj("id","claude","paused",false));
        assertTrue(launch("claude").getString("prompt").contains("Verify the width"));
        agentEvent("claude","final",obj("text","PASS\nWidth OK","sessionId","c"));
        assertFalse(launch("claude").getString("prompt").contains("Missing length"));
        assertEquals("failed",call("state",obj()).getJSONObject("teamPlan").getString("status"));
        assertEquals(1,turns().size());
    }
    @Test public void boardCompletesOneQueuedCardInItsOwnChat()throws Exception{
        setupQuotaGroup(80,80);
        JSONObject team=obj("mode","chat","budget",2,"ceiling",85,"fallback",false);
        call("chat.send",obj("text","@claude ready","model","gpt-test","team",team));
        agentEvent("claude","final",obj("text","OK","sessionId","c"));
        call("ensemble.tasks",obj("action","add","text","@gemini scheduled","team",team,"arm",true,"model","gpt-test"));
        Method tick=Engine.class.getDeclaredMethod("tickBoard");tick.setAccessible(true);
        engine.io.submit(()->{tick.invoke(engine);return null;}).get(5,TimeUnit.SECONDS);
        assertEquals(2,launches().size());
        agentEvent("gemini","final",obj("text","Scheduled reply","sessionId","g"));
        JSONObject board=call("ensemble.tasks",obj("action","list"));
        assertEquals(1,board.getInt("used"));
        JSONObject task=board.getJSONArray("rows").getJSONObject(0);
        assertEquals("completed",task.getString("status"));assertFalse(task.getString("checkpoint").isEmpty());
        call("ensemble.tasks",obj("action","cap","value",1));
        call("ensemble.tasks",obj("action","add","text","@gemini wait","team",team,"arm",true,"model","gpt-test"));
        engine.io.submit(()->{tick.invoke(engine);return null;}).get(5,TimeUnit.SECONDS);
        assertEquals(2,launches().size());
        JSONObject waiting=call("ensemble.tasks",obj("action","list")).getJSONArray("rows").getJSONObject(1);
        assertTrue(waiting.getLong("due")>System.currentTimeMillis());
        assertTrue(waiting.getString("note").contains("Daily task budget"));
    }
    @Test public void soloBudgetedCodexCompletesAndPersistsSettings()throws Exception{
        field("account",obj("type","chatgpt"));codex();
        call("chat.send",obj("text","solo","model","gpt-test","team",obj("mode","chat","budget",2)));
        assertEquals(1,turns().size());
        notify("item/completed",obj("threadId","remote-1","turnId",call("state",obj()).getString("turnId"),
            "item",obj("type","agentMessage","id","lead","text","Solo response")));
        completeCodex("completed");
        JSONObject state=call("state",obj());
        assertEquals(2,state.getJSONObject("teamSettings").getInt("budget"));
        assertEquals("completed",state.getJSONObject("teamPlan").getString("status"));
    }
}
