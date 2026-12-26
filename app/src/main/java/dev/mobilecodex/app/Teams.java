package dev.mobilecodex.app;

import static dev.mobilecodex.app.Turns.list;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import dev.mobilecodex.app.core.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Lets the agents of a chat work as a team: carries out what a {@link TeamRun} decides, tells it what happened, and
 * keeps the run in the chat for the screen. Runs on the engine's thread.
 */
final class Teams {
    /** A command that changes more than this rewrote generated files, which need no owner each. */
    private static final int MOST_FILES = 500;
    private static final String READ_ONLY = "[This chat is read-only: nobody in the team can change files or run commands. Tasks can only look into things and report what they find.]\n\n";

    /** A turn of a run. */
    static final class Member {
        final Live live;
        /** The turn's id in the run. */
        final String id, task;
        Turns.Turn turn;
        private String shown = "";
        String shortBrief = "";
        /** What the brief shows of the project. Until it is there the turn waits. */
        CompletableFuture<String> changes = CompletableFuture.completedFuture("");
        /** When its commands began and ended. Any of them can change any file. */
        private final List<long[]> commands = new ArrayList<>();
        Member(Live live, String id, String task) { this.live = live; this.id = id; this.task = task; }
    }
    /** A run that is going on. */
    static final class Live {
        final String local, key;
        final TeamRun run;
        final Rewind.Watch watch;
        private final Map<String, Member> members = new LinkedHashMap<>();
        /** When a member last changed a file through a tool. What changed otherwise since the last look was a command. */
        private final Map<String, Long> edited = new HashMap<>();
        private final Deque<TeamRun.Command> todo = new ArrayDeque<>();
        /** The project as it was before each task began, and when it was last checked. */
        private final Map<String, String> began = new HashMap<>(), checked = new HashMap<>();
        private boolean acting;
        Live(String local, String key, TeamRun run, Rewind.Watch watch) { this.local = local; this.key = key; this.run = run; this.watch = watch; }
    }
    private final Engine engine;
    private final Turns turns;
    private final Map<String, Live> lives = new LinkedHashMap<>();

    Teams(Engine engine, Turns turns) { this.engine = engine; this.turns = turns; }

    boolean idle() { return lives.isEmpty(); }
    /** Also true in the moments in which no member has a turn. */
    boolean working(String local) { return lives.containsKey(local); }
    boolean inProject(String key) { return lives.values().stream().anyMatch(live -> live.key.equals(key)); }

    // ---- What the user does ---------------------------------------------------------------------

