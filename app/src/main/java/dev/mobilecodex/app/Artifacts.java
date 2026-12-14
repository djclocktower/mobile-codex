package dev.mobilecodex.app;

import android.content.Context;
import android.graphics.*;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import dev.mobilecodex.app.core.LocalFileLink;
import org.json.*;
import java.io.*;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;
import static dev.mobilecodex.app.core.Json.obj;

/** Read-only project browser. All reads resolve through the currently granted tree. */
final class Artifacts {
    private final Context context;
    private final DocumentStore docs;
    Artifacts(Context context,DocumentStore docs){this.context=context;this.docs=docs;}
    static String kind(String path){
        String p=path.toLowerCase(Locale.ROOT);
        if(p.matches(".*\\.(png|jpe?g|webp|gif|bmp|heic|heif|avif)"))return "Image";
        if(p.endsWith(".pdf"))return "PDF";
        if(p.endsWith(".xlsx"))return "Workbook";
        if(p.matches(".*\\.(csv|tsv)"))return "Table";
        if(p.matches(".*\\.(markdown|md)"))return "Markdown";
        return LocalFileLink.viewable(path)?"Text":"Other";
    }
    static boolean include(String name){
        String n=name.toLowerCase(Locale.ROOT);
        return !n.startsWith(".")&&!n.contains("\\")&&!n.contains("/")&&!n.contains(":")
            &&!Set.of("node_modules","id_rsa","id_ed25519","credentials.json","local.properties","secrets.json").contains(n)
            &&!n.matches(".*\\.(jks|keystore|p12|pem|key|pfx|env)");
    }
    private static long copy(InputStream in,OutputStream out,long limit)throws IOException{
        byte[] buffer=new byte[32768]; long count=0;
        for(int n;(n=in.read(buffer))!=-1;){
            if((count+=n)>limit)throw new IOException("File exceeds the size limit.");
            out.write(buffer,0,n);
        }
        return count;
    }
    private static byte[] read(InputStream in,long limit)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();copy(in,out,limit);return out.toByteArray();
    }
    private interface Visit { boolean accept(JSONObject file)throws Exception; }
    private boolean walk(int max,Visit visit)throws Exception{
        Deque<String> dirs=new ArrayDeque<>();dirs.add("");int scanned=0;
        while(!dirs.isEmpty()){
            JSONArray entries=docs.list(dirs.remove()).getJSONArray("entries");
            for(int i=0;i<entries.length();i++){
                JSONObject row=entries.getJSONObject(i);
                if(!include(row.getString("name")))continue;
                if(++scanned>max)return false;
                if(row.optBoolean("directory"))dirs.add(row.getString("path"));
                else if(!visit.accept(row))return false;
            }
        }
        return true;
    }
    JSONObject browse(String query)throws Exception{
        docs.requireWorkspaceAvailable();
        String needle=query.trim().toLowerCase(Locale.ROOT);
        JSONArray files=new JSONArray();int[] checked={0};
        boolean complete=walk(1500,row->{
            String path=row.getString("path"),type=kind(path);
            boolean match=path.toLowerCase(Locale.ROOT).contains(needle);
            if(!match&&Set.of("Text","Markdown","Table").contains(type)&&checked[0]++<150&&row.optLong("size")<=131072){
                try(InputStream in=docs.artifact(path)){
                    match=new String(read(in,131072),StandardCharsets.UTF_8).toLowerCase(Locale.ROOT).contains(needle);
                }catch(IOException unreadable){return true;}
            }
            if(match)files.put(row.put("type",type));
            return files.length()<350;
        });
        return obj("files",files,"limited",!complete||checked[0]>150);
    }
    File zip()throws Exception{
        docs.requireWorkspaceAvailable();
        File file=File.createTempFile("project-",".zip",context.getCacheDir());
        try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(file)))){
            long[] remaining={256L<<20};
            if(!walk(5000,row->{
                String path=row.getString("path");
                try(InputStream in=docs.artifact(path)){
                    ZipEntry entry=new ZipEntry(path);
                    if(row.optLong("modified")>0)entry.setTime(row.optLong("modified"));
                    zip.putNextEntry(entry);
                    remaining[0]-=copy(in,zip,remaining[0]);
                    zip.closeEntry();
                }
                return true;
            }))throw new IOException("Project exceeds 5,000 entries.");
            zip.finish();return file;
        }catch(Exception e){file.delete();throw e;}
    }
    private JSONObject workbook(InputStream input)throws Exception{
        JSONObject out=obj("type","Workbook");int count=0;long remaining=24L<<20;
        try(ZipInputStream z=new ZipInputStream(input)){
            for(ZipEntry e;(e=z.getNextEntry())!=null;){
                if(++count>500)throw new IOException("Workbook has too many entries.");
                String key=switch(e.getName()){
                    case "xl/worksheets/sheet1.xml" -> "sheet";
                    case "xl/sharedStrings.xml" -> "strings";
                    default -> "";
                };
                if(key.isEmpty())remaining-=copy(z,new OutputStream(){public void write(int b){} public void write(byte[] b,int off,int len){}},remaining);
                else{
                    byte[] bytes=read(z,Math.min(700000,remaining));remaining-=bytes.length;
                    String xml=new String(bytes,StandardCharsets.UTF_8);
                    if(xml.contains("<!DOCTYPE"))throw new IOException("Unsupported workbook.");
                    out.put(key,xml);
                }
                if(out.has("sheet")&&out.has("strings"))break;
            }
        }
        if(!out.has("sheet"))throw new IOException("No sheet1 preview available.");
        return out;
    }
    private static String encode(Bitmap b)throws IOException{
        if(b==null)throw new IOException("Image unavailable.");
        try{
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG,85,bytes);
            return "data:image/jpeg;base64,"+Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP);
        }finally{b.recycle();}
    }
    private JSONObject pdf(InputStream input,int number)throws Exception{
        File file=File.createTempFile("preview-",".pdf",context.getCacheDir());
        try{
            try(OutputStream out=new FileOutputStream(file)){copy(input,out,32L<<20);}
            try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY);
                PdfRenderer pdf=new PdfRenderer(fd);PdfRenderer.Page page=pdf.openPage(number)){
                float scale=1500f/Math.max(page.getWidth(),page.getHeight());
                Bitmap bitmap=Bitmap.createBitmap(Math.max(1,(int)(page.getWidth()*scale)),Math.max(1,(int)(page.getHeight()*scale)),Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(Color.WHITE);page.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return obj("type","PDF","image",encode(bitmap),"pages",pdf.getPageCount());
            }
        }finally{file.delete();}
    }
    private static String digest(String value)throws Exception{
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(hash,Base64.NO_WRAP|Base64.URL_SAFE|Base64.NO_PADDING);
    }
    private JSONObject versions(String path,String value,String compare)throws Exception{
        File root=new File(context.getFilesDir(),"ensemble-versions");
        if(!root.isDirectory()&&!root.mkdirs())throw new IOException("Version storage unavailable.");
        String prefix=digest(docs.key()+"\n"+path)+"-";
        File[] files=root.listFiles();JSONArray rows=new JSONArray();String old=null;
        boolean changed=true;
        if(files!=null){
            Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
            long size=0;
            for(File f:files){
                if((size+=f.length())>16000000){f.delete();continue;}
                if(!f.getName().startsWith(prefix))continue;
                if(changed&&rows.length()==0&&value.equals(new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8))){changed=false;continue;}
                if(rows.length()>=5){f.delete();continue;}
                if(f.getName().equals(compare))old=new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8);
                rows.put(obj("id",f.getName(),"time",f.lastModified()));
            }
        }
        if(changed)Files.write(new File(root,prefix+UUID.randomUUID()).toPath(),value.getBytes(StandardCharsets.UTF_8));
        return obj("versions",rows,"old",old);
    }
    JSONObject preview(JSONObject args)throws Exception{
        docs.requireWorkspaceAvailable();
        String path=LocalFileLink.relative(args.getString("path"),docs.directDirectory()),type=kind(path);
        try(InputStream in=docs.artifact(path)){
            if(type.equals("PDF"))return pdf(in,args.optInt("page"));
            if(type.equals("Workbook"))return workbook(in);
            if(type.equals("Image")){
                BitmapFactory.Options opts=new BitmapFactory.Options();opts.inJustDecodeBounds=true;
                BitmapFactory.decodeStream(in,null,opts);
                if(opts.outWidth<=0||opts.outHeight<=0)throw new IOException("Unsupported image.");
                opts.inJustDecodeBounds=false;opts.inSampleSize=1;
                while(Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize>1700)opts.inSampleSize*=2;
                try(InputStream raw=docs.artifact(path)){return obj("type",type,"image",encode(BitmapFactory.decodeStream(raw,null,opts)));}
            }
            if(type.equals("Other"))throw new IOException("Preview unavailable for this type.");
            String value=new String(read(in,256000),StandardCharsets.UTF_8);
            // Never keep snapshot copies of hidden or key files that browse and export also skip.
            if(!Arrays.stream(path.split("/")).allMatch(Artifacts::include))
                return obj("versions",new JSONArray()).put("type",type).put("text",value);
            return versions(path,value,args.optString("compare")).put("type",type).put("text",value);
        }
    }
}
