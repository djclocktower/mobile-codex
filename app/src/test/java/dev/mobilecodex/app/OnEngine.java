package dev.mobilecodex.app;

import org.json.JSONObject;
import java.util.concurrent.*;
import static dev.mobilecodex.app.core.Json.obj;

/** What the engine does by itself or for Connections, run on its own queue. */
final class OnEngine {
    private OnEngine() {}
    static <V> V run(Engine engine, Callable<V> work) throws Exception { return engine.io.submit(work).get(5, TimeUnit.SECONDS); }
    /** What the screen is told about Codex. */
    static JSONObject codex(JSONObject state) throws Exception { return state.getJSONObject("agents").getJSONObject("codex"); }
    static void start(Engine engine) throws Exception { run(engine, () -> { engine.start(true); return null; }); }
    static JSONObject signIn(Engine engine) throws Exception { return run(engine, engine::beginLogin); }
    static void cancelSignIn(Engine engine) throws Exception { run(engine, () -> engine.cancelLogin(obj())); }
    static void signOut(Engine engine) throws Exception { run(engine, () -> { engine.logout(); return null; }); }
    static void stop(Engine engine) throws Exception { engine.stop(); run(engine, () -> null); }
}
