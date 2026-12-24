package dev.mobilecodex.app.core;

import java.util.*;

/** Small unified diffs for edits whose text before and after is known. */
public final class UnifiedDiff {
    private static final int CONTEXT = 3, TABLE_LIMIT = 4_000_000;
    private UnifiedDiff() {}

    /** Null stands for a file that does not exist on that side. */
    public static String of(String path, String before, String after) {
        List<String> old = lines(before), now = lines(after);
        int start = 0, oldEnd = old.size(), nowEnd = now.size();
        while (start < oldEnd && start < nowEnd && old.get(start).equals(now.get(start))) start++;
        while (oldEnd > start && nowEnd > start && old.get(oldEnd - 1).equals(now.get(nowEnd - 1))) { oldEnd--; nowEnd--; }
        List<String> rows = new ArrayList<>();
        for (int i = Math.max(0, start - CONTEXT); i < start; i++) rows.add(" " + old.get(i));
        int first = rows.size();
        changed(old.subList(start, oldEnd), now.subList(start, nowEnd), rows);
        if (rows.size() == first) return "";
        for (int i = oldEnd; i < Math.min(old.size(), oldEnd + CONTEXT); i++) rows.add(" " + old.get(i));
        StringBuilder out = new StringBuilder("--- ").append(before == null ? "/dev/null" : "a/" + path)
            .append("\n+++ ").append(after == null ? "/dev/null" : "b/" + path).append('\n');
        hunks(rows, Math.max(0, start - CONTEXT), before == null, after == null, out);
        return out.toString();
    }
    /** Added and removed lines of a unified diff. */
    public static int[] counts(String diff) {
        int added = 0, removed = 0; boolean hunk = false;
        for (String line : diff.split("\n")) {
            if (line.startsWith("@@")) hunk = true;
            else if (line.startsWith("diff --git ")) hunk = false;
            else if (!hunk && (line.startsWith("+++") || line.startsWith("---"))) continue;
            else if (line.startsWith("+")) added++;
            else if (line.startsWith("-")) removed++;
        }
        return new int[] {added, removed};
    }
    private static List<String> lines(String text) {
        if (text == null || text.isEmpty()) return List.of();
        List<String> lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
        if (lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        else lines.set(lines.size() - 1, lines.get(lines.size() - 1) + "\n\\ No newline at end of file");
        return lines;
    }
    /** The longest common subsequence keeps unchanged lines; very large changes become one block. */
    private static void changed(List<String> old, List<String> now, List<String> rows) {
        if ((long) old.size() * now.size() > TABLE_LIMIT) {
            for (String line : old) rows.add("-" + line);
            for (String line : now) rows.add("+" + line);
            return;
        }
        int[][] common = new int[old.size() + 1][now.size() + 1];
        for (int i = old.size() - 1; i >= 0; i--) for (int j = now.size() - 1; j >= 0; j--)
            common[i][j] = old.get(i).equals(now.get(j)) ? common[i + 1][j + 1] + 1 : Math.max(common[i + 1][j], common[i][j + 1]);
        int i = 0, j = 0;
        while (i < old.size() || j < now.size()) {
            if (i < old.size() && j < now.size() && old.get(i).equals(now.get(j))) { rows.add(" " + old.get(i)); i++; j++; }
            else if (i < old.size() && (j == now.size() || common[i + 1][j] >= common[i][j + 1])) rows.add("-" + old.get(i++));
            else rows.add("+" + now.get(j++));
        }
    }
    private static void hunks(List<String> rows, int offset, boolean created, boolean deleted, StringBuilder out) {
        int oldLine = offset, newLine = offset, i = 0;
        while (i < rows.size()) {
            int change = i;
            while (change < rows.size() && rows.get(change).charAt(0) == ' ') change++;
            if (change == rows.size()) return;
            int from = Math.max(i, change - CONTEXT), to = change, quiet = 0;
            oldLine += from - i; newLine += from - i;
            for (int k = change; k < rows.size() && quiet <= CONTEXT * 2; k++) {
                if (rows.get(k).charAt(0) == ' ') quiet++; else { quiet = 0; to = k + 1; }
            }
            to = Math.min(rows.size(), to + CONTEXT);
            int olds = 0, news = 0;
            for (String row : rows.subList(from, to)) { if (row.charAt(0) != '+') olds++; if (row.charAt(0) != '-') news++; }
            out.append("@@ -").append(created ? 0 : oldLine + (olds == 0 ? 0 : 1)).append(',').append(olds)
                .append(" +").append(deleted ? 0 : newLine + (news == 0 ? 0 : 1)).append(',').append(news).append(" @@\n");
            for (String row : rows.subList(from, to)) out.append(row).append('\n');
            oldLine += olds; newLine += news; i = to;
        }
    }
}
