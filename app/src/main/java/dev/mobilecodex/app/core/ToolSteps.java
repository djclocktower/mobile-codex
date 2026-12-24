package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.util.*;
import java.util.regex.*;

/** Describes what an agent's tool call does in the user's terms: its kind, and the command, file or query itself. */
public final class ToolSteps {
    private static final Pattern SHELL = Pattern.compile("^(?:\\S*/)?(?:ba|z|da)?sh(?:\\.exe)? -l?c (.+)$", Pattern.DOTALL);
    private ToolSteps() {}

    /** The app's own tools, which every agent gets under the same names. */
    public static JSONObject tool(String name, JSONObject args) {
        String path = args.optString("path");
        return switch (name) {
            case "mobile_exec" -> obj("kind", "command", "title", args.optString("command"));
            case "mobile_read" -> obj("kind", "read", "title", path, "path", path);
            case "mobile_list" -> obj("kind", "list", "title", path.isEmpty() ? "Project files" : path, "path", path);
            case "mobile_search", "mobile_grep" -> obj("kind", "search", "title", args.optString("query", args.optString("pattern", path)));
            case "mobile_write", "mobile_edit" -> obj("kind", "edit", "title", path, "path", path);
            case "mobile_create" -> obj("kind", "create", "title", path, "path", path);
            case "mobile_mkdir" -> obj("kind", "create", "title", path + "/", "path", path);
            case "mobile_delete" -> obj("kind", "delete", "title", path, "path", path);
            case "mobile_rename" -> obj("kind", "edit", "title", path + " → " + args.optString("name"), "path", path);
            case "mobile_move" -> obj("kind", "edit", "title", path + " → " + args.optString("destination") + "/", "path", path);
            case "mobile_phone_action" -> obj("kind", "phone", "title", words(args.optString("action", "Use the phone")));
            case "mobile_phone_screen" -> obj("kind", "phone", "title", "Look at the screen");
            case "mobile_phone_apps" -> obj("kind", "phone", "title", "List the apps");
            case "mobile_phone_status" -> obj("kind", "phone", "title", "Check phone access");
            default -> obj("kind", "tool", "title", words(name.replaceFirst("^mobile_", "")));
        };
    }
    /** "create_issue" of the server "github" reads "Create issue (github)". */
    public static String title(String server, String tool) { return words(tool) + (server.isBlank() ? "" : " (" + server + ")"); }
    private static String words(String name) {
        String text = name.replaceAll("([a-z])([A-Z])", "$1 $2").replaceAll("[_\\-.]+", " ").trim().toLowerCase(Locale.ROOT);
        return text.isEmpty() ? "Use a tool" : text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
    }
    /** The command as someone would type it, without the shell that runs it. */
    public static String command(String command) {
        Matcher shell = SHELL.matcher(command.trim());
        if (!shell.matches()) return command.trim();
        String inner = shell.group(1).trim(); char quote = inner.charAt(0);
        if (inner.length() < 2 || quote != '\'' && quote != '"' || inner.charAt(inner.length() - 1) != quote) return inner;
        inner = inner.substring(1, inner.length() - 1);
        return quote == '\'' ? inner.replace("'\\''", "'").replace("'\"'\"'", "'") : inner.replaceAll("\\\\([\"\\\\$`])", "$1");
    }
    /** Inside the project, paths are shown relative to it. */
    public static String relative(String root, String path) {
        String base = root.endsWith("/") || root.endsWith("\\") ? root : root + (root.contains("\\") ? "\\" : "/");
        return !root.isEmpty() && path.startsWith(base) ? path.substring(base.length()).replace('\\', '/') : path;
    }
}
