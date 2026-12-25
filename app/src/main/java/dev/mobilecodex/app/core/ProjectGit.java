package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import org.json.*;
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/**
 * The user's own repository: what changed in the project, and committing it under the user's own name.
 * A project can come from anywhere, and its own Git settings can name programs. Nothing the app does by itself
 * starts one of them; a commit does only when the user said so. The sign-in for GitHub goes along only to the
 * address the app itself names, and never when the project's settings change how Git connects.
 */
public final class ProjectGit {
    private static final int OUTPUT_LIMIT = 16 * 1024 * 1024, TEXT_LIMIT = 1024 * 1024, COUNTED = 300;
    /** What a commit starts. Other hooks do not matter here. */
    private static final List<String> COMMIT_HOOKS = List.of("pre-commit", "prepare-commit-msg", "commit-msg", "post-commit", "post-index-change", "reference-transaction", "pre-auto-gc");
    private final Checkpoints.Git git;
    /** The settings which switch the project's own programs off, and whether a commit would start any. */
    private record Guard(List<String> settings, boolean scripts) {}
    public ProjectGit(Checkpoints.Git git) { this.git = git; }
    /** How to reach one repository on GitHub: its address, and the sign-in for it. */
    public record Remote(String url, String token) {}
    /** Who a commit is from when Git was not told. */
    public record Person(String name, String email) {}
    /** GitHub has work on this branch that is not here yet. */
    public static final class Behind extends IOException { Behind() { super(t("GitHub has newer work on this branch. Get it first, then push.")); } }

