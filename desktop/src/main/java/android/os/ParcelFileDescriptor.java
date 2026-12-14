package android.os;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;

public final class ParcelFileDescriptor implements Closeable {
    public static final int MODE_READ_ONLY = 0x10000000;
    private final File file;
    private ParcelFileDescriptor(File file) { this.file = file; }
    public static ParcelFileDescriptor open(File file, int mode) throws FileNotFoundException {
        if (!file.isFile()) throw new FileNotFoundException(file.getPath());
        return new ParcelFileDescriptor(file);
    }
    public File file() { return file; }
    @Override public void close() { }
}
