package dev.mobilecodex.app;

import android.content.Context;
import android.util.Base64;
import android.webkit.MimeTypeMap;
import dev.mobilecodex.app.core.LocalFileLink;
import dev.mobilecodex.app.core.WorkspacePath;
import org.json.JSONObject;
import java.io.*;
import java.util.Locale;
import java.util.Set;
import static dev.mobilecodex.app.core.Json.obj;

/** Resolve output links inside the project or the app's Linux guest, never the Android host. */
final class GeneratedFiles {
    private static final Set<String> OUTPUTS=Set.of("png","jpg","jpeg","webp","gif","bmp","avif","heic","heif","svg",
        "pdf","csv","tsv","txt","md","xlsx","docx","pptx","dxf","step","stp","glb","stl","obj","zip","mp4","webm","mov","mp3","wav");
    private final Context context;
    private final DocumentStore docs;
    GeneratedFiles(Context context,DocumentStore docs){this.context=context;this.docs=docs;}

    static String path(String raw)throws IOException{
        if(raw.startsWith("sandbox:/"))raw=raw.substring(8);
        else if(raw.startsWith("file:///"))raw=raw.substring(7);
        if(raw.startsWith("//")||raw.isBlank())throw new IOException("Invalid file link.");
        return raw;
    }
    static boolean guest(String path){return path.startsWith("/tmp/")||path.startsWith("/mnt/data/");}
    private static String extension(String path){return path.substring(path.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);}

    InputStream open(String path)throws IOException{
        docs.requireWorkspaceAvailable();
        File root=docs.directDirectory();
        if(guest(path)){
            if(!OUTPUTS.contains(extension(path)))throw new IOException("Unsupported Linux output format.");
            for(String part:WorkspacePath.segments(path.substring(1)))
                if(part.startsWith("."))throw new IOException("Hidden Linux files are unavailable.");
            for(String guest:new String[]{"rootfs","agent-rootfs"}){
                String relative=LocalFileLink.relative("linux/"+guest+path,context.getFilesDir());
                File candidate=new File(context.getFilesDir(),relative);
                if(candidate.isFile())return new FileInputStream(candidate);
            }
            // Some models prepend a sandbox prefix even when they wrote to the project.
            path=path.substring(path.startsWith("/tmp/")?5:10);
        }else if(path.startsWith("/workspace/"))path=path.substring(11);
        String relative=LocalFileLink.relative(path,root);
        try{return docs.artifact(relative);}
        catch(FileNotFoundException e){throw new IOException("File unavailable. Ask the team to save it in this project and resend the link.",e);}
    }

    JSONObject image(String path,ImageStore images)throws Exception{
        String name=new File(path).getName();
        try(InputStream in=open(path)){
            if(!extension(path).equals("svg"))return images.store(in,name);
            // Only the image element may display this data. Never insert SVG markup into chat.
            ByteArrayOutputStream data=new ByteArrayOutputStream();
            byte[] chunk=new byte[16384];int n;
            while((n=in.read(chunk))!=-1){
                if(data.size()+n>2097152)throw new IOException("SVG too large to preview. Save the original to view it.");
                data.write(chunk,0,n);
            }
            return obj("name",name,"svg",true,"url","data:image/svg+xml;base64,"+Base64.encodeToString(data.toByteArray(),Base64.NO_WRAP));
        }
    }
    JSONObject prepare(String path,AttachmentStore store)throws Exception{
        String type=MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension(path));
        try(InputStream in=open(path)){
            JSONObject file=store.store(in,new File(path).getName(),type);
            return obj("id",file.getString("id"),"name",file.getString("name"));
        }
    }
}
