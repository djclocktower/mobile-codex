package dev.mobilecodex.app;

import static org.junit.Assert.*;

import java.io.File;
import java.util.concurrent.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

/** An agent's shell command on the system this really runs on. */
public class DesktopCommandTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    @After public void stop() { timer.shutdownNow(); }

    @Test public void whatACommandLeavesInTheBackgroundEndsWithIt() throws Exception {
        String command = HostPrograms.WINDOWS ? "start /b cmd /c \"ping -n 11 127.0.0.1 >nul & echo late> late.txt\" & echo \"a b\" & exit 3" : "(sleep 10; touch late.txt) & echo '\"a b\"'; exit 3";
        CompletableFuture<JSONObject> result = new CompletableFuture<>(); long began = System.nanoTime();
        new HostCommand(new ProcessBuilder(DevTools.python().getPath(), new File("../app/src/main/assets/rooms/command-supervisor.py").getAbsolutePath()).directory(temporary.getRoot()), command, timer, text -> { },
            (value, error) -> { if (error == null) result.complete(value); else result.completeExceptionally(error); });
        JSONObject ended = result.get(30, TimeUnit.SECONDS);
        assertEquals(3, ended.getInt("exitCode")); assertEquals("\"a b\"", ended.getString("output").trim());
        assertTrue("It must not wait for the background", System.nanoTime() - began < 9_000_000_000L);
        Thread.sleep(11_000); assertFalse(new File(temporary.getRoot(), "late.txt").exists());
    }
}
