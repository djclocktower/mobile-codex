package android.content;

import android.database.Cursor;
import android.database.RowCursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Resolves the folder-backed document URIs built by {@link DocumentsContract}. */
public class ContentResolver {
    private final File grantsFile;
    private final Set<String> grants = new LinkedHashSet<>();

    /** Folders the user chose stay registered here, as persisted URI grants do on Android. */
    public ContentResolver(File grantsFile) {
        this.grantsFile = grantsFile;
        try {
            if (grantsFile.isFile()) for (String line : Files.readAllLines(grantsFile.toPath(), StandardCharsets.UTF_8)) if (!line.isBlank()) grants.add(line.strip());
        } catch (IOException ignored) { }
    }
    public synchronized void takePersistableUriPermission(Uri uri, int flags) {
        if (!grants.add(uri.toString())) return;
        try {
            File pending = new File(grantsFile.getParentFile(), grantsFile.getName() + ".tmp");
            Files.write(pending.toPath(), grants, StandardCharsets.UTF_8);
            try { Files.move(pending.toPath(), grantsFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(pending.toPath(), grantsFile.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException failure) { throw new SecurityException("Unable to remember the folder", failure); }
    }
    public synchronized List<UriPermission> getPersistedUriPermissions() {
        List<UriPermission> result = new ArrayList<>();
        for (String grant : grants) result.add(new UriPermission(Uri.parse(grant)));
        return result;
    }

    public Cursor query(Uri uri, String[] projection, String selection, String[] arguments, String order) {
        List<Object[]> rows = new ArrayList<>();
        try {
            if (DocumentsContract.isChildrenUri(uri)) {
                Uri parent = Uri.parse(uri.toString().substring(0, uri.toString().length() - "/children".length()));
                File[] children = DocumentsContract.file(parent).listFiles();
                if (children == null) return null;
                for (File child : children) rows.add(row(child, projection));
            } else {
                File file = DocumentsContract.file(uri);
                if (file.exists()) rows.add(row(file, projection));
            }
        } catch (IOException missing) { return new RowCursor(List.of()); }
        return new RowCursor(rows);
    }
    private static Object[] row(File file, String[] projection) throws IOException {
        Object[] row = new Object[projection.length];
        boolean directory = file.isDirectory(), writable = file.canWrite();
        for (int i = 0; i < projection.length; i++) row[i] = switch (projection[i]) {
            case Document.COLUMN_DOCUMENT_ID -> DocumentsContract.documentId(file);
            case Document.COLUMN_DISPLAY_NAME -> file.getName().isEmpty() ? file.getPath() : file.getName();
            case Document.COLUMN_MIME_TYPE -> directory ? Document.MIME_TYPE_DIR : mime(file.getName());
            case Document.COLUMN_SIZE -> directory ? 0L : file.length();
            case Document.COLUMN_LAST_MODIFIED -> file.lastModified();
            case Document.COLUMN_FLAGS -> !writable ? 0 : Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME | Document.FLAG_SUPPORTS_MOVE
                | (directory ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE);
            default -> null;
        };
        return row;
    }
    public static String mime(String name) {
        String guessed = URLConnection.guessContentTypeFromName(name);
        return guessed == null ? "application/octet-stream" : guessed;
    }
    public String getType(Uri uri) {
        try { File file = DocumentsContract.file(uri); return file.isDirectory() ? Document.MIME_TYPE_DIR : mime(file.getName()); }
        catch (IOException missing) { return null; }
    }
    public InputStream openInputStream(Uri uri) throws FileNotFoundException { return new FileInputStream(DocumentsContract.file(uri)); }
    public OutputStream openOutputStream(Uri uri) throws FileNotFoundException { return openOutputStream(uri, "w"); }
    public OutputStream openOutputStream(Uri uri, String mode) throws FileNotFoundException {
        return new FileOutputStream(DocumentsContract.file(uri), mode.contains("a"));
    }
}
