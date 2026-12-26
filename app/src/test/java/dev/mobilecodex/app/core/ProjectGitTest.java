package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

public class ProjectGitTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File root, home;
    private ProjectGit git;
    @Before public void setup() throws Exception {
        root = temp.newFolder("project"); home = temp.newFolder("home");
        git = new ProjectGit(this::command);
    }
    private ProcessBuilder command(File directory, List<String> arguments) {
        List<String> argv = new ArrayList<>(List.of("git")); argv.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(argv).directory(directory);
        builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        builder.environment().put("HOME", home.getPath()); builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        return builder;
    }
    private String run(String... arguments) throws Exception { return new String(ProcessOutput.run(command(root, List.of(arguments)), 1 << 20, 20), StandardCharsets.UTF_8); }
    private void write(String path, String text) throws Exception { Path file = root.toPath().resolve(path); Files.createDirectories(file.getParent()); Files.write(file, text.getBytes(StandardCharsets.UTF_8)); }
    private void identity() throws Exception { run("config", "--global", "user.name", "Sam Doe"); run("config", "--global", "user.email", "sam@example.com"); }
    private static Map<String, JSONObject> files(JSONObject status) { Map<String, JSONObject> out = new TreeMap<>(); JSONArray rows = status.optJSONArray("files"); for (int i = 0; i < rows.length(); i++) out.put(rows.optJSONObject(i).optString("path"), rows.optJSONObject(i)); return out; }

    @Test public void aFolderWithoutGitIsNotAnError() throws Exception {
        JSONObject status = git.status(root);
        assertFalse(status.getBoolean("git")); assertEquals(0, status.getJSONArray("files").length()); assertNull(ProjectGit.branch(root));
        assertEquals("This project does not use Git.", assertThrows(IOException.class, () -> git.commit(root, "x", null)).getMessage());
    }
    @Test public void showsAndCommitsEverythingUnderTheUsersName() throws Exception {
        run("init", "-q", "-b", "trunk"); identity();
        write("a.txt", "one\n"); write("mit leer & ü.txt", "x\ny\n");
        assertEquals("trunk", git.status(root).getString("branch"));
        assertEquals(1, files(git.status(root)).get("a.txt").getInt("additions")); // before the first commit
        assertEquals("trunk", git.commit(root, "First", null).getString("branch"));
        assertEquals(0, git.status(root).getJSONArray("files").length());
        write("a.txt", "one\ntwo\n"); run("add", "a.txt"); write("a.txt", "one\ntwo\nthree\n"); Files.delete(root.toPath().resolve("mit leer & ü.txt")); write("src/new.js", "let a;\n");
        Map<String, JSONObject> files = files(git.status(root));
        assertEquals(Set.of("a.txt", "mit leer & ü.txt", "src/new.js"), files.keySet());
        assertEquals("modified", files.get("a.txt").getString("status")); assertTrue(files.get("a.txt").getBoolean("staged")); assertEquals(2, files.get("a.txt").getInt("additions"));
        assertEquals("deleted", files.get("mit leer & ü.txt").getString("status")); assertEquals(2, files.get("mit leer & ü.txt").getInt("deletions"));
        assertEquals("added", files.get("src/new.js").getString("status")); assertFalse(files.get("src/new.js").getBoolean("staged"));
        assertTrue(git.diff(root, "a.txt").getString("diff").contains("+three")); assertTrue(git.diff(root, "src/new.js").getString("diff").contains("+let a;"));
        git.commit(root, "Second", null);
        assertEquals("Sam Doe <sam@example.com> Second", run("log", "-1", "--format=%an <%ae> %s").trim());
        assertEquals("There is nothing to commit.", assertThrows(IOException.class, () -> git.commit(root, "Third", null)).getMessage());
        assertThrows(Exception.class, () -> git.diff(root, "../outside"));
    }
    @Test public void withoutANameNothingIsCommittedOrStaged() throws Exception {
        run("init", "-q"); write("a.txt", "one\n");
        assertTrue(assertThrows(IOException.class, () -> git.commit(root, "First", null)).getMessage().startsWith("Git does not know who you are yet."));
        assertFalse(files(git.status(root)).get("a.txt").getBoolean("staged"));
    }
    @Test public void aHookThatRefusesIsQuoted() throws Exception {
        run("init", "-q"); identity(); write("a.txt", "one\n");
        write(".git/hooks/pre-commit", "#!/bin/sh\necho 'Tests are failing.' >&2\nexit 1\n"); assertTrue(new File(root, ".git/hooks/pre-commit").setExecutable(true));
        assertEquals("Git: Tests are failing.", assertThrows(IOException.class, () -> git.commit(root, "First", true)).getMessage());
    }
    @Test public void aProjectInsideARepositoryOnlyTouchesItsOwnFolder() throws Exception {
        run("init", "-q"); identity(); write("top.txt", "1\n"); write("app/in.txt", "1\n"); run("add", "top.txt");
        File top = root, app = new File(root, "app");
        assertEquals(Set.of("in.txt"), files(git.status(app)).keySet());
        assertTrue(git.diff(app, "in.txt").getString("diff").contains("+1"));
        git.commit(app, "App only", null);
        assertEquals(Set.of("top.txt"), files(git.status(top)).keySet());
    }
    /** A program that leaves its name behind and passes its input on. */
    private String program(String name) { return "sh -c 'echo " + name + " >> " + home + "/ran; cat'"; }
    private void executable(String path, String text) throws Exception { write(path, text); assertTrue(new File(root, path).setExecutable(true)); }
    private String ran() throws Exception { File log = new File(home, "ran"); String text = log.exists() ? Utf8Files.read(log.toPath()) : ""; log.delete(); return String.join(" ", new TreeSet<>(List.of(text.split("\n")))).trim(); }
    /** A project whose own settings name a program at every place Git offers. */
    private void hostile() throws Exception {
        run("init", "-q", "-b", "main"); identity(); write("a.txt", "one\n"); run("add", "."); run("commit", "-qm", "First");
        write(".gitattributes", "*.txt filter=own diff=own\n*.md filter=more.x\n"); write("a.txt", "two\n"); write("b.md", "new\n");
        run("config", "core.fsmonitor", program("fsmonitor")); run("config", "core.pager", program("pager")); run("config", "diff.external", program("external"));
        run("config", "diff.own.textconv", program("textconv")); run("config", "diff.own.command", program("command")); run("config", "alias.status", "!" + program("alias"));
        run("config", "filter.own.clean", program("clean")); run("config", "filter.own.required", "true");
        run("config", "commit.gpgsign", "true"); run("config", "gpg.program", program("gpg")); run("config", "gc.recentObjectsHook", program("gc")); run("config", "gc.auto", "1");
        // An included file can hold the same.
        write(".git/more", "[filter \"more.x\"]\n process = \"" + program("process") + "\"\n"); run("config", "include.path", "more");
        run("config", "core.hooksPath", "scripts");
        for (String hook : List.of("pre-commit", "commit-msg", "post-commit", "post-index-change", "reference-transaction")) executable("scripts/" + hook, "#!/bin/sh\necho " + hook + " >> \"" + home + "/ran\"\n");
        new File(home, "ran").delete();
    }
    @Test public void lookingAtAProjectStartsNothingOfItsOwn() throws Exception {
        hostile();
        JSONObject status = git.status(root);
        assertTrue(status.getBoolean("scripts")); assertEquals("modified", files(status).get("a.txt").getString("status")); assertEquals(1, files(status).get("a.txt").getInt("additions"));
        assertTrue(git.diff(root, "a.txt").getString("diff").contains("+two")); git.diff(root, "b.md"); ProjectGit.branch(root);
        assertEquals("", ran());
    }
    @Test public void aCommitRunsTheProjectsScriptsOnlyWhenTheUserSaidSo() throws Exception {
        hostile();
        assertTrue(assertThrows(IOException.class, () -> git.commit(root, "x", null)).getMessage().startsWith("This project has its own scripts"));
        assertFalse("nothing was staged before the question", files(git.status(root)).get("a.txt").getBoolean("staged"));
        git.commit(root, "Without", false);
        assertEquals("", ran()); assertEquals("Without", run("log", "-1", "--format=%s").trim()); assertEquals(0, git.status(root).getJSONArray("files").length());
        run("config", "--unset", "gpg.program"); run("config", "commit.gpgsign", "false"); run("config", "--remove-section", "include"); write("a.txt", "three\n"); ran();
        git.commit(root, "With", true);
        assertTrue(ran().contains("clean commit-msg post-commit"));
    }
    @Test public void submodulesAndNestedRepositoriesKeepTheirProgramsToThemselves() throws Exception {
        File module = temp.newFolder("module"), top = root; run("config", "--global", "protocol.file.allow", "always"); identity();
        root = module; run("init", "-q"); write("f", "1\n"); run("add", "."); run("commit", "-qm", "1");
        root = top; run("init", "-q"); run("submodule", "--quiet", "add", module.getPath(), "app/lib"); write("app/a", "1\n"); run("add", "."); run("commit", "-qm", "1");
        root = new File(top, "app/lib"); write(".gitattributes", "* filter=own\n"); run("add", "."); run("commit", "-qm", "2"); run("config", "filter.own.clean", program("clean")); run("config", "core.fsmonitor", program("fsmonitor")); write("f", "2\n");
        root = top; write("app/a", "2\n"); ran();
        File app = new File(top, "app");
        assertEquals(Set.of("a", "lib"), files(git.status(app)).keySet()); git.diff(app, "lib"); git.commit(app, "Both", null);
        assertEquals("", ran()); assertEquals(Set.of(), files(git.status(top)).keySet());
    }
    @Test public void theUsersOwnFiltersAndHooksStay() throws Exception {
        run("init", "-q"); identity(); run("config", "--global", "filter.lfs.clean", program("clean")); run("config", "--global", "core.hooksPath", new File(home, "hooks").getPath());
        run("config", "filter.lfs.clean", "tr a b"); // the project tries to replace it
        write(".gitattributes", "*.bin filter=lfs\n"); write("a.bin", "abc\n");
        Path hook = home.toPath().resolve("hooks/pre-commit"); Files.createDirectories(hook.getParent()); Files.write(hook, ("#!/bin/sh\necho mine >> \"" + home + "/ran\"\n").getBytes(StandardCharsets.UTF_8)); assertTrue(hook.toFile().setExecutable(true));
        assertTrue(git.status(root).getBoolean("scripts")); git.commit(root, "x", false);
        assertEquals("clean mine", ran()); assertEquals("abc", run("show", "HEAD:a.bin").trim());
        run("config", "--unset", "filter.lfs.clean"); assertFalse("a hook of the user is no script of the project", git.status(root).getBoolean("scripts"));
    }
    @Test public void missingPiecesAreNotFetchedByThemselves() throws Exception {
        run("init", "-q"); identity(); write("a.txt", "one\n"); run("add", "."); run("commit", "-qm", "1");
        String blob = run("rev-parse", "HEAD:a.txt").trim(); Files.delete(root.toPath().resolve(".git/objects/" + blob.substring(0, 2) + "/" + blob.substring(2))); write("a.txt", "two\n");
        run("config", "core.repositoryFormatVersion", "1"); run("config", "extensions.partialClone", "origin"); run("config", "remote.origin.promisor", "true");
        run("config", "remote.origin.url", "ssh://example.invalid/x"); run("config", "protocol.allow", "always"); run("config", "core.sshCommand", program("ssh"));
        try { git.status(root); } catch (IOException missing) { /* A copy with holes cannot be compared. */ }
        try { git.diff(root, "a.txt"); } catch (IOException missing) { /* The same. */ }
        assertEquals("", ran());
    }

    // ---- GitHub: a folder stands in for it, because only the connection itself differs ----
    @Test public void whereAProjectCameFromIsReadWithoutGit() throws Exception {
        assertEquals("", ProjectGit.origin(root)); run("init", "-q"); assertEquals("", ProjectGit.origin(root));
        run("remote", "add", "other", "https://github.com/a/b"); assertEquals("", ProjectGit.origin(root));
        run("remote", "add", "origin", "https://github.com/kim/app.git"); assertEquals("https://github.com/kim/app.git", ProjectGit.origin(root));
        Files.createDirectories(root.toPath().resolve("sub")); assertEquals("https://github.com/kim/app.git", ProjectGit.origin(new File(root, "sub")));
        identity(); write("a", "1"); git.commit(root, "x", null); run("worktree", "add", "-q", "../linked"); assertEquals("https://github.com/kim/app.git", ProjectGit.origin(new File(root.getParentFile(), "linked")));
    }
    @Test public void comparesAndChangesBranches() throws Exception {
        run("init", "-q", "-b", "main"); identity(); write("a", "1\n"); git.commit(root, "One", null);
        JSONObject alone = git.compare(root); assertEquals(1, alone.getInt("ahead")); assertFalse(alone.getBoolean("published"));
        run("update-ref", "refs/remotes/origin/main", "HEAD"); run("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main"); run("update-ref", "refs/remotes/origin/feature/x", "HEAD");
        write("a", "2\n"); git.commit(root, "Two", null);
        JSONObject now = git.compare(root); assertEquals(1, now.getInt("ahead")); assertEquals(0, now.getInt("behind")); assertTrue(now.getBoolean("published")); assertEquals("main", now.getString("base"));
        JSONObject known = git.branches(root); JSONArray rows = known.getJSONArray("branches"); assertEquals("main", known.getString("current")); assertEquals(2, rows.length());
        assertEquals("main", rows.getJSONObject(0).getString("name")); assertTrue(rows.getJSONObject(0).getBoolean("here")); assertEquals("feature/x", rows.getJSONObject(1).getString("name")); assertFalse(rows.getJSONObject(1).getBoolean("here"));
        git.change(root, "feature/x", false); assertEquals("feature/x", ProjectGit.branch(root)); assertEquals("1\n", Utf8Files.read(root.toPath().resolve("a")));
        write("a", "mine\n"); assertThrows(IOException.class, () -> git.change(root, "main", false)); assertEquals("mine\n", Utf8Files.read(root.toPath().resolve("a")));
        git.change(root, "new-one", true); assertEquals("new-one", ProjectGit.branch(root)); assertEquals("changes come along", 1, git.status(root).getJSONArray("files").length());
        for (String bad : new String[]{"", "-f", "a..b", "a b", "--orphan"}) assertThrows(bad, IOException.class, () -> git.change(root, bad, true));
        assertEquals("There already is a branch with this name.", assertThrows(IOException.class, () -> git.change(root, "main", true)).getMessage());
        assertEquals("ensemble/fix-the-uber-login-now", git.free(root, "Fix the Über-login, now!")); git.change(root, "ensemble/x", true); assertEquals("ensemble/x-2", git.free(root, "x")); assertEquals("ensemble/changes", git.free(root, "修正"));
    }
    @Test public void aProjectThatLeadsConnectionsElsewhereNeverGetsTheSignIn() throws Exception {
        run("init", "-q"); identity(); write("a", "1"); git.commit(root, "x", null);
        ProjectGit.Remote remote = new ProjectGit.Remote("http://127.0.0.1:9/kim/app.git", "secret-token");
        for (String[] row : new String[][]{{"http.proxy", "http://127.0.0.1:1"}, {"http.https://github.com.sslVerify", "false"}, {"url.http://evil.test/.insteadOf", "https://github.com/"}, {"credential.helper", "!touch ran"}, {"core.askPass", "x"}, {"merge.x.driver", "touch ran"}, {"remote.http://127.0.0.1:9/kim/app.git.vcs", "ext"}}) {
            run("config", row[0], row[1]);
            assertTrue(row[0], assertThrows(IOException.class, () -> git.push(root, remote)).getMessage().startsWith("This project has its own settings for connecting"));
            assertTrue(row[0], assertThrows(IOException.class, () -> git.fetch(root, remote)).getMessage().startsWith("This project has its own settings for connecting"));
            run("config", "--unset", row[0]);
        }
        assertEquals("GitHub cannot be reached. Check your internet connection, then try again.", assertThrows(IOException.class, () -> git.push(root, remote)).getMessage());
        assertFalse(new File(root, "ran").exists());
    }
    @Test public void aCommitCanUseTheNameFromGitHub() throws Exception {
        run("init", "-q"); write("a", "1"); git.commit(root, "First", null, new ProjectGit.Person("Kim", "1+kim@users.noreply.github.com"));
        assertEquals("Kim <1+kim@users.noreply.github.com>", run("log", "-1", "--format=%an <%ae>").trim());
        identity(); write("a", "2"); git.commit(root, "Second", null, new ProjectGit.Person("Kim", "k")); assertEquals("Sam Doe", run("log", "-1", "--format=%an").trim());
    }
}
