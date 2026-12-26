package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/**
 * The state of a project folder before and after each turn, so a turn can be shown as a diff and undone.
 * Every project gets a private bare Git repository in the app's storage with the project as its work tree.
 * The project's own repository, index, settings and hooks are never touched.
 * Adapted from T3 Code (MIT).
 */
public final class Checkpoints {
    /** Starts Git in a folder. The checkpoint environment is added on top. */
    public interface Git { ProcessBuilder command(File directory, List<String> arguments) throws Exception; }
    /** A file is no longer as the turn left it, so replacing it would lose work. */
    public static final class Changed extends IOException {
        public final String path;
        Changed(String path) { super(t("This file changed since then, so nothing was replaced: ") + path); this.path = path; }
    }
    private static final class TooLarge extends IOException {
        TooLarge() { super("The project is too large for checkpoints"); }
    }
    public static final int FILE_LIMIT = 4 * 1024 * 1024, FILES_LIMIT = 40_000, KEEP = 200;
    private static final long TOTAL_LIMIT = 512L * 1024 * 1024, OUTPUT_LIMIT = 16 * 1024 * 1024;
    private static final String REFS = "refs/ensemble/";
    /** Added after the project's own .gitignore files, which therefore win. */
    private static final List<String> GENERATED = List.of("node_modules/", ".gradle/", ".venv/", "venv/", "__pycache__/",
        ".cache/", ".next/", ".turbo/", "build/", "dist/", "target/", "Pods/", "DerivedData/", ".DS_Store", "Thumbs.db");
    /** How many files are looked at to find out what changed where no snapshot goes, and how many of them are named. */
    private static final int LOOKED_AT = 5000, NAMED = 50;
    /** Some file systems only keep every second second. */
    private static final long ROUNDED = 2000;

