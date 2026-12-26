package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import dev.mobilecodex.app.core.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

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
        JSONObject view = copy(checkpoint); view.remove("others"); // Kept by earlier versions.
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
    CompletableFuture<String> begin(String key) { return begin(key, null); }
    /** @param earlier a checkpoint to go on with, if nothing else changed in the project since then, or null */
    CompletableFuture<String> begin(String key, JSONObject earlier) {
        JSONObject former = earlier == null ? null : copy(earlier);
        CompletableFuture<String> ready = new CompletableFuture<>();
        File root = engine.documents.directory(key);
        if (root == null) { ready.complete(""); return ready; }
        worker.execute(() -> {
            try {
                boolean same = former != null && checkpoints.untouched(key, root, former);
                String id = same ? former.optString("id") : checkpoints.begin(key, root);
                if (!ready.complete(id) && !same) checkpoints.drop(key, id);
            }
            catch (Exception unavailable) { ready.complete(""); }
        });
        engine.timer.schedule(() -> ready.complete(""), PATIENCE, TimeUnit.SECONDS);
        return ready;
    }
    /**
     * Notes what a turn or a team's run changed, once everything it started has ended. Its messages carry the checkpoint's id as {@code snapshot} until then.
     * @param run the team's run, which then gets the checkpoint; otherwise the message does
     * @param settled commands that may still be ending
     */
    void settle(String local, String id, String run, String message, Collection<HostCommand> settled) {
        JSONObject chat = engine.session(local); String key = chat == null ? "" : chat.optString("workspaceKey"); File root = engine.documents.directory(key);
        if (id.isEmpty() || root == null) return;
        JSONObject answer = row(chat, "messages", message);
        if (answer != null) put(answer, "snapshot", id);
        Footprint footprint = footprint(key, id, run);
        worker.execute(() -> {
            JSONObject checkpoint;
            try {
                for (HostCommand command : settled) command.await(3);
                checkpoint = checkpoints.end(key, root, id, footprint);
            } catch (Exception unavailable) { return; } // The turn stays without an undo; the next start tries again.
            engine.later(() -> {
                JSONObject now = engine.session(local), owner = row(now, "runs", run) == null ? row(now, "messages", message) : row(now, "runs", run);
                JSONArray messages = now == null ? new JSONArray() : now.optJSONArray("messages");
                for (int i = 0; i < messages.length(); i++) if (id.equals(messages.optJSONObject(i).optString("snapshot"))) messages.optJSONObject(i).remove("snapshot");
                if (owner == null || checkpoint == null) { engine.persistSoon(); return; }
                put(owner, "checkpoint", checkpoint);
                engine.persist(); engine.publish(); engine.event("files.changed", obj("projectKey", key));
                // This turn may have changed files that an earlier one could still undo.
                refresh(now);
            });
        });
    }
    private static JSONObject row(JSONObject chat, String list, String id) {
        JSONArray rows = chat == null ? null : chat.optJSONArray(list);
        for (int i = 0; rows != null && i < rows.length(); i++) if (id.equals(rows.optJSONObject(i).optString("id"))) return rows.optJSONObject(i);
        return null;
    }
    /** What the turn did, and what others in the same project did while it worked. */
    private Footprint footprint(String key, String id, String run) {
        Footprint out = new Footprint(); long began = Checkpoints.began(id);
        for (JSONObject row : engine.rows()) {
            // What a chat did since then was saved since then, unless it is still in memory.
            JSONObject chat = !row.optString("workspaceKey").equals(key) || engine.store.loaded(row.optString("id")) == null && engine.store.time(row.optString("id")) < began ? null : engine.session(row.optString("id"));
            JSONArray messages = chat == null ? null : chat.optJSONArray("messages");
            for (int i = 0; messages != null && i < messages.length(); i++) {
                JSONObject message = messages.optJSONObject(i); boolean mine = id.equals(message.optString("snapshot")) || !run.isEmpty() && run.equals(message.optString("runId"));
                if (mine || message.optString("role").equals("assistant") && (message.optLong("endedAt") == 0 ? message.optString("status").equals("streaming") : message.optLong("endedAt") >= began)) out.add(message, mine);
            }
        }
        return out;
    }
    /** Finishes the checkpoints of turns in these chats that were cut off when the app ended. */
    void recover(Collection<JSONObject> rows) {
        for (JSONObject row : rows) {
            JSONObject chat = row.optBoolean("unfinished") && !row.optBoolean("deletionPending") ? engine.session(row.optString("id")) : null; if (chat == null) continue;
            JSONArray messages = chat.optJSONArray("messages"); Map<String, JSONObject> open = new LinkedHashMap<>();
            for (int i = 0; messages != null && i < messages.length(); i++) if (!messages.optJSONObject(i).optString("snapshot").isEmpty()) open.put(messages.optJSONObject(i).optString("snapshot"), messages.optJSONObject(i));
            open.forEach((id, last) -> settle(chat.optString("id"), id, last.optString("runId"), last.optString("id"), List.of()));
        }
    }
    /** Forgets the checkpoints that no chat has any more. Only at the start, when no turn is about to add one. */
    void tidy() {
        Map<String, Set<String>> used = new HashMap<>(); JSONArray projects = engine.documents.projects();
        for (int i = 0; i < projects.length(); i++) used.put(projects.optJSONObject(i).optString("key"), new HashSet<>());
        for (JSONObject row : engine.fullRows()) used.computeIfAbsent(row.optString("workspaceKey"), key -> new HashSet<>()).addAll(Chats.strings(row.optJSONArray("checkpoints")));
        worker.execute(() -> { try { checkpoints.keep(used); } catch (Exception later) { /* Tried again at the next start. */ } });
    }
    /** Follows a project while several agents change it. Only the worker touches {@code last}. */
    static final class Watch {
        final String key; final CompletableFuture<String> since;
        private Checkpoints.Look last = new Checkpoints.Look("", System.currentTimeMillis(), Set.of());
        Watch(String key, CompletableFuture<String> since) { this.key = key; this.since = since; }
    }
    /**
     * Finds out which files changed since the last look.
     * @param settled commands that may still be ending
     * @param done gets the files on the engine's thread, with the time each was written (0 when it is gone), and the time of that last look; none when it cannot be told
     */
    void look(Watch watch, Collection<HostCommand> settled, BiConsumer<Map<String, Long>, Long> done) {
        File root = engine.documents.directory(watch.key); String id = watch.since.getNow("");
        worker.execute(() -> {
            Map<String, Long> changed = new LinkedHashMap<>(); long before = watch.last.at();
            if (root != null && !id.isEmpty()) try {
                for (HostCommand command : settled) command.await(3);
                String tree = watch.last.tree();
                // A file that is written during the look may be seen as it was before: then its time says nothing, and it is looked at again.
                for (int tries = 0; tries == 0 || tries < 3 && changed.values().stream().anyMatch(time -> time >= watch.last.at()); tries++) {
                    watch.last = checkpoints.look(watch.key, root, id, tree); changed.clear();
                    for (String path : watch.last.changed()) changed.put(path, new File(root, path).lastModified());
                }
            }
            catch (Exception unavailable) { /* Then nobody is told. */ }
            engine.later(() -> done.accept(changed, before));
        });
    }
    /** The folder at one moment, and what changed until then as an agent reads it. Both are empty when that cannot be told. */
    record Shown(String tree, String changes) {}
    /**
     * What happened to these files since an earlier tree, or since the watch began when {@code from} is empty.
     * Without files it only remembers the moment. Whoever waits for it never waits long.
     */
    CompletableFuture<Shown> changes(Watch watch, String from, Collection<String> paths) {
        CompletableFuture<Shown> ready = new CompletableFuture<>(); Shown unknown = new Shown("", "");
        File root = engine.documents.directory(watch.key); String id = watch.since.getNow("");
        if (root == null || id.isEmpty()) { ready.complete(unknown); return ready; }
        List<String> files = List.copyOf(paths);
        worker.execute(() -> {
            if (ready.isDone()) return;
            try { String tree = checkpoints.tree(watch.key, root); ready.complete(new Shown(tree, ChangeText.of(checkpoints.between(watch.key, id, from, tree, files)))); }
            catch (Exception unavailable) { ready.complete(unknown); }
        });
        engine.timer.schedule(() -> ready.complete(unknown), PATIENCE, TimeUnit.SECONDS);
        return ready;
    }
    /** Finds out again which turns of this chat can be undone. */
    void refresh(JSONObject session) {
        if (session == null) return;
        String key = session.optString("workspaceKey"), local = session.optString("id"); File root = engine.documents.directory(key);
        List<JSONObject> shown = new ArrayList<>();
        for (JSONObject checkpoint : all(session)) shown.add(copy(checkpoint));
        if (root == null || shown.isEmpty()) return;
        worker.execute(() -> {
            List<String> changed = new ArrayList<>();
            for (JSONObject checkpoint : shown.subList(Math.max(0, shown.size() - SHOWN), shown.size())) {
                Boolean now = checkpoints.current(key, root, checkpoint);
                if (!now.equals(current.put(checkpoint.optString("id"), now))) changed.add(checkpoint.optString("id"));
            }
            if (!changed.isEmpty()) engine.later(() -> { engine.publish(); for (String id : changed) tell(local, id); });
        });
    }
    /** Snapshots only carry the last messages, but the reader may have older ones on the screen. */
    private void tell(String local, String id) {
        JSONObject checkpoint = find(local, id);
        if (checkpoint != null) engine.event("checkpoint.changed", obj("threadId", local, "checkpoint", view(checkpoint)));
    }
    void diff(String id, String path, Engine.Reply reply) throws IOException {
        JSONObject session = owner(id), checkpoint = copy(find(session, id)); String key = session.optString("workspaceKey");
        worker.execute(() -> { try { reply.complete(obj("diff", checkpoints.diff(key, checkpoint, path)), null); } catch (Exception error) { reply.complete(null, error); } });
    }
    /**
     * Undoes the turn, or brings an undone one back.
     * @param all also the files that no step of the turn explains
     */
    void restore(String id, boolean redo, boolean all, Engine.Reply reply) throws IOException {
        JSONObject session = owner(id), checkpoint = copy(find(session, id)); String key = session.optString("workspaceKey");
        if (checkpoint.optBoolean("undone") != redo) { reply.complete(obj("ok", true), null); return; }
        if (engine.turns.working(key)) throw new IOException(t("An agent is working in this project. Wait until it is done or stop it first."));
        File root = engine.documents.directory(key);
        if (root == null) throw new IOException(t("This project's folder cannot be found."));
        if (!redo) put(checkpoint, "all", all);
        worker.execute(() -> {
            try { checkpoints.restore(key, root, checkpoint); }
            catch (Exception error) { engine.later(() -> refresh(engine.session(session.optString("id")))); reply.complete(null, error); return; }
            engine.later(() -> {
                JSONObject stored = find(session.optString("id"), id);
                if (stored != null) { put(stored, "undone", !redo); put(stored, "all", checkpoint.optBoolean("all")); }
                engine.persist(); refresh(engine.session(session.optString("id"))); engine.publish(); tell(session.optString("id"), id);
                engine.event("files.changed", obj("projectKey", key));
                reply.complete(obj("ok", true), null);
            });
        });
    }
    void drop(JSONObject session) {
        String key = session.optString("workspaceKey"); Set<String> ids = ids(session);
        worker.execute(() -> { for (String id : ids) try { checkpoints.drop(key, id); } catch (Exception gone) { /* Nothing left to remove. */ } });
    }
    void forget(String key) { worker.execute(() -> { try { checkpoints.forget(key); } catch (IOException left) { /* Removed with the app's data. */ } }); }

    /** Also those of turns that are not finished. */
    static Set<String> ids(JSONObject session) {
        Set<String> ids = new LinkedHashSet<>(); JSONArray messages = session.optJSONArray("messages");
        for (JSONObject checkpoint : all(session)) ids.add(checkpoint.optString("id"));
        for (int i = 0; messages != null && i < messages.length(); i++) if (messages.optJSONObject(i) != null && !messages.optJSONObject(i).optString("snapshot").isEmpty()) ids.add(messages.optJSONObject(i).optString("snapshot"));
        return ids;
    }
    private JSONObject owner(String id) throws IOException {
        JSONObject chat = engine.owner("checkpoints", id);
        if (chat != null && find(chat, id) != null) return chat;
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
