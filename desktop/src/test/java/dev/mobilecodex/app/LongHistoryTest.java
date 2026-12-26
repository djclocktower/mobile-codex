package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.*;
import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

/** 40 MB of chats in the 256 MB that a phone gives an app: taking them over, starting, asking for the state and opening every chat. */
public class LongHistoryTest {
    private static final int CHATS = 400;
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test(timeout = 90_000) public void fortyMegabytesOfChatsStartFastInASmallHeap() throws Exception {
        File data = temporary.newFolder("data"), old = new File(temporary.newFolder("data", "files"), "sessions.json"); write(old); long size = old.length(); assertTrue(size + " bytes", size > 40_000_000);
        run(data, "take over"); long state = run(data, "start");
        assertTrue("Starting and asking for the state took " + state + " ms", state < 3000);
        assertEquals("the old file stays", size, old.length());
    }
    private long run(File data, String step) throws Exception {
        Process process = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-Xmx256m", "-cp", System.getProperty("java.class.path"), LongHistoryTest.class.getName(), data.getPath(), step).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); assertEquals(output, 0, process.waitFor());
        String[] words = output.trim().split("\\s+"); return Long.parseLong(words[words.length - 1]);
    }
    /** Written piece by piece, so that this test itself needs little memory. */
    private static void write(File file) throws Exception {
        StringBuilder words = new StringBuilder(); while (words.length() < 2000) words.append("Some words about \"C:\\\\work\" and Größe {[ ").append(words.length()).append('\n');
        try (Writer out = Files.newBufferedWriter(file.toPath())) {
            for (int chat = 0; chat < CHATS; chat++) {
                JSONArray messages = new JSONArray();
                // Most chats are short, one is very long.
                for (int i = 0; i < (chat == 7 ? 4000 : 38); i++) messages.put(obj("id", "m" + i, "role", i % 2 == 0 ? "user" : "assistant", "status", "complete", "text", words.toString(), "createdAt", i));
                out.write((chat == 0 ? "[" : ",") + obj("id", "local-" + chat, "sessionVersion", 2, "codexThreadId", "", "title", "Chat " + chat, "workspaceKey", "", "updatedAt", chat, "messages", messages));
            }
            out.write("]");
        }
    }
    private static JSONObject call(Engine engine, String action, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.handle(action, args, (value, error) -> { if (error == null) result.complete(value); else result.completeExceptionally(error); });
        return result.get(80, TimeUnit.SECONDS);
    }
    public static void main(String[] args) {
        try { measure(args[0], args[1]); System.exit(0); } catch (Throwable error) { error.printStackTrace(); System.exit(1); }
    }
    private static void measure(String data, String step) throws Exception {
        long began = System.nanoTime(); Engine engine = new Engine(new DesktopContext(new File(data)), "pc", "test");
        JSONArray threads = call(engine, "state", obj()).getJSONArray("threads"); long took = (System.nanoTime() - began) / 1_000_000;
        if (threads.length() != CHATS || !threads.getJSONObject(0).getString("title").equals("Chat 399")) throw new AssertionError(threads.length());
        for (int chat = 0; chat < CHATS; chat++) {
            call(engine, "chat.open", obj("id", "local-" + chat)); JSONObject open = call(engine, "state", obj()).getJSONObject("thread");
            if (!open.getString("id").equals("local-" + chat) || open.getJSONArray("messages").length() == 0) throw new AssertionError(chat);
        }
        System.out.println(step + " " + took);
    }
}
