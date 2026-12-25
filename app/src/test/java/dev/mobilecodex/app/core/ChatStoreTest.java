package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class ChatStoreTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final List<String> synced = new ArrayList<>();
    private int failAt;
    private File folder() { return new File(temporary.getRoot(), "chats"); }
    private Path old() { return temporary.getRoot().toPath().resolve("sessions.json"); }
    private Path file(String name) { return folder().toPath().resolve("chat-" + name); }
    private String[] names(String end) { return folder().list((at, name) -> name.endsWith(end)); }
    private ChatStore create() {
        return new ChatStore(folder(), old().toFile(), chat -> { put(chat, "upgraded", true); return chat; }, chat -> obj("id", chat.optString("id"), "title", chat.optString("title"), "updatedAt", chat.optLong("updatedAt"), "deletionPending", chat.optBoolean("deletionPending"))) {
            private int steps;
            private void step() throws IOException { if (++steps == failAt) throw new IOException("ENOSPC"); }
            @Override protected void writeSynced(Path path, byte[] bytes) throws IOException { step(); synced.add(path.getFileName().toString().replaceAll("[-.]json.*", "")); super.writeSynced(path, bytes); }
            @Override protected void replace(Path from, Path to) throws IOException { step(); super.replace(from, to); }
        };
    }
    private ChatStore start() throws IOException { failAt = 0; ChatStore store = create(); store.open(); synced.clear(); return store; }
    private static JSONObject chat(String id, String text) { return obj("id", id, "title", "Chat " + id, "messages", array(obj("id", "m", "text", text))); }
    private static String text(ChatStore store, String id) throws Exception { return store.get(id).getJSONArray("messages").getJSONObject(0).getString("text"); }
    private static void say(ChatStore store, String id, String text) throws Exception { store.get(id).getJSONArray("messages").getJSONObject(0).put("text", text); }
    private static List<String> ids(ChatStore store) { List<String> out = new ArrayList<>(); for (JSONObject row : store.rows()) out.add(row.optString("id")); return out; }
    private ChatStore three() throws Exception { ChatStore store = start(); for (String id : List.of("a", "b", "c")) store.add(chat(id, "1")); store.saveAll(); return start(); }
    /** The copy that earlier versions kept beside their one file. */
    private void oldCopy(String chats) throws Exception {
        StringBuilder sum = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(chats.getBytes(StandardCharsets.UTF_8))) sum.append(String.format("%02x", b & 255));
        Utf8Files.write(old().resolveSibling("sessions.json.last-good"), obj("sha256", sum.toString(), "sessions", chats).toString());
    }

    @Test public void theFirstStartIsEmptyAndWritable() throws Exception {
        ChatStore store = start(); assertNull(store.recovery()); assertFalse(store.blocked()); assertTrue(store.rows().isEmpty());
        store.add(chat("a", "1")); store.saveAll(); assertEquals("1", text(start(), "a"));
    }
    @Test public void onlyAChangedChatIsWrittenAndOnlyThoseInUseAreRead() throws Exception {
        ChatStore store = three(); assertEquals(List.of("a", "b", "c"), ids(store)); assertTrue("the list needs no chat", store.loaded().isEmpty());
        store.get("a"); say(store, "b", "2"); store.saveAll(); assertEquals(List.of("chat-b"), synced);
        store.saveAll(); assertEquals(1, synced.size());
        say(store, "a", "2"); store.release(chat -> chat.optString("id").equals("b")); assertEquals("what was not saved yet is saved first", List.of("chat-b", "chat-a"), synced);
        assertNull(store.loaded("a")); assertNotNull(store.loaded("b")); assertEquals("2", text(start(), "a")); assertEquals("2", text(start(), "b")); assertNull(start().get("unknown"));
    }
    @Test public void oneDamagedChatNeitherLocksNorLosesTheOthers() throws Exception {
        ChatStore store = three(); say(store, "b", "2"); store.saveAll(); byte[] broken = "{\"id\":\"b\",\"mess".getBytes(StandardCharsets.UTF_8); Files.write(file("b.json"), broken);
        store = start(); assertEquals(List.of("a", "c"), ids(store)); assertFalse(store.blocked()); assertTrue(store.damaged("b")); assertNull(store.get("b"));
        JSONObject recovery = store.recovery(); assertEquals(1, recovery.getInt("chats")); assertEquals("[\"Chat b\"]", recovery.getJSONArray("damaged").toString());
        say(store, "a", "3"); store.saveAll(); assertEquals("3", text(start(), "a")); assertArrayEquals("nothing is replaced unasked", broken, Files.readAllBytes(file("b.json")));
        ChatStore unasked = store; assertThrows(IOException.class, () -> unasked.recover("0".repeat(64)));
        store.recover(recovery.getString("copy")); assertNull(store.recovery()); assertEquals("1", text(store, "b")); assertEquals(3, start().rows().size()); assertNull(start().recovery());
        String[] kept = folder().list((at, name) -> name.startsWith("chat-b.damaged-")); assertEquals(1, kept.length); assertArrayEquals(broken, Files.readAllBytes(folder().toPath().resolve(kept[0])));
        assertThrows("nothing to recover", IOException.class, () -> unasked.recover(recovery.getString("copy")));
    }
    @Test public void damageThatShowsOnlyWhenTheChatIsReadIsToldThen() throws Exception {
        ChatStore store = three(); long time = Files.getLastModifiedTime(file("b.json")).toMillis(); byte[] bytes = Files.readAllBytes(file("b.json")); Arrays.fill(bytes, (byte) 0);
        Files.write(file("b.json"), bytes); Files.setLastModifiedTime(file("b.json"), java.nio.file.attribute.FileTime.fromMillis(time));
        store = start(); assertNull(store.recovery()); assertNull(store.get("b")); assertEquals(0, store.recovery().getInt("chats")); assertEquals(List.of("a", "c"), ids(store));
        // Without a good copy the chat leaves the list, for good.
        store.recover(store.recovery().getString("copy")); assertNull(start().recovery()); assertEquals(List.of("a", "c"), ids(start())); assertEquals(1, folder().list((at, name) -> name.startsWith("chat-b")).length);
    }
    @Test public void aFailedSaveLeavesTheChatAsItWas() throws Exception {
        for (int step = 1; step <= 4; step++) {
            three(); failAt = step; ChatStore store = create(); store.open(); say(store, "a", "new"); say(store, "b", "new");
            boolean failed = false; try { store.saveAll(); } catch (IOException told) { failed = true; }
            assertEquals("step " + step, step <= 4, failed); assertEquals(0, names(".tmp").length);
            ChatStore after = start(); assertNull(after.recovery()); assertEquals(List.of("a", "b", "c"), ids(after)); String a = text(after, "a"), b = text(after, "b"); assertTrue(a + b, Set.of("1", "new").contains(a) && b.equals("new"));
            store.saveAll(); assertEquals("tried again", "new", text(start(), "a")); for (File file : folder().listFiles()) file.delete();
        }
    }
    @Test public void whatBrokeOnTheDiskNeverReplacesTheGoodCopy() throws Exception {
        ChatStore store = three(); say(store, "a", "2"); store.saveAll(); byte[] good = Files.readAllBytes(file("a.last-good"));
        Files.write(file("a.json"), new byte[3]); say(store, "a", "3"); store.saveAll(); assertArrayEquals(good, Files.readAllBytes(file("a.last-good"))); assertEquals("3", text(start(), "a"));
    }
    @Test public void theIndexIsMadeAgainWheneverItDoesNotFitTheFiles() throws Exception {
        three(); Path index = folder().toPath().resolve("index.json"); byte[] before = Files.readAllBytes(index);
        for (String broken : new String[]{null, "", "{\"version\":1,\"chats\":[3]}", "{\"version\":99,\"chats\":[]}"}) {
            if (broken == null) Files.delete(index); else Utf8Files.write(index, broken);
            assertEquals(Set.of("a", "b", "c"), new HashSet<>(ids(start())));
        }
        // The app ended after the chat was written and before the index was.
        ChatStore store = start(); store.get("a").put("title", "Renamed"); store.add(chat("d", "1")); store.saveAll(); Files.write(index, before);
        store = start(); assertEquals("Renamed", store.rows().stream().filter(row -> row.optString("id").equals("a")).findFirst().orElseThrow().optString("title")); assertTrue(ids(store).contains("d"));
        // Or between putting the last version aside and the new one in its place.
        Files.move(file("a.json"), file("a.last-good"), StandardCopyOption.REPLACE_EXISTING); store = start(); assertNull(store.recovery()); assertEquals("Renamed", store.get("a").getString("title"));
    }
    @Test public void aDeletedChatLeavesNothingBehind() throws Exception {
        ChatStore store = three(); store.get("a").put("deletionPending", true); store.saveAll(); byte[] marked = Files.readAllBytes(file("a.json")); store.remove("a");
        assertEquals(List.of("b", "c"), ids(store)); assertEquals(0, folder().list((at, name) -> name.startsWith("chat-a")).length); assertEquals(List.of("b", "c"), ids(start()));
        // Ended before the file was gone: it is still a chat to delete.
        Files.write(file("a.json"), marked); store = start(); assertNull(store.recovery()); assertTrue(store.get("a").getBoolean("deletionPending"));
    }
    @Test public void theOneFileOfEarlierVersionsIsTakenOverOnceAndNeverTouched() throws Exception {
        String chats = "[" + chat("a", "Größe \uD83D\uDE00 \"] }, {\\") + ",\n " + chat("019a-B/7", "1") + " , " + chat("c", "1") + "]\n"; Utf8Files.write(old(), chats); oldCopy("[]");
        long time = 1_700_000_000_000L; Files.setLastModifiedTime(old(), java.nio.file.attribute.FileTime.fromMillis(time));
        // Being ended at any point only means to begin again.
        for (int step = 1; step <= 4; step++) { failAt = step; ChatStore ended = create(); assertFalse(ended.prepared()); try { ended.open(); } catch (IOException told) { /* The process is gone. */ } assertFalse(folder().exists()); }
        new File(temporary.getRoot(), "chats.new").mkdir(); Utf8Files.write(temporary.getRoot().toPath().resolve("chats.new/chat-a.json"), "{half");
        ChatStore store = start(); assertNull(store.recovery()); assertTrue(store.prepared()); assertEquals(List.of("a", "019a-B/7", "c"), ids(store)); assertEquals("Größe \uD83D\uDE00 \"] }, {\\", text(store, "a")); assertTrue(store.get("c").getBoolean("upgraded")); assertEquals(time, store.time("c"));
        assertEquals("1", text(store, "019a-B/7")); assertEquals(chats, Utf8Files.read(old())); assertFalse(new File(temporary.getRoot(), "chats.new").exists());
        // An earlier version that is started again goes on with its own file, and nothing here changes.
        say(store, "a", "newer"); store.saveAll(); Utf8Files.write(old(), "[" + chat("a", "older") + "]"); assertEquals("newer", text(start(), "a")); assertEquals(3, start().rows().size());
    }
    @Test public void withoutSpaceTheChatsWaitUntilThereIsSome() throws Exception {
        Utf8Files.write(old(), array(chat("a", "1"), chat("b", "1")).toString()); failAt = 2; ChatStore store = create(); store.open();
        assertTrue(store.blocked()); assertEquals("space", store.recovery().getString("reason")); assertThrows(IOException.class, () -> store.save(chat("x", "1")));
        store.recover(""); assertFalse(store.blocked()); assertEquals(List.of("a", "b"), ids(store)); assertEquals(2, start().rows().size());
    }
    @Test public void aDamagedOldFileWaitsForTheUserAndItsCopyIsOffered() throws Exception {
        String good = array(chat("a", "Größe \n\t\"\\/ \uD83D\uDE00"), chat("b", "1"), deleted("c")).toString();
        for (String broken : new String[]{"", "[", "[{\"id\":\"a\"", "[{\"id\":\"a\"}", "[{\"id\":\"a\"},]", "[{\"id\":\"a\"}] x", "[3]", "{}", "[{\"id\":\"a\" 7}]", null}) {
            if (broken == null) Files.write(old(), new byte[]{'[', '{', '"', (byte) 0xff, '"', '}', ']'}); else Utf8Files.write(old(), broken);
            Files.deleteIfExists(old().resolveSibling("sessions.json.last-good")); byte[] before = Files.readAllBytes(old());
            ChatStore none = start(); assertTrue(broken, none.blocked()); assertEquals("list", none.recovery().getString("reason")); assertEquals("", none.recovery().getString("copy")); assertEquals(0, none.recovery().getInt("chats"));
            oldCopy(good); ChatStore store = start(); JSONObject recovery = store.recovery(); assertEquals("a deleted chat does not count", 2, recovery.getInt("chats")); assertThrows(IOException.class, () -> store.recover("")); assertFalse(folder().exists());
            store.recover(recovery.getString("copy")); assertNull(store.recovery()); assertEquals("Größe \n\t\"\\/ \uD83D\uDE00", text(store, "a")); assertArrayEquals(before, Files.readAllBytes(old())); assertEquals(3, start().rows().size());
            for (File file : folder().listFiles()) file.delete(); assertTrue(folder().delete());
        }
        Utf8Files.write(old().resolveSibling("sessions.json.last-good"), Utf8Files.read(old().resolveSibling("sessions.json.last-good")).replace("Chat b", "Chat x")); ChatStore store = start();
        assertEquals("a copy that is damaged too is never offered", "", store.recovery().getString("copy")); store.recover(""); assertEquals(0, start().rows().size()); assertNull(start().recovery());
    }
    private static JSONObject deleted(String id) throws Exception { return chat(id, "1").put("deletionPending", true); }
}
