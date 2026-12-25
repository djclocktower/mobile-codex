package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.Test;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class FileToolsTest {
    private static String edit(String content, String from, String to, boolean all) { return TextEdit.apply("a.js", content, from, to, all); }
    private static String refused(String content, String from, String to) {
        return assertThrows(IllegalArgumentException.class, () -> edit(content, from, to, false)).getMessage();
    }
    @Test public void anEditReplacesExactlyOnePlace() {
        assertEquals("let b = 2;\n", edit("let a = 1;\n", "a = 1", "b = 2", false));
        assertEquals("nothing is read as a pattern", "$1\\n (x)", edit("a.* (x)", "a.*", "$1\\n", false));
        assertEquals("b", edit("ab", "a", "", false));
        assertEquals("b b b", edit("a a a", "a", "b", true));
        assertEquals("overlaps count once", "bb", edit("aaaa", "aa", "b", true));
    }
    @Test public void windowsLineEndsAreKept() {
        assertEquals("a\r\nX\r\nY\r\nd\r\n", edit("a\r\nb\r\nc\r\nd\r\n", "b\nc", "X\nY", false));
    }
    @Test public void refusalsSayHowToGoOn() {
        assertTrue(refused("a\nb\na\n", "a", "c").contains("2 times in a.js (lines 1, 3)"));
        assertTrue(refused("a\nb\na\n", "a", "c").contains("replace_all"));
        assertTrue(refused("one\n  two  = 3\n", "two = 3", "x").contains("Line 2 has the same words with different spacing"));
        assertTrue(refused("one", "three", "x").contains("not found in a.js. Read the file again"));
        assertTrue(refused("one", "", "x").contains("mobile_create"));
        assertTrue(refused("one", "one", "one").contains("the same"));
    }
    private static List<String> found(TextSearch search) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < search.matches.length(); i++) out.add(search.matches.optJSONObject(i).optInt("line") + ":" + search.matches.optJSONObject(i).optString("text"));
        return out;
    }
    @Test public void searchFindsLines() {
        TextSearch exact = new TextSearch("a.b", false, false, "");
        exact.add("x", "axb\r\n a.b(\r\nA.B");
        assertEquals(List.of("2: a.b("), found(exact));
        TextSearch loose = new TextSearch("^a.b$", true, true, "");
        loose.add("x", "axb\nxaxb\nA.B");
        assertEquals(List.of("1:axb", "3:A.B"), found(loose));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new TextSearch("(", true, false, "")).getMessage().contains("exact text"));
    }
    @Test public void searchIsBounded() {
        TextSearch many = new TextSearch("x", false, false, "");
        many.add("x", "x\n".repeat(500));
        assertEquals(200, many.matches.length());
        assertTrue(many.truncated);
        TextSearch wide = new TextSearch("needle", false, false, "");
        wide.add("x", "a".repeat(5000) + "needle" + "b".repeat(5000));
        String text = wide.matches.optJSONObject(0).optString("text");
        assertTrue(text.length() == 300 && text.contains("needle"));
    }
    @Test public void aPatternThatNeverEndsIsStopped() {
        // Only the clock ends this one: it backtracks for longer than anyone would wait.
        TextSearch slow = new TextSearch("a*a*a*a*a*a*a*a*b", true, false, "", 100);
        slow.add("x", "a".repeat(300));
        assertTrue(slow.truncated);
        assertEquals(0, slow.matches.length());
        TextSearch deep = new TextSearch("(a|b)*c", true, false, "");
        deep.add("x", "ab".repeat(200000));
        assertTrue("running out of stack ends the search, not the app", deep.truncated);
    }
    @Test public void globsChooseFiles() {
        assertTrue(new TextSearch("x", false, false, "*.js").wants("src/a.js"));
        assertFalse(new TextSearch("x", false, false, "*.js").wants("src/a.jsx"));
        TextSearch tree = new TextSearch("x", false, false, "src/**/*.{ts,tsx}");
        for (String path : List.of("src/a.ts", "src/ui/b.tsx", "src/ui/c/d.ts")) assertTrue(path, tree.wants(path));
        for (String path : List.of("lib/a.ts", "src/a.js", "src/a.tsxy")) assertFalse(path, tree.wants(path));
        assertTrue("odd patterns match nothing instead of failing", !new TextSearch("x", false, false, "{a,b").wants("c"));
    }

    private static void check(String tool, JSONObject args) { ToolArgs.check(ToolCatalog.find(tool), args); }
    private static String refusedArgs(String tool, JSONObject args) {
        return assertThrows(IllegalArgumentException.class, () -> check(tool, args)).getMessage();
    }
    @Test public void toolCallsAreCheckedAgainstTheirSchema() {
        JSONObject task = obj("title", "A", "brief", "b", "owner", "any", "after", array("B"), "files", array("a.js"));
        check("team_assign", obj("tasks", array(task)));
        check("mobile_edit", obj("path", "a", "old_string", "b", "new_string", ""));
        check("mobile_edit", obj("path", "a", "old_string", "b", "new_string", "", "replace_all", JSONObject.NULL));
        check("team_board", null);
        assertEquals("team_note: `text` is required. Nothing was changed.", refusedArgs("team_note", obj("to", "all")));
        assertTrue(refusedArgs("team_note", obj("to", "all", "text", 5)).contains("must be text"));
        assertTrue(refusedArgs("team_note", obj("to", "all", "text", "x".repeat(2001))).contains("at most 2000"));
        assertTrue(refusedArgs("team_note", obj("to", "all", "text", "x", "cc", "y")).contains("`cc` is not a known field. Use: text, to"));
        assertTrue(refusedArgs("team_review", obj("verdict", "ok", "notes", "x")).contains("approve, changes"));
        assertTrue(refusedArgs("team_assign", obj("tasks", new JSONArray())).contains("at least 1"));
        assertTrue(refusedArgs("team_assign", obj("tasks", array("A"))).contains("`tasks[0]` must be an object"));
        assertTrue(refusedArgs("team_assign", obj("tasks", array(obj("title", "A", "brief", "b", "owner", "x", "after", "B")))).contains("`tasks[0].after` must be a list"));
        assertTrue(refusedArgs("mobile_edit", obj("path", "a", "old_string", "b", "new_string", "c", "replace_all", "yes")).contains("true or false"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ToolCatalog.find("team_x")).getMessage().contains("team_x"));
    }
    @Test public void teamToolsAreOnlyInTheTeamCatalog() {
        Set<String> team = new HashSet<>();
        for (int i = 0; i < ToolCatalog.team().length(); i++) team.add(ToolCatalog.team().optJSONObject(i).optString("name"));
        assertEquals(ToolCatalog.TEAM, team);
        for (int i = 0; i < ToolCatalog.all().length(); i++) assertFalse(team.contains(ToolCatalog.all().optJSONObject(i).optString("name")));
    }
    @Test public void notesTravelNextToAResult() {
        assertEquals(1, ToolCatalog.result(obj("revision", "r")).optJSONArray("contentItems").length());
        JSONArray said = ToolCatalog.result(obj("revision", "r", "teamNotes", "hello")).optJSONArray("contentItems");
        assertEquals("{\"revision\":\"r\"}", said.optJSONObject(0).optString("text")); assertEquals("hello", said.optJSONObject(1).optString("text"));
        assertEquals("Done.", ToolCatalog.result(obj("teamText", "Done.")).optJSONArray("contentItems").optJSONObject(0).optString("text"));
    }
}
