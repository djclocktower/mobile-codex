package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Texts.t;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

public final class WorkspacePath {
    private WorkspacePath() {}
    public static List<String> segments(String path) {
        if (path == null || path.isEmpty()) return List.of();
        if (path.startsWith("/") || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0)
            throw new IllegalArgumentException(t("Only relative paths inside the selected folder are allowed."));
        List<String> parts = Arrays.asList(path.split("/", -1));
        for (String part : parts) checkName(part);
        if (parts.size() > 64) throw new IllegalArgumentException(t("The folder path is too deep."));
        return parts;
    }
    public static void checkName(String name) {
        if (name == null || name.isBlank() || name.equals(".") || name.equals("..") ||
            name.contains("/") || name.contains("\\") || name.chars().anyMatch(c -> c < 32))
            throw new IllegalArgumentException(t("Enter a valid file or folder name."));
    }
    /** A name some file system takes for ".git": in any case, with ignored characters, as a stream or as a short name. */
    public static boolean git(String name) {
        return name.replaceAll("\\p{Cf}", "").replaceAll(":.*|[. ]+$", "").matches("(?i)\\.git|git~\\d+");
    }
    /** Where a path of an agent really leads, through links and "..", also when nothing is there yet. */
    public static Path target(Path root, String path) throws IOException {
        Path whole = root.toRealPath().resolve(path);
        for (int links = 0; links < 40; links++) {
            Path there = whole;
            while (!Files.exists(there, LinkOption.NOFOLLOW_LINKS)) if ((there = there.getParent()) == null) return whole.normalize();
            Path rest = there.relativize(whole);
            try { return there.toRealPath().resolve(rest).normalize(); }
            catch (NoSuchFileException dangling) {
                if (!Files.isSymbolicLink(there)) throw dangling;
                whole = there.resolveSibling(Files.readSymbolicLink(there)).resolve(rest);
            }
        }
        throw new IOException(t("Enter a valid file or folder name."));
    }
    public static String parent(String path) {
        segments(path);
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }
    public static String name(String path) {
        segments(path);
        return path.substring(path.lastIndexOf('/') + 1);
    }
    public static String hash(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder b = new StringBuilder();
            for (byte v : digest) b.append(String.format("%02x", v & 255));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static String hash(String text) { return hash(text.getBytes(StandardCharsets.UTF_8)); }
    public static void requireVersion(String expected, byte[] current) {
        if (expected == null || !expected.equals(hash(current)))
            throw new IllegalStateException(t("The file changed. Read it again before editing."));
    }
}