    /** The checked-out branch, read without starting Git. Null when the folder is in no repository. */
    public static String branch(File root) {
        try {
            for (File folder = root.getCanonicalFile(); folder != null; folder = folder.getParentFile()) {
                File marker = new File(folder, ".git");
                if (!marker.exists()) continue;
                Path directory = marker.toPath();
                // A linked worktree or submodule only has a file that names the real place.
                if (marker.isFile()) directory = folder.toPath().resolve(Utf8Files.read(marker.toPath()).trim().replaceFirst("^gitdir: ", ""));
                String head = Utf8Files.read(directory.resolve("HEAD")).trim();
                return head.startsWith("ref: refs/heads/") ? head.substring(16) : head.substring(0, Math.min(7, head.length()));
            }
        } catch (IOException | RuntimeException unreadable) { /* Shown like a folder without Git. */ }
        return null;
    }
    /** Where the project came from, read without starting Git; empty when it has no "origin". */
    public static String origin(File root) {
        try {
            for (File folder = root.getCanonicalFile(); folder != null; folder = folder.getParentFile()) {
                File marker = new File(folder, ".git");
                if (!marker.exists()) continue;
                Path directory = marker.toPath();
                if (marker.isFile()) {
                    directory = folder.toPath().resolve(Utf8Files.read(marker.toPath()).trim().replaceFirst("^gitdir: ", ""));
                    Path common = directory.resolve("commondir");
                    if (Files.isRegularFile(common)) directory = directory.resolve(Utf8Files.read(common).trim());
                }
                boolean here = false; String url = "";
                for (String line : Utf8Files.read(directory.resolve("config")).split("\n")) {
                    String row = line.trim();
                    if (row.startsWith("[")) here = row.equals("[remote \"origin\"]");
                    else if (here && row.matches("(?i)url\\s*=.*")) url = row.substring(row.indexOf('=') + 1).trim();
                }
                return url;
            }
        } catch (IOException | RuntimeException unreadable) { /* Shown like a project from nowhere. */ }
        return "";
    }
    public JSONObject status(File root) throws Exception {
        String branch = branch(root);
        if (branch == null) return obj("git", false, "branch", "", "files", new JSONArray());
        Guard guard = guard(root);
        String prefix = prefix(root);
        List<JSONObject> files = new ArrayList<>();
        String[] rows = changed(root, guard, "--renames");
        for (int i = 0; i < rows.length; i++) {
            String row = rows[i];
            if (row.length() < 4) continue;
            char index = row.charAt(0), tree = row.charAt(1);
            if (index == 'R' || index == 'C' || tree == 'R' || tree == 'C') i++; // the old name follows
            String path = row.substring(3), status = index == '?' || index == 'A' ? "added" : index == 'D' || tree == 'D' ? "deleted" : index == 'R' ? "renamed" : "modified";
            if (index == 'U' || tree == 'U' || index == 'A' && tree == 'A') status = "conflict";
            files.add(obj("path", path.startsWith(prefix) ? path.substring(prefix.length()) : path, "status", status, "staged", index != ' ' && index != '?', "additions", 0, "deletions", 0, "new", index == '?'));
        }
        Map<String, String[]> counts = new HashMap<>();
        if (!files.isEmpty()) for (String row : run(root, guard, 20, "diff", "--ignore-submodules=dirty", "--no-ext-diff", "--no-textconv", "--no-renames", "--numstat", "-z", base(root), "--", ".").split("\0")) {
            String[] fields = row.split("\t", 3);
            if (fields.length == 3) counts.put(fields[2].startsWith(prefix) ? fields[2].substring(prefix.length()) : fields[2], fields);
        }
        int read = 0;
        for (JSONObject file : files) {
            String[] count = counts.get(file.optString("path"));
            if (count != null) { put(file, "additions", number(count[0])); put(file, "deletions", number(count[1])); }
            else if (file.optBoolean("new") && read++ < COUNTED) { String text = text(root, file.optString("path")); if (text != null) put(file, "additions", (int) new java.io.BufferedReader(new java.io.StringReader(text)).lines().count()); }
            file.remove("new");
        }
        return obj("git", true, "branch", branch, "files", new JSONArray(files), "scripts", guard.scripts);
    }
    public JSONObject diff(File root, String path) throws Exception {
        if (WorkspacePath.segments(path).isEmpty()) throw new IOException("Choose a file.");
        requireRepository(root);
        String diff = run(root, guard(root), 20, "diff", "--ignore-submodules=dirty", "--no-ext-diff", "--no-textconv", "--no-color", base(root), "--", path);
        if (diff.isEmpty() && run(root, 20, "ls-files", "--", path).isEmpty()) {
            String text = text(root, path);
            if (text != null) diff = UnifiedDiff.of(path, null, text);
        }
        return obj("diff", diff.length() > TEXT_LIMIT ? diff.substring(0, TEXT_LIMIT) + "\n…" : diff);
    }
    /**
     * Commits all that {@link #status} shows, as the person this repository is set up for.
     * {@code scripts} says whether the project's own scripts run; null when the user was not asked yet.
     */
    public JSONObject commit(File root, String message, Boolean scripts) throws Exception { return commit(root, message, scripts, null); }
    public JSONObject commit(File root, String message, Boolean scripts, Person person) throws Exception {
        if (message.isBlank()) throw new IOException("Write a message first.");
        requireRepository(root);
        List<String> commit = new ArrayList<>();
        if (config(root, "user.name").isEmpty() || config(root, "user.email").isEmpty()) if (person != null) commit.addAll(List.of("-c", "user.name=" + person.name, "-c", "user.email=" + person.email)); else
            throw new IOException("Git does not know who you are yet. Run this once in the terminal, with your own details: git config --global user.name \"Your name\" && git config --global user.email \"you@example.com\"");
        Guard guard = guard(root);
        String prefix = prefix(root);
        // By name: "add" would look into submodules and other repositories with their settings.
        StringBuilder paths = new StringBuilder();
        for (String row : changed(root, guard, "--no-renames")) if (row.length() > 3) paths.append(row.substring(row.startsWith(prefix, 3) ? 3 + prefix.length() : 3).replaceFirst("/$", "")).append('\0');
        if (paths.length() == 0) throw new IOException("There is nothing to commit.");
        if (guard.scripts && scripts == null) throw new IOException("This project has its own scripts that run with a commit. Choose first whether to run them.");
        if (Boolean.TRUE.equals(scripts)) guard = new Guard(List.of(), true);
        feed(root, guard, 60, paths.toString(), "update-index", "--add", "--remove", "--replace", "-z", "--stdin");
        commit.addAll(List.of("commit", "-m", message.trim()));
        // In a subfolder of a repository, what is staged elsewhere stays out of it.
        if (!prefix.isEmpty()) commit.addAll(List.of("--", "."));
        run(root, guard, 300, commit.toArray(new String[0]));
        return obj("ok", true, "commit", run(root, 20, "rev-parse", "--short", "HEAD").trim(), "branch", branch(root));
    }

