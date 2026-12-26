package dev.mobilecodex.app;

import static dev.mobilecodex.app.Turns.list;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import dev.mobilecodex.app.core.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** The chats and projects as the screen shows them, and what the user does with them. Runs on the engine's thread. */
final class Chats {
    /** One page of messages: enough to fill the screen, small enough to be sent often. */
    private static final int PAGE = 40, PAGE_SIZE = 1_000_000, BRANCH_AGE = 3_000;
    private static final Set<String> STATES = Set.of("streaming", "complete", "interrupted", "error"), ACCESS = Set.of("read", "ask", "full");
    private static final List<String> SHOWN = List.of("id", "role", "createdAt", "endedAt", "error", "text", "parts", "to", "runId", "taskId", "phase");
    private final Engine engine;
    private final ProjectGit git;
    private final GitHub github;
    private final ExecutorService worker = thread(), network = thread();
    private static ExecutorService thread() { return Executors.newSingleThreadExecutor(work -> { Thread thread = new Thread(work, "project-git"); thread.setDaemon(true); return thread; }); }
    private record Branch(String name, String repo, long read) {}
    private final Map<String, Branch> branches = new HashMap<>();

    Chats(Engine engine, GitHub github) { this.engine = engine; this.github = github; git = github.git; }

    // ---- What the screen shows ------------------------------------------------------------------

