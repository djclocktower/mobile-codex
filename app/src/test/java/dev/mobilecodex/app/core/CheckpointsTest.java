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
        String id = checkpoints.begin("key", root); work.run(); return checkpoints.end("key", root, id, List.of(others));
    }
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
        start = System.nanoTime(); assertEquals(1, checkpoints.end("key", root, id, List.of()).getJSONArray("files").length());
        System.out.println("Checkpoint of 5000 files: first " + first / 1_000_000 + " ms, before a turn " + next / 1_000_000 + " ms, after " + (System.nanoTime() - start) / 1_000_000 + " ms");
        assertTrue("A turn must not wait noticeably: " + next / 1_000_000 + " ms", next < 2_000_000_000L);
    }
    @Test public void aLookTellsWhatChangedSinceTheOneBefore() throws Exception {
        write("a.txt", "a"); write("b.txt", "b");
        String id = checkpoints.begin("key", root);
        write("a.txt", "a2"); Checkpoints.Look first = checkpoints.look("key", root, id, ""); assertEquals(Set.of("a.txt"), first.changed());
        Files.delete(file("b.txt")); write("c d.txt", "c"); Checkpoints.Look second = checkpoints.look("key", root, id, first.tree());
        assertEquals(Set.of("b.txt", "c d.txt"), second.changed()); assertTrue(second.at() >= first.at());
        assertEquals(Set.of(), checkpoints.look("key", root, id, second.tree()).changed());
        JSONObject checkpoint = checkpoints.end("key", root, id, List.of());
        assertEquals(Set.of("a.txt", "b.txt", "c d.txt"), files(checkpoint).keySet());
        assertTrue(checkpoints.untouched("key", root, checkpoint)); write("e.txt", "mine"); assertFalse(checkpoints.untouched("key", root, checkpoint));
        Files.delete(file("e.txt")); checkpoints.restore("key", root, checkpoint); assertTrue(checkpoints.untouched("key", root, undone(checkpoint)));
    }
}
