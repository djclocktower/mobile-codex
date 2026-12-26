package dev.mobilecodex.app;

import org.json.JSONArray;
import java.text.Normalizer;
import java.util.*;
import static dev.mobilecodex.app.core.Json.obj;

/**
 * Who is changing which file of the shared project. A turn takes a file with its first edit and gives
 * all of them back when it ends. Reading is always free. Commands cannot be claimed beforehand: what
 * they changed is found out afterwards and recorded with {@link #changed}.
 */
final class FileClaims {
    static final class Claim {
        final String path, owner, taskId;
        long changedAt;
        Claim(String path, String owner, String taskId) { this.path = path; this.owner = owner; this.taskId = taskId; }
    }
    private final String root;
    /** By folded path, so that names which are one file on phones, Windows and macOS are one claim. */
    private final Map<String, Claim> claims = new LinkedHashMap<>();
    private final Map<String, Set<String>> refused = new LinkedHashMap<>();

    /** root: absolute path of the project folder, or empty when it has none. */
    FileClaims(String root) { this.root = root.isEmpty() ? "" : slashes(root).replaceAll("/+$", "") + "/"; }

    /** The one way to write a path: relative to the project, with forward slashes and without detours. */
    String canonical(String path) {
        String value = slashes(path == null ? "" : path);
        if (!root.isEmpty() && fold(value + "/").startsWith(fold(root))) value = value.length() < root.length() ? "" : value.substring(root.length());
        if (value.startsWith("/") || value.matches("[A-Za-z]:.*")) throw outside(path);
        ArrayDeque<String> parts = new ArrayDeque<>();
        for (String part : value.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (!part.equals("..")) parts.addLast(part);
            else if (parts.pollLast() == null) throw outside(path);
        }
        if (parts.isEmpty()) throw new IllegalArgumentException("Name a file inside the project, not the project folder itself.");
        return String.join("/", parts);
    }
    private static String slashes(String path) { return path.strip().replace('\\', '/').replaceAll("/{2,}", "/"); }
    private static String fold(String path) { return Normalizer.normalize(path, Normalizer.Form.NFC).toLowerCase(Locale.ROOT); }
    static boolean same(String path, String other) { return fold(path).equals(fold(other)); }
    private static IllegalArgumentException outside(String path) { return new IllegalArgumentException(path + " is outside the project folder."); }

    /** The claim of someone else that covers this path: the same file, a folder above it or, for a folder, a file inside it. */
    Claim blocking(String path, String owner) {
        String key = fold(canonical(path));
        for (Map.Entry<String, Claim> entry : claims.entrySet())
            if (!entry.getValue().owner.equals(owner) && (entry.getKey().equals(key) || entry.getKey().startsWith(key + "/") || key.startsWith(entry.getKey() + "/")))
                return entry.getValue();
        return null;
    }
    void take(String path, String owner, String taskId) {
        String name = canonical(path);
        claims.putIfAbsent(fold(name), new Claim(name, owner, taskId));
    }
    /** Remembers who was turned away, so they can be told when the file is free. */
    void refuse(Claim claim, String agent) { refused.computeIfAbsent(claim.path, key -> new LinkedHashSet<>()).add(agent); }
    void changed(String path, String owner, long now) {
        Claim claim = claims.get(fold(canonical(path)));
        if (claim != null && claim.owner.equals(owner)) claim.changedAt = now;
    }
    /** Gives back everything an agent held. The result names the teammates who were waiting for each file. */
    Map<String, Set<String>> release(String owner) {
        Map<String, Set<String>> waiting = new LinkedHashMap<>();
        claims.values().removeIf(claim -> {
            if (!claim.owner.equals(owner)) return false;
            Set<String> agents = refused.remove(claim.path);
            if (agents != null) waiting.put(claim.path, agents);
            return true;
        });
        return waiting;
    }
    void clear() { claims.clear(); refused.clear(); }
    List<Claim> all() { return List.copyOf(claims.values()); }
    List<String> of(String owner) {
        List<String> out = new ArrayList<>();
        for (Claim claim : claims.values()) if (claim.owner.equals(owner)) out.add(claim.path);
        return out;
    }
    JSONArray json() {
        JSONArray out = new JSONArray();
        for (Claim claim : claims.values()) out.put(obj("path", claim.path, "owner", claim.owner, "taskId", claim.taskId));
        return out;
    }
}