    void start(JSONObject chat, JSONObject question, List<String> members) {
        File root = engine.documents.directory(chat.optString("workspaceKey")); String request = question.optString("text");
        TeamRun run = new TeamRun("run-" + UUID.randomUUID().toString().substring(0, 13), question.optString("id"), request.isBlank() ? "See the attached files." : request,
            members.get(0), members, root == null ? "" : root.getPath(), System.currentTimeMillis());
        know(run);
        begin(chat, run, run.start(System.currentTimeMillis()), null);
    }
    private void begin(JSONObject chat, TeamRun run, List<TeamRun.Command> first, JSONObject earlier) {
        String key = chat.optString("workspaceKey");
        Live live = new Live(chat.optString("id"), key, run, new Rewind.Watch(key, engine.rewind.begin(key, earlier)));
        lives.put(live.local, live);
        act(live, first);
    }
    private void know(TeamRun run) {
        JSONObject agents = engine.connections.snapshot();
        run.facts.putAll(facts(agents, run.members)); run.left.putAll(left(agents, run.members));
    }
    /** How much of its limit each member has left, in percent, as far as it is known. */
    static Map<String, Integer> left(JSONObject agents, List<String> members) {
        Map<String, Integer> out = new HashMap<>();
        for (String id : members) {
            JSONArray usage = agents.optJSONObject(id) == null ? null : agents.optJSONObject(id).optJSONArray("usage");
            for (int i = 0; usage != null && i < usage.length(); i++)
                if (!usage.optJSONObject(i).optBoolean("other")) out.merge(id, usage.optJSONObject(i).optInt("remaining"), Math::min);
        }
        return out;
    }
    /** What the lead should know about each member when it splits the work. */
    static Map<String, String> facts(JSONObject agents, List<String> members) {
        Map<String, String> out = new HashMap<>();
        for (String id : members) {
            JSONObject agent = agents.optJSONObject(id); Integer left = left(agents, List.of(id)).get(id); List<String> facts = new ArrayList<>();
            if (agent == null) continue;
            JSONArray models = agent.optJSONArray("models");
            for (int i = 0; models != null && i < models.length(); i++) if (!agent.optString("model").isEmpty() && models.optJSONObject(i).optString("id").equals(agent.optString("model"))) facts.add("uses " + models.optJSONObject(i).optString("label", agent.optString("model")));
            if (left != null) facts.add(left + "% of its usage limit is left");
            if (!facts.isEmpty()) out.put(id, String.join(", ", facts));
        }
        return out;
    }
    /** Stops all members at once. False when no team is working in this chat. */
    boolean stop(String local) {
        Live live = lives.get(local);
        if (live == null) return false;
        act(live, live.run.stop(System.currentTimeMillis()));
        return true;
    }
    void stopAll() { for (String local : List.copyOf(lives.keySet())) stop(local); }
    /**
     * A message the user sends while the team works. It reaches one member, or with {@code now} the lead, as a note.
     * False when it is an ordinary message: it has to wait, or to replace what is going on.
     */
    boolean hears(String local, JSONObject row, List<String> to, boolean now) throws IOException {
        Live live = lives.get(local);
        if (live == null || live.run.plain() || (now ? !to.isEmpty() : to.size() != 1 || !live.run.members.contains(to.get(0)))) return false;
        if (list(row, "attachments").length() > 0) {
            if (!now) return false;
            throw new IOException(t("Files cannot be added while the team is working. Send them with the next message, or stop the team first."));
        }
        act(live, live.run.userNote(now ? live.run.lead : to.get(0), row.optString("text"), System.currentTimeMillis()));
        return true;
    }
    void note(String runId, String to, String text) throws IOException {
        Live live = live(runId);
        if (live == null) throw new IOException(t("The team has already finished. Send a new message instead."));
        act(live, live.run.userNote(to, text, System.currentTimeMillis()));
    }
    void stopTask(String runId, String taskId) throws IOException {
        Live live = live(runId);
        if (live == null) throw new IOException(t("The team has already finished."));
        act(live, live.run.stopTask(taskId, System.currentTimeMillis()));
    }
    void retryTask(String runId, String taskId) throws Exception {
        Live live = live(runId); long now = System.currentTimeMillis();
        if (live != null) { act(live, live.run.retryTask(taskId, now)); return; }
        JSONObject chat = engine.owner("runs", runId), saved = saved(chat, runId);
        if (saved != null) {
            if (engine.working(chat.optString("id"))) throw new IOException(t("Wait until the agents are done, or stop them first."));
            engine.requireFolder(chat);
            File root = engine.documents.directory(chat.optString("workspaceKey"));
            TeamRun run = TeamRun.restore(copy(saved), root == null ? "" : root.getPath(), now);
            know(run);
            List<TeamRun.Command> first = run.retryTask(taskId, now);
            JSONObject earlier = run.checkpoint; run.checkpoint = null;
            begin(chat, run, first, earlier);
            return;
        }
        throw new IOException(t("This team's work is no longer available."));
    }
    private Live live(String runId) { for (Live live : lives.values()) if (live.run.id.equals(runId)) return live; return null; }
    private static JSONObject saved(JSONObject chat, String runId) {
        JSONArray runs = chat == null ? null : chat.optJSONArray("runs");
        for (int i = 0; runs != null && i < runs.length(); i++) if (runId.equals(runs.optJSONObject(i).optString("id"))) return runs.optJSONObject(i);
        return null;
    }

