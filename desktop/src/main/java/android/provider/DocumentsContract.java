package android.provider;

import android.content.ContentResolver;
import android.net.Uri;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

/**
 * Document URIs over ordinary folders. A document id is {@code volume:relative/path}, the
 * layout Android's own storage provider documents: {@code primary:} is the filesystem root
 * on Unix, and a drive letter is the volume on Windows.
 */
public final class DocumentsContract {
    private DocumentsContract() {}
    public static final String AUTHORITY = "com.android.externalstorage.documents";
    public static final class Document {
        private Document() {}
        public static final String COLUMN_DOCUMENT_ID = "document_id";
        public static final String COLUMN_DISPLAY_NAME = "_display_name";
        public static final String COLUMN_MIME_TYPE = "mime_type";
        public static final String COLUMN_SIZE = "_size";
        public static final String COLUMN_LAST_MODIFIED = "last_modified";
        public static final String COLUMN_FLAGS = "flags";
        public static final String MIME_TYPE_DIR = "vnd.android.document/directory";
        public static final int FLAG_SUPPORTS_WRITE = 1 << 1;
        public static final int FLAG_SUPPORTS_DELETE = 1 << 2;
        public static final int FLAG_DIR_SUPPORTS_CREATE = 1 << 3;
        public static final int FLAG_SUPPORTS_RENAME = 1 << 6;
        public static final int FLAG_SUPPORTS_MOVE = 1 << 8;
    }

    public static boolean isTreeUri(Uri uri) {
        List<String> path = uri.getPathSegments();
        return path.size() >= 2 && path.get(0).equals("tree");
    }
    public static String getTreeDocumentId(Uri uri) {
        if (!isTreeUri(uri)) throw new IllegalArgumentException("Not a tree URI");
        return uri.getPathSegments().get(1);
    }
    public static String getDocumentId(Uri uri) {
        List<String> path = uri.getPathSegments();
        if (path.size() >= 4 && path.get(0).equals("tree") && path.get(2).equals("document")) return path.get(3);
        if (path.size() >= 2 && path.get(0).equals("document")) return path.get(1);
        throw new IllegalArgumentException("Not a document URI");
    }
    public static boolean isChildrenUri(Uri uri) {
        List<String> path = uri.getPathSegments();
        return path.size() == 5 && path.get(0).equals("tree") && path.get(2).equals("document") && path.get(4).equals("children");
    }
    public static Uri buildTreeDocumentUri(String authority, String documentId) {
        return Uri.parse("content://" + authority + "/tree/" + Uri.encode(documentId));
    }
    public static Uri buildDocumentUriUsingTree(Uri tree, String documentId) {
        return Uri.parse("content://" + tree.getAuthority() + "/tree/" + Uri.encode(getTreeDocumentId(tree)) + "/document/" + Uri.encode(documentId));
    }
    public static Uri buildChildDocumentsUriUsingTree(Uri tree, String parentDocumentId) {
        return Uri.parse(buildDocumentUriUsingTree(tree, parentDocumentId) + "/children");
    }

