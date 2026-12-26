package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.Stream;

/**
 * Every chat has its own file beside the copy it replaced, and a small index says what the list of chats needs, so only chats in use are in memory.
 * The index is only a shortcut: what differs from the files, or is damaged, is made again from them. A damaged chat waits for the user; the others go on.
 */
public class ChatStore {
    /** The list of earlier versions cannot be read. */
    private static final class Unreadable extends IOException { Unreadable(String message, Throwable cause) { super(message, cause); } }
    private static final class Unwritable extends IOException { Unwritable(IOException cause) { super(cause.getMessage(), cause); } }
    /** What this chat's file holds: with it a save sees that nothing changed, and that nobody else wrote the file. */
    private record Written(String sum, long size, long time) {}
    private static final int VERSION = 1;
    private Path folder;
    private final Path old;
    private final UnaryOperator<JSONObject> upgrade, describe;
    private final Map<String, JSONObject> rows = new LinkedHashMap<>(), open = new LinkedHashMap<>();
    private final Map<String, Written> written = new HashMap<>();
    /** Chats that cannot be read, by the name of their file: {title, sum}, where an empty sum means that there is no good copy. */
    private final Map<String, JSONObject> damaged = new TreeMap<>();
    /** Why the list of an earlier version is not taken over yet, or null: {reason, copy, chats}. */
    private JSONObject waiting;

    /**
     * @param old the one file with all chats of earlier versions; it is only ever read
     * @param upgrade adapts a chat from there
     * @param describe the chat's row in the index
     */
    public ChatStore(File folder, File old, UnaryOperator<JSONObject> upgrade, UnaryOperator<JSONObject> describe) {
        this.folder = folder.toPath(); this.old = old.toPath(); this.upgrade = upgrade; this.describe = describe;
    }
    /** False when the chats of an earlier version have to be taken over first, which takes a while. */
    public boolean prepared() { return Files.isDirectory(folder) || Files.notExists(old); }
    public void open() throws IOException {
        if (!Files.isDirectory(folder)) {
            if (Files.notExists(old)) Files.createDirectories(folder);
            else { takeOver(old); if (waiting != null) return; }
        }
        read();
    }

    // ---- The chats --------------------------------------------------------------------------------

    /** The rows of the index, oldest chat first. */
    public Collection<JSONObject> rows() { return Collections.unmodifiableCollection(rows.values()); }
    /** The chats in memory. */
    public List<JSONObject> loaded() { return new ArrayList<>(open.values()); }
    public JSONObject loaded(String id) { return open.get(id); }
    /** When the chat was saved last. */
    public long time(String id) { Written last = written.get(id); return last == null ? 0 : last.time; }
    /** The chat itself: what is changed in it is saved with the next {@link #saveAll}. Null when there is none, or when its file is damaged. */
    public JSONObject get(String id) {
        JSONObject chat = open.get(id);
        if (chat != null || !rows.containsKey(id)) return chat;
        try { open.put(id, chat = load(name(id))); return chat; }
        catch (IOException unreadable) { damage(name(id), rows.remove(id).optString("title")); return null; }
    }
    public void add(JSONObject chat) { String id = chat.optString("id"); open.put(id, chat); if (!rows.containsKey(id)) rows.put(id, describe.apply(chat)); }
    public void saveAll() throws IOException {
        IOException failure = null;
        // One chat that cannot be saved must not keep the others from it.
        for (JSONObject chat : loaded()) try { save(chat); } catch (IOException error) { failure = error; }
        if (failure != null) throw failure;
    }
    public void save(JSONObject chat) throws IOException {
        if (waiting != null) throw new IOException("The chats of the earlier version are not taken over yet");
        String id = chat.optString("id"); Written last = written.get(id);
        byte[] bytes = chat.toString().getBytes(StandardCharsets.UTF_8); String sum = sum(bytes);
        if (last != null && last.sum.equals(sum)) return;
        Path file = file(name(id)), copy = copy(name(id));
        // What somebody else wrote there, or what broke on the disk, never replaces the good copy.
        boolean keep = last != null && last.equals(stamp(file, last.sum));
        Path pending = pending(file, bytes);
        try {
            if (keep) replace(file, copy);
            try { replace(pending, file); }
            catch (IOException error) { if (keep) replace(copy, file); throw error; }
        } finally { Files.deleteIfExists(pending); }
        written.put(id, stamp(file, sum)); rows.put(id, row(chat)); writeIndex();
    }
    /** Lets go of the chats that are not needed now, once they are saved. */
    public void release(Predicate<JSONObject> needed) {
        for (JSONObject chat : loaded()) if (!needed.test(chat)) try { save(chat); open.remove(chat.optString("id")); } catch (IOException unsaved) { /* Stays, so that nothing is lost. */ }
    }
    public void remove(String id) throws IOException {
        JSONObject row = rows.remove(id);
        // The index first: a file that is left comes back as a chat to delete, not as a damaged one.
        try { writeIndex(); } catch (IOException error) { if (row != null) rows.put(id, row); throw error; }
        open.remove(id); written.remove(id);
        for (Path file : files(name(id) + ".")) Files.deleteIfExists(file);
    }

