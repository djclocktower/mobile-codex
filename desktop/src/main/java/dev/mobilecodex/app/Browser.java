package dev.mobilecodex.app;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Opens links in the user's browser, and the app itself in a chromeless browser window. */
final class Browser {
    private Browser() {}
    /** Set to a Chromium-family executable to choose the browser that draws the app window. */
    static final String WINDOW_OVERRIDE = "ENSEMBLE_BROWSER";

    /** The address is passed as one argument to the platform's URL opener; no shell parses it. */
    static void open(String address) throws IOException {
        List<String> command = HostPrograms.WINDOWS ? List.of("rundll32", "url.dll,FileProtocolHandler", address)
            : HostPrograms.MAC ? List.of("open", address) : List.of("xdg-open", address);
        start(command);
    }
    /** A page that goes on to an address at once. */
    static String leadTo(String address) {
        return "<!doctype html><meta charset=\"utf-8\"><meta name=\"color-scheme\" content=\"light dark\"><meta name=\"referrer\" content=\"no-referrer\"><title>Ensemble</title><script>location.replace(\"" + address + "\");</script>";
    }
    /** Where the default browser can read a page of ours. One installed as a snap, as on Ubuntu, sees no hidden folders, only its own. */
    static File readable(File page) {
        if (HostPrograms.WINDOWS || HostPrograms.MAC) return page;
        try {
            Process asked = new ProcessBuilder("xdg-settings", "get", "default-web-browser").redirectError(ProcessBuilder.Redirect.DISCARD).start();
            asked.getOutputStream().close();
            if (!asked.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { asked.destroyForcibly(); return page; }
            return readable(page, new String(asked.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip(), new File(System.getProperty("user.home")));
        } catch (IOException | InterruptedException unknown) { return page; }
    }
    static File readable(File page, String browser, File home) {
        java.util.regex.Matcher snap = java.util.regex.Pattern.compile("([a-z0-9-]+)_[A-Za-z0-9._-]+\\.desktop").matcher(browser);
        File own = snap.matches() ? new File(home, "snap/" + snap.group(1) + "/common") : null;
        return own != null && own.isDirectory() ? new File(own, "ensemble-open.html") : page;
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
