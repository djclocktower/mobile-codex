package dev.mobilecodex.app;

import android.content.SharedPreferences;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** One small JSON file per preference group, replaced atomically on every change. */
final class JsonPreferences implements SharedPreferences {
    private final File file;
    private JSONObject values = new JSONObject();

    JsonPreferences(File file) {
        this.file = file;
        if (file.isFile()) {
            try { values = new JSONObject(Files.readString(file.toPath(), StandardCharsets.UTF_8)); }
            catch (Exception unreadable) {
                // Keep the damaged file for inspection instead of silently overwriting it.
                try { Files.move(file.toPath(), new File(file.getPath() + ".unreadable").toPath(), StandardCopyOption.REPLACE_EXISTING); } catch (IOException ignored) { }
            }
        }
    }
    @Override public synchronized String getString(String key, String fallback) { Object value = values.opt(key); return value instanceof String text ? text : fallback; }
    @Override public synchronized boolean getBoolean(String key, boolean fallback) { Object value = values.opt(key); return value instanceof Boolean flag ? flag : fallback; }
    @Override public synchronized int getInt(String key, int fallback) {
        Object value = values.opt(key);
        if (value == null) return fallback;
        if (!(value instanceof Number number)) throw new ClassCastException(key);
        return number.intValue();
    }
    @Override public synchronized long getLong(String key, long fallback) { Object value = values.opt(key); return value instanceof Number number ? number.longValue() : fallback; }
    @Override public synchronized boolean contains(String key) { return values.has(key); }
    @Override public Editor edit() { return new Changes(); }

    private synchronized boolean write(List<Object[]> changes, boolean clear) {
        try {
            JSONObject next = clear ? new JSONObject() : new JSONObject(values.toString());
            for (Object[] change : changes) { if (change[1] == null) next.remove((String) change[0]); else next.put((String) change[0], change[1]); }
            File parent = file.getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs()) return false;
            File pending = new File(parent, file.getName() + ".tmp");
            Files.writeString(pending.toPath(), next.toString(), StandardCharsets.UTF_8);
            try { Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            values = next; return true;
        } catch (IOException | org.json.JSONException failure) { return false; }
    }
    private final class Changes implements Editor {
        private final List<Object[]> changes = new ArrayList<>();
        private boolean clear;
        private Editor put(String key, Object value) { changes.add(new Object[]{key, value}); return this; }
        @Override public Editor putString(String key, String value) { return put(key, value); }
        @Override public Editor putBoolean(String key, boolean value) { return put(key, value); }
        @Override public Editor putInt(String key, int value) { return put(key, value); }
        @Override public Editor putLong(String key, long value) { return put(key, value); }
        @Override public Editor remove(String key) { return put(key, null); }
        @Override public Editor clear() { clear = true; return this; }
        @Override public boolean commit() { return write(changes, clear); }
        @Override public void apply() { write(changes, clear); }
    }
}