    // ---- Reading ------------------------------------------------------------------------------------

    private void read() throws IOException {
        rows.clear(); open.clear(); written.clear(); damaged.clear();
        Map<String, JSONObject> known = new LinkedHashMap<>();
        try {
            JSONObject index = parse(Files.readAllBytes(folder.resolve("index.json"))); JSONArray saved = index.optJSONArray("chats");
            for (int i = 0; index.optInt("version") == VERSION && saved != null && i < saved.length(); i++) known.put(name(saved.getJSONObject(i).getString("id")), saved.getJSONObject(i));
        } catch (IOException | JSONException missing) { /* Then every chat is read once. */ }
        Set<String> names = new TreeSet<>(); boolean changed = false; List<JSONObject> added = new ArrayList<>();
        for (Path file : files("chat-")) {
            String name = file.getFileName().toString();
            if (name.endsWith(".tmp")) Files.deleteIfExists(file); else if (name.endsWith(".json") || name.endsWith(".last-good")) names.add(name.substring(0, name.lastIndexOf('.')));
        }
        for (Map.Entry<String, JSONObject> entry : known.entrySet()) {
            JSONObject row = entry.getValue(); String name = entry.getKey();
            // The app ended between the two steps of a save.
            if (Files.notExists(file(name)) && Files.exists(copy(name))) replace(copy(name), file(name));
            Written now = stamp(file(name), row.optString("sum"));
            if (now.size == row.optLong("size") && now.time == row.optLong("time")) { rows.put(row.optString("id"), row); written.put(row.optString("id"), now); }
            else { changed = true; JSONObject fresh = fresh(name, row.optString("title")); if (fresh != null) rows.put(fresh.optString("id"), fresh); }
        }
        names.removeAll(known.keySet());
        for (String name : names) {
            changed = true;
            if (Files.notExists(file(name))) replace(copy(name), file(name));
            JSONObject row = fresh(name, ""); if (row != null) added.add(row);
        }
        added.sort(Comparator.comparingLong(row -> row.optLong("updatedAt")));
        for (JSONObject row : added) rows.put(row.optString("id"), row);
        if (changed) try { writeIndex(); } catch (IOException later) { /* Made again at the next start. */ }
    }
    private JSONObject fresh(String name, String title) { try { return row(load(name)); } catch (IOException unreadable) { damage(name, title); return null; } }
    private JSONObject load(String name) throws IOException {
        byte[] bytes = Files.readAllBytes(file(name)); JSONObject chat = chat(name, bytes);
        written.put(chat.optString("id"), stamp(file(name), sum(bytes)));
        return chat;
    }
    private static JSONObject chat(String name, byte[] bytes) throws IOException {
        JSONObject chat = parse(bytes);
        if (!name(chat.optString("id")).equals(name)) throw new IOException("Not this chat");
        return chat;
    }
    private static JSONObject parse(byte[] bytes) throws IOException {
        try { return parse(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()); }
        catch (CharacterCodingException error) { throw new IOException("Invalid text", error); }
    }
    private static JSONObject parse(String text) throws IOException {
        try {
            JSONTokener tokener = new JSONTokener(text);
            if (tokener.nextValue() instanceof JSONObject value && tokener.nextClean() == 0) return value;
            throw new IOException("Invalid chat");
        } catch (JSONException error) { throw new IOException("Invalid chat", error); }
    }

