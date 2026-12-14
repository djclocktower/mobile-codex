package dev.mobilecodex.app;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Finds programs: first the ones shipped inside the app, then the ones installed on this computer. */
final class HostPrograms {
    private HostPrograms() {}
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");

    /** The folder of programs shipped with the app, or null when it runs as a bare jar. */
    static File bundled() {
        String chosen = System.getProperty("ensemble.tools");
        if (chosen != null && !chosen.isBlank()) { File folder = new File(chosen); return folder.isDirectory() ? folder : null; }
        try {
            File jar = new File(HostPrograms.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File beside = new File(jar.getParentFile(), "tools");
            return jar.isFile() && beside.isDirectory() ? beside : null;
        } catch (Exception unknown) { return null; }
    }
    /** Folders of the shipped programs, in the order they belong on PATH. */
    static List<File> bundledPath() {
        List<File> folders = new ArrayList<>();
        File tools = bundled();
        if (tools == null) return folders;
        for (String entry : WINDOWS ? new String[]{"node", "python", "git/cmd", "codex/bin", "codex/codex-path"} : new String[]{"node/bin", "codex/bin", "codex/codex-path"}) {
            File folder = new File(tools, entry);
            if (folder.isDirectory()) folders.add(folder);
        }
        return folders;
    }
    /** Git for Windows' bash, which Claude Code uses on Windows. Never WSL's bash.exe, which is a different thing. */
    static File gitBash() {
        if (!WINDOWS) return null;
        List<File> candidates = new ArrayList<>();
        File tools = bundled();
        if (tools != null) { candidates.add(new File(tools, "git/bin/bash.exe")); candidates.add(new File(tools, "git/usr/bin/bash.exe")); }
        for (String root : new String[]{System.getenv("ProgramFiles"), System.getenv("LOCALAPPDATA") == null ? null : System.getenv("LOCALAPPDATA") + "\\Programs"})
            if (root != null) candidates.add(new File(root, "Git\\bin\\bash.exe"));
        for (File candidate : candidates) if (candidate.isFile()) return candidate;
        return null;
    }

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
        Set<File> directories = new LinkedHashSet<>(bundledPath());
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
