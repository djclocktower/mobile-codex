package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import android.content.Intent;
import dev.mobilecodex.app.core.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * The turns of all agents. A turn is one agent working on one message: it is started here, everything the agent says
 * and does becomes parts of its answer, and it may only do what the chat's access allows. Runs on the engine's thread.
 */
final class Turns {
    static final List<String> AGENTS = List.of("claude", "codex", "gemini");
    private static final Set<String> LOOKING = Set.of("mobile_phone_status", "mobile_phone_apps", "mobile_phone_screen");
    private static final Approvals.Decision READ_ONLY = new Approvals.Decision(false, false, obj(), "This chat is read-only.", false);
    private static final int INLINE_FILE = 60_000, QUEUE = 20;
    /** A turn may take as long as it needs, but not without any sign of life. The same holds in providers.cjs. */
    private static final long SILENCE = 600_000;

    static final class Turn {
        final String id, local, agent, key, access;
        /** The message it answers, and what it is told instead of that message's text when a team asks. */
        final String question, brief;
        /** Turns that Codex runs without being asked by this class, such as spoken ones. */
        final boolean foreign;
        /** What it does in a team, or null. */
        Teams.Member member;
        JSONObject message;
        Activity activity;
        /** Answers this turn already closed because the user added something in between. */
        final List<Activity> earlier = new ArrayList<>();
        final Set<String> known = new HashSet<>();
        final Map<String, Object> granted = new HashMap<>();
        final Map<String, HostCommand> commands = new HashMap<>();
        /** The files of the patches Codex announced, by item. */
        final Map<String, List<String>> patches = new HashMap<>();
        /** Others that worked in the same project at the same time. */
        final Set<Turn> beside = new HashSet<>();
        CompletableFuture<String> snapshot = CompletableFuture.completedFuture("");
        /** Called once when the turn is over. */
        Consumer<Turn> done = turn -> {};
        String codexTurn = "";
        AgentErrors.Kind failure = AgentErrors.Kind.OTHER;
        long resetsAt, heard;
        boolean ended, retried, unseen;
        Turn(String id, String local, String agent, String key, String access, String question, String brief, boolean foreign) {
            this.id = id; this.local = local; this.agent = agent; this.key = key; this.access = access; this.question = question; this.brief = brief; this.foreign = foreign;
        }
        String status() { return message.optString("status"); }
    }
    private final Engine engine;
    final Teams teams;
    final Approvals approvals = new Approvals();
    private final Map<String, Turn> turns = new LinkedHashMap<>();
    /** Codex conversations the running service has open. */
    private final Set<String> open = new HashSet<>();
    /** Codex turns that ended here first; whatever still arrives for them is ignored. */
    private final Set<String> past = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) { return size() > 100; }
    });
    private final Map<List<String>, StringBuilder> deltas = new LinkedHashMap<>();
    private boolean sending;

    Turns(Engine engine) { this.engine = engine; teams = new Teams(engine, this); }

    boolean idle() { return turns.isEmpty() && teams.idle(); }
    /** Whether an agent or a team is at work in this chat. */
    boolean busy(String local) { return running(local) != null || teams.working(local); }
    private Turn running(String local) { for (Turn turn : turns.values()) if (turn.local.equals(local)) return turn; return null; }
    boolean working(String key) { return turns.values().stream().anyMatch(turn -> turn.key.equals(key)) || teams.inProject(key); }
    static String name(String agent) { return AgentGroup.name(agent); }

    // ---- What the user sends --------------------------------------------------------------------

    /** chat.send. Returns the chat's id, which is new when the message started one. */
    String send(JSONObject args) throws Exception {
        String text = args.optString("text").trim(), local = args.optString("threadId");
        if (text.length() > 50_000) throw new IOException(t("Messages can contain up to 50,000 characters."));
        JSONArray files = engine.attached(args.optJSONArray("attachments"));
        if (text.isEmpty() && files.length() == 0) throw new IOException(t("Add a message or attachment."));
        JSONObject chat = local.isEmpty() ? null : engine.session(local);
        if (!local.isEmpty() && (chat == null || chat.optBoolean("deletionPending"))) throw new IOException(t("Conversation not found."));
        if (engine.speaking()) throw new IOException(t("End the voice conversation first."));
        List<String> to = agents(args.optJSONArray("to"));
        if (chat == null) chat = engine.newChat(text.isEmpty() ? files.optJSONObject(0).optString("name") : text);
        engine.requireFolder(chat);
        local = chat.optString("id");
        JSONObject row = obj("id", UUID.randomUUID().toString(), "text", text, "to", new JSONArray(to), "attachments", files, "createdAt", System.currentTimeMillis());
        boolean now = args.optBoolean("now");
        if (!busy(local)) ask(chat, row);
        else if (teams.hears(local, row, to, now)) engine.publish();
        else if (!now) {
            JSONArray queued = list(chat, "queued");
            if (queued.length() >= QUEUE) throw new IOException(t("Up to 20 messages can wait. Remove one first."));
            queued.put(row); engine.persist(); engine.publish();
        } else if (!steer(running(local), chat, row, to)) { stop(local); ask(chat, row); }
        return local;
    }
    boolean unqueue(String id) {
        for (JSONObject chat : engine.chats()) {
            JSONArray queued = chat.optJSONArray("queued");
            for (int i = 0; queued != null && i < queued.length(); i++) if (id.equals(queued.optJSONObject(i).optString("id"))) {
                queued.remove(i); engine.persist(); engine.publish(); return true;
            }
        }
        return false;
    }
    /** Writes the message into the chat and gives it to whoever should answer. */
    private void ask(JSONObject chat, JSONObject row) {
        String local = chat.optString("id"); JSONObject question = question(row);
        list(chat, "messages").put(question);
        List<String> to = agents(row.optJSONArray("to")), members = engine.members(chat), here = new ArrayList<>(members);
        here.removeIf(agent -> Boolean.FALSE.equals(engine.connected(agent)));
        if (!here.isEmpty()) members = here;
        if (to.isEmpty() && members.size() > 1) teams.start(chat, question, members);
        else inTurn(local, question, to.isEmpty() ? members : to);
    }
    private static JSONObject question(JSONObject row) {
        return obj("id", row.optString("id"), "role", "user", "text", row.optString("text"), "to", row.optJSONArray("to"), "attachments", row.optJSONArray("attachments"),
            "createdAt", System.currentTimeMillis(), "status", "complete");
    }
    /** Those the message names answer one after another, and each sees what was said before. */
    private void inTurn(String local, JSONObject question, List<String> agents) {
        List<String> next = new ArrayList<>(agents.subList(1, agents.size()));
        start(local, agents.get(0), question.optString("id"), "", obj(), null, turn -> {
            if (turn.status().equals("interrupted")) return;
            if (!next.isEmpty()) inTurn(local, question, next);
            else if (turn.status().equals("complete")) next(local);
        });
    }
    /** Sends the message that waits longest. After a stop or an error the queue waits for the user. */
    void next(String local) {
        JSONObject chat = engine.session(local); JSONArray queued = chat == null ? null : chat.optJSONArray("queued");
        if (queued == null || queued.length() == 0 || busy(local)) return;
        ask(chat, (JSONObject) queued.remove(0));
    }

    // ---- A turn's life --------------------------------------------------------------------------

    /**
     * Starts a turn. The answer is in the chat at once; the agent starts as soon as the project's snapshot is taken.
     * @param question the id of the message to answer
     * @param brief what to tell the agent instead of that message's text, or empty
     * @param labels runId, taskId and phase of a team's turn
     * @param member what the turn does in a team, or null
     */
    Turn start(String local, String agent, String question, String brief, JSONObject labels, Teams.Member member, Consumer<Turn> done) {
        JSONObject chat = engine.session(local);
        Turn turn = new Turn(UUID.randomUUID().toString(), local, agent, chat.optString("workspaceKey"), engine.access(chat), question, brief, false);
        turn.done = done; turn.member = member; answer(turn, chat);
        for (Iterator<String> names = labels.keys(); names.hasNext();) { String name = names.next(); put(turn.message, name, labels.opt(name)); }
        for (Turn other : turns.values()) if (other.key.equals(turn.key)) { other.beside.add(turn); turn.beside.add(other); }
        turns.put(turn.id, turn);
        put(chat, "updatedAt", System.currentTimeMillis());
        // The members of a team share one snapshot, from before the first of them started.
        if (member != null) turn.snapshot = member.live.watch.since;
        else if (!turn.access.equals("read")) turn.snapshot = engine.rewind.begin(turn.key);
        engine.persist(); engine.publish();
        turn.snapshot.thenRun(() -> engine.later(() -> launch(turn)));
        return turn;
    }
    private static void answer(Turn turn, JSONObject chat) {
        turn.message = obj("id", UUID.randomUUID().toString(), "role", "assistant", "agent", turn.agent, "text", "", "status", "streaming", "error", "", "createdAt", System.currentTimeMillis(), "endedAt", 0);
        turn.activity = new Activity(turn.message);
        list(chat, "messages").put(turn.message);
    }
    private void launch(Turn turn) {
        if (turn.ended) return;
        try { if (turn.agent.equals("codex")) launchCodex(turn); else launchRoom(turn); }
        catch (Exception error) { fail(turn, Engine.unwrap(error)); }
    }
    private void launchRoom(Turn turn) throws Exception {
        String provider = turn.agent.equals("gemini") ? "agy" : turn.agent; boolean read = turn.access.equals("read");
        JSONObject chat = engine.session(turn.local), memory = memory(chat, turn.agent), choice = engine.choice(turn.agent);
        JSONObject question = question(chat, turn); boolean fresh = !knows(turn, chat);
        String mode = read ? "read" : "write", approval = turn.access.equals("full") ? "allow-all" : "ask", session = memory.optString("session");
        String prompt = engine.withWorkspace(turn.key, () -> { engine.documents.requireWorkspaceAvailable(); return prompt(turn, chat, question, !session.isEmpty()) + (fresh ? files(turn, question) : ""); });
        engine.roomLeases.put(turn.id, obj("runId", turn.id, "roomId", turn.local, "projectKey", turn.key, "mode", mode, "approvalMode", approval, "team", turn.member != null));
        engine.context.startForegroundService(new Intent(engine.context, EngineService.class));
        engine.agentRequest("agents.run", obj("runId", turn.id, "sessionId", turn.local, "memberId", turn.agent, "provider", provider, "model", choice.optString("model"),
            "effort", choice.optString("effort"), "mode", mode, "projectKey", turn.key, "approvalMode", approval, "nativeSession", session, "prompt", prompt,
            "team", turn.member != null, "images", fresh ? engine.attachments.roomImages(list(question, "attachments")) : new JSONArray()),
            (result, error) -> { if (error != null) engine.later(() -> fail(turn, Engine.unwrap(error))); });
        told(turn);
    }
    private void launchCodex(Turn turn) throws Exception {
        engine.start(false);
        if (!engine.codexConnected()) throw new IOException(t("Codex is not connected. Connect it in Settings."));
        JSONObject chat = engine.session(turn.local), choice = engine.choice("codex"), question = question(chat, turn);
        String model = engine.resolvedModel(choice.optString("model"));
        JSONObject started = engine.withWorkspace(turn.key, () -> {
            engine.documents.requireWorkspaceAvailable();
            JSONObject limits = codexLimits(turn.access, turn.member != null);
            boolean remembers = resume(chat, model, limits, turn.member != null);
            JSONArray input = array(obj("type", "text", "text", prompt(turn, chat, question, remembers), "text_elements", new JSONArray()));
            if (!knows(turn, chat)) addFiles(input, question);
            JSONObject params = obj("threadId", chat.optString("codexThreadId"), "input", input, "cwd", engine.projectDirectory().getAbsolutePath(),
                "approvalPolicy", limits.opt("approvalPolicy"), "approvalsReviewer", "user", "sandboxPolicy", limits.opt("sandboxPolicy"));
            if (!model.isEmpty()) put(params, "model", model);
            if (!choice.optString("effort").isEmpty()) put(params, "effort", choice.optString("effort"));
            if (choice.optBoolean("fast")) try { put(params, "serviceTierForTurn", engine.fastServiceTier(model)); } catch (IOException onlyNormalSpeed) { /* Not every model has a fast mode. */ }
            return engine.call("turn/start", params).optJSONObject("turn");
        });
        turn.codexTurn = started == null ? "" : started.optString("id");
        if (turn.codexTurn.isEmpty()) throw new IOException(t("Codex did not start. Try again."));
        engine.runningTurns.put(turn.local, turn.codexTurn); turn.heard = System.currentTimeMillis(); listen(turn);
        told(turn); engine.syncCurrentTurn(); engine.persist(); engine.publish();
        if (turn.member != null) teams.deliver(turn.member);
    }
    /** Ends a Codex turn that says nothing any more. Steps that run and requests that wait for the user are not silence. */
    private void listen(Turn turn) {
        engine.timer.schedule(() -> engine.later(() -> {
            if (turn.ended) return;
            long now = System.currentTimeMillis();
            if (approvals.waiting(turn.local) || turn.activity.running()) turn.heard = now;
            if (now - turn.heard < SILENCE) { listen(turn); return; }
            interrupt(turn.local, turn.codexTurn); fail(turn, "No answer for 10 minutes.");
        }), SILENCE / 20, TimeUnit.MILLISECONDS);
    }
    /**
     * Codex enforces the chat's access itself: with its sandbox, and by asking before anything it does not know to be harmless.
     * In a team it always asks before it changes a file, because a teammate may be working on it.
     */
    static JSONObject codexLimits(String access, boolean team) {
        return access.equals("full") ? obj("sandbox", "danger-full-access", "approvalPolicy", team ? "untrusted" : "never", "sandboxPolicy", obj("type", "dangerFullAccess"))
            : obj("sandbox", "read-only", "approvalPolicy", access.equals("read") ? "never" : "untrusted", "sandboxPolicy", obj("type", "readOnly", "networkAccess", false));
    }
    /** Opens the chat's Codex conversation, or a new one. True when Codex still remembers the chat. */
    private boolean resume(JSONObject chat, String model, JSONObject limits, boolean team) throws Exception {
        String remote = engine.codexThreadId(chat), old = "";
        // A conversation keeps the tools it began with. One that cannot talk to a team is replaced; the chat tells the new one what happened.
        if (team && !remote.isEmpty() && !chat.optBoolean("codexTeamTools")) { engine.restoreImageHistory(chat); old = remote; remote = ""; }
        if (open.contains(remote)) return true;
        boolean teamTools = team || engine.members(chat).size() > 1;
        JSONObject params = engine.threadStartParams(model);
        if (teamTools) {
            for (JSONArray more = ToolCatalog.team(); more.length() > 0;) params.getJSONArray("dynamicTools").put(more.remove(0));
            // Helpers that Codex starts by itself would work past the team, and nobody could keep them out of a teammate's files.
            put(params, "config", obj("features.multi_agent", false, "features.multi_agent_v2", false, "agents.enabled", false));
        }
        put(params, "sandbox", limits.opt("sandbox")); put(params, "approvalPolicy", limits.opt("approvalPolicy")); put(params, "approvalsReviewer", "user");
        if (!remote.isEmpty()) try {
            JSONObject resumed = copy(params); resumed.remove("dynamicTools"); resumed.remove("model");
            put(resumed, "threadId", remote); put(resumed, "excludeTurns", true);
            engine.call("thread/resume", resumed);
            open.add(remote); engine.restoreImageHistory(chat);
            return true;
        } catch (Exception error) { if (!(Engine.unwrap(error) instanceof DiagnosticFailure.RpcFailure)) throw error; }
        remote = engine.call("thread/start", params).getJSONObject("thread").getString("id");
        put(chat, "codexThreadId", remote); put(chat, "codexTeamTools", teamTools); put(chat, "imageHistoryVersion", 1); open.add(remote);
        if (!old.isEmpty()) { open.remove(old); try { engine.call("thread/delete", obj("threadId", old)); } catch (Exception gone) { /* Nothing uses it any more. */ } }
        return false;
    }
    /** What an agent keeps of a chat between its turns: its own session, and the last message it was told about. */
    private static JSONObject memory(JSONObject chat, String agent) {
        JSONObject all = chat.optJSONObject("memory");
        if (all == null) { all = obj(); put(chat, "memory", all); }
        JSONObject own = all.optJSONObject(agent);
        if (own != null) return own;
        JSONObject before = AgentGroup.member(chat, agent);
        String seen = agent.equals("codex") ? chat.optString("codexCursorId") : before == null ? "" : before.optString("cursorId");
        if (agent.equals("codex") && seen.isEmpty() && !AgentGroup.grouped(chat) && !chat.optBoolean("forkContextPending")) {
            // Before several agents could share a chat, Codex had seen all of it.
            JSONArray messages = list(chat, "messages");
            for (int i = messages.length() - 1; i >= 0 && seen.isEmpty(); i--) if (Handoff.author(messages.optJSONObject(i)).equals("codex")) seen = messages.optJSONObject(i).optString("id");
        }
        put(all, agent, own = obj("session", before == null ? "" : before.optString("nativeSession"), "seen", seen));
        return own;
    }
    private static int seen(JSONObject chat, String agent) { return Handoff.indexOf(list(chat, "messages"), memory(chat, agent).optString("seen")); }
    /** A teammate gets several turns for the same message, but its files only once. */
    private static boolean knows(Turn turn, JSONObject chat) { return turn.member != null && seen(chat, turn.agent) >= Handoff.indexOf(list(chat, "messages"), turn.question); }
    private void told(Turn turn) {
        JSONObject chat = engine.session(turn.local);
        // A task tried again belongs to an older message than the last one the agent knows.
        if (seen(chat, turn.agent) < Handoff.indexOf(list(chat, "messages"), turn.question)) put(memory(chat, turn.agent), "seen", turn.question);
    }
    private static JSONObject question(JSONObject chat, Turn turn) {
        JSONArray messages = list(chat, "messages"); int at = Handoff.indexOf(messages, turn.question);
        return at < 0 ? obj() : messages.optJSONObject(at);
    }
    private String prompt(Turn turn, JSONObject chat, JSONObject question, boolean remembers) throws Exception {
        JSONArray messages = list(chat, "messages"); int at = Math.max(0, Handoff.indexOf(messages, turn.question));
        String intro = remembers || turn.agent.equals("codex") ? "" : introduction(turn, chat);
        return intro + Handoff.missed(messages, turn.agent, memory(chat, turn.agent).optString("seen"), remembers, at)
            + (turn.brief.isEmpty() ? question.optString("text") + Handoff.replies(messages, at) : turn.brief);
    }
    private String introduction(Turn turn, JSONObject chat) {
        String project = chat.optString("workspace");
        return "You are " + name(turn.agent) + (project.isEmpty() ? ", chatting with the user without a project." : ", working with the user in the project \"" + project + "\".")
            + " Answer in the user's language. The mobile_* tools are your access to the files" + (turn.access.equals("read") ? "; this chat is read-only, so nothing can be changed." : " and mobile_exec runs commands there.")
            + AgentGroup.FILES + WidgetInstructions.forEnabled(engine.providerSettings.widgets()) + "\n\n";
    }
    /** Attached and mentioned files for agents that only read text and pictures. */
    private String files(Turn turn, JSONObject question) throws Exception {
        StringBuilder out = new StringBuilder(); JSONArray files = list(question, "attachments"); int room = INLINE_FILE;
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = engine.attachments.get(files.optJSONObject(i).optString("id"));
            if (file.optJSONObject("image") != null) continue;
            File stored = new File(file.optString("path")); String text = stored.length() > room ? null : text(stored);
            out.append("\n\n[Attached file \"").append(file.optString("name")).append("\"");
            if (text != null) { out.append("]\n").append(text).append("\n[End of the file]"); room -= text.length(); }
            else out.append(", ").append(file.optString("mime")).append(", ").append(file.optLong("size")).append(" bytes. It is stored at ").append(stored.getPath()).append(turn.access.equals("read") ? "; its contents cannot be opened in this chat.]" : ". Read it with a command.]");
        }
        List<String> named = named(question);
        if (!named.isEmpty()) out.append("\n\n[The message names these files and folders of the project: ").append(String.join(", ", named)).append(". Look at them with your tools where it matters.]");
        return out.toString();
    }
    private static String text(File file) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(Files.readAllBytes(file.toPath()))).toString();
            return text.indexOf('\0') < 0 ? text : null;
        } catch (IOException notText) { return null; }
    }
    private void addFiles(JSONArray input, JSONObject question) throws Exception {
        JSONArray ids = new JSONArray(), files = list(question, "attachments"), mentions = new JSONArray();
        for (int i = 0; i < files.length(); i++) ids.put(files.optJSONObject(i).optString("id"));
        for (String path : named(question)) try { engine.addMentions(mentions, array(obj("name", WorkspacePath.name(path), "path", path))); } catch (IOException folder) { /* Codex looks into folders itself. */ }
        for (JSONArray more : List.of(mentions, engine.attachments.inputs(ids))) for (int i = 0; i < more.length(); i++) input.put(more.opt(i));
    }
    /** What the message calls @path, as far as it exists in the project. */
    private List<String> named(JSONObject question) {
        List<String> found = Handoff.mentions(question.optString("text"));
        found.removeIf(path -> { try { return WorkspacePath.segments(path).isEmpty() || !engine.documents.exists(path); } catch (Exception notInProject) { return true; } });
        return found.size() > 30 ? found.subList(0, 30) : found;
    }

    /** Adds the message to what Codex is doing right now. False when that is not possible and the turn has to be replaced. */
    private boolean steer(Turn turn, JSONObject chat, JSONObject row, List<String> to) throws Exception {
        if (turn == null || turn.member != null || !turn.agent.equals("codex") || turn.codexTurn.isEmpty() || !(to.isEmpty() || to.equals(List.of("codex")))) return false;
        JSONObject question = question(row);
        try {
            engine.withWorkspace(turn.key, () -> {
                JSONArray input = array(obj("type", "text", "text", question.optString("text"), "text_elements", new JSONArray()));
                addFiles(input, question);
                return engine.call("turn/steer", obj("threadId", chat.optString("codexThreadId"), "expectedTurnId", turn.codexTurn, "input", input));
            });
        } catch (Exception error) { if (Engine.unwrap(error) instanceof DiagnosticFailure.RpcFailure) return false; throw error; }
        JSONArray messages = list(chat, "messages");
        if (turn.activity.empty()) messages.remove(Handoff.indexOf(messages, turn.message.optString("id")));
        else {
            turn.activity.flush(); put(turn.message, "status", "complete"); put(turn.message, "endedAt", System.currentTimeMillis());
            turn.earlier.add(turn.activity);
        }
        messages.put(question); answer(turn, chat);
        put(memory(chat, "codex"), "seen", question.optString("id"));
        engine.persist(); engine.publish();
        return true;
    }
    /** Ends what this chat is doing. Its answer keeps what was already done. */
    boolean stop(String local) {
        boolean team = teams.stop(local);
        List<Turn> found = new ArrayList<>(); for (Turn turn : turns.values()) if (turn.local.equals(local)) found.add(turn);
        for (Turn turn : found) stop(turn);
        return team || !found.isEmpty();
    }
    void stop(Turn turn) { stop(turn, ""); }
    private void stop(Turn turn, String why) {
        if (turn.ended) return;
        String remote = turn.codexTurn;
        finish(turn, "interrupted", why);
        if (!turn.agent.equals("codex")) engine.stopAgent(turn.id);
        else if (!remote.isEmpty()) interrupt(turn.local, remote);
    }
    private void interrupt(String local, String codexTurn) {
        try { engine.call("turn/interrupt", obj("threadId", engine.codexThreadId(engine.session(local)), "turnId", codexTurn), 10); }
        catch (Exception gone) { /* It ended by itself, or the service did. */ }
    }
    void stopAll() { teams.stopAll(); for (Turn turn : new ArrayList<>(turns.values())) stop(turn); }
    /** The Codex service is gone, and its turns with it. */
    void codexGone(String error) {
        open.clear();
        for (Turn turn : new ArrayList<>(turns.values())) if (turn.agent.equals("codex")) finish(turn, error.isEmpty() ? "interrupted" : "error", error);
    }
    void roomsGone() { for (Turn turn : new ArrayList<>(turns.values())) if (!turn.agent.equals("codex")) finish(turn, "error", name(turn.agent) + " stopped unexpectedly. Try again."); }

    private void fail(Turn turn, Throwable error) { fail(turn, error.getMessage()); }
    private void fail(Turn turn, String message) {
        turn.failure = AgentErrors.kind(message);
        finish(turn, "error", AgentErrors.explain(name(turn.agent), message, turn.agent.equals("codex") ? engine.codexResetsAt() : turn.resetsAt, System.currentTimeMillis(), ZoneId.systemDefault()));
    }
    private void finish(Turn turn, String status, String error) {
        if (turn.ended) return;
        turn.ended = true; turns.remove(turn.id); engine.roomLeases.remove(turn.id);
        approvals.cancel(turn.id);
        for (HostCommand command : turn.commands.values()) command.stop();
        if (!turn.codexTurn.isEmpty()) { past.add(turn.codexTurn); engine.runningTurns.remove(turn.local, turn.codexTurn); }
        for (Activity activity : turn.earlier) activity.close(status.equals("complete"), "");
        turn.activity.close(status.equals("complete"), status.equals("interrupted") ? t("Image generation did not finish because the task was stopped.") : t("Image generation did not finish. Please try again."));
        put(turn.message, "status", status); put(turn.message, "error", error); put(turn.message, "endedAt", System.currentTimeMillis());
        JSONObject chat = engine.session(turn.local);
        if (chat != null) {
            JSONArray messages = list(chat, "messages");
            Activity.trimOlder(messages);
            put(chat, "updatedAt", System.currentTimeMillis());
            if (turn.member == null) {
                if (!turn.local.equals(engine.threadId) && !status.equals("interrupted")) put(chat, "news", status.equals("error") ? "error" : "unread");
                settle(turn);
            }
        }
        engine.syncCurrentTurn();
        turn.done.accept(turn);
        if (!busy(turn.local) && !status.equals("interrupted") && !turn.foreign && turn.member == null)
            engine.taskNotification(status.equals("error") ? "failed" : "completed", chat == null ? t("Reply complete") : chat.optString("title"), conclusion(turn), turn.local, "");
        engine.persist(); engine.publish(); engine.stopServiceIfIdle();
    }
    static String conclusion(Turn turn) { return turn.status().equals("error") ? turn.message.optString("error") : name(turn.agent) + " is done."; }
    /** Notes which files the turn changed, once everything it started has ended. */
    private void settle(Turn turn) {
        Set<String> own = edited(turn), others = new HashSet<>();
        for (Turn other : turn.beside) others.addAll(edited(other));
        others.removeAll(own);
        String message = turn.message.optString("id"); List<HostCommand> commands = new ArrayList<>(turn.commands.values());
        turn.snapshot.thenAccept(id -> engine.rewind.end(turn.key, id, others, commands, checkpoint -> {
            JSONObject chat = engine.session(turn.local); int at = chat == null ? -1 : Handoff.indexOf(list(chat, "messages"), message);
            if (at < 0 || checkpoint == null) return;
            put(list(chat, "messages").optJSONObject(at), "checkpoint", checkpoint);
            engine.persist(); engine.publish(); engine.event("files.changed", obj("projectKey", turn.key));
            // This turn may have changed files that an earlier one could still undo.
            engine.rewind.refresh(chat);
        }));
    }
    static Set<String> edited(Turn turn) {
        Set<String> paths = new HashSet<>(); JSONArray parts = turn.message.optJSONArray("parts");
        for (int i = 0; parts != null && i < parts.length(); i++) if (Set.of("edit", "create", "delete").contains(parts.optJSONObject(i).optString("kind"))) paths.add(parts.optJSONObject(i).optString("path"));
        return paths;
    }

    // ---- What an agent reports ------------------------------------------------------------------

    /** An event of Claude or Gemini. False when the run is not one of these turns. */
    boolean event(JSONObject data) {
        Turn turn = turns.get(data.optString("runId"));
        if (turn == null) return false;
        String text = data.optString("text");
        switch (data.optString("kind")) {
            case "session" -> { put(memory(engine.session(turn.local), turn.agent), "session", data.optString("id")); engine.persistSoon(); }
            case "delta" -> stream(turn, "text", "", text);
            case "thinking" -> stream(turn, "thinking", "", text);
            case "step" -> {
                JSONObject step = data.optJSONObject("step"); String id = step.optString("id");
                if (!data.optBoolean("update") || where(turn, id).has(id)) step(turn, id, step);
            }
            case "final" -> {
                put(memory(engine.session(turn.local), turn.agent), "session", data.optString("sessionId"));
                turn.activity.flush();
                // The final text repeats what was streamed, unless the agent streams nothing.
                String said = turn.message.optString("text").replaceAll("\\s+", " ").trim(), all = text.replaceAll("\\s+", " ").trim();
                if (!all.isEmpty() && !all.endsWith(said) && !said.endsWith(all) || said.isEmpty()) turn.activity.text("text", "", text);
                if (turn.activity.empty()) finish(turn, "error", name(turn.agent) + " gave an empty answer. Try again."); else finish(turn, "complete", "");
            }
            case "error" -> {
                turn.resetsAt = data.optLong("resetsAt"); String message = data.optString("message");
                JSONObject memory = memory(engine.session(turn.local), turn.agent);
                if (!turn.retried && turn.activity.empty() && !memory.optString("session").isEmpty() && message.matches("(?is).*(no conversation found|(session|conversation)[^.]{0,60}not found).*")) {
                    // The agent forgot this chat. It gets the whole story and starts over.
                    turn.retried = true; put(memory, "session", ""); put(memory, "seen", ""); launch(turn);
                } else fail(turn, message);
            }
            default -> {}
        }
        return true;
    }
    /** The turn that a Codex event belongs to, or null when that turn is over. */
    private Turn codex(String local, String codexTurn) {
        if (past.contains(codexTurn)) return null;
        for (Turn turn : turns.values()) if (turn.local.equals(local) && turn.agent.equals("codex") && (codexTurn.isEmpty() || turn.codexTurn.equals(codexTurn))) return turn;
        if (codexTurn.isEmpty()) codexTurn = engine.runningTurns.getOrDefault(local, "");
        JSONObject chat = engine.session(local);
        Turn turn = new Turn(UUID.randomUUID().toString(), local, "codex", chat.optString("workspaceKey"), engine.legacyAccess(), "", "", true);
        turn.codexTurn = codexTurn; turns.put(turn.id, turn);
        return turn;
    }
    /** Whether Codex is working on a turn that was started here, which then also reports its end and its errors. */
    boolean owns(String local, String codexTurn) {
        return past.contains(codexTurn) || turns.values().stream().anyMatch(turn -> !turn.foreign && turn.local.equals(local) && turn.agent.equals("codex") && (codexTurn.isEmpty() || turn.codexTurn.equals(codexTurn)));
    }
    /** A started or completed item of a Codex turn, or a piece of one. */
    void item(String local, String method, JSONObject p) throws Exception {
        Turn turn = codex(local, p.optString("turnId"));
        if (turn == null) return;
        turn.heard = System.currentTimeMillis();
        JSONObject item = p.optJSONObject("item"); String id = item == null ? p.optString("itemId") : item.optString("id"), delta = p.optString("delta");
        if (turn.message == null) { if (item != null && Set.of("userMessage", "reasoning").contains(item.optString("type"))) return; adopt(turn, id); }
        switch (method) {
            case "item/started", "item/completed" -> {
                boolean completed = method.equals("item/completed"), known = where(turn, id).has(id);
                JSONObject image = engine.withWorkspace(turn.key, () -> engine.image(item, completed));
                boolean shown = CodexItems.apply(where(turn, id), item, completed, root(turn));
                if (image != null) { String part = shown ? id + "-image" : id; where(turn, part).image(part, image); turn.known.add(part); }
                if (item != null && item.optString("type").equals("fileChange")) turn.patches.put(id, CodexItems.paths(item, root(turn)));
                if (turn.member != null && item != null) teamwork(turn, item, completed);
                if (!shown && image == null) return;
                if (turn.known.add(id) && !known) turn.unseen = true;
                if (completed) engine.persistSoon();
                engine.publishSoon();
            }
            case "item/agentMessage/delta", "item/plan/delta" -> stream(turn, "text", id, delta);
            case "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" -> stream(turn, "thinking", id, delta);
            case "item/reasoning/summaryPartAdded" -> { if (turn.activity.has(id)) stream(turn, "thinking", id, "\n\n"); }
            case "item/commandExecution/outputDelta" -> output(turn, id, delta);
            case "item/mcpToolCall/progress" -> output(turn, id, p.optString("message") + "\n");
            case "item/fileChange/patchUpdated" -> {
                JSONArray changes = p.optJSONArray("changes"); turn.patches.put(id, CodexItems.paths(p, root(turn)));
                for (int i = 0; changes != null && i < changes.length(); i++) step(turn, i == 0 ? id : id + "#" + i, CodexItems.edit(changes.optJSONObject(i), root(turn)));
            }
            default -> {}
        }
    }
    /** Keeps the team up to date on what Codex changes with its own tools. */
    private void teamwork(Turn turn, JSONObject item, boolean completed) {
        String id = item.optString("id");
        if (item.optString("type").equals("fileChange")) {
            List<String> paths = turn.patches.get(id);
            if (completed) teams.changed(turn.member, item.optString("status").equals("completed") ? paths : List.of(), paths);
        } else if (item.optString("type").equals("commandExecution") && !CodexItems.onlyReads(item)) {
            if (completed) teams.commandEnded(turn.member); else teams.commandStarted(turn.member);
        }
    }
    /** Shows a turn that Codex runs on its own as one more answer. */
    private void adopt(Turn turn, String id) throws Exception {
        turn.message = engine.message(turn.local, id);
        put(turn.message, "agent", "codex"); put(turn.message, "status", "streaming");
        if (!turn.message.has("createdAt")) put(turn.message, "createdAt", System.currentTimeMillis());
        turn.activity = new Activity(turn.message); turn.unseen = true;
    }
    void codexCompleted(String local, JSONObject ended) {
        String id = ended == null ? "" : ended.optString("id"), status = ended == null ? "" : ended.optString("status"); JSONObject error = ended == null ? null : ended.optJSONObject("error");
        for (Turn turn : new ArrayList<>(turns.values())) {
            if (!turn.local.equals(local) || !turn.agent.equals("codex") || !id.isEmpty() && !turn.codexTurn.isEmpty() && !turn.codexTurn.equals(id)) continue;
            if (turn.message == null) { turns.remove(turn.id); approvals.cancel(turn.id); past.add(id); }
            else if (status.equals("interrupted")) finish(turn, "interrupted", "");
            else if (status.equals("failed") || error != null) fail(turn, error == null ? "" : (error.optString("codexErrorInfo") + " " + error.optString("message")).replaceFirst("^(other|null)? ", ""));
            else if (turn.activity.empty() && !turn.foreign) finish(turn, "error", "Codex gave an empty answer. Try again.");
            else finish(turn, "complete", "");
        }
    }
    private String root(Turn turn) { File root = engine.documents.directory(turn.key); return root == null ? "" : root.getPath(); }
    private static Activity where(Turn turn, String part) {
        for (Activity activity : turn.earlier) if (activity.has(part)) return activity;
        return turn.activity;
    }
    private void step(Turn turn, String id, JSONObject fields) {
        where(turn, id).step(id, fields);
        if (turn.known.add(id)) turn.unseen = true;
        engine.persistSoon(); engine.publishSoon();
    }
    private void output(Turn turn, String id, String delta) {
        if (delta.isEmpty() || !where(turn, id).has(id)) return;
        where(turn, id).output(id, delta); show(turn, "step.delta", id, delta);
    }
    private void stream(Turn turn, String type, String id, String delta) {
        if (delta.isEmpty()) return;
        String part = turn.activity.stream(type, id, delta);
        // The screen can only guess that a part it does not know is text.
        if (turn.known.add(part) && !type.equals("text")) turn.unseen = true;
        show(turn, "message.delta", part, delta); engine.persistSoon();
    }
    private void show(Turn turn, String event, String part, String delta) {
        if (!turn.local.equals(engine.threadId)) return;
        if (turn.unseen) { engine.publish(); return; }
        deltas.computeIfAbsent(List.of(event, turn.local, turn.message.optString("id"), part), key -> new StringBuilder()).append(delta);
        if (sending) return;
        sending = true;
        engine.timer.schedule(() -> engine.later(this::sendDeltas), 40, TimeUnit.MILLISECONDS);
    }
    private void sendDeltas() {
        sending = false;
        deltas.forEach((to, text) -> engine.event(to.get(0), obj("threadId", to.get(1), "id", to.get(2), "partId", to.get(3), "delta", text.toString())));
        deltas.clear();
    }
    /** Brings the messages up to date before a snapshot, which must not overtake what was streamed. */
    void flush() {
        sendDeltas();
        for (Turn turn : turns.values()) if (turn.activity != null) turn.activity.flush();
    }
    void published() { for (Turn turn : turns.values()) turn.unseen = false; }
    /** The saved chats were replaced by a copy: go on writing into that one. */
    void rebind() {
        for (Turn turn : turns.values()) {
            JSONObject chat = turn.message == null ? null : engine.session(turn.local);
            int at = chat == null ? -1 : Handoff.indexOf(list(chat, "messages"), turn.message.optString("id"));
            if (at >= 0) turn.activity.rebind(turn.message = list(chat, "messages").optJSONObject(at));
        }
    }

    // ---- What an agent may do -------------------------------------------------------------------

    Turn turn(String id) { return turns.get(id); }

    /** Lowering the access of a chat also binds the turn that is already running. */
    private String access(Turn turn) {
        JSONObject chat = engine.session(turn.local); String now = turn.foreign || chat == null ? turn.access : engine.access(chat);
        return List.of("read", "ask", "full").indexOf(now) < List.of("read", "ask", "full").indexOf(turn.access) ? now : turn.access;
    }
    /** Codex on its own with full access asks nobody about its commands, and its limits only change with a new turn. Everything else asks here first. */
    void accessChanged(String local) {
        for (Turn turn : new ArrayList<>(turns.values()))
            if (turn.local.equals(local) && turn.agent.equals("codex") && turn.member == null && turn.access.equals("full") && !access(turn).equals("full")) stop(turn, "Stopped, because this chat now gives less access.");
    }
    private static boolean harmless(String tool) { return ToolCatalog.READ.contains(tool) || LOOKING.contains(tool) || ToolCatalog.TEAM.contains(tool); }

    /** Whether a tool call may go ahead: at once, after the user agreed, or not at all. */
    void permit(Turn turn, String tool, JSONObject args, String call, Consumer<Approvals.Decision> then) {
        String access = access(turn);
        if (harmless(tool) || access.equals("full")) { then.accept(Approvals.Decision.ALLOWED); return; }
        if (access.equals("read")) { then.accept(READ_ONLY); return; }
        JSONObject view = ToolSteps.tool(tool, args); String kind = view.optString("kind"), rule = tool.equals("mobile_exec") ? "command:" + root(turn) + "\n" + args.optString("command") : ToolCatalog.WRITE.contains(tool) ? "edit" : kind.equals("phone") ? "phone" : "tool:" + tool;
        Object grant = "";
        if (kind.equals("command")) view = obj("kind", "command", "title", "Run a command", "command", args.optString("command"));
        else if (ToolCatalog.WRITE.contains(tool)) try {
            if (turn.member != null) teams.claim(turn.member, ToolSteps.changes(tool, args));
            DocumentStore.Mutation change = engine.withWorkspace(turn.key, () -> engine.documents.prepare(tool, args));
            grant = change; view = obj("kind", "edit", "title", view.optString("title"), "path", args.optString("path"), "diff", diff(change), "detail", tool.equals("mobile_delete") ? "Deletes it" : "");
        } catch (Exception impossible) {
            // It fails without changing anything, so there is nothing to decide. The call itself tells the agent why.
            turn.granted.put(signature(tool, args), impossible); then.accept(Approvals.Decision.ALLOWED); return;
        } else view = obj("kind", "tool", "title", view.optString("title"), "detail", details(args));
        step(turn, call, with(ToolSteps.tool(tool, args), "state", "running"));
        Object granted = grant;
        request(turn, view, turn.id, rule, decision -> {
            if (decision.allowed()) turn.granted.put(signature(tool, args), granted);
            else if (!turn.ended) step(turn, call, obj("state", "denied", "output", decision.note()));
            then.accept(decision);
        });
    }
    private static String signature(String tool, JSONObject args) { return tool + " " + args; }
    private static JSONObject with(JSONObject value, String name, Object field) { put(value, name, field); return value; }
    private static String details(JSONObject args) {
        List<String> lines = new ArrayList<>();
        for (Iterator<String> names = args.keys(); names.hasNext();) { String name = names.next(); lines.add(name + ": " + args.opt(name)); }
        return String.join("\n", lines);
    }
    /** Shows a request to the user, wherever they are. */
    private void request(Turn turn, JSONObject view, String source, String rule, Consumer<Approvals.Decision> answer) {
        put(view, "threadId", turn.local); put(view, "agent", turn.agent); put(view, "taskId", turn.message == null ? "" : turn.message.optString("taskId"));
        String id = approvals.add(view, source, rule, answer);
        if (id.isEmpty()) return;
        String what = view.optString("command", view.optString("title"));
        engine.taskNotification("approval", view.optString("kind").equals("question") ? name(turn.agent) + " has a question" : name(turn.agent) + " needs your approval", what.length() > 200 ? what.substring(0, 200) + "…" : what, turn.local, id);
        engine.persistSoon(); engine.publish();
    }
    /** Runs a tool of the app for an agent, and shows it as a step of the answer. */
    void tool(Turn turn, String tool, JSONObject args, String call, Engine.Reply reply) {
        step(turn, call, with(ToolSteps.tool(tool, args), "state", "running"));
        Engine.Reply shown = (result, error) -> engine.later(() -> {
            HostCommand command = turn.commands.get(call);
            if (!turn.ended) {
                step(turn, call, error != null ? obj("state", "failed", "output", Engine.unwrap(error).getMessage()) : outcome(tool, result));
                if (turn.member != null && command != null) teams.commandEnded(turn.member);
            }
            if (command != null) turn.commands.remove(call);
            String notes = turn.member == null || turn.ended ? "" : teams.notes(turn.member);
            if (notes.isEmpty()) reply.complete(result, error);
            else if (error != null) reply.complete(null, new IOException(Engine.unwrap(error).getMessage() + "\n\n" + notes));
            else reply.complete(with(copy(result), "teamNotes", notes), null);
        });
        try {
            Object grant = turn.granted.remove(signature(tool, args)); String access = access(turn);
            if (grant instanceof Exception refused) throw refused;
            if (!harmless(tool) && !access.equals("full") && (access.equals("read") || grant == null)) throw new IOException(access.equals("read") ? "This chat is read-only." : "The user has not allowed this.");
            if (ToolCatalog.TEAM.contains(tool)) {
                if (turn.member == null) throw new IOException("No team is working on this message. Do it yourself.");
                shown.complete(teams.tool(turn.member, tool, args), null); return;
            }
            if (tool.equals("mobile_exec")) { exec(turn, args.optString("command"), call, shown); return; }
            shown.complete(engine.withWorkspace(turn.key, () -> {
                engine.documents.requireWorkspaceAvailable();
                if (!ToolCatalog.WRITE.contains(tool)) return PhoneToolCatalog.NAMES.contains(tool) ? PhoneUseService.execute(engine.context, tool, args) : engine.look(tool, args);
                List<String> paths = ToolSteps.changes(tool, args);
                if (turn.member != null) teams.claim(turn.member, paths);
                DocumentStore.Mutation change = grant instanceof DocumentStore.Mutation agreed ? agreed : engine.documents.prepare(tool, args);
                JSONObject result = engine.documents.commit(change);
                if (turn.member != null) teams.changed(turn.member, paths, paths);
                step(turn, call, obj("diff", diff(change))); engine.event("files.changed", obj("projectKey", turn.key, "path", args.optString("path")));
                return result;
            }), null);
        } catch (Exception error) { shown.complete(null, error); }
    }
    private void exec(Turn turn, String command, String call, Engine.Reply reply) throws Exception {
        if (command.isBlank() || command.length() > 8000) throw new IOException("Give a command of up to 8,000 characters.");
        File folder = engine.documents.directory(turn.key);
        if (folder == null) throw new IOException(t("Running commands requires a project folder this device can access directly."));
        if (turn.member != null) teams.commandStarted(turn.member);
        turn.commands.put(call, new HostCommand(engine.commandBuilder(folder), command, engine.timer, text -> engine.later(() -> { if (!turn.ended) output(turn, call, text); }), reply));
    }
    private static JSONObject outcome(String tool, JSONObject result) {
        if (ToolCatalog.TEAM.contains(tool)) return obj("state", "done", "output", result.optString("teamText"));
        if (tool.equals("mobile_exec")) return obj("state", result.optInt("exitCode") == 0 ? "done" : "failed", "exitCode", result.optInt("exitCode"), "output", result.optString("output"));
        List<String> lines = new ArrayList<>(); JSONArray rows = result.optJSONArray(tool.equals("mobile_grep") ? "matches" : "entries");
        for (int i = 0; rows != null && i < Math.min(200, rows.length()); i++) {
            JSONObject row = rows.optJSONObject(i);
            lines.add(tool.equals("mobile_grep") ? row.optString("path") + ":" + row.optInt("line") + ": " + row.optString("text") : tool.equals("mobile_search") ? row.optString("path") : row.optString("name") + (row.optBoolean("directory") ? "/" : ""));
        }
        return obj("state", "done", "output", lines.isEmpty() ? null : String.join("\n", lines));
    }
    /** What a file operation changes, as far as it is text. */
    private static String diff(DocumentStore.Mutation change) {
        String path = change.args.optString("path"), before = change.before == null ? null : text(change.before);
        return switch (change.operation) {
            case "mobile_create" -> UnifiedDiff.of(path, null, change.args.optString("content"));
            case "mobile_write" -> UnifiedDiff.of(path, before, change.args.optString("content"));
            case "mobile_delete" -> before == null ? "" : UnifiedDiff.of(path, before, null);
            default -> "";
        };
    }
    private static String text(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); } catch (IOException binary) { return null; }
    }
    /** A question Codex asks through its own protocol. False when this app does not know it. */
    boolean codexAsks(String local, Object request, String method, JSONObject p, Consumer<JSONObject> answer) throws Exception {
        Turn turn = codex(local, p.optString("turnId"));
        if (turn == null) { answer.accept(CodexRequests.answer(method, p, Approvals.Decision.CANCELLED)); return true; }
        List<JSONObject> steps = new ArrayList<>(); String item = p.optString("itemId");
        if (turn.activity != null) for (int i = 0; where(turn, item).has(i == 0 ? item : item + "#" + i); i++) steps.add(where(turn, item).part(i == 0 ? item : item + "#" + i));
        JSONObject view = CodexRequests.view(method, p, steps);
        if (view == null) return false;
        boolean question = method.equals("item/tool/requestUserInput");
        if (!question && access(turn).equals("read")) { answer.accept(CodexRequests.answer(method, p, READ_ONLY)); tell(turn, READ_ONLY.note()); return true; }
        if (turn.member != null && Set.of("item/fileChange/requestApproval", "item/commandExecution/requestApproval").contains(method)) {
            List<String> paths = turn.patches.getOrDefault(item, List.of());
            try { teams.claim(turn.member, paths); }
            catch (IllegalArgumentException taken) {
                answer.accept(CodexRequests.answer(method, p, new Approvals.Decision(false, false, obj(), "", false))); tell(turn, taken.getMessage());
                return true;
            }
            Consumer<JSONObject> settled = answer;
            answer = reply -> { if (reply.optString("decision").equals("accept")) teams.changing(turn.member, paths); settled.accept(reply); };
            if (access(turn).equals("full")) { answer.accept(CodexRequests.answer(method, p, Approvals.Decision.ALLOWED)); return true; }
        }
        Consumer<JSONObject> respond = answer;
        // The folder only matters where it is not the project itself.
        if (view.optString("detail").equals(root(turn))) put(view, "detail", "");
        boolean ordinary = method.equals("item/fileChange/requestApproval") && ordinary(turn, item, view);
        request(turn, view, codexSource(turn, request), CodexRequests.rule(method, p, ordinary), given -> {
            Approvals.Decision decision = given.allowed() && !question && access(turn).equals("read") ? READ_ONLY : given;
            respond.accept(CodexRequests.answer(method, p, decision));
            // Codex only learns that it was declined. What the user wants instead reaches it as an addition to the turn.
            if (!decision.allowed() && !decision.note().isEmpty()) tell(turn, decision.refusal());
        });
        return true;
    }
    /** Whether a patch only changes files of the project. The approval names every file that is somewhere else. */
    private boolean ordinary(Turn turn, String item, JSONObject view) {
        List<String> paths = turn.patches.getOrDefault(item, List.of()), outside = new ArrayList<>(); boolean ordinary = !paths.isEmpty();
        for (String path : paths) try {
            Path root = Paths.get(root(turn)).toRealPath(), target = WorkspacePath.target(root, path);
            if (!target.startsWith(root)) outside.add(target.toString());
            else for (Path name : root.relativize(target)) ordinary &= !WorkspacePath.git(name.toString());
        } catch (IOException | RuntimeException unknown) { outside.add(path); }
        put(view, "outside", String.join("\n", outside));
        return ordinary && outside.isEmpty();
    }
    /** Says something to an agent that is working. False when it cannot hear it now: only Codex can. */
    boolean tell(Turn turn, String text) {
        if (turn.ended || turn.codexTurn.isEmpty()) return false;
        try {
            engine.call("turn/steer", obj("threadId", engine.codexThreadId(engine.session(turn.local)), "expectedTurnId", turn.codexTurn, "input", array(obj("type", "text", "text", text, "text_elements", new JSONArray()))));
            return true;
        } catch (Exception over) { return false; }
    }
    private static String codexSource(Turn turn, Object request) { return turn.id + "/" + request; }
    void codexSettled(Object request) {
        boolean changed = false;
        for (Turn turn : turns.values()) changed |= approvals.resolved(codexSource(turn, request));
        if (changed) engine.publish();
    }
    /** A call of one of the app's tools that Codex makes. False when its turn was not started here. */
    boolean codexTool(String local, JSONObject p, Engine.Reply reply) {
        String codexTurn = p.optString("turnId");
        if (!owns(local, codexTurn)) return false;
        Turn turn = codex(local, codexTurn); String tool = p.optString("tool"), call = p.optString("callId"); JSONObject args = p.optJSONObject("arguments");
        if (turn == null) reply.complete(null, new IOException("This was stopped."));
        else permit(turn, tool, args, call, decision -> { if (decision.allowed()) tool(turn, tool, args, call, reply); else reply.complete(null, new IOException(decision.refusal())); });
        return true;
    }

    private static List<String> agents(JSONArray ids) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; ids != null && i < ids.length(); i++) if (AGENTS.contains(ids.optString(i))) out.add(ids.optString(i));
        return new ArrayList<>(out);
    }
    /** Closes what was still running when the app ended. */
    static void recover(JSONObject chat) {
        JSONArray messages = chat == null ? null : chat.optJSONArray("messages");
        for (int i = 0; messages != null && i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            if (message.optString("imageStatus").equals("generating")) put(message, "imageStatus", "failed");
            if (!message.optString("status").equals("streaming")) continue;
            put(message, "status", "interrupted"); new Activity(message).close(false, t("Image generation did not finish. Please try again."));
        }
        if (chat != null) Teams.recover(chat);
    }
    static JSONArray list(JSONObject owner, String name) {
        JSONArray list = owner.optJSONArray(name);
        if (list == null) { list = new JSONArray(); put(owner, name, list); }
        return list;
    }
}
