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
public class EnsembleDeskTest {
    @Test public void reviewSignalsTolerateCommonFormatting(){
        for(String text:List.of("PASS","**PASS**","`PASS`","Pass.","# PASS\nLooks right","> PASS","PASS!"))
            assertEquals(text,"PASS",TeamPlan.signal(text));
        for(String text:List.of("FAIL","PASS - but one issue remains","I would not PASS this","PASSED?"))
            assertNotEquals(text,"PASS",TeamPlan.signal(text));
        assertEquals("AGREED",TeamPlan.signal("**Agreed.**\nWe converge on option B."));
    }
    @Test public void weightedDistributionIsSmoothAndRebalances()throws Exception{
        JSONObject credits=null;
        List<String> order=new ArrayList<>();
        for(int i=0;i<10;i++){
            credits=Workload.next(obj(),credits,Set.copyOf(Workload.IDS));order.add(credits.getString("chosen"));
        }
        assertEquals(6,Collections.frequency(order,"claude"));
        assertEquals(2,Collections.frequency(order,"codex"));
        assertEquals(2,Collections.frequency(order,"gemini"));
        assertEquals("gemini",Workload.next(obj(),credits,Set.of("gemini")).getString("chosen"));
        assertThrows(IllegalArgumentException.class,()->Workload.next(obj("weights",obj("claude",100)),null,Set.of("gemini")));
        assertThrows(IllegalArgumentException.class,()->Workload.next(obj("weights",obj("claude",80)),null,Set.of("claude")));
    }
    @Test public void debateEndsOnAgreementAndRejectsSmallBudgets(){
        List<String> ids=Workload.IDS;
        assertThrows(IllegalArgumentException.class,()->new TeamPlan(obj("mode","debate","budget",9),ids));
        TeamPlan plan=new TeamPlan(obj("mode","debate","budget",10),ids);
        assertTrue(plan.advance());
        for(String id:ids)plan.answer(id,"AGREED\nEvidence","msg");
        assertTrue(plan.advance());assertTrue(plan.reporting());
        assertFalse(plan.advance());
        assertFalse(plan.repeated("claude","Call the next reviewer @gemini"));
        assertTrue(plan.repeated("claude","CALL THE NEXT REVIEWER  @gemini"));
    }
    @Test public void interruptedTaskNeverReplaysAndDependenciesWaitForSuccess()throws Exception{
        JSONObject s=obj(),args=obj("text","test","arm",true,"retries",1,"team",obj());
        JSONObject first=TaskBoard.add(s,args,"key",100),second=TaskBoard.add(s,args.put("after",first.getString("id")).put("repeat",60),"key",100);
        first.put("status","running");TaskBoard.recover(s);
        assertNull(TaskBoard.due(s,200));assertEquals("interrupted",first.optString("status"));
        TaskBoard.change(s,first.getString("id"),"done","key",210);
        assertSame(second,TaskBoard.due(s,211));
        TaskBoard.retryBeforeDispatch(second,"test",220);assertNull(TaskBoard.due(s,230));
        TaskBoard.retryBeforeDispatch(second,"test",30221);assertEquals("failed",second.optString("status"));
        TaskBoard.finish(second,"completed","",40000);assertEquals(3640000,second.optLong("due"));
    }
    @Test public void notebookIsScopedAndSearchOnlyReturnsSelectedProject()throws Exception{
        Context ctx=RuntimeEnvironment.getApplication();
        Notebook n=new Notebook(ctx);String a=UUID.randomUUID().toString();
        for(String scope:List.of("project","global","decision","gemini"))n.edit(a,"p1",obj("scope",scope,"text","note-"+scope));
        assertEquals(1,n.list(a,"p2").length());assertEquals(0,n.list("other","p1").length());
        assertFalse(Notebook.context(n.list(a,"p1"),"claude").contains("note-gemini"));
        assertTrue(Notebook.context(n.list(a,"p1"),"gemini").contains("note-gemini"));
        JSONArray sessions=array(obj("workspaceKey","p1","messages",array(obj("text","Check the tolerance"))));
        assertEquals(0,Notebook.search(sessions,"p2","tolerance").length());
        assertEquals(1,Notebook.search(sessions,"p1","TOLERANCE").length());
    }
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
