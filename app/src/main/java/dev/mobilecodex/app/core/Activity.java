package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.util.*;

/**
 * What an agent said and did during one message, in the order it happened. The parts live in the message itself;
 * streamed text is collected beside them and moved in by {@link #flush}, so a token never copies the whole message.
 */
public final class Activity {
    public static final int OUTPUT_LIMIT = 16 * 1024, DIFF_LIMIT = 64 * 1024, TITLE_LIMIT = 4000;
    private static final int THINKING_LIMIT = 64 * 1024, MESSAGE_LIMIT = 256 * 1024, OLD_MESSAGE_LIMIT = 32 * 1024, RECENT = 20;
    private final JSONObject message;
    private final JSONArray parts;
    private final Map<String, JSONObject> byId = new HashMap<>();
    private final Map<String, StringBuilder> streams = new LinkedHashMap<>();

    /** Goes on with whatever the message already holds. */
    public Activity(JSONObject message) {
        this.message = message;
        JSONArray existing = message.optJSONArray("parts");
        parts = existing == null ? new JSONArray() : existing;
        for (int i = 0; i < parts.length(); i++) byId.put(parts.optJSONObject(i).optString("id"), parts.optJSONObject(i));
        put(message, "parts", parts);
    }
    public boolean empty() { return parts.length() == 0; }
    public boolean has(String id) { return byId.containsKey(id); }
    public JSONObject part(String id) { return byId.get(id); }

    /** Appends to the part, or to the last one of this type when the agent names none. Returns the part's id. */
    public String stream(String type, String id, String delta) {
        JSONObject part = byId.get(id), last = parts.optJSONObject(parts.length() - 1);
        if (part == null && id.isEmpty() && last != null && type.equals(last.optString("type"))) part = last;
        if (part == null) part = add(id, obj("type", type, "text", ""));
        id = part.optString("id");
        stream(id, "text", type.equals("thinking") ? THINKING_LIMIT : Integer.MAX_VALUE, delta);
        return id;
    }
    /** Replaces a part's text with the final version. */
    public void text(String type, String id, String text) {
        JSONObject part = byId.get(id);
        if (part == null) { if (text.isBlank()) return; part = add(id, obj("type", type)); }
        streams.remove(part.optString("id")); put(part, "text", text);
    }
    public void output(String id, String delta) { if (byId.containsKey(id)) stream(id, "output", OUTPUT_LIMIT, delta); }

