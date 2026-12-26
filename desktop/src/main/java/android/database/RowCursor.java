package android.database;

import java.util.List;

/** An in-memory result set. */
public final class RowCursor implements Cursor {
    private final List<Object[]> rows;
    private int position = -1;
    public RowCursor(List<Object[]> rows) { this.rows = rows; }
    @Override public boolean moveToFirst() { position = 0; return !rows.isEmpty(); }
    @Override public boolean moveToNext() { position++; return position < rows.size(); }
    @Override public boolean isNull(int column) { return rows.get(position)[column] == null; }
    @Override public String getString(int column) { Object value = rows.get(position)[column]; return value == null ? null : value.toString(); }
    @Override public long getLong(int column) { Object value = rows.get(position)[column]; return value instanceof Number number ? number.longValue() : 0; }
    @Override public int getInt(int column) { return (int) getLong(column); }
    @Override public void close() { }
}
