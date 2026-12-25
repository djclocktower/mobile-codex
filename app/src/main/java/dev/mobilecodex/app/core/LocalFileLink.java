package dev.mobilecodex.app.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.mobilecodex.app.core.Texts.t;

/** Only maps a literal decoded file path to an already-granted workspace. */
public final class LocalFileLink {
    private LocalFileLink() {}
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
}
