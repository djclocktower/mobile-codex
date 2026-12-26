package dev.mobilecodex.app;

import dev.mobilecodex.app.core.ToolArgs;
import dev.mobilecodex.app.core.ToolCatalog;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;
import static dev.mobilecodex.app.core.Json.obj;

/**
 * One job done by a team: a lead splits it, members work on their tasks at the same time, check each
 * other's results, and the lead closes with one answer.
 *
 * <p>Only rules live here. The engine reports what happened and carries out the returned commands; it
 * calls from one thread, passes the time in, and answers every {@link StartTurn} with exactly one
 * {@link #turnEnded}. After each event the run has either ended or a turn is running, and no run can
 * start more than {@link #MAX_TURNS} turns, so every run comes to an end.
 */
final class TeamRun {
    static final int MAX_TASKS = 8, MAX_REVIEWS = 2, MAX_TURNS = 30;
    /** A member with less of its limit left, in percent, gets work only when nobody else can do it or the lead asks for it. */
    static final int LOW = 25;
    private static final int MAX_TRIES = 2, MAX_ANSWERS = 6, MAX_NOTES = 60, MAX_FILES = 200, MAX_AGREEMENTS = 40;

    enum End { COMPLETED, FAILED, QUOTA, LOST, STOPPED }

    interface Command {}
    /**
     * phase: plan, task, review, reply or report.
     * brief: the prompt for an agent that still has its earlier turns of this run in its session, without what it was told there.
     */
    record StartTurn(String turnId, String agent, String phase, String taskId, String prompt, String brief) implements Command {}
    record StopTurn(String turnId, String agent) implements Command {}
    /** Unread notes wait for a working agent: push them now if its connection can, else {@link #takeNotes} goes out with its next tool result. */
    record Deliver(String turnId, String agent) implements Command {}
    /** answer: only set when no agent could write the closing answer. */
    record Finish(String status, String note, String answer) implements Command {}
    /** changesOf: the task whose changes belong where the text has {@link TeamBrief#CHANGES}, or empty. */
    record Reply(String text, List<Command> commands, String changesOf) { Reply(String text, List<Command> commands) { this(text, commands, ""); } }

    static final class Task {
        String id, title, brief, owner, reviewer = "", status = "waiting", summary = "", reviewNote = "", trouble = "";
        /** approved, changes, or empty when nobody gave a verdict. */
        String verdict = "";
        List<String> after = new ArrayList<>();
        /** files: changed so far. planned: what the lead expects to change. */
        final Set<String> files = new LinkedHashSet<>(), planned = new LinkedHashSet<>(), messageIds = new LinkedHashSet<>();
        /** The names of the agreements it relies on. */
        final Set<String> uses = new LinkedHashSet<>();
        /** open: any idle member may take it. fix: a review sent it back. byUser: the user stopped it. */
        boolean open, fix, byUser;
        /** The lead found it too small for a check by a teammate. */
        boolean small;
        int rounds, tries, failedReviews;
        long startedAt, endedAt;
        boolean settled() { return Set.of("done", "failed", "skipped").contains(status); }
        boolean lost() { return status.equals("failed") || status.equals("skipped"); }
    }
    static final class Note {
        /** verdict: set when this is the outcome of a check. Its owner reads it in the next briefing, so it is never mailed. */
        final String id, from, to, text, taskId, verdict;
        final long at;
        Note(String id, String from, String to, String text, String taskId, String verdict, long at) {
            this.id = id; this.from = from; this.to = to; this.text = text; this.taskId = taskId; this.verdict = verdict; this.at = at;
        }
    }
    /** Something several tasks have to do the same way. It is written down once and always given out as it is now. */
    static final class Agreement {
        final String name;
        String value, by;
        int version;
        long at;
        /** Who knows it as it is now. */
        final Set<String> known = new HashSet<>();
        Agreement(String name, String value, String by, int version, long at) { this.name = name; this.value = value; this.by = by; this.version = version; this.at = at; }
    }
    static final class Turn {
        final String id, agent, taskId;
        String phase, verdict = "", verdictNotes = "";
        boolean assigned, stopping;
        /** This checker also did the check before, so only what changed since then is new to it. */
        boolean again;
        /** What it saw on the board in this turn, or null. */
        Set<String> board;
        /** Who this reply turn answers. */
        final Set<String> askers = new LinkedHashSet<>();
        Turn(String id, String agent, String phase, String taskId) { this.id = id; this.agent = agent; this.phase = phase; this.taskId = taskId; }
    }
    /** Something an agent has not read yet. note is null for a message of the app itself. */
    record Mail(Note note, String text, boolean asks, Agreement agreement) { Mail(Note note, String text, boolean asks) { this(note, text, asks, null); } }

    final String id, messageId, request;
    final List<String> members;
    String lead, note = "", ended = "";
    final long startedAt;
    long endedAt;
    int turnsUsed;
    final List<Task> tasks = new ArrayList<>();
    final List<Note> notes = new ArrayList<>();
    /** By name, in small letters. */
    final Map<String, Agreement> agreements = new LinkedHashMap<>();
    final FileClaims claims;
    JSONObject checkpoint;
    /** Members that cannot work in this run any more, and why. */
    final Map<String, String> out = new LinkedHashMap<>();
    /** For the lead's plan: which model each member uses and how much of its limit is left. */
    final Map<String, String> facts = new HashMap<>();
    /** How much of its limit each member had left at the start, in percent. */
    final Map<String, Integer> left = new HashMap<>();
    final Map<String, Turn> turns = new LinkedHashMap<>();
    private final Map<String, List<Mail>> inbox = new HashMap<>();
    /** What each agent was told in turns of this run that it finished: "request" and the phases whose rules it knows. */
    private final Map<String, Set<String>> heard = new HashMap<>();
    private final Map<String, Integer> strikes = new HashMap<>();
    private final Map<String, List<Mail>> starting = new HashMap<>();
    private List<Command> commands = new ArrayList<>();
    private boolean opened, answered;
    private int leadFailures, answers;

