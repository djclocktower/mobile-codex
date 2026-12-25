package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import dev.mobilecodex.app.core.Utf8Files;
import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.File;
import java.nio.file.Files;
import java.lang.reflect.Proxy;
import java.util.concurrent.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class ProjectsTest {
    private Context context;
    private Engine engine;
    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("projects", 0).edit().clear().commit();
        context.getSharedPreferences("workspace", 0).edit().clear().commit();
        Files.deleteIfExists(new File(context.getFilesDir(), "sessions.json").toPath());
        File[] leftovers = context.getFilesDir().listFiles((directory, name) -> name.startsWith("sessions-before-") || name.equals("blocked-sessions-target"));
        if (leftovers != null) for (File value : leftovers) delete(value);
    }
    @After public void cleanup() { if (engine != null) engine.io.shutdownNow(); }
    private JSONObject open(String id) throws Exception { call("chat.open", obj("id", id)); return call("state", obj()); }
    private JSONObject call(String action, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.handle(action, args, (value, error) -> { if (error == null) result.complete(value); else result.completeExceptionally(error); });
        return result.get(10, TimeUnit.SECONDS);
    }
    private String seed() {
        String legacy = obj("selectedKey", "a", "projects", array(
            obj("key", "a", "name", "A", "uri", "content://provider/tree/a"),
            obj("key", "b", "name", "B", "uri", "content://provider/tree/b")), "removed", array()).toString();
        context.getSharedPreferences("projects", 0).edit().putString("registry", legacy).commit(); return legacy;
    }
    /** An older version could join projects and list some without a folder; it stored more than the list. */
    @Test public void aListWithJoinedProjectsShowsEachWithItsOwnChatsAndIsKeptAside() throws Exception {
        SharedPreferences projects = context.getSharedPreferences("projects", 0); String old = stored(); projects.edit().putString("registry", old).commit();
        String sessions = array(obj("id", "thread-a", "title", "A chat", "workspaceKey", "a", "messages", array()), obj("id", "thread-b", "title", "B chat", "workspaceKey", "b", "messages", array())).toString();
        Utf8Files.write(new File(context.getFilesDir(), "sessions.json").toPath(), sessions);
        engine = new Engine(context);
        engine.setTestTransport((method, params) -> { throw new AssertionError("Unexpected Codex RPC: " + method); });
        for (int start = 0; start < 2; start++) {
            JSONArray known = call("state", obj()).getJSONArray("projects");
            assertEquals(4, known.length()); assertEquals("Phone folder", known.getJSONObject(0).getString("name")); assertEquals("Weather", known.getJSONObject(1).getString("name"));
            for (String key : new String[]{"a", "b"}) assertEquals(key, open("thread-" + key).getJSONObject("workspace").getString("key"));
            assertEquals(old, projects.getString("registry-with-identities-v1", "")); assertFalse(projects.getString("registry", "").contains("identities"));
            engine.io.shutdownNow(); engine = new Engine(context);
        }
    }
    @Test public void aProjectWithoutAFolderCannotStartCodex() throws Exception {
        context.getSharedPreferences("projects", 0).edit().putString("registry", stored()).commit(); engine = new Engine(context);
        engine.setTestTransport((method, params) -> { throw new AssertionError("A project without a folder must not call Codex"); });
        call("project.open", obj("key", "local_1")); assertFalse(call("state", obj()).getJSONObject("workspace").getBoolean("available"));
        java.lang.reflect.Field account = Engine.class.getDeclaredField("account"); account.setAccessible(true); account.set(engine, obj("type", "chatgpt"));
        ExecutionException error = assertThrows(ExecutionException.class, () -> call("chat.send", obj("text", "run", "threadId", "")));
        assertTrue(error.getCause().toString(), error.getCause().getMessage().contains("folder"));
    }
    private static String stored() throws Exception {
        File file = new File("../tests/fixtures/projects-with-identities.json"); return Utf8Files.read((file.exists() ? file : new File("tests/fixtures/projects-with-identities.json")).toPath());
    }
    @Test public void aFailedSaveChangesNothing() throws Exception {
        seed(); new DocumentStore(context); // Complete the migration before injecting failure.
        SharedPreferences real = context.getSharedPreferences("projects", 0);
        String before = real.getString("registry", "");
        SharedPreferences failing = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{SharedPreferences.class}, (proxy, method, args) -> {
            if (!method.getName().equals("edit")) return method.invoke(real, args);
            SharedPreferences.Editor editor = real.edit();
            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{SharedPreferences.Editor.class}, (p, m, a) -> {
                if (m.getName().equals("commit")) return false;
                if (m.getReturnType() == SharedPreferences.Editor.class) return p;
                return m.invoke(editor, a);
            });
        });
        Context wrapper = new ContextWrapper(context) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return name.equals("projects") ? failing : super.getSharedPreferences(name, mode); }
        };
        DocumentStore store = new DocumentStore(wrapper);
        assertThrows(java.io.IOException.class, () -> store.renameProject("a", "Uncommitted"));
        assertThrows(java.io.IOException.class, () -> store.removeProject("b"));
        assertThrows(java.io.IOException.class, () -> store.newProject("Uncommitted"));
        assertThrows(java.io.IOException.class, () -> store.selectProject("b"));
        assertEquals("", store.restoreProjectKey("old-thread", "unknown", "Old"));
        assertEquals(2, store.projects().length());
        assertEquals("a", store.workspace().getString("key"));
        assertEquals("A", store.workspace().getString("name"));
        assertEquals(before, real.getString("registry", ""));
    }
    @Test public void unrelatedRemovalPreservesActiveWork() throws Exception {
        seed();
        Utf8Files.write(new File(context.getFilesDir(), "sessions.json").toPath(), array(
            obj("id", "a-chat", "workspaceKey", "a", "messages", array()),
            obj("id", "b-chat", "workspaceKey", "b", "messages", array())).toString());
        engine = new Engine(context);
        open("a-chat");
        java.lang.reflect.Field turnField = Engine.class.getDeclaredField("runningTurns"); turnField.setAccessible(true);
        @SuppressWarnings("unchecked") java.util.Map<String, String> turns = (java.util.Map<String, String>) turnField.get(engine);
        turns.put("a-chat", "turn-a");
        open("a-chat");
        java.lang.reflect.Field remote = Engine.class.getDeclaredField("serverThreadId"); remote.setAccessible(true); remote.set(engine, "remote-a");
        assertEquals(1, call("project.remove", obj("key", "b")).getInt("movedChats"));
        JSONObject snapshot = call("state", obj());
        assertEquals("a-chat", snapshot.getString("threadId"));
        assertEquals("a", snapshot.getJSONObject("workspace").getString("key"));
        assertTrue(snapshot.getBoolean("busy"));
        assertEquals("remote-a", remote.get(engine));
        call("chat.rename", obj("id", "b-chat", "title", "renamed B"));
        call("chat.delete", obj("id", "b-chat"));
        assertEquals(1, call("state", obj()).getJSONArray("threads").length());
        assertThrows(ExecutionException.class, () -> call("chat.delete", obj("id", "a-chat")));
        assertThrows(ExecutionException.class, () -> call("project.remove", obj("key", "a")));
        // Protection must follow A even after the user switches away from it.
        call("project.open", obj("key", ""));
        assertThrows(ExecutionException.class, () -> call("chat.delete", obj("id", "a-chat")));
        assertThrows(ExecutionException.class, () -> call("project.remove", obj("key", "a")));
        engine.io.shutdownNow();
    }
    @Test public void removingAProjectMovesOnlyItsChatsAndPreservesEveryOtherField() throws Exception {
        seed();
        String raw = array(
            obj("id", "a-chat", "title", "A", "workspace", "A", "workspaceKey", "a", "model", "gpt-6-astra",
                "createdAt", 7, "chatConversationId", "remote-a", "messages", array(obj("id", "ma", "text", "keep-a"))),
            obj("id", "b-chat", "title", "B", "workspace", "B", "workspaceKey", "b", "fastMode", true,
                "chatProjectPath", "/g/g-p-project", "messages", array(obj("id", "mb", "text", "keep-b")))).toString();
        Utf8Files.write(new File(context.getFilesDir(), "sessions.json").toPath(), raw);
        engine = new Engine(context);
        JSONObject removed = call("project.remove", obj("key", "a"));
        assertEquals(1, removed.getInt("movedChats"));
        JSONArray stored = new JSONArray(Utf8Files.read(new File(context.getFilesDir(), "sessions.json").toPath()));
        JSONObject a = stored.getJSONObject(0), b = stored.getJSONObject(1);
        assertEquals("", a.getString("workspaceKey")); assertEquals("", a.getString("workspace"));
        assertEquals("gpt-6-astra", a.getString("model")); assertEquals(7, a.getInt("createdAt"));
        assertEquals("remote-a", a.getString("chatConversationId")); assertEquals("keep-a", a.getJSONArray("messages").getJSONObject(0).getString("text"));
        assertEquals("b", b.getString("workspaceKey")); assertEquals("B", b.getString("workspace"));
        assertTrue(b.getBoolean("fastMode")); assertEquals("/g/g-p-project", b.getString("chatProjectPath"));
        assertEquals("keep-b", b.getJSONArray("messages").getJSONObject(0).getString("text"));
        assertEquals(1, call("state", obj()).getJSONArray("projects").length());
    }
    @Test public void removalWriteFailureUsesTombstoneAsRecoveryJournalAndRestartFinishesMigration() throws Exception {
        seed();
        Utf8Files.write(new File(context.getFilesDir(), "sessions.json").toPath(), array(
            obj("id", "a-chat", "title", "A", "workspace", "A", "workspaceKey", "a", "model", "gpt-6-astra",
                "createdAt", 9, "chatConversationId", "remote-a", "messages", array(obj("id", "m", "text", "preserved"))),
            obj("id", "b-chat", "title", "B", "workspace", "B", "workspaceKey", "b", "messages", array())).toString());
        engine = new Engine(context);
        String durableBefore = Utf8Files.read(new File(context.getFilesDir(), "sessions.json").toPath());
        File blocked = new File(context.getFilesDir(), "blocked-sessions-target"); assertTrue(blocked.mkdir());
        Files.write(new File(blocked, "keep").toPath(), new byte[]{1});
        engine.setStateFileForTest(blocked);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> call("project.remove", obj("key", "a")));
        assertTrue(failure.getCause().getMessage().contains("The project link was removed, but conversation history could not finish saving"));
        assertEquals(durableBefore, Utf8Files.read(new File(context.getFilesDir(), "sessions.json").toPath()));
        assertEquals("", call("state", obj()).getJSONArray("threads").getJSONObject(1).getString("projectKey"));
        File[] backups = context.getFilesDir().listFiles((directory, name) -> name.startsWith("sessions-before-project-remove-") && name.endsWith(".json"));
        assertNotNull(backups); assertEquals(1, backups.length); assertEquals(durableBefore, Utf8Files.read(backups[0].toPath()));

        engine.io.shutdownNow(); engine = new Engine(context);
        JSONArray recovered = new JSONArray(Utf8Files.read(new File(context.getFilesDir(), "sessions.json").toPath()));
        JSONObject moved = recovered.getJSONObject(0), untouched = recovered.getJSONObject(1);
        assertEquals("", moved.getString("workspaceKey")); assertEquals("", moved.getString("workspace"));
        assertEquals("gpt-6-astra", moved.getString("model")); assertEquals("remote-a", moved.getString("chatConversationId"));
        assertEquals("preserved", moved.getJSONArray("messages").getJSONObject(0).getString("text"));
        assertEquals("b", untouched.getString("workspaceKey"));
    }
    @Test public void temporarilyUnavailableSingleFolderMigrationCanRetry() {
        String uri = "content://unavailable.provider/tree/old-folder";
        context.getSharedPreferences("workspace", 0).edit().putString("uri", uri).commit();
        new DocumentStore(context);
        assertEquals("", context.getSharedPreferences("projects", 0).getString("registry", ""));
        assertEquals(uri, context.getSharedPreferences("workspace", 0).getString("uri", ""));
    }
    private static void delete(File value) throws Exception {
        if (!value.exists()) return;
        File[] children = value.listFiles(); if (children != null) for (File child : children) delete(child);
        Files.deleteIfExists(value.toPath());
    }
}
