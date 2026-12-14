package dev.mobilecodex.app;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Opens links in the user's browser, and the app itself in a chromeless browser window. */
final class Browser {
    private Browser() {}
    /** Set to a Chromium-family executable to choose the browser that draws the app window. */
    static final String WINDOW_OVERRIDE = "MOBILE_CODEX_BROWSER";

    /** The address is passed as one argument to the platform's URL opener; no shell parses it. */
    static void open(String address) throws IOException {
        List<String> command = HostPrograms.WINDOWS ? List.of("rundll32", "url.dll,FileProtocolHandler", address)
            : HostPrograms.MAC ? List.of("open", address) : List.of("xdg-open", address);
        start(command);
    }
    /** An app-style window with no tabs or address bar, or null when no Chromium-family browser is installed. */
    static Process window(String address, File profile) {
        File browser = chromium();
        if (browser == null) return null;
        try {
            return start(List.of(browser.getAbsolutePath(), "--app=" + address, "--user-data-dir=" + profile.getAbsolutePath(),
                "--no-first-run", "--no-default-browser-check", "--window-size=1240,860"));
        } catch (IOException failed) { return null; }
    }
    private static Process start(List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        process.getOutputStream().close();
        return process;
    }
    static File chromium() {
        String chosen = System.getenv(WINDOW_OVERRIDE);
        if (chosen != null && !chosen.isBlank()) { File file = new File(chosen); return file.isFile() ? file : null; }
        List<File> candidates = new ArrayList<>();
        if (HostPrograms.WINDOWS) {
            for (String root : new String[]{System.getenv("ProgramFiles(x86)"), System.getenv("ProgramFiles"), System.getenv("LOCALAPPDATA")}) {
                if (root == null || root.isBlank()) continue;
                candidates.add(new File(root, "Microsoft\\Edge\\Application\\msedge.exe"));
                candidates.add(new File(root, "Google\\Chrome\\Application\\chrome.exe"));
                candidates.add(new File(root, "BraveSoftware\\Brave-Browser\\Application\\brave.exe"));
                candidates.add(new File(root, "Chromium\\Application\\chrome.exe"));
            }
        } else if (HostPrograms.MAC) {
            for (String root : new String[]{"/Applications", System.getProperty("user.home") + "/Applications"}) {
                candidates.add(new File(root, "Google Chrome.app/Contents/MacOS/Google Chrome"));
                candidates.add(new File(root, "Microsoft Edge.app/Contents/MacOS/Microsoft Edge"));
                candidates.add(new File(root, "Brave Browser.app/Contents/MacOS/Brave Browser"));
                candidates.add(new File(root, "Chromium.app/Contents/MacOS/Chromium"));
            }
        } else {
            for (String name : new String[]{"google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "microsoft-edge", "microsoft-edge-stable", "brave-browser"}) {
                File found = HostPrograms.find(name);
                if (found != null) candidates.add(found);
            }
        }
        for (File candidate : candidates) if (candidate.isFile()) return candidate;
        return null;
    }
}
