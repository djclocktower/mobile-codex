package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import dev.mobilecodex.app.core.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Takes the snapshots around each turn and goes back to them. Git works on its own thread, so the engine never waits for it. */
final class Rewind {
    /** How long a turn waits for its snapshot. Only the very first one of a huge project takes longer; that turn cannot be undone. */
    private static final int PATIENCE = 5, SHOWN = 40;
    private final Engine engine;
    private final Checkpoints checkpoints;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(work -> { Thread thread = new Thread(work, "checkpoints"); thread.setDaemon(true); return thread; });
    /** Whether the files of a checkpoint are still as it left them. */
    private final Map<String, Boolean> current = new ConcurrentHashMap<>();
    private final Set<String> preparing = ConcurrentHashMap.newKeySet();

    Rewind(Engine engine, Checkpoints checkpoints) { this.engine = engine; this.checkpoints = checkpoints; }

    /** The checkpoint as the screen shows it. */
    JSONObject view(JSONObject checkpoint) {
        JSONObject view = copy(checkpoint); view.remove("others");
        put(view, "canUndo", current.getOrDefault(checkpoint.optString("id"), checkpoint.optBoolean("canUndo")));
        return view;
    }
    /** Looks at the project ahead of the first message, which makes the snapshot before a turn quick. */
    void prepare(String key) {
        File root = engine.documents.directory(key);
        if (root == null || !preparing.add(key)) return;
        worker.execute(() -> {
            try { checkpoints.prepare(key, root); }
            catch (Exception unavailable) { /* The turn itself tries again. */ }
            finally { preparing.remove(key); }
        });
    }
    /** Completes with the checkpoint's id, or empty when there is none. */
    CompletableFuture<String> begin(String key) {
        CompletableFuture<String> ready = new CompletableFuture<>();
        File root = engine.documents.directory(key);
        if (root == null) { ready.complete(""); return ready; }
        worker.execute(() -> {
            try { String id = checkpoints.begin(key, root); if (!ready.complete(id)) checkpoints.drop(key, id); }
            catch (Exception unavailable) { ready.complete(""); }
        });
        engine.timer.schedule(() -> ready.complete(""), PATIENCE, TimeUnit.SECONDS);
        return ready;
    }
    /**
     * @param others files that other agents changed in the meantime
     * @param settled commands of the turn that may still be ending
     * @param done gets the finished checkpoint on the engine's thread, unless nothing changed
     */
    void end(String key, String id, Set<String> others, Collection<HostCommand> settled, Consumer<JSONObject> done) {
        File root = engine.documents.directory(key);
        if (id.isEmpty() || root == null) return;
        worker.execute(() -> {
            try {
                for (HostCommand command : settled) command.await(3);
                JSONObject checkpoint = checkpoints.end(key, root, id, others);
                if (checkpoint != null) engine.later(() -> done.accept(checkpoint));
            } catch (Exception unavailable) { /* The turn stays without an undo. */ }
        });
    }
    /** Finds out again which turns of this chat can be undone. */
    void refresh(JSONObject session) {
        if (session == null) return;
        String key = session.optString("workspaceKey"); File root = engine.documents.directory(key);
        List<JSONObject> shown = new ArrayList<>();
        for (JSONObject checkpoint : all(session)) shown.add(copy(checkpoint));
        if (root == null || shown.isEmpty()) return;
        worker.execute(() -> {
            boolean changed = false;
            for (JSONObject checkpoint : shown.subList(Math.max(0, shown.size() - SHOWN), shown.size())) {
                Boolean now = checkpoints.current(key, root, checkpoint);
                changed |= !now.equals(current.put(checkpoint.optString("id"), now));
            }
            if (changed) engine.later(engine::publish);
        });
    }
    void diff(String id, String path, Engine.Reply reply) throws IOException {
        JSONObject session = owner(id), checkpoint = copy(find(session, id)); String key = session.optString("workspaceKey");
        worker.execute(() -> { try { reply.complete(obj("diff", checkpoints.diff(key, checkpoint, path)), null); } catch (Exception error) { reply.complete(null, error); } });
    }
    /** Undoes the turn, or brings an undone one back. */
    void restore(String id, boolean redo, Engine.Reply reply) throws IOException {
        JSONObject session = owner(id), checkpoint = copy(find(session, id)); String key = session.optString("workspaceKey");
        if (checkpoint.optBoolean("undone") != redo) { reply.complete(obj("ok", true), null); return; }
        if (engine.turns.working(key)) throw new IOException(t("An agent is working in this project. Wait until it is done or stop it first."));
        File root = engine.documents.directory(key);
        if (root == null) throw new IOException(t("This project's folder cannot be found."));
        worker.execute(() -> {
            try { checkpoints.restore(key, root, checkpoint); }
            catch (Exception error) { engine.later(() -> refresh(engine.session(session.optString("id")))); reply.complete(null, error); return; }
            engine.later(() -> {
                JSONObject stored = find(session.optString("id"), id);
                if (stored != null) put(stored, "undone", !redo);
                engine.persist(); refresh(engine.session(session.optString("id"))); engine.publish();
                engine.event("files.changed", obj("projectKey", key));
                reply.complete(obj("ok", true), null);
            });
        });
    }
    void drop(JSONObject session) {
        String key = session.optString("workspaceKey"); List<String> ids = new ArrayList<>();
        for (JSONObject checkpoint : all(session)) ids.add(checkpoint.optString("id"));
        worker.execute(() -> { for (String id : ids) try { checkpoints.drop(key, id); } catch (Exception gone) { /* Nothing left to remove. */ } });
    }
    void forget(String key) { worker.execute(() -> { try { checkpoints.forget(key); } catch (IOException left) { /* Removed with the app's data. */ } }); }

    private JSONObject owner(String id) throws IOException {
        for (JSONObject session : engine.chats()) if (find(session, id) != null) return session;
        throw new IOException(t("These changes are no longer available."));
    }
    private JSONObject find(String local, String id) { JSONObject session = engine.session(local); return session == null ? null : find(session, id); }
    private static JSONObject find(JSONObject session, String id) {
        for (JSONObject checkpoint : all(session)) if (id.equals(checkpoint.optString("id"))) return checkpoint;
        return null;
    }
    /** Turns carry one, and so do team runs. */
    private static List<JSONObject> all(JSONObject session) {
        List<JSONObject> out = new ArrayList<>();
        for (String list : List.of("messages", "runs")) {
            JSONArray rows = session.optJSONArray(list);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject checkpoint = rows.optJSONObject(i) == null ? null : rows.optJSONObject(i).optJSONObject("checkpoint");
                if (checkpoint != null) out.add(checkpoint);
            }
        }
        return out;
    }
}