    // ---- What the run decides -------------------------------------------------------------------

    /** Carries out what the run wants next. Doing so can lead to more, which then waits its turn. */
    private void act(Live live, List<TeamRun.Command> commands) {
        live.todo.addAll(commands);
        if (live.acting) return;
        live.acting = true; show(live);
        try {
            for (TeamRun.Command next; (next = live.todo.poll()) != null;) {
                if (next instanceof TeamRun.StartTurn start) start(live, start);
                else if (next instanceof TeamRun.StopTurn stop && live.members.get(stop.turnId()) != null) turns.stop(live.members.get(stop.turnId()).turn);
                else if (next instanceof TeamRun.Deliver mail && live.members.get(mail.turnId()) != null) deliver(live.members.get(mail.turnId()));
                else if (next instanceof TeamRun.Finish end) finish(live, end);
            }
        } finally { live.acting = false; }
        if (lives.get(live.local) == live) show(live);
    }
    private void start(Live live, TeamRun.StartTurn start) {
        Member member = new Member(live, start.turnId(), start.taskId()); JSONObject chat = engine.session(live.local);
        live.members.put(member.id, member);
        String first = engine.access(chat).equals("read") ? READ_ONLY : "", brief = first + start.prompt(), task = start.taskId();
        member.shortBrief = first + start.brief();
        if (start.phase().equals("task") && !live.began.containsKey(task)) member.changes = engine.rewind.changes(live.watch, "", List.of()).thenApply(now -> { engine.later(() -> live.began.putIfAbsent(task, now.tree())); return ""; });
        else if (start.phase().equals("review")) {
            boolean again = live.run.turns.get(start.agent()).again; String since = again ? live.checked.getOrDefault(task, "") : "", all = again && since.isEmpty() ? "(All changes of the task: its state at the first check is not known any more.)\n" : "";
            member.changes = engine.rewind.changes(live.watch, since.isEmpty() ? live.began.getOrDefault(task, "") : since, live.run.task(task).files)
                .thenApply(now -> { engine.later(() -> live.checked.put(task, now.tree())); return now.changes().isEmpty() ? "" : all + now.changes(); });
        }
        member.turn = turns.start(live.local, start.agent(), live.run.messageId, brief, live.run.plain() ? obj() : labels(live, member.task, start.phase()), member, turn -> ended(member));
        live.run.message(member.id, member.turn.message.optString("id"));
    }
    private static JSONObject labels(Live live, String task, String phase) { return obj("runId", live.run.id, "taskId", task, "phase", phase); }
    /** Gives an agent what others wrote to it while it works. The others get it with their next tool result. */
    void deliver(Member member) {
        String notes = member.live.run.unread(member.id);
        if (!notes.isEmpty() && turns.tell(member.turn, notes)) member.live.run.takeNotes(member.id);
    }
    /** What a member has not read yet, to go out with the result of a tool. */
    String notes(Member member) { return member.live.run.takeNotes(member.id); }
    private void ended(Member member) {
        Live live = member.live; Turns.Turn turn = member.turn;
        TeamRun.End end = switch (turn.status()) {
            case "complete" -> TeamRun.End.COMPLETED;
            case "interrupted" -> TeamRun.End.STOPPED;
            default -> turn.failure == AgentErrors.Kind.LIMIT ? TeamRun.End.QUOTA
                : turn.failure == AgentErrors.Kind.SIGNED_OUT || Boolean.FALSE.equals(engine.connected(turn.agent)) ? TeamRun.End.LOST : TeamRun.End.FAILED;
        };
        String said = turn.message.optString(end == TeamRun.End.COMPLETED ? "text" : "error");
        Runnable report = () -> { if (lives.get(live.local) == live) act(live, live.run.turnEnded(member.id, end, said, System.currentTimeMillis())); };
        // Whoever checks the work has to know what its commands changed.
        if (!member.commands.isEmpty()) look(member, turn.commands.values(), report); else report.run();
    }
    private void finish(Live live, TeamRun.Finish end) {
        TeamRun run = live.run; JSONObject chat = engine.session(live.local); boolean plain = run.plain(), stopped = end.status().equals("stopped");
        lives.remove(live.local);
        if (chat == null) return;
        long now = System.currentTimeMillis();
        if (!plain && end.answer() != null && !end.answer().isBlank())
            list(chat, "messages").put(copyInto(labels(live, "", "report"), obj("id", UUID.randomUUID().toString(), "role", "assistant", "agent", run.lead, "text", end.answer(), "status", "complete", "error", "", "createdAt", now, "endedAt", now)));
        show(live);
        put(chat, "updatedAt", now);
        if (!live.local.equals(engine.threadId) && !stopped) put(chat, "news", end.status().equals("failed") ? "error" : "unread");
        settle(live);
        if (!stopped) engine.taskNotification(end.status().equals("failed") ? "failed" : "completed", chat.optString("title"),
            plain ? Turns.conclusion(last(live)) : end.status().equals("failed") ? end.note() : t("The team is done."), live.local, "");
        engine.persist(); engine.syncCurrentTurn(); engine.publish(); engine.stopServiceIfIdle();
        if (end.status().equals("done")) turns.next(live.local);
    }
    private static JSONObject copyInto(JSONObject target, JSONObject more) { for (Iterator<String> names = more.keys(); names.hasNext();) { String name = names.next(); put(target, name, more.opt(name)); } return target; }
    private static Turns.Turn last(Live live) { Turns.Turn last = null; for (Member member : live.members.values()) last = member.turn; return last; }
    /** One undo for everything the team did, from the start of the run to now. */
    private void settle(Live live) {
        List<HostCommand> commands = new ArrayList<>(); String run = live.run.id, message = last(live).message.optString("id");
        for (Member member : live.members.values()) commands.addAll(member.turn.commands.values());
        live.watch.since.thenAccept(id -> engine.later(() -> engine.rewind.settle(live.local, id, run, message, commands)));
    }
    /** Writes the run into the chat. As long as only the lead has answered there is no team to show. */
    private void show(Live live) {
        JSONObject chat = engine.session(live.local);
        if (live.run.plain() || chat == null) return;
        JSONArray messages = list(chat, "messages"), runs = list(chat, "runs"); JSONObject row = live.run.json();
        for (Member member : live.members.values()) {
            // A closing answer in which the lead hands out more work was a plan after all.
            String now = live.run.phase(member.id), phase = now.isEmpty() ? member.shown.isEmpty() ? "plan" : member.shown : now;
            int at = member.shown.equals(phase) ? -1 : Handoff.indexOf(messages, member.turn.message.optString("id"));
            if (at < 0) continue;
            member.shown = phase;
            copyInto(messages.optJSONObject(at), labels(live, member.task, phase));
        }
        int at = 0;
        while (at < runs.length() && !runs.optJSONObject(at).optString("id").equals(live.run.id)) at++;
        put(runs, at, row);
        engine.persistSoon(); engine.publishSoon();
    }