    // ---- Damage -------------------------------------------------------------------------------------

    /** What the user can bring back, or null: {reason, copy, chats, damaged}. See docs/session-recovery.md. */
    public JSONObject recovery() {
        if (waiting != null) return Json.copy(waiting);
        if (damaged.isEmpty()) return null;
        int good = 0; StringBuilder sums = new StringBuilder(); JSONArray titles = new JSONArray();
        for (JSONObject chat : damaged.values()) { sums.append(chat.optString("sum")).append('\n'); if (!chat.optString("sum").isEmpty()) good++; titles.put(chat.optString("title")); }
        return obj("reason", "chats", "copy", sum(sums.toString().getBytes(StandardCharsets.UTF_8)), "chats", good, "damaged", titles);
    }
    /** True while the chats of an earlier version cannot be taken over, so there is nothing to work with. */
    public boolean blocked() { return waiting != null; }
    public boolean damaged(String id) { return damaged.containsKey(name(id)); }
    public boolean anyDamaged() { return !damaged.isEmpty(); }
    private void damage(String name, String title) {
        String sum = "";
        try { byte[] bytes = Files.readAllBytes(copy(name)); JSONObject good = chat(name, bytes); sum = sum(bytes); if (title.isEmpty()) title = good.optString("title"); }
        catch (IOException none) { /* The user is told. */ }
        damaged.put(name, obj("title", title, "sum", sum));
    }
    /** The user's choice: brings back what they were shown, and returns the rows of these chats. Whatever is damaged is kept beside it. */
    public List<JSONObject> recover(String shown) throws IOException {
        JSONObject recovery = recovery();
        if (recovery == null || !recovery.optString("copy").equals(shown)) throw new IOException("There is nothing like this to recover");
        if (waiting != null) {
            Path unpacked = folder.resolveSibling("chats.copy");
            try {
                if (waiting.optString("reason").equals("space")) takeOver(old);
                else if (shown.isEmpty()) build(take -> { });
                else { if (!shown.equals(unpack(unpacked))) throw new IOException("The copy changed"); takeOver(unpacked); }
            } finally { Files.deleteIfExists(unpacked); }
            if (waiting != null) throw new IOException("The chats could not be saved");
            read(); return new ArrayList<>(rows.values());
        }
        List<JSONObject> back = new ArrayList<>();
        for (Map.Entry<String, JSONObject> chat : new ArrayList<>(damaged.entrySet())) {
            String name = chat.getKey(), sum = chat.getValue().optString("sum"); byte[] good = sum.isEmpty() ? null : Files.readAllBytes(copy(name));
            if (good != null && !sum(good).equals(sum)) throw new IOException("The copy changed");
            for (Path left : good == null ? List.of(file(name), copy(name)) : List.of(file(name))) if (Files.exists(left)) replace(left, folder.resolve(name + ".damaged-" + UUID.randomUUID()));
            if (good != null) { Path pending = pending(file(name), good); try { replace(pending, file(name)); } finally { Files.deleteIfExists(pending); } }
            damaged.remove(name);
            JSONObject row = good == null ? null : fresh(name, ""); if (row != null) { rows.put(row.optString("id"), row); back.add(row); }
        }
        writeIndex(); return back;
    }

    // ---- From one file for all chats, which earlier versions had ----------------------------------------