    TeamRun(String id, String messageId, String request, String lead, List<String> members, String projectRoot, long now) {
        if (members.size() < 2 || !members.contains(lead) || Set.copyOf(members).size() != members.size())
            throw new IllegalArgumentException("A team needs at least two different members and a lead among them.");
        this.id = id; this.messageId = messageId; this.request = request; this.lead = lead;
        this.members = List.copyOf(members); this.startedAt = now;
        claims = new FileClaims(projectRoot);
    }

    // ---- Events ---------------------------------------------------------------------------

    List<Command> start(long now) { return advance(now); }

    /** text: the agent's final answer, or what went wrong. */
    List<Command> turnEnded(String turnId, End end, String text, long now) {
        Turn turn = turn(turnId);
        if (turn == null) return List.of();
        turns.remove(turn.agent);
        claims.release(turn.agent).forEach((path, agents) -> {
            for (String agent : agents) if (turns.containsKey(agent)) tell(agent, path + " is free now.");
        });
        if (end == End.QUOTA || end == End.LOST) drop(turn.agent, end == End.QUOTA ? "reached its usage limit" : "is not available");
        else if (end == End.COMPLETED) { strikes.remove(turn.agent); heard.computeIfAbsent(turn.agent, key -> new HashSet<>()).addAll(TeamBrief.told(turn)); }
        else if (!turn.stopping && strikes.merge(turn.agent, 1, Integer::sum) >= MAX_TRIES) drop(turn.agent, "failed twice in a row");
        boolean done = end == End.COMPLETED;
        String said = TeamBrief.summary(text);
        if (!turn.stopping) switch (turn.phase) {
            case "task" -> taskEnded(task(turn.taskId), turn, done, end, said, now);
            case "review" -> reviewEnded(task(turn.taskId), turn, done, said, now);
            case "reply" -> replyEnded(turn, done, text, now);
            default -> {
                if (done) { opened = true; leadFailures = 0; answered = !turn.assigned && tasks.stream().allMatch(Task::settled); }
                else if (!turn.assigned) {
                    note = TeamBrief.name(turn.agent) + " stopped: " + TeamBrief.reason(end, said);
                    // Losing a member is bounded by the team; a lead that is still here gets a second try.
                    if (!out.containsKey(turn.agent)) leadFailures++;
                }
            }
        }
        return advance(now);
    }
    /** Runs one team tool. An IllegalArgumentException carries a message the model can act on; nothing has changed then. */
    Reply tool(String turnId, String name, JSONObject args, long now) {
        Turn turn = working(turnId);
        ToolArgs.check(ToolCatalog.find(name), args);
        switch (name) {
            case "team_assign" -> {
                List<String> hints = assign(turn, args.optJSONArray("tasks"), args.optJSONArray("agreements"), now);
                List<Command> next = advance(now);
                return new Reply(TeamBrief.assigned(this, hints), next);
            }
            case "team_agree" -> {
                String told = agree(turn, args.optString("name").strip(), args.optString("value").strip(), now);
                return new Reply(told, advance(now));
            }
            case "team_note" -> {
                String to = recipient(args.optString("to"), turn.agent);
                if (notes.stream().filter(note -> note.verdict.isEmpty()).count() >= MAX_NOTES) throw new IllegalArgumentException("The team has written enough notes. Finish your turn; your summary reaches everyone.");
                post(turn.agent, to, args.optString("text").strip(), turn.taskId, !Set.of("reply", "report").contains(turn.phase), now);
                List<Command> next = advance(now);
                return new Reply(TeamBrief.sent(this, to), next);
            }
            case "team_review" -> {
                if (!turn.phase.equals("review")) throw new IllegalArgumentException("team_review is only for a turn in which you were asked to check a teammate's task.");
                String notes = TeamBrief.findings(args.optJSONArray("findings"), args.optString("notes").strip());
                if (args.optString("verdict").equals("changes") && notes.isEmpty()) throw new IllegalArgumentException("Say what has to change: one entry in findings for each problem.");
                turn.verdict = args.optString("verdict"); turn.verdictNotes = notes;
                return new Reply("Your verdict is recorded. End your turn with one sentence.", List.of());
            }
            default -> {
                String show = args.optString("show").strip();
                if (show.isEmpty()) return new Reply(TeamBrief.board(this, turn), List.of());
                Task task = find(tasks, show.toLowerCase(Locale.ROOT)); if (task == null) task = titled(tasks, show);
                if (task != null) return new Reply(TeamBrief.detail(this, turn.agent, task), List.of(), task.id);
                Agreement agreement = agreement(show);
                if (agreement == null) throw new IllegalArgumentException("There is no task or agreement “" + show + "” on the board. Tasks: " + String.join(", ", tasks.stream().map(t -> t.id).toList())
                    + (agreements.isEmpty() ? "." : ". Agreements: " + String.join(", ", agreements.values().stream().map(a -> a.name).toList()) + "."));
                agreement.known.add(turn.agent);
                return new Reply(TeamBrief.agreement(agreement), List.of());
            }
        }
    }
    /** Before a turn writes, deletes, renames or moves files: reserves them, or refuses and names who has them. */
    void claim(String turnId, List<String> paths) {
        Turn turn = working(turnId);
        for (String path : paths) {
            FileClaims.Claim other = claims.blocking(path, turn.agent);
            if (other == null) continue;
            claims.refuse(other, turn.agent);
            throw new IllegalArgumentException(TeamBrief.taken(this, claims.canonical(path), other));
        }
        for (String path : paths) claims.take(path, turn.agent, turn.taskId);
    }
    /** After a turn changed files it had claimed. */
    void changed(String turnId, List<String> paths, long now) {
        Turn turn = turn(turnId);
        if (turn == null) return;
        Task task = task(turn.taskId);
        for (String path : paths) {
            claims.changed(path, turn.agent, now);
            if (task != null && task.files.size() < MAX_FILES) task.files.add(claims.canonical(path));
        }
    }
    /**
     * After a command: what changed in the project while it ran, from comparing snapshots. Commands cannot
     * claim files beforehand, so free files become the turn's own now. A file that a teammate has and did
     * not touch since the command began was overwritten: both are told.
     * @param others teammates whose commands ran at that moment too, so that it could have been them
     */
    List<Command> commandChanged(String turnId, long since, List<String> paths, List<String> others, long now) {
        Turn turn = turn(turnId);
        if (turn == null) return List.of();
        List<String> own = new ArrayList<>(), unsure = new ArrayList<>(); Map<String, List<String>> taken = new LinkedHashMap<>();
        for (String path : paths) {
            FileClaims.Claim claim = claims.blocking(path, turn.agent), mine = claim == null ? claims.blocking(path, "") : null;
            if (claim == null) { claims.take(path, turn.agent, turn.taskId); own.add(path); if (mine != null && mine.changedAt < since) unsure.add(path); }
            else if (claim.changedAt < since) { own.add(path); taken.computeIfAbsent(claim.owner, key -> new ArrayList<>()).add(path); }
        }
        if (!others.isEmpty() && !unsure.isEmpty())
            tell(turn.agent, "Files you are working on changed while your command and one of " + String.join(" and ", others.stream().map(TeamBrief::name).toList()) + " were running: " + TeamBrief.list(unsure) + ". Read them again if your own command did not do that.");
        taken.forEach((owner, files) -> {
            tell(owner, "A command from " + TeamBrief.name(turn.agent) + " changed files you are working on: " + TeamBrief.list(files) + ". Read them again before you go on.");
            tell(turn.agent, "Your command also changed files " + TeamBrief.name(owner) + " is working on: " + TeamBrief.list(files) + ". It has been told. Avoid commands that rewrite files outside your task.");
        });
        changed(turnId, own, now);
        return drain();
    }
    /** What the agent has not read yet, for its next tool result; empty when there is nothing. */
    String takeNotes(String turnId) {
        Turn turn = turn(turnId);
        if (turn == null) return "";
        List<Mail> mail = takeMail(turn.agent);
        for (Mail item : mail) if (item.agreement != null) item.agreement.known.add(turn.agent);
        return TeamBrief.mail(mail);
    }
    /** The same without taking it, for a connection that may refuse it. */
    String unread(String turnId) {
        Turn turn = turn(turnId);
        return turn == null ? "" : TeamBrief.mail(inbox.getOrDefault(turn.agent, List.of()));
    }
    /** The user talks to the team: to one member or, with "all", to everyone. */
    List<Command> userNote(String to, String text, long now) {
        live();
        if (text.isBlank()) throw new IllegalArgumentException("Write a message first.");
        post("user", to.equals("all") ? to : recipient(to, "user"), text.strip(), "", true, now);
        return advance(now);
    }
    /** The user stops one task. The rest of the team goes on. */
    List<Command> stopTask(String taskId, long now) {
        live();
        Task task = task(taskId);
        if (task == null || task.settled()) throw new IllegalArgumentException("This task is not running.");
        for (Turn turn : turns.values()) if (turn.taskId.equals(taskId)) interrupt(turn);
        if (task.status.equals("review")) settle(task, "done", "", "You stopped the check.", now);
        else { settle(task, "skipped", "You stopped this task.", "", now); task.byUser = true; }
        return advance(now);
    }
    /** The user wants a failed or skipped task done after all, also when the run has ended. */
    List<Command> retryTask(String taskId, long now) {
        Task task = task(taskId);
        if (task == null || !task.lost()) throw new IllegalArgumentException("This task cannot be started again.");
        if (turnsUsed >= MAX_TURNS - 1) throw new IllegalArgumentException("This team has used all its turns. Send a new message to go on.");
        if (!ended.isEmpty()) { ended = ""; note = ""; endedAt = 0; out.clear(); strikes.clear(); leadFailures = 0; }
        opened = true; answered = false;
        revive(task, true);
        return advance(now);
    }
    List<Command> stop(long now) {
        if (!ended.isEmpty()) return List.of();
        halt("You stopped the team.", "You stopped the team before this was finished.", now);
        return drain();
    }
    /** The engine showed a turn as this message. */
    void message(String turnId, String messageId) {
        Turn turn = turn(turnId);
        Task task = turn == null ? null : task(turn.taskId);
        if (task != null) task.messageIds.add(messageId);
    }
    /** What this turn is about now: a closing turn in which the lead assigns more work becomes planning. */
    String phase(String turnId) { Turn turn = turn(turnId); return turn == null ? "" : turn.phase; }
    /** True for a run that was only the lead answering: the chat shows a normal answer and no team. */
    boolean plain() { return tasks.isEmpty() && notes.isEmpty(); }

