package dev.mobilecodex.app.core;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;

/** Checks a model's tool call against the tool's own input schema. Every message says what to send instead. */
public final class ToolArgs {
    private ToolArgs() {}
    public static void check(JSONObject tool, JSONObject args) {
        String name = tool.optString("name");
        object(name, "", tool.optJSONObject("inputSchema"), args == null ? new JSONObject() : args);
    }
    private static void object(String tool, String at, JSONObject schema, JSONObject value) {
        JSONObject properties = schema.optJSONObject("properties");
        for (Iterator<String> keys = value.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!properties.has(key)) throw refuse(tool, at + key, "is not a known field. Use: " + names(properties));
        }
        JSONArray required = schema.optJSONArray("required");
        for (int i = 0; required != null && i < required.length(); i++)
            if (value.isNull(required.optString(i))) throw refuse(tool, at + required.optString(i), "is required");
        for (Iterator<String> keys = value.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!value.isNull(key)) value(tool, at + key, properties.optJSONObject(key), value.opt(key));
        }
    }
    private static void value(String tool, String at, JSONObject schema, Object value) {
        switch (schema.optString("type")) {
            case "string" -> {
                if (!(value instanceof String text)) throw refuse(tool, at, "must be text");
                if (schema.optInt("minLength") > 0 && text.isBlank()) throw refuse(tool, at, "must not be empty");
                int max = schema.optInt("maxLength", Integer.MAX_VALUE);
                if (text.length() > max) throw refuse(tool, at, "is too long (" + text.length() + " characters, at most " + max + ")");
                JSONArray allowed = schema.optJSONArray("enum");
                if (allowed != null && !contains(allowed, text)) throw refuse(tool, at, "must be one of: " + join(allowed));
            }
            case "boolean" -> { if (!(value instanceof Boolean)) throw refuse(tool, at, "must be true or false"); }
            case "array" -> {
                if (!(value instanceof JSONArray list)) throw refuse(tool, at, "must be a list");
                if (list.length() < schema.optInt("minItems")) throw refuse(tool, at, "needs at least " + schema.optInt("minItems") + " entry");
                int max = schema.optInt("maxItems", Integer.MAX_VALUE);
                if (list.length() > max) throw refuse(tool, at, "has " + list.length() + " entries, at most " + max);
                for (int i = 0; i < list.length(); i++) value(tool, at + "[" + i + "]", schema.optJSONObject("items"), list.opt(i));
            }
            case "object" -> {
                if (!(value instanceof JSONObject nested)) throw refuse(tool, at, "must be an object");
                object(tool, at + ".", schema, nested);
            }
            default -> {}
        }
    }
    private static IllegalArgumentException refuse(String tool, String at, String why) {
        return new IllegalArgumentException(tool + ": `" + at + "` " + why + ". Nothing was changed.");
    }
    private static boolean contains(JSONArray list, String value) {
        for (int i = 0; i < list.length(); i++) if (value.equals(list.optString(i))) return true;
        return false;
    }
    private static String join(JSONArray list) {
        StringJoiner out = new StringJoiner(", ");
        for (int i = 0; i < list.length(); i++) out.add(list.optString(i));
        return out.toString();
    }
    private static String names(JSONObject properties) {
        TreeSet<String> names = new TreeSet<>();
        properties.keys().forEachRemaining(names::add);
        return String.join(", ", names);
    }
}
