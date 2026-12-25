package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.os.Environment;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import dev.mobilecodex.app.core.ProjectRegistry;
import dev.mobilecodex.app.core.TextEdit;
import dev.mobilecodex.app.core.TextSearch;
import dev.mobilecodex.app.core.ToolArgs;
import dev.mobilecodex.app.core.ToolCatalog;
import dev.mobilecodex.app.core.WorkspacePath;
import static dev.mobilecodex.app.core.Json.*;

/** SAF operations, with verified local-volume mapping for the shell working directory. */
public final class DocumentStore {
    public static final int TEXT_LIMIT = 1024 * 1024;
    private static final int BACKUP_LIMIT = 32 * 1024 * 1024, GREP_LIMIT = 20000;
    private final Context context;
    private Uri tree;
    private String label = "Codex";
    private ProjectRegistry projects;
    private final File backups, generalRoot;
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS};

    public DocumentStore(Context context) {
        this.context = context;
        backups = new File(context.getFilesDir(), "recovery");
        backups.mkdirs();
        // Preserve the long-standing physical workspace path so an upgrade never
        // hides or moves existing files. "Codex" is its user-facing name.
        generalRoot = new File(context.getFilesDir(), "workspace");
        generalRoot.mkdirs();
        String registry = context.getSharedPreferences("projects", 0).getString("registry", "");
        projects = ProjectRegistry.fromJson(registry);
        // Migrate the old single-folder preference into the multi-project registry once.
        String saved = context.getSharedPreferences("workspace", 0).getString("uri", "");
        boolean legacyDeferred = false;
        if (registry.isBlank() && !saved.isEmpty()) {
            try {
                Uri uri = Uri.parse(saved); Node node = query(documentUri(uri));
                ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
                staged.put(uri.toString(), node.name, WorkspacePath.hash(uri.toString())); projects = staged;
            } catch (Exception ignored) { legacyDeferred = true; }
        }
        if (!legacyDeferred && (registry.isBlank() || !dev.mobilecodex.app.core.Json.parse(registry).has("identities"))) {
            android.content.SharedPreferences.Editor migration = context.getSharedPreferences("projects", 0).edit();
            if (!registry.isBlank()) migration.putString("registry-before-identities-v1", registry);
            if (!migration.putString("registry", projects.toJson()).commit())
                throw new IllegalStateException(t("Could not save changes to the project list."));
        }
        if (!legacyDeferred && !registry.isBlank() && dev.mobilecodex.app.core.Json.parse(registry).has("identities")
            && !dev.mobilecodex.app.core.Json.parse(registry).optJSONObject("identities").has("history")) {
            if (!context.getSharedPreferences("projects", 0).edit().putString("registry-before-portable-v1", registry)
                .putString("registry", projects.toJson()).commit()) throw new IllegalStateException(t("Could not save changes to the project list."));
        }
        try { activate(projects.selected()); } catch (Exception ignored) { tree = null; }
    }
    public synchronized JSONObject select(Uri uri) throws Exception { return select(uri, ""); }
    String folderName(Uri uri) throws IOException { return query(documentUri(uri)).name; }
    /** Registers a new project or reconnects the stable project key to a replacement SAF URI. */
    public synchronized JSONObject select(Uri uri, String projectKey) throws Exception {
        if (!"content".equals(uri.getScheme()) || !DocumentsContract.isTreeUri(uri))
            throw new IllegalArgumentException(t("Choose a folder."));
        Node selected = query(documentUri(uri));
        if (!selected.directory()) throw new IOException(t("Not a folder."));
        String stableKey = projectKey == null || projectKey.isBlank() ? WorkspacePath.hash(uri.toString()) : projectKey;
        ProjectRegistry.Project existing = projects.get(stableKey);
        String displayName = existing == null ? selected.name : existing.name;
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        staged.put(uri.toString(), displayName, stableKey);
        commitProjects(staged);
        tree = uri;
        label = displayName;
        context.getSharedPreferences("workspace", 0).edit().putString("uri", uri.toString()).apply();
        return workspace();
    }
    /** Switches among stored projects without asking Android's picker again. Empty selects general chat. */
    public synchronized JSONObject selectProject(String key) throws Exception {
        key = key == null ? "" : key;
        // Old callbacks or sessions can still mention a tombstoned binding. It is
        // now the general workspace rather than a detached pseudo-project.
        if (projects.removed(key)) key = "";
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        staged.select(key);
        commitProjects(staged);
        ProjectRegistry.Project project = projects.selected();
        tree = null; label = project == null ? "Codex" : project.name;
        try { activate(project); } catch (Exception ignored) { tree = null; }
        return workspace();
    }
    public synchronized JSONArray projects() { return projects.entries(this::available); }
    public synchronized String projectId(String key) { return projects.projectId(key); }
    public synchronized JSONObject exportProject(String key) { return projects.exportProject(key); }
    public synchronized JSONObject previewProjects(String raw) {
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        JSONObject result = staged.importProjects(raw);
        return obj("result", result, "projects", staged.entries(this::available), "token", WorkspacePath.hash(projects.toJson() + "\n" + raw));
    }
    public synchronized JSONObject importProjects(String raw, String token) throws IOException {
        if (!WorkspacePath.hash(projects.toJson() + "\n" + raw).equals(token)) throw new IllegalArgumentException(t("The project list changed. Import the file again."));
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson()); staged.importProjects(raw);
        commitProjects(staged);
        if (!projects.selectedKey().isBlank()) label = projects.displayName(projects.selectedKey());
        return obj("projects", projects(), "workspace", workspace());
    }
    public synchronized JSONObject createProject(String name) throws IOException {
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        staged.createUnbound(name);
        commitProjects(staged);
        tree = null; label = projects.displayName(projects.selectedKey());
        return workspace();
    }
    /** Makes a project with an empty folder of its own, inside the app's storage. */
    synchronized void newProject(String name) throws IOException {
        String clean = name.trim(), folder = clean.replaceAll("[^\\p{L}\\p{N}._ -]", "-").replaceFirst("^[. ]+", "");
        if (clean.isEmpty() || clean.length() > 100) throw new IOException(t("Give the project a name of up to 100 characters."));
        if (folder.isBlank()) folder = "Project";
        File parent = new File(context.getFilesDir(), "projects"); String free = folder;
        for (int i = 2; new File(parent, free).exists(); i++) free = folder + " " + i;
        if (!new File(parent, free).mkdirs()) throw new IOException(t("Could not create the project's folder."));
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        staged.put(OWN + free, clean, "own_" + UUID.randomUUID());
        commitProjects(staged);
        tree = null; label = clean;
    }
    public synchronized JSONObject mergeProjects(String sourceKey, String targetKey) throws IOException {
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        String projectId = staged.merge(sourceKey, targetKey);
        commitProjects(staged);
        if (!projects.selectedKey().isBlank()) label = projects.displayName(projects.selectedKey());
        return obj("projectId", projectId, "projects", projects());
    }
    public synchronized JSONObject preferProject(String key) throws IOException {
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        staged.prefer(key);
        commitProjects(staged);
        return obj("projects", projects());
    }
    private void commitProjects(ProjectRegistry staged) throws IOException {
        if (!context.getSharedPreferences("projects", 0).edit().putString("registry", staged.toJson()).commit())
            throw new IOException(t("Could not save changes to the project list."));
        projects = staged;
    }
    /** Removes only the registry entry. The underlying SAF folder and its files are untouched. */
    public synchronized JSONObject removeProject(String key) throws IOException {
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        boolean current = key != null && key.equals(projects.selectedKey());
        ProjectRegistry.Project removed = staged.remove(key);
        commitProjects(staged);
        if (current) { tree = null; label = "Codex"; }
        return obj("key", removed.key, "name", removed.name);
    }
    /** Persists a display-name change without renaming the physical folder or changing its key. */
    public synchronized JSONObject renameProject(String key, String name) throws IOException {
        ProjectRegistry staged = ProjectRegistry.fromJson(projects.toJson());
        ProjectRegistry.Project renamed = staged.rename(key, name);
        commitProjects(staged);
        if (!projects.selectedKey().isBlank()) label = projects.displayName(projects.selectedKey());
        return obj("key", renamed.key, "name", renamed.name);
    }
    public synchronized String restoreProjectKey(String sessionId, String oldKey, String oldName) {
        String before = projects.toJson();
        ProjectRegistry staged = ProjectRegistry.fromJson(before);
        String key = staged.restoreLegacyKey(sessionId, oldKey, oldName);
        if (!before.equals(staged.toJson())) {
            try { commitProjects(staged); }
            catch (IOException error) { throw new IllegalStateException(error.getMessage(), error); }
        }
        return key;
    }
    private Uri documentUri(Uri value) {
        return DocumentsContract.buildDocumentUriUsingTree(value, DocumentsContract.getTreeDocumentId(value));
    }
    private boolean available(ProjectRegistry.Project project) {
        if (project == null) return true;
        if (project.uri.isBlank()) return false;
        try {
            if (own(project)) return ownRoot(project).isDirectory();
            Uri uri = Uri.parse(project.uri);
            for (android.content.UriPermission permission : context.getContentResolver().getPersistedUriPermissions())
                if (permission.isReadPermission() && permission.getUri().equals(uri)) return true;
        } catch (Exception ignored) { }
        return false;
    }
    private void activate(ProjectRegistry.Project project) throws Exception {
        if (own(project) || !available(project)) return;
        Uri uri = Uri.parse(project.uri); Node selected = query(documentUri(uri));
        if (!selected.directory()) throw new IOException(t("Not a folder."));
        tree = uri; label = project.name;
    }
    public synchronized JSONObject workspace() {
        ProjectRegistry.Project project = projects.selected();
        if (project == null) return obj("selected", false, "name", "Codex", "key", "", "projectId", "",
            "hasLocalFolder", true, "available", generalAvailable(), "defaultWorkspace", true);
        return obj("selected", true, "name", projects.displayName(project.key),
            "key", project == null ? "" : project.key, "projectId", project == null ? "" : projects.projectId(project.key),
            "hasLocalFolder", project != null && !project.uri.isBlank(), "available", (own(project) || tree != null) && available(project));
    }
    public synchronized String key() { return projects.selectedKey(); }
    public synchronized void requireWorkspaceAvailable() throws IOException {
        ProjectRegistry.Project project = projects.selected();
        if (project == null) {
            if ((!generalRoot.isDirectory() && !generalRoot.mkdirs()) || !generalRoot.canRead())
                throw new IOException(t("Could not open the Codex workspace."));
            safeGeneralRoot();
            return;
        }
        if (project != null) {
            try {
                if (own(project) ? !available(project) : tree == null || !available(project) || !query(documentUri(tree)).directory())
                    throw new IOException(t("Cannot open the work folder."));
            } catch (Exception e) {
                tree = null;
                throw new IOException(t("Cannot access this project folder. Reconnect the folder in the project list."), e);
            }
        }
    }
    /** Makes a project-relative mention reachable by Codex, copying SAF-only files into app storage. */
    synchronized JSONObject mention(String path, AttachmentStore attachments) throws Exception {
        if (ownSelected()) {
            File value = local(path);
            if (!value.isFile()) throw new IOException(value.isDirectory() ? t("Folders cannot be attached to conversations.") : t("Cannot read the file."));
            return obj("name", value.getName(), "path", value.getAbsolutePath());
        }
        Node node = resolve(path);
        if (node.directory()) throw new IOException(t("Folders cannot be attached to conversations."));
        File direct = directDirectory();
        if (direct != null) {
            File local = new File(direct, path).getCanonicalFile();
            if (!local.getPath().startsWith(direct.getCanonicalPath() + File.separator) || !local.isFile())
                throw new IOException(t("Cannot read the file."));
            return obj("name", node.name, "path", local.getAbsolutePath());
        }
        try (InputStream in = context.getContentResolver().openInputStream(node.uri)) {
            if (in == null) throw new IOException(t("Cannot read the file."));
            JSONObject stored = attachments.store(in, node.name, node.mime);
            return obj("name", node.name, "path", stored.getString("path"));
        }
    }
    synchronized JSONObject image(String path, ImageStore images) throws Exception {
        if (ownSelected()) {
            File value = local(path);
            if (!value.isFile()) throw new IOException(t("Choose an image file."));
            try (InputStream in = new FileInputStream(value)) { return images.store(in, value.getName()); }
        }
        Node n = resolve(path);
        if (n.directory()) throw new IOException(t("Choose an image file."));
        try (InputStream in = context.getContentResolver().openInputStream(n.uri)) {
            if (in == null) throw new IOException(t("Cannot read the image file."));
            return images.store(in, n.name);
        }
    }
    /** Primary-storage document trees have a documented volume:relative-path ID. */
    public synchronized File directDirectory() {
        if (!workspace().optBoolean("available")) return null;
        if (ownSelected()) {
            try { return ownRoot(projects.selected()); }
            catch (IOException ignored) { return null; }
        }
        return directTreeDirectory(tree);
    }
    /** The folder of any project, or null when the device does not open it directly. */
    synchronized File directory(String key) {
        ProjectRegistry.Project project = projects.get(key);
        if (project == null ? !key.isBlank() : !available(project)) return null;
        try { return own(project) ? ownRoot(project) : directTreeDirectory(Uri.parse(project.uri)); }
        catch (IOException unsafe) { return null; }
    }

    /** Only registered and currently available project trees get a Linux filesystem path. */
    synchronized Set<File> codexDirectories() {
        Set<File> dirs = new LinkedHashSet<>();
        dirs.add(generalRoot);
        JSONArray entries = projects();
        for (int i = 0; i < entries.length(); i++) {
            JSONArray bindings = entries.optJSONObject(i).optJSONArray("bindings");
            for (int j = 0; j < bindings.length(); j++) {
                JSONObject binding = bindings.optJSONObject(j);
                if (!binding.optBoolean("available")) continue;
                File dir = directory(binding.optString("key"));
                if (dir != null) dirs.add(dir);
            }
        }
        return dirs;
    }

    private static File directTreeDirectory(Uri tree) {
        if (tree == null || !"com.android.externalstorage.documents".equals(tree.getAuthority())) return null;
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            int separator = id.indexOf(':');
            if (separator < 0) return null;
            String volume = id.substring(0, separator), relative = id.substring(separator + 1);
            WorkspacePath.segments(relative);
            File root;
            if (volume.equals("primary")) root = Environment.getExternalStorageDirectory().getCanonicalFile();
            else if (volume.equals("home")) root = new File(Environment.getExternalStorageDirectory(), "Documents").getCanonicalFile();
            else if (volume.matches("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) root = new File("/storage", volume).getCanonicalFile();
            // PC build: a Windows drive letter is the volume. Android never uses '\\' as its separator.
            else if (File.separatorChar == '\\' && volume.matches("[A-Za-z]")) root = new File(volume + ":\\").getCanonicalFile();
            else return null;
            File folder = new File(root, relative).getCanonicalFile();
            // A filesystem or drive root already ends in the separator.
            String inside = root.getPath().endsWith(File.separator) ? root.getPath() : root.getPath() + File.separator;
            if (!(folder.equals(root) || folder.getPath().startsWith(inside))) return null;
            return folder.isDirectory() && folder.canRead() ? folder : null;
        } catch (Exception ignored) { return null; }
    }
    private void requireTree() throws IOException {
        requireWorkspaceAvailable();
        if (tree == null) throw new IOException(t("Choose a work folder first."));
    }

    /** The app keeps the files of chats without a project and of projects that were created in it. Everything else is a folder the user gave access to. */
    private static final String OWN = "app:";
    private static boolean own(ProjectRegistry.Project project) { return project == null || project.uri.startsWith(OWN); }
    private boolean ownSelected() { return own(projects.selected()); }
    private File ownRoot(ProjectRegistry.Project project) throws IOException {
        if (project == null) return safeGeneralRoot();
        String folder = project.uri.substring(OWN.length()); WorkspacePath.checkName(folder);
        return new File(context.getFilesDir().getCanonicalFile(), "projects/" + folder);
    }
    private boolean generalAvailable() {
        try { return generalRoot.isDirectory() && generalRoot.canRead() && safeGeneralRoot().isDirectory(); }
        catch (IOException ignored) { return false; }
    }
    private File safeGeneralRoot() throws IOException {
        if (Files.isSymbolicLink(generalRoot.toPath()))
            throw new IOException(t("The Codex workspace folder cannot be a symbolic link."));
        File files = context.getFilesDir().getCanonicalFile(), root = generalRoot.getCanonicalFile();
        if (!root.getPath().startsWith(files.getPath() + File.separator))
            throw new IOException(t("The Codex workspace folder path is invalid."));
        return root;
    }
    private File local(String path) throws IOException {
        List<String> segments = WorkspacePath.segments(path);
        File root = ownRoot(projects.selected());
        File unresolved = root;
        for (String segment : segments) {
            unresolved = new File(unresolved, segment);
            if (Files.isSymbolicLink(unresolved.toPath())) throw new IOException(t("Symbolic links cannot be opened in the file viewer."));
        }
        File value = unresolved.getCanonicalFile();
        if (!(value.equals(root) || value.getPath().startsWith(root.getPath() + File.separator)))
            throw new IOException(t("Only paths inside the Codex workspace can be used."));
        return value;
    }
    private JSONObject localJson(File value, String path) throws IOException {
        boolean directory = value.isDirectory();
        String mime = directory ? Document.MIME_TYPE_DIR : Files.probeContentType(value.toPath());
        if (mime == null) mime = "application/octet-stream";
        return obj("name", value.getName(), "path", path, "directory", directory, "mime", mime,
            "size", directory ? 0 : value.length(), "modified", value.lastModified());
    }
    private List<File> localChildren(File parent) throws IOException {
        if (!parent.isDirectory()) throw new IOException(t("Not a folder."));
        File[] values = parent.listFiles();
        if (values == null) throw new IOException(t("Cannot open the folder."));
        if (values.length > 5000) throw new IOException(t("This folder has more than 5,000 items. Choose a smaller folder."));
        ArrayList<File> result = new ArrayList<>(Arrays.asList(values));
        result.sort(Comparator.comparing((File value) -> Files.isSymbolicLink(value.toPath()) || !value.isDirectory())
            .thenComparing(value -> value.getName().toLowerCase(Locale.ROOT)));
        return result;
    }
    private byte[] localBytes(File value, int limit) throws IOException {
        if (!value.isFile()) throw new IOException(value.isDirectory() ? t("A folder cannot be opened as text.") : t("File not found."));
        if (value.length() > limit) throw new IOException(t("File size limit exceeded (") + (limit / 1024 / 1024) + " MiB).");
        byte[] data = Files.readAllBytes(value.toPath());
        if (data.length > limit) throw new IOException(t("File size limit exceeded."));
        return data;
    }
    private Node query(Uri uri) throws IOException {
        try (Cursor c = context.getContentResolver().query(uri, COLUMNS, null, null, null)) {
            if (c == null || !c.moveToFirst()) throw new FileNotFoundException(t("File not found."));
            return new Node(uri, c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getInt(5));
        }
    }
    private Node root() throws IOException {
        requireTree();
        return query(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)));
    }
    private List<Node> children(Node parent) throws IOException {
        if (!parent.directory()) throw new IOException(t("Not a folder."));
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.id);
        ArrayList<Node> result = new ArrayList<>();
        try (Cursor c = context.getContentResolver().query(children, COLUMNS, null, null, null)) {
            if (c == null) throw new IOException(t("Cannot open the folder."));
            while (c.moveToNext()) {
                if (result.size() >= 5000) throw new IOException(t("This folder has more than 5,000 items. Choose a smaller folder."));
                result.add(new Node(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)),
                    c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getInt(5)));
            }
        }
        result.sort(Comparator.comparing((Node n) -> !n.directory()).thenComparing(n -> n.name.toLowerCase(Locale.ROOT)));
        return result;
    }
    /** Finds an item. Links are not followed where the device opens the folder directly: they may lead out of the project. */
    private Node resolve(String path) throws IOException { return resolve(path, false); }
    /** With {@code link}, the item may be a link itself, but not lie behind one. */
    private Node resolve(String path, boolean link) throws IOException {
        Node n = root();
        File direct = directDirectory();
        if (direct != null) dev.mobilecodex.app.core.LocalFileLink.checkDirect(direct, link ? WorkspacePath.parent(path) : path);
        for (String segment : WorkspacePath.segments(path)) {
            Node found = null;
            for (Node child : children(n)) {
                if (child.name.equals(segment)) {
                    if (found != null) throw new IOException(t("Multiple items have the same name: ") + segment);
                    found = child;
                }
            }
            if (found == null) throw new FileNotFoundException(t("File not found: ") + path);
            n = found;
        }
        return n;
    }
    private boolean linked(String path) {
        File direct = directDirectory();
        return direct != null && Files.isSymbolicLink(new File(direct, path).toPath());
    }
    boolean exists(String path) throws IOException {
        if (ownSelected()) return localExists(path);
        try { resolve(path); return true; } catch (FileNotFoundException e) { return false; }
    }
    public synchronized JSONObject list(String path) throws IOException {
        if (ownSelected()) {
            JSONArray entries = new JSONArray();
            File parent = local(path);
            for (File value : localChildren(parent)) {
                String childPath = path.isEmpty() ? value.getName() : path + "/" + value.getName();
                // Resolve through the canonical boundary before exposing an entry.
                try { entries.put(localJson(local(childPath), childPath)); }
                catch (IOException ignored) { }
            }
            return obj("path", path, "entries", entries);
        }
        JSONArray entries = new JSONArray();
        for (Node n : children(resolve(path))) if (!linked(child(path, n.name))) entries.put(n.json(child(path, n.name)));
        return obj("path", path, "entries", entries);
    }
    public synchronized JSONObject search(String text) throws IOException {
        if (text == null || text.isBlank()) throw new IllegalArgumentException(t("Enter a search term."));
        if (ownSelected()) return searchLocal(text);
        String needle = text.toLowerCase(Locale.ROOT);
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add("");
        HashSet<String> seen = new HashSet<>();
        JSONArray results = new JSONArray();
        int visited = 0;
        while (!queue.isEmpty() && visited < 3000 && results.length() < 200) {
            String path = queue.remove();
            Node parent = resolve(path);
            if (!seen.add(parent.id)) continue;
            for (Node n : children(parent)) {
                if (++visited > 3000) break;
                String childPath = child(path, n.name);
                if (linked(childPath)) continue;
                if (n.name.toLowerCase(Locale.ROOT).contains(needle)) results.put(n.json(childPath));
                if (n.directory() && WorkspacePath.segments(childPath).size() < 32) queue.add(childPath);
                if (results.length() >= 200) break;
            }
        }
        return obj("entries", results, "truncated", !queue.isEmpty() || visited >= 3000 || results.length() >= 200);
    }
    private JSONObject searchLocal(String text) throws IOException {
        String needle = text.toLowerCase(Locale.ROOT);
        ArrayDeque<String> queue = new ArrayDeque<>(); queue.add("");
        HashSet<String> seen = new HashSet<>(); JSONArray results = new JSONArray(); int visited = 0;
        while (!queue.isEmpty() && visited < 3000 && results.length() < 200) {
            String path = queue.remove(); File parent = local(path);
            if (!seen.add(parent.getCanonicalPath())) continue;
            for (File child : localChildren(parent)) {
                if (++visited > 3000) break;
                String childPath = path.isEmpty() ? child.getName() : path + "/" + child.getName();
                File bounded;
                try { bounded = local(childPath); } catch (IOException ignored) { continue; }
                if (child.getName().toLowerCase(Locale.ROOT).contains(needle)) results.put(localJson(bounded, childPath));
                if (bounded.isDirectory() && WorkspacePath.segments(childPath).size() < 32) queue.add(childPath);
                if (results.length() >= 200) break;
            }
        }
        return obj("entries", results, "truncated", !queue.isEmpty() || visited >= 3000 || results.length() >= 200);
    }
    private byte[] bytes(Node n, int limit) throws IOException {
        if (n.directory()) throw new IOException(t("A folder cannot be opened as text."));
        if (n.size > limit) throw new IOException(t("File size limit exceeded (") + (limit / 1024 / 1024) + " MiB).");
        try (InputStream in = context.getContentResolver().openInputStream(n.uri); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IOException(t("Cannot read the file."));
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > limit) throw new IOException(t("File size limit exceeded."));
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }
    private String decode(byte[] data) throws IOException {
        try {
            String value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
            if (value.indexOf('\0') >= 0) throw new IOException(t("Not a text file."));
            return value;
        } catch (CharacterCodingException e) { throw new IOException(t("Only UTF-8 text files can be edited.")); }
    }
    /** Resolve a clicked link within the existing project grant, never via an external intent. */
    synchronized InputStream artifact(String path)throws IOException{
        File direct=directDirectory();
        if(direct!=null)dev.mobilecodex.app.core.LocalFileLink.checkDirect(direct,path);
        if(ownSelected())return new FileInputStream(local(path));
        Node node=resolve(path);
        InputStream in=context.getContentResolver().openInputStream(node.uri);
        if(in==null)throw new FileNotFoundException(path);
        return in;
    }
    synchronized JSONObject localLink(String value) throws Exception {
        requireWorkspaceAvailable();
        String path = dev.mobilecodex.app.core.LocalFileLink.relative(value,directDirectory());
        boolean directory;
        if (ownSelected()) {
            File file=local(path);
            if (!file.isDirectory()&&!file.isFile()) throw new FileNotFoundException(t("File not found."));
            directory=file.isDirectory();
        } else {
            File direct=directDirectory();
            if(direct!=null) dev.mobilecodex.app.core.LocalFileLink.checkDirect(direct,path);
            directory=resolve(path).directory();
        }
        if(!directory&&Artifacts.kind(path).equals("Other"))
            throw new IOException(t("This file type cannot be opened directly."));
        return obj("path",path,"directory",directory);
    }
    public synchronized JSONObject read(String path) throws IOException {
        if (ownSelected()) {
            byte[] data = localBytes(local(path), TEXT_LIMIT);
            return obj("path", path, "content", decode(data), "sha256", WorkspacePath.hash(data));
        }
        byte[] data = bytes(resolve(path), TEXT_LIMIT);
        return obj("path", path, "content", decode(data), "sha256", WorkspacePath.hash(data));
    }
    /** Finds text inside files. A folder the device can open directly is walked as files, others through their provider. */
    public synchronized JSONObject grep(JSONObject args) throws IOException {
        ToolArgs.check(ToolCatalog.find("mobile_grep"), args);
        requireWorkspaceAvailable();
        String path = args.optString("path");
        if (path.equals(".") || path.equals("./")) path = "";
        TextSearch search = new TextSearch(args.optString("query"), args.optBoolean("regex"), args.optBoolean("ignore_case"), args.optString("glob"));
        File root = directDirectory();
        if (root != null) {
            for (String segment : WorkspacePath.segments(path)) {
                root = new File(root, segment);
                if (Files.isSymbolicLink(root.toPath())) throw new IOException(t("Symbolic links cannot be searched."));
            }
            if (!root.exists()) throw new FileNotFoundException(t("File not found: ") + path);
        }
        ArrayDeque<Map.Entry<String, Object>> pending = new ArrayDeque<>();
        pending.add(Map.entry(path, root != null ? root : resolve(path)));
        for (int visited = 0; !pending.isEmpty() && !search.full(); visited++) {
            if (visited >= GREP_LIMIT) { search.truncated = true; break; }
            Map.Entry<String, Object> next = pending.remove();
            String at = next.getKey();
            if (next.getValue() instanceof File file) {
                if (Files.isSymbolicLink(file.toPath())) continue;
                File[] children = file.isDirectory() ? file.listFiles() : null;
                if (children != null) {
                    Arrays.sort(children);
                    for (File child : children) if (!TextSearch.SKIPPED.contains(child.getName())) pending.add(Map.entry(child(at, child.getName()), child));
                } else if (file.isFile() && file.length() <= TEXT_LIMIT && search.wants(at)) grepFile(search, at, () -> localBytes(file, TEXT_LIMIT));
            } else if (next.getValue() instanceof Node node) {
                if (node.directory()) { for (Node child : children(node)) if (!TextSearch.SKIPPED.contains(child.name)) pending.add(Map.entry(child(at, child.name), child)); }
                else if (node.size <= TEXT_LIMIT && search.wants(at)) grepFile(search, at, () -> bytes(node, TEXT_LIMIT));
            }
        }
        return obj("matches", search.matches, "truncated", search.truncated);
    }
    private static String child(String parent, String name) { return parent.isEmpty() ? name : parent + "/" + name; }
    private interface Source { byte[] read() throws IOException; }
    /** A file that is unreadable or not text has no matches; it must not end the search. */
    private void grepFile(TextSearch search, String path, Source source) {
        String text;
        try { text = decode(source.read()); } catch (IOException ignored) { return; }
        search.add(path, text);
    }
    public synchronized Mutation prepare(String operation, JSONObject args) throws Exception {
        for (String name : List.of("path", "name", "destination")) for (String segment : WorkspacePath.segments(args.optString(name))) if (WorkspacePath.git(segment))
            throw new IOException(t("Files inside .git cannot be changed with file tools."));
        if (operation.equals("mobile_edit")) {
            // The version of the text that was just read guards the write, so a change in between is refused.
            ToolArgs.check(ToolCatalog.find(operation), args);
            JSONObject now = read(args.getString("path"));
            return prepare("mobile_write", obj("path", args.getString("path"), "expectedSha256", now.getString("sha256"),
                "content", TextEdit.apply(args.getString("path"), now.getString("content"), args.getString("old_string"),
                    args.getString("new_string"), args.optBoolean("replace_all"))));
        }
        if (ownSelected()) return prepareLocal(operation, args);
        requireTree();
        String path = args.getString("path");
        WorkspacePath.segments(path);
        if (path.isEmpty()) throw new IOException(t("The work folder itself cannot be changed."));
        Node n = null;
        byte[] before = null;
        String title;
        String preview = path;
        if (operation.equals("mobile_create") || operation.equals("mobile_mkdir")) {
            if (exists(path)) throw new IOException(t("A file or folder with this name already exists."));
            if (!resolve(WorkspacePath.parent(path)).directory()) throw new IOException(t("The parent folder does not exist."));
            title = operation.equals("mobile_create") ? t("Create file") : t("Create folder");
        } else {
            n = resolve(path, operation.equals("mobile_delete"));
            title = switch (operation) {
                case "mobile_write" -> t("Edit file");
                case "mobile_delete" -> t("Delete file");
                case "mobile_rename" -> t("Rename");
                case "mobile_move" -> t("Move file");
                default -> throw new IOException(t("Unsupported operation."));
            };
        }
        if (operation.equals("mobile_write")) {
            before = bytes(n, TEXT_LIMIT);
            WorkspacePath.requireVersion(args.getString("expectedSha256"), before);
            preview += t("\n\nCurrent content\n") + excerpt(decode(before)) + t("\n\nNew content\n") + excerpt(args.getString("content"));
        }
        if (operation.equals("mobile_create")) preview += "\n\n" + excerpt(args.getString("content"));
        if (operation.equals("mobile_create") || operation.equals("mobile_write")) {
            if (args.getString("content").getBytes(StandardCharsets.UTF_8).length > TEXT_LIMIT)
                throw new IOException(t("Text can be saved up to 1 MiB."));
        }
        if (operation.equals("mobile_delete")) {
            boolean link = linked(path);
            if (!link && !n.directory() && n.size <= BACKUP_LIMIT) before = bytes(n, BACKUP_LIMIT);
            preview += link ? t("\n\nThis removes the link only, not what it leads to.") : n.directory() ? t("\n\nThis deletes the folder and its files. A recovery copy of the entire folder will not be created.") :
                before != null ? t("\n\nA recovery copy will be kept inside the app before deletion.") : t("\n\nThis large file will be deleted without a recovery copy.");
        }
        if (operation.equals("mobile_rename")) {
            String name = args.getString("name"); WorkspacePath.checkName(name);
            String parent = WorkspacePath.parent(path);
            String target = parent.isEmpty() ? name : parent + "/" + name;
            if (exists(target)) throw new IOException(t("An item with this name already exists."));
            preview += "\n→ " + target;
        }
        if (operation.equals("mobile_move")) {
            String destination = args.getString("destination"); WorkspacePath.segments(destination);
            if (destination.equals(path) || destination.startsWith(path + "/")) throw new IOException(t("Cannot move a folder into itself."));
            if (!resolve(destination).directory()) throw new IOException(t("The destination is not a folder."));
            if ((n.flags & Document.FLAG_SUPPORTS_MOVE) == 0) throw new IOException(t("This storage provider does not support moving files."));
            String target = destination.isEmpty() ? n.name : destination + "/" + n.name;
            if (exists(target)) throw new IOException(t("An item with this name exists in the destination folder."));
            preview += "\n→ " + target;
        }
        return new Mutation(operation, parse(args.toString()), tree.toString(), n == null ? "" : n.id,
            n == null ? 0 : n.modified, before, title, preview);
    }
    private String localScope() throws IOException { return "local:" + ownRoot(projects.selected()).getPath(); }
    private boolean localExists(String path) throws IOException { return local(path).exists(); }
    /** Preflight recursive mutations so an ancestor cannot bypass .git or symlink protection. */
    private void requireSafeLocalTreeMutation(File root) throws IOException {
        ArrayDeque<File> pending = new ArrayDeque<>(); pending.add(root);
        int visited = 0;
        while (!pending.isEmpty()) {
            File value = pending.remove();
            if (++visited > 10_000) throw new IOException(t("More than 10,000 items cannot be changed at once."));
            if (Files.isSymbolicLink(value.toPath()))
                throw new IOException(t("Folders containing symbolic links cannot be changed with file tools."));
            if (WorkspacePath.git(value.getName()))
                throw new IOException(t("Files inside .git cannot be changed with file tools."));
            if (!value.isDirectory()) continue;
            File[] children = value.listFiles();
            if (children == null) throw new IOException(t("Cannot open the folder."));
            pending.addAll(Arrays.asList(children));
        }
    }
    private Mutation prepareLocal(String operation, JSONObject args) throws Exception {
        requireWorkspaceAvailable();
        String path = args.getString("path");
        if (path.isEmpty()) throw new IOException(t("The work folder itself cannot be changed."));
        File value = local(path); byte[] before = null; String title; String preview = path;
        if (operation.equals("mobile_create") || operation.equals("mobile_mkdir")) {
            if (value.exists()) throw new IOException(t("A file or folder with this name already exists."));
            if (!local(WorkspacePath.parent(path)).isDirectory()) throw new IOException(t("The parent folder does not exist."));
            title = operation.equals("mobile_create") ? t("Create file") : t("Create folder");
        } else {
            if (!value.exists()) throw new FileNotFoundException(t("File not found: ") + path);
            title = switch (operation) {
                case "mobile_write" -> t("Edit file");
                case "mobile_delete" -> t("Delete file");
                case "mobile_rename" -> t("Rename");
                case "mobile_move" -> t("Move file");
                default -> throw new IOException(t("Unsupported operation."));
            };
        }
        if (operation.equals("mobile_write")) {
            before = localBytes(value, TEXT_LIMIT);
            WorkspacePath.requireVersion(args.getString("expectedSha256"), before);
            preview += t("\n\nCurrent content\n") + excerpt(decode(before)) + t("\n\nNew content\n") + excerpt(args.getString("content"));
        }
        if (operation.equals("mobile_create")) preview += "\n\n" + excerpt(args.getString("content"));
        if (operation.equals("mobile_create") || operation.equals("mobile_write")) {
            if (args.getString("content").getBytes(StandardCharsets.UTF_8).length > TEXT_LIMIT)
                throw new IOException(t("Text can be saved up to 1 MiB."));
        }
        if (operation.equals("mobile_delete")) {
            requireSafeLocalTreeMutation(value);
            if (value.isFile() && value.length() <= BACKUP_LIMIT) before = localBytes(value, BACKUP_LIMIT);
            preview += value.isDirectory() ? t("\n\nThis deletes the folder and its files. A recovery copy of the entire folder will not be created.") :
                before != null ? t("\n\nA recovery copy will be kept inside the app before deletion.") : t("\n\nThis large file will be deleted without a recovery copy.");
        }
        if (operation.equals("mobile_rename")) {
            requireSafeLocalTreeMutation(value);
            String name = args.getString("name"); WorkspacePath.checkName(name);
            String parent = WorkspacePath.parent(path), target = parent.isEmpty() ? name : parent + "/" + name;
            if (localExists(target)) throw new IOException(t("An item with this name already exists."));
            preview += "\n→ " + target;
        }
        if (operation.equals("mobile_move")) {
            requireSafeLocalTreeMutation(value);
            String destination = args.getString("destination"); WorkspacePath.segments(destination);
            if (destination.equals(path) || destination.startsWith(path + "/")) throw new IOException(t("Cannot move a folder into itself."));
            if (!local(destination).isDirectory()) throw new IOException(t("The destination is not a folder."));
            String target = destination.isEmpty() ? value.getName() : destination + "/" + value.getName();
            if (localExists(target)) throw new IOException(t("An item with this name exists in the destination folder."));
            preview += "\n→ " + target;
        }
        return new Mutation(operation, parse(args.toString()), localScope(), value.getCanonicalPath(),
            value.exists() ? value.lastModified() : 0, before, title, preview);
    }
    private String excerpt(String s) { return s.length() <= 6000 ? s : s.substring(0, 6000) + t("\n… (preview truncated)"); }
    public synchronized JSONObject commit(Mutation m) throws Exception {
        if (m.tree.startsWith("local:")) return commitLocal(m);
        requireTree();
        if (!tree.toString().equals(m.tree)) throw new IOException(t("The work folder changed. Request cancelled."));
        String path = m.args.getString("path");
        // Revalidate after the user has spent time reviewing the confirmation.
        Mutation now = prepare(m.operation, m.args);
        if (!now.documentId.equals(m.documentId) || now.modified != m.modified ||
            (m.before != null && !Arrays.equals(now.before, m.before)))
            throw new IOException(t("The file changed while you were reviewing it. Try again."));
        Node parent = resolve(WorkspacePath.parent(path));
        String recoveryId = "";
        if (m.before != null) recoveryId = backup(m, resolve(path).mime);
        switch (m.operation) {
            case "mobile_create", "mobile_mkdir" -> {
                String mime = m.operation.equals("mobile_mkdir") ? Document.MIME_TYPE_DIR : "text/plain";
                Uri created = DocumentsContract.createDocument(context.getContentResolver(), parent.uri, mime, WorkspacePath.name(path));
                if (created == null) throw new IOException(t("Could not create the item."));
                if (m.operation.equals("mobile_create")) write(created, m.args.getString("content").getBytes(StandardCharsets.UTF_8));
                path = WorkspacePath.parent(path).isEmpty() ? query(created).name : WorkspacePath.parent(path) + "/" + query(created).name;
            }
            case "mobile_write" -> write(resolve(path).uri, m.args.getString("content").getBytes(StandardCharsets.UTF_8));
            case "mobile_delete" -> {
                if (!DocumentsContract.deleteDocument(context.getContentResolver(), resolve(path, true).uri)) throw new IOException(t("Could not delete the item."));
            }
            case "mobile_rename" -> {
                Uri renamed = DocumentsContract.renameDocument(context.getContentResolver(), resolve(path).uri, m.args.getString("name"));
                if (renamed == null) throw new IOException(t("Could not rename the item."));
                String name = query(renamed).name; WorkspacePath.checkName(name);
                String parentPath = WorkspacePath.parent(path);
                path = parentPath.isEmpty() ? name : parentPath + "/" + name;
            }
            case "mobile_move" -> {
                String destination = m.args.getString("destination");
                Uri moved = DocumentsContract.moveDocument(context.getContentResolver(), resolve(path).uri, parent.uri, resolve(destination).uri);
                if (moved == null) throw new IOException(t("Could not move the item."));
                String name = query(moved).name; WorkspacePath.checkName(name);
                path = destination.isEmpty() ? name : destination + "/" + name;
            }
            default -> throw new IOException(t("Unsupported operation."));
        }
        if (!recoveryId.isEmpty()) {
            File metadata = new File(backups, recoveryId + ".json");
            JSONObject saved = parse(dev.mobilecodex.app.core.Utf8Files.read(metadata.toPath()));
            if (m.operation.equals("mobile_write")) saved.put("afterSha256", WorkspacePath.hash(bytes(resolve(path), TEXT_LIMIT)));
            else if (m.operation.equals("mobile_delete")) saved.put("afterMissing", true);
            saved.put("completed", true); dev.mobilecodex.app.core.Utf8Files.write(metadata.toPath(), saved.toString());
        }
        return obj("ok", true, "operation", m.operation, "path", path, "recoveryId", recoveryId);
    }
    private JSONObject commitLocal(Mutation m) throws Exception {
        requireWorkspaceAvailable();
        if (!ownSelected() || !localScope().equals(m.tree)) throw new IOException(t("The work folder changed. Request cancelled."));
        Mutation now = prepareLocal(m.operation, m.args);
        if (!now.documentId.equals(m.documentId) || now.modified != m.modified ||
                (m.before != null && !Arrays.equals(now.before, m.before)))
            throw new IOException(t("The file changed while you were reviewing it. Try again."));
        String path = m.args.getString("path"); File value = local(path); String recoveryId = "";
        if (m.before != null) recoveryId = backup(m, value.exists() && value.isDirectory() ? Document.MIME_TYPE_DIR :
            Optional.ofNullable(Files.probeContentType(value.toPath())).orElse("application/octet-stream"));
        switch (m.operation) {
            case "mobile_create" -> {
                Files.createFile(value.toPath());
                Files.write(value.toPath(), m.args.getString("content").getBytes(StandardCharsets.UTF_8));
            }
            case "mobile_mkdir" -> Files.createDirectory(value.toPath());
            case "mobile_write" -> Files.write(value.toPath(), m.args.getString("content").getBytes(StandardCharsets.UTF_8));
            case "mobile_delete" -> deleteLocal(value);
            case "mobile_rename" -> {
                File target = local(WorkspacePath.parent(path).isEmpty() ? m.args.getString("name") :
                    WorkspacePath.parent(path) + "/" + m.args.getString("name"));
                Files.move(value.toPath(), target.toPath()); path = WorkspacePath.parent(path).isEmpty()
                    ? target.getName() : WorkspacePath.parent(path) + "/" + target.getName();
            }
            case "mobile_move" -> {
                String destination = m.args.getString("destination");
                File target = local(destination.isEmpty() ? value.getName() : destination + "/" + value.getName());
                Files.move(value.toPath(), target.toPath()); path = destination.isEmpty() ? target.getName() : destination + "/" + target.getName();
            }
            default -> throw new IOException(t("Unsupported operation."));
        }
        if ((m.operation.equals("mobile_create") || m.operation.equals("mobile_write")) &&
                !Arrays.equals(localBytes(local(path), TEXT_LIMIT), m.args.getString("content").getBytes(StandardCharsets.UTF_8)))
            throw new IOException(t("Could not verify the saved content. Check the recovery copy."));
        if (!recoveryId.isEmpty()) {
            File metadata = new File(backups, recoveryId + ".json");
            JSONObject saved = parse(dev.mobilecodex.app.core.Utf8Files.read(metadata.toPath()));
            if (m.operation.equals("mobile_write")) saved.put("afterSha256", WorkspacePath.hash(localBytes(local(path), TEXT_LIMIT)));
            else if (m.operation.equals("mobile_delete")) saved.put("afterMissing", true);
            saved.put("completed", true); dev.mobilecodex.app.core.Utf8Files.write(metadata.toPath(), saved.toString());
        }
        return obj("ok", true, "operation", m.operation, "path", path, "recoveryId", recoveryId);
    }
    private void deleteLocal(File value) throws IOException {
        if (Files.isSymbolicLink(value.toPath())) throw new IOException(t("Symbolic links cannot be deleted."));
        if (value.isDirectory()) {
            File[] children = value.listFiles();
            if (children == null) throw new IOException(t("Cannot open the folder."));
            for (File child : children) deleteLocal(child);
        }
        Files.delete(value.toPath());
    }
    private void write(Uri uri, byte[] data) throws IOException {
        try (OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException(t("Cannot save the file."));
            out.write(data); out.flush();
        }
        if (!Arrays.equals(bytes(query(uri), TEXT_LIMIT), data)) throw new IOException(t("Could not verify the saved content. Check the recovery copy."));
    }
    private String backup(Mutation m, String mime) throws Exception {
        String id = UUID.randomUUID().toString();
        if (backups.getUsableSpace() < m.before.length + 10 * 1024 * 1024L) throw new IOException(t("Not enough space to save a recovery copy."));
        Files.write(new File(backups, id + ".bin").toPath(), m.before);
        JSONObject meta = obj("id", id, "tree", m.tree, "workspace", workspace().optString("name", label), "path", m.args.getString("path"),
            "mime", mime, "operation", m.operation, "timestamp", System.currentTimeMillis(), "sha256", WorkspacePath.hash(m.before));
        Files.write(new File(backups, id + ".json").toPath(), meta.toString().getBytes(StandardCharsets.UTF_8));
        return id;
    }
    public synchronized JSONArray recoveryList() throws Exception {
        JSONArray out = new JSONArray();
        File[] files = backups.listFiles((d, n) -> n.endsWith(".json"));
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        String scope = ownSelected() ? localScope() : tree == null ? "" : tree.toString();
        for (File f : files) {
            JSONObject meta = parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            if (!scope.isEmpty() && meta.optString("tree").equals(scope)) {
                meta.remove("tree"); out.put(meta);
            }
            if (out.length() >= 100) break;
        }
        return out;
    }
    private JSONObject recoveryMetadata(String id) throws Exception {
        requireWorkspaceAvailable();
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException(t("Invalid recovery item."));
        JSONObject meta = parse(dev.mobilecodex.app.core.Utf8Files.read(new File(backups, id + ".json").toPath()));
        String scope = ownSelected() ? localScope() : tree == null ? "" : tree.toString();
        if (scope.isEmpty() || !scope.equals(meta.optString("tree"))) throw new IOException(t("This recovery item belongs to a different project."));
        return meta;
    }
    public synchronized JSONObject previewRecovery(String id) throws Exception {
        JSONObject meta = recoveryMetadata(id); byte[] before = Files.readAllBytes(new File(backups, id + ".bin").toPath());
        WorkspacePath.requireVersion(meta.getString("sha256"), before);
        String path = meta.getString("path"), current = "", reason = "", currentHash = "";
        boolean localScope = meta.optString("tree").startsWith("local:");
        boolean present = localScope ? localExists(path) : exists(path), canRestore = meta.optBoolean("completed") && before.length <= TEXT_LIMIT;
        if (present) {
            byte[] after = localScope ? localBytes(local(path), TEXT_LIMIT) : bytes(resolve(path), TEXT_LIMIT);
            current = decode(after); currentHash = WorkspacePath.hash(after);
            if (!WorkspacePath.hash(after).equals(meta.optString("afterSha256"))) { canRestore = false; reason = t("The file changed afterwards. Save the copy elsewhere to compare."); }
        } else if (!meta.optBoolean("afterMissing")) { canRestore = false; reason = t("The current file is missing. Save the copy elsewhere."); }
        if (!meta.optBoolean("completed")) reason = t("This is an older copy or its completion status is unknown. You can save it elsewhere.");
        return obj("id", id, "path", path, "before", before.length <= TEXT_LIMIT ? decode(before) : t("[Copy larger than 1 MiB · save elsewhere to inspect]"), "after", current, "currentSha256", currentHash, "beforeExists", true, "afterExists", present,
            "canRestore", canRestore, "actionLabel", t("Restore this copy"), "note", reason.isEmpty() ? t("This copy was made just before editing or deletion. The current file will be checked again before restoration.") : reason);
    }
    public synchronized JSONObject recoveryMutation(String id) throws Exception {
        JSONObject preview = previewRecovery(id);
        if (!preview.getBoolean("canRestore")) throw new IOException(preview.optString("note", t("This copy cannot be restored automatically.")));
        String path = preview.getString("path");
        if (preview.getBoolean("afterExists")) return obj("operation", "mobile_write", "arguments", obj("path", path, "content", preview.getString("before"), "expectedSha256", preview.getString("currentSha256")));
        return obj("operation", "mobile_create", "arguments", obj("path", path, "content", preview.getString("before")));
    }
    /** Exports a backup to a fresh user-picked destination; never overwrites the source. */
    public synchronized void exportRecovery(String id, Uri destination) throws Exception {
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException(t("Invalid recovery item."));
        byte[] data = Files.readAllBytes(new File(backups, id + ".bin").toPath());
        JSONObject meta = parse(dev.mobilecodex.app.core.Utf8Files.read(new File(backups, id + ".json").toPath()));
        WorkspacePath.requireVersion(meta.getString("sha256"), data);
        try (OutputStream out = context.getContentResolver().openOutputStream(destination, "wt")) {
            if (out == null) throw new IOException(t("Cannot export the recovery copy."));
            out.write(data);
        }
    }
    public static final class Mutation {
        public final String operation, tree, documentId, title, preview;
        public final JSONObject args;
        public final long modified;
        public final byte[] before;
        Mutation(String operation, JSONObject args, String tree, String documentId, long modified, byte[] before, String title, String preview) {
            this.operation = operation; this.args = args; this.tree = tree; this.documentId = documentId;
            this.modified = modified; this.before = before; this.title = title; this.preview = preview;
        }
    }
    private static final class Node {
        final Uri uri;
        final String id, name, mime;
        final long size, modified;
        final int flags;
        Node(Uri uri, String id, String name, String mime, long size, long modified, int flags) {
            this.uri = uri; this.id = id; this.name = name; this.mime = mime; this.size = size; this.modified = modified; this.flags = flags;
        }
        boolean directory() { return Document.MIME_TYPE_DIR.equals(mime); }
        JSONObject json(String path) { return obj("name", name, "path", path, "directory", directory(), "mime", mime, "size", size, "modified", modified); }
    }
}