    // ---- Scheduling -----------------------------------------------------------------------

    private List<Command> advance(long now) {
        while (ended.isEmpty()) {
            replaceMissing(now);
            if (startNext(now)) continue;
            if (!turns.isEmpty()) break;
            // Quiet: nobody works and nobody can start. What is left cannot be done any more.
            closeOpenTasks(now);
            if (answered) finish("", now);
            else if (alive().isEmpty() || leadFailures >= MAX_TRIES || turnsUsed >= MAX_TURNS) finish(TeamBrief.fallback(this), now);
            else begin(lead, tasks.isEmpty() && !opened ? "plan" : "report", null, now);
        }
        return drain();
    }
    /** Starts the most useful thing an idle member can do. Checks come first: they unblock the tasks that wait. */
    private boolean startNext(long now) {
        if (turnsUsed >= MAX_TURNS - 1) return false; // The last turn is for the closing answer.
        List<String> idle = alive();
        idle.removeAll(turns.keySet());
        if (idle.isEmpty()) return false;
        for (Task task : tasks) {
            if (!task.status.equals("review") || checking(task)) continue;
            String best = "";
            int rank = -1;
            for (String agent : idle) {
                int value = (agent.equals(task.reviewer) ? 4 : 0) + (tasks.stream().anyMatch(t -> t.owner.equals(agent) && ready(t)) ? 0 : 2) + (strikes.containsKey(agent) ? 0 : 1);
                if (!agent.equals(task.owner) && !spared(agent, task.owner) && value > rank) { best = agent; rank = value; }
            }
            if (!best.isEmpty()) { begin(best, "review", task, now); return true; }
        }
        for (Task task : tasks) if (ready(task) && idle.contains(task.owner)) { begin(task.owner, "task", task, now); return true; }
        for (Task task : tasks) if (ready(task) && task.open) for (String agent : idle) if (!spared(agent, "")) { task.owner = agent; begin(agent, "task", task, now); return true; }
        for (String agent : idle) if (inbox(agent).stream().anyMatch(this::wantsAnswer)) { begin(agent, "reply", null, now); return true; }
        return false;
    }
    /** Whether this member's limit is low and somebody else, now or in a moment, can do it instead. */
    private boolean spared(String agent, String except) { return low(agent) && alive().stream().anyMatch(other -> !other.equals(except) && !low(other)); }
    private boolean low(String agent) { return left.getOrDefault(agent, 100) < LOW; }
    private boolean ready(Task task) {
        return task.status.equals("changes") || task.status.equals("waiting") && task.after.stream().allMatch(id -> task(id).status.equals("done"));
    }
    private boolean checking(Task task) { return turns.values().stream().anyMatch(turn -> turn.phase.equals("review") && turn.taskId.equals(task.id)); }
    private boolean wantsAnswer(Mail mail) { return mail.asks && (mail.note.from.equals("user") || answers < MAX_ANSWERS); }

