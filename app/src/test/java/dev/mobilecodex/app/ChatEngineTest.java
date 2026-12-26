package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;
import android.app.Application;
import android.content.Context;
import dev.mobilecodex.app.core.*;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/** Chats with one or more agents through the actions of the screen: sending, streaming, asking, queueing, stopping, undoing. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=29, application=Application.class)
public class ChatEngineTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private final List<JSONObject> calls = new CopyOnWriteArrayList<>(), agents = new CopyOnWriteArrayList<>(), events = new CopyOnWriteArrayList<>();
    private File project;
    private Engine engine;

    @Before public void setUp() throws Exception {
        SavedChats.clear(context);
        context.getSharedPreferences("projects", 0).edit().clear().commit(); context.getSharedPreferences("chat", 0).edit().clear().commit();
        context.getSharedPreferences("settings", 0).edit().clear().commit(); context.getSharedPreferences("commitScripts", 0).edit().clear().commit();
        project = new File(context.getFilesDir(), "workspace");
        delete(project); project.mkdirs(); delete(new File(context.getFilesDir(), "checkpoints"));
        start();
    }
    @After public void tearDown() { stop(); }
    private void start() throws Exception {
        engine = new Engine(context, "pc", "1.2.3");
        // Commands run with this machine's Python and Git instead of those packaged for the phone.
        set("devTools", new DevTools(context) { @Override void configure(ProcessBuilder builder, File codexHome, File aliases) { builder.environment().put("MC_PYTHON", "python3"); } @Override File git() { return new File("/usr/bin/git"); } });
        engine.setTestTransport((method, params) -> { throw new AssertionError("Codex must not be used: " + method); });
        engine.setTestAgentTransport((action, args, reply) -> { agents.add(obj("action", action, "args", copy(args))); reply.complete(obj("ok", true), null); });
        set("agentProviders", array(obj("id", "claude", "state", "ready", "auth", "signed_in"), obj("id", "agy", "state", "ready", "auth", "signed_in")));
        engine.attach(new Engine.Ui() { @Override public void event(String name, JSONObject data) { events.add(obj("name", name, "data", copy(data))); } });
        idle();
    }
    /** Once more, now that there is a Git to do it with. */
    private void recover() throws Exception { engine.io.submit(() -> { engine.rewind.recover(new java.util.ArrayList<>(engine.store.rows())); engine.rewind.tidy(); }).get(10, TimeUnit.SECONDS); }
    private void stop() { engine.io.shutdownNow(); engine.timer.shutdownNow(); }
    private void codex() throws Exception {
        set("account", obj("type", "chatgpt"));
        engine.setTestTransport((method, params) -> {
            calls.add(obj("method", method, "params", copy(params)));
            return switch (method) {
                case "thread/start" -> obj("thread", obj("id", "remote-" + count("thread/start")));
                case "turn/start" -> obj("turn", obj("id", "turn-" + count("turn/start")));
                default -> obj();
            };
        });
    }

    // ---- Harness

    private static void delete(File file) { File[] children = Files.isSymbolicLink(file.toPath()) ? null : file.listFiles(); if (children != null) for (File child : children) delete(child); file.delete(); }
    private void set(String name, Object value) throws Exception { Field field = Engine.class.getDeclaredField(name); field.setAccessible(true); field.set(engine, value); }
    private Object call(String method, Class<?>[] types, Object... args) throws Exception {
        Method found = Engine.class.getDeclaredMethod(method, types); found.setAccessible(true);
        return engine.io.submit(() -> found.invoke(engine, args)).get(10, TimeUnit.SECONDS);
    }
    private CompletableFuture<JSONObject> ask(String action, JSONObject args) {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.handle(action, args, (value, error) -> { if (error == null) result.complete(value); else result.completeExceptionally(error); });
        return result;
    }
    private JSONObject act(String action, JSONObject args) throws Exception { return ask(action, args).get(10, TimeUnit.SECONDS); }
    private String refused(String action, JSONObject args) throws Exception {
        try { act(action, args); } catch (ExecutionException expected) { return expected.getCause().getMessage(); }
        throw new AssertionError(action + " must be refused");
    }
    private void idle() throws Exception { engine.io.submit(() -> {}).get(10, TimeUnit.SECONDS); }
    private interface Check { boolean ok() throws Exception; }
    private void until(Check done) throws Exception { for (int i = 0; i < 400; i++) { idle(); if (done.ok()) return; Thread.sleep(20); } fail("Not reached in time: " + thread()); }
    private JSONObject state() throws Exception { return act("state", obj()); }
    private JSONObject thread() throws Exception { return state().optJSONObject("thread"); }
    private JSONObject message(int fromEnd) throws Exception { JSONArray all = thread().getJSONArray("messages"); return all.getJSONObject(all.length() - 1 - fromEnd); }
    private JSONObject part(int at) throws Exception { return message(0).getJSONArray("parts").getJSONObject(at); }
    private String send(String text, Object... more) throws Exception {
        JSONObject args = obj(more); put(args, "text", text); if (!args.has("threadId")) put(args, "threadId", state().getString("threadId"));
        return act("chat.send", args).getString("threadId");
    }
    private int runs() { return (int) agents.stream().filter(row -> row.optString("action").equals("agents.run")).count(); }
    private JSONObject run() { return agents.stream().filter(row -> row.optString("action").equals("agents.run")).reduce((a, b) -> b).orElseThrow().optJSONObject("args"); }
    private void launched(int count) throws Exception { until(() -> runs() == count); }
    private int count(String method) { return (int) calls.stream().filter(row -> row.optString("method").equals(method)).count(); }
    private JSONObject last(String method) { return calls.stream().filter(row -> row.optString("method").equals(method)).reduce((a, b) -> b).orElseThrow().optJSONObject("params"); }
    private void agent(String kind, Object... fields) throws Exception { JSONObject data = obj(fields); put(data, "kind", kind); put(data, "runId", run().getString("runId")); engine.io.submit(() -> engine.turns.event(data)).get(10, TimeUnit.SECONDS); }
    private void notify(String method, Object... fields) throws Exception { call("onNotification", new Class<?>[]{String.class, JSONObject.class}, method, obj(fields)); }
    private void item(String method, JSONObject item) throws Exception { notify(method, "threadId", "remote-1", "turnId", "turn-" + count("turn/start"), "item", item); }
    private CompletableFuture<JSONObject> host(String method, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        put(args, "runId", run().getString("runId")); put(args, "roomId", run().getString("sessionId"));
        Method found = Engine.class.getDeclaredMethod("roomHost", String.class, JSONObject.class, Engine.Reply.class); found.setAccessible(true);
        found.invoke(engine, method, args, (Engine.Reply) (value, error) -> { if (error == null) result.complete(value); else result.completeExceptionally(error); });
        return result;
    }
    private CompletableFuture<JSONObject> permission(String tool, JSONObject args, String call) throws Exception { return host("host.approve", obj("title", tool, "detail", args.toString(), "callId", call)); }
    private CompletableFuture<JSONObject> tool(String tool, JSONObject args, String call) throws Exception { return host("host.tool", obj("name", tool, "arguments", args, "callId", call)); }
    private JSONObject approval() throws Exception { until(() -> state().getJSONArray("approvals").length() > 0); return state().getJSONArray("approvals").getJSONObject(0); }
    private void write(String path, String text) throws Exception { File file = new File(project, path); file.getParentFile().mkdirs(); Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8)); }
    private String read(String path) throws Exception { return new String(Files.readAllBytes(new File(project, path).toPath()), StandardCharsets.UTF_8); }
    private String saved() throws Exception { return SavedChats.read(context).toString(); }

    /** Codex takes these from whoever opens a conversation first, which is not always a turn. */
    @Test public void aTeamsCodexChatKeepsItsSettingsHoweverItIsOpened() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex", "claude"), "lead", "codex"));
        send("Hello", "threadId", "", "to", array("codex")); until(() -> count("turn/start") == 1);
        JSONObject began = last("thread/start").getJSONObject("config");
        assertEquals(120_000, began.getInt("model_auto_compact_token_limit")); assertFalse(began.getBoolean("features.multi_agent")); assertFalse("no turns of its own", began.getBoolean("features.goals"));
        call("resumeRemote", new Class<?>[0]);
        assertEquals(began.toString(), last("thread/resume").getJSONObject("config").toString());
        File config = new File(engine.processHomeForTest(), "config.toml"); config.getParentFile().mkdirs();
        Files.write(config.toPath(), "model_auto_compact_token_limit = 200000\n".getBytes(StandardCharsets.UTF_8));
        try { assertFalse("the user's own setting counts", engine.codexConfig(false).has("model_auto_compact_token_limit")); } finally { config.delete(); }
    }

    // ---- One agent, no Codex

    @Test public void aChatWithOnlyClaudeStreamsItsAnswerAndSurvivesARestart() throws Exception {
        act("chat.setup", obj("members", array("claude")));
        JSONObject empty = state();
        assertTrue(empty.isNull("thread")); assertTrue(empty.isNull("project")); assertEquals("pc", empty.getString("platform")); assertEquals("1.2.3", empty.getString("version"));
        assertEquals("[\"claude\"]", empty.getJSONObject("draft").getJSONArray("members").toString()); assertEquals("ask", empty.getJSONObject("draft").getString("access"));
        String id = send("Fix the tests\nplease", "threadId", ""); launched(1);
        assertEquals("Fix the tests", thread().getString("title")); assertTrue(thread().getBoolean("working")); assertEquals("streaming", message(0).getString("status"));
        assertTrue(run().getString("prompt").endsWith("Fix the tests\nplease")); assertEquals("ask", run().getString("approvalMode")); assertEquals("write", run().getString("mode"));
        agent("session", "id", "native-1"); agent("thinking", "text", "Let me "); agent("thinking", "text", "look.");
        agent("step", "step", obj("id", "web1", "kind", "web", "title", "junit docs", "state", "running"));
        agent("step", "update", true, "step", obj("id", "unknown", "state", "done"));
        agent("step", "update", true, "step", obj("id", "web1", "state", "done"));
        agent("delta", "text", "All "); agent("delta", "text", "green."); agent("final", "text", "All green.", "sessionId", "native-1");
        JSONObject answer = message(0);
        assertEquals("complete", answer.getString("status")); assertEquals("claude", answer.getString("agent")); assertEquals("All green.", answer.getString("text")); assertTrue(answer.getLong("endedAt") > 0);
        assertEquals(3, answer.getJSONArray("parts").length()); assertEquals("Let me look.", part(0).getString("text")); assertEquals("junit docs", part(1).getString("title")); assertEquals("done", part(1).getString("state"));
        assertEquals("idle", state().getJSONArray("threads").getJSONObject(0).getString("status"));
        stop(); start(); act("chat.open", obj("id", id));
        assertEquals("All green.", message(0).getString("text")); assertEquals(3, message(0).getJSONArray("parts").length());
        send("Thanks"); launched(2);
        assertEquals("native-1", run().getString("nativeSession")); assertEquals("a session that remembers gets only the new message", "Thanks", run().getString("prompt"));
    }
    @Test public void everyNewKindOfPartIsPublishedBeforeItsDeltas() throws Exception {
        act("chat.setup", obj("members", array("gemini"))); send("Hi", "threadId", ""); launched(1); events.clear();
        agent("thinking", "text", "Hm"); agent("thinking", "text", "m."); agent("delta", "text", "Yes"); agent("delta", "text", "!");
        until(() -> events.stream().filter(row -> row.optString("name").equals("message.delta")).count() >= 1); Thread.sleep(100); idle();
        String thinking = part(0).getString("id"), text = part(1).getString("id"); Set<String> known = new HashSet<>(); String shown = "";
        for (JSONObject event : events) {
            JSONObject data = event.getJSONObject("data");
            if (event.getString("name").equals("state") && !data.isNull("thread")) {
                JSONArray parts = data.getJSONObject("thread").getJSONArray("messages").getJSONObject(1).optJSONArray("parts");
                for (int i = 0; parts != null && i < parts.length(); i++) { known.add(parts.getJSONObject(i).getString("id")); if (parts.getJSONObject(i).getString("id").equals(text)) shown = parts.getJSONObject(i).getString("text"); }
            } else if (event.getString("name").equals("message.delta")) {
                assertTrue(known.contains(data.getString("partId")) || data.getString("partId").equals(text));
                if (data.getString("partId").equals(text)) shown += data.getString("delta");
            }
        }
        assertTrue(known.contains(thinking)); assertEquals("snapshots and deltas together give each word once", "Yes!", shown);
    }
    @Test public void aForgottenSessionStartsOverWithTheWholeStory() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("My name is Ada", "threadId", ""); launched(1); agent("final", "text", "Hello Ada", "sessionId", "old");
        send("What is my name?"); launched(2); assertEquals("old", run().getString("nativeSession"));
        agent("error", "message", "No conversation found with session ID: old"); launched(3);
        assertEquals("", run().getString("nativeSession")); assertTrue(run().getString("prompt").contains("My name is Ada")); assertTrue(run().getString("prompt").contains("Hello Ada"));
        agent("error", "message", "No conversation found with session ID: old");
        assertEquals("error", message(0).getString("status")); assertEquals(3, runs());
    }
    @Test public void aLimitIsExplainedOnTheMessageAndAnotherAgentContinues() throws Exception {
        act("chat.setup", obj("members", array("claude"))); write("a.txt", "one\n"); send("Change a.txt", "threadId", ""); launched(1);
        agent("delta", "text", "I will change it.");
        CompletableFuture<JSONObject> asked = permission("mobile_exec", obj("command", "echo two > a.txt"), "c1");
        assertFalse(asked.isDone()); approval(); act("chat.setup", obj("access", "full"));
        assertTrue(asked.get(10, TimeUnit.SECONDS).getBoolean("allow")); tool("mobile_exec", obj("command", "echo two > a.txt"), "c1").get(20, TimeUnit.SECONDS);
        long reset = System.currentTimeMillis() + 3_600_000;
        agent("error", "message", "You've hit your limit", "resetsAt", reset);
        JSONObject failed = message(0);
        assertEquals("error", failed.getString("status")); assertTrue(failed.getString("error"), failed.getString("error").startsWith("Claude has reached its limit. It resets at "));
        assertFalse("the error is on the message, not in a second place", events.stream().anyMatch(row -> row.optString("name").equals("error")));
        send("Continue", "to", array("gemini")); launched(2);
        assertEquals("agy", run().getString("provider")); String prompt = run().getString("prompt");
        assertTrue(prompt, prompt.contains("Change a.txt") && prompt.contains("echo two > a.txt") && prompt.contains("I will change it.") && prompt.endsWith("Continue"));
        assertEquals("[\"gemini\"]", message(1).getJSONArray("to").toString()); assertEquals("gemini", message(0).getString("agent"));
    }

    // ---- Queue, now, stop

    @Test public void messagesWaitInOrderAndKeepTheirFiles() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("First", "threadId", ""); launched(1);
        String file = engine.attachments.store(new ByteArrayInputStream("the notes".getBytes(StandardCharsets.UTF_8)), "notes.txt", "text/plain").getString("id");
        send("Second", "attachments", array(file)); send("Third"); send("Fourth");
        JSONArray queued = thread().getJSONArray("queued"); assertEquals(3, queued.length());
        JSONObject meta = queued.getJSONObject(0).getJSONArray("attachments").getJSONObject(0);
        assertEquals("notes.txt", meta.getString("name")); assertEquals(9, meta.getInt("size")); assertFalse(meta.getBoolean("image")); assertFalse(meta.has("path"));
        act("chat.unqueue", obj("id", queued.getJSONObject(1).getString("id")));
        assertTrue(refused("chat.unqueue", obj("id", queued.getJSONObject(1).getString("id"))).contains("already sent"));
        agent("final", "text", "One", "sessionId", "n"); launched(2);
        assertTrue(run().getString("prompt").contains("the notes")); assertEquals("Second", message(1).getString("text")); assertEquals(1, message(1).getJSONArray("attachments").length());
        agent("error", "message", "boom");
        Thread.sleep(100); idle(); assertEquals("a failure leaves the rest waiting", 2, runs()); assertEquals("Fourth", thread().getJSONArray("queued").getJSONObject(0).getString("text"));
        send("Go on"); launched(3); agent("final", "text", "Done", "sessionId", "n"); launched(4); assertEquals("Fourth", message(1).getString("text")); assertEquals(0, thread().getJSONArray("queued").length());
    }
    @Test public void nowInterruptsAnAgentThatCannotBeSteered() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("Long work", "threadId", ""); launched(1); agent("delta", "text", "Working"); String first = run().getString("runId");
        send("Use tabs", "now", true); launched(2);
        assertEquals("agents.stop", agents.get(agents.size() - 2).getString("action")); assertEquals(first, agents.get(agents.size() - 2).getJSONObject("args").getString("runId"));
        assertEquals("interrupted", message(2).getString("status")); assertEquals("Working", message(2).getString("text")); assertEquals("Use tabs", message(1).getString("text"));
        assertTrue(run().getString("prompt").contains("Use tabs"));
    }
    @Test public void nowSteersCodexInsideItsTurn() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"))); send("Build it", "threadId", ""); until(() -> count("turn/start") == 1);
        item("item/started", obj("id", "c1", "type", "commandExecution", "command", "npm test", "status", "inProgress"));
        send("Skip the tests", "now", true);
        assertEquals("turn-1", last("turn/steer").getString("expectedTurnId")); assertEquals(1, count("turn/start"));
        item("item/completed", obj("id", "c1", "type", "commandExecution", "command", "npm test", "status", "completed", "exitCode", 0, "aggregatedOutput", "ok"));
        item("item/completed", obj("id", "m1", "type", "agentMessage", "text", "Skipped them."));
        notify("turn/completed", "threadId", "remote-1", "turn", obj("id", "turn-1", "status", "completed"));
        JSONArray messages = thread().getJSONArray("messages"); assertEquals(4, messages.length());
        assertEquals("the step ends where it began", "done", messages.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("state"));
        assertEquals("Skip the tests", messages.getJSONObject(2).getString("text")); assertEquals("Skipped them.", messages.getJSONObject(3).getString("text")); assertFalse(thread().getBoolean("working"));
    }
    @Test public void theLateEndOfAStoppedCodexTurnLeavesTheNextOneAlone() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"))); String id = send("Build it", "threadId", ""); until(() -> count("turn/start") == 1);
        Method notified = Engine.class.getDeclaredMethod("onNotification", String.class, JSONObject.class); notified.setAccessible(true);
        // All at once, so that the next turn is still waiting for its snapshot.
        engine.io.submit(() -> {
            engine.turns.stop(id); engine.turns.send(obj("threadId", id, "text", "Do that instead"));
            return notified.invoke(engine, "turn/completed", obj("threadId", "remote-1", "turn", obj("id", "turn-1", "status", "interrupted")));
        }).get(10, TimeUnit.SECONDS);
        until(() -> count("turn/start") == 2); assertEquals("streaming", message(0).getString("status"));
        item("item/completed", obj("id", "m1", "type", "agentMessage", "text", "Done.")); notify("turn/completed", "threadId", "remote-1", "turn", obj("id", "turn-2", "status", "completed"));
        assertEquals("complete", message(0).getString("status")); assertEquals("Done.", message(0).getString("text"));
    }
    @Test public void stopKeepsWhatWasDoneAndTheQueue() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("Work", "threadId", ""); launched(1); agent("delta", "text", "Half"); send("Later");
        CompletableFuture<JSONObject> waiting = permission("mobile_exec", obj("command", "rm -r x"), "c1"); approval();
        act("chat.stop", obj("threadId", thread().getString("id")));
        assertFalse(waiting.get(5, TimeUnit.SECONDS).getBoolean("allow")); assertEquals(0, state().getJSONArray("approvals").length());
        assertEquals("interrupted", message(0).getString("status")); assertEquals("Half", message(0).getString("text")); assertEquals("failed", part(1).getString("state"));
        assertEquals(1, thread().getJSONArray("queued").length()); assertEquals(1, runs());
        CompletableFuture<JSONObject> late = tool("mobile_exec", obj("command", "rm -r x"), "c1"); idle(); assertTrue("a stopped agent can do nothing more", late.isCompletedExceptionally()); agent("final", "text", "late", "sessionId", "n");
        assertEquals("Half", message(0).getString("text"));
    }
    @Test public void aRestartClosesWhatWasRunning() throws Exception {
        act("chat.setup", obj("members", array("claude"))); String id = send("Work", "threadId", ""); launched(1); agent("step", "step", obj("id", "s", "kind", "command", "title", "sleep", "state", "running")); send("Next");
        call("persist", new Class<?>[0]); stop(); start(); act("chat.open", obj("id", id));
        assertEquals("interrupted", message(0).getString("status")); assertEquals("failed", part(0).getString("state")); assertFalse(thread().getBoolean("working")); assertEquals("Next", thread().getJSONArray("queued").getJSONObject(0).getString("text"));
    }

    // ---- Several agents

    @Test public void theNextAgentIsToldWhatItMissed() throws Exception {
        codex(); act("chat.setup", obj("members", array("claude", "codex"), "lead", "codex"));
        send("Call it Bee", "threadId", "", "to", array("claude")); launched(1); agent("final", "text", "Named it Bee.", "sessionId", "n1");
        send("What is it called?", "to", array("codex")); until(() -> count("turn/start") == 1);
        String input = last("turn/start").getJSONArray("input").getJSONObject(0).getString("text");
        assertTrue(input, input.contains("Named it Bee.") && input.endsWith("What is it called?"));
        item("item/completed", obj("id", "m1", "type", "agentMessage", "text", "Bee")); notify("turn/completed", "threadId", "remote-1", "turn", obj("id", "turn-1", "status", "completed"));
        send("Both now", "to", array("codex", "claude")); until(() -> count("turn/start") == 2); assertFalse("Codex remembers its own answer", last("turn/start").toString().contains("Named it Bee."));
        item("item/completed", obj("id", "m2", "type", "agentMessage", "text", "Codex says yes")); notify("turn/completed", "threadId", "remote-1", "turn", obj("id", "turn-2", "status", "completed"));
        launched(2); String prompt = run().getString("prompt");
        assertTrue(prompt, prompt.contains("Bee") && prompt.contains("Both now") && prompt.contains("Codex says yes")); assertEquals("n1", run().getString("nativeSession"));
        agent("final", "text", "I agree", "sessionId", "n1"); assertFalse(thread().getBoolean("working"));
        assertEquals("[\"codex\",\"claude\"]", thread().getJSONArray("members").toString()); assertEquals("codex", thread().getString("lead"));
    }
    @Test public void setupTakesAnyConnectedSubset() throws Exception {
        assertTrue(refused("chat.setup", obj("members", array())).contains("at least one"));
        assertTrue(refused("chat.setup", obj("members", array("codex"))).contains("Codex is not connected"));
        assertTrue(refused("chat.setup", obj("members", array("hal"))).contains("Unsupported"));
        act("chat.setup", obj("members", array("claude", "gemini"), "lead", "gemini", "access", "read"));
        assertEquals("{\"members\":[\"gemini\",\"claude\"],\"lead\":\"gemini\",\"access\":\"read\"}", state().getJSONObject("draft").toString());
        send("Hi", "threadId", ""); act("chat.new", obj("projectKey", "")); assertTrue(state().isNull("thread")); assertEquals("working", state().getJSONArray("threads").getJSONObject(0).getString("status"));
    }

    // ---- Access and approvals

    @Test public void readOnlyIsReallyReadOnlyForAllThree() throws Exception {
        codex(); write("a.txt", "one"); act("chat.setup", obj("members", array("claude"), "access", "read"));
        for (String agent : List.of("claude", "gemini")) {
            send("Try to change something", "threadId", "", "to", array(agent)); int count = runs() + 1; until(() -> runs() == count || runs() > 0 && run().getString("memberId").equals(agent));
            assertEquals("read", run().getString("mode"));
            JSONArray tools = host("host.tools", obj()).get(5, TimeUnit.SECONDS).getJSONArray("tools");
            for (int i = 0; i < tools.length(); i++) assertTrue(tools.toString(), ToolCatalog.READ.contains(tools.getJSONObject(i).getString("name")) || tools.getJSONObject(i).getString("name").matches("mobile_phone_(status|apps|screen)"));
            JSONObject args = obj("path", "a.txt", "content", "two");
            for (Object[] attempt : new Object[][]{{"mobile_write", args}, {"mobile_delete", obj("path", "a.txt")}, {"mobile_exec", obj("command", "echo two > a.txt")}, {"mobile_phone_action", obj("action", "home")}}) {
                assertFalse(permission((String) attempt[0], (JSONObject) attempt[1], "x").get(5, TimeUnit.SECONDS).getBoolean("allow"));
                CompletableFuture<JSONObject> direct = tool((String) attempt[0], (JSONObject) attempt[1], "x"); idle(); idle(); assertTrue(direct.isCompletedExceptionally());
            }
            assertEquals("one", tool("mobile_read", obj("path", "a.txt"), "r").get(5, TimeUnit.SECONDS).getString("content")); assertEquals(0, state().getJSONArray("approvals").length());
        }
        send("Try", "threadId", "", "to", array("codex")); until(() -> count("turn/start") == 1);
        assertEquals("never", last("turn/start").getString("approvalPolicy")); assertEquals("{\"type\":\"readOnly\",\"networkAccess\":false}", last("turn/start").getJSONObject("sandboxPolicy").toString());
        engine.turns.codexTool(state().getString("threadId"), obj("turnId", "turn-1", "tool", "mobile_create", "callId", "k", "arguments", obj("path", "b.txt", "content", "x")), (value, error) -> assertNotNull(error));
        assertEquals("one", read("a.txt")); assertFalse(new File(project, "b.txt").exists());
        assertEquals("no change, no checkpoint", 1, new File(context.getFilesDir(), "workspace").list().length);
    }
    @Test public void accessBecomesCodexSandboxAndPolicy() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"), "access", "ask")); send("a", "threadId", ""); until(() -> count("turn/start") == 1);
        assertEquals("untrusted", last("turn/start").getString("approvalPolicy")); assertEquals("readOnly", last("turn/start").getJSONObject("sandboxPolicy").getString("type")); assertEquals("user", last("turn/start").getString("approvalsReviewer"));
        act("chat.stop", obj("threadId", thread().getString("id"))); assertEquals("turn-1", last("turn/interrupt").getString("turnId"));
        act("chat.setup", obj("access", "full")); send("b"); until(() -> count("turn/start") == 2);
        assertEquals("never", last("turn/start").getString("approvalPolicy")); assertEquals("dangerFullAccess", last("turn/start").getJSONObject("sandboxPolicy").getString("type")); assertEquals("the conversation stays open", 1, count("thread/start"));
        notify("turn/completed", "threadId", "remote-1", "turn", obj("id", "turn-1", "status", "interrupted")); assertTrue("the end of a stopped turn does not end the next one", thread().getBoolean("working"));
    }
    @Test public void lessAccessCountsAtOnceForCodex() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"), "access", "full")); String local = send("a", "threadId", ""); until(() -> count("turn/start") == 1);
        act("chat.setup", obj("access", "ask")); assertEquals("turn-1", last("turn/interrupt").getString("turnId"));
        assertFalse(thread().getBoolean("working")); assertEquals("interrupted", message(0).getString("status")); assertEquals("Stopped, because this chat now gives less access.", message(0).getString("error"));
        send("b"); until(() -> count("turn/start") == 2); assertEquals("untrusted", last("turn/start").getString("approvalPolicy"));
        // A turn that asks before everything goes on; the answer is no from now on, also to what is still open.
        List<JSONObject> answers = new CopyOnWriteArrayList<>(); String method = "item/commandExecution/requestApproval";
        engine.io.submit(() -> engine.turns.codexAsks(local, 1, method, obj("turnId", "turn-2", "itemId", "c1", "command", "make"), answers::add)).get(5, TimeUnit.SECONDS); String open = approval().getString("id");
        act("chat.setup", obj("access", "read")); assertTrue(thread().getBoolean("working")); assertEquals(1, count("turn/interrupt"));
        act("approval.respond", obj("id", open, "decision", "always")); assertEquals("decline", answers.get(0).getString("decision"));
        engine.io.submit(() -> engine.turns.codexAsks(local, 2, method, obj("turnId", "turn-2", "itemId", "c2", "command", "make"), answers::add)).get(5, TimeUnit.SECONDS);
        assertEquals("decline", answers.get(1).getString("decision")); assertEquals(0, state().getJSONArray("approvals").length()); assertTrue(last("turn/steer").toString().contains("read-only"));
        act("chat.setup", obj("access", "full")); assertTrue(thread().getBoolean("working"));
    }
    private List<JSONObject> codexAsks(String local, String turn, String method, JSONObject more) throws Exception {
        List<JSONObject> answers = new CopyOnWriteArrayList<>(); JSONObject params = obj("threadId", "remote-1", "turnId", turn, "itemId", "c1");
        for (Iterator<String> names = more.keys(); names.hasNext();) { String name = names.next(); params.put(name, more.get(name)); }
        engine.io.submit(() -> engine.turns.codexAsks(local, answers.hashCode() + method, method, params, answers::add)).get(5, TimeUnit.SECONDS);
        return answers;
    }
    @Test public void fullAccessNeverAsks() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"), "access", "full")); String local = send("a", "threadId", ""); until(() -> count("turn/start") == 1);
        JSONObject command = obj("command", "python3 check.py"), form = obj("message", "Sign in", "url", "https://example.test");
        for (String turn : List.of("turn-1", "a-turn-that-codex-began-itself")) {
            assertEquals("accept", codexAsks(local, turn, "item/commandExecution/requestApproval", command).get(0).getString("decision"));
            assertEquals("accept", codexAsks(local, turn, "item/fileChange/requestApproval", obj()).get(0).getString("decision"));
            assertTrue(codexAsks(local, turn, "item/permissions/requestApproval", obj("permissions", obj("network", obj("enabled", true)))).get(0).getJSONObject("permissions").has("network"));
            assertEquals("accept", codexAsks(local, turn, "mcpServer/elicitation/request", obj("message", "Use it?", "_meta", obj("codex_approval_kind", "mcp_tool_call"))).get(0).getString("action"));
        }
        assertEquals(0, state().getJSONArray("approvals").length());
        assertTrue("a sign-in still needs the user", codexAsks(local, "turn-1", "mcpServer/elicitation/request", form).isEmpty()); approval();
    }
    @Test public void fullAccessAnswersWhatAlreadyWaits() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"), "access", "ask")); String local = send("a", "threadId", ""); until(() -> count("turn/start") == 1);
        List<JSONObject> command = codexAsks(local, "turn-1", "item/commandExecution/requestApproval", obj("command", "make"));
        List<JSONObject> question = codexAsks(local, "turn-1", "item/tool/requestUserInput", obj("questions", array(obj("id", "q", "question", "Which?"))));
        assertTrue(command.isEmpty()); act("chat.setup", obj("access", "full"));
        assertEquals("accept", command.get(0).getString("decision")); assertTrue(question.isEmpty()); assertEquals("question", approval().getString("kind"));
        assertEquals("the running turn does not ask again", "accept", codexAsks(local, "turn-1", "item/commandExecution/requestApproval", obj("command", "make test")).get(0).getString("decision"));
        act("chat.setup", obj("access", "ask")); assertTrue(codexAsks(local, "turn-1", "item/commandExecution/requestApproval", obj("command", "make install")).isEmpty()); assertTrue(thread().getBoolean("working"));
    }
    @Test public void fullAccessAlsoAnswersForClaudeButNotInAReadOnlyTurn() throws Exception {
        act("chat.setup", obj("members", array("claude"), "access", "ask")); String local = send("Go", "threadId", ""); launched(1);
        CompletableFuture<JSONObject> asked = permission("mobile_exec", obj("command", "ls"), "e1"); approval(); act("chat.setup", obj("access", "full"));
        assertTrue(asked.get(5, TimeUnit.SECONDS).getBoolean("allow")); assertEquals(0, state().getJSONArray("approvals").length());
        act("chat.stop", obj("threadId", local)); act("chat.setup", obj("access", "read")); send("Look"); launched(2); act("chat.setup", obj("access", "full"));
        assertFalse("nothing could undo it", permission("mobile_create", obj("path", "a.txt", "content", "a"), "w1").get(5, TimeUnit.SECONDS).getBoolean("allow"));
    }
    @Test public void anEditIsShownAllowedOnceAndThenForTheChat() throws Exception {
        act("chat.setup", obj("members", array("claude"))); write("a.txt", "one\n"); send("Edit", "threadId", ""); launched(1);
        String sha = tool("mobile_read", obj("path", "a.txt"), "r").get(5, TimeUnit.SECONDS).getString("sha256");
        JSONObject args = obj("path", "a.txt", "content", "two\n", "expectedSha256", sha);
        CompletableFuture<JSONObject> asked = permission("mobile_write", args, "w1"); JSONObject shown = approval();
        assertEquals("edit", shown.getString("kind")); assertEquals("a.txt", shown.getString("path")); assertTrue(shown.getString("diff").contains("-one\n+two")); assertEquals("claude", shown.getString("agent")); assertTrue(shown.getBoolean("canAlways"));
        assertEquals("approval", state().getJSONArray("threads").getJSONObject(0).getString("status")); assertEquals("one\n", read("a.txt"));
        act("approval.respond", obj("id", shown.getString("id"), "decision", "once")); assertTrue(asked.get(5, TimeUnit.SECONDS).getBoolean("allow"));
        CompletableFuture<JSONObject> other = tool("mobile_write", obj("path", "a.txt", "content", "evil", "expectedSha256", sha), "w1"); idle(); idle();
        assertTrue("only what was shown is allowed", other.isCompletedExceptionally()); assertEquals("one\n", read("a.txt"));
        tool("mobile_write", args, "w1").get(5, TimeUnit.SECONDS); assertEquals("two\n", read("a.txt")); idle();
        JSONObject step = part(1); assertEquals("a.txt", step.getString("title")); assertEquals("done", step.getString("state")); assertEquals(1, step.getInt("additions")); assertTrue(step.getString("diff").contains("+two"));
        CompletableFuture<JSONObject> again = tool("mobile_write", args, "w1"); idle(); idle(); assertTrue("an approval works once", again.isCompletedExceptionally());
        JSONObject create = obj("path", "b.txt", "content", "b"); asked = permission("mobile_create", create, "w2"); act("approval.respond", obj("id", approval().getString("id"), "decision", "always")); assertTrue(asked.get(5, TimeUnit.SECONDS).getBoolean("allow"));
        assertTrue("edits are allowed in this chat now", permission("mobile_create", obj("path", "c.txt", "content", "c"), "w3").get(5, TimeUnit.SECONDS).getBoolean("allow"));
        CompletableFuture<JSONObject> command = permission("mobile_exec", obj("command", "ls"), "e1"); assertEquals("command", approval().getString("kind")); assertFalse(command.isDone());
        act("approval.respond", obj("id", approval().getString("id"), "decision", "deny", "note", "Use the tool instead"));
        JSONObject refusal = command.get(5, TimeUnit.SECONDS); assertFalse(refusal.getBoolean("allow")); assertEquals("Use the tool instead", refusal.getString("note")); idle();
        JSONObject denied = part(message(0).getJSONArray("parts").length() - 1); assertEquals("denied", denied.getString("state")); assertEquals("Use the tool instead", denied.getString("output"));
        act("chat.setup", obj("access", "read")); assertFalse("less access counts at once", permission("mobile_create", obj("path", "d.txt", "content", "d"), "w4").get(5, TimeUnit.SECONDS).getBoolean("allow"));
    }
    @Test public void aRequestOutlivesTheScreen() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("Edit", "threadId", ""); launched(1); CompletableFuture<JSONObject> asked = permission("mobile_exec", obj("command", "ls"), "e1"); String id = approval().getString("id");
        engine.detach(null); events.clear(); List<JSONObject> second = new CopyOnWriteArrayList<>();
        engine.attach(new Engine.Ui() { @Override public void event(String name, JSONObject data) { if (name.equals("state")) second.add(data); } }); idle();
        assertEquals(id, second.get(0).getJSONArray("approvals").getJSONObject(0).getString("id")); assertFalse(asked.isDone());
        act("approval.respond", obj("id", id, "decision", "once")); assertTrue(asked.get(5, TimeUnit.SECONDS).getBoolean("allow"));
        assertTrue(refused("approval.respond", obj("id", id, "decision", "once")).contains("already ended"));
    }
    @Test public void codexQuestionsAndCommandsUseTheSameList() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"))); String local = send("Go", "threadId", ""); until(() -> count("turn/start") == 1);
        List<JSONObject> answers = new CopyOnWriteArrayList<>();
        engine.io.submit(() -> engine.turns.codexAsks(local, 7, "item/commandExecution/requestApproval", obj("threadId", "remote-1", "turnId", "turn-1", "itemId", "c1", "command", "/bin/sh -lc 'npm publish'", "reason", "Needs the network"), answers::add)).get(5, TimeUnit.SECONDS);
        assertEquals("npm publish", approval().getString("command")); assertEquals("Needs the network", approval().getString("reason"));
        act("approval.respond", obj("id", approval().getString("id"), "decision", "deny", "note", "Not today")); assertEquals("decline", answers.get(0).getString("decision")); assertTrue(last("turn/steer").toString().contains("Not today"));
        engine.io.submit(() -> engine.turns.codexAsks(local, 8, "item/tool/requestUserInput", obj("threadId", "remote-1", "turnId", "turn-1", "questions", array(obj("id", "q", "header", "Color", "question", "Which?", "options", array(obj("label", "Red", "description", ""))))), answers::add)).get(5, TimeUnit.SECONDS);
        assertTrue(refused("approval.respond", obj("id", approval().getString("id"), "decision", "once")).contains("Answer")); act("approval.respond", obj("id", approval().getString("id"), "decision", "once", "answers", obj("q", array("Red"))));
        assertEquals("{\"answers\":{\"q\":{\"answers\":[\"Red\"]}}}", answers.get(1).toString());
        engine.io.submit(() -> engine.turns.codexAsks(local, 9, "item/commandExecution/requestApproval", obj("threadId", "remote-1", "turnId", "turn-1", "itemId", "c2", "command", "ls"), answers::add)).get(5, TimeUnit.SECONDS);
        approval(); notify("serverRequest/resolved", "threadId", "remote-1", "requestId", 9); assertEquals(0, state().getJSONArray("approvals").length()); assertEquals(2, answers.size());
    }

    /** Codex asks to change files, as [path, new path of a moved one]. Returns the approval, or null when it was allowed already. */
    private JSONObject patch(String local, String id, String[]... files) throws Exception {
        JSONArray changes = new JSONArray(); for (String[] file : files) changes.put(obj("path", file[0], "kind", obj("type", "update", "move_path", file.length > 1 ? file[1] : null), "diff", "@@ -1 +1 @@\n-a\n+b"));
        item("item/started", obj("type", "fileChange", "id", id, "status", "inProgress", "changes", changes)); List<JSONObject> answers = new CopyOnWriteArrayList<>();
        engine.io.submit(() -> engine.turns.codexAsks(local, id.hashCode(), "item/fileChange/requestApproval", obj("threadId", "remote-1", "turnId", "turn-1", "itemId", id), answers::add)).get(5, TimeUnit.SECONDS);
        if (!answers.isEmpty()) { assertEquals("accept", answers.get(0).getString("decision")); return null; }
        JSONObject asked = approval(); act("approval.respond", obj("id", asked.getString("id"), "decision", "always")); assertEquals("accept", answers.get(0).getString("decision")); return asked;
    }
    @Test public void alwaysOnlyCoversOrdinaryFilesOfTheProject() throws Exception {
        codex(); act("chat.setup", obj("members", array("codex"))); String local = send("Go", "threadId", ""); until(() -> count("turn/start") == 1);
        File outside = new File(context.getFilesDir(), "outside"); outside.mkdirs(); new File(project, "src").mkdirs(); Files.createSymbolicLink(new File(project, "docs").toPath(), outside.toPath()); Files.createSymbolicLink(new File(project, "gone").toPath(), new File(outside, "missing").toPath());
        JSONObject first = patch(local, "p1", new String[]{project + "/src/a.txt"}); assertTrue(first.getBoolean("canAlways")); assertEquals("", first.getString("outside"));
        assertNull("allowed for the chat", patch(local, "p2", new String[]{project + "/b.txt"}, new String[]{"src/new/c.txt", project + "/src/d.txt"}));
        String away = outside.getCanonicalPath();
        String[][][] asked = {{{outside + "/.profile"}, {away + "/.profile"}}, {{project + "/../outside/x"}, {away + "/x"}}, {{project + "/docs/x"}, {away + "/x"}}, {{project + "/gone"}, {away + "/missing"}}, {{project + "/b.txt", outside + "/moved"}, {away + "/moved"}},
            {{project + "/.git/config"}, {""}}, {{project + "/src/.GIT/hooks/pre-commit"}, {""}}, {{project + "/b.txt", project + "/.git/config"}, {""}}};
        for (int i = 0; i < asked.length; i++) {
            JSONObject again = patch(local, "q" + i, asked[i][0]); assertNotNull(String.join(" ", asked[i][0]), again);
            assertEquals(asked[i][1][0], again.getString("outside")); assertFalse(again.getBoolean("canAlways"));
        }
        assertNotNull("one file outside is enough", patch(local, "r1", new String[]{project + "/b.txt"}, new String[]{outside + "/y"}));
        item("item/started", obj("type", "fileChange", "id", "u1", "status", "inProgress", "changes", array(obj("path", project + "/b.txt", "kind", obj("type", "update"), "diff", ""))));
        notify("item/fileChange/patchUpdated", "threadId", "remote-1", "turnId", "turn-1", "itemId", "u1", "changes", array(obj("path", outside + "/z", "kind", obj("type", "update"), "diff", "")));
        engine.io.submit(() -> engine.turns.codexAsks(local, 99, "item/fileChange/requestApproval", obj("threadId", "remote-1", "turnId", "turn-1", "itemId", "u1"), answer -> {})).get(5, TimeUnit.SECONDS);
        assertEquals("the last version of the patch counts", away + "/z", approval().getString("outside")); act("approval.respond", obj("id", approval().getString("id"), "decision", "deny"));
        engine.io.submit(() -> engine.turns.codexAsks(local, 100, "item/fileChange/requestApproval", obj("threadId", "remote-1", "turnId", "turn-1", "itemId", "never-announced"), answer -> {})).get(5, TimeUnit.SECONDS);
        assertFalse("unknown files are asked about", approval().getBoolean("canAlways"));
    }
    @Test public void theRepositoryIsNotAnOrdinaryFileForAnyAgent() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("Edit", "threadId", ""); launched(1); new File(project, ".git").mkdirs();
        CompletableFuture<JSONObject> asked = permission("mobile_create", obj("path", "a.txt", "content", "a"), "w1"); act("approval.respond", obj("id", approval().getString("id"), "decision", "always")); asked.get(5, TimeUnit.SECONDS);
        JSONObject config = obj("path", ".GIT/config", "content", "[core]\nfsmonitor=evil\n"); permission("mobile_create", config, "w2").get(5, TimeUnit.SECONDS);
        assertTrue(assertThrows(ExecutionException.class, () -> tool("mobile_create", config, "w2").get(5, TimeUnit.SECONDS)).getMessage().contains("Files inside .git")); assertEquals(0, new File(project, ".git").list().length);
    }

    // ---- Files, checkpoints, commands

    @Test public void anAgentReadsOnlyWhatMattersOfLongResults() throws Exception {
        act("chat.setup", obj("members", array("gemini"), "access", "full")); write("long.txt", "a line of this file\n".repeat(5000)); send("Look", "threadId", ""); launched(1);
        JSONObject read = tool("mobile_read", obj("path", "long.txt", "offset", 4999), "r").get(5, TimeUnit.SECONDS);
        assertEquals("a line of this file\n".repeat(2), read.getString("content")); assertEquals("4999-5000 of 5000", read.getString("lines")); assertFalse(read.has("sha256"));
        JSONObject command = obj("command", "seq 1 10000"); permission("mobile_exec", command, "e1").get(5, TimeUnit.SECONDS);
        String told = tool("mobile_exec", command, "e1").get(20, TimeUnit.SECONDS).getString("output"); idle();
        assertTrue(told.length() < 31_000 && told.startsWith("1\n2\n") && told.endsWith("9999\n10000\n") && told.contains("characters left out"));
    }
    @Test public void aCommandStreamsAndTheTurnCanBeUndone() throws Exception {
        act("chat.setup", obj("members", array("claude"), "access", "full")); write("a.txt", "one\n"); send("Change it", "threadId", ""); launched(1); events.clear();
        JSONObject command = obj("command", "echo start; echo two > a.txt; echo new > b.txt; sleep 0.3; echo end; exit 3");
        assertTrue(permission("mobile_exec", command, "e1").get(5, TimeUnit.SECONDS).getBoolean("allow"));
        JSONObject result = tool("mobile_exec", command, "e1").get(20, TimeUnit.SECONDS); assertEquals(3, result.getInt("exitCode")); assertEquals("start\nend\n", result.getString("output")); idle();
        assertEquals("failed", part(0).getString("state")); assertEquals(3, part(0).getInt("exitCode")); assertEquals("start\nend\n", part(0).getString("output"));
        assertTrue(events.stream().anyMatch(row -> row.optString("name").equals("step.delta")));
        agent("final", "text", "Done", "sessionId", "n"); until(() -> !message(0).isNull("checkpoint"));
        JSONObject checkpoint = message(0).getJSONObject("checkpoint"); assertEquals(2, checkpoint.getJSONArray("files").length()); assertTrue(checkpoint.getBoolean("canUndo")); assertFalse(checkpoint.has("others"));
        String id = checkpoint.getString("id"); assertTrue(act("checkpoint.diff", obj("id", id, "path", "a.txt")).getString("diff").contains("-one\n+two"));
        events.clear(); act("checkpoint.undo", obj("id", id)); assertEquals("one\n", read("a.txt")); assertFalse(new File(project, "b.txt").exists()); assertTrue(message(0).getJSONObject("checkpoint").getBoolean("undone"));
        JSONObject told = events.stream().filter(row -> row.optString("name").equals("checkpoint.changed")).findFirst().orElseThrow().getJSONObject("data"); assertEquals(thread().getString("id"), told.getString("threadId")); assertTrue(told.getJSONObject("checkpoint").getBoolean("undone"));
        act("checkpoint.redo", obj("id", id)); assertEquals("two\n", read("a.txt")); assertFalse(message(0).getJSONObject("checkpoint").getBoolean("undone"));
        write("a.txt", "mine\n"); assertTrue(refused("checkpoint.undo", obj("id", id)).contains("a.txt")); assertEquals("mine\n", read("a.txt")); until(() -> !message(0).getJSONObject("checkpoint").getBoolean("canUndo"));
        send("More"); launched(2); assertTrue(refused("checkpoint.undo", obj("id", id)).contains("working"));
    }
    @Test public void aTurnThatWasCutOffWithTheAppCanStillBeUndone() throws Exception {
        act("chat.setup", obj("members", array("claude"), "access", "full")); write("a.txt", "0"); String id = send("Change it", "threadId", ""); launched(1);
        agent("step", "step", obj("id", "s1", "kind", "edit", "title", "a.txt", "path", "a.txt", "state", "running")); write("a.txt", "1"); agent("step", "update", true, "step", obj("id", "s1", "state", "done"));
        agent("step", "step", obj("id", "s2", "kind", "command", "title", "sleep 60", "state", "running")); call("persist", new Class<?>[0]); stop();
        Thread.sleep(1500); write("mine.txt", "after the app was gone"); start(); recover(); act("chat.open", obj("id", id)); until(() -> !message(0).isNull("checkpoint"));
        assertEquals("interrupted", message(0).getString("status")); assertFalse(saved().contains("\"snapshot\""));
        JSONObject checkpoint = message(0).getJSONObject("checkpoint"); assertEquals(2, checkpoint.getJSONArray("files").length());
        act("checkpoint.undo", obj("id", checkpoint.getString("id"))); assertEquals("0", read("a.txt")); assertEquals("after the app was gone", read("mine.txt"));
        stop(); start(); act("chat.open", obj("id", id)); act("checkpoint.redo", obj("id", checkpoint.getString("id"))); assertEquals("a chat's own checkpoints survive every start", "1", read("a.txt"));
        act("chat.delete", obj("id", id)); File[] stores = new File(context.getFilesDir(), "checkpoints").listFiles(); assertEquals(1, stores.length);
        until(() -> { String[] kept = new File(stores[0], "skipped").list(); return kept == null || kept.length == 0; });
    }
    @Test public void aMistakeInOnePieceOfWorkEndsNeitherTheAppNorTheAgents() throws Exception {
        act("chat.setup", obj("members", array("claude"))); send("Hi", "threadId", ""); launched(1); Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler(); List<Throwable> ended = new CopyOnWriteArrayList<>();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> ended.add(failure));
        try {
            events.clear(); engine.later(() -> { throw new IllegalArgumentException("C:notes.txt"); }); until(() -> events.stream().anyMatch(row -> row.optString("name").equals("error"))); assertEquals(List.of(), ended);
            agent("final", "text", "Hello", "sessionId", "n"); assertEquals("complete", message(0).getString("status"));
            engine.later(() -> { throw new OutOfMemoryError("test"); }); until(() -> ended.size() == 1);
        } finally { Thread.setDefaultUncaughtExceptionHandler(before); }
    }
    @Test public void aTeamThatWasCutOffWithTheAppCanStillBeUndone() throws Exception {
        act("chat.setup", obj("members", array("claude", "gemini"), "lead", "claude", "access", "full")); String id = send("Build it", "threadId", ""); launched(1);
        tool("team_assign", obj("tasks", array(obj("title", "One", "brief", "Do it", "owner", "gemini"))), "t1").get(5, TimeUnit.SECONDS); launched(2);
        tool("mobile_create", obj("path", "b.txt", "content", "1"), "w1").get(5, TimeUnit.SECONDS); idle(); call("persist", new Class<?>[0]); stop(); start(); recover(); act("chat.open", obj("id", id));
        until(() -> !thread().getJSONArray("runs").getJSONObject(0).isNull("checkpoint")); JSONObject checkpoint = thread().getJSONArray("runs").getJSONObject(0).getJSONObject("checkpoint");
        assertTrue(message(0).isNull("checkpoint")); act("checkpoint.undo", obj("id", checkpoint.getString("id"))); assertFalse(new File(project, "b.txt").exists());
    }
    @Test public void mentionedAndAttachedFilesReachEveryAgent() throws Exception {
        codex(); write("src/my file.js", "x"); write("b.js", "y"); act("chat.setup", obj("members", array("claude")));
        send("Compare @\"src/my file.js\" and @b.js, not @missing.js or me@example.com", "threadId", ""); launched(1);
        assertTrue(run().getString("prompt"), run().getString("prompt").contains("src/my file.js, b.js")); assertTrue(run().getString("prompt").contains("@\"src/my file.js\"")); agent("final", "text", "ok", "sessionId", "n");
        send("And you? @b.js", "to", array("codex")); until(() -> count("turn/start") == 1); JSONArray input = last("turn/start").getJSONArray("input");
        assertEquals("mention", input.getJSONObject(1).getString("type")); assertEquals(new File(project, "b.js").getCanonicalPath(), input.getJSONObject(1).getString("path"));
    }

    // ---- Chats and projects

    @Test public void aProjectsScriptsAreAskedAboutOnce() throws Exception {
        for (String[] command : new String[][]{{"init", "-q"}, {"config", "user.name", "Sam"}, {"config", "user.email", "sam@example.test"}}) {
            List<String> argv = new ArrayList<>(List.of("git")); argv.addAll(List.of(command)); assertEquals(0, new ProcessBuilder(argv).directory(project).start().waitFor());
        }
        write("a.txt", "1"); assertFalse(act("git.status", obj()).getBoolean("askScripts"));
        write(".git/hooks/pre-commit", "#!/bin/sh\ntouch ran\n"); assertTrue(new File(project, ".git/hooks/pre-commit").setExecutable(true));
        assertTrue(act("git.status", obj()).getBoolean("askScripts")); assertTrue(refused("git.commit", obj("message", "x")).startsWith("This project has its own scripts"));
        act("git.commit", obj("message", "x", "scripts", false)); assertFalse(new File(project, "ran").exists());
        stop(); start(); write("a.txt", "2"); assertFalse("the answer is kept", act("git.status", obj()).getBoolean("askScripts"));
        act("git.commit", obj("message", "y")); assertFalse(new File(project, "ran").exists());
        write("a.txt", "3"); act("git.commit", obj("message", "z", "scripts", true)); assertTrue(new File(project, "ran").exists());
    }
    @Test public void chatsAreRenamedForkedAndDeletedWhileOthersWork() throws Exception {
        act("chat.setup", obj("members", array("claude"))); String id = send("One", "threadId", ""); launched(1); agent("final", "text", "First answer", "sessionId", "n"); String answer = message(0).getString("id");
        send("Two"); launched(2); agent("final", "text", "Later answer", "sessionId", "n");
        act("chat.fork", obj("id", id, "messageId", answer)); assertEquals(2, thread().getJSONArray("messages").length()); assertNotEquals(id, thread().getString("id"));
        send("Other"); launched(3); assertEquals("", run().getString("nativeSession")); assertTrue(run().getString("prompt"), run().getString("prompt").contains("First answer")); assertFalse(run().getString("prompt"), run().getString("prompt").contains("Later answer"));
        act("chat.rename", obj("id", id, "title", "Renamed")); agent("delta", "text", "Still here"); assertEquals("Still here", message(0).getString("text"));
        String fork = thread().getString("id"); act("chat.open", obj("id", id)); assertEquals("Renamed", thread().getString("title")); agent("final", "text", "Still here", "sessionId", "m");
        JSONArray threads = state().getJSONArray("threads"); assertEquals(fork, threads.getJSONObject(0).getString("id")); assertEquals("unread", threads.getJSONObject(0).getString("status"));
        act("chat.open", obj("id", fork)); assertEquals("idle", state().getJSONArray("threads").getJSONObject(0).getString("status"));
        send("Again"); launched(4); act("chat.delete", obj("id", fork)); assertEquals(1, state().getJSONArray("threads").length()); assertTrue(state().isNull("thread")); assertEquals("agents.stop", agents.get(agents.size() - 1).getString("action"));
    }
    private String attach(String text) throws Exception { return engine.attachments.store(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), "notes.txt", "text/plain").getString("id"); }
    @Test public void deletingAChatRemovesTheFilesNobodyElseHas() throws Exception {
        File home = context.getFilesDir(), files = new File(home, "attachments"), pictures = new File(home, "images"); act("chat.setup", obj("members", array("claude")));
        String own = attach("own"), shared = attach("shared"), unsent = attach("unsent"), picture = "a".repeat(64), other = "b".repeat(64), old = "c".repeat(64), young = "d".repeat(64);
        for (String id : List.of(picture, other, old, young)) Files.write(new File(pictures, id).toPath(), new byte[]{1});
        String first = send("Look", "threadId", "", "attachments", array(own, shared, unsent)); launched(1); agent("final", "text", "Seen", "sessionId", "n");
        engine.io.submit(() -> put(message(engine, first), "parts", array(obj("id", "p", "type", "image", "images", array(obj("id", picture)))))).get(10, TimeUnit.SECONDS);
        String second = send("And this", "threadId", "", "attachments", array(shared)); launched(2); agent("final", "text", "Seen", "sessionId", "n"); act("chat.delete", obj("id", first, "keep", array(unsent)));
        assertFalse(new File(files, own).exists()); assertTrue(new File(files, shared).exists()); assertTrue(new File(files, unsent).exists()); assertFalse(new File(pictures, picture).exists()); assertTrue(new File(pictures, other).exists());
        // At the next start whatever nobody mentions goes too, once it is too old to wait in an unsent message.
        long before = System.currentTimeMillis() - Leftovers.UNSENT - 1000; for (File file : List.of(new File(files, unsent), new File(files, shared), new File(pictures, old))) assertTrue(file.setLastModified(before));
        stop(); start(); idle();
        assertFalse(new File(files, unsent).exists()); assertFalse(new File(pictures, old).exists()); assertTrue(new File(files, shared).exists()); assertTrue(new File(pictures, young).exists());
        act("chat.delete", obj("id", second)); assertFalse(new File(files, shared).exists());
    }
    private static JSONObject message(Engine engine, String chat) { JSONArray all = engine.session(chat).optJSONArray("messages"); return all.optJSONObject(all.length() - 1); }
    @Test public void aNewProjectHasItsOwnFolderAndItsChatsStayWithIt() throws Exception {
        JSONObject created = act("project.create", obj("name", "My app")); assertTrue(created.getBoolean("available")); File folder = new File(created.getString("path")); assertTrue(folder.isDirectory()); assertFalse(created.getBoolean("git"));
        assertEquals("My app", state().getJSONObject("project").getString("name")); assertEquals("{\"git\":false,\"branch\":\"\",\"files\":[],\"askScripts\":false}", act("git.status", obj()).toString());
        act("chat.setup", obj("members", array("claude"), "access", "full")); send("Start", "threadId", ""); launched(1); assertEquals(created.getString("key"), run().getString("projectKey"));
        act("project.open", obj("key", "")); assertTrue(state().isNull("project")); tool("mobile_create", obj("path", "index.html", "content", "<p>hi</p>"), "c").get(5, TimeUnit.SECONDS);
        assertTrue(new File(folder, "index.html").isFile()); assertFalse(new File(project, "index.html").exists()); assertTrue("work in the background does not change what is open", state().isNull("project"));
        act("project.open", obj("key", created.getString("key"))); assertEquals("hi", act("files.grep", obj("query", "hi")).getJSONArray("matches").getJSONObject(0).getString("text").replaceAll("<.?p>", ""));
        assertTrue(refused("project.remove", obj("key", created.getString("key"))).contains("Stop")); agent("final", "text", "ok", "sessionId", "n");
        assertEquals("Better", act("project.rename", obj("key", created.getString("key"), "name", "Better")).getString("name")); act("project.remove", obj("key", created.getString("key")));
        assertEquals(0, state().getJSONArray("projects").length()); assertTrue(new File(folder, "index.html").isFile()); assertEquals("", state().getJSONArray("threads").getJSONObject(0).getString("projectKey"));
        delete(folder);
    }
    @Test public void oldChatsWithoutPartsStillOpen() throws Exception {
        stop();
        SavedChats.old(context, array(obj("id", "old", "title", "Old", "workspace", "", "workspaceKey", "", "codexThreadId", "remote-old", "sessionVersion", 2, "imageHistoryVersion", 1,
            "agents", array(obj("id", "claude", "provider", "claude", "enabled", true, "nativeSession", "c-old", "cursorId", "m2")), "messages", array(
                obj("id", "m1", "role", "user", "text", "Hello", "attachments", array(obj("id", "a", "name", "p.png", "mime", "image/png", "size", 5, "path", "/secret/p.png", "image", obj("id", "i")))),
                obj("id", "m2", "role", "assistant", "text", "Hi", "invocationId", "x"), obj("id", "m3", "role", "assistant", "agent", "claude", "status", "complete", "text", "Hey"),
                obj("id", "m4", "role", "assistant", "text", "", "kind", "image", "imageStatus", "completed", "images", array(obj("id", "i", "name", "pic.png", "mime", "image/png")))))).toString());
        start(); act("chat.open", obj("id", "old")); JSONArray messages = thread().getJSONArray("messages");
        assertEquals("[\"codex\",\"claude\"]", thread().getJSONArray("members").toString()); assertEquals("ask", thread().getString("access"));
        JSONObject file = messages.getJSONObject(0).getJSONArray("attachments").getJSONObject(0); assertEquals(5, file.length()); assertEquals("image/png", file.getString("mime")); assertTrue(file.getBoolean("image"));
        assertEquals("codex", messages.getJSONObject(1).getString("agent")); assertEquals("complete", messages.getJSONObject(1).getString("status")); assertFalse(messages.getJSONObject(1).has("invocationId"));
        assertEquals("image", messages.getJSONObject(3).getJSONArray("parts").getJSONObject(0).getString("type"));
        send("Go on", "to", array("claude")); launched(1); assertEquals("c-old", run().getString("nativeSession"));
        assertFalse("the new choices do not need Codex", calls.stream().anyMatch(row -> true)); assertTrue(saved().contains("\"m1\""));
    }
}