    /** Adds the chats, the projects and what waits for the user to a snapshot. */
    void addTo(JSONObject snapshot) {
        JSONObject chat = engine.session(engine.threadId);
        put(snapshot, "projects", projects()); put(snapshot, "project", engine.documents.key().isEmpty() ? null : project(engine.documents.key()));
        put(snapshot, "threads", threads()); put(snapshot, "thread", chat == null ? null : thread(chat)); put(snapshot, "draft", draft());
        put(snapshot, "approvals", copy(engine.turns.approvals.view()));
    }
    private JSONArray projects() {
        JSONArray out = new JSONArray(), known = engine.documents.projects();
        for (int i = 0; i < known.length(); i++) out.put(view(known.optJSONObject(i)));
        return out;
    }
    private JSONObject project(String key) {
        JSONArray known = engine.documents.projects();
        for (int i = 0; i < known.length(); i++) if (known.optJSONObject(i).optString("key").equals(key)) return view(known.optJSONObject(i));
        return null;
    }
    private JSONObject view(JSONObject project) {
        String key = project.optString("key"); File root = engine.documents.directory(key); Branch branch = branches.get(key);
        if (branch == null || System.currentTimeMillis() - branch.read > BRANCH_AGE)
            branches.put(key, branch = new Branch(root == null ? null : ProjectGit.branch(root), GitHub.repository(root), System.currentTimeMillis()));
        return obj("key", key, "name", project.optString("name"), "path", root == null ? "" : root.getPath(), "available", project.optBoolean("available"),
            "git", branch.name != null, "branch", branch.name == null ? "" : branch.name, "repo", branch.repo);
    }
    private JSONArray threads() {
        List<JSONObject> rows = new ArrayList<>();
        for (JSONObject row : engine.rows()) {
            String id = row.optString("id"), status = engine.turns.approvals.waiting(id) ? "approval" : engine.working(id) ? "working" : row.optString("news", "idle");
            rows.add(0, obj("id", id, "title", row.optString("title"), "projectKey", row.optString("workspaceKey"), "updatedAt", row.optLong("updatedAt"), "members", copy(row.optJSONArray("members")), "status", status));
        }
        rows.sort(Comparator.comparingLong((JSONObject row) -> row.optLong("updatedAt")).reversed());
        return new JSONArray(rows);
    }
    /** What the list of chats shows of a chat, and what is needed to find it. */
    JSONObject head(JSONObject chat) {
        JSONObject row = obj("id", chat.optString("id"), "title", chat.optString("title"), "workspaceKey", chat.optString("workspaceKey"), "workspace", chat.optString("workspace"), "codexThreadId", Engine.codexThreadId(chat),
            "updatedAt", updated(chat), "members", new JSONArray(members(chat)));
        for (String name : List.of("news", "deletionPending")) if (chat.has(name)) put(row, name, chat.opt(name));
        return row;
    }
    /** The chat's row in the index: also what others look for in it, so that they need not read it. */
    JSONObject row(JSONObject chat) {
        JSONObject row = head(chat); boolean unfinished = false; JSONArray messages = chat.optJSONArray("messages"), runs = chat.optJSONArray("runs"), queued = chat.optJSONArray("queued");
        for (int i = 0; messages != null && i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            unfinished |= message != null && (message.optString("status").equals("streaming") || message.optString("imageStatus").equals("generating") || !message.optString("snapshot").isEmpty());
        }
        for (int i = 0; runs != null && i < runs.length(); i++) unfinished |= runs.optJSONObject(i) != null && runs.optJSONObject(i).optLong("endedAt") == 0;
        if (unfinished) put(row, "unfinished", true);
        put(row, "checkpoints", new JSONArray(Rewind.ids(chat))); put(row, "runs", ids(runs)); put(row, "queued", ids(queued)); put(row, "files", new JSONArray(engine.leftovers().known(chat)));
        return row;
    }
    private static JSONArray ids(JSONArray rows) {
        JSONArray out = new JSONArray();
        for (int i = 0; rows != null && i < rows.length(); i++) if (rows.optJSONObject(i) != null) out.put(rows.optJSONObject(i).optString("id"));
        return out;
    }
    static boolean has(JSONObject row, String list, String id) { return strings(row.optJSONArray(list)).contains(id); }
    private static long updated(JSONObject chat) {
        JSONArray messages = chat.optJSONArray("messages");
        JSONObject last = messages == null || messages.length() == 0 ? null : messages.optJSONObject(messages.length() - 1);
        return chat.optLong("updatedAt", last == null ? 0 : last.optLong("createdAt"));
    }
    private JSONObject thread(JSONObject chat) {
        JSONArray queued = new JSONArray(), waiting = list(chat, "queued"), messages = list(chat, "messages"); List<String> members = members(chat);
        for (int i = 0; i < waiting.length(); i++) { JSONObject row = copy(waiting.optJSONObject(i)); row.remove("createdAt"); queued.put(row); }
        JSONObject page = page(messages, messages.length());
        return obj("id", chat.optString("id"), "title", chat.optString("title"), "projectKey", chat.optString("workspaceKey"), "members", new JSONArray(members), "lead", members.get(0),
            "access", access(chat), "working", engine.working(chat.optString("id")), "messages", page.remove("messages"), "history", page,
            "runs", runs(chat), "queued", queued);
    }
    private JSONArray runs(JSONObject chat) {
        JSONArray out = new JSONArray(), saved = list(chat, "runs");
        for (int i = 0; i < saved.length(); i++) {
            JSONObject run = copy(saved.optJSONObject(i)); out.put(run);
            if (run.optJSONObject("checkpoint") != null) put(run, "checkpoint", engine.rewind.view(run.optJSONObject("checkpoint")));
        }
        return out;
    }
    /** The messages before this position, as many as one page holds. */
    private JSONObject page(JSONArray messages, int end) {
        int start = end; long size = 0;
        while (start > 0 && end - start < PAGE && (start == end || size < PAGE_SIZE)) size += weight(messages.optJSONObject(--start));
        JSONArray out = new JSONArray();
        for (int i = start; i < end; i++) out.put(message(messages.optJSONObject(i)));
        return obj("messages", out, "hasMore", start > 0, "beforeId", start == end ? "" : messages.optJSONObject(start).optString("id"));
    }
    private static long weight(JSONObject message) {
        long size = message.optString("text").length(); JSONArray parts = message.optJSONArray("parts");
        for (int i = 0; parts != null && i < parts.length(); i++) for (String field : List.of("text", "output", "diff")) size += parts.optJSONObject(i).optString(field).length();
        return size;
    }
    /** A message as the screen draws it, including those that older versions saved. */
    private JSONObject message(JSONObject saved) {
        JSONObject view = obj();
        for (String name : SHOWN) if (saved.has(name)) put(view, name, saved.opt(name));
        view = copy(view);
        String status = saved.optString("status"); boolean user = saved.optString("role").equals("user");
        put(view, "status", STATES.contains(status) ? status : "complete");
        if (!user) put(view, "agent", Handoff.author(saved));
        if (saved.optString("kind").equals("image") && !saved.has("parts"))
            put(view, "parts", array(obj("id", saved.optString("id") + "-image", "type", "image", "images", list(copy(saved), "images"), "state", saved.optString("imageStatus", "completed"), "error", saved.optString("imageError"))));
        if (saved.optJSONArray("attachments") != null) put(view, "attachments", attachments(saved.optJSONArray("attachments")));
        if (saved.optJSONObject("checkpoint") != null) put(view, "checkpoint", engine.rewind.view(saved.optJSONObject("checkpoint")));
        return view;
    }
    static JSONArray attachments(JSONArray files) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.optJSONObject(i);
            if (file != null) out.put(obj("id", file.optString("id"), "name", file.optString("name"), "mime", file.optString("mime"), "size", file.optLong("size"),
                "image", file.opt("image") instanceof Boolean known ? known : file.optJSONObject("image") != null));
        }
        return out;
    }

    // ---- Who answers, and what they may do --------------------------------------------------------

    /** The agents of a chat, the lead first. */
    List<String> members(JSONObject chat) {
        List<String> members = strings(chat.optJSONArray("members"));
        if (members.isEmpty()) for (String agent : AgentGroup.participants(chat)) if (Turns.AGENTS.contains(agent)) members.add(agent);
        return leadFirst(members, chat.optString("lead"));
    }
    private static List<String> leadFirst(List<String> members, String lead) { if (members.remove(lead)) members.add(0, lead); return members; }
    /** What the chat's agents may do. Chats from before this was a choice ask, unless the user had allowed everything. */
    String access(JSONObject chat) { String access = chat.optString("access"); return ACCESS.contains(access) ? access : defaultAccess(); }
    private String defaultAccess() {
        var settings = engine.context.getSharedPreferences("settings", 0);
        return settings.getBoolean("fullTeamAccess", false) ? "full" : settings.getString("permissions", "").equals("read-only") ? "read" : "ask";
    }
    /** The setup of the next new chat: what the user chose last, as far as it is still connected. */
    JSONObject draft() {
        JSONObject saved = parse(engine.context.getSharedPreferences("chat", 0).getString("draft", "{}"));
        List<String> members = strings(saved.optJSONArray("members")), connected = new ArrayList<>(Turns.AGENTS);
        members.removeIf(agent -> Boolean.FALSE.equals(engine.connected(agent)));
        connected.removeIf(agent -> !Boolean.TRUE.equals(engine.connected(agent)));
        if (members.isEmpty()) members = connected;
        leadFirst(members, saved.optString("lead"));
        return obj("members", new JSONArray(members), "lead", members.isEmpty() ? "" : members.get(0), "access", access(saved));
    }
    private void setup(JSONObject args) throws IOException {
        JSONObject chat = engine.session(engine.threadId), now = chat == null ? draft() : obj("members", new JSONArray(members(chat)), "lead", members(chat).get(0), "access", access(chat));
        List<String> members = args.has("members") ? strings(args.optJSONArray("members")) : strings(now.optJSONArray("members"));
        if (members.isEmpty()) throw new IOException(t("Choose at least one agent."));
        for (String agent : members) if (!Turns.AGENTS.contains(agent)) throw new IOException(t("Unsupported agent."));
            else if (Boolean.FALSE.equals(engine.connected(agent)) && !strings(now.optJSONArray("members")).contains(agent)) throw new IOException(Turns.name(agent) + " is not connected. Connect it in Settings.");
        String access = args.optString("access", now.optString("access")), lead = leadFirst(members, args.optString("lead", now.optString("lead"))).get(0);
        if (!ACCESS.contains(access)) throw new IOException(t("Invalid permission."));
        JSONObject target = chat == null ? obj() : chat;
        put(target, "members", new JSONArray(members)); put(target, "lead", lead); put(target, "access", access);
        if (chat == null) engine.context.getSharedPreferences("chat", 0).edit().putString("draft", target.toString()).apply(); else { engine.persist(); engine.turns.accessChanged(chat.optString("id")); }
    }
    /** Starts a chat in the open project with the draft's setup. */
    JSONObject create(String title) throws IOException {
        JSONObject draft = draft(); String line = title.strip().split("\\R", 2)[0], key = engine.documents.key();
        if (draft.optJSONArray("members").length() == 0) throw new IOException(t("Connect an agent first."));
        return obj("id", "local-" + UUID.randomUUID(), "sessionVersion", 2, "codexThreadId", "", "title", line.length() > 60 ? line.substring(0, 60) + "…" : line,
            "workspaceKey", key, "workspace", key.isEmpty() ? "" : engine.documents.workspace().optString("name"), "members", draft.opt("members"), "lead", draft.opt("lead"), "access", draft.opt("access"),
            "messages", new JSONArray(), "createdAt", System.currentTimeMillis(), "imageHistoryVersion", 1);
    }
    static List<String> strings(JSONArray values) {
        List<String> out = new ArrayList<>();
        for (int i = 0; values != null && i < values.length(); i++) if (!out.contains(values.optString(i))) out.add(values.optString(i));
        return out;
    }

    // ---- What the user does -----------------------------------------------------------------------

    /** False when this is not an action on chats or projects. */
    boolean handle(String action, JSONObject args, Engine.Reply reply) throws Exception {
        JSONObject result = obj("ok", true);
        switch (action) {
            case "chat.new" -> open(args.optString("projectKey"));
            case "chat.open" -> show(args.getString("id"));
            case "chat.setup" -> { setup(args); engine.publish(); }
            case "chat.send" -> put(result, "threadId", engine.turns.send(args));
            case "chat.stop" -> { engine.turns.stop(args.getString("threadId")); engine.publish(); }
            case "chat.unqueue" -> { if (!engine.turns.unqueue(args.getString("id"))) throw new IOException(t("This message was already sent.")); }
            case "chat.history" -> result = history(args.getString("beforeId"));
            case "team.note" -> engine.turns.teams.note(args.getString("runId"), args.getString("to"), args.getString("text"));
            case "team.stopTask" -> engine.turns.teams.stopTask(args.getString("runId"), args.getString("taskId"));
            case "team.retryTask" -> engine.turns.teams.retryTask(args.getString("runId"), args.getString("taskId"));
            case "approval.respond" -> { engine.turns.approvals.respond(args.getString("id"), args.getString("decision"), args.optJSONObject("answers"), args.optString("note")); engine.publish(); }
            case "checkpoint.diff" -> { engine.rewind.diff(args.getString("id"), args.getString("path"), reply); return true; }
            case "checkpoint.undo", "checkpoint.redo" -> { engine.rewind.restore(args.getString("id"), action.endsWith("redo"), args.optBoolean("all"), reply); return true; }
            case "project.open" -> { open(args.optString("key")); result = opened(); }
            case "project.create" -> { engine.documents.newProject(args.getString("name")); open(engine.documents.key()); result = opened(); }
            case "project.rename" -> { engine.documents.renameProject(args.getString("key"), args.getString("name")); engine.publish(); result = project(args.getString("key")); }
            case "project.remove" -> { result = engine.removeProject(args.getString("key")); engine.rewind.forget(args.getString("key")); engine.context.getSharedPreferences("commitScripts", 0).edit().remove(args.getString("key")).apply(); }
            case "git.status", "git.diff", "git.commit", "git.branches", "git.switch", "github.check", "github.push", "github.pull", "github.propose" -> { git(action, args, reply); return true; }
            case "files.grep" -> result = engine.documents.grep(args);
            default -> { return false; }
        }
        reply.complete(result, null);
        return true;
    }
    void openProject(String key) throws Exception { open(key); }
    /** Shows a new chat in this project, or in none. */
    private void open(String key) throws Exception {
        engine.documents.selectProject(key); engine.clearActive(); engine.publish(); engine.rewind.prepare(engine.documents.key());
    }
    private void show(String id) throws Exception {
        JSONObject chat = engine.session(id);
        if (chat != null) chat.remove("news");
        engine.resume(id);
        engine.rewind.prepare(chat.optString("workspaceKey")); engine.rewind.refresh(chat); engine.persistSoon();
    }
    JSONObject opened() { JSONObject project = project(engine.documents.key()); return project == null ? obj("key", "") : project; }
    private JSONObject history(String beforeId) throws IOException {
        JSONObject chat = engine.session(engine.threadId); int at = chat == null ? -1 : Handoff.indexOf(list(chat, "messages"), beforeId);
        if (at < 0) throw new IOException(t("The message cursor is no longer valid. Reopen the conversation."));
        return page(list(chat, "messages"), at);
    }
    private static void answer(android.content.SharedPreferences answers, String key, JSONObject args) throws JSONException { if (args.has("scripts")) answers.edit().putBoolean(key, args.getBoolean("scripts")).apply(); }
    private void git(String action, JSONObject args, Engine.Reply reply) throws IOException {
        // These replace files, which an agent must not find changed under its hands.
        if (Set.of("git.switch", "github.pull").contains(action) && engine.turns.working(engine.documents.key())) throw new IOException(t("An agent is working in this project. Wait until it is done or stop it first."));
        File root = engine.documents.directDirectory(); String key = engine.documents.key();
        var answers = engine.context.getSharedPreferences("commitScripts", 0);
        // Asking GitHub can take long; reading the changes does not wait for it.
        (action.equals("github.check") ? network : worker).execute(() -> {
            try {
                if (root == null && action.equals("git.status")) reply.complete(obj("git", false, "branch", "", "files", new JSONArray(), "askScripts", false), null);
                else if (root == null) throw new IOException(t("This project's folder cannot be found."));
                else reply.complete(switch (action) {
                    case "git.status" -> { JSONObject status = git.status(root); put(status, "askScripts", Boolean.TRUE.equals(status.remove("scripts")) && !answers.contains(key));
                        String repo = GitHub.repository(root); if (!repo.isEmpty()) put(status, "github", git.compare(root)); yield status; }
                    case "git.branches" -> git.branches(root);
                    case "git.switch" -> git.change(root, args.getString("branch").strip(), args.optBoolean("create"));
                    case "github.check" -> github.check(root);
                    case "github.push" -> { github.push(root); yield obj("ok", true); }
                    case "github.pull" -> { github.pull(root); yield obj("ok", true); }
                    case "github.propose" -> { answer(answers, key, args); yield github.propose(root, args.getString("title"), args.optString("body"), answers.contains(key) ? (Boolean) answers.getBoolean(key, false) : null); }
                    case "git.diff" -> git.diff(root, args.getString("path"));
                    default -> {
                        answer(answers, key, args);
                        yield git.commit(root, args.getString("message"), answers.contains(key) ? (Boolean) answers.getBoolean(key, false) : null, github.person());
                    }
                }, null);
                if (!Set.of("git.status", "git.diff", "git.branches").contains(action)) engine.later(() -> { branches.clear(); engine.publish(); if (Set.of("git.switch", "github.pull").contains(action)) engine.event("files.changed", obj("projectKey", key)); });
            } catch (Exception error) { reply.complete(null, error); }
        });
    }
}