    private record Entry(String mode, String oid) {
        boolean link() { return "120000".equals(mode); }
        boolean same(Entry other) { return other != null && oid.equals(other.oid) && link() == other.link(); }
    }
    private record Change(String path, Entry before, Entry after, int additions, int deletions) {
        String status() { return before == null ? "added" : after == null ? "deleted" : "modified"; }
    }
    private final File store;
    private final Git git;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** Projects too large to snapshot in reasonable time; tried again after a restart. */
    private final Set<String> unsuitable = ConcurrentHashMap.newKeySet();
    private final Map<String, List<Change>> known = Collections.synchronizedMap(new LinkedHashMap<>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, List<Change>> eldest) { return size() > KEEP; }
    });
    public Checkpoints(File store, Git git) { this.store = store; this.git = git; }

    /** Brings the private index up to date, so that the snapshot before the next turn is quick. */
    public void prepare(String key, File root) throws Exception { synchronized (lock(key)) { snapshot(key, root); } }
    /** When a checkpoint was begun. */
    public static long began(String id) { return Long.parseLong(id.substring(0, id.indexOf('-')), 36); }
    /** Records the folder before a turn and returns the checkpoint's id. */
    public String begin(String key, File root) throws Exception {
        synchronized (lock(key)) {
            String id = Long.toString(System.currentTimeMillis(), 36) + "-" + UUID.randomUUID().toString().substring(0, 8);
            record(key, root, id, "/before");
            return id;
        }
    }
    /**
     * Records the folder after the turn. Null when nothing changed. Files that someone else changed meanwhile are left out,
     * and {@code unsure} marks those that no step of the turn explains.
     * {@code left} names what changed but cannot be put back, because its earlier or its new content is not known.
     */
    public JSONObject end(String key, File root, String id, Footprint footprint) throws Exception {
        synchronized (lock(key)) {
            Path base = root.toPath().toRealPath(); long began = began(valid(id)) - ROUNDED;
            Set<String> before = skipped(key, id, "/before"), after = record(key, root, id, "/after"), left = new LinkedHashSet<>();
            known.remove(id); // A team that went on ends the same checkpoint twice.
            JSONArray files = new JSONArray(); int additions = 0, deletions = 0;
            for (Change change : changes(key, id)) {
                boolean there = attributes(base, change.path) != null; long written = there ? written(base.resolve(change.path)) : 0;
                if (written < began) written = 0;
                Footprint.Owner owner = footprint.of(change.path, written);
                if (owner == Footprint.Owner.OTHER) continue;
                if (change.before == null && covers(before, change.path)) { if (written > 0) left.add(change.path); continue; } // Else it only came in sight.
                if (change.after == null && there && covers(after, change.path)) { left.add(change.path); continue; }
                JSONObject file = obj("path", change.path, "status", change.status(), "additions", change.additions, "deletions", change.deletions);
                if (owner == Footprint.Owner.UNKNOWN) file.put("unsure", true);
                files.put(file); additions += change.additions; deletions += change.deletions;
            }
            for (String path : footprint.edited()) if (covers(after, path) || covers(before, path) && attributes(base, path) == null) left.add(path);
            if (files.length() == 0 && left.isEmpty()) { drop(key, id); return null; }
            int[] budget = {LOOKED_AT};
            for (String path : after) {
                long written = written(base, path, budget);
                if (written >= began && footprint.of(path, written) == Footprint.Owner.TURN && left.stream().noneMatch(name -> name.startsWith(path))) left.add(path);
            }
            for (String path : before) if (attributes(base, path) == null && footprint.of(path, 0) == Footprint.Owner.TURN && left.size() < NAMED) left.add(path);
            tidy(key);
            return obj("id", id, "files", files, "additions", additions, "deletions", deletions, "undone", false, "canUndo", files.length() > 0,
                "left", new JSONArray(left.stream().limit(NAMED).toList()));
        }
    }
    /** Keeps the checkpoints that chats still show, by project, and forgets the others. */
    public void keep(Map<String, Set<String>> used) throws Exception {
        Map<String, String> keys = new HashMap<>(); File[] found = store.listFiles();
        for (String key : used.keySet()) keys.put(repository(key).getName(), key);
        for (File repository : found == null ? new File[0] : found) {
            String key = keys.get(repository.getName());
            if (key != null) synchronized (lock(key)) {
                for (String id : new LinkedHashSet<>(refs(key, ""))) if (!used.get(key).contains(id)) drop(key, id);
            } else if (new File(repository, "HEAD").isFile()) remove(repository.toPath());
        }
    }
    /**
     * @param tree the folder at this moment
     * @param at when that was
     * @param changed the files that differ from the look before
     */
    public record Look(String tree, long at, Set<String> changed) {}
    /** What changed since an earlier look, or since the checkpoint began when {@code before} is empty. */
    public Look look(String key, File root, String id, String before) throws Exception {
        synchronized (lock(key)) {
            long at = System.currentTimeMillis(); String tree = snapshot(key, root);
            Set<String> changed = new LinkedHashSet<>(split(run(key, store, "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", before.isEmpty() ? REFS + valid(id) + "/before" : before, tree)));
            changed.remove("");
            return new Look(tree, at, changed);
        }
    }
    /** The folder at this moment, to compare with later. Kept only as long as nothing tidies up; {@link #between} then fails. */
    public String tree(String key, File root) throws Exception { synchronized (lock(key)) { return snapshot(key, root); } }
    /** What happened to some files between two trees, as Git shows it. An empty {@code from} is the start of the checkpoint. */
    public String between(String key, String id, String from, String to, Collection<String> paths) throws Exception {
        if (paths.isEmpty()) return "";
        List<String> arguments = new ArrayList<>(List.of("diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--no-color", from.isEmpty() ? REFS + valid(id) + "/before" : from, to, "--"));
        arguments.addAll(paths);
        synchronized (lock(key)) { return new String(run(key, store, arguments.toArray(new String[0])), StandardCharsets.UTF_8); }
    }
    /** Whether the folder is exactly as this checkpoint, or its undo, left it. */
    public boolean untouched(String key, File root, JSONObject checkpoint) throws Exception {
        synchronized (lock(key)) {
            String side = REFS + valid(checkpoint.getString("id")) + (checkpoint.optBoolean("undone") ? "/before" : "/after");
            try { return new String(run(key, store, "rev-parse", side), StandardCharsets.UTF_8).trim().equals(snapshot(key, root)); }
            catch (IOException gone) { return false; }
        }
    }
    public void drop(String key, String id) throws Exception {
        synchronized (lock(key)) {
            known.remove(id);
            if (!repository(key).isDirectory()) return;
            for (String side : List.of("/before", "/after")) { run(key, store, "update-ref", "-d", REFS + valid(id) + side); Files.deleteIfExists(list(key, id, side)); }
        }
    }
    /** Forgets everything recorded for a project that was removed from the app. */
    public void forget(String key) throws IOException {
        synchronized (lock(key)) {
            known.clear();
            if (repository(key).exists()) remove(repository(key).toPath());
        }
    }
    private static void remove(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                file.toFile().setWritable(true); Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                Files.delete(directory); return FileVisitResult.CONTINUE;
            }
        });
    }
    public String diff(String key, JSONObject checkpoint, String path) throws Exception {
        synchronized (lock(key)) {
            String id = valid(checkpoint.getString("id"));
            if (!listed(checkpoint, true).contains(path))
                throw new IOException(t("This file is not part of the changes."));
            return new String(run(key, store, "diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--no-color",
                REFS + id + "/before", REFS + id + "/after", "--", path), StandardCharsets.UTF_8);
        }
    }
    /** True while every file that an undo (or bringing it back) would replace is still as the turn (or its undo) left it. */
    public boolean current(String key, File root, JSONObject checkpoint) {
        synchronized (lock(key)) {
            boolean undone = checkpoint.optBoolean("undone"), all = undone ? checkpoint.optBoolean("all") : listed(checkpoint, false).isEmpty();
            try { requireCurrent(root.toPath().toRealPath(), chosen(key, checkpoint, all), undone); return true; }
            catch (Exception changed) { return false; }
        }
    }
    /**
     * Puts back the files as they were before the turn or, after an undo, as the turn left them.
     * Those the turn may not have changed itself stay as they are, unless the checkpoint says {@code all}.
     */
    public void restore(String key, File root, JSONObject checkpoint) throws Exception {
        synchronized (lock(key)) {
            boolean undone = checkpoint.optBoolean("undone");
            Path base = root.toPath().toRealPath();
            List<Change> changes;
            try { changes = chosen(key, checkpoint, checkpoint.optBoolean("all")); }
            catch (IOException missing) { throw new IOException(t("The saved copy of these changes is no longer available."), missing); }
            requireCurrent(base, changes, undone);
            // Removals first: a folder may have to make room for a file of the same name.
            List<Change> order = new ArrayList<>(changes), done = new ArrayList<>();
            order.sort(Comparator.comparing(change -> (undone ? change.after : change.before) != null));
            try (Blobs blobs = new Blobs(start(key, store, List.of("cat-file", "--batch")))) {
                try {
                    for (Change change : order) {
                        requireCurrent(base, List.of(change), undone);
                        done.add(change);
                        write(base, change.path, undone ? change.after : change.before, blobs);
                    }
                } catch (IOException error) {
                    Collections.reverse(done);
                    for (Change change : done) try { write(base, change.path, undone ? change.before : change.after, blobs); }
                    catch (IOException rollback) { error.addSuppressed(rollback); }
                    throw error;
                }
            }
        }
    }

    private Object lock(String key) { return locks.computeIfAbsent(key, ignored -> new Object()); }
    private File repository(String key) { return new File(store, WorkspacePath.hash(key)); }
    private static String valid(String id) throws IOException {
        if (!id.matches("[a-z0-9]+-[a-f0-9]{8}")) throw new IOException(t("This checkpoint is not available."));
        return id;
    }
    private static Set<String> listed(JSONObject checkpoint, boolean all) {
        Set<String> paths = new HashSet<>(); JSONArray files = checkpoint.optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); i++) if (all || !files.optJSONObject(i).optBoolean("unsure")) paths.add(files.optJSONObject(i).optString("path"));
        return paths;
    }
    private List<Change> chosen(String key, JSONObject checkpoint, boolean all) throws Exception {
        Set<String> paths = listed(checkpoint, all);
        List<Change> changes = changes(key, valid(checkpoint.getString("id"))).stream().filter(change -> paths.contains(change.path)).collect(Collectors.toList());
        // Checkpoints of earlier versions do not tell a new file from one that was only left out before.
        if (paths.isEmpty() || !checkpoint.has("left") && !checkpoint.optBoolean("undone") && changes.stream().anyMatch(change -> change.before == null)) throw new IOException("Nothing can be put back");
        return changes;
    }

    private Path list(String key, String id, String side) { return new File(repository(key), "skipped/" + id + side.replace('/', '-')).toPath(); }
    /** The files and folders a snapshot left out. All of them when that is not known. */
    private Set<String> skipped(String key, String id, String side) {
        try { return new LinkedHashSet<>(List.of(Utf8Files.read(list(key, id, side)).split("\0"))); } catch (IOException unknown) { return Set.of("/"); }
    }
    private static boolean covers(Set<String> skipped, String path) {
        if (skipped.contains(path) || skipped.contains("/")) return true;
        for (int at = path.indexOf('/'); at >= 0; at = path.indexOf('/', at + 1)) if (skipped.contains(path.substring(0, at + 1))) return true;
        return false;
    }
    /** Keeps the folder as it is now as one side of a checkpoint, together with what is left out of it. */
    private Set<String> record(String key, File root, String id, String side) throws Exception {
        Set<String> skipped = new TreeSet<>(); String tree = snapshot(key, root, skipped);
        for (String path : split(run(key, root, "ls-files", "-z", "--others", "--ignored", "--exclude-standard", "--directory"))) if (!path.isEmpty()) skipped.add(path);
        // Git also names the folders around an ignored file, but other files in there are not ignored.
        for (String path : List.copyOf(skipped)) for (int at = path.lastIndexOf('/', path.length() - 2); at > 0; at = path.lastIndexOf('/', at - 1)) skipped.remove(path.substring(0, at + 1));
        Files.createDirectories(list(key, id, side).getParent());
        Utf8Files.write(list(key, id, side), String.join("\0", skipped));
        run(key, root, "update-ref", REFS + id + side, tree);
        return skipped;
    }
    /** When a file, or anything in a folder that is not made by programs, last changed. 0 when it is gone. */
    private static long written(Path base, String path, int[] budget) {
        String name = path.substring(path.lastIndexOf('/', path.length() - 2) + 1); long[] last = {0};
        if (GENERATED.contains(name) || attributes(base, path) == null) return 0;
        if (!path.endsWith("/")) return written(base.resolve(path));
        try {
            Files.walkFileTree(base.resolve(path), new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    String folder = directory.getFileName() + "/"; return folder.equals(".git/") || GENERATED.contains(folder) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    last[0] = Math.max(last[0], written(file)); return --budget[0] > 0 ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, IOException unreadable) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException gone) { /* Then what was found counts. */ }
        return last[0];
    }
    /** A copied or unpacked file can carry an old date, but not where the system also notes when it was put there. */
    private static long written(Path file) {
        try { return ((FileTime) Files.getAttribute(file, "unix:ctime", LinkOption.NOFOLLOW_LINKS)).toMillis(); }
        catch (IOException | UnsupportedOperationException | IllegalArgumentException elsewhere) {
            try {
                BasicFileAttributes times = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return Math.max(times.lastModifiedTime().toMillis(), times.creationTime().toMillis());
            } catch (IOException gone) { return 0; }
        }
    }

    private String snapshot(String key, File root) throws Exception { return snapshot(key, root, new HashSet<>()); }
    /**
     * Writes the folder as a Git tree and returns its id. Only files that changed since the last one are read.
     * @param skipped gets what is not in there although Git would take it: large and unreadable files, and repositories inside the project
     */
    private String snapshot(String key, File root, Set<String> skipped) throws Exception {
        if (unsuitable.contains(key)) throw new TooLarge();
        File repository = repository(key);
        if (!new File(repository, "HEAD").isFile()) {
            repository.mkdirs();
            run(key, root, "init", "--quiet", "--bare", repository.getAbsolutePath());
        }
        // Written every time: the lists may change with an update of the app. Attributes keep every byte as it is.
        Utf8Files.write(new File(repository, "info/attributes").toPath(), "* -text !eol !filter !ident !working-tree-encoding !diff\n");
        File ownExcludes = new File(root, ".git/info/exclude");
        Utf8Files.write(new File(repository, "info/exclude").toPath(), String.join("\n", GENERATED) + "\n" + (ownExcludes.isFile() ? Utf8Files.read(ownExcludes.toPath()) : ""));
        new File(repository, "index.lock").delete();
        try {
            Path base = root.toPath().toRealPath();
            StringBuilder added = new StringBuilder(), removed = new StringBuilder(); long total = 0; int count = 0;
            Set<String> paths = new LinkedHashSet<>(split(run(key, root, "ls-files", "-z", "--modified", "--deleted", "--others", "--exclude-standard")));
            paths.addAll(kept(key, root, base));
            for (String path : paths) {
                if (path.isEmpty()) continue;
                if (path.endsWith("/")) { skipped.add(path); continue; } // A repository inside the project keeps its own history.
                BasicFileAttributes file = attributes(base, path);
                boolean there = file != null && !file.isDirectory(), fits = there && (file.isSymbolicLink() || file.isRegularFile() && file.size() <= FILE_LIMIT && Files.isReadable(base.resolve(path)));
                // A file that outgrew the limit goes too: its last saved copy says nothing about it any more.
                if (!fits) { removed.append("0 ").append("0".repeat(40)).append('\t').append(path).append('\0'); if (there) skipped.add(path); }
                else {
                    added.append(path).append('\0'); total += file.size();
                    if (++count > FILES_LIMIT || total > TOTAL_LIMIT) throw new TooLarge();
                }
            }
            if (removed.length() > 0) feed(key, root, removed.toString(), "update-index", "-z", "--index-info");
            if (added.length() > 0) feed(key, root, added.toString(), "update-index", "--add", "--remove", "--replace", "-z", "--stdin");
            return new String(run(key, root, "write-tree"), StandardCharsets.UTF_8).trim();
        } catch (TooLarge error) { unsuitable.add(key); throw error; }
    }
    /** Files the project's own repository keeps although they would be left out, such as a committed "build" folder. */
    private Set<String> kept(String key, File root, Path base) {
        try {
            Set<String> paths = new LinkedHashSet<>(split(run(null, root, "ls-files", "-z", "--cached", "--ignored",
                "--exclude-from=" + new File(repository(key), "info/exclude"), "--exclude-per-directory=.gitignore")));
            paths.removeIf(path -> { BasicFileAttributes file = attributes(base, path); return path.isEmpty() || file == null || file.isDirectory(); });
            return paths.size() > FILES_LIMIT / 4 ? Set.of() : paths;
        } catch (Exception noRepository) { return Set.of(); }
    }
    /** Without following links: null when the file is missing or lies behind a link. */
    private static BasicFileAttributes attributes(Path base, String path) {
        try {
            Path file = base.resolve(path);
            for (Path parent = file.getParent(); parent != null && !parent.equals(base); parent = parent.getParent())
                if (Files.isSymbolicLink(parent)) return null;
            return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | InvalidPathException missing) { return null; }
    }
    private List<Change> changes(String key, String id) throws Exception {
        List<Change> all = known.get(id);
        if (all == null) {
            List<String> fields = split(run(key, store, "diff", "--raw", "--numstat", "-z", "--no-abbrev", "--no-renames", "--no-ext-diff",
                "--no-textconv", REFS + id + "/before", REFS + id + "/after"));
            Map<String, String[]> raw = new LinkedHashMap<>(); all = new ArrayList<>(); int i = 0;
            for (; i + 1 < fields.size() && fields.get(i).startsWith(":"); i += 2) raw.put(fields.get(i + 1), fields.get(i).substring(1).split(" "));
            for (; i < fields.size(); i++) {
                String[] counts = fields.get(i).split("\t", 3);
                if (counts.length < 3) continue;
                String[] sides = raw.get(counts[2]);
                all.add(new Change(counts[2], entry(sides[0], sides[2]), entry(sides[1], sides[3]), count(counts[0]), count(counts[1])));
            }
            known.put(id, all);
        }
        return all;
    }
    private static Entry entry(String mode, String oid) { return mode.equals("000000") ? null : new Entry(mode, oid); }
    private static int count(String value) { return value.equals("-") ? 0 : Integer.parseInt(value); }

    private static void requireCurrent(Path base, List<Change> changes, boolean undone) throws IOException {
        for (Change change : changes) {
            Entry expected = undone ? change.before : change.after, found = read(base, change.path);
            if (expected == null ? found != null : !expected.same(found)) throw new Changed(change.path);
        }
    }
    /** The file as Git would name it. A folder counts as missing. */
    private static Entry read(Path base, String path) throws IOException {
        BasicFileAttributes file = attributes(base, path);
        if (file == null || file.isDirectory()) return null;
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-1"); } catch (NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
        Path target = base.resolve(path);
        if (file.isSymbolicLink()) {
            byte[] link = Files.readSymbolicLink(target).toString().getBytes(StandardCharsets.UTF_8);
            digest.update(("blob " + link.length + "\0").getBytes(StandardCharsets.UTF_8)); digest.update(link);
            return new Entry("120000", hex(digest.digest()));
        }
        digest.update(("blob " + file.size() + "\0").getBytes(StandardCharsets.UTF_8));
        try (InputStream in = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            byte[] block = new byte[65536];
            for (int n; (n = in.read(block)) != -1;) digest.update(block, 0, n);
        }
        return new Entry("100644", hex(digest.digest()));
    }
    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte value : bytes) out.append(Character.forDigit(value >> 4 & 15, 16)).append(Character.forDigit(value & 15, 16));
        return out.toString();
    }
    private static void write(Path base, String path, Entry entry, Blobs blobs) throws IOException {
        Path target = base.resolve(path);
        if (entry == null) {
            if (attributes(base, path) == null) return;
            Files.delete(target);
            for (Path parent = target.getParent(); !parent.equals(base); parent = parent.getParent())
                try { Files.delete(parent); } catch (DirectoryNotEmptyException inUse) { break; }
            return;
        }
        byte[] content = blobs.read(entry.oid);
        Files.createDirectories(target.getParent());
        // Checked after creating the folders: a link inside the project must not lead the write elsewhere.
        if (!target.getParent().toRealPath().equals(target.getParent())) throw new Changed(path);
        Path temporary = target.resolveSibling(".ensemble-" + UUID.randomUUID());
        try {
            if (entry.link()) Files.createSymbolicLink(temporary, Paths.get(new String(content, StandardCharsets.UTF_8)));
            else {
                Files.write(temporary, content, StandardOpenOption.CREATE_NEW);
                if (entry.mode.equals("100755")) temporary.toFile().setExecutable(true, false);
            }
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) Files.delete(target);
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException shared) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }

    /** Old checkpoints go, and Git packs the rest once there are many loose files. */
    private void tidy(String key) {
        try {
            List<String> ids = refs(key, "*/after");
            for (String id : ids.subList(0, Math.max(0, ids.size() - KEEP))) drop(key, id);
            run(key, store, "-c", "gc.auto=3000", "-c", "gc.autoDetach=false", "-c", "gc.pruneExpire=now", "gc", "--auto", "--quiet");
        } catch (Exception ignored) { } // Housekeeping is tried again after the next turn.
    }
    /** The ids of the checkpoints with such a ref, oldest first. */
    private List<String> refs(String key, String pattern) throws Exception {
        List<String> ids = new ArrayList<>();
        for (String name : new String(run(key, store, "for-each-ref", "--format=%(refname:lstrip=2)", REFS + pattern), StandardCharsets.UTF_8).split("\n"))
            if (!name.isEmpty()) ids.add(name.substring(0, name.indexOf('/')));
        return ids;
    }
    private static List<String> split(byte[] output) { return List.of(new String(output, StandardCharsets.UTF_8).split("\0")); }

    /** @param key whose private repository to use, or null for the one the folder itself is in, which is only read */
    private Process start(String key, File directory, List<String> arguments) throws Exception {
        List<String> all = new ArrayList<>(List.of("--literal-pathspecs", "-c", "core.hooksPath=" + new File(store, "no-hooks"), "-c", "core.fsmonitor=false",
            "-c", "core.quotePath=false", "-c", "core.autocrlf=false", "-c", "core.safecrlf=false", "-c", "core.bare=false", "-c", "core.longpaths=true", "-c", "safe.directory=*"));
        all.addAll(arguments);
        store.mkdirs();
        ProcessBuilder builder = git.command(directory, all);
        Map<String, String> environment = builder.environment();
        environment.keySet().removeIf(name -> name.startsWith("GIT_") && !name.equals("GIT_EXEC_PATH") && !name.equals("GIT_TEMPLATE_DIR"));
        File nothing = new File(store, "no-config");
        environment.put("GIT_CONFIG_GLOBAL", nothing.getAbsolutePath()); environment.put("GIT_CONFIG_SYSTEM", nothing.getAbsolutePath());
        environment.put("GIT_CONFIG_NOSYSTEM", "1"); environment.put("GIT_TERMINAL_PROMPT", "0"); environment.put("GIT_CEILING_DIRECTORIES", store.getAbsolutePath());
        if (key != null && !arguments.get(0).equals("init")) {
            environment.put("GIT_DIR", repository(key).getAbsolutePath());
            environment.put("GIT_WORK_TREE", directory.getAbsolutePath());
        }
        return builder.redirectError(ProcessBuilder.Redirect.PIPE).start();
    }
    private byte[] run(String key, File directory, String... arguments) throws Exception { return feed(key, directory, null, arguments); }
    private byte[] feed(String key, File directory, String input, String... arguments) throws Exception {
        Process process = start(key, directory, List.of(arguments));
        Thread writer = null;
        FutureTask<byte[]> output = drain(process, process.getInputStream()), errors = drain(process, process.getErrorStream());
        try {
            if (input != null) {
                writer = daemon(() -> {
                    try (OutputStream out = process.getOutputStream()) { out.write(input.getBytes(StandardCharsets.UTF_8)); }
                    catch (IOException closed) { /* Git reports the reason itself. */ }
                });
            } else process.getOutputStream().close();
            if (!process.waitFor(60, TimeUnit.SECONDS)) throw new TooLarge();
            byte[] result = output.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0) throw new IOException("git " + arguments[0] + ": " + new String(errors.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8).strip());
            return result;
        } catch (ExecutionException error) {
            throw error.getCause() instanceof IOException cause ? cause : error;
        } finally { process.destroyForcibly(); if (writer != null) writer.join(1000); }
    }
    private static FutureTask<byte[]> drain(Process process, InputStream in) {
        FutureTask<byte[]> result = new FutureTask<>(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] block = new byte[65536];
            for (int n; (n = in.read(block)) != -1; out.write(block, 0, n))
                if (out.size() + n > OUTPUT_LIMIT) { process.destroyForcibly(); throw new TooLarge(); }
            return out.toByteArray();
        });
        daemon(result);
        return result;
    }
    private static Thread daemon(Runnable work) {
        Thread thread = new Thread(work, "checkpoints"); thread.setDaemon(true); thread.start(); return thread;
    }
    /** One Git process that hands out saved files one after the other. */
    private static final class Blobs implements Closeable {
        private final Process process; private final DataInputStream in;
        Blobs(Process process) { this.process = process; in = new DataInputStream(new BufferedInputStream(process.getInputStream())); }
        byte[] read(String oid) throws IOException {
            process.getOutputStream().write((oid + "\n").getBytes(StandardCharsets.UTF_8)); process.getOutputStream().flush();
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            for (int c; (c = in.readUnsignedByte()) != '\n';) header.write(c);
            String[] fields = header.toString(StandardCharsets.UTF_8.name()).split(" ");
            if (fields.length != 3) throw new IOException(t("The saved copy of these changes is no longer available."));
            byte[] content = new byte[Integer.parseInt(fields[2])]; in.readFully(content); in.readUnsignedByte();
            return content;
        }
        @Override public void close() { process.destroyForcibly(); }
    }
}
