package dev.mobilecodex.app.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.mobilecodex.app.core.Texts.t;

/** Only maps a literal decoded file path to an already-granted workspace. */
public final class LocalFileLink {
    private LocalFileLink() {}
    private static final Set<String> TEXT=Set.of("txt","md","markdown","log","csv","tsv","json","jsonl","xml","yaml","yml","toml","ini","cfg","conf","properties","html","htm","css","scss","js","jsx","mjs","cjs","ts","tsx","py","java","kt","kts","c","h","cpp","hpp","rs","go","rb","php","swift","sql","sh","bash","zsh","ps1","bat","gradle","dart","vue","svelte","r","lua","tex","svg","diff","patch","gitignore","gitattributes");
    private static final Set<String> IMAGE=Set.of("png","jpg","jpeg","webp","gif","bmp","heic","heif","avif");
    public static String relative(String value,File root) throws IOException {
        if(value==null||value.isBlank()||value.length()>4096||value.chars().anyMatch(c->c<32)||value.indexOf('\\')>=0||value.startsWith("//"))
            throw new IOException(t("Unsupported local path."));
        if(value.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*"))throw new IOException(t("Unsupported local path."));
        String path=value;
        if(path.startsWith("/")){
            if(root==null)throw new IOException(t("Only relative paths inside the selected folder are allowed."));
            String base=root.getCanonicalPath();
            if(path.equals(base))path="";
            else if(path.startsWith(base+File.separator))path=path.substring(base.length()+1);
            else throw new IOException(t("Only relative paths inside the selected folder are allowed."));
        } else if(path.startsWith("./")) path=path.substring(2);
        for(String part:WorkspacePath.segments(path))if(WorkspacePath.git(part))
            throw new IOException(t("Git internal files cannot be opened directly."));
        if(root!=null)checkDirect(root,path);
        return path;
    }
    public static void checkDirect(File root,String path)throws IOException{
        Path base=root.getCanonicalFile().toPath(),current=base;
        for(String part:WorkspacePath.segments(path)){
            current=current.resolve(part);
            if(Files.isSymbolicLink(current))throw new IOException(t("Symbolic links cannot be opened in the file viewer."));
        }
        // A Windows junction is no symbolic link but leads away just the same.
        if(!current.normalize().startsWith(base)||Files.exists(current)&&!current.toRealPath().startsWith(base.toRealPath()))throw new IOException(t("Only relative paths inside the selected folder are allowed."));
    }
    public static boolean viewable(String path){
        String name=WorkspacePath.name(path).toLowerCase(Locale.ROOT);
        if(Set.of("makefile","dockerfile","license","readme","copying","notice","gemfile","rakefile","cmakelists.txt").contains(name))return true;
        int dot=name.lastIndexOf('.');
        if(dot<0)return false;
        String ext=name.substring(dot+1);
        return TEXT.contains(ext)||IMAGE.contains(ext);
    }
}