    private void begin(String agent, String phase, Task task, long now) {
        Turn turn = new Turn(id + "-" + ++turnsUsed, agent, phase, task == null ? "" : task.id);
        turns.put(agent, turn);
        if (phase.equals("task")) { task.status = "working"; task.endedAt = 0; if (task.startedAt == 0) task.startedAt = now; }
        if (phase.equals("review")) { turn.again = task.rounds > 0 && agent.equals(task.reviewer); task.reviewer = agent; }
        List<Mail> mail = new ArrayList<>(takeMail(agent));
        mail.removeIf(item -> item.agreement != null); // The briefing has them all.
        if (phase.equals("reply")) {
            for (Mail item : mail) if (item.asks) turn.askers.add(item.note.from);
            if (turn.askers.stream().anyMatch(members::contains)) answers++;
        }
        for (Agreement agreement : task != null ? agreements(task) : phase.equals("reply") ? List.<Agreement>of() : agreements.values()) agreement.known.add(agent);
        starting.put(turn.id, mail);
        commands.add(new StartTurn(turn.id, agent, phase, turn.taskId, "", ""));
    }
    private void taskEnded(Task task, Turn turn, boolean done, End end, String said, long now) {
        if (done) {
            task.summary = said; task.trouble = ""; task.fix = false;
            if (task.files.isEmpty()) settle(task, "done", said, "", now);
            else if (task.small) settle(task, "done", said, "Not checked: a small change.", now);
            else if (task.rounds >= MAX_REVIEWS) settle(task, "done", said, task.reviewNote + "\n(Changed after this check and not checked again.)", now);
            else { task.status = "review"; task.endedAt = 0; }
            return;
        }
        task.trouble = TeamBrief.name(turn.agent) + " stopped: " + TeamBrief.reason(end, said);
        task.status = task.fix ? "changes" : "waiting";
        // Running out of quota says nothing about the task, and it can happen only once per member.
        if (!out.containsKey(turn.agent) && ++task.tries >= MAX_TRIES) { settle(task, "failed", task.trouble, task.reviewNote, now); return; }
        task.open = true;
        String next = leastBusy(turn.agent);
        if (!next.isEmpty()) task.owner = next;
    }
    private void reviewEnded(Task task, Turn turn, boolean done, String said, long now) {
        if (!turn.verdict.isEmpty()) {
            task.verdict = turn.verdict.equals("approve") ? "approved" : "changes";
            notes.add(new Note("n" + (notes.size() + 1), turn.agent, task.owner, turn.verdictNotes, task.id, task.verdict, now));
        }
        if (turn.verdict.equals("changes")) {
            task.rounds++; task.reviewNote = turn.verdictNotes; task.fix = true; task.status = "changes";
        } else if (turn.verdict.equals("approve")) {
            task.rounds++; settle(task, "done", task.summary, turn.verdictNotes, now);
        } else if (done) settle(task, "done", task.summary, "Checked without a clear verdict: " + said, now);
        else {
            task.reviewer = "";
            if (!out.containsKey(turn.agent) && ++task.failedReviews >= MAX_TRIES) settle(task, "done", task.summary, "Not checked: the check failed.", now);
        }
    }
    private void replyEnded(Turn turn, boolean done, String text, long now) {
        for (String asker : turn.askers) {
            if (asker.equals("user")) continue;
            if (!done) tell(asker, TeamBrief.name(turn.agent) + " could not answer your question. Decide yourself.");
            else if (notes.stream().noneMatch(n -> n.from.equals(turn.agent) && n.to.equals(asker) && n.taskId.equals(turn.id)))
                post(turn.agent, asker, TeamBrief.clip(text.isBlank() ? "(no answer)" : text.strip(), 2000), "", false, now);
            // An answer the lead asked for while planning is worth another look.
            if (asker.equals(lead) && tasks.isEmpty()) answered = false;
        }
    }
    /** Hands the work and the lead of missing members to others, and lets work pass that nobody can check. */
    private void replaceMissing(long now) {
        List<String> alive = alive();
        if (alive.isEmpty()) return;
        if (out.containsKey(lead)) lead = alive.get(0);
        for (Task task : tasks) {
            if (task.settled() || task.status.equals("working")) continue;
            if (task.status.equals("review")) {
                if (!checking(task) && alive.stream().allMatch(task.owner::equals)) settle(task, "done", task.summary, "Not checked: nobody else was available.", now);
            } else if (out.containsKey(task.owner)) { task.owner = leastBusy(task.owner); task.open = true; }
        }
    }
    /** Only called when nobody works: a task still open here waits for something that will not come, or the turns are used up. */
    private void closeOpenTasks(long now) {
        boolean limit = turnsUsed >= MAX_TURNS - 1, nobody = alive().isEmpty();
        for (Task task : tasks) {
            if (task.settled()) continue;
            String why = nobody ? "No agent was left to do this." : limit ? "The team had used all its turns." : "";
            if (task.status.equals("review")) settle(task, "done", task.summary, "Not checked: " + why, now);
            else if (task.status.equals("changes")) settle(task, "failed", why + " Open points of the check: " + task.reviewNote, task.reviewNote, now);
            else {
                Task missing = task.after.stream().map(this::task).filter(Task::lost).findFirst().orElse(null);
                settle(task, "skipped", missing != null ? "Waited for “" + missing.title + "”, which was not finished."
                    : why.isEmpty() ? "Waited for a task that was not finished." : why, "", now);
            }
        }
    }
    private void finish(String answer, long now) {
        long lost = tasks.stream().filter(Task::lost).count();
        boolean failed = answered ? !tasks.isEmpty() && lost == tasks.size() : tasks.stream().noneMatch(task -> task.status.equals("done"));
        if (alive().isEmpty()) note = "No agent was available any more: " + TeamBrief.missing(this) + ".";
        else if (lost > 0) note = lost + " of " + tasks.size() + (tasks.size() == 1 ? " task was" : " tasks were") + " not finished.";
        end(failed ? "failed" : "done", answer, now);
    }
    private void end(String status, String answer, long now) {
        ended = status; endedAt = now; turns.clear(); claims.clear(); inbox.clear();
        commands.add(new Finish(status, note, answer));
    }
    private void halt(String why, String taskWhy, long now) {
        for (Turn turn : turns.values()) commands.add(new StopTurn(turn.id, turn.agent));
        for (Task task : tasks) {
            if (task.settled()) continue;
            if (task.status.equals("review")) settle(task, "done", task.summary, "Not checked: " + why, now);
            else settle(task, "skipped", taskWhy, task.reviewNote, now);
        }
        note = why;
        end("stopped", "", now);
    }

