package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** One shell command an agent runs in the project: its output arrives while it runs, and it never outlives its turn. */
final class HostCommand {
    static final int TIME_LIMIT = 600;
    private static final int KEPT = 64 * 1024, LAST_WORDS = 2000;
    private final Process process;
    private final OutputStream input;
    private final StringBuilder unsent = new StringBuilder(), all = new StringBuilder();
    private boolean scheduled, cut, over;

    /** @param builder runs the supervisor, which ends the command together with everything it started */
    HostCommand(ProcessBuilder builder, String command, ScheduledExecutorService timer, Consumer<String> output, Engine.Reply done) throws IOException {
        process = builder.redirectErrorStream(true).start();
        input = process.getOutputStream();
        input.write((obj("command", command, "timeout", TIME_LIMIT, "watch", true) + "\n").getBytes(StandardCharsets.UTF_8)); input.flush();
        Thread reader = daemon(() -> {
            try (Reader in = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                char[] block = new char[4096];
                for (int n; (n = in.read(block)) != -1;) add(new String(block, 0, n), timer, output);
            } catch (IOException gone) { /* What came before it counts. */ }
        });
        daemon(() -> {
            try {
                int code = process.waitFor(); stop();
                // A program that broke away can keep the output open for as long as it runs. Nobody waits for that.
                reader.join(LAST_WORDS);
                synchronized (this) { over = true; }
                send(output);
                done.complete(result(code), null);
            } catch (Exception error) { stop(); done.complete(null, error); }
        });
    }
    private static Thread daemon(Runnable work) { Thread thread = new Thread(work, "agent-command"); thread.setDaemon(true); thread.start(); return thread; }
    /** The supervisor ends the command as soon as its input closes. */
    void stop() { try { input.close(); } catch (IOException gone) { process.destroy(); } }
    void await(long seconds) throws InterruptedException { process.waitFor(seconds, TimeUnit.SECONDS); }

    private synchronized void add(String text, ScheduledExecutorService timer, Consumer<String> output) {
        if (over) return;
        unsent.append(text); all.append(text);
        if (all.length() > KEPT * 2) { all.delete(0, all.length() - KEPT); cut = true; }
        if (unsent.length() > KEPT) unsent.delete(0, unsent.length() - KEPT);
        // A command that prints a lot must not flood the app.
        if (!scheduled) { scheduled = true; timer.schedule(() -> send(output), 60, TimeUnit.MILLISECONDS); }
    }
    private synchronized void send(Consumer<String> output) {
        scheduled = false;
        if (unsent.length() == 0) return;
        output.accept(unsent.toString()); unsent.setLength(0);
    }
    private synchronized JSONObject result(int code) {
        String text = all.length() > KEPT || cut ? "[The beginning is left out.]\n" + all.substring(Math.max(0, all.length() - KEPT)) : all.toString();
        return obj("exitCode", code, "output", code == 124 ? text + "\n[Stopped after " + TIME_LIMIT / 60 + " minutes.]" : text);
    }
}
