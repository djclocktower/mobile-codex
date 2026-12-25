package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.json.*;
import dev.mobilecodex.app.core.SessionStore;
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
    private File[] kept() { return context.getFilesDir().listFiles((folder, name) -> name.startsWith("sessions.json.recovery-")); }
    private void restart() { if (engine != null) engine.io.shutdownNow(); engine = new Engine(context); }
    @After public void cleanup() { engine.io.shutdownNow(); for (File left : context.getFilesDir().listFiles((folder, name) -> name.startsWith("sessions.json"))) left.delete(); }

    @Test public void aDamagedFileIsNotTouchedAndTheLastGoodCopyComesBackOnRequest() throws Exception {
        new SessionStore(file).save(array(
            obj("id", "one", "title", "First", "messages", array(obj("id", "m", "role", "assistant", "status", "streaming", "text", "half"))),
            obj("id", "two", "title", "Second", "messages", array()), obj("id", "gone", "deletionPending", true)));
        Files.write(file.toPath(), DAMAGED); restart();
        JSONObject recovery = state().getJSONObject("recovery");
        assertEquals("a deleted chat does not count", 2, recovery.getInt("chats"));
        OnEngine.stop(engine);
        assertThrows(ExecutionException.class, () -> call(engine, "chat.send", obj("text", "must not replace", "threadId", "")));
        assertThrows("only the copy that was shown", ExecutionException.class, () -> call(engine, "sessions.recover", obj("copy", "0".repeat(64))));
        assertArrayEquals(DAMAGED, Files.readAllBytes(file.toPath())); assertEquals(0, kept().length);

        call(engine, "sessions.recover", obj("copy", recovery.getString("copy")));
        assertFalse(state().has("recovery")); assertEquals(2, state().getJSONArray("threads").length());
        assertEquals(1, kept().length); assertArrayEquals(DAMAGED, Files.readAllBytes(kept()[0].toPath()));
        call(engine, "chat.open", obj("id", "one"));
        assertFalse("a turn cut off by the damage is over", state().getJSONObject("thread").getJSONArray("messages").getJSONObject(0).getString("status").equals("streaming"));
        call(engine, "chat.rename", obj("id", "two", "title", "Saved again")); restart();
        assertFalse(state().has("recovery")); assertTrue(state().getJSONArray("threads").toString().contains("Saved again"));
        assertThrows("nothing to restore", ExecutionException.class, () -> call(engine, "sessions.recover", obj("copy", recovery.getString("copy"))));
    }
    @Test public void withoutAGoodCopyTheUserCanStartWithAnEmptyList() throws Exception {
        Files.write(file.toPath(), DAMAGED); restart();
        assertEquals("{\"copy\":\"\",\"chats\":0}", state().getJSONObject("recovery").toString());
        call(engine, "sessions.recover", obj("copy", ""));
        assertFalse(state().has("recovery")); assertArrayEquals(DAMAGED, Files.readAllBytes(kept()[0].toPath()));
        restart(); assertFalse(state().has("recovery")); assertEquals(0, state().getJSONArray("threads").length());
    }
}
