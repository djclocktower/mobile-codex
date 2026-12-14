package dev.mobilecodex.app;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

/** Starts Mobile Codex on a PC: the engine, a server for this computer only, and a window onto it. */
public final class DesktopMain {
    private DesktopMain() {}
    /** A fixed port keeps the page's own saved settings, which browsers store per address. */
    static final int DEFAULT_PORT = 47600;
    private static final long CLOSE_GRACE_MS = 6_000;
    /** Held for the life of the process. */
    private static FileLock instance;

    public static void main(String[] arguments) throws Exception {
        File data = DesktopContext.defaultData();
        int port = DEFAULT_PORT; boolean portChosen = false, window = true, tab = false;
        for (int i = 0; i < arguments.length; i++) {
            String argument = arguments[i];
            switch (argument) {
                case "--help", "-h" -> { System.out.println(usage()); return; }
                case "--version" -> { System.out.println("Mobile Codex " + version()); return; }
                case "--no-window" -> window = false;
                case "--tab" -> tab = true;
                case "--port", "--data-dir" -> {
                    if (++i >= arguments.length) { System.err.println(argument + " needs a value.\n\n" + usage()); System.exit(2); }
                    if (argument.equals("--port")) {
                        try { port = Integer.parseInt(arguments[i]); } catch (NumberFormatException invalid) { port = -1; }
                        if (port < 0 || port > 65535) { System.err.println("--port must be a number from 0 to 65535."); System.exit(2); }
                        portChosen = true;
                    } else data = new File(arguments[i]).getAbsoluteFile();
                }
                default -> { System.err.println("Unknown option: " + argument + "\n\n" + usage()); System.exit(2); }
            }
        }
        if (!data.isDirectory() && !data.mkdirs()) { System.err.println("Unable to create the data folder: " + data); System.exit(1); }

        // One engine owns a data folder. A second launch opens the running one instead.
        File address = new File(data, "instance.url");
        FileChannel channel = FileChannel.open(new File(data, "instance.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        instance = channel.tryLock();
        if (instance == null) {
            String running = address.isFile() ? Files.readString(address.toPath(), StandardCharsets.UTF_8).strip() : "";
            if (running.isEmpty()) { System.err.println("Mobile Codex is already starting with this data folder."); System.exit(1); }
            System.out.println("Mobile Codex is already running: " + running);
            if (window) open(running, data, tab);
            return;
        }

        DesktopContext context = new DesktopContext(data);
        DesktopApp app = new DesktopApp(context, version());
        DesktopServer server;
        try { server = new DesktopServer(app, port); }
        catch (BindException busy) {
            if (portChosen) { System.err.println("Port " + port + " is in use. Choose another with --port."); System.exit(1); return; }
            // Another program holds the usual port; any free one works, at the cost of this run's page settings.
            server = new DesktopServer(app, 0);
        }
        server.start();
        String entry = server.entry();
        writePrivate(address, entry);
        DesktopServer running = server;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            address.delete();
            app.shutdown();
            try { app.engine().io.submit(() -> { }).get(3, TimeUnit.SECONDS); } catch (Exception ignored) { }
            running.stop();
            // A CLI started through a launcher script leaves grandchildren behind when only the script is ended.
            ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly);
        }, "desktop-shutdown"));
        System.out.println("Mobile Codex " + version() + " is running.");
        System.out.println("Open: " + entry);
        System.out.println("Data: " + data);
        if (!window) { new java.util.concurrent.CountDownLatch(1).await(); return; } // Serve until interrupted.
        open(entry, data, tab);

        // Closing the window ends the app, but never in the middle of a task: the engine
        // finishes its turn first, and launching again reopens the same running instance.
        boolean detached = false;
        while (true) {
            Thread.sleep(2_000);
            if (!server.everConnected() || server.openPages() > 0) { detached = false; continue; }
            if (server.idleMillis() < CLOSE_GRACE_MS) continue;
            if (!detached) { detached = true; app.pagesClosed(); }
            if (app.engine().canInstallUpdate()) System.exit(0);
        }
    }

    private static void open(String entry, File data, boolean tab) {
        if (!tab && Browser.window(entry, new File(data, "window")) != null) return;
        try { Browser.open(entry); }
        catch (IOException failed) { System.err.println("No browser could be started. Open the address above in a browser on this computer."); }
    }
    /** The address signs a browser in, so only this user may read the file. */
    private static void writePrivate(File file, String text) throws IOException {
        Files.deleteIfExists(file.toPath());
        try { Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException windows) { Files.createFile(file.toPath()); }
        Files.writeString(file.toPath(), text, StandardCharsets.UTF_8);
    }
    static String version() {
        try (InputStream in = DesktopMain.class.getResourceAsStream("/desktop/version.txt")) {
            return in == null ? "dev" : new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException unreadable) { return "dev"; }
    }
    private static String usage() {
        return """
            Mobile Codex for PC

            Usage: mobile-codex [options]

              --data-dir <folder>  Keep settings, sign-ins and chats in this folder.
              --port <number>      Serve the app on this local port (default %d; 0 picks a free one).
              --tab                Open in a tab of the default browser instead of an app window.
              --no-window          Do not open anything; print the address and keep serving.
              --version            Print the version.

            Environment:
              MOBILE_CODEX_HOME     Default data folder.
              %s      Path to the Codex CLI to run, if it is not on PATH.
              %s  Chromium-family browser used for the app window.
            """.formatted(DEFAULT_PORT, DevTools.CODEX_OVERRIDE, Browser.WINDOW_OVERRIDE).stripTrailing();
    }
}
