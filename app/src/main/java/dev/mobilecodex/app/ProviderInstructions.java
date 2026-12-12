package dev.mobilecodex.app;
import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.*;
import org.json.JSONObject;
import dev.mobilecodex.app.core.WorkspacePath;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;

/** Actual global CLI files inside the private Linux guest. */
final class ProviderInstructions {
    private static final int LIMIT=64*1024;
    private final File files;
    ProviderInstructions(Context context){files=context.getFilesDir();}
    static Path target(File files,String provider)throws IOException{
        String relative=switch(provider){case "claude"->"linux/rootfs/root/mobile-codex/claude/.claude/CLAUDE.md";
            case "agy"->"linux/rootfs/root/mobile-codex/agy/.gemini/GEMINI.md";default->throw new IOException(t("Unsupported agent."));};
        Path base=files.getCanonicalFile().toPath(),path=base;
        for(String part:relative.split("/")){
            path=path.resolve(part);
            if(Files.isSymbolicLink(path))throw new IOException(t("Symbolic-link instruction files cannot be edited."));
        }
        if(!path.normalize().startsWith(base))throw new IOException("Invalid path");
        return path;
    }
    private static byte[] bytes(Path path)throws IOException{
        if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return null;
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>LIMIT)throw new IOException(t("Personal instructions can be saved up to 64 KiB."));
        try(InputStream in=Files.newInputStream(path);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buffer=new byte[4096];int n;while((n=in.read(buffer))!=-1){if(out.size()+n>LIMIT)throw new IOException("Instruction too large");out.write(buffer,0,n);}return out.toByteArray();
        }
    }
    JSONObject read(String provider)throws Exception{
        Path path=target(files,provider);byte[] raw=bytes(path);
        String content=raw==null?"":StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(raw)).toString();
        return obj("provider",provider,"content",content,"path",path.toString(),"revision",raw==null?"missing":WorkspacePath.hash(raw));
    }
    JSONObject save(String provider,String content,String revision)throws Exception{
        if(content.getBytes(StandardCharsets.UTF_8).length>LIMIT)throw new IOException(t("Personal instructions can be saved up to 64 KiB."));
        JSONObject current=read(provider);
        if(!current.getString("revision").equals(revision))throw new IOException(t("Instructions changed. Reload before saving."));
        Path path=target(files,provider);
        PersonalInstructions.writeAtomically(path.toFile(),content);
        return read(provider);
    }
}