    /** The tree URI for a folder the user chose on this computer. */
    public static Uri treeUri(File folder) throws IOException {
        return buildTreeDocumentUri(AUTHORITY, documentId(folder.getCanonicalFile()));
    }
    public static String documentId(File file) throws IOException {
        String path = file.getAbsolutePath();
        if (File.separatorChar == '\\') {
            if (!path.matches("[A-Za-z]:\\\\.*")) throw new IOException("Only folders on a lettered drive can be used: " + path);
            String relative = path.substring(3).replace('\\', '/');
            return Character.toUpperCase(path.charAt(0)) + ":" + trim(relative);
        }
        return "primary:" + trim(path.substring(1));
    }
    private static String trim(String relative) { return relative.endsWith("/") ? relative.substring(0, relative.length() - 1) : relative; }
    public static File file(String documentId) throws FileNotFoundException {
        int separator = documentId.indexOf(':');
        if (separator < 0) throw new FileNotFoundException(documentId);
        String volume = documentId.substring(0, separator), relative = documentId.substring(separator + 1);
        if (relative.startsWith("/") || relative.indexOf('\\') >= 0 || relative.indexOf('\0') >= 0) throw new FileNotFoundException(documentId);
        for (String part : relative.split("/", -1)) if (part.equals("..") || part.equals(".") || (part.isEmpty() && !relative.isEmpty())) throw new FileNotFoundException(documentId);
        if (File.separatorChar == '\\') {
            if (!volume.matches("[A-Za-z]")) throw new FileNotFoundException(documentId);
            return new File(volume + ":\\" + relative.replace('/', '\\'));
        }
        if (!volume.equals("primary")) throw new FileNotFoundException(documentId);
        return new File("/" + relative);
    }
    /** The file a tree-scoped document URI names; the document must be inside its tree. */
    public static File file(Uri uri) throws FileNotFoundException {
        if (!"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())) throw new FileNotFoundException(uri.toString());
        String id = getDocumentId(uri);
        if (isTreeUri(uri)) {
            String tree = getTreeDocumentId(uri);
            boolean inside = id.equals(tree) || id.startsWith(tree.endsWith(":") ? tree : tree + "/");
            if (!inside) throw new FileNotFoundException(uri.toString());
        }
        return file(id);
    }
    private static Uri sibling(Uri reference, File file) throws IOException {
        return isTreeUri(reference) ? buildDocumentUriUsingTree(reference, documentId(file))
            : Uri.parse("content://" + AUTHORITY + "/document/" + Uri.encode(documentId(file)));
    }

    public static Uri createDocument(ContentResolver resolver, Uri parent, String mimeType, String displayName) throws FileNotFoundException {
        File folder = file(parent);
        if (!folder.isDirectory() || !validName(displayName)) throw new FileNotFoundException(displayName);
        File created = new File(folder, displayName);
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) Files.createDirectory(created.toPath());
            else Files.createFile(created.toPath());
            return sibling(parent, created);
        } catch (IOException failure) { throw failed(failure); }
    }
    public static boolean deleteDocument(ContentResolver resolver, Uri document) throws FileNotFoundException {
        File target = file(document);
        if (!Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new FileNotFoundException(document.toString());
        try { deleteTree(target); return true; } catch (IOException failure) { return false; }
    }
    private static void deleteTree(File target) throws IOException {
        // Never descend through a link: only the link itself belongs to this folder.
        if (target.isDirectory() && !Files.isSymbolicLink(target.toPath())) {
            File[] children = target.listFiles();
            if (children == null) throw new IOException("Unreadable folder");
            for (File child : children) deleteTree(child);
        }
        Files.delete(target.toPath());
    }
    public static Uri renameDocument(ContentResolver resolver, Uri document, String displayName) throws FileNotFoundException {
        File source = file(document);
        if (!source.exists() || !validName(displayName)) throw new FileNotFoundException(displayName);
        File target = new File(source.getParentFile(), displayName);
        try {
            if (target.exists() && !Files.isSameFile(source.toPath(), target.toPath())) throw new IOException("An item with that name already exists");
            Files.move(source.toPath(), target.toPath());
            return sibling(document, target);
        } catch (IOException failure) { throw failed(failure); }
    }
    public static Uri moveDocument(ContentResolver resolver, Uri document, Uri sourceParent, Uri targetParent) throws FileNotFoundException {
        File source = file(document), folder = file(targetParent);
        if (!source.exists() || !folder.isDirectory()) throw new FileNotFoundException(document.toString());
        File target = new File(folder, source.getName());
        try {
            if (target.exists()) throw new IOException("An item with that name already exists");
            Files.move(source.toPath(), target.toPath());
            return sibling(targetParent, target);
        } catch (IOException failure) { throw failed(failure); }
    }
    private static boolean validName(String name) {
        return name != null && !name.isBlank() && !name.equals(".") && !name.equals("..") && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }
    private static FileNotFoundException failed(IOException failure) {
        FileNotFoundException result = new FileNotFoundException(failure.getMessage()); result.initCause(failure); return result;
    }
}
