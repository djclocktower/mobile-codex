package dev.mobilecodex.app.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class Json {
    private Json() {}
    public static JSONObject obj(Object... pairs) {
        JSONObject out = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2)
                out.put((String) pairs[i], pairs[i + 1] == null ? JSONObject.NULL : pairs[i + 1]);
            return out;
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
    public static JSONArray array(Object... values) {
        JSONArray out = new JSONArray();
        for (Object value : values) out.put(value);
        return out;
    }
    /** Sets a field without the checked exception, which only a number like NaN could cause. */
    public static void put(JSONObject target, String name, Object value) {
        try { target.put(name, value == null ? JSONObject.NULL : value); } catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
    public static void put(JSONArray target, int at, Object value) {
        try { target.put(at, value); } catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
    /** A copy that shares nothing that can change, so it may cross to another thread. */
    public static JSONObject copy(JSONObject value) {
        JSONObject out = new JSONObject();
        for (java.util.Iterator<String> names = value.keys(); names.hasNext();) { String name = names.next(); put(out, name, copyOf(value.opt(name))); }
        return out;
    }
    public static JSONArray copy(JSONArray value) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < value.length(); i++) out.put(copyOf(value.opt(i)));
        return out;
    }
    private static Object copyOf(Object value) { return value instanceof JSONObject o ? copy(o) : value instanceof JSONArray a ? copy(a) : value; }
    public static JSONObject parse(String value) {
        try { return new JSONObject(value); }
        catch (JSONException e) { throw new IllegalArgumentException("Invalid JSON", e); }
    }
}