    // ---- GitHub ---------------------------------------------------------------------------------
    /** Copies a repository into a folder that does not exist yet. {@code depth}: how much of its history; 0 for all. */
    public void copy(Remote remote, File into, int depth, Person person, java.util.function.IntConsumer percent, java.util.function.Consumer<Process> started) throws Exception {
        List<String> clone = new ArrayList<>(List.of("clone", "--progress", "--no-recurse-submodules"));
        if (depth > 0) clone.addAll(List.of("--depth", "" + depth, "--no-single-branch"));
        clone.addAll(List.of("--", remote.url, into.getPath()));
        connect(into.getParentFile(), new Guard(List.of(), false), remote, 3600, percent, started, clone);
        if (person != null && (config(into, "user.name").isEmpty() || config(into, "user.email").isEmpty())) { run(into, 20, "config", "user.name", person.name); run(into, 20, "config", "user.email", person.email); }
    }
    /** Learns what GitHub has now. Changes neither files nor branches. */
    public void fetch(File root, Remote remote) throws Exception {
        connect(root, trusted(root), remote, 600, null, null, List.of("fetch", "--quiet", "--prune", "--no-recurse-submodules", remote.url, "+refs/heads/*:refs/remotes/origin/*"));
    }
    /** {ahead, behind, published, base}: how the checked-out branch compares with what GitHub had last time. */
    public JSONObject compare(File root) throws Exception {
        String branch = current(root), base = base(root, ""), on = "refs/remotes/origin/" + branch;
        boolean published = !branch.isEmpty() && has(root, on);
        String with = published ? on : has(root, "refs/remotes/origin/" + base) ? "refs/remotes/origin/" + base : "";
        int ahead = 0, behind = 0;
        if (has(root, "HEAD")) {
            if (with.isEmpty()) ahead = Integer.parseInt(run(root, 20, "rev-list", "--count", "HEAD").trim());
            else { String[] count = run(root, 20, "rev-list", "--left-right", "--count", with + "...HEAD").trim().split("\\s+"); behind = published ? Integer.parseInt(count[0]) : 0; ahead = Integer.parseInt(count[1]); }
        }
        return obj("ahead", ahead, "behind", behind, "published", published, "base", base);
    }
    public void push(File root, Remote remote) throws Exception {
        String branch = onBranch(root), name = "refs/heads/" + branch;
        try { connect(root, trusted(root), remote, 600, null, null, List.of("push", "--no-recurse-submodules", "--no-verify", remote.url, name + ":" + name)); }
        catch (IOException refused) {
            String why = String.valueOf(refused.getMessage());
            if (why.contains("fetch first") || why.contains("non-fast-forward")) throw new Behind();
            if (why.contains("GH006") || why.contains("GH013") || why.contains("protected branch")) throw new IOException(t("This branch is protected on GitHub. Create a pull request instead."), refused);
            throw refused;
        }
        run(root, 20, "update-ref", "refs/remotes/origin/" + branch, name);
        if (config(root, "branch." + branch + ".remote").isEmpty() && !config(root, "remote.origin.url").isEmpty()) { run(root, 20, "config", "branch." + branch + ".remote", "origin"); run(root, 20, "config", "branch." + branch + ".merge", name); }
    }
    /** Brings what GitHub has on this branch into the files. When both sides changed the same lines, nothing is touched. */
    public void pull(File root, Remote remote, Person person) throws Exception {
        String branch = onBranch(root), theirs = "refs/remotes/origin/" + branch;
        fetch(root, remote);
        if (!has(root, theirs)) throw new IOException(t("This branch is not on GitHub yet."));
        List<String> merge = new ArrayList<>();
        if (person != null && config(root, "user.email").isEmpty()) merge.addAll(List.of("-c", "user.name=" + person.name, "-c", "user.email=" + person.email));
        merge.addAll(List.of("merge", "--no-edit", "--no-verify", theirs));
        try { run(root, guard(root), 300, merge.toArray(new String[0])); }
        catch (IOException failed) {
            if (!has(root, "MERGE_HEAD")) throw failed;
            run(root, guard(root), 60, "merge", "--abort");
            throw new IOException(t("You and GitHub both changed the same lines, so nothing was touched. Ask an agent: \"Merge origin/") + branch + t(" into this branch and sort out the conflicts.\""), failed);
        }
    }
    /** {current, branches: [{name, here}]}: the ones on this device first, then those only GitHub has. */
    public JSONObject branches(File root) throws Exception {
        requireRepository(root);
        Map<String, Boolean> names = new LinkedHashMap<>();
        for (String name : run(root, 20, "for-each-ref", "--sort=-committerdate", "--format=%(refname)", "refs/heads", "refs/remotes/origin").split("\n")) if (name.startsWith("refs/heads/")) names.put(name.substring(11), true);
        for (String name : run(root, 20, "for-each-ref", "--sort=-committerdate", "--format=%(refname)", "refs/remotes/origin").split("\n"))
            if (name.startsWith("refs/remotes/origin/") && !name.endsWith("/HEAD")) names.putIfAbsent(name.substring(20), false);
        JSONArray rows = new JSONArray(); names.forEach((name, here) -> rows.put(obj("name", name, "here", here)));
        return obj("current", current(root), "branches", rows);
    }
    /** Goes to another branch, or starts one here. Changes that are not committed come along, or Git says why they cannot. */
    public JSONObject change(File root, String branch, boolean create) throws Exception {
        requireRepository(root);
        try { run(root, 20, "check-ref-format", "--branch", branch); } catch (IOException odd) { throw new IOException(t("A branch cannot have this name. Use letters, numbers and dashes.")); }
        if (branch.startsWith("-")) throw new IOException(t("A branch cannot have this name. Use letters, numbers and dashes."));
        boolean here = has(root, "refs/heads/" + branch), there = has(root, "refs/remotes/origin/" + branch);
        if (create && (here || there)) throw new IOException(t("There already is a branch with this name."));
        if (create) run(root, guard(root), 120, "switch", "--quiet", "--no-track", "-c", branch);
        else if (here) run(root, guard(root), 300, "switch", "--quiet", branch);
        else run(root, guard(root), 300, "switch", "--quiet", "--no-track", "-c", branch, "refs/remotes/origin/" + branch);
        return obj("ok", true, "branch", branch(root));
    }
    /** A free name for a branch that is about this. */
    public String free(File root, String about) throws Exception {
        String words = java.text.Normalizer.normalize(about, java.text.Normalizer.Form.NFD).toLowerCase(Locale.ROOT).replaceAll("\\p{M}+", "").replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        String name = "ensemble/" + (words.isEmpty() ? "changes" : words.substring(0, Math.min(40, words.length())).replaceAll("-$", "")), free = name;
        for (int i = 2; has(root, "refs/heads/" + free) || has(root, "refs/remotes/origin/" + free); i++) free = name + "-" + i;
        return free;
    }
    /** The checked-out branch; empty when a single commit is checked out. */
    public String current(File root) { try { return run(root, 20, "symbolic-ref", "-q", "--short", "HEAD").trim(); } catch (Exception detached) { return ""; } }
    /** The branch that others are brought into, as far as it is known here. */
    private String base(File root, String unknown) { try { return run(root, 20, "symbolic-ref", "-q", "--short", "refs/remotes/origin/HEAD").trim().replaceFirst("^origin/", ""); } catch (Exception unset) { return unknown; } }
    private String onBranch(File root) throws Exception {
        requireRepository(root); String branch = current(root);
        if (branch.isEmpty()) throw new IOException(t("No branch is checked out. Choose one first."));
        if (!has(root, "HEAD")) throw new IOException(t("Commit something first."));
        return branch;
    }
    private boolean has(File root, String name) { try { run(root, 20, "rev-parse", "--verify", "--quiet", name); return true; } catch (Exception missing) { return false; } }
    /** The guard for a connection. Settings of the project that would lead it elsewhere cannot be switched off one by one, so there is none then. */
    private Guard trusted(File root) throws Exception {
        requireRepository(root);
        Map<String, String> own = new TreeMap<>(); settings(root, own, new HashMap<>());
        for (String name : own.keySet()) {
            String low = name.toLowerCase(Locale.ROOT);
            if (low.matches("(?s)(http|url|credential|protocol)\\..*|core\\.(sshcommand|gitproxy|askpass|alternaterefscommand)|push\\.gpgsign|remote\\..*://.*|merge\\..*\\.driver") && !low.equals("http.postbuffer"))
                throw new IOException(t("This project has its own settings for connecting (") + name + t("), so the app does not use your GitHub sign-in with it. Push and pull in the terminal, or remove that setting."));
        }
        return guard(root);
    }
    /** Runs Git with the network. The sign-in is in the environment, where other programs do not see it, and only goes to this address. */
    private void connect(File folder, Guard guard, Remote remote, int seconds, java.util.function.IntConsumer percent, java.util.function.Consumer<Process> started, List<String> arguments) throws Exception {
        List<String> all = new ArrayList<>(List.of("-c", "core.quotepath=false", "-c", "core.fsmonitor=false", "-c", "gc.auto=0", "-c", "maintenance.auto=false", "-c", "credential.helper=",
            // The longest address wins, so a rule of the user's that turns GitHub addresses into others does not apply here.
            "-c", "url." + remote.url + ".insteadOf=" + remote.url, "-c", "url." + remote.url + ".pushInsteadOf=" + remote.url));
        for (String setting : guard.settings) all.addAll(List.of("-c", setting));
        all.addAll(arguments);
        ProcessBuilder builder = git.command(folder, all);
        Map<String, String> env = builder.environment();
        String basic = Base64.getEncoder().encodeToString(("x-access-token:" + remote.token).getBytes(StandardCharsets.UTF_8));
        if (!remote.token.isEmpty()) { env.put("GIT_CONFIG_COUNT", "1"); env.put("GIT_CONFIG_KEY_0", "http." + remote.url + ".extraHeader"); env.put("GIT_CONFIG_VALUE_0", "Authorization: Basic " + basic); }
        env.put("GIT_ALLOW_PROTOCOL", remote.url.startsWith("https:") ? "https" : "http"); env.put("GIT_TERMINAL_PROMPT", "0"); env.put("GIT_ASKPASS", ""); env.put("SSH_ASKPASS", "");
        env.put("GIT_HTTP_LOW_SPEED_LIMIT", "1"); env.put("GIT_HTTP_LOW_SPEED_TIME", "60"); env.put("LC_ALL", "C.UTF-8");
        for (String name : List.of("GIT_TRACE", "GIT_TRACE_CURL", "GIT_CURL_VERBOSE", "GIT_CONFIG_PARAMETERS")) env.remove(name);
        Process process = builder.start();
        if (started != null) started.accept(process);
        StringBuilder said = new StringBuilder();
        Thread out = drain(process.getInputStream(), new ByteArrayOutputStream()), errors = new Thread(() -> {
            StringBuilder line = new StringBuilder(); int last = -1;
            try (Reader in = new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)) {
                for (int c; (c = in.read()) != -1;) {
                    if (c != '\n' && c != '\r') { if (line.length() < 2000) line.append((char) c); continue; }
                    var progress = PROGRESS.matcher(line);
                    if (progress.find()) {
                        // Most of the wait is the download; working out the files comes last.
                        int part = Integer.parseInt(progress.group(2)), now = progress.group(1).startsWith("Rec") ? part * 8 / 10 : progress.group(1).startsWith("Res") ? 80 + part / 10 : 90 + part / 10;
                        if (percent != null && now > last) percent.accept(last = now);
                    } else if (line.length() > 0 && said.length() < 8000 && !line.toString().matches("(?s)(remote: )?(Enumerating|Counting|Compressing|Total|Cloning|Delta|Writing).*")) synchronized (said) { said.append(line).append('\n'); }
                    line.setLength(0);
                }
            } catch (IOException closed) { /* The process is gone. */ }
        }, "project-git");
        errors.setDaemon(true); errors.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException(t("GitHub took too long. Try again when the connection is better."));
            out.join(2000); errors.join(2000);
            if (process.exitValue() == 0) return;
            String why; synchronized (said) { why = said.toString().replace(remote.token.isEmpty() ? "\0" : remote.token, "…").trim(); }
            if (why.contains("Could not resolve host") || why.contains("Failed to connect") || why.contains("Could not connect")) throw new IOException(t("GitHub cannot be reached. Check your internet connection, then try again."));
            if (why.contains("could not read Username") || why.contains("Authentication failed") || why.contains("Repository not found") || why.contains(" 403") || why.contains(" 404") || why.contains("not found"))
                throw new IOException(t("GitHub did not let you in. Check that your account may use this repository, or connect GitHub again."));
            throw new IOException(why.isEmpty() ? t("Git could not do this.") : "Git: " + (why.length() > 600 ? why.substring(0, 600) + "…" : why));
        } finally { process.destroyForcibly(); }
    }
    private static final java.util.regex.Pattern PROGRESS = java.util.regex.Pattern.compile("(Receiving objects|Resolving deltas|Updating files): +(\\d+)%");

    /** Reads the project's settings, including files they include, and takes out all that would start a program. */
    private Guard guard(File root) throws Exception {
        Map<String, String> own = new TreeMap<>(), users = new HashMap<>();
        settings(root, own, users);
        List<String> settings = new ArrayList<>();
        boolean scripts = false;
        for (Map.Entry<String, String> entry : own.entrySet()) {
            String name = entry.getKey(), end = name.substring(name.lastIndexOf('.') + 1), off = null;
            boolean runs = false;
            if (name.startsWith("filter.")) { off = name + "=" + users.getOrDefault(name, end.equals("required") ? "false" : ""); runs = Set.of("clean", "process").contains(end) && !entry.getValue().isBlank() && !entry.getValue().equals(users.get(name)); }
            else if (name.startsWith("hook.") && end.equals("command")) { off = name.substring(0, name.length() - 7) + "enabled=false"; runs = true; }
            else if (name.startsWith("gpg.") && (end.equals("program") || end.equals("defaultkeycommand"))) { off = "commit.gpgsign=false"; runs = true; }
            else if (name.equals("gc.recentobjectshook")) { off = "gc.auto=0"; runs = true; }
            if (off == null) continue;
            // On the command line, Git takes the first "=" for the end of the name.
            if (name.contains("=")) throw new IOException("This project's Git settings cannot be used: " + name);
            settings.add(off); scripts |= runs;
        }
        String hooks = users.get("core.hookspath"); // The user's own hooks stay.
        settings.add("core.hooksPath=" + (hooks == null ? "/dev/null" : hooks));
        if (hooks == null || own.containsKey("core.hookspath")) {
            File folder = root.toPath().resolve(run(root, 20, "rev-parse", "--git-path", "hooks").trim()).toFile();
            scripts |= COMMIT_HOOKS.stream().anyMatch(hook -> new File(folder, hook).canExecute());
        }
        return new Guard(settings, scripts);
    }
    /** The settings that come with the project, and those of the user and this device. */
    private void settings(File root, Map<String, String> own, Map<String, String> users) throws Exception {
        String[] rows;
        try { rows = run(root, 20, "config", "-z", "--show-scope", "--list").split("\0"); }
        catch (IOException older) { // Git before 2.26 does not tell whose setting it is.
            rows = Arrays.stream(run(root, 20, "config", "-z", "--list").split("\0")).flatMap(row -> java.util.stream.Stream.of("local", row)).toArray(String[]::new);
        }
        for (int i = 0; i + 1 < rows.length; i += 2) {
            String[] row = rows[i + 1].split("\n", 2);
            (rows[i].equals("local") || rows[i].equals("worktree") ? own : users).put(row[0], row.length > 1 ? row[1] : "true");
        }
    }
    private static void requireRepository(File root) throws IOException { if (branch(root) == null) throw new IOException("This project does not use Git."); }
    /** One row per changed file. Git would look into a submodule with that repository's settings, so only its new commits count. */
    private String[] changed(File root, Guard guard, String renames) throws Exception {
        return run(root, guard, 20, "status", "--porcelain=v1", "-z", renames, "--untracked-files=all", "--ignore-submodules=dirty", "--", ".").split("\0");
    }
    private String prefix(File root) throws Exception { return run(root, 20, "rev-parse", "--show-prefix").trim(); }
    private String config(File root, String name) { try { return run(root, 20, "config", "--get", name).trim(); } catch (Exception unset) { return ""; } }
    /** What to compare with: the last commit or, before the first one, an empty tree. */
    private String base(File root) throws Exception {
        try { run(root, 20, "rev-parse", "--verify", "-q", "HEAD"); return "HEAD"; }
        catch (IOException noCommit) { return run(root, 20, "hash-object", "-t", "tree", "--stdin").trim(); }
    }
    private static int number(String count) { return count.equals("-") ? 0 : Integer.parseInt(count); }
    /** A text file inside the project, or null when it is anything else. */
    private static String text(File root, String path) {
        try {
            Path file = root.toPath().resolve(path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > TEXT_LIMIT || !file.toRealPath().startsWith(root.toPath().toRealPath())) return null;
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(Files.readAllBytes(file))).toString();
            return text.indexOf('\0') < 0 ? text : null;
        } catch (IOException | InvalidPathException notText) { return null; }
    }
    private String run(File root, int seconds, String... arguments) throws Exception { return run(root, new Guard(List.of(), false), seconds, arguments); }
    private String run(File root, Guard guard, int seconds, String... arguments) throws Exception { return feed(root, guard, seconds, "", arguments); }
    private String feed(File root, Guard guard, int seconds, String input, String... arguments) throws Exception {
        List<String> all = new ArrayList<>(List.of("--no-pager", "--literal-pathspecs", "-c", "core.quotepath=false", "-c", "core.fsmonitor=false"));
        for (String setting : guard.settings) all.addAll(List.of("-c", setting));
        all.addAll(Arrays.asList(arguments));
        ProcessBuilder builder = git.command(root, all);
        // Git fetches what a partial copy lacks, with programs the project's settings may name. The user's own scripts may use the network.
        int at = 0; while (arguments[at].equals("-c")) at += 2;
        boolean commits = arguments[at].equals("commit"), speaks = commits || arguments[at].equals("merge");
        if (!commits || !guard.settings.isEmpty()) { builder.environment().put("GIT_NO_LAZY_FETCH", "1"); builder.environment().put("GIT_ALLOW_PROTOCOL", "none"); }
        Process process = builder.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        Thread reader = drain(process.getInputStream(), out), errorReader = drain(process.getErrorStream(), errors);
        try {
            try (OutputStream in = process.getOutputStream()) { in.write(input.getBytes(StandardCharsets.UTF_8)); } catch (IOException ended) { /* Git says why. */ }
            if (!process.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("Git took too long.");
            reader.join(2000); errorReader.join(2000);
            if (process.exitValue() != 0) {
                String said = (new String(errors.toByteArray(), StandardCharsets.UTF_8) + "\n" + (speaks ? new String(out.toByteArray(), StandardCharsets.UTF_8) : "")).trim();
                throw new IOException(said.isEmpty() ? "Git could not do this." : "Git: " + (said.length() > 600 ? said.substring(0, 600) + "…" : said));
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally { process.destroyForcibly(); }
    }
    private static Thread drain(InputStream in, ByteArrayOutputStream out) {
        Thread thread = new Thread(() -> {
            byte[] block = new byte[8192];
            try (in) { for (int n; (n = in.read(block)) != -1;) if (out.size() < OUTPUT_LIMIT) out.write(block, 0, n); } catch (IOException closed) { /* The process is gone. */ }
        }, "project-git");
        thread.setDaemon(true); thread.start();
        return thread;
    }
}
