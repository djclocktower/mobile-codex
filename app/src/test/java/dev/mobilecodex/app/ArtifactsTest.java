package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import java.util.*;
import java.util.zip.*;
import java.io.*;
import java.nio.file.Files;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=29,application=Application.class)
public class ArtifactsTest {
    @Test public void projectPreviewSearchHistoryAndZipRespectBoundaries()throws Exception{
        Context ctx=RuntimeEnvironment.getApplication();DocumentStore docs=new DocumentStore(ctx);
        File root=docs.directDirectory();root.mkdirs();
        String path=UUID.randomUUID()+".md";
        File note=new File(root,path);Files.write(note.toPath(),"original sample".getBytes());
        File secret=new File(root,".env");Files.write(secret.toPath(),"excluded".getBytes());
        Artifacts a=new Artifacts(ctx,docs);
        assertThrows(Exception.class,()->a.preview(obj("path","../x.md")));
        assertEquals(path,a.browse("original sample").getJSONArray("files").getJSONObject(0).getString("path"));
        assertEquals("Markdown",a.preview(obj("path",path)).getString("type"));
        Files.write(note.toPath(),"revised".getBytes());
        JSONObject v=a.preview(obj("path",path)).getJSONArray("versions").getJSONObject(0);
        assertEquals("original sample",a.preview(obj("path",path,"compare",v.getString("id"))).getString("old"));
        File archive=a.zip();
        try(ZipFile zip=new ZipFile(archive)){assertNotNull(zip.getEntry(path));assertNull(zip.getEntry(".env"));}
        note.delete();secret.delete();archive.delete();
    }
}