    // ---- What a member does ---------------------------------------------------------------------

    void tool(Member member, String name, JSONObject args, Engine.Reply answer) {
        Live live = member.live; TeamRun.Reply reply = live.run.tool(member.id, name, args, System.currentTimeMillis());
        act(live, reply.commands());
        if (!reply.text().contains(TeamBrief.CHANGES)) { answer.complete(obj("teamText", reply.text()), null); return; }
        engine.rewind.changes(live.watch, live.began.getOrDefault(reply.changesOf(), ""), live.run.task(reply.changesOf()).files)
            .thenAccept(now -> answer.complete(obj("teamText", TeamBrief.fill(reply.text(), now.changes())), null));
    }
    /** Reserves files before they change. Throws the reason when a teammate has one of them. */
    void claim(Member member, List<String> paths) {
        member.live.run.claim(member.id, inside(member, paths));
        show(member.live);
    }
    /** @param tried what {@link #changing} announced */
    void changed(Member member, List<String> paths, List<String> tried) {
        List<String> own = inside(member, paths); long now = System.currentTimeMillis();
        for (String path : inside(member, tried)) member.live.edited.put(member.live.run.claims.canonical(path), now);
        member.live.run.changed(member.id, own, now);
        show(member.live);
    }
    /** Codex writes these files itself in a moment. Until it says so, a look must not blame a command for them. */
    void changing(Member member, List<String> paths) { for (String path : inside(member, paths)) member.live.edited.put(member.live.run.claims.canonical(path), Long.MAX_VALUE); }
    /** Other places on the device belong to nobody. */
    private static List<String> inside(Member member, List<String> paths) {
        return paths.stream().filter(path -> { try { member.live.run.claims.canonical(path); return true; } catch (IllegalArgumentException elsewhere) { return false; } }).toList();
    }
    void commandStarted(Member member) { member.commands.add(new long[]{System.currentTimeMillis(), Long.MAX_VALUE}); }
    void commandEnded(Member member) {
        for (long[] command : member.commands) if (command[1] == Long.MAX_VALUE) { command[1] = System.currentTimeMillis(); break; }
        look(member, List.of(), () -> {});
    }
    private record Change(Member who, long written, List<String> others) {}
    /** Finds out what commands changed since the last look, and tells whoever is working on those files. */
    private void look(Member member, Collection<HostCommand> commands, Runnable then) {
        Live live = member.live;
        engine.rewind.look(live.watch, List.copyOf(commands), (found, last) -> {
            try {
                if (lives.get(live.local) != live) return;
                Map<Change, List<String>> changes = new LinkedHashMap<>();
                // A name that would be a place elsewhere on another system, such as "C:notes", cannot be claimed.
                found.keySet().retainAll(inside(member, List.copyOf(found.keySet())));
                found.entrySet().stream().limit(MOST_FILES).forEach(file -> {
                    // The time a file was written tells apart commands of several members. A copied file can carry an older one.
                    long written = file.getValue() >= last ? file.getValue() : last;
                    if (live.edited.entrySet().stream().anyMatch(edit -> edit.getValue() >= written && (file.getKey().equals(edit.getKey()) || file.getKey().startsWith(edit.getKey() + "/")))) return;
                    List<Member> running = live.members.values().stream().filter(other -> file.getValue() >= last && other.commands.stream().anyMatch(command -> command[0] <= written && written <= command[1])).toList();
                    // When it can have been several, it is most likely the one who works on the file.
                    FileClaims.Claim claim = running.size() < 2 ? null : live.run.claims.blocking(file.getKey(), "");
                    Member who = running.size() == 1 ? running.get(0) : running.stream().filter(other -> claim != null && other.turn.agent.equals(claim.owner)).findFirst().orElse(member);
                    changes.computeIfAbsent(new Change(who, written, running.stream().filter(other -> other != who).map(other -> other.turn.agent).toList()), key -> new ArrayList<>()).add(file.getKey());
                });
                live.edited.values().removeIf(at -> at < last);
                List<TeamRun.Command> next = new ArrayList<>();
                changes.forEach((change, paths) -> next.addAll(live.run.commandChanged(change.who.id, change.written, paths, change.others, System.currentTimeMillis())));
                if (!changes.isEmpty()) act(live, next);
            } finally { then.run(); } // The team waits for this.
        });
    }

    /** What was going on when the app ended is over. Its tasks can be tried again. */
    static void recover(JSONObject chat) {
        JSONArray runs = chat.optJSONArray("runs");
        for (int i = 0; runs != null && i < runs.length(); i++)
            if (runs.optJSONObject(i).optLong("endedAt") == 0) put(runs, i, TeamRun.restore(runs.optJSONObject(i), "", System.currentTimeMillis()).json());
    }
}
