package dev.mobilecodex.app.core;

import org.json.JSONArray;
import java.util.Set;
import java.util.regex.*;
import static dev.mobilecodex.app.core.Json.obj;

/** What mobile_grep looks for, and the matches so far. The caller walks the files; this bounds the result. */
public final class TextSearch {
    /** Generated or private folders that only bury the useful matches. */
    public static final Set<String> SKIPPED = Set.of(".git", "node_modules", ".gradle", "__pycache__", ".venv", ".dart_tool");
    private static final int MAX_MATCHES = 200, MAX_LINE = 300;
    private static final long TIME_MS = 15000;
    private final Pattern pattern, files;
    private final boolean fullPath;
    private final long deadline;
    public final JSONArray matches = new JSONArray();
    public boolean truncated;

    public TextSearch(String query, boolean regex, boolean ignoreCase, String glob) { this(query, regex, ignoreCase, glob, TIME_MS); }
    TextSearch(String query, boolean regex, boolean ignoreCase, String glob, long timeMs) {
        deadline = System.nanoTime() + timeMs * 1_000_000;
        try { pattern = Pattern.compile(query, (regex ? 0 : Pattern.LITERAL) | (ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0)); }
        catch (PatternSyntaxException e) { throw new IllegalArgumentException("query is not a valid regular expression: " + e.getDescription() + ". Leave out `regex` to search for the exact text."); }
        fullPath = glob.contains("/");
        files = glob.isBlank() ? null : Pattern.compile(glob(glob));
    }
    /** `*` stays inside a folder, `**` crosses folders, `{a,b}` is a choice. A pattern without `/` matches the file name. */
    private static String glob(String glob) {
        StringBuilder out = new StringBuilder();
        boolean choice = false;
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (glob.startsWith("**/", i)) { out.append("(?:.*/)?"); i += 2; }
            else if (glob.startsWith("**", i)) { out.append(".*"); i++; }
            else if (c == '*') out.append("[^/]*");
            else if (c == '?') out.append("[^/]");
            else if (c == '{' && !choice && glob.indexOf('}', i) > 0) { out.append("(?:"); choice = true; }
            else if (c == '}' && choice) { out.append(')'); choice = false; }
            else if (c == ',' && choice) out.append('|');
            else out.append(Pattern.quote(String.valueOf(c)));
        }
        return out.toString();
    }
    public boolean wants(String path) {
        return files == null || files.matcher(fullPath ? path : path.substring(path.lastIndexOf('/') + 1)).matches();
    }
    public boolean full() {
        if (matches.length() >= MAX_MATCHES || System.nanoTime() > deadline) truncated = true;
        return truncated;
    }
    public void add(String path, String text) {
        int number = 0;
        for (String line : text.split("\n", -1)) {
            number++;
            if (full()) return;
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            Matcher matcher = pattern.matcher(new Timed(line));
            try { if (!matcher.find()) continue; }
            catch (Slow | StackOverflowError tooHard) { truncated = true; return; }
            // In a long line (minified code) show the part around the match.
            int from = line.length() <= MAX_LINE ? 0 : Math.max(0, Math.min(matcher.start() - 80, line.length() - MAX_LINE));
            matches.put(obj("path", path, "line", number, "text", line.length() <= MAX_LINE ? line : line.substring(from, from + MAX_LINE)));
        }
    }
    private static final class Slow extends RuntimeException { Slow() { super(null, null, false, false); } }
    /** A pattern that backtracks forever is stopped from inside the match: it must read characters to go on. */
    private final class Timed implements CharSequence {
        private final CharSequence text;
        private int reads;
        Timed(CharSequence text) { this.text = text; }
        @Override public int length() { return text.length(); }
        @Override public char charAt(int index) {
            if ((++reads & 0xfff) == 0 && System.nanoTime() > deadline) throw new Slow();
            return text.charAt(index);
        }
        @Override public CharSequence subSequence(int start, int end) { return text.subSequence(start, end); }
        @Override public String toString() { return text.toString(); }
    }
}
