package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/** The user's own repository: what changed in the project, and committing it under the user's own name. */
public final class ProjectGit {
    private static final int OUTPUT_LIMIT = 16 * 1024 * 1024, TEXT_LIMIT = 1024 * 1024, COUNTED = 300;
    private final Checkpoints.Git git;
    public ProjectGit(Checkpoints.Git git) { this.git = git; }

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
    public JSONObject status(File root) throws Exception {
        String branch = branch(root);
        if (branch == null) return obj("git", false, "branch", "", "files", new JSONArray());
        String prefix = prefix(root);
        List<JSONObject> files = new ArrayList<>();
        String[] rows = run(root, 20, "status", "--porcelain=v1", "-z", "--untracked-files=all", "--", ".").split("\0");
        for (int i = 0; i < rows.length; i++) {
            String row = rows[i];
            if (row.length() < 4) continue;
            char index = row.charAt(0), tree = row.charAt(1);
            if (index == 'R' || index == 'C') i++; // the old name follows
            String path = row.substring(3), status = index == '?' || index == 'A' ? "added" : index == 'D' || tree == 'D' ? "deleted" : index == 'R' ? "renamed" : "modified";
            if (index == 'U' || tree == 'U' || index == 'A' && tree == 'A') status = "conflict";
            files.add(obj("path", path.startsWith(prefix) ? path.substring(prefix.length()) : path, "status", status, "staged", index != ' ' && index != '?', "additions", 0, "deletions", 0, "new", index == '?'));
        }
        Map<String, String[]> counts = new HashMap<>();
        if (!files.isEmpty()) for (String row : run(root, 20, "diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--numstat", "-z", base(root), "--", ".").split("\0")) {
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
        return obj("git", true, "branch", branch, "files", new JSONArray(files));
    }
    public JSONObject diff(File root, String path) throws Exception {
        if (WorkspacePath.segments(path).isEmpty()) throw new IOException("Choose a file.");
        requireRepository(root);
        String diff = run(root, 20, "diff", "--no-ext-diff", "--no-textconv", "--no-color", base(root), "--", path);
        if (diff.isEmpty() && run(root, 20, "ls-files", "--", path).isEmpty()) {
            String text = text(root, path);
            if (text != null) diff = UnifiedDiff.of(path, null, text);
        }
        return obj("diff", diff.length() > TEXT_LIMIT ? diff.substring(0, TEXT_LIMIT) + "\n…" : diff);
    }
    /** Commits all that {@link #status} shows, as the person this repository is set up for. */
    public JSONObject commit(File root, String message) throws Exception {
        if (message.isBlank()) throw new IOException("Write a message first.");
        requireRepository(root);
        for (String name : List.of("user.name", "user.email")) if (config(root, name).isEmpty())
            throw new IOException("Git does not know who you are yet. Run this once in the terminal, with your own details: git config --global user.name \"Your name\" && git config --global user.email \"you@example.com\"");
        if (status(root).optJSONArray("files").length() == 0) throw new IOException("There is nothing to commit.");
        run(root, 60, "add", "-A", "--", ".");
        List<String> commit = new ArrayList<>(List.of("commit", "-m", message.trim()));
        // In a subfolder of a repository, what is staged elsewhere stays out of it.
        if (!prefix(root).isEmpty()) commit.addAll(List.of("--", "."));
        run(root, 300, commit.toArray(new String[0]));
        return obj("ok", true, "commit", run(root, 20, "rev-parse", "--short", "HEAD").trim(), "branch", branch(root));
    }

    private static void requireRepository(File root) throws IOException { if (branch(root) == null) throw new IOException("This project does not use Git."); }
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
    private String run(File root, int seconds, String... arguments) throws Exception {
        List<String> all = new ArrayList<>(List.of("--no-pager", "--literal-pathspecs", "-c", "core.quotepath=false"));
        all.addAll(Arrays.asList(arguments));
        Process process = git.command(root, all).start();
        process.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        Thread reader = drain(process.getInputStream(), out), errorReader = drain(process.getErrorStream(), errors);
        try {
            if (!process.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("Git took too long.");
            reader.join(2000); errorReader.join(2000);
            if (process.exitValue() != 0) {
                String said = (new String(errors.toByteArray(), StandardCharsets.UTF_8) + "\n" + (arguments[0].equals("commit") ? new String(out.toByteArray(), StandardCharsets.UTF_8) : "")).trim();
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
