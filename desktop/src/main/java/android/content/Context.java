package android.content;

import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;
import java.io.File;

public abstract class Context {
    public static final int MODE_PRIVATE = 0;
    public abstract File getFilesDir();
    public abstract File getCacheDir();
    public abstract SharedPreferences getSharedPreferences(String name, int mode);
    public abstract AssetManager getAssets();
    public abstract ApplicationInfo getApplicationInfo();
    public abstract ContentResolver getContentResolver();
    public abstract Resources getResources();
    public abstract String getPackageName();
    public abstract <T> T getSystemService(Class<T> type);
    public abstract void sendBroadcast(Intent intent);
    public ComponentName startForegroundService(Intent intent) { return null; }
    public boolean stopService(Intent intent) { return false; }
    public int checkSelfPermission(String permission) { return android.content.pm.PackageManager.PERMISSION_GRANTED; }
}
