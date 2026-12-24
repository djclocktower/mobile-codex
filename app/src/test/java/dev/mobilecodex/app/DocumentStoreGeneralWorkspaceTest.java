package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class DocumentStoreGeneralWorkspaceTest {
    private Context context;
    private File fixture;

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("projects", 0).edit().clear().commit();
        context.getSharedPreferences("workspace", 0).edit().clear().commit();
        fixture = new File(context.getFilesDir(), "workspace/general-workspace-test");
        delete(fixture); assertTrue(fixture.mkdirs());
    }
    @After public void cleanup() { delete(fixture); }

    @Test public void generalWorkspaceUsesExistingPrivateFolderAndSupportsVerifiedFileOperations() throws Exception {
        File existing = new File(fixture, "existing.txt");
        Files.write(existing.toPath(), "kept".getBytes(StandardCharsets.UTF_8));
        DocumentStore store = new DocumentStore(context);
        JSONObject workspace = store.workspace();
        assertFalse(workspace.getBoolean("selected")); assertEquals("", workspace.getString("key"));
        assertEquals("", workspace.getString("projectId")); assertEquals("Codex", workspace.getString("name"));
        assertTrue(workspace.getBoolean("available")); assertTrue(workspace.getBoolean("hasLocalFolder"));
        assertTrue(workspace.getBoolean("defaultWorkspace"));
        assertEquals(new File(context.getFilesDir(), "workspace").getCanonicalFile(), store.directDirectory());
        assertEquals("kept", store.read("general-workspace-test/existing.txt").getString("content"));

        DocumentStore.Mutation create = store.prepare("mobile_create",
            obj("path", "general-workspace-test/new.txt", "content", "new"));
        store.commit(create);
        assertEquals("new", store.read("general-workspace-test/new.txt").getString("content"));

        String sha = store.read("general-workspace-test/existing.txt").getString("sha256");
        DocumentStore.Mutation stale = store.prepare("mobile_write",
            obj("path", "general-workspace-test/existing.txt", "content", "updated", "expectedSha256", sha));
        Files.write(existing.toPath(), "changed elsewhere".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class, () -> store.commit(stale));
        assertEquals("changed elsewhere", new String(Files.readAllBytes(existing.toPath()), StandardCharsets.UTF_8));
        assertThrows(Exception.class, () -> store.read("../outside.txt"));
    }

    @Test public void aFileCanBeEditedInPlaceAndSearched() throws Exception {
        File file = new File(fixture, "src/app.js");
        assertTrue(file.getParentFile().mkdirs());
        Files.write(file.toPath(), "let rain = 1;\nlet wind = 1;\n".getBytes(StandardCharsets.UTF_8));
        String path = "general-workspace-test/src/app.js";
        DocumentStore store = new DocumentStore(context);
        DocumentStore.Mutation edit = store.prepare("mobile_edit", obj("path", path, "old_string", "rain = 1", "new_string", "rain = 2"));
        assertTrue(store.commit(edit).getBoolean("ok"));
        assertEquals("let rain = 2;\nlet wind = 1;\n", store.read(path).getString("content"));

        DocumentStore.Mutation stale = store.prepare("mobile_edit", obj("path", path, "old_string", "wind = 1", "new_string", "wind = 2"));
        Files.write(file.toPath(), "let wind = 1; // theirs\n".getBytes(StandardCharsets.UTF_8));
        assertThrows("a change in between is not overwritten", IllegalStateException.class, () -> store.commit(stale));
        assertEquals("let wind = 1; // theirs\n", store.read(path).getString("content"));
        assertThrows(IllegalArgumentException.class, () -> store.prepare("mobile_edit", obj("path", path, "old_string", "snow", "new_string", "x")));
        assertThrows(IllegalArgumentException.class, () -> store.prepare("mobile_edit", obj("path", path, "old_string", "wind")));

        File ignored = new File(fixture, "node_modules/lib"), binary = new File(fixture, "src/data.bin");
        assertTrue(ignored.mkdirs());
        Files.write(new File(ignored, "x.js").toPath(), "wind".getBytes(StandardCharsets.UTF_8));
        Files.write(binary.toPath(), new byte[]{'w', 'i', 'n', 'd', 0, (byte) 0xff});
        Files.createSymbolicLink(new File(fixture, "loop").toPath(), fixture.toPath());
        JSONObject found = store.grep(obj("query", "wind", "path", "general-workspace-test"));
        assertEquals(1, found.getJSONArray("matches").length());
        assertEquals(path, found.getJSONArray("matches").getJSONObject(0).getString("path"));
        assertFalse(found.getBoolean("truncated"));
        assertEquals(1, store.grep(obj("query", "WIND", "path", path, "ignore_case", true)).getJSONArray("matches").length());
        assertEquals(0, store.grep(obj("query", "wind", "glob", "*.ts")).getJSONArray("matches").length());
        assertThrows(Exception.class, () -> store.grep(obj("query", "wind", "path", "../")));
        assertThrows(Exception.class, () -> store.grep(obj("query", "wind", "path", "general-workspace-test/loop")));
        assertThrows(Exception.class, () -> store.grep(obj("query", "wind", "path", "missing")));
    }

    @Test public void ancestorMutationsCannotDeleteMoveOrRenameGitMetadata() throws Exception {
        File repository = new File(fixture, "repo"), git = new File(repository, ".git");
        assertTrue(git.mkdirs()); Files.write(new File(git, "config").toPath(), "private".getBytes(StandardCharsets.UTF_8));
        File destination = new File(fixture, "destination"); assertTrue(destination.mkdir());
        assertThrows(java.io.IOException.class, () -> store().prepare("mobile_delete", obj("path", "general-workspace-test/repo")));
        assertThrows(java.io.IOException.class, () -> store().prepare("mobile_rename", obj("path", "general-workspace-test/repo", "name", "renamed")));
        assertThrows(java.io.IOException.class, () -> store().prepare("mobile_move", obj("path", "general-workspace-test/repo", "destination", "general-workspace-test/destination")));
        assertTrue(new File(git, "config").isFile());
    }

    private DocumentStore store() { return new DocumentStore(context); }
    private static void delete(File value) {
        if (!value.exists()) return;
        File[] children = value.listFiles(); if (children != null) for (File child : children) delete(child);
        value.delete();
    }
}
