package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Texts.t;
import org.json.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;

/** Local file and hunk previews. Full-file restores keep the index; explicit hunk stage/unstage changes only the index. */
public final class ChangeReview {
    public interface Runner { byte[] run(File directory, List<String> args) throws Exception; }
    private static final int LIMIT = 8 * 1024 * 1024;
    private final File backups;
    private final Runner runner;
    private final LinkedHashMap<String, Preview> previews = new LinkedHashMap<>();
    private record Preview(File root, String path, byte[] expected, byte[] replacement, String head, String label, long time) {}
    public ChangeReview(File backups, Runner runner) { this.backups = backups; this.runner = runner; }
    private byte[] git(File root, String... args) throws Exception { return runner.run(root, Arrays.asList(args)); }
    private String head(File root) throws Exception {
        git(root, "rev-parse", "--is-inside-work-tree");
        try { return new String(git(root, "rev-parse", "--verify", "HEAD"), StandardCharsets.UTF_8).trim(); }
        catch (Exception unborn) { return ""; }
    }
    public JSONObject list(File root) throws Exception {
        String status = new String(git(root, "-c", "status.relativePaths=true", "status", "--porcelain=v1", "-z", "--untracked-files=all", "--no-renames", "--", "."), StandardCharsets.UTF_8);
        JSONArray entries = new JSONArray();
        for (String item : status.split("\u0000")) {
            if (item.length() < 4) continue;
            String path = item.substring(3);
            entries.put(obj("path", path, "status", item.substring(0, 2)));
        }
        return obj("entries", entries, "note", t("Compare Git HEAD with working files, including your own edits. Restoration changes file content only and preserves staging."));
    }
    public JSONObject preview(File root, String path) throws Exception {
        Path target = safe(root, path); byte[] current = read(target);
        String head = head(root); byte[] original = null;
        if (!head.isEmpty()) {
            String tree = new String(git(root, "ls-tree", "-z", head, "--", path), StandardCharsets.UTF_8);
            if (!tree.isEmpty()) {
                String[] fields = tree.substring(0, tree.indexOf('\t')).split(" ");
                if (!fields[0].equals("100644") && !fields[0].equals("100755")) throw new IOException(t("Only regular files can be restored. Inspect links and submodules in the terminal."));
                original = git(root, "cat-file", "blob", fields[2]);
            }
        }
        return remember(root, path, current, original, head, t("Restore HEAD content"));
    }
    // Git supplies every patch byte. UI receives only an opaque token and text.
    // Unlike the HEAD comparison, these hunks are relative to the index (or HEAD).
    private record HunkPreview(File root,String path,String kind,String head,String digest,String patch,String body,long time) {}
    private final LinkedHashMap<String,HunkPreview> hunkPreviews=new LinkedHashMap<>();
    private static final java.util.regex.Pattern HUNK=java.util.regex.Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*$");
    private static final int MAX_PATCH=1024*1024,MAX_HUNKS=80;
    private File hunkRoot(File root)throws Exception{
        File canonical=root.getCanonicalFile();
        String top=new String(git(canonical,"-c","core.fsmonitor=false","rev-parse","--show-toplevel"),StandardCharsets.UTF_8).replaceFirst("\\r?\\n$","");
        if(!canonical.equals(new File(top).getCanonicalFile()))
            throw new IOException(t("Select the Git repository root."));
        return canonical;
    }
    private byte[] hunkDiff(File root,String path,String kind)throws Exception{
        safe(root,path);
        if(!Set.of("staged","unstaged").contains(kind))throw new IOException(t("Invalid Git change type."));
        List<String> args=new ArrayList<>(List.of("-c","core.fsmonitor=false","-c","core.hooksPath=/dev/null","diff","--no-ext-diff","--no-textconv","--no-renames","--no-color","--full-index","--unified=3","--src-prefix=a/","--dst-prefix=b/","--output-indicator-new=+","--output-indicator-old=-","--output-indicator-context= "));
        if(kind.equals("staged"))args.add("--cached");
        args.add("--");args.add(path);
        byte[] result=runner.run(root,args);
        if(result.length>MAX_PATCH)throw new IOException(t("The diff is too large. Review it in the terminal."));
        return result;
    }
    private static String strictText(byte[] bytes)throws CharacterCodingException{
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }
    public JSONObject hunks(File root,String path,String kind)throws Exception{
        root=hunkRoot(root);Path target=safe(root,path);
        String revision=head(root);if(revision.isBlank())throw new IOException(t("Hunk operations require a Git project with an initial commit."));
        byte[] raw=hunkDiff(root,path,kind);
        // One current native preview set: bound cached patch memory and
        // invalidate tokens whenever the user requests a different diff.
        hunkPreviews.clear();
        String digest=hash(raw);
        JSONArray rows=new JSONArray();
        if(raw.length==0)return obj("path",path,"kind",kind,"hunks",rows);
        String diff=strictText(raw);String[] lines=diff.split("\n",-1);
        int first=-1;
        for(int i=0;i<lines.length;i++)if(HUNK.matcher(lines[i]).matches()){first=i;break;}
        // Only ordinary tracked text modifications. Never apply mode changes,
        // rename/copy, binary, symlink, new/deleted-file or multi-file patches.
        if(first!=4||!lines[0].startsWith("diff --git ")||
            !lines[1].matches("index [0-9a-f]+\\.\\.[0-9a-f]+ 100(?:644|755)")||
            !lines[2].startsWith("--- ")||!lines[3].startsWith("+++ ")||
            lines[2].equals("--- /dev/null")||lines[3].equals("+++ /dev/null"))
            return obj("path",path,"kind",kind,"hunks",rows,"note",t("Only changes to existing text files are supported."));
        String prefix=String.join("\n",Arrays.copyOfRange(lines,0,first))+"\n";
        List<String> bodies=new ArrayList<>();
        StringBuilder current=null;
        for(int i=first;i<lines.length-1;i++){
            String line=lines[i];
            if(HUNK.matcher(line).matches()){
                if(current!=null)bodies.add(current.toString());
                current=new StringBuilder();
            }else if(current==null||line.isEmpty()||" +-".indexOf(line.charAt(0))<0&&!line.equals("\\ No newline at end of file"))
                throw new IOException(t("Could not parse the Git hunk."));
            current.append(line).append('\n');
        }
        if(current!=null)bodies.add(current.toString());
        if(bodies.size()>MAX_HUNKS)throw new IOException(t("Too many hunks. Review them in the terminal."));
        byte[] working=kind.equals("unstaged")?read(target):null;
        for(String body:bodies){
            String token=UUID.randomUUID().toString();
            hunkPreviews.put(token,new HunkPreview(root,path,kind,revision,digest,prefix+body,body,System.currentTimeMillis()));
            boolean canRevert=false;
            if(working!=null&&working.length<=MAX_PATCH)try{reverseTextHunk(working,body);canRevert=true;}catch(Exception ignored){}
            rows.put(obj("token",token,"text",body,"canRevert",canRevert));
        }
        return obj("path",path,"kind",kind,"hunks",rows);
    }
    /** Apply the reverse of one exact LF/UTF-8 hunk to the original bytes.
     * Use the existing durable backup + compare-and-replace path for discards.
     * No fuzzy matching, newline normalization or binary writes. */
    static byte[] reverseTextHunk(byte[] bytes,String body)throws Exception{
        if(bytes==null||bytes.length>LIMIT)throw new IOException("Unsupported hunk");
        String text=strictText(bytes);
        if(text.indexOf('\r')>=0||text.indexOf('\0')>=0||(!text.isEmpty()&&!text.endsWith("\n"))||body.contains("\\ No newline at end of file"))
            throw new IOException("Unsupported hunk newline format");
        String[] parts=body.split("\n",-1);
        java.util.regex.Matcher header=HUNK.matcher(parts[0]);
        if(!header.matches())throw new IOException("Invalid hunk");
        int oldCount=header.group(2)==null?1:Integer.parseInt(header.group(2));
        int newStart=Integer.parseInt(header.group(3)),newCount=header.group(4)==null?1:Integer.parseInt(header.group(4));
        List<String> lines=new ArrayList<>();
        if(!text.isEmpty())lines.addAll(Arrays.asList(text.substring(0,text.length()-1).split("\n",-1)));
        int at=newCount==0?newStart:newStart-1;
        if(at<0||at>lines.size()||newCount>lines.size()-at)throw new IOException("Stale hunk");
        List<String> oldLines=new ArrayList<>(),newLines=new ArrayList<>();
        for(int i=1;i<parts.length-1;i++){
            String line=parts[i];if(line.isEmpty())throw new IOException("Invalid hunk");
            char op=line.charAt(0);String content=line.substring(1);
            if(content.indexOf('\r')>=0||content.indexOf('\0')>=0)throw new IOException("Unsupported hunk");
            if(op==' '||op=='-')oldLines.add(content);
            if(op==' '||op=='+')newLines.add(content);
            if(op!=' '&&op!='-'&&op!='+')throw new IOException("Invalid hunk");
        }
        if(oldLines.size()!=oldCount||newLines.size()!=newCount||!lines.subList(at,at+newCount).equals(newLines))
            throw new IOException("Stale hunk");
        lines.subList(at,at+newCount).clear();lines.addAll(at,oldLines);
        return (lines.isEmpty()?"":String.join("\n",lines)+"\n").getBytes(StandardCharsets.UTF_8);
    }
    public JSONObject applyHunk(File root,String token,String action)throws Exception{
        HunkPreview h=hunkPreviews.get(token);
        root=hunkRoot(root);
        if(h==null||!h.root.equals(root)||System.currentTimeMillis()-h.time>300000)
            throw new IOException(t("The preview expired or the project changed. Open it again."));
        if(!h.head.equals(head(root))||!h.digest.equals(hash(hunkDiff(root,h.path,h.kind))))
            throw new IOException(t("Git changes have changed since the preview. Reopen it."));
        if(action.equals("revert")&&h.kind.equals("unstaged")){
            byte[] expected=read(safe(root,h.path));
            if(expected==null||expected.length>MAX_PATCH)throw new IOException(t("The diff is too large. Review it in the terminal."));
            byte[] replacement=reverseTextHunk(expected,h.body);
            JSONObject preview=remember(root,h.path,expected,replacement,h.head,t("Revert selected hunk"));
            if(!h.digest.equals(hash(hunkDiff(root,h.path,h.kind))))throw new IOException(t("Git changes have changed since the preview. Reopen it."));
            JSONObject result=restore(root,preview.getString("token"));
            hunkPreviews.remove(token);
            return result;
        }
        if(!(action.equals("stage")&&h.kind.equals("unstaged")||action.equals("unstage")&&h.kind.equals("staged")))
            throw new IOException(t("Invalid Git change type."));
        Files.createDirectories(backups.toPath());
        Path patch=Files.createTempFile(backups.toPath(),"hunk-",".patch");
        try{
            Files.write(patch,h.patch.getBytes(StandardCharsets.UTF_8));
            List<String> args=new ArrayList<>(List.of("-c","core.hooksPath=/dev/null","-c","core.fsmonitor=false","apply","--cached","--whitespace=nowarn"));
            if(action.equals("unstage"))args.add("--reverse");
            List<String> check=new ArrayList<>(args);check.add("--check");check.add("--");check.add(patch.toString());
            runner.run(root,check);
            if(!h.head.equals(head(root))||!h.digest.equals(hash(hunkDiff(root,h.path,h.kind))))
                throw new IOException(t("Git changes have changed since the preview. Reopen it."));
            args.add("--");args.add(patch.toString());runner.run(root,args);
            hunkPreviews.remove(token);
            return obj("ok",true,"path",h.path,"action",action);
        }finally{Files.deleteIfExists(patch);}
    }
    private JSONObject remember(File root, String path, byte[] current, byte[] replacement, String head, String label) throws Exception {
        if ((current != null && current.length > LIMIT) || (replacement != null && replacement.length > LIMIT)) throw new IOException(t("Review files larger than 8 MiB in the terminal."));
        String token = UUID.randomUUID().toString();
        while (previews.size() >= 8) previews.remove(previews.keySet().iterator().next());
        previews.put(token, new Preview(root.getCanonicalFile(), path, current, replacement, head, label, System.currentTimeMillis()));
        String before = text(replacement), after = text(current);
        boolean limited = before.startsWith(t("[Binary file")) || after.startsWith(t("[Binary file")) || before.startsWith(t("[Large file")) || after.startsWith(t("[Large file"));
        return obj("token", token, "path", path, "before", before, "after", after, "beforeExists", replacement != null,
            "afterExists", current != null, "actionLabel", label, "canRestore", !Arrays.equals(current, replacement),
            "previewLimited", limited, "beforeSha256", hash(replacement), "afterSha256", hash(current),
            "note", t("The current file will be backed up first. Restoration stops if the file changes elsewhere. Git staging is unchanged."));
    }
    public JSONObject restore(File root, String token) throws Exception {
        Preview p = previews.get(token);
        if (p == null || !p.root.equals(root.getCanonicalFile()) || System.currentTimeMillis() - p.time > 300000) throw new IOException(t("The preview expired or the project changed. Open it again."));
        Path target = safe(root, p.path);
        if (p.head != null && !p.head.equals(head(root))) throw new IOException(t("Git HEAD changed. Review the changes again."));
        if (!Arrays.equals(read(target), p.expected)) throw new IOException(t("The file changed after preview. It was not overwritten."));
        if (Arrays.equals(p.expected, p.replacement)) throw new IOException(t("No changes to restore."));
        Files.createDirectories(backups.toPath()); String id = UUID.randomUUID().toString();
        if (p.expected != null) Files.write(new File(backups, id + ".bin").toPath(), p.expected, StandardOpenOption.CREATE_NEW);
        JSONObject meta = obj("id", id, "root", p.root.getPath(), "path", p.path, "timestamp", System.currentTimeMillis(),
            "existed", p.expected != null, "sha256", hash(p.expected), "expectedAfter", hash(p.replacement), "completed", false);
        File metadata = new File(backups, id + ".json"); save(metadata, meta);
        // Recheck after backup I/O as another application can edit this file independently.
        if (!Arrays.equals(read(safe(root, p.path)), p.expected)) throw new IOException(t("The file changed during backup. It was not overwritten."));
        if (p.replacement == null) Files.delete(target);
        else {
            if (!Files.isDirectory(target.getParent())) throw new IOException(t("The parent folder is missing. Restore the folder first."));
            Path stage = Files.createTempFile(target.getParent(), ".mobile-codex-restore-", ".tmp");
            try {
                Files.write(stage, p.replacement);
                if (Files.exists(target)) {
                    try { Files.setPosixFilePermissions(stage, Files.getPosixFilePermissions(target)); } catch (UnsupportedOperationException ignored) {}
                }
                if (!Arrays.equals(read(safe(root, p.path)), p.expected)) throw new IOException(t("The file changed. Please check again."));
                Files.move(stage, target, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(stage); }
        }
        if (!Arrays.equals(read(target), p.replacement)) throw new IOException(t("Could not verify restored content. Check the restoration copy."));
        meta.put("completed", true); save(metadata, meta); previews.remove(token);
        return obj("ok", true, "path", p.path, "backupId", id);
    }
    public JSONArray history(File root) throws Exception {
        JSONArray entries = new JSONArray(); File[] files = backups.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null) return entries;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (File file : files) {
            JSONObject item = parse(Utf8Files.read(file.toPath()));
            if (root.getCanonicalPath().equals(item.optString("root"))) { item.remove("root"); entries.put(item); }
        }
        return entries;
    }
    public JSONObject previewBackup(File root, String id) throws Exception {
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException(t("Invalid restoration record."));
        JSONObject item = parse(Utf8Files.read(new File(backups, id + ".json").toPath()));
        if (!root.getCanonicalPath().equals(item.optString("root"))) throw new IOException(t("This restoration record belongs to a different project."));
        String path = item.getString("path"); byte[] current = read(safe(root, path));
        if (!item.optBoolean("completed")) throw new IOException(t("Restoration did not finish. Check the saved copy in the terminal: ") + new File(backups, id + ".bin"));
        if (!hash(current).equals(item.getString("expectedAfter"))) throw new IOException(t("The file changed again after restoration. It will not be overwritten automatically."));
        byte[] saved = item.getBoolean("existed") ? Files.readAllBytes(new File(backups, id + ".bin").toPath()) : null;
        if (!hash(saved).equals(item.getString("sha256"))) throw new IOException(t("Restoration copy verification failed."));
        return remember(root, path, current, saved, null, t("Revert to content before restoration"));
    }
    private static void save(File file, JSONObject value) throws Exception { Utf8Files.write(file.toPath(), value.toString()); }
    private static String hash(byte[] data) { return data == null ? "missing" : WorkspacePath.hash(data); }
    private static String text(byte[] bytes) {
        if (bytes == null) return "";
        if (bytes.length > 1024 * 1024) return t("[Large file · ") + bytes.length + " bytes]";
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            return text.indexOf('\0') < 0 ? text : t("[Binary file · ") + bytes.length + " bytes]";
        } catch (CharacterCodingException e) { return t("[Binary file · ") + bytes.length + " bytes]"; }
    }
    private static byte[] read(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > LIMIT) throw new IOException(t("Only regular files up to 8 MiB can be restored from the preview."));
        try (InputStream input = Files.newInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] block = new byte[8192]; int n;
            while ((n = input.read(block)) != -1) { if (out.size() + n > LIMIT) throw new IOException(t("The file size changed.")); out.write(block, 0, n); }
            return out.toByteArray();
        }
    }
    private static Path safe(File root, String name) throws IOException {
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\0') >= 0) throw new IOException(t("Invalid file path."));
        Path base = root.getCanonicalFile().toPath(), current = base;
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git")) throw new IOException(t("Files outside the work folder or inside Git internals cannot be restored."));
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IOException(t("Restoration does not follow links."));
        }
        return current;
    }
}
