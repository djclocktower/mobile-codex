package dev.mobilecodex.app;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Starts the app as its launcher does, with a stand-in for the browser that writes down what it is started with. */
public class DesktopMainTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final List<Process> started = new ArrayList<>();
    private File data, tools, log;

    @Before public void prepare() throws Exception {
        assumeFalse("the stand-ins are shell scripts", HostPrograms.WINDOWS);
        data = new File(temporary.getRoot(), "my data"); tools = temporary.newFolder("tools"); log = new File(temporary.getRoot(), "browser.log");
        for (String name : new String[] {"window", "xdg-open", "open"}) {
            Path script = new File(tools, name).toPath();
            Files.writeString(script, "#!/bin/sh\n(echo " + name + "; for a in \"$@\"; do echo \"$a\"; done; echo .) >> \"" + log + "\"\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
    }
    @After public void stop() throws Exception { for (Process process : started) { process.destroy(); if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly(); } }

    private Process start(String output, String browser, String... options) throws IOException {
        List<String> command = new ArrayList<>(List.of(new File(System.getProperty("java.home"), "bin/java").getPath(), "-cp", System.getProperty("java.class.path"), DesktopMain.class.getName(), "--port", "0", "--data-dir", data.getPath()));
        command.addAll(List.of(options));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(new File(temporary.getRoot(), output));
        builder.environment().put("PATH", tools + File.pathSeparator + System.getenv("PATH")); builder.environment().put(Browser.WINDOW_OVERRIDE, browser);
        Process process = builder.start(); started.add(process); return process;
    }
    /** The nth time a browser was started: its name and arguments. */
    private List<String> browser(int nth) throws Exception {
        for (int i = 0; i < 300; i++, Thread.sleep(100)) {
            String[] starts = log.exists() ? Files.readString(log.toPath()).split("\n\\.\n") : new String[0];
            if (starts.length >= nth) return List.of(starts[nth - 1].split("\n"));
        }
        throw new AssertionError("No browser was started: " + output("first"));
    }
    private String output(String name) throws IOException { return Files.readString(new File(temporary.getRoot(), name).toPath()); }
    private static HttpURLConnection get(String address) throws IOException { return (HttpURLConnection) URI.create(address).toURL().openConnection(java.net.Proxy.NO_PROXY); }
    /** Follows the page the browser was given. It must be this user's alone, and the address in it must work once. */
    private void follow(String page) throws Exception {
        assertTrue(page, page.startsWith("file:///") && page.contains("my%20data"));
        Path file = Path.of(URI.create(page)); assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        Matcher link = Pattern.compile("location\\.replace\\(\"(http://127\\.0\\.0\\.1:\\d+/\\?code=[0-9a-f]{64})\"\\)").matcher(Files.readString(file)); assertTrue(link.find());
        HttpURLConnection signedIn = get(link.group(1)); assertEquals(200, signedIn.getResponseCode()); assertNotNull(signedIn.getHeaderField("Set-Cookie"));
        assertEquals(403, get(link.group(1)).getResponseCode());
    }
    private static void secretFree(String text) { assertFalse(text, text.contains("http://") || Pattern.compile("[0-9a-f]{64}").matcher(text).find()); }

    @Test public void theBrowserIsStartedWithoutTheAddress() throws Exception {
        start("first", new File(tools, "window").getPath());
        List<String> window = browser(1); assertEquals("window", window.get(0)); secretFree(String.join("\n", window));
        assertTrue(window.toString(), window.get(1).startsWith("--app=")); follow(window.get(1).substring(6));
        // Starting it again opens another window on the same app, or a tab.
        assertTrue(start("second", new File(tools, "window").getPath()).waitFor(30, TimeUnit.SECONDS)); follow(browser(2).get(1).substring(6));
        assertTrue(start("third", "", "--tab").waitFor(30, TimeUnit.SECONDS)); List<String> tab = browser(3); assertEquals(2, tab.size()); assertTrue(tab.get(0).endsWith("open")); follow(tab.get(1));
        for (String name : new String[] {"first", "second", "third"}) secretFree(output(name));
        assertTrue(start("fourth", "", "--no-window").waitFor(30, TimeUnit.SECONDS));
        Matcher address = Pattern.compile("already running: (http://\\S+)").matcher(output("fourth")); assertTrue(output("fourth"), address.find());
        for (int i = 0; i < 2; i++) assertEquals("whoever asked for the address can use it again", 200, get(address.group(1)).getResponseCode());
    }
    @Test public void aSnapBrowserGetsThePageWhereItCanReadIt() throws Exception {
        File home = temporary.newFolder("home"), page = new File(data, "open.html"), own = new File(home, "snap/firefox/common"); assertTrue(own.mkdirs());
        assertEquals(new File(own, "ensemble-open.html"), Browser.readable(page, "firefox_firefox.desktop", home));
        for (String other : new String[] {"firefox.desktop", "google-chrome.desktop", "chromium_chromium.desktop", "../x_y.desktop", ""}) assertEquals(other, page, Browser.readable(page, other, home));
    }
}
