package dev.mobilecodex.app;

import org.json.JSONObject;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

public class HostCommandTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final List<String> output = new CopyOnWriteArrayList<>();
    private final CompletableFuture<JSONObject> result = new CompletableFuture<>();
    @After public void stop() { timer.shutdownNow(); }
    private HostCommand run(String command) throws Exception {
        return new HostCommand(new ProcessBuilder("python3", new File("src/main/assets/rooms/command-supervisor.py").getAbsolutePath()).directory(temp.getRoot()), command, timer, output::add,
            (value, error) -> { if (error == null) result.complete(value); else result.completeExceptionally(error); });
    }
    @Test public void outputArrivesWhileTheCommandRuns() throws Exception {
        run("echo one; sleep 0.6; echo two >&2; exit 4");
        for (int i = 0; output.isEmpty() && i < 100; i++) Thread.sleep(20);
        assertEquals("one\n", output.get(0)); assertFalse(result.isDone());
        assertEquals(4, result.get(10, TimeUnit.SECONDS).getInt("exitCode")); assertEquals("one\ntwo\n", result.get().getString("output")); assertEquals("one\ntwo\n", String.join("", output));
    }
    @Test public void stoppingEndsEverythingItStarted() throws Exception {
        HostCommand command = run("(sleep 1.5; touch late) & echo ready; sleep 30");
        for (int i = 0; output.isEmpty() && i < 200; i++) Thread.sleep(20);
        long began = System.nanoTime(); command.stop(); command.await(10);
        assertTrue(result.get(5, TimeUnit.SECONDS).getInt("exitCode") != 0); assertTrue(System.nanoTime() - began < 3_000_000_000L);
        Thread.sleep(1700); assertFalse(new File(temp.getRoot(), "late").exists());
    }
    @Test public void aProgramThatBreaksAwayHoldsNobodyUp() throws Exception {
        long began = System.nanoTime(); run("setsid sh -c 'touch away; sleep 20' & while [ ! -e away ]; do sleep 0.05; done; echo started");
        JSONObject ended = result.get(10, TimeUnit.SECONDS); assertEquals(0, ended.getInt("exitCode")); assertEquals("started\n", ended.getString("output")); assertTrue(System.nanoTime() - began < 8_000_000_000L);
    }
    @Test public void aFloodOfOutputKeepsItsEnd() throws Exception {
        run("i=0; while [ $i -lt 40000 ]; do echo \"line $i\"; i=$((i+1)); done");
        String text = result.get(30, TimeUnit.SECONDS).getString("output");
        assertTrue(text.startsWith("[The beginning is left out.]")); assertTrue(text.endsWith("line 39999\n")); assertTrue(text.length() < 70_000); assertTrue("sent in few pieces: " + output.size(), output.size() < 400);
    }
}