    private interface Take { void chat(String text) throws IOException; }
    private interface Source { void each(Take take) throws IOException; }
    /** All or nothing: the finished folder takes its place in one step, so being ended half-way only means to begin again. */
    private void takeOver(Path list) throws IOException {
        waiting = null;
        try { build(take -> { try (Reader in = reader(list)) { each(in, take); } catch (Unwritable full) { throw full; } catch (IOException error) { throw new Unreadable(error.getMessage(), error); } }); }
        catch (Unreadable error) {
            Path unpacked = folder.resolveSibling("chats.copy"); int[] count = {0}; String sum = "";
            try { sum = unpack(unpacked); try (Reader in = reader(unpacked)) { each(in, text -> { if (!parse(text).optBoolean("deletionPending")) count[0]++; }); } }
            catch (IOException none) { sum = ""; count[0] = 0; }
            finally { Files.deleteIfExists(unpacked); }
            waiting = obj("reason", "list", "copy", sum, "chats", count[0]);
        }
        catch (IOException full) { waiting = obj("reason", "space", "copy", "", "chats", 0); }
    }
    private void build(Source source) throws IOException {
        Path target = folder, building = folder.resolveSibling("chats.new");
        FileTime time = Files.exists(old) ? Files.getLastModifiedTime(old) : null;
        try {
            clear(building); Files.createDirectories(building); folder = building; rows.clear(); written.clear();
            source.each(text -> {
                JSONObject chat = upgrade.apply(parse(text)); String id = chat.optString("id");
                if (id.isEmpty()) return;
                byte[] bytes = chat.toString().getBytes(StandardCharsets.UTF_8); Path file = file(name(id));
                try {
                    writeSynced(file, bytes);
                    // Turns that were cut off ended when the old list was saved last.
                    if (time != null) Files.setLastModifiedTime(file, time);
                    written.put(id, stamp(file, sum(bytes))); rows.put(id, row(chat));
                } catch (IOException error) { throw new Unwritable(error); }
            });
            writeIndex(); folder = target; replace(building, target); waiting = null;
        } finally { folder = target; clear(building); }
    }
    private static void clear(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return;
        try (Stream<Path> files = Files.list(folder)) { for (Path file : (Iterable<Path>) files::iterator) Files.delete(file); }
        Files.delete(folder);
    }
    private static Reader reader(Path file) throws IOException {
        return new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)), 1 << 16);
    }
    /** Hands out the objects of a list one by one, so that only one of them is in memory. */
    private static void each(Reader in, Take take) throws IOException {
        if (next(in) != '[') throw new IOException("Not a list");
        int c = next(in);
        while (c != ']') {
            StringBuilder text = new StringBuilder(); int depth = 0; boolean quoted = false, escaped = false;
            if (c != '{') throw new IOException("Not a chat");
            do {
                if (c < 0) throw new IOException("The list is cut off");
                text.append((char) c);
                if (escaped) escaped = false;
                else if (quoted) { if (c == '\\') escaped = true; else if (c == '"') quoted = false; }
                else if (c == '"') quoted = true;
                else if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                if (depth > 0) c = in.read();
            } while (depth > 0);
            take.chat(text.toString());
            if ((c = next(in)) == ',') { if ((c = next(in)) == ']') throw new IOException("Not a chat"); } else if (c != ']') throw new IOException("Not a list");
        }
        if (next(in) >= 0) throw new IOException("More than a list");
    }
    private static int next(Reader in) throws IOException { int c; do c = in.read(); while (c == ' ' || c == '\n' || c == '\r' || c == '\t'); return c; }
    /** Writes out the copy that earlier versions kept, {sha256, sessions: "[…]"}, and returns its checksum. */
    private String unpack(Path target) throws IOException {
        MessageDigest digest = sha(); String sum = ""; int c;
        try (Reader in = reader(old.resolveSibling(old.getFileName() + ".last-good")); Writer out = new BufferedWriter(new OutputStreamWriter(new DigestOutputStream(Files.newOutputStream(target), digest), StandardCharsets.UTF_8))) {
            if (next(in) != '{') throw new IOException("Not a copy");
            do {
                StringBuilder name = new StringBuilder(), value = new StringBuilder(); text(in, name);
                if (next(in) != ':') throw new IOException("Not a copy");
                text(in, name.toString().equals("sessions") ? out : value);
                if (name.toString().equals("sha256")) sum = value.toString();
            } while ((c = next(in)) == ',');
            if (c != '}') throw new IOException("Not a copy");
        }
        if (!sum.equals(hex(digest))) throw new IOException("The copy is damaged");
        return sum;
    }
    private static void text(Reader in, Appendable out) throws IOException {
        if (next(in) != '"') throw new IOException("Not a text");
        for (int c; (c = in.read()) != '"';) {
            if (c == '\\') {
                c = in.read(); int at = "bfnrt".indexOf(c);
                if (c == 'u') { char[] code = new char[4]; for (int i = 0; i < 4; i++) code[i] = (char) in.read(); try { c = Integer.parseInt(new String(code), 16); } catch (NumberFormatException error) { throw new IOException("Not a text", error); } }
                else if (at >= 0) c = "\b\f\n\r\t".charAt(at);
            }
            if (c < 0) throw new IOException("The copy is cut off");
            out.append((char) c);
        }
    }

    // ---- Files --------------------------------------------------------------------------------------------

    private static String name(String id) { return "chat-" + (id.matches("[a-z0-9_-]{1,100}") ? id : "." + sum(id.getBytes(StandardCharsets.UTF_8))); }
    private Path file(String name) { return folder.resolve(name + ".json"); }
    private Path copy(String name) { return folder.resolve(name + ".last-good"); }
    private List<Path> files(String start) throws IOException {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(folder)) { files.filter(file -> file.getFileName().toString().startsWith(start)).forEach(out::add); }
        return out;
    }
    private static Written stamp(Path file, String sum) throws IOException {
        try { return new Written(sum, Files.size(file), Files.getLastModifiedTime(file).toMillis()); } catch (NoSuchFileException missing) { return new Written(sum, -1, 0); }
    }
    private JSONObject row(JSONObject chat) {
        JSONObject row = describe.apply(chat); Written now = written.get(chat.optString("id"));
        put(row, "sum", now.sum); put(row, "size", now.size); put(row, "time", now.time);
        return row;
    }
    /** Not forced to the disk, because it can be made again. */
    private void writeIndex() throws IOException {
        JSONArray chats = new JSONArray(); for (Map.Entry<String, JSONObject> row : rows.entrySet()) if (written.containsKey(row.getKey())) chats.put(row.getValue());
        Path index = folder.resolve("index.json"), pending = Files.createTempFile(folder, "index-", ".tmp");
        try { Utf8Files.write(pending, obj("version", VERSION, "chats", chats).toString()); replace(pending, index); } finally { Files.deleteIfExists(pending); }
    }
    private Path pending(Path file, byte[] bytes) throws IOException {
        Path pending = Files.createTempFile(folder, file.getFileName() + "-", ".tmp");
        try { writeSynced(pending, bytes); return pending; } catch (IOException error) { Files.deleteIfExists(pending); throw error; }
    }
    protected void writeSynced(Path path, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(path.toFile())) { out.write(bytes); out.getFD().sync(); }
    }
    protected void replace(Path source, Path target) throws IOException { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
    private static MessageDigest sha() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); } }
    private static String sum(byte[] bytes) { MessageDigest digest = sha(); digest.update(bytes); return hex(digest); }
    private static String hex(MessageDigest digest) { StringBuilder out = new StringBuilder(); for (byte b : digest.digest()) out.append(String.format("%02x", b & 255)); return out.toString(); }
    /** Test-only seam: from now on everything is written here. */
    public void setFolderForTest(File folder) { this.folder = folder.toPath(); }
}
