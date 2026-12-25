package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class ActivityTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final JSONObject message = obj("id", "m");
    private final Activity activity = new Activity(message);
    private JSONObject part(int index) throws Exception { activity.flush(); return message.getJSONArray("parts").getJSONObject(index); }
    private void item(boolean completed, Object... fields) { CodexItems.apply(activity, obj(fields), completed, "/work/project"); }

    @Test public void partsKeepTheOrderThingsHappened() throws Exception {
        activity.stream("thinking", "", "Let me "); activity.stream("thinking", "", "look.");
        activity.stream("text", "", "I will run "); String id = activity.stream("text", "", "the tests.");
        activity.step("tool-1", obj("kind", "command", "title", "npm test"));
        activity.output("tool-1", "1 passing\n"); activity.output("tool-1", "2 passing\n");
        activity.step("tool-1", obj("state", "done", "exitCode", 0));
        activity.stream("text", "", "All good.");
        assertEquals("Let me look.", part(0).getString("text")); assertEquals("thinking", part(0).getString("type"));
        assertEquals("I will run the tests.", part(1).getString("text")); assertEquals(id, part(1).getString("id"));
        assertEquals("1 passing\n2 passing\n", part(2).getString("output")); assertEquals("done", part(2).getString("state")); assertTrue(part(2).getLong("ms") > 0);
        assertEquals("All good.", part(3).getString("text")); assertEquals("All good.", message.getString("text"));
        // After a restart the saved parts are continued, not repeated.
        Activity again = new Activity(message); again.stream("text", "", " Bye."); again.flush();
        assertEquals(4, message.getJSONArray("parts").length()); assertEquals("All good. Bye.", message.getString("text"));
    }
    @Test public void outputKeepsItsEndAndDiffsTheirStart() throws Exception {
        activity.step("a", obj("kind", "command", "title", "yes"));
        for (int i = 0; i < 5000; i++) activity.output("a", "line " + i + "\n");
        String output = part(0).getString("output");
        assertTrue(output.length() <= Activity.OUTPUT_LIMIT + 2); assertTrue(output.endsWith("line 4999\n"));
        activity.step("b", obj("kind", "edit", "title", "x", "diff", "--- a/x\n+++ b/x\n@@ -1 +1,9000 @@\n" + "+0123456789\n".repeat(9000)));
        assertEquals(9000, part(1).getInt("additions")); assertTrue(part(1).getString("diff").length() <= Activity.DIFF_LIMIT + 2);
    }
    @Test public void nothingStaysRunningAfterTheEnd() throws Exception {
        activity.step("a", obj("title", "sleep 100")); activity.image("i", obj());
        activity.close(false, "Stopped.");
        assertEquals("failed", part(0).getString("state")); assertEquals("failed", part(1).getString("state")); assertEquals("Stopped.", part(1).getString("error"));
    }
    @Test public void olderMessagesBecomeLight() throws Exception {
        JSONArray messages = new JSONArray();
        for (int i = 0; i < 25; i++) {
            JSONObject row = obj("id", "m" + i); Activity steps = new Activity(row);
            for (int n = 0; n < 10; n++) steps.step("s" + n, obj("title", "cmd", "output", "x".repeat(15000), "state", "done"));
            messages.put(row);
        }
        Activity.trimOlder(messages);
        assertTrue(messages.getJSONObject(0).toString().length() < 50_000); assertTrue(messages.getJSONObject(24).toString().length() > 150_000);
    }
    @Test public void aLongTurnIsCutToWhatFitsButNeverItsAnswer() throws Exception {
        String answer = "What it said. ".repeat(60_000);
        for (int n = 0; n < 100; n++) { activity.stream("thinking", "t" + n, "It thinks. ".repeat(2000)); activity.step("s" + n, obj("title", "cmd", "output", "x".repeat(15000), "state", "done")); }
        activity.stream("text", "a", answer); activity.close(true, "");
        assertEquals(answer, message.getString("text")); assertEquals(answer, part(200).getString("text")); int rest = message.toString().length() - 2 * answer.length(); assertTrue(rest + " characters", rest < 1_000_000);
        // Chats of versions that kept everything are cut the same way when they are taken over.
        JSONArray old = new JSONArray(); for (int i = 0; i < 25; i++) old.put(obj("id", "m" + i, "text", answer, "parts", array(obj("type", "thinking", "text", "y".repeat(3_000_000)), obj("type", "text", "text", answer))));
        Activity.trimAll(old);
        for (int i : new int[]{0, 24}) { JSONObject row = old.getJSONObject(i); assertEquals(answer, row.getString("text")); assertEquals(answer, row.getJSONArray("parts").getJSONObject(1).getString("text")); assertTrue(row.getJSONArray("parts").getJSONObject(0).getString("text").length() < 2000); }
    }
    @Test public void codexCommandsShowWhatWasTyped() throws Exception {
        item(false, "type", "commandExecution", "id", "c1", "command", "/bin/bash -lc 'npm test -- --grep '\\''a b'\\'''", "status", "inProgress", "aggregatedOutput", null, "exitCode", null,
            "commandActions", array(obj("type", "unknown", "command", "npm test")));
        assertEquals("npm test -- --grep 'a b'", part(0).getString("title")); assertEquals("running", part(0).getString("state"));
        item(true, "type", "commandExecution", "id", "c1", "command", "/bin/bash -lc 'npm test'", "status", "failed", "aggregatedOutput", "1 failing", "exitCode", 1, "durationMs", 1200);
        assertEquals("failed", part(0).getString("state")); assertEquals(1, part(0).getInt("exitCode")); assertEquals("1 failing", part(0).getString("output")); assertEquals(1200, part(0).getLong("ms"));
        item(true, "type", "commandExecution", "id", "c2", "command", "bash -lc \"sed -n 1,20p src/app.js\"", "status", "completed", "exitCode", 0,
            "commandActions", array(obj("type", "read", "command", "sed", "name", "app.js", "path", "/work/project/src/app.js")));
        assertEquals("read", part(1).getString("kind")); assertEquals("src/app.js", part(1).getString("title")); assertEquals("done", part(1).getString("state"));
        item(true, "type", "commandExecution", "id", "c3", "command", "rg TODO", "status", "declined", "commandActions", array(obj("type", "search", "command", "rg TODO", "query", "TODO", "path", null)));
        assertEquals("search", part(2).getString("kind")); assertEquals("TODO", part(2).getString("title")); assertEquals("denied", part(2).getString("state"));
        assertEquals(3, message.getJSONArray("parts").length());
    }
    @Test public void codexEditsCarryAUnifiedDiffPerFile() throws Exception {
        item(true, "type", "fileChange", "id", "f1", "status", "completed", "changes", array(
            obj("path", "/work/project/new.txt", "kind", obj("type", "add"), "diff", "one\ntwo\n"),
            obj("path", "/work/project/src/a.js", "kind", obj("type", "update", "move_path", null), "diff", "@@ -1,2 +1,2 @@\n a\n-b\n+c\n"),
            obj("path", "gone.txt", "kind", obj("type", "delete"), "diff", "bye\n")));
        assertEquals("create", part(0).getString("kind")); assertEquals("new.txt", part(0).getString("path")); assertEquals(2, part(0).getInt("additions"));
        assertTrue(part(0).getString("diff").startsWith("--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1,2 @@\n+one\n+two\n"));
        assertEquals("edit", part(1).getString("kind")); assertEquals("src/a.js", part(1).getString("title")); assertEquals(1, part(1).getInt("additions")); assertEquals(1, part(1).getInt("deletions"));
        assertEquals("delete", part(2).getString("kind")); assertEquals(1, part(2).getInt("deletions"));
    }
    @Test public void otherCodexItemsReadLikePlainWords() throws Exception {
        item(true, "type", "reasoning", "id", "r1", "summary", array("Checking the code"), "content", array());
        item(true, "type", "mcpToolCall", "id", "m1", "server", "github", "tool", "create_issue", "status", "completed", "arguments", obj(), "result", obj("content", array(obj("type", "text", "text", "#12"))), "error", null);
        item(false, "type", "dynamicToolCall", "id", "d1", "tool", "mobile_write", "arguments", obj("path", "src/b.js", "content", "x"), "status", "inProgress");
        item(true, "type", "webSearch", "id", "w1", "query", "maplibre", "action", obj("type", "openPage", "url", "https://maplibre.org"));
        item(true, "type", "agentMessage", "id", "a1", "text", "Done.");
        assertEquals("Checking the code", part(0).getString("text"));
        assertEquals("Create issue (github)", part(1).getString("title")); assertEquals("#12", part(1).getString("output"));
        assertEquals("edit", part(2).getString("kind")); assertEquals("src/b.js", part(2).getString("title")); assertEquals("running", part(2).getString("state"));
        assertEquals("https://maplibre.org", part(3).getString("title")); assertEquals("web", part(3).getString("kind"));
        assertEquals("Done.", message.getString("text"));
        assertFalse(CodexItems.apply(activity, obj("type", "userMessage", "id", "u"), true, ""));
    }
    @Test public void diffsApplyWithGit() throws Exception {
        Random random = new Random(7); File root = temp.newFolder();
        for (int round = 0; round < 60; round++) {
            StringBuilder before = new StringBuilder(), after = new StringBuilder();
            for (int i = 0; i < 40; i++) {
                String line = "line " + random.nextInt(12) + "\n"; int kind = random.nextInt(10);
                if (kind != 0) before.append(line);
                if (kind > 1) after.append(kind == 2 ? "changed " + i + "\n" : line);
            }
            if (round % 3 == 0) after.append("no newline at the end");
            if (before.toString().equals(after.toString())) { assertEquals("", UnifiedDiff.of("f.txt", before.toString(), after.toString())); continue; }
            Files.write(new File(root, "f.txt").toPath(), before.toString().getBytes(StandardCharsets.UTF_8));
            Files.write(new File(root, "p.diff").toPath(), UnifiedDiff.of("f.txt", before.toString(), after.toString()).getBytes(StandardCharsets.UTF_8));
            ProcessOutput.run(new ProcessBuilder("git", "apply", "p.diff").directory(root), 1 << 16, 10);
            assertEquals(after.toString(), new String(Files.readAllBytes(new File(root, "f.txt").toPath()), StandardCharsets.UTF_8));
        }
    }
    @Test public void aCopyOfTheMessageIsContinued() throws Exception {
        activity.stream("text", "t", "One"); activity.step("s", obj("kind", "command", "title", "ls", "state", "running")); activity.flush();
        JSONObject saved = new JSONObject(message.toString()); Activity activity = new Activity(saved);
        activity.step("s", obj("state", "done")); activity.stream("text", "u", "Two"); activity.flush();
        assertEquals("done", saved.getJSONArray("parts").getJSONObject(1).getString("state")); assertEquals("Two", saved.getJSONArray("parts").getJSONObject(2).getString("text"));
        assertEquals("running", message.getJSONArray("parts").getJSONObject(1).getString("state"));
    }
    @Test public void aStepIsRunningUntilItsStateSaysOtherwise() {
        assertFalse(activity.running());
        activity.step("a", obj("title", "npm test", "state", "running")); activity.stream("text", "", "Meanwhile"); assertTrue(activity.running());
        activity.step("a", obj("state", "failed")); assertFalse(activity.running());
    }
    @Test public void theFilesOfAPatchIncludeTheNewNameOfAMovedOne() throws Exception {
        JSONObject patch = obj("changes", array(obj("path", "/work/project/a.js", "kind", obj("type", "update", "move_path", "/work/project/lib/b.js")), obj("path", "c.js", "kind", obj("type", "add"))));
        assertEquals(List.of("a.js", "lib/b.js", "c.js"), CodexItems.paths(patch, "/work/project")); assertEquals(List.of(), CodexItems.paths(obj(), ""));
    }
    @Test public void onlyACommandMadeOfReadsIsHarmless() throws Exception {
        assertTrue(CodexItems.onlyReads(obj("commandActions", array(obj("type", "read"), obj("type", "search")))));
        assertFalse(CodexItems.onlyReads(obj("commandActions", array(obj("type", "read"), obj("type", "unknown")))));
        assertFalse(CodexItems.onlyReads(obj("commandActions", array()))); assertFalse(CodexItems.onlyReads(obj()));
    }
    @Test public void toolsSayWhichFilesTheyChange() {
        assertEquals(List.of("src/a.js"), ToolSteps.changes("mobile_edit", obj("path", "src/a.js")));
        assertEquals(List.of("src/a.js", "src/b.js"), ToolSteps.changes("mobile_rename", obj("path", "src/a.js", "name", "b.js")));
        assertEquals(List.of("src/a.js", "lib/a.js"), ToolSteps.changes("mobile_move", obj("path", "src/a.js", "destination", "lib")));
        assertEquals(List.of(), ToolSteps.changes("mobile_read", obj("path", "src/a.js")));
    }
}
