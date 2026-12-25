package dev.mobilecodex.app;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeFalse;

import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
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

    @Test public void linksInAProjectLeadNowhere() throws Exception {
        assumeFalse("links need a privilege there", HostPrograms.WINDOWS);
        File data = temporary.newFolder("data"), real = temporary.newFolder("work"), secret = temporary.newFolder("home");
        Files.writeString(new File(secret, "key.txt").toPath(), "TOP SECRET"); Files.createDirectory(new File(secret, "deep").toPath());
        Files.writeString(new File(real, "notes.txt").toPath(), "hello"); Files.createDirectory(new File(real, "src").toPath());
        Files.createSymbolicLink(new File(real, "docs").toPath(), secret.toPath()); Files.createSymbolicLink(new File(real, "key-link.txt").toPath(), new File(secret, "key.txt").toPath());
        Files.createSymbolicLink(new File(real, "gone").toPath(), new File(secret, "missing.txt").toPath());
        // The project itself is reached through a link: that is the user's choice.
        File shown = new File(temporary.getRoot(), "shortcut"); Files.createSymbolicLink(shown.toPath(), real.toPath());
        DesktopContext context = new DesktopContext(data);
        Uri tree = DocumentsContract.buildTreeDocumentUri(DocumentsContract.AUTHORITY, DocumentsContract.documentId(shown));
        context.getContentResolver().takePersistableUriPermission(tree, 0);
        DocumentStore store = new DocumentStore(context); store.select(tree, "");

        assertEquals("hello", store.read("notes.txt").getString("content"));
        JSONArray entries = store.list("").getJSONArray("entries"); assertEquals(2, entries.length());
        assertEquals(0, store.search("key").getJSONArray("entries").length()); assertEquals(0, store.search("deep").getJSONArray("entries").length());
        assertEquals(0, store.grep(new JSONObject().put("query", "SECRET")).getJSONArray("matches").length());
        for (String path : new String[] {"docs/key.txt", "key-link.txt"}) {
            assertThrows(path, java.io.IOException.class, () -> store.read(path)); assertThrows(path, java.io.IOException.class, () -> store.mention(path, null)); assertThrows(path, java.io.IOException.class, () -> store.image(path, null));
            assertThrows(path, java.io.IOException.class, () -> store.prepare("mobile_edit", new JSONObject().put("path", path).put("old_string", "TOP").put("new_string", "NO")));
            assertThrows(path, java.io.IOException.class, () -> store.prepare("mobile_write", new JSONObject().put("path", path).put("content", "x").put("expectedSha256", dev.mobilecodex.app.core.WorkspacePath.hash("TOP SECRET"))));
        }
        assertThrows(java.io.IOException.class, () -> store.list("docs"));
        String[][] refused = {{"mobile_create", "path", "docs/new.txt", "content", "x"}, {"mobile_create", "path", "gone", "content", "x"}, {"mobile_mkdir", "path", "docs/new"}, {"mobile_delete", "path", "docs/key.txt"},
            {"mobile_rename", "path", "docs/key.txt", "name", "other"}, {"mobile_rename", "path", "docs", "name", "other"}, {"mobile_move", "path", "notes.txt", "destination", "docs"}, {"mobile_move", "path", "docs/key.txt", "destination", "src"}};
        for (String[] call : refused) {
            JSONObject args = new JSONObject(); for (int i = 1; i < call.length; i += 2) args.put(call[i], call[i + 1]);
            assertThrows(String.join(" ", call), java.io.IOException.class, () -> store.commit(store.prepare(call[0], args)));
        }
        // What was agreed to must still be in the same place when it happens.
        JSONObject write = new JSONObject().put("path", "src/new.txt").put("content", "x"); DocumentStore.Mutation agreed = store.prepare("mobile_create", write);
        Files.delete(new File(real, "src").toPath()); Files.createSymbolicLink(new File(real, "src").toPath(), secret.toPath());
        assertThrows(java.io.IOException.class, () -> store.commit(agreed));
        // A link can be removed, without what it leads to.
        for (String link : new String[] {"docs", "key-link.txt", "gone", "src"}) { DocumentStore.Mutation remove = store.prepare("mobile_delete", new JSONObject().put("path", link)); assertNull(remove.before); store.commit(remove); }
        assertArrayEquals(new String[] {"notes.txt"}, real.list());
        assertEquals("TOP SECRET", Files.readString(new File(secret, "key.txt").toPath())); assertEquals(2, secret.list().length);
    }

    @Test public void theRepositoryItselfIsNotAFileToEdit() throws Exception {
        File project = temporary.newFolder("work").getCanonicalFile(); Files.createDirectory(new File(project, ".git").toPath()); Files.writeString(new File(project, ".git/config").toPath(), "[core]"); Files.writeString(new File(project, "a.txt").toPath(), "a");
        Files.createDirectories(new File(project, "src/hooks").toPath());
        Uri tree = DocumentsContract.treeUri(project); DesktopContext context = new DesktopContext(temporary.newFolder("data")); context.getContentResolver().takePersistableUriPermission(tree, 0);
        DocumentStore store = new DocumentStore(context); store.select(tree, "");
        String[][] refused = {{"mobile_edit", "path", ".git/config", "old_string", "core", "new_string", "x"}, {"mobile_create", "path", ".git/hooks", "content", "x"}, {"mobile_mkdir", "path", "src/.GIT"}, {"mobile_create", "path", "src/.Git", "content", "gitdir: x"},
            {"mobile_create", "path", ".git./x", "content", "x"}, {"mobile_create", "path", ".git::$INDEX_ALLOCATION/x", "content", "x"}, {"mobile_create", "path", "GIT~1/x", "content", "x"}, {"mobile_create", "path", ".g\u200cit/x", "content", "x"},
            {"mobile_delete", "path", ".git"}, {"mobile_rename", "path", "src", "name", ".git"}, {"mobile_move", "path", "src/hooks", "destination", ".git"}, {"mobile_move", "path", "a.txt", "destination", ".git"}};
        for (String[] call : refused) {
            JSONObject args = new JSONObject(); for (int i = 1; i < call.length; i += 2) args.put(call[i], call[i + 1]);
            assertEquals(String.join(" ", call), "Files inside .git cannot be changed with file tools.", assertThrows(java.io.IOException.class, () -> store.prepare(call[0], args)).getMessage());
        }
        for (String name : new String[] {".gitignore", ".github", "git", "x.git"}) store.commit(store.prepare("mobile_create", new JSONObject().put("path", name).put("content", "x")));
    }

    @Test public void onlyThisUserEntersTheDataFolder() throws Exception {
        assumeFalse("folders of a user are private there", HostPrograms.WINDOWS);
        File data = temporary.newFolder("data"), fresh = new File(temporary.getRoot(), "a/b");
        for (File folder : new File[] {data, fresh}) {
            if (folder.exists()) Files.setPosixFilePermissions(folder.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            new DesktopContext(folder);
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.toPath())));
        }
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