    /** Creates or updates a step. Fields that are absent keep their value. */
    public void step(String id, JSONObject fields) {
        JSONObject part = byId.get(id);
        long now = System.currentTimeMillis();
        if (part == null) part = add(id, obj("type", "step", "kind", "tool", "title", "", "state", "running", "at", now, "ms", 0));
        for (Iterator<String> names = fields.keys(); names.hasNext();) {
            String name = names.next(); Object value = fields.opt(name);
            if (value == null || value == JSONObject.NULL || name.equals("id")) continue;
            if (name.equals("title")) value = head(value.toString(), TITLE_LIMIT);
            if (name.equals("diff")) {
                int[] counts = UnifiedDiff.counts(value.toString());
                if (!fields.has("additions")) { put(part, "additions", counts[0]); put(part, "deletions", counts[1]); }
                value = head(value.toString(), DIFF_LIMIT);
            }
            if (name.equals("output")) { streams.remove(part.optString("id")); value = tail(value.toString(), OUTPUT_LIMIT); }
            put(part, name, value);
        }
        if (!"running".equals(part.optString("state")) && part.optLong("ms") == 0) put(part, "ms", Math.max(1, now - part.optLong("at")));
    }
    /** Whether a step is still at work. */
    public boolean running() {
        for (int i = 0; i < parts.length(); i++) if (parts.optJSONObject(i).optString("state").equals("running")) return true;
        return false;
    }
    public void image(String id, JSONObject fields) {
        JSONObject part = byId.get(id);
        if (part == null) part = add(id, obj("type", "image", "images", new JSONArray(), "state", "generating", "error", ""));
        for (Iterator<String> names = fields.keys(); names.hasNext();) { String name = names.next(); put(part, name, fields.opt(name)); }
    }
    /** Ends whatever still runs, since nothing more will be reported about it. */
    public void close(boolean completed, String imageError) {
        flush();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if ("running".equals(part.optString("state"))) step(part.optString("id"), obj("state", completed ? "done" : "failed"));
            if ("generating".equals(part.optString("state"))) { put(part, "state", "failed"); put(part, "error", imageError); }
        }
        put(message, "text", answer());
        // Otherwise the next flush brings back what is cut here.
        streams.clear(); trim(message, MESSAGE_LIMIT);
    }
    /** Moves streamed text into the message, before it is shown or saved as a whole. */
    public void flush() {
        streams.forEach((id, text) -> {
            JSONObject part = byId.get(id); boolean step = "step".equals(part.optString("type"));
            put(part, step ? "output" : "text", step ? tail(text.toString(), OUTPUT_LIMIT) : text.toString());
        });
        put(message, "text", answer());
    }
    /** The text after the last step, or else the last text: what the agent finally said. */
    private String answer() {
        List<String> found = new ArrayList<>();
        for (int i = parts.length() - 1; i >= 0; i--) {
            JSONObject part = parts.optJSONObject(i);
            if ("text".equals(part.optString("type"))) { if (!part.optString("text").isBlank()) found.add(0, part.optString("text")); }
            else if (!found.isEmpty() && !"thinking".equals(part.optString("type"))) break;
        }
        return String.join("\n\n", found);
    }
    /** Keeps older messages light: what they printed is only shown when someone opens the step. */
    public static void trimOlder(JSONArray messages) {
        for (int i = messages.length() - RECENT - 1; i >= 0 && i >= messages.length() - RECENT * 2; i--) {
            JSONObject message = messages.optJSONObject(i);
            if (message != null) trim(message, OLD_MESSAGE_LIMIT);
        }
    }
    /** For chats of versions that kept everything. */
    public static void trimAll(JSONArray messages) {
        for (int i = 0; i < messages.length(); i++) if (messages.optJSONObject(i) != null) trim(messages.optJSONObject(i), i < messages.length() - RECENT ? OLD_MESSAGE_LIMIT : MESSAGE_LIMIT);
    }
    private static void trim(JSONObject message, int limit) {
        JSONArray parts = message.optJSONArray("parts");
        int total = 0;
        for (int i = parts == null ? -1 : parts.length() - 1; i >= 0; i--) {
            JSONObject part = parts.optJSONObject(i);
            // What it thought counts too; what it said is never cut.
            for (String name : "thinking".equals(part.optString("type")) ? List.of("text") : List.of("output", "diff")) {
                String value = part.optString(name);
                if ((total += value.length()) > limit && value.length() > 1000) put(part, name, name.equals("diff") ? head(value, 1000) : tail(value, 1000));
            }
        }
    }

    private JSONObject add(String id, JSONObject part) {
        String unique = id;
        for (int n = parts.length() + 1; unique.isEmpty() || byId.containsKey(unique); n++) unique = "p" + n;
        put(part, "id", unique); parts.put(part); byId.put(unique, part);
        return part;
    }
    private void stream(String id, String field, int limit, String delta) {
        StringBuilder text = streams.computeIfAbsent(id, key -> new StringBuilder(byId.get(key).optString(field)));
        text.append(delta);
        if (text.length() > limit * 2L) text.delete(0, text.length() - limit);
    }
    private static String head(String value, int limit) { return value.length() <= limit ? value : value.substring(0, limit) + "\n…"; }
    private static String tail(String value, int limit) { return value.length() <= limit ? value : "…\n" + value.substring(value.length() - limit); }
}
