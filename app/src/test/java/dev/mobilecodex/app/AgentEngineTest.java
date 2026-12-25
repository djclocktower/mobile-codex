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
    @Before public void setup(){
        context=RuntimeEnvironment.getApplication();
        new File(context.getFilesDir(),"sessions.json").delete();
        context.getSharedPreferences("projects",0).edit().clear().commit();
        context.getSharedPreferences("workspace",0).edit().clear().commit();
        context.getSharedPreferences("settings",0).edit().clear().putBoolean("fullTeamAccess",false).commit();
        context.getSharedPreferences("provider-defaults-v1",0).edit().clear().commit();
        engine=new Engine(context);engine.setTestTransport((m,p)->{throw new AssertionError("Unexpected RPC: "+m);});
    }
    @After public void teardown() throws Exception {
        engine.io.shutdownNow();Field f=Engine.class.getDeclaredField("timer");f.setAccessible(true);((ScheduledExecutorService)f.get(engine)).shutdownNow();
        new File(context.getFilesDir(),"sessions.json").delete();
    }
    JSONObject host(String method,JSONObject args)throws Exception{
        CompletableFuture<JSONObject> f=new CompletableFuture<>();Method m=Engine.class.getDeclaredMethod("roomHost",String.class,JSONObject.class,Engine.Reply.class);m.setAccessible(true);
        m.invoke(engine,"host."+method,args,(Engine.Reply)(r,e)->{if(e==null)f.complete(r);else f.completeExceptionally(e);});return f.get(5,TimeUnit.SECONDS);
    }
    JSONObject call(String action,JSONObject args)throws Exception{CompletableFuture<JSONObject> f=new CompletableFuture<>();engine.handle(action,args,(r,e)->{if(e==null)f.complete(r);else f.completeExceptionally(e);});return f.get(5,TimeUnit.SECONDS);}
    void fails(Callable<?> action)throws Exception{try{action.call();fail("Operation should fail closed");}catch(ExecutionException expected){assertNotNull(expected.getCause());}}
    Object value(String name)throws Exception{Field f=Engine.class.getDeclaredField(name);f.setAccessible(true);return f.get(engine);}
    @SuppressWarnings("unchecked") Map<String,JSONObject> leases()throws Exception{Field f=Engine.class.getDeclaredField("roomLeases");f.setAccessible(true);return (Map<String,JSONObject>)f.get(engine);}
    @Test public void fullAccessIsDefaultAndRestoresRegularSettings() throws Exception {
        context.getSharedPreferences("settings",0).edit().remove("fullTeamAccess").commit();
        Method reload=Engine.class.getDeclaredMethod("loadTeamAccess");
        reload.setAccessible(true);reload.invoke(engine);
        JSONObject view=call("state",obj());
        assertTrue(view.getBoolean("fullTeamAccess"));
        assertEquals("danger-full-access",value("permissionMode"));
        assertEquals("allow-all",view.getString("approvalMode"));
        view=call("team.access.set",obj("enabled",false));
        assertFalse(view.getBoolean("fullTeamAccess"));
        assertEquals("workspace-write",value("permissionMode"));
        assertEquals("ask",view.getString("approvalMode"));
        reload.invoke(engine);
        assertFalse(call("state",obj()).getBoolean("fullTeamAccess"));
    }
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
    @Test public void runtimeScriptsAreNotWebExposed(){
        var assets=context.getAssets();
        assertEquals(403,MainActivity.packagedUiResponse(assets,android.net.Uri.parse("https://appassets.androidplatform.net/rooms-ui.js")).getStatusCode());
        assertEquals(403,MainActivity.packagedUiResponse(assets,android.net.Uri.parse("https://appassets.androidplatform.net/rooms/provider-runtime.py")).getStatusCode());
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
}
