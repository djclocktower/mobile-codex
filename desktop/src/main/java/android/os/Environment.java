package android.os;

import java.io.File;

public final class Environment {
    private Environment() {}
    /** "primary:" document ids are relative to this directory: the filesystem root on Unix. */
    public static File getExternalStorageDirectory() {
        return File.separatorChar == '\\' ? new File(System.getProperty("user.home")) : new File("/");
    }
    public static boolean isExternalStorageManager() { return true; }
}
