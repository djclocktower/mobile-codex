package dev.mobilecodex.app;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.util.Map;
import static dev.mobilecodex.app.core.Json.*;

/** The optional Linux guest exists to give a phone a desktop userland. A PC already has one. */
public final class LinuxRuntime {
    public LinuxRuntime(Context context, DevTools devTools, Runnable onChanged) { }
    public JSONObject status() {
        return obj("supported", false, "installed", false, "hasFiles", false, "enabled", false, "voiceEnabled", false, "busy", false,
            "state", "unsupported", "downloadedBytes", 0, "totalBytes", 0, "downloadBytes", 0, "requiredFreeBytes", 0, "availableBytes", 0,
            "label", "Linux", "error", "");
    }
    public void install(File codexHome, File aliases) { throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public void cancel() { }
    public void setEnabled(boolean value) { if (value) throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public boolean voiceEnabled() { return false; }
    public void setVoiceEnabled(boolean value) { if (value) throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public void remove() { }
    public ProcessBuilder command(String command, File cwd, File codexHome, File aliases) { throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public void repairAgents(File codexHome, File aliases) { throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public ProcessBuilder agentCommand(String command, File cwd, File codexHome, File aliases) { throw new UnsupportedOperationException(DesktopText.unavailable()); }
    public void configureEnvironment(Map<String, String> environment) { }
    public void stop() { }
}
