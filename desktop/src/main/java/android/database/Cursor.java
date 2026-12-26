package android.database;

import java.io.Closeable;

public interface Cursor extends Closeable {
    boolean moveToFirst();
    boolean moveToNext();
    boolean isNull(int column);
    String getString(int column);
    long getLong(int column);
    int getInt(int column);
    @Override void close();
}
