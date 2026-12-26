package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

/** Real Git in temporary folders. */
public class CheckpointsTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File root, store; private Checkpoints checkpoints;
    @Before public void setup() throws Exception {
        root = temp.newFolder("project"); store = temp.newFolder("checkpoints"); checkpoints = open();
    }
    private Checkpoints open() {
        return new Checkpoints(store, (directory, arguments) -> {
            List<String> command = new ArrayList<>(List.of("git")); command.addAll(arguments);
            return new ProcessBuilder(command).directory(directory);
        });
    }
    private Path file(String path) { return root.toPath().resolve(path); }
    private void write(String path, String text) throws IOException {
        Files.createDirectories(file(path).getParent()); Files.write(file(path), text.getBytes(StandardCharsets.UTF_8));
    }
    private String read(String path) throws IOException { return new String(Files.readAllBytes(file(path)), StandardCharsets.UTF_8); }
    private interface Work { void run() throws Exception; }
    private JSONObject turn(Work work, String... others) throws Exception {
        return turn(work, by("command", ""), others);
    }
    private JSONObject turn(Work work, Footprint own, String... others) throws Exception {
        String id = checkpoints.begin("key", root); work.run();
        for (String path : others) own.add(message("edit", path), false);
        return checkpoints.end("key", root, id, own);
    }
    /** A message with one step that took the whole time. */
    private static JSONObject message(String kind, String path) { return obj("parts", array(obj("kind", kind, "path", path, "state", "running", "at", System.currentTimeMillis()))); }
    private static Footprint by(String kind, String... paths) { Footprint own = new Footprint(); for (String path : paths) own.add(message(kind, path), true); return own; }
    private static Map<String, String> files(JSONObject checkpoint) throws Exception {
        Map<String, String> result = new TreeMap<>(); JSONArray files = checkpoint.getJSONArray("files");
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            result.put(file.getString("path"), file.getString("status") + " +" + file.getInt("additions") + " -" + file.getInt("deletions"));
        }
        return result;
    }
    private String git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid")); command.addAll(List.of(arguments));
        return new String(ProcessOutput.run(new ProcessBuilder(command).directory(root), 1 << 20, 10), StandardCharsets.UTF_8);
    }
    private static JSONObject undone(JSONObject checkpoint) throws Exception { return new JSONObject(checkpoint.toString()).put("undone", true); }

    @Test public void showsUndoesAndRedoesATurnWithoutGitInTheProject() throws Exception {
        write("src/app.js", "one\ntwo\n"); write("old name €.txt", "gone\n"); write("bytes.txt", "a\r\nb\n");
        JSONObject checkpoint = turn(() -> {
            write("src/app.js", "one\n2\nthree\n"); write("new/deep/file.txt", "new\n"); write("bytes.txt", "x\r\n"); Files.delete(file("old name €.txt"));
        });
        assertEquals(Map.of("src/app.js", "modified +2 -1", "new/deep/file.txt", "added +1 -0", "old name €.txt", "deleted +0 -1", "bytes.txt", "modified +1 -2"), files(checkpoint));
        assertEquals(4, checkpoint.getInt("additions")); assertEquals(4, checkpoint.getInt("deletions"));
        String diff = checkpoints.diff("key", checkpoint, "src/app.js");
        assertTrue(diff, diff.contains("-two\n+2\n+three\n"));
        assertThrows(IOException.class, () -> checkpoints.diff("key", checkpoint, "secret.txt"));
        checkpoints = open(); // As after a restart of the app.
        checkpoints.restore("key", root, checkpoint);
        assertEquals("one\ntwo\n", read("src/app.js")); assertEquals("a\r\nb\n", read("bytes.txt")); assertEquals("gone\n", read("old name €.txt"));
        assertFalse(Files.exists(file("new")));
        assertTrue(checkpoints.current("key", root, undone(checkpoint))); assertFalse(checkpoints.current("key", root, checkpoint));
        checkpoints.restore("key", root, undone(checkpoint));
        assertEquals("one\n2\nthree\n", read("src/app.js")); assertEquals("new\n", read("new/deep/file.txt")); assertFalse(Files.exists(file("old name €.txt")));
        assertFalse(Files.exists(file(".git")));
    }
    @Test public void aTurnWithoutChangesHasNoCheckpoint() throws Exception {
        write("a.txt", "a"); assertNull(turn(() -> { }));
        assertNull(turn(() -> { write("a.txt", "b"); write("a.txt", "a"); }));
    }
    @Test public void refusesToUndoAFileThatChangedSinceAndLeavesEverythingElseAlone() throws Exception {
        write("a.txt", "a1"); write("b.txt", "b1");
        JSONObject checkpoint = turn(() -> { write("a.txt", "a2"); write("b.txt", "b2"); });
        write("b.txt", "my own work");
        assertFalse(checkpoints.current("key", root, checkpoint));
        Checkpoints.Changed error = assertThrows(Checkpoints.Changed.class, () -> checkpoints.restore("key", root, checkpoint));
        assertEquals("b.txt", error.path); assertTrue(error.getMessage().contains("b.txt"));
        assertEquals("a2", read("a.txt")); assertEquals("my own work", read("b.txt"));
    }
    @Test public void olderTurnsAreUndoneOnlyWhenLaterOnesDidNotTouchTheSameFiles() throws Exception {
        write("shared.txt", "0"); write("other.txt", "0");
        JSONObject first = turn(() -> write("shared.txt", "1")), second = turn(() -> write("other.txt", "1")), third = turn(() -> write("shared.txt", "2"));
        assertThrows(Checkpoints.Changed.class, () -> checkpoints.restore("key", root, first)); assertEquals("2", read("shared.txt"));
        checkpoints.restore("key", root, second); assertEquals("0", read("other.txt")); assertEquals("2", read("shared.txt"));
        checkpoints.restore("key", root, third); checkpoints.restore("key", root, first); assertEquals("0", read("shared.txt"));
    }
    @Test public void neverTouchesTheProjectsOwnRepository() throws Exception {
        git("init"); write("a.txt", "a\n"); write("staged.txt", "s\n"); git("add", "a.txt"); git("commit", "-m", "first"); git("add", "staged.txt");
        write(".git/hooks/post-index-change", "#!/bin/sh\ntouch " + root + "/hook-ran\n"); file(".git/hooks/post-index-change").toFile().setExecutable(true);
        Map<String, String> before = gitFiles();
        JSONObject checkpoint = turn(() -> { write("a.txt", "b\n"); write("c.txt", "c\n"); });
        assertEquals(Set.of("a.txt", "c.txt"), files(checkpoint).keySet());
        checkpoints.restore("key", root, checkpoint);
        assertEquals(before, gitFiles()); assertFalse(Files.exists(file("hook-ran")));
        assertEquals("A  staged.txt\n", git("status", "--porcelain"));
    }
    private Map<String, String> gitFiles() throws IOException {
        Map<String, String> all = new TreeMap<>();
        try (var paths = Files.walk(file(".git"))) {
            for (Path path : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) all.put(path.toString(), WorkspacePath.hash(Files.readAllBytes(path)) + Files.getLastModifiedTime(path));
        }
        return all;
    }
    @Test public void leavesOutIgnoredGeneratedHugeAndNestedRepositoryFiles() throws Exception {
        write(".gitignore", "*.log\n.env\n"); Files.createDirectories(file("vendor/library"));
        ProcessOutput.run(new ProcessBuilder("git", "init", file("vendor/library").toString()), 1 << 16, 10);
        JSONObject checkpoint = turn(() -> {
            write("a.txt", "a"); write("x.log", "log"); write(".env", "SECRET=1"); write("node_modules/p/index.js", "1"); write("build/out.js", "1");
            write("vendor/library/file.c", "int x;"); Files.write(file("video.bin"), new byte[Checkpoints.FILE_LIMIT + 1]);
        });
        assertEquals(Set.of("a.txt"), files(checkpoint).keySet());
        checkpoints.restore("key", root, checkpoint);
        assertFalse(Files.exists(file("a.txt")));
        for (String kept : List.of("x.log", ".env", "node_modules/p/index.js", "build/out.js", "vendor/library/file.c", "video.bin")) assertTrue(kept, Files.exists(file(kept)));
    }
    @Test public void linksAreRestoredAsLinksAndNeverFollowed() throws Exception {
        File outside = temp.newFolder("outside"); Files.write(outside.toPath().resolve("private.txt"), "outside".getBytes(StandardCharsets.UTF_8));
        write("dir/a.txt", "a"); Files.createSymbolicLink(file("link"), Paths.get("dir/a.txt")); Files.createSymbolicLink(file("out"), outside.toPath());
        JSONObject checkpoint = turn(() -> { Files.delete(file("link")); write("link", "now a file"); write("dir/private.txt", "x"); });
        assertEquals(Set.of("link", "dir/private.txt"), files(checkpoint).keySet());
        checkpoints.restore("key", root, checkpoint);
        assertTrue(Files.isSymbolicLink(file("link"))); assertEquals("a", read("link"));
        checkpoints.restore("key", root, undone(checkpoint));
        // The folder is replaced by a link to another place that holds a file of the same name and content.
        Files.write(outside.toPath().resolve("private.txt"), "x".getBytes(StandardCharsets.UTF_8));
        Files.delete(file("dir/private.txt")); Files.delete(file("dir/a.txt")); Files.delete(file("dir")); Files.createSymbolicLink(file("dir"), outside.toPath());
        assertThrows(Checkpoints.Changed.class, () -> checkpoints.restore("key", root, checkpoint));
        assertEquals("x", new String(Files.readAllBytes(outside.toPath().resolve("private.txt")), StandardCharsets.UTF_8));
    }
    @Test public void aFileCanBecomeAFolderAndBack() throws Exception {
        write("thing", "file"); JSONObject checkpoint = turn(() -> { Files.delete(file("thing")); write("thing/inside.txt", "folder"); });
        checkpoints.restore("key", root, checkpoint); assertEquals("file", read("thing"));
        checkpoints.restore("key", root, undone(checkpoint)); assertEquals("folder", read("thing/inside.txt"));
        write("thing/mine.txt", "mine");
        assertThrows(IOException.class, () -> checkpoints.restore("key", root, checkpoint));
        assertEquals("folder", read("thing/inside.txt")); assertEquals("mine", read("thing/mine.txt"));
    }
    @Test public void filesOfAnotherAgentBelongToItsOwnCheckpoint() throws Exception {
        JSONObject checkpoint = turn(() -> { write("mine.txt", "1"); write("theirs.txt", "1"); }, "theirs.txt");
        assertEquals(Set.of("mine.txt"), files(checkpoint).keySet());
        checkpoints.restore("key", root, checkpoint); assertTrue(Files.exists(file("theirs.txt"))); assertFalse(Files.exists(file("mine.txt")));
    }
    @Test public void executableBitSurvivesAndForgettingAProjectRemovesItsStore() throws Exception {
        write("run.sh", "#!/bin/sh\n"); file("run.sh").toFile().setExecutable(true);
        JSONObject checkpoint = turn(() -> Files.delete(file("run.sh")));
        checkpoints.restore("key", root, checkpoint); assertTrue(Files.isExecutable(file("run.sh")));
        checkpoints.forget("key"); assertEquals(0, store.listFiles().length);
        assertThrows(IOException.class, () -> checkpoints.restore("key", root, undone(checkpoint)));
    }
    @Test public void snapshotsOfThousandsOfFilesStayQuick() throws Exception {
        for (int i = 0; i < 5000; i++) write("src/p" + i % 100 + "/f" + i + ".js", "export const value = " + i + ";\n".repeat(40));
        long start = System.nanoTime(); checkpoints.prepare("key", root); long first = System.nanoTime() - start;
        start = System.nanoTime(); String id = checkpoints.begin("key", root); long next = System.nanoTime() - start;
        write("src/p1/f1.js", "changed\n");
        start = System.nanoTime(); assertEquals(1, checkpoints.end("key", root, id, by("command", "")).getJSONArray("files").length());
        System.out.println("Checkpoint of 5000 files: first " + first / 1_000_000 + " ms, before a turn " + next / 1_000_000 + " ms, after " + (System.nanoTime() - start) / 1_000_000 + " ms");
        assertTrue("A turn must not wait noticeably: " + next / 1_000_000 + " ms", next < 2_000_000_000L);
    }
    @Test public void whatHappenedToSomeFilesBetweenTwoMomentsReadsAsAgentsNeedIt() throws Exception {
        write("a b.txt", "1\n2\n3\n4\n5\n6\n7\n8\n9\n"); write("other.txt", "x"); write("gone.txt", "old\n");
        String id = checkpoints.begin("key", root);
        write("a b.txt", "1\n2\n3\n4\nfive\n6\n7\n8\n9\n"); write("other.txt", "y"); write("new.txt", "diff --git a/x b/x\n"); Files.delete(file("gone.txt")); write("big.txt", "line\n".repeat(5000)); write("p.bin", "\0\1");
        String first = checkpoints.tree("key", root), all = ChangeText.of(checkpoints.between("key", id, "", first, List.of("a b.txt", "new.txt", "gone.txt", "big.txt", "p.bin")));
        assertTrue(all, all.contains("a b.txt\n@@ -2,7 +2,7 @@\n 2\n 3\n 4\n-5\n+five\n 6\n"));
        assertTrue(all, all.contains("new.txt (new)\n@@ -0,0 +1 @@\n+diff --git a/x b/x\n") && all.contains("gone.txt (deleted)\n") && all.contains("p.bin (new) (not text)"));
        assertTrue(all, all.contains("big.txt (new): 5000 lines added, 0 removed. Too long to show here; open the file."));
        assertFalse("only what was asked for", all.contains("other.txt"));
        write("a b.txt", "1\n2\n3\n4\nfive\n6\n7\n8\nnine\n"); String since = ChangeText.of(checkpoints.between("key", id, first, checkpoints.tree("key", root), List.of("a b.txt", "new.txt")));
        assertTrue(since, since.contains("+nine") && !since.contains("+five") && !since.contains("new.txt"));
        assertEquals("", ChangeText.of(checkpoints.between("key", id, first, first, List.of("a b.txt")))); assertEquals("", checkpoints.between("key", id, "", first, List.of()));
    }
    @Test public void aLookTellsWhatChangedSinceTheOneBefore() throws Exception {
        write("a.txt", "a"); write("b.txt", "b");
        String id = checkpoints.begin("key", root);
        write("a.txt", "a2"); Checkpoints.Look first = checkpoints.look("key", root, id, ""); assertEquals(Set.of("a.txt"), first.changed());
        Files.delete(file("b.txt")); write("c d.txt", "c"); Checkpoints.Look second = checkpoints.look("key", root, id, first.tree());
        assertEquals(Set.of("b.txt", "c d.txt"), second.changed()); assertTrue(second.at() >= first.at());
        assertEquals(Set.of(), checkpoints.look("key", root, id, second.tree()).changed());
        JSONObject checkpoint = checkpoints.end("key", root, id, by("command", ""));
        assertEquals(Set.of("a.txt", "b.txt", "c d.txt"), files(checkpoint).keySet());
        assertTrue(checkpoints.untouched("key", root, checkpoint)); write("e.txt", "mine"); assertFalse(checkpoints.untouched("key", root, checkpoint));
        Files.delete(file("e.txt")); checkpoints.restore("key", root, checkpoint); assertTrue(checkpoints.untouched("key", root, undone(checkpoint)));
    }

    // ---- What an undo must leave alone

    private static List<String> left(JSONObject checkpoint) throws Exception { List<String> out = new ArrayList<>(); JSONArray left = checkpoint.getJSONArray("left"); for (int i = 0; i < left.length(); i++) out.add(left.getString(i)); Collections.sort(out); return out; }
    private static JSONObject all(JSONObject checkpoint) throws Exception { return new JSONObject(checkpoint.toString()).put("all", true); }
    private static List<String> unsure(JSONObject checkpoint) throws Exception { List<String> out = new ArrayList<>(); JSONArray files = checkpoint.getJSONArray("files"); for (int i = 0; i < files.length(); i++) if (files.getJSONObject(i).optBoolean("unsure")) out.add(files.getJSONObject(i).getString("path")); return out; }

    @Test public void filesThatOnlyCameInSightAreNeverRemoved() throws Exception {
        write(".gitignore", ".env\nprivate/\n*.key\n"); write(".env", "SECRET=1"); write("private/notes.txt", "mine"); write("keys/a.key", "key"); write("node_modules/p/index.js", "1");
        Thread.sleep(2200); // Older than the turn, whatever the file system rounds.
        JSONObject checkpoint = turn(() -> { write(".gitignore", "!node_modules/\n"); write("private/new.txt", "new"); write("keys/b.txt", "b"); });
        assertEquals(Set.of(".gitignore", "keys/b.txt"), files(checkpoint).keySet()); assertEquals(List.of("private/new.txt"), left(checkpoint));
        checkpoints.restore("key", root, all(checkpoint));
        assertEquals("SECRET=1", read(".env")); assertEquals("mine", read("private/notes.txt")); assertEquals("new", read("private/new.txt")); assertEquals("key", read("keys/a.key")); assertEquals("1", read("node_modules/p/index.js"));
        assertEquals(".env\nprivate/\n*.key\n", read(".gitignore")); assertFalse(Files.exists(file("keys/b.txt")));
    }
    @Test public void aFileThatWasTooLargeBeforeOrIsNowStaysAsItIs() throws Exception {
        byte[] large = new byte[Checkpoints.FILE_LIMIT + 1];
        Files.write(file("data.csv"), large); write("grows.csv", "one"); write("a.txt", "a");
        JSONObject checkpoint = turn(() -> { write("data.csv", "short"); Files.write(file("grows.csv"), large); write("a.txt", "b"); });
        assertEquals(Set.of("a.txt"), files(checkpoint).keySet()); assertEquals(List.of("data.csv", "grows.csv"), left(checkpoint));
        checkpoints.restore("key", root, checkpoint); assertEquals("a", read("a.txt")); assertEquals("short", read("data.csv")); assertEquals(large.length, Files.size(file("grows.csv")));
        // The last saved copy of a file that outgrew the limit must not come back later either.
        JSONObject next = turn(() -> write("grows.csv", "small again"));
        assertEquals(Set.of(), files(next).keySet()); assertEquals(List.of("grows.csv"), left(next)); assertFalse(next.getBoolean("canUndo"));
        assertThrows(IOException.class, () -> checkpoints.restore("key", root, all(next))); assertEquals("small again", read("grows.csv"));
    }
    @Test public void aRepositoryInsideTheProjectIsNamedOnlyWhenTheTurnChangedIt() throws Exception {
        Files.createDirectories(file("sub")); ProcessOutput.run(new ProcessBuilder("git", "init", file("sub").toString()), 1 << 16, 10); write("sub/f.txt", "f"); write("logs/x.log", "1"); write(".gitignore", "logs/\n");
        Thread.sleep(2200);
        assertEquals(List.of(), left(turn(() -> write("a.txt", "1"))));
        JSONObject checkpoint = turn(() -> { write("a.txt", "2"); write("sub/f.txt", "changed"); write("logs/x.log", "2"); write("node_modules/p.js", "2"); });
        assertEquals(List.of("logs/", "sub/"), left(checkpoint)); assertEquals(Set.of("a.txt"), files(checkpoint).keySet());
        assertNull("what programs leave behind is no reason for a checkpoint", turn(() -> write("logs/x.log", "3")));
    }
    @Test public void committedFilesInFoldersOfBuiltFilesAreCovered() throws Exception {
        git("init"); write("build/webpack.js", "config\n"); write("dist/x.js", "x\n"); write("build/out.js", "made\n"); git("add", "-f", "build/webpack.js", "dist/x.js"); git("commit", "-m", "first");
        JSONObject checkpoint = turn(() -> { write("build/webpack.js", "changed\n"); Files.delete(file("dist/x.js")); write("build/out.js", "made again\n"); });
        assertEquals(Map.of("build/webpack.js", "modified +1 -1", "dist/x.js", "deleted +0 -1"), files(checkpoint));
        checkpoints.restore("key", root, checkpoint);
        assertEquals("config\n", read("build/webpack.js")); assertEquals("x\n", read("dist/x.js")); assertEquals("made again\n", read("build/out.js"));
    }
    @Test public void filesThatNoStepExplainsAreOnlyUndoneOnRequest() throws Exception {
        write("agent.txt", "0"); write("both.txt", "0"); write("moved.txt", "same");
        JSONObject checkpoint = turn(() -> { write("agent.txt", "1"); write("mine.txt", "my own"); write("both.txt", "1"); Files.move(file("moved.txt"), file("new name.txt")); },
            by("edit", "agent.txt", "both.txt", "moved.txt", "new name.txt"), "both.txt", "theirs.txt");
        assertEquals(List.of("both.txt", "mine.txt"), unsure(checkpoint));
        checkpoints.restore("key", root, checkpoint);
        assertEquals("0", read("agent.txt")); assertEquals("my own", read("mine.txt")); assertEquals("1", read("both.txt")); assertEquals("same", read("moved.txt")); assertFalse(Files.exists(file("new name.txt")));
        write("mine.txt", "went on"); assertTrue(checkpoints.current("key", root, undone(checkpoint)));
        checkpoints.restore("key", root, undone(checkpoint)); assertEquals("1", read("agent.txt")); assertEquals("went on", read("mine.txt"));
        assertThrows(Checkpoints.Changed.class, () -> checkpoints.restore("key", root, all(checkpoint)));
        write("mine.txt", "my own"); checkpoints.restore("key", root, all(checkpoint)); assertFalse(Files.exists(file("mine.txt"))); assertEquals("0", read("both.txt"));
    }
    @Test public void aStepOnlyExplainsWhatWasWrittenWhileItRan() {
        long at = 1_000_000; Footprint own = new Footprint(), alone = new Footprint();
        JSONObject steps = obj("parts", array(obj("kind", "edit", "path", "./a.txt", "state", "done", "at", at, "ms", 100), obj("kind", "command", "state", "failed", "at", at + 60_000, "ms", 5000),
            obj("kind", "edit", "path", "b.txt", "state", "denied", "at", at, "ms", 100), obj("kind", "read", "path", "c.txt", "state", "done", "at", at, "ms", 100), obj("kind", "delete", "path", "old", "state", "done", "at", at, "ms", 1)));
        own.add(steps, true); alone.add(steps, true);
        own.add(obj("parts", array(obj("kind", "command", "state", "running", "at", at + 62_000), obj("kind", "edit", "path", "c.txt", "state", "done", "at", at, "ms", 100))), false);
        assertEquals(Footprint.Owner.TURN, own.of("a.txt", at + 50)); assertEquals("the user saved it later", Footprint.Owner.UNKNOWN, own.of("a.txt", at + 10_000)); assertEquals(Footprint.Owner.UNKNOWN, own.of("b.txt", at + 50));
        assertEquals(Footprint.Owner.OTHER, own.of("c.txt", at + 50)); assertEquals(Footprint.Owner.TURN, own.of("made.txt", at + 59_500)); assertEquals("two commands at once", Footprint.Owner.UNKNOWN, own.of("made.txt", at + 63_000));
        assertEquals(Footprint.Owner.OTHER, own.of("made.txt", at + 90_000)); assertEquals("another command wrote it last", Footprint.Owner.UNKNOWN, own.of("a.txt", at + 90_000));
        assertEquals(Footprint.Owner.TURN, own.of("old/deep.txt", 0)); assertEquals(Footprint.Owner.UNKNOWN, own.of("gone.txt", 0)); assertEquals(Footprint.Owner.TURN, alone.of("gone.txt", 0));
    }
    @Test public void onlyTheCheckpointsOfChatsAreKept() throws Exception {
        write("a.txt", "0"); JSONObject shown = turn(() -> write("a.txt", "1")), deleted = turn(() -> write("b.txt", "1")); String cut = checkpoints.begin("key", root), open = checkpoints.begin("key", root);
        checkpoints.prepare("removed", root);
        checkpoints.keep(Map.of("key", Set.of(shown.getString("id"), open), "new", Set.of()));
        assertEquals(1, store.listFiles().length);
        assertThrows(IOException.class, () -> checkpoints.end("key", root, cut, by("command", ""))); assertFalse(checkpoints.current("key", root, deleted));
        write("c.txt", "1"); assertEquals(Set.of("c.txt"), files(checkpoints.end("key", root, open, by("command", ""))).keySet());
        checkpoints.restore("key", root, shown); assertEquals("0", read("a.txt"));
    }
    @Test public void checkpointsOfEarlierVersionsNeverRemoveAFile() throws Exception {
        write("a.txt", "0"); JSONObject changed = turn(() -> write("a.txt", "1")), added = turn(() -> write("b.txt", "1"));
        changed.remove("left"); added.remove("left");
        assertFalse(checkpoints.current("key", root, added)); assertThrows(IOException.class, () -> checkpoints.restore("key", root, added)); assertEquals("1", read("b.txt"));
        checkpoints.restore("key", root, changed); assertEquals("0", read("a.txt"));
    }
}
