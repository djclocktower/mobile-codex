package dev.mobilecodex.app.core;

import java.util.*;

/** Git's diff as an agent should read it: only the changed places, file by file, and never more than it can use. */
public final class ChangeText {
    /** In characters. A larger change is named instead, and whoever needs it opens the file. */
    static final int FILE = 10_000, ALL = 24_000;
    private ChangeText() {}
    private record Part(String path, String what, String body, int added, int removed) {
        String text() { return path + what + "\n" + body; }
        String named() { return path + what + ": " + added + " lines added, " + removed + " removed. Too long to show here; open the file.\n"; }
    }

    /** Empty when nothing changed. */
    public static String of(String diff) {
        List<Part> parts = new ArrayList<>();
        // Every line of a file's content starts with a space, plus, minus or backslash, so only Git itself writes this.
        for (String one : diff.split("(?m)^(?=diff --git )")) if (one.startsWith("diff --git ")) parts.add(part(one));
        // Small changes first, so that one large file does not push all others out.
        List<Part> order = new ArrayList<>(parts); order.sort(Comparator.comparingInt(part -> part.text().length()));
        Set<Part> shown = Collections.newSetFromMap(new IdentityHashMap<>()); int room = ALL;
        for (Part part : order) if (part.text().length() <= Math.min(FILE, room)) { shown.add(part); room -= part.text().length(); }
        StringBuilder out = new StringBuilder();
        for (Part part : parts) out.append(shown.contains(part) ? part.text() : part.named());
        return out.toString().stripTrailing();
    }
    private static Part part(String text) {
        int end = text.indexOf('\n'), start = 0, added = 0, removed = 0;
        String head = end < 0 ? text : text.substring(0, end), names = head.substring("diff --git ".length());
        // "a/PATH b/PATH", both the same: renames are not looked for.
        String path = names.startsWith("a/") && names.length() > 5 ? names.substring(2, 2 + (names.length() - 5) / 2) : names;
        StringBuilder body = new StringBuilder(); String what = ""; boolean content = false;
        for (String line : text.split("\n")) {
            if (line.startsWith("@@")) { content = true; int at = line.indexOf("@@", 2); body.append(at < 0 ? line : line.substring(0, at + 2)).append('\n'); continue; }
            if (!content) {
                if (line.startsWith("new file")) what = " (new)"; else if (line.startsWith("deleted file")) what = " (deleted)"; else if (line.startsWith("Binary files")) what += " (not text)";
                continue;
            }
            if (line.startsWith("+")) added++; else if (line.startsWith("-")) removed++;
            body.append(line).append('\n');
        }
        return new Part(path, what, body.toString(), added, removed);
    }
}