    // ---- Assigning ------------------------------------------------------------------------

    /** Checks the whole plan before anything changes, so a refused plan can simply be sent again. */
    private List<String> assign(Turn turn, JSONArray list, JSONArray shared, long now) {
        if (!turn.agent.equals(lead)) throw new IllegalArgumentException("Only the lead, " + TeamBrief.name(lead) + ", assigns tasks. Tell it with team_note what is missing.");
        if (turnsUsed >= MAX_TURNS - 1) throw new IllegalArgumentException("The team has used all its turns. Answer the user now with what is done.");
        List<String> hints = new ArrayList<>();
        Map<String, Task> plan = new LinkedHashMap<>();
        Map<String, Agreement> agreed = new LinkedHashMap<>();
        for (int i = 0; shared != null && i < shared.length(); i++) {
            JSONObject row = shared.optJSONObject(i); String name = row.optString("name").strip();
            if (agreed.put(key(name), new Agreement(name, row.optString("value").strip(), turn.agent, 1, now)) != null) throw new IllegalArgumentException("There are two agreements called “" + name + "”. Merge them.");
        }
        if (agreements.size() + agreed.keySet().stream().filter(name -> !agreements.containsKey(name)).count() > MAX_AGREEMENTS) throw full();
        Map<String, List<String>> after = new HashMap<>();
        for (Task task : tasks) after.put(task.id, new ArrayList<>(task.after));
        int fresh = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject row = list.optJSONObject(i);
            Task task = new Task(), old = titled(tasks, row.optString("title"));
            task.title = row.optString("title").strip(); task.brief = row.optString("brief").strip();
            if (titled(plan.values(), task.title) != null) throw new IllegalArgumentException("Two tasks are called “" + task.title + "”. Give each task its own title.");
            if (old != null && (!old.lost() || old.byUser))
                throw new IllegalArgumentException("There is already a task “" + old.title + "” (" + old.id + ", " + (old.byUser ? "stopped by the user" : TeamBrief.state(old)) + "). Assign only what is new, or a failed task again.");
            task.id = old != null ? old.id : "t" + (tasks.size() + ++fresh);
            task.small = !row.optBoolean("check", true);
            JSONArray files = row.optJSONArray("files");
            for (int j = 0; files != null && j < files.length(); j++) task.planned.add(claims.canonical(files.optString(j)));
            for (String name : strings(row.optJSONArray("uses"))) {
                Agreement known = agreed.getOrDefault(key(name), agreements.get(key(name)));
                if (task.uses.stream().noneMatch(other -> key(other).equals(key(name)))) task.uses.add(known == null ? name.strip() : known.name);
                if (known == null) hints.add("“" + name.strip() + "” is not agreed yet. “" + task.title + "” gets it as soon as someone fixes it with team_agree.");
            }
            plan.put(task.id, task);
        }
        if (tasks.size() + fresh > MAX_TASKS)
            throw new IllegalArgumentException("A team has at most " + MAX_TASKS + " tasks" + (tasks.isEmpty() ? "" : " and " + tasks.size() + " exist already") + ". Merge small ones.");
        List<Task> all = new ArrayList<>(tasks);
        all.replaceAll(task -> plan.getOrDefault(task.id, task));
        plan.values().forEach(task -> { if (!all.contains(task)) all.add(task); });

