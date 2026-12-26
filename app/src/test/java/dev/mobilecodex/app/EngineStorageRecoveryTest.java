package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.json.*;
import dev.mobilecodex.app.core.Utf8Files;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class EngineStorageRecoveryTest {
    private static final byte[] DAMAGED = {'[', '{', 'x', 0, (byte) 0xff, '\n'};
    private final Context context = RuntimeEnvironment.getApplication();
    private final File file = new File(context.getFilesDir(), "sessions.json");
    private Engine engine;
    private static JSONObject call(Engine engine, String method, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        engine.handle(method, args, (result, error) -> { if (error != null) future.completeExceptionally(error); else future.complete(result); });
        return future.get(5, TimeUnit.SECONDS);
    }
    private JSONObject state() throws Exception { return call(engine, "state", obj()); }
    private File chat(String id) { return new File(SavedChats.folder(context), "chat-" + id + ".json"); }
    private void restart() { if (engine != null) engine.io.shutdownNow(); engine = new Engine(context); }
    @Before public void clear() { SavedChats.clear(context); }
    @After public void cleanup() { engine.io.shutdownNow(); SavedChats.clear(context); }
    private void copyOfTheOldFile(JSONArray chats) throws Exception {
        StringBuilder sum = new StringBuilder(); for (byte b : java.security.MessageDigest.getInstance("SHA-256").digest(chats.toString().getBytes("UTF-8"))) sum.append(String.format("%02x", b & 255));
        Utf8Files.write(new File(context.getFilesDir(), "sessions.json.last-good").toPath(), obj("sha256", sum.toString(), "sessions", chats.toString()).toString());
    }

    @Test public void aDamagedFileIsNotTouchedAndTheLastGoodCopyComesBackOnRequest() throws Exception {
        copyOfTheOldFile(array(
            obj("id", "one", "title", "First", "messages", array(obj("id", "m", "role", "assistant", "status", "streaming", "text", "half"))),
            obj("id", "two", "title", "Second", "messages", array()), obj("id", "gone", "deletionPending", true)));
        Files.write(file.toPath(), DAMAGED); restart();
        JSONObject recovery = state().getJSONObject("recovery");
        assertEquals("list", recovery.getString("reason")); assertEquals("a deleted chat does not count", 2, recovery.getInt("chats"));
        OnEngine.stop(engine);
        assertThrows(ExecutionException.class, () -> call(engine, "chat.send", obj("text", "must not replace", "threadId", "")));
        assertThrows("only the copy that was shown", ExecutionException.class, () -> call(engine, "sessions.recover", obj("copy", "0".repeat(64))));

        call(engine, "sessions.recover", obj("copy", recovery.getString("copy")));
        assertFalse(state().has("recovery")); assertEquals(2, state().getJSONArray("threads").length()); assertArrayEquals(DAMAGED, Files.readAllBytes(file.toPath()));
        call(engine, "chat.open", obj("id", "one"));
        assertFalse("a turn cut off by the damage is over", state().getJSONObject("thread").getJSONArray("messages").getJSONObject(0).getString("status").equals("streaming"));
        call(engine, "chat.rename", obj("id", "two", "title", "Saved again")); restart();
        assertFalse(state().has("recovery")); assertTrue(state().getJSONArray("threads").toString().contains("Saved again"));
        assertThrows("nothing to restore", ExecutionException.class, () -> call(engine, "sessions.recover", obj("copy", recovery.getString("copy"))));
    }
    @Test public void withoutAGoodCopyTheUserCanStartWithAnEmptyList() throws Exception {
        Files.write(file.toPath(), DAMAGED); restart();
        assertEquals("", state().getJSONObject("recovery").getString("copy"));
        call(engine, "sessions.recover", obj("copy", ""));
        assertFalse(state().has("recovery")); assertArrayEquals(DAMAGED, Files.readAllBytes(file.toPath()));
        restart(); assertFalse(state().has("recovery")); assertEquals(0, state().getJSONArray("threads").length());
    }
    @Test public void withADamagedChatEverythingElseGoesOn() throws Exception {
        SavedChats.old(context, array(obj("id", "one", "title", "First", "messages", array(obj("id", "m", "role", "user", "text", "hello"))), obj("id", "two", "title", "Second", "messages", array())).toString()); restart();
        call(engine, "chat.rename", obj("id", "one", "title", "Before")); call(engine, "chat.rename", obj("id", "one", "title", "After")); Files.write(chat("one").toPath(), DAMAGED); restart();
        JSONObject state = state(), recovery = state.getJSONObject("recovery"); assertEquals("chats", recovery.getString("reason")); assertEquals("After", recovery.getJSONArray("damaged").getString(0)); assertEquals(1, state.getJSONArray("threads").length());
        ExecutionException error = assertThrows(ExecutionException.class, () -> call(engine, "chat.open", obj("id", "one"))); assertTrue(error.getCause().getMessage().contains("Restore it first"));
        call(engine, "chat.open", obj("id", "two")); call(engine, "chat.rename", obj("id", "two", "title", "Still works")); assertEquals("two", state().getString("threadId"));
        call(engine, "sessions.recover", obj("copy", recovery.getString("copy"))); state = state(); assertFalse(state.has("recovery")); assertEquals("the open chat stays open", "two", state.getString("threadId")); assertEquals(2, state.getJSONArray("threads").length());
        call(engine, "chat.open", obj("id", "one")); assertEquals("Before", state().getJSONObject("thread").getString("title")); assertEquals("hello", state().getJSONObject("thread").getJSONArray("messages").getJSONObject(0).getString("text"));
    }
    @Test public void onlyTheOpenChatStaysInMemory() throws Exception {
        SavedChats.old(context, array(obj("id", "one", "title", "First", "messages", array()), obj("id", "two", "title", "Second", "messages", array())).toString()); restart();
        state(); assertEquals(0, engine.store.loaded().size());
        call(engine, "chat.open", obj("id", "one")); call(engine, "chat.open", obj("id", "two")); call(engine, "chat.rename", obj("id", "one", "title", "Renamed"));
        engine.io.submit(engine::persist).get(5, TimeUnit.SECONDS); state();
        assertEquals(1, engine.store.loaded().size()); assertNotNull(engine.store.loaded("two")); assertTrue(state().getJSONArray("threads").toString().contains("Renamed"));
    }
}
