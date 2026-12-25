package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.util.regex.Pattern;

/**
 * What an agent reads of a tool's result. It stays in the conversation and is read again with every later step, which
 * counts against the user's plan: long results are cut, and always say so and how to get the rest.
 */
public final class ToolResults {
    static final int FILE = 40_000, OUTPUT = 30_000, ENTRIES = 500;
    private static final Pattern COLOURS = Pattern.compile("\u001b(?:\\[[0-9;?]*[ -/]*[@-~]|\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\))");
    private ToolResults() {}

    public static JSONObject forAgent(String tool, JSONObject args, JSONObject result) {
        return switch (tool) {
            case "mobile_read" -> file(args, result);
            case "mobile_exec" -> { JSONObject out = copy(result); put(out, "output", output(result.optString("output"))); yield out; }
            case "mobile_list", "mobile_search" -> entries(tool.equals("mobile_list"), result);
            case "mobile_grep" -> matches(result);
            default -> result;
        };
    }
    /** The asked lines, or as many whole ones as fit. */
    private static JSONObject file(JSONObject args, JSONObject result) {
        String text = result.optString("content"); int first = Math.max(1, args.optInt("offset", 1)), limit = args.optInt("limit", 0);
        if (limit <= 0) limit = Integer.MAX_VALUE;
        if (first == 1 && limit == Integer.MAX_VALUE && text.length() <= FILE) return result;
        int start = 0, line = 1;
        while (line < first && start < text.length()) { int next = text.indexOf('\n', start); start = next < 0 ? text.length() : next + 1; line++; }
        int end = start, taken = 0; boolean broken = false;
        while (end < text.length() && taken < limit) {
            int next = text.indexOf('\n', end); next = next < 0 ? text.length() : next + 1;
            if (next - start > FILE) { if (taken == 0) { end = whole(text, start + FILE); taken = 1; broken = true; } break; }
            end = next; taken++;
        }
        if (start == 0 && end == text.length()) return result;
        int total = (int) text.chars().filter(c -> c == '\n').count() + (text.isEmpty() || text.endsWith("\n") ? 0 : 1);
        // Without the version nobody can replace the whole file after seeing only a part of it.
        return obj("path", result.opt("path"), "content", text.substring(start, end), "lines", taken == 0 ? "none: the file has " + total : first + "-" + (first + taken - 1) + " of " + total,
            "note", (broken ? "Line " + first + " is too long and was cut; mobile_exec can show other parts of it. " : "") + (first + taken <= total ? "More with offset " + (first + taken) + ", or find the place with mobile_grep. " : "")
                + "Change this file with mobile_edit.");
    }
    /** Never between the two halves of one character. */
    private static int whole(String text, int at) { return at < text.length() && Character.isLowSurrogate(text.charAt(at)) ? at - 1 : at; }
    /** What a terminal would show in the end: no colours, and of a line that was written over again only the last state. */
    static String output(String raw) {
        String text = COLOURS.matcher(raw).replaceAll("").replace("\r\n", "\n");
        if (text.indexOf('\r') >= 0) {
            StringBuilder out = new StringBuilder();
            for (String line : text.split("(?<=\n)")) {
                String shown = line.replaceFirst("\r+(\n?)$", "$1");
                out.append(shown.substring(shown.lastIndexOf('\r') + 1));
            }
            text = out.toString();
        }
        if (text.length() <= OUTPUT) return text;
        // The start says what ran, the end how it went.
        int head = whole(text, OUTPUT / 3), tail = whole(text, text.length() - OUTPUT * 2 / 3);
        return text.substring(0, head) + "\n[… " + (tail - head) + " characters left out. To see them, run a narrower command, for example with grep, head or tail …]\n" + text.substring(tail);
    }
    private static JSONObject entries(boolean list, JSONObject result) {
        JSONArray rows = result.optJSONArray("entries"), out = new JSONArray();
        for (int i = 0; rows != null && i < Math.min(rows.length(), ENTRIES); i++) {
            JSONObject row = rows.optJSONObject(i);
            out.put(row.optString(list ? "name" : "path") + (row.optBoolean("directory") ? "/" : ""));
        }
        JSONObject brief = list ? obj("path", result.opt("path"), "entries", out) : obj("entries", out);
        if (rows != null && rows.length() > ENTRIES) put(brief, "note", (rows.length() - ENTRIES) + " more entries are left out. Find a file with mobile_search.");
        if (result.optBoolean("truncated")) put(brief, "truncated", true);
        return brief;
    }
    private static JSONObject matches(JSONObject result) {
        JSONArray rows = result.optJSONArray("matches"), out = new JSONArray(); int size = 0; boolean cut = false;
        for (int i = 0; rows != null && i < rows.length() && !cut; i++) {
            JSONObject row = rows.optJSONObject(i); String line = row.optString("path") + ":" + row.optInt("line") + ": " + row.optString("text").strip();
            if (cut = (size += line.length()) > OUTPUT) break;
            out.put(line);
        }
        JSONObject brief = obj("matches", out, "truncated", cut || result.optBoolean("truncated"));
        if (cut) put(brief, "note", "More matches are left out. Search in one folder with path, or for something more exact.");
        return brief;
    }
}
