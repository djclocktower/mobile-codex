package dev.mobilecodex.app;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static dev.mobilecodex.app.core.Json.*;

/**
 * PC stand-in for the APK's bundled toolchain. Nothing is bundled: Codex, Git and the
 * shell are the ones installed on this computer, run with the user's own environment.
 */
final class DevTools {
    /** Set to an executable to use a specific Codex CLI instead of the one on PATH. */
    static final String CODEX_OVERRIDE = "MOBILE_CODEX_CLI";
    private final Context context;
    private JSONArray tools;

    DevTools(Context context) { this.context = context; }

    synchronized JSONObject status() {
        return obj("bundled", false, "prepared", tools != null, "tools", tools == null ? new JSONArray() : tools, "error", "");
    }
    synchronized File prepare() { return context.getFilesDir(); }

    File codexBinary() throws IOException {
        String chosen = System.getenv(CODEX_OVERRIDE);
        if (chosen != null && !chosen.isBlank()) {
            File file = new File(chosen);
            if (!file.isFile()) throw new IOException(DesktopText.pick("지정한 Codex CLI를 찾을 수 없습니다: ", "The configured Codex CLI was not found: ") + chosen);
            return file;
        }
        File found = HostPrograms.find("codex");
        if (found == null) throw new IOException(DesktopText.pick(
            "이 컴퓨터에서 Codex CLI를 찾지 못했습니다. `npm install -g @openai/codex`로 설치한 뒤 다시 시작해 주세요.",
            "Codex CLI was not found on this computer. Install it with `npm install -g @openai/codex`, then start again."));
        return found;
    }
    File aliases() throws IOException {
        File bin = new File(context.getFilesDir(), "runtime-bin");
        if (!bin.isDirectory() && !bin.mkdirs()) throw new IOException("Unable to create " + bin);
        return bin;
    }
    File git() throws IOException {
        File found = HostPrograms.find("git");
        if (found == null) throw new IOException(DesktopText.pick("Git을 찾지 못했습니다. Git을 설치한 뒤 다시 시도해 주세요.", "Git was not found. Install Git and try again."));
        return found;
    }
    List<String> shell(String command) {
        if (HostPrograms.WINDOWS) {
            String shell = System.getenv("ComSpec");
            return List.of(shell == null || shell.isBlank() ? "cmd.exe" : shell, "/d", "/s", "/c", command);
        }
        String shell = System.getenv("SHELL");
        return List.of(shell == null || shell.isBlank() || !new File(shell).canExecute() ? "/bin/sh" : shell, "-c", command);
    }
    /** The PTY helper needs Unix terminals; without Python, or on Windows, the command runs on plain pipes. */
    void attachTerminal(ProcessBuilder builder, File helper) {
        if (HostPrograms.WINDOWS) return;
        File python = HostPrograms.find("python3");
        if (python == null) return;
        List<String> argv = new ArrayList<>(List.of(python.getAbsolutePath(), helper.getAbsolutePath()));
        argv.addAll(builder.command()); builder.command(argv);
    }
    /** Children keep the user's environment; only Codex's home is the app's own. */
    void configure(ProcessBuilder builder, File codexHome, File aliases) {
        Map<String, String> env = builder.environment();
        env.put("CODEX_HOME", codexHome.getAbsolutePath());
        // GUI launches often start with a shorter PATH than a terminal has.
        String key = HostPrograms.WINDOWS ? HostPrograms.pathKey(env) : "PATH";
        StringBuilder path = new StringBuilder();
        for (File directory : HostPrograms.searchPath(env)) if (directory.isDirectory()) { if (path.length() > 0) path.append(File.pathSeparator); path.append(directory.getAbsolutePath()); }
        env.put(key, path.toString());
        File python = HostPrograms.find("python3", env);
        if (python == null && HostPrograms.WINDOWS) python = HostPrograms.find("python", env);
        if (python != null) env.put("MC_PYTHON", python.getAbsolutePath());
        File node = HostPrograms.find("node", env);
        if (node != null) env.put("MC_NODE", node.getAbsolutePath());
    }
    JSONObject check(File codexHome, File aliases) {
        JSONArray checks = new JSONArray(), found = new JSONArray(); boolean ok = true;
        String[][] commands = {{"Codex", "codex", "--version"}, {"Git", "git", "--version"}, {"Node.js", "node", "--version"}, {"Python", HostPrograms.WINDOWS ? "python" : "python3", "--version"}};
        for (String[] command : commands) {
            File program = null;
            try { program = command[1].equals("codex") ? codexBinary() : HostPrograms.find(command[1]); } catch (IOException missing) { }
            JSONObject result;
            if (program == null) result = obj("name", command[0], "ok", false, "output", DesktopText.pick("설치되어 있지 않습니다.", "Not installed."));
            else {
                ProcessBuilder builder = new ProcessBuilder(program.getAbsolutePath(), command[2]).directory(context.getCacheDir()).redirectErrorStream(true);
                configure(builder, codexHome, aliases);
                result = probe(command[0], builder);
                if (result.optBoolean("ok")) found.put(obj("name", command[0], "version", result.optString("output").lines().filter(line -> !line.isBlank()).reduce((first, last) -> last).orElse("")));
            }
            checks.put(result);
            // Only Codex and Git are required; the others extend what Codex can run.
            if (command[1].equals("codex") || command[1].equals("git")) ok &= result.optBoolean("ok");
        }
        synchronized (this) { tools = found; }
        return obj("ok", ok, "checks", checks);
    }
    static JSONObject probe(String name, ProcessBuilder builder) {
        Process process = null;
        try {
            process = builder.start(); process.getOutputStream().close();
            Process child = process; ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = child.getInputStream()) {
                    byte[] block = new byte[2048]; int n;
                    while ((n = in.read(block)) != -1) synchronized (bytes) { if (bytes.size() < 16384) bytes.write(block, 0, Math.min(n, 16384 - bytes.size())); }
                } catch (IOException ignored) {}
            }, "devtools-check"); reader.setDaemon(true); reader.start();
            boolean ended = process.waitFor(15, TimeUnit.SECONDS);
            if (!ended) process.destroyForcibly();
            reader.join(1000);
            String output; synchronized (bytes) { output = new String(bytes.toByteArray(), StandardCharsets.UTF_8); }
            return obj("name", name, "ok", ended && process.exitValue() == 0, "output", output.strip());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return obj("name", name, "ok", false, "output", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally { if (process != null && process.isAlive()) process.destroyForcibly(); }
    }
}
