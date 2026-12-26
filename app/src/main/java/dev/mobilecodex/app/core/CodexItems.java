package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.util.*;

/** Turns the items of a Codex turn into the parts of a message. */
public final class CodexItems {
    private CodexItems() {}

    /** Applies a started or completed item. False when it shows nothing. Images are handled by the caller, which stores them. */
    public static boolean apply(Activity activity, JSONObject item, boolean completed, String root) {
        String id = item.optString("id");
        switch (item.optString("type")) {
            case "agentMessage", "plan" -> {
                if (!completed) return false;
                activity.text("text", id, text(item, "text")); return true;
            }
            case "reasoning" -> {
                String text = join(item.optJSONArray("summary"));
                if (text.isBlank()) text = join(item.optJSONArray("content"));
                if (!completed || text.isBlank()) return false;
                activity.text("thinking", id, text); return true;
            }
            case "commandExecution" -> { return command(activity, item, id, root); }
            case "fileChange" -> { return edits(activity, item, id, root); }
            case "mcpToolCall" -> {
                activity.step(id, obj("kind", "tool", "title", ToolSteps.title(item.optString("server"), item.optString("tool"))));
                JSONObject error = item.optJSONObject("error"), result = item.optJSONObject("result");
                if (error != null) activity.step(id, obj("output", error.optString("message")));
                else if (result != null) activity.step(id, obj("output", texts(result.optJSONArray("content"))));
            }
            case "dynamicToolCall" -> {
                JSONObject args = item.optJSONObject("arguments");
                activity.step(id, ToolSteps.tool(item.optString("tool"), args == null ? obj() : args));
                if (completed && item.has("success") && !item.optBoolean("success", true)) activity.step(id, obj("output", texts(item.optJSONArray("contentItems"))));
            }
            case "webSearch" -> {
                JSONObject action = item.optJSONObject("action");
                String title = action == null ? "" : text(action, action.isNull("url") ? "query" : "url");
                if (title.isBlank()) title = text(item, "query");
                if (title.isBlank() && action != null) title = join(action.optJSONArray("queries")).replace("\n\n", ", ");
                activity.step(id, obj("kind", "web", "title", title, "state", completed ? "done" : "running"));
                return true;
            }
            case "collabAgentToolCall" -> activity.step(id, obj("kind", "tool", "title", ToolSteps.title("", item.optString("tool")), "output", text(item, "prompt")));
            case "contextCompaction" -> { activity.step(id, obj("kind", "tool", "title", "Shorten the conversation", "state", completed ? "done" : "running")); return true; }
            default -> { return false; }
        }
        activity.step(id, obj("state", state(item, completed)));
        return true;
    }
    private static String state(JSONObject item, boolean completed) {
        return switch (item.optString("status")) {
            case "failed", "interrupted" -> "failed";
            case "declined" -> "denied";
            case "completed" -> item.opt("success") == Boolean.FALSE ? "failed" : "done";
            default -> completed ? "done" : "running";
        };
    }
    private static boolean command(Activity activity, JSONObject item, String id, String root) {
        String command = ToolSteps.command(item.optString("command")), kind = "command", title = command, path = "";
        if (command.isBlank()) return false;
        JSONArray actions = item.optJSONArray("commandActions");
        JSONObject only = actions != null && actions.length() == 1 ? actions.optJSONObject(0) : null;
        if (only != null) {
            path = ToolSteps.relative(root, text(only, "path"));
            kind = switch (only.optString("type")) { case "read" -> "read"; case "listFiles" -> "list"; case "search" -> "search"; default -> kind; };
            String subject = kind.equals("search") ? text(only, "query") : kind.equals("command") ? "" : path;
            if (!subject.isBlank()) title = subject;
        }
        JSONObject fields = obj("kind", kind, "title", title, "path", path.isBlank() ? null : path);
        if (!item.isNull("aggregatedOutput")) put(fields, "output", item.optString("aggregatedOutput"));
        if (!item.isNull("exitCode")) put(fields, "exitCode", item.optInt("exitCode"));
        if (!item.isNull("durationMs")) put(fields, "ms", item.optLong("durationMs"));
        String state = state(item, false);
        put(fields, "state", state.equals("done") && item.optInt("exitCode") != 0 ? "failed" : state);
        activity.step(id, fields);
        return true;
    }
    private static boolean edits(Activity activity, JSONObject item, String id, String root) {
        JSONArray changes = item.optJSONArray("changes");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject fields = edit(changes.optJSONObject(i), root);
            put(fields, "state", state(item, false));
            activity.step(i == 0 ? id : id + "#" + i, fields);
        }
        return changes != null && changes.length() > 0;
    }
    /** One changed file as step fields. New and deleted files come as their whole text instead of a diff. */
    public static JSONObject edit(JSONObject change, String root) {
        JSONObject kind = change.optJSONObject("kind");
        String type = kind == null ? change.optString("kind") : kind.optString("type"), diff = text(change, "diff");
        String path = ToolSteps.relative(root, change.optString("path")), title = path, to = kind == null || text(kind, "move_path").isBlank() ? null : ToolSteps.relative(root, kind.optString("move_path"));
        if (to != null) title += " → " + to;
        if (type.equals("add")) diff = UnifiedDiff.of(path, null, diff);
        else if (type.equals("delete")) diff = UnifiedDiff.of(path, diff, null);
        else if (!diff.startsWith("---") && !diff.isBlank()) diff = "--- a/" + path + "\n+++ b/" + path + "\n" + diff;
        return obj("kind", type.equals("add") ? "create" : type.equals("delete") ? "delete" : "edit", "title", title, "path", path, "to", to, "diff", diff);
    }
    /** Every file a patch touches, also the new name of a moved one. */
    public static List<String> paths(JSONObject item, String root) {
        List<String> out = new ArrayList<>(); JSONArray changes = item.optJSONArray("changes");
        for (int i = 0; changes != null && i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i), kind = change.optJSONObject("kind");
            out.add(ToolSteps.relative(root, change.optString("path")));
            if (kind != null && !text(kind, "move_path").isBlank()) out.add(ToolSteps.relative(root, kind.optString("move_path")));
        }
        return out;
    }
    /** True for a command that Codex itself recognizes as only reading. */
    public static boolean onlyReads(JSONObject item) {
        JSONArray actions = item.optJSONArray("commandActions");
        for (int i = 0; actions != null && i < actions.length(); i++) if (!Set.of("read", "listFiles", "search").contains(actions.optJSONObject(i).optString("type"))) return false;
        return actions != null && actions.length() > 0;
    }
    private static String text(JSONObject value, String name) { return value.isNull(name) ? "" : value.optString(name); }
    private static String join(JSONArray lines) {
        List<String> out = new ArrayList<>();
        for (int i = 0; lines != null && i < lines.length(); i++) out.add(lines.optString(i));
        return String.join("\n\n", out);
    }
    private static String texts(JSONArray content) {
        List<String> out = new ArrayList<>();
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject part = content.optJSONObject(i);
            if (part != null && !part.optString("text").isBlank()) out.add(part.optString("text"));
        }
        return String.join("\n", out);
    }
}
