package dev.mobilecodex.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** The app's private storage on a PC: one data folder holding files, cache and preferences. */
final class DesktopContext extends Context {
    private final File files, cache, preferences;
    private final Map<String, SharedPreferences> groups = new HashMap<>();
    private final AssetManager assets = new AssetManager();
    private final Resources resources = new Resources();
    private final ApplicationInfo info = new ApplicationInfo();
    private final ContentResolver resolver;
    private volatile Consumer<Intent> broadcasts = intent -> { };

    DesktopContext(File data) throws IOException {
        files = new File(data, "files"); cache = new File(data, "cache"); preferences = new File(data, "preferences");
        for (File directory : new File[]{files, cache, preferences})
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Unable to create " + directory);
        // Chats, sign-ins and copies of project files are nobody else's business. At every start, for folders of before. On Windows the user's folder already is private.
        try { Files.setPosixFilePermissions(data.toPath(), PosixFilePermissions.fromString("rwx------")); }
        catch (UnsupportedOperationException windows) { /* See above. */ }
        catch (IOException foreign) { System.err.println("Other users of this computer may be able to read " + data + "."); }
        resolver = new ContentResolver(new File(preferences, "folders.txt"));
        info.nativeLibraryDir = new File(files, "native").getAbsolutePath();
    }
    /** Where the app keeps its data unless told otherwise, following each platform's convention. */
    static File defaultData() {
        String chosen = System.getenv("ENSEMBLE_HOME");
        if (chosen != null && !chosen.isBlank()) return new File(chosen);
        String home = System.getProperty("user.home");
        if (HostPrograms.WINDOWS) {
            String local = System.getenv("LOCALAPPDATA");
            return new File(local == null || local.isBlank() ? home + "\\AppData\\Local" : local, "Ensemble");
        }
        if (HostPrograms.MAC) return new File(home, "Library/Application Support/Ensemble");
        String data = System.getenv("XDG_DATA_HOME");
        return new File(data == null || data.isBlank() ? home + "/.local/share" : data, "ensemble");
    }
    void onBroadcast(Consumer<Intent> listener) { broadcasts = listener; }

    @Override public File getFilesDir() { return files; }
    @Override public File getCacheDir() { return cache; }
    @Override public synchronized SharedPreferences getSharedPreferences(String name, int mode) {
        if (!name.matches("[A-Za-z0-9_.-]+")) throw new IllegalArgumentException(name);
        return groups.computeIfAbsent(name, key -> new JsonPreferences(new File(preferences, key + ".json")));
    }
    @Override public AssetManager getAssets() { return assets; }
    @Override public ApplicationInfo getApplicationInfo() { return info; }
    @Override public ContentResolver getContentResolver() { return resolver; }
    @Override public Resources getResources() { return resources; }
    @Override public String getPackageName() { return "dev.mobilecodex.app"; }
    @Override public <T> T getSystemService(Class<T> type) {
        try { return type == android.app.KeyguardManager.class || type == android.os.PowerManager.class ? type.getDeclaredConstructor().newInstance() : null; }
        catch (ReflectiveOperationException impossible) { return null; }
    }
    @Override public void sendBroadcast(Intent intent) { broadcasts.accept(intent); }
}
