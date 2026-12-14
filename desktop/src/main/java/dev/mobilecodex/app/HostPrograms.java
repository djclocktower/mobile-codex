package dev.mobilecodex.app;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Finds programs installed on this computer. A PC brings its own Codex, Git and shell. */
final class HostPrograms {
    private HostPrograms() {}
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");

    /** The first match on PATH, then in the places package managers install to when a GUI launch has a short PATH. */
    static File find(String name) { return find(name, System.getenv()); }
    static File find(String name, Map<String, String> environment) {
        for (File directory : searchPath(environment)) {
            File match = in(directory, name, environment);
            if (match != null) return match;
        }
        return null;
    }
    static File in(File directory, String name, Map<String, String> environment) {
        if (!WINDOWS) {
            File candidate = new File(directory, name);
            return candidate.isFile() && candidate.canExecute() ? candidate : null;
        }
        String extensions = environment.getOrDefault("PATHEXT", ".COM;.EXE;.BAT;.CMD");
        for (String extension : extensions.split(";")) {
            // PowerShell and script-host shims cannot be started as a process.
            if (extension.isBlank() || !Set.of(".com", ".exe", ".bat", ".cmd").contains(extension.toLowerCase(java.util.Locale.ROOT))) continue;
            File candidate = new File(directory, name + extension.toLowerCase(java.util.Locale.ROOT));
            if (candidate.isFile()) return candidate;
        }
        return null;
    }
    static List<File> searchPath(Map<String, String> environment) {
        Set<File> directories = new LinkedHashSet<>();
        String path = environment.get(WINDOWS ? pathKey(environment) : "PATH");
        if (path != null) for (String entry : path.split(File.pathSeparator)) if (!entry.isBlank()) directories.add(new File(entry));
        String home = System.getProperty("user.home", "");
        if (WINDOWS) {
            String roaming = environment.get("APPDATA"), local = environment.get("LOCALAPPDATA"), programs = environment.get("ProgramFiles");
            if (roaming != null) directories.add(new File(roaming, "npm"));
            if (local != null) { directories.add(new File(local, "Programs\\Git\\cmd")); directories.add(new File(local, "Microsoft\\WinGet\\Links")); }
            if (programs != null) { directories.add(new File(programs, "Git\\cmd")); directories.add(new File(programs, "nodejs")); }
        } else {
            for (String entry : new String[]{"/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin", home + "/.local/bin", home + "/.npm-global/bin", home + "/.volta/bin", home + "/.bun/bin"})
                directories.add(new File(entry));
        }
        return new ArrayList<>(directories);
    }
    /** Windows environment names are case-insensitive, but a Java map of them is not. */
    static String pathKey(Map<String, String> environment) {
        for (String key : environment.keySet()) if (key.equalsIgnoreCase("PATH")) return key;
        return "Path";
    }
}
