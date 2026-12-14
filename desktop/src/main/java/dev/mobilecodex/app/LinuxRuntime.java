package dev.mobilecodex.app;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.util.Map;
import static dev.mobilecodex.app.core.Json.*;

/**
 * On a phone this is a downloaded Linux guest that Claude and Gemini run in. A PC already is
 * that environment, so it reports itself as installed whenever the programs the provider
 * runtime needs are present, and "Linux" commands are simply commands on this computer.
 */
public final class LinuxRuntime {
    private final DevTools devTools;
    public LinuxRuntime(Context context, DevTools devTools, Runnable onChanged) { this.devTools = devTools; }
    public JSONObject status() {
        String blocker = DevTools.providerBlocker();
        boolean ready = blocker.isEmpty();
        return obj("native", true, "separateAgents", false, "supported", !HostPrograms.WINDOWS, "installed", ready, "hasFiles", false, "enabled", ready,
            "voiceEnabled", false, "busy", false, "state", ready ? "ready" : HostPrograms.WINDOWS ? "unsupported" : "error",
            "downloadedBytes", 0, "totalBytes", 0, "downloadBytes", 0, "requiredFreeBytes", 0, "availableBytes", 0,
            "label", "This computer", "error", ready ? "" : blocker);
    }
    private static void requireReady() {
        String blocker = DevTools.providerBlocker();
        if (!blocker.isEmpty()) throw new IllegalStateException(blocker);
    }
    public void install(File codexHome, File aliases) { requireReady(); }
    public void repairAgents(File codexHome, File aliases) { throw new UnsupportedOperationException("Nothing to repair: Claude and Gemini run directly on this computer. Use Install / update CLI instead."); }
    public void cancel() { }
    public void setEnabled(boolean value) { if (value) requireReady(); }
    public boolean voiceEnabled() { return false; }
    public void setVoiceEnabled(boolean value) { if (value) throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public void remove() { throw new UnsupportedOperationException("There is no separate Linux environment to remove on a PC."); }
    /** A terminal line: the user's own shell in the project folder. */
    public ProcessBuilder command(String command, File cwd, File codexHome, File aliases) {
        ProcessBuilder builder = new ProcessBuilder(devTools.shell(command)).directory(cwd);
        devTools.configure(builder, codexHome, aliases);
        return builder;
    }
    public ProcessBuilder agentCommand(String command, File cwd, File codexHome, File aliases) { throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public void configureEnvironment(Map<String, String> environment) { }
    public void stop() { }
}