        int at = 0;
        for (Task task : plan.values()) {
            JSONObject row = list.optJSONObject(at++);
            String owner = row.optString("owner").strip().toLowerCase(Locale.ROOT);
            task.open = owner.equals("any");
            task.owner = task.open ? "" : member(owner);
            if (task.owner == null) throw new IllegalArgumentException("Nobody in this team is called “" + row.optString("owner") + "”. The owner of “" + task.title + "” must be one of: " + String.join(", ", alive()) + ", any.");
            if (out.containsKey(task.owner)) throw new IllegalArgumentException(TeamBrief.name(task.owner) + " " + out.get(task.owner) + ". Give “" + task.title + "” to one of: " + String.join(", ", alive()) + ", any.");
            JSONArray waits = row.optJSONArray("after");
            for (int j = 0; waits != null && j < waits.length(); j++) {
                String name = waits.optString(j).strip();
                Task first = titled(all, name);
                if (first == null) for (Task other : all) if (other.id.equalsIgnoreCase(name)) first = other;
                if (first == null) throw new IllegalArgumentException("“" + task.title + "” waits for “" + name + "”, which is not a task. Use the exact title of a task in this plan.");
                if (first == task) { hints.add("“" + task.title + "” cannot wait for itself; that was left out."); continue; }
                if (first.lost()) throw new IllegalArgumentException("“" + task.title + "” waits for “" + first.title + "”, which was not finished. Assign that task again too, or do not wait for it.");
                if (!task.after.contains(first.id)) task.after.add(first.id);
            }
            after.put(task.id, task.after);
        }
        for (Task task : plan.values()) {
            List<String> loop = path(task.id, task.id, after, new HashSet<>());
            if (loop != null) throw new IllegalArgumentException("These tasks wait for each other, so none could start: "
                + String.join(" → ", loop.stream().map(id -> "“" + find(all, id).title + "”").toList()) + ". Remove one of these `after` entries.");
        }
        for (Task task : plan.values()) for (Task other : all) {
            // Two tasks on one file would only block each other, so the later one waits.
            if (other == task || other.settled() || common(task, other).isEmpty()
                || path(task.id, other.id, after, new HashSet<>()) != null || path(other.id, task.id, after, new HashSet<>()) != null) continue;
            boolean later = !plan.containsKey(other.id) || all.indexOf(other) < all.indexOf(task);
            Task second = later ? task : other, first = later ? other : task;
            second.after.add(first.id);
            hints.add("“" + second.title + "” starts after “" + first.title + "” because both change " + common(task, other) + ".");
        }
        agreed.values().forEach(agreement -> { String told = settle(turn, agreement.name, agreement.value, now); if (!told.isEmpty()) hints.add(told); });
        for (Task task : plan.values()) {
            Task old = task(task.id);
            if (old == null) { tasks.add(task); continue; }
            task.files.addAll(old.files); task.messageIds.addAll(old.messageIds); task.trouble = old.trouble.isEmpty() ? old.summary : old.trouble;
            tasks.set(tasks.indexOf(old), task);
        }
        for (Task task : plan.values()) if (task.owner.isEmpty()) task.owner = leastBusy("");
        for (Task task : tasks) if (task.status.equals("skipped") && !task.byUser && task.after.stream().anyMatch(plan::containsKey)) revive(task, false);
        turn.assigned = true; answered = false;
        if (turn.phase.equals("report")) turn.phase = "plan";
        return hints;
    }
    private static String common(Task one, Task two) {
        return String.join(", ", one.planned.stream().filter(path -> two.planned.stream().anyMatch(other -> FileClaims.same(path, other))).toList());
    }
    /** The chain of tasks from one to another along `after`, or null. */
    private static List<String> path(String from, String to, Map<String, List<String>> after, Set<String> seen) {
        for (String next : after.getOrDefault(from, List.of())) {
            if (next.equals(to)) return new ArrayList<>(List.of(from, to));
            if (!seen.add(next)) continue;
            List<String> rest = path(next, to, after, seen);
            if (rest != null) { rest.add(0, from); return rest; }
        }
        return null;
    }
    /** Puts an unfinished task back to work together with what it needs and what waited for it. Only the user revives what the user stopped. */
    private void revive(Task task, boolean byUser) {
        task.status = "waiting"; task.verdict = ""; task.byUser = false; task.fix = false; task.tries = task.rounds = task.failedReviews = 0; task.endedAt = 0;
        if (task.trouble.isEmpty() && !task.files.isEmpty()) task.trouble = task.summary;
        task.summary = "";
        for (String need : task.after) if (task(need).lost() && (byUser || !task(need).byUser)) revive(task(need), byUser);
        for (Task other : tasks) if (other.status.equals("skipped") && !other.byUser && other.after.contains(task.id)) revive(other, byUser);
    }

    // ---- Agreements -----------------------------------------------------------------------

    private static String key(String name) { return name.strip().toLowerCase(Locale.ROOT); }
    Agreement agreement(String name) { return agreements.get(key(name)); }
    /** The agreements a task relies on, as they are now. */
    List<Agreement> agreements(Task task) { return task == null ? List.of() : task.uses.stream().map(this::agreement).filter(Objects::nonNull).toList(); }
    private static boolean uses(Task task, String name) { return task.uses.stream().anyMatch(other -> key(other).equals(key(name))); }
    private static IllegalArgumentException full() { return new IllegalArgumentException("A team has at most " + MAX_AGREEMENTS + " agreements. Fix only what others rely on."); }
    /** Nobody replaces what a teammate fixed without having seen it. */
    private String agree(Turn turn, String name, String value, long now) {
        Agreement old = agreement(name); Task own = task(turn.taskId);
        if (old == null && agreements.size() >= MAX_AGREEMENTS) throw full();
        if (old != null && old.value.equals(value)) { old.known.add(turn.agent); return "That is what is agreed already."; }
        if (old != null && !old.known.contains(turn.agent)) {
            old.known.add(turn.agent);
            throw new IllegalArgumentException("Nothing was changed. This is agreed already:\n" + TeamBrief.agreement(old) + "\nKeep to it, or call team_agree again if it really has to change.");
        }
        if (own != null && !own.settled() && !uses(own, name)) own.uses.add(name);
        String told = settle(turn, name, value, now);
        return (old == null ? "Agreed." : "Changed.") + (told.isEmpty() ? " Nobody else uses it at the moment; whoever starts a task that does gets it." : " " + told);
    }
    /** Writes it down and gives it to whoever works with it now. The answer says who that is and what is done already. */
    private String settle(Turn turn, String name, String value, long now) {
        Agreement agreement = agreement(name); boolean fresh = agreement == null;
        if (!fresh && agreement.value.equals(value)) return "";
        if (fresh) agreements.put(key(name), agreement = new Agreement(name, value, turn.agent, 1, now));
        else { agreement.value = value; agreement.by = turn.agent; agreement.version++; agreement.at = now; agreement.known.clear(); }
        agreement.known.add(turn.agent);
        List<String> told = new ArrayList<>(), late = new ArrayList<>();
        for (Turn other : turns.values()) {
            Task task = task(other.taskId);
            if (other == turn || other.stopping || task == null || !uses(task, name)) continue;
            List<Mail> waiting = inbox(other.agent);
            if (waiting.stream().noneMatch(item -> item.agreement != null && key(item.agreement.name).equals(key(name)))) put(other.agent, new Mail(null, "", false, agreement));
            told.add(TeamBrief.name(other.agent));
        }
        // Finished work was built on the old value. Nobody else would notice.
        if (!fresh) for (Task task : tasks) if (uses(task, name) && !task.id.equals(turn.taskId) && (task.status.equals("done") || task.status.equals("review")))
            late.add("“" + task.title + "” (" + task.id + ", " + TeamBrief.name(task.owner) + ")");
        return (told.isEmpty() ? "" : String.join(" and ", told) + (told.size() == 1 ? " gets" : " get") + " it with the next step.")
            + (late.isEmpty() ? "" : (told.isEmpty() ? "" : " ") + "Built on the old value of “" + name + "”: " + String.join(", ", late) + ". Look whether that still fits, and fix it or tell the lead.");
    }

    // ---- Small helpers --------------------------------------------------------------------

    private void post(String from, String to, String text, String taskId, boolean mayAsk, long now) {
        // An answer inside a reply turn has no task; its turn marks it so it is not sent twice.
        Turn sender = turns.get(from);
        Note item = new Note("n" + (notes.size() + 1), from, to, text, sender != null && sender.phase.equals("reply") ? sender.id : taskId, "", now);
        notes.add(item);
        for (String agent : members) {
            if (agent.equals(from) || out.containsKey(agent) || !to.equals("all") && !to.equals(agent)) continue;
            boolean asks = from.equals("user") ? to.equals(agent) || agent.equals(lead) : mayAsk && to.equals(agent) && (text.contains("?") || text.contains("？"));
            put(agent, new Mail(item, "", asks));
        }
    }
    private void tell(String agent, String text) { put(agent, new Mail(null, text, false)); }
    private void put(String agent, Mail mail) {
        inbox(agent).add(mail);
        Turn turn = turns.get(agent);
        if (turn != null && !turn.stopping) commands.add(new Deliver(turn.id, agent));
    }
    private List<Mail> inbox(String agent) { return inbox.computeIfAbsent(agent, key -> new ArrayList<>()); }
    private List<Mail> takeMail(String agent) { List<Mail> mail = inbox.remove(agent); return mail == null ? List.of() : mail; }
    /** Briefings are written last, when it is known who else starts at the same moment. */
    private List<Command> drain() {
        List<Command> next = commands;
        commands = new ArrayList<>();
        next.replaceAll(command -> {
            if (!(command instanceof StartTurn start)) return command;
            Turn turn = turns.get(start.agent); List<Mail> mail = starting.remove(start.turnId);
            return new StartTurn(start.turnId, start.agent, start.phase, start.taskId, TeamBrief.prompt(this, turn, mail, Set.of()), TeamBrief.prompt(this, turn, mail, heard.getOrDefault(start.agent, Set.of())));
        });
        return next;
    }
    private void drop(String agent, String why) {
        out.putIfAbsent(agent, why); inbox.remove(agent);
        note = TeamBrief.name(agent) + " " + why + ". The others go on with its work.";
    }
    private void interrupt(Turn turn) {
        if (turn.stopping) return;
        turn.stopping = true;
        commands.add(new StopTurn(turn.id, turn.agent));
    }
    private static void settle(Task task, String status, String summary, String reviewNote, long now) {
        task.status = status; task.summary = summary; task.reviewNote = reviewNote.strip(); task.fix = false; task.endedAt = now;
    }
    private void live() { if (!ended.isEmpty()) throw new IllegalArgumentException("The team has finished. Send a normal message instead."); }
    private Turn working(String turnId) {
        Turn turn = turn(turnId);
        if (turn == null || turn.stopping || out.containsKey(turn.agent)) throw new IllegalArgumentException("Your turn in this team has ended. Stop here.");
        return turn;
    }
    private Turn turn(String turnId) { for (Turn turn : turns.values()) if (turn.id.equals(turnId)) return turn; return null; }
    Task task(String taskId) { return find(tasks, taskId); }
    private static Task find(Collection<Task> tasks, String id) { for (Task task : tasks) if (task.id.equals(id)) return task; return null; }
    private static Task titled(Collection<Task> tasks, String title) {
        for (Task task : tasks) if (task.title.equalsIgnoreCase(title.strip())) return task;
        return null;
    }
    List<String> alive() { List<String> alive = new ArrayList<>(members); alive.removeAll(out.keySet()); return alive; }
    /** The member with the fewest open tasks; teammates before the lead. Empty when there is nobody but `except`. */
    private String leastBusy(String except) {
        String best = "";
        long least = Long.MAX_VALUE;
        for (String agent : alive()) {
            long load = tasks.stream().filter(task -> !task.settled() && agent.equals(task.owner)).count() * 2 + (agent.equals(lead) ? 1 : 0) + (low(agent) ? 100 : 0);
            if (!agent.equals(except) && load < least) { best = agent; least = load; }
        }
        return best;
    }
    private String member(String name) {
        for (String agent : members) if (agent.equals(name) || TeamBrief.name(agent).equalsIgnoreCase(name)) return agent;
        return null;
    }
    private String recipient(String value, String from) {
        String name = value.strip().toLowerCase(Locale.ROOT);
        if (name.equals("all") || name.equals("everyone")) return "all";
        if (name.equals("user")) throw new IllegalArgumentException("Notes go to teammates. What the user should know belongs in your final message.");
        String agent = member(name);
        List<String> others = alive();
        others.remove(from);
        if (agent == null) throw new IllegalArgumentException("Nobody in this team is called “" + value + "”. Use one of: " + String.join(", ", others) + ", all.");
        if (agent.equals(from)) throw new IllegalArgumentException("That is you. Use one of: " + String.join(", ", others) + ", all.");
        if (out.containsKey(agent)) throw new IllegalArgumentException(TeamBrief.name(agent) + " " + out.get(agent) + " and is no longer in this team.");
        return agent;
    }

    // ---- JSON -----------------------------------------------------------------------------

    String status() {
        if (!ended.isEmpty()) return ended;
        if (tasks.isEmpty()) return opened ? "reporting" : "planning";
        if (tasks.stream().allMatch(Task::settled)) return "reporting";
        return tasks.stream().allMatch(task -> task.settled() || task.status.equals("review")) ? "reviewing" : "working";
    }
    /** The TeamRun of docs/architecture.md, plus the few fields {@link #restore} needs. */
    JSONObject json() {
        JSONArray rows = new JSONArray(), said = new JSONArray(), agreed = new JSONArray();
        for (Agreement a : agreements.values()) agreed.put(obj("name", a.name, "value", a.value, "by", a.by, "version", a.version, "at", a.at));
        for (Task t : tasks) rows.put(obj("id", t.id, "title", t.title, "brief", t.brief, "owner", t.owner, "reviewer", t.reviewer, "after", new JSONArray(t.after),
            "status", t.status, "summary", t.summary, "reviewNote", t.reviewNote, "verdict", t.verdict, "rounds", t.rounds, "files", new JSONArray(t.files),
            "startedAt", t.startedAt, "endedAt", t.endedAt, "messageIds", new JSONArray(t.messageIds),
            "planned", new JSONArray(t.planned), "uses", new JSONArray(t.uses), "trouble", t.trouble, "open", t.open, "byUser", t.byUser, "small", t.small));
        for (Note n : notes) said.put(obj("id", n.id, "from", n.from, "to", n.to, "text", n.text, "taskId", task(n.taskId) == null ? "" : n.taskId, "verdict", n.verdict, "at", n.at));
        return obj("id", id, "messageId", messageId, "status", status(), "lead", lead, "members", new JSONArray(members), "startedAt", startedAt, "endedAt", endedAt,
            "note", note, "tasks", rows, "notes", said, "agreements", agreed, "claims", claims.json(), "checkpoint", checkpoint, "request", request, "turnsUsed", turnsUsed);
    }
    /**
     * A saved run after the app started again. No turn survives that, and unfinished work is never repeated
     * without the user: it becomes a stopped run whose tasks can be retried.
     */
    static TeamRun restore(JSONObject saved, String projectRoot, long now) {
        List<String> members = strings(saved.optJSONArray("members"));
        TeamRun run = new TeamRun(saved.optString("id"), saved.optString("messageId"), saved.optString("request"), saved.optString("lead"), members, projectRoot, saved.optLong("startedAt"));
        run.endedAt = saved.optLong("endedAt"); run.note = saved.optString("note"); run.turnsUsed = saved.optInt("turnsUsed"); run.checkpoint = saved.optJSONObject("checkpoint");
        JSONArray rows = saved.optJSONArray("tasks"), said = saved.optJSONArray("notes");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            Task t = new Task();
            t.id = row.optString("id"); t.title = row.optString("title"); t.brief = row.optString("brief"); t.owner = row.optString("owner"); t.reviewer = row.optString("reviewer");
            t.status = row.optString("status"); t.summary = row.optString("summary"); t.reviewNote = row.optString("reviewNote"); t.verdict = row.optString("verdict"); t.trouble = row.optString("trouble");
            t.after.addAll(strings(row.optJSONArray("after"))); t.files.addAll(strings(row.optJSONArray("files")));
            t.planned.addAll(strings(row.optJSONArray("planned"))); t.messageIds.addAll(strings(row.optJSONArray("messageIds"))); t.uses.addAll(strings(row.optJSONArray("uses")));
            t.open = row.optBoolean("open"); t.byUser = row.optBoolean("byUser"); t.small = row.optBoolean("small"); t.rounds = row.optInt("rounds");
            t.startedAt = row.optLong("startedAt"); t.endedAt = row.optLong("endedAt");
            run.tasks.add(t);
        }
        for (int i = 0; said != null && i < said.length(); i++) {
            JSONObject row = said.optJSONObject(i);
            run.notes.add(new Note(row.optString("id"), row.optString("from"), row.optString("to"), row.optString("text"), row.optString("taskId"), row.optString("verdict"), row.optLong("at")));
        }
        JSONArray agreed = saved.optJSONArray("agreements");
        for (int i = 0; agreed != null && i < agreed.length(); i++) {
            JSONObject row = agreed.optJSONObject(i);
            run.agreements.put(key(row.optString("name")), new Agreement(row.optString("name"), row.optString("value"), row.optString("by"), row.optInt("version", 1), row.optLong("at")));
        }
        String status = saved.optString("status");
        if (Set.of("done", "stopped", "failed").contains(status)) run.ended = status;
        else { run.halt("The app closed while the team was working.", "The app closed before this was finished.", now); run.drain(); }
        return run;
    }
    private static List<String> strings(JSONArray list) {
        List<String> out = new ArrayList<>();
        for (int i = 0; list != null && i < list.length(); i++) out.add(list.optString(i));
        return out;
    }
}
