package dev.mobilecodex.app.core;

import java.util.ArrayList;
import java.util.List;

/** Exact text replacement for mobile_edit. Refusals tell the model how to make the next try work. */
public final class TextEdit {
    private TextEdit() {}
    public static String apply(String path, String content, String from, String to, boolean all) {
        if (from.isEmpty()) throw new IllegalArgumentException("old_string is empty. Give the exact text to replace, or use mobile_create for a new file.");
        if (from.equals(to)) throw new IllegalArgumentException("old_string and new_string are the same. Nothing was changed.");
        // Models answer with plain line feeds even when the file uses Windows line ends.
        if (!content.contains(from) && content.contains("\r\n") && !from.contains("\r")) {
            from = from.replace("\n", "\r\n");
            to = to.replace("\r\n", "\n").replace("\n", "\r\n");
        }
        List<Integer> found = new ArrayList<>();
        for (int at = content.indexOf(from); at >= 0; at = content.indexOf(from, at + from.length())) found.add(at);
        if (found.isEmpty()) {
            int near = similar(content, from);
            throw new IllegalArgumentException("old_string was not found in " + path + ". "
                + (near > 0 ? "Line " + near + " has the same words with different spacing. " : "")
                + "Read the file again and copy the text exactly, including spaces and line breaks.");
        }
        if (found.size() > 1 && !all) {
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < Math.min(found.size(), 8); i++) lines.append(i == 0 ? "" : ", ").append(line(content, found.get(i)));
            throw new IllegalArgumentException("old_string appears " + found.size() + " times in " + path + " (lines " + lines
                + (found.size() > 8 ? ", …" : "") + "). Include more of the surrounding text so it is unique, or set replace_all to change every one.");
        }
        StringBuilder out = new StringBuilder();
        int kept = 0;
        for (int at : found) { out.append(content, kept, at).append(to); kept = at + from.length(); }
        return out.append(content, kept, content.length()).toString();
    }
    private static int line(String content, int at) {
        int line = 1;
        for (int i = 0; i < at; i++) if (content.charAt(i) == '\n') line++;
        return line;
    }
    /** The line where the first line of the wanted text appears once spacing is ignored, or 0. */
    private static int similar(String content, String from) {
        String wanted = "";
        for (String row : from.split("\n")) if (!(wanted = row.replaceAll("\\s+", "")).isEmpty()) break;
        if (wanted.length() < 4) return 0;
        String[] rows = content.split("\n", -1);
        for (int i = 0; i < rows.length; i++) if (rows[i].replaceAll("\\s+", "").contains(wanted)) return i + 1;
        return 0;
    }
}
