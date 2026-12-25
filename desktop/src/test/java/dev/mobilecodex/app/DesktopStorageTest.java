package dev.mobilecodex.app;

import static org.junit.Assert.*;

import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DesktopStorageTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void folderRoundTripsThroughItsDocumentUri() throws Exception {
        File folder = temporary.newFolder("my project", "한글 폴더").getCanonicalFile();
        Uri tree = DocumentsContract.treeUri(folder);
        assertTrue(DocumentsContract.isTreeUri(tree));
        assertEquals("content", tree.getScheme());
        assertEquals(folder, DocumentsContract.file(DocumentsContract.getTreeDocumentId(tree)));
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        assertEquals(folder, DocumentsContract.file(root));
        assertEquals(tree, Uri.parse(tree.toString()));
    }

    @Test public void documentOutsideItsTreeIsRefused() throws Exception {
        File folder = temporary.newFolder("project").getCanonicalFile(), sibling = temporary.newFolder("secret").getCanonicalFile();
        Uri tree = DocumentsContract.treeUri(folder);
        Uri escaped = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.documentId(sibling));
        assertThrows(java.io.FileNotFoundException.class, () -> DocumentsContract.file(escaped));
        // "projectX" shares a name prefix with "project" but is not inside it.
        File lookalike = temporary.newFolder("projectX").getCanonicalFile();
        assertThrows(java.io.FileNotFoundException.class, () -> DocumentsContract.file(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.documentId(lookalike))));
        assertThrows(java.io.FileNotFoundException.class, () -> DocumentsContract.file("primary:a/../b"));
    }

    @Test public void projectFolderIsUsedDirectlyAndSurvivesRestart() throws Exception {
        File data = temporary.newFolder("data"), project = temporary.newFolder("work").getCanonicalFile();
        Files.writeString(new File(project, "notes.txt").toPath(), "hello", StandardCharsets.UTF_8);
        Files.createDirectory(new File(project, "src").toPath());
        Uri tree = DocumentsContract.treeUri(project);

        DesktopContext context = new DesktopContext(data);
        context.getContentResolver().takePersistableUriPermission(tree, 0);
        DocumentStore store = new DocumentStore(context);
        JSONObject workspace = store.select(tree, "");
        assertTrue(workspace.getBoolean("available"));
        // The shell, Git and Codex itself all need the real directory, not a copy.
        assertEquals(project, store.directDirectory());
        JSONObject listing = store.list("");
        assertEquals("src", listing.getJSONArray("entries").getJSONObject(0).getString("name"));
        assertEquals("notes.txt", listing.getJSONArray("entries").getJSONObject(1).getString("name"));
        assertEquals("hello", store.read("notes.txt").getString("content"));

        DocumentStore reopened = new DocumentStore(new DesktopContext(data));
        assertTrue(reopened.workspace().getBoolean("available"));
        assertEquals(project, reopened.directDirectory());
    }

    @Test public void urlSafeDigestsMatchAndroidEncoding() {
        byte[] bytes = {(byte) 0xfb, (byte) 0xff, 0x3e, 0x01};
        assertEquals("-_8-AQ", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING));
        assertEquals("+/8+AQ==", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
        assertEquals("+/8+AQ==\n", android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT));
    }

    @Test public void preferencesPersistAndReportTypes() throws Exception {
        File file = new File(temporary.newFolder(), "settings.json");
        JsonPreferences first = new JsonPreferences(file);
        assertTrue(first.edit().putString("mode", "workspace-write").putBoolean("enabled", false).putInt("size", 115).commit());
        JsonPreferences second = new JsonPreferences(file);
        assertEquals("workspace-write", second.getString("mode", ""));
        assertFalse(second.getBoolean("enabled", true));
        assertEquals(115, second.getInt("size", 100));
        assertEquals("fallback", second.getString("missing", "fallback"));
        assertTrue(second.edit().remove("mode").commit());
        assertFalse(new JsonPreferences(file).contains("mode"));
    }

    @Test public void imageBoundsAreReadFromTheHeader() throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        try (InputStream in = Files.newInputStream(java.nio.file.Path.of("packaging/icon/ensemble.png"))) { BitmapFactory.decodeStream(in, null, bounds); }
        assertEquals("image/png", bounds.outMimeType);
        assertTrue(bounds.outWidth > 0 && bounds.outHeight > 0);
        // WebP bounds come from the container header (VP8X: 24-bit width-1 and height-1).
        byte[] webp = {'R','I','F','F', 22,0,0,0, 'W','E','B','P', 'V','P','8','X', 10,0,0,0, 0,0,0,0, (byte) 199,0,0, 99,0,0};
        BitmapFactory.Options moving = new BitmapFactory.Options(); moving.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(new java.io.ByteArrayInputStream(webp), null, moving);
        assertEquals("image/webp", moving.outMimeType);
        assertEquals(200, moving.outWidth); assertEquals(100, moving.outHeight);
        BitmapFactory.Options text = new BitmapFactory.Options(); text.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(new java.io.ByteArrayInputStream("not an image at all".getBytes(StandardCharsets.UTF_8)), null, text);
        assertNull(text.outMimeType);
    }
}
