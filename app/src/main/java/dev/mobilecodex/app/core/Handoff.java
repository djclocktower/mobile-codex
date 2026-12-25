package dev.mobilecodex.app.core;

import org.json.*;
import java.util.*;
import java.util.regex.*;

/**
 * What an agent has to be told before it answers. It remembers its own turns, so it only gets a compact
 * account of what others wrote and did since, or of the whole chat when it is new here.
 */
public final class Handoff {
    private static final Pattern MENTION = Pattern.compile("(?<![\\p{L}\\p{N}_@/.])@(?:\"([^\"\\n]+)\"|([^\\s\"@]+))");
    /** What a team does among itself. The report and the finished tasks tell others what came of it. */
    private static final Set<String> INTERNAL = Set.of("plan", "review", "reply");
    private static final int BUDGET = 60_000, LONG = 6_000, RECENT = 4;
    private Handoff() {}

    /**
     * @param cursor the last message this agent has seen, or empty
     * @param remembers whether the agent still has its own session, and with it its earlier replies
     * @param upTo the index of the message it is about to answer
     */
    public static String missed(JSONArray messages, String agent, String cursor, boolean remembers, int upTo) {
        int from = remembers ? indexOf(messages, cursor) + 1 : 0;
        ArrayDeque<String> lines = new ArrayDeque<>();
        int size = 0; boolean omitted = false;
        for (int i = upTo - 1; i >= from; i--) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null || INTERNAL.contains(message.optString("phase")) || remembers && agent.equals(author(message)) && "complete".equals(message.optString("status", "complete"))) continue;
            String line = line(message, upTo - i <= RECENT ? LONG : LONG / 4);
            if (line.isEmpty()) continue;
            if (size + line.length() > BUDGET) { omitted = true; break; }
            lines.addFirst(line); size += line.length();
        }
        if (lines.isEmpty()) return "";
        return "[Earlier in this chat. This is background: it is already done, do not do it again."
            + (omitted ? " The oldest messages are left out." : "") + "]\n\n" + String.join("\n\n", lines) + "\n\n[New message]\n";
    }
    /** What others already answered to the message this agent is about to answer too. */
    public static String replies(JSONArray messages, int after) {
        List<String> lines = new ArrayList<>();
        for (int i = after + 1; i < messages.length(); i++) {
            String line = "assistant".equals(messages.optJSONObject(i).optString("role")) ? line(messages.optJSONObject(i), LONG) : "";
            if (!line.isEmpty()) lines.add(line);
        }
        return lines.isEmpty() ? "" : "\n\n[Already answered by others. Do not repeat it: add only what is missing or wrong, or say briefly that you agree.]\n\n" + String.join("\n\n", lines);
    }
    /** Files named in a message as @path or @"path with spaces". */
    public static List<String> mentions(String text) {
        Set<String> paths = new LinkedHashSet<>();
        Matcher found = MENTION.matcher(text);
        while (found.find()) paths.add(found.group(1) != null ? found.group(1) : found.group(2).replaceFirst("[.,;:!?)\\]]+$", ""));
        paths.remove("");
        return new ArrayList<>(paths);
    }
    public static int indexOf(JSONArray messages, String id) {
        for (int i = messages.length() - 1; i >= 0 && !id.isEmpty(); i--) if (id.equals(messages.optJSONObject(i).optString("id"))) return i;
        return -1;
    }
    /** Messages from before agents were recorded are Codex's. */
    public static String author(JSONObject message) {
        String role = message.optString("role"), agent = message.optString("agent");
        return !role.equals("assistant") ? role : agent.isEmpty() ? "codex" : agent;
    }
    private static String line(JSONObject message, int limit) {
        String author = author(message), text = message.optString("text").trim(), did = deeds(message.optJSONArray("parts"));
        if (!Set.of("user", "claude", "codex", "gemini", "local").contains(author)) return "";
        if (text.length() > limit) text = text.substring(0, limit * 2 / 3) + "\n[…]\n" + text.substring(text.length() - limit / 3);
        JSONArray files = message.optJSONArray("attachments");
        if (files != null && files.length() > 0) text += "\n(" + files.length() + (files.length() == 1 ? " file attached)" : " files attached)");
        if (text.isBlank() && did.isEmpty()) return "";
        String name = author.equals("user") ? "User" : author.substring(0, 1).toUpperCase(Locale.ROOT) + author.substring(1);
        // An unfinished reply matters most: whoever continues has to know how far it got.
        String ended = switch (message.optString("status")) { case "interrupted" -> " (was stopped)"; case "error" -> " (failed before finishing)"; default -> ""; };
        return name + ended + ": " + text.trim() + did;
    }
    /** Which files it changed and what it ran: that is what the next agent finds in the project. */
    private static String deeds(JSONArray parts) {
        Set<String> files = new LinkedHashSet<>(), commands = new LinkedHashSet<>();
        for (int i = 0; parts != null && i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null || !"done".equals(part.optString("state"))) continue;
            String kind = part.optString("kind"), title = part.optString("title");
            if (Set.of("edit", "create", "delete").contains(kind)) files.add((kind.equals("delete") ? "deleted " : "") + title);
            else if (kind.equals("command") && title.length() <= 200) commands.add(title);
        }
        return list("\n(changed: ", files) + list("\n(ran: ", commands);
    }
    private static String list(String label, Set<String> values) {
        if (values.isEmpty()) return "";
        List<String> shown = new ArrayList<>(values);
        int more = shown.size() - 20;
        return label + String.join(", ", more > 0 ? shown.subList(more, shown.size()) : shown) + (more > 0 ? " and " + more + " more" : "") + ")";
    }
}
