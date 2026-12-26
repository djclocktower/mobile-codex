package dev.mobilecodex.app;

import android.content.Context;
import dev.mobilecodex.app.core.Utf8Files;
import org.json.*;
import java.io.*;

/** What is on the disk of the chats, for tests. */
final class SavedChats {
    private SavedChats() {}
    static File folder(Context context) { return new File(context.getFilesDir(), "chats"); }
    /** Every chat in its own file, in the order of the index. */
    static JSONArray read(Context context) throws Exception {
        JSONArray rows = new JSONObject(Utf8Files.read(new File(folder(context), "index.json").toPath())).getJSONArray("chats"), out = new JSONArray();
        for (int i = 0; i < rows.length(); i++) out.put(new JSONObject(Utf8Files.read(new File(folder(context), "chat-" + rows.getJSONObject(i).getString("id") + ".json").toPath())));
        return out;
    }
    /** The one file of an earlier version; the next start takes it over. */
    static void old(Context context, String chats) throws Exception { clear(context); Utf8Files.write(new File(context.getFilesDir(), "sessions.json").toPath(), chats); }
    /** On the engine's own thread, after what it still had to do at the start: it lets go of chats that are not in use. */
    static void add(Engine engine, JSONObject chat) throws Exception { engine.io.submit(() -> engine.store.add(chat)).get(10, java.util.concurrent.TimeUnit.SECONDS); }
    static void clear(Context context) {
        File[] left = context.getFilesDir().listFiles((folder, name) -> name.startsWith("sessions") || name.startsWith("chats"));
        for (File file : left == null ? new File[0] : left) { File[] inside = file.listFiles(); if (inside != null) for (File child : inside) child.delete(); file.delete(); }
    }
}
