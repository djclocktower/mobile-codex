package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.util.*;
import java.util.function.*;

/**
 * Everything the agents are waiting for the user to decide, in the order they asked. Nothing here ends by itself:
 * a request stays until it is answered, or until what asked for it is gone.
 */
public final class Approvals {
    /** The user's answer. A cancelled request is a refusal without one. */
    public record Decision(boolean allowed, boolean always, JSONObject answers, String note, boolean cancelled) {
        public static final Decision ALLOWED = new Decision(true, false, new JSONObject(), "", false), CANCELLED = new Decision(false, false, new JSONObject(), "", true);
        /** For the agent: that it was refused, and what the user wants instead. */
        public String refusal() { return cancelled ? "This was stopped." : "The user declined." + (note.isBlank() ? "" : " They said: " + note); }
    }
    private record Request(JSONObject view, String source, String rule, boolean permission, Consumer<Decision> answer) {
        boolean from(String origin) { return source.equals(origin) || source.startsWith(origin + "/"); }
    }
    private final Map<String, Request> requests = new LinkedHashMap<>();
    /** What the user always allows, for each chat. Kept in memory: a restart asks again. */
    private final Map<String, Set<String>> always = new HashMap<>();

    /**
     * @param view the Approval as the screen shows it, without id and canAlways
     * @param source what asked, for {@link #cancel}
     * @param rule what "always" would allow in this chat, or empty when it cannot be offered
     * @param permission whether it only asks to go ahead, so that full access answers it; not a question or a sign-in
     * @return the id, or empty when the user had allowed this for the whole chat
     */
    public synchronized String add(JSONObject view, String source, String rule, boolean permission, Consumer<Decision> answer) {
        if (!rule.isEmpty() && always.getOrDefault(view.optString("threadId"), Set.of()).contains(rule)) { answer.accept(Decision.ALLOWED); return ""; }
        String id = UUID.randomUUID().toString();
        JSONObject full = obj("id", id, "taskId", "", "title", "", "detail", "", "command", "", "path", "", "diff", "", "outside", "", "reason", "", "canAlways", !rule.isEmpty(), "questions", new JSONArray());
        for (Iterator<String> names = view.keys(); names.hasNext();) { String name = names.next(); if (!view.isNull(name)) put(full, name, view.opt(name)); }
        requests.put(id, new Request(full, source, rule, permission, answer));
        return id;
    }
    public void respond(String id, String decision, JSONObject answers, String note) {
        if (!Set.of("once", "always", "deny").contains(decision)) throw new IllegalArgumentException("Choose to allow or to deny this.");
        Request request;
        synchronized (this) {
            request = requests.get(id);
            if (request == null) throw new IllegalStateException("This request has already ended.");
            JSONArray questions = request.view().optJSONArray("questions");
            for (int i = 0; !decision.equals("deny") && i < questions.length(); i++) {
                JSONArray given = answers == null ? null : answers.optJSONArray(questions.optJSONObject(i).optString("id"));
                if (given == null || given.length() == 0) throw new IllegalArgumentException("Answer every question first.");
            }
            requests.remove(id);
            if (decision.equals("always") && !request.rule().isEmpty()) always.computeIfAbsent(request.view().optString("threadId"), key -> new HashSet<>()).add(request.rule());
        }
        request.answer().accept(new Decision(!decision.equals("deny"), decision.equals("always"), answers == null ? new JSONObject() : answers, note == null ? "" : note.trim(), false));
        if (decision.equals("always")) settle(request);
    }
    /** What the user just allowed for the whole chat also answers the same request of a teammate. */
    private void settle(Request allowed) {
        for (Request same : remove(r -> !r.rule().isEmpty() && r.rule().equals(allowed.rule()) && r.view().optString("threadId").equals(allowed.view().optString("threadId"))))
            same.answer().accept(Decision.ALLOWED);
    }
    /** Allows what this source, or a part of it, asks permission for. Its questions stay. */
    public void allow(String source) {
        for (Request request : remove(r -> r.permission() && r.from(source))) request.answer().accept(Decision.ALLOWED);
    }
    /** Refuses everything this source, or a part of it ("source/part"), still waits for. True when there was something. */
    public boolean cancel(String source) {
        List<Request> gone = remove(r -> r.from(source));
        for (Request request : gone) request.answer().accept(Decision.CANCELLED);
        return !gone.isEmpty();
    }
    /** Drops a request that was settled elsewhere, without answering it. */
    public boolean resolved(String source) { return !remove(r -> r.source().equals(source)).isEmpty(); }
    public synchronized void forget(String thread) { always.remove(thread); }
    public synchronized boolean waiting(String thread) { return requests.values().stream().anyMatch(r -> r.view().optString("threadId").equals(thread)); }
    public synchronized JSONArray view() { JSONArray out = new JSONArray(); for (Request request : requests.values()) out.put(request.view()); return out; }

    private synchronized List<Request> remove(Predicate<Request> match) {
        List<Request> found = new ArrayList<>();
        requests.values().removeIf(request -> match.test(request) && found.add(request));
        return found;
    }
}
