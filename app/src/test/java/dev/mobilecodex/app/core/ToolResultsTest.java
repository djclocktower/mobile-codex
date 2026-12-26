package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;
import org.json.*;
import org.junit.Test;

public class ToolResultsTest {
    private static JSONObject read(String text, Object... args) { return ToolResults.forAgent("mobile_read", obj(args), obj("path", "a.txt", "content", text, "sha256", "v1")); }

    @Test public void aFileOfOrdinarySizeComesWholeWithItsVersion() throws Exception {
        for (String text : new String[]{"", "one", "one\ntwo\n", "x".repeat(ToolResults.FILE)}) { assertEquals(text, read(text).getString("content")); assertEquals("v1", read(text).getString("sha256")); }
        assertEquals("asking for all of it changes nothing", "v1", read("one\ntwo\n", "offset", 1, "limit", 2).getString("sha256"));
    }

    @Test public void aLongFileComesInPartsThatMakeUpTheWhole() throws Exception {
        String line = "żółw 🐢 ".repeat(20) + "\n", text = line.repeat(1000) + "end"; StringBuilder all = new StringBuilder(); int offset = 1, parts = 0;
        while (offset > 0) {
            JSONObject part = read(text, "offset", offset); parts++;
            assertTrue(part.getString("content").length() <= ToolResults.FILE); assertFalse("a part is no basis for replacing the file", part.has("sha256"));
            all.append(part.getString("content"));
            java.util.regex.Matcher more = java.util.regex.Pattern.compile("More with offset (\\d+)").matcher(part.getString("note"));
            offset = more.find() ? Integer.parseInt(more.group(1)) : 0;
        }
        assertEquals(text, all.toString()); assertTrue(parts > 3);
    }

    @Test public void askedLinesAreExact() throws Exception {
        JSONObject part = read("1\n2\n3\n4", "offset", 2, "limit", 2);
        assertEquals("2\n3\n", part.getString("content")); assertEquals("2-3 of 4", part.getString("lines")); assertTrue(part.getString("note").contains("offset 4"));
        assertEquals("4", read("1\n2\n3\n4", "offset", 4).getString("content"));
        assertEquals("none: the file has 4", read("1\n2\n3\n4", "offset", 9).getString("lines"));
        JSONObject wide = read("🐢".repeat(30_000) + "\nnext\n");
        assertTrue(wide.getString("note").contains("too long and was cut")); assertTrue(wide.getString("note").contains("offset 2"));
        assertFalse(Character.isHighSurrogate(wide.getString("content").charAt(wide.getString("content").length() - 1)));
    }

    @Test public void outputReadsLikeAFinishedTerminal() {
        assertEquals("ok done\nnext\n", ToolResults.output("\u001b[32mok\u001b[0m done\r\nnext\n"));
        assertEquals("a\n100%\nb", ToolResults.output("a\n10%\r50%\r100%\nb"));
        assertEquals("100%", ToolResults.output("10%\r100%\r"));
        String cut = ToolResults.output("start\n" + "x".repeat(100_000) + "\nerror: it broke");
        assertTrue(cut.startsWith("start\n")); assertTrue(cut.endsWith("\nerror: it broke")); assertTrue(cut.contains("70022 characters left out")); assertTrue(cut.length() < ToolResults.OUTPUT + 200);
    }

    @Test public void listsAreShortAndSayWhatTheyLeaveOut() throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < 600; i++) rows.put(obj("name", "f" + i, "path", "src/f" + i, "directory", i == 0, "mime", "text/plain", "size", 1, "modified", 1));
        JSONObject list = ToolResults.forAgent("mobile_list", obj(), obj("path", "src", "entries", rows));
        assertEquals("f0/", list.getJSONArray("entries").getString(0)); assertEquals(500, list.getJSONArray("entries").length()); assertTrue(list.getString("note").startsWith("100 more"));
        JSONObject found = ToolResults.forAgent("mobile_search", obj(), obj("entries", array(rows.get(1)), "truncated", true));
        assertEquals("{\"entries\":[\"src/f1\"],\"truncated\":true}", found.toString().replace("\\/", "/"));
        JSONObject grep = ToolResults.forAgent("mobile_grep", obj(), obj("matches", array(obj("path", "a.js", "line", 3, "text", "  let x = 1;")), "truncated", false));
        assertEquals("a.js:3: let x = 1;", grep.getJSONArray("matches").getString(0)); assertFalse(grep.getBoolean("truncated"));
    }
}
