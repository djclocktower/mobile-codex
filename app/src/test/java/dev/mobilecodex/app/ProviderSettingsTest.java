package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.*;
import java.nio.file.*;
import static org.junit.Assert.*;
import static dev.mobilecodex.app.core.Json.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=29,application=Application.class)
public class ProviderSettingsTest {
    private Context context;
    private ProviderSettings settings;
    @Before public void setup(){
        context=RuntimeEnvironment.getApplication();
        context.getSharedPreferences("provider-defaults-v1",0).edit().clear().commit();
        settings=new ProviderSettings(context);
    }
    @After public void cleanup(){context.getSharedPreferences("provider-defaults-v1",0).edit().clear().commit();}
    @Test public void choicesAreKeptPerAgentNextToWhatAnOlderVersionStored()throws Exception{
        context.getSharedPreferences("provider-defaults-v1",0).edit().putBoolean("widgets",false).putString("local","{\"profiles\":[]}")
            .putString("defaults","{\"local\":{\"model\":\"k\"},\"claude\":{\"name\":\"Claude\",\"alias\":\"reviewer\",\"model\":\"old\",\"effort\":\"low\",\"fastMode\":false}}").commit();
        assertEquals("old",settings.preference("claude").getString("model"));
        settings.saveDefault("codex","m1","high",true);settings.saveDefault("claude","m2","low",true);
        ProviderSettings restored=new ProviderSettings(context);
        assertEquals("m1",restored.preference("codex").getString("model"));assertTrue(restored.preference("codex").getBoolean("fastMode"));
        assertEquals("m2",restored.preference("claude").getString("model"));assertFalse(restored.preference("claude").getBoolean("fastMode"));
        assertTrue(context.getSharedPreferences("provider-defaults-v1",0).getString("defaults","").contains("\"local\""));
        assertThrows(IOException.class,()->settings.saveDefault("agy","bad\nmodel","",false));assertEquals("",settings.preference("agy").getString("model"));
    }
    @Test public void cliInstructionsUseFixedFilesAndCompareBeforeSave()throws Exception{
        ProviderInstructions instructions=new ProviderInstructions(context);
        Path path=ProviderInstructions.target(context.getFilesDir(),"claude");
        Files.deleteIfExists(path);
        JSONObject start=instructions.read("claude");
        assertEquals("missing",start.getString("revision"));
        JSONObject saved=instructions.save("claude","Hello",start.getString("revision"));
        assertEquals("Hello",saved.getString("content"));
        assertThrows(IOException.class,()->instructions.save("claude","stale",start.getString("revision")));
        assertEquals("Hello",instructions.read("claude").getString("content"));
        assertThrows(IOException.class,()->ProviderInstructions.target(context.getFilesDir(),"../other"));
        Path outside=Files.createTempFile("instruction-outside",".md");
        try{
            Files.delete(path);Files.createSymbolicLink(path,outside);
            assertThrows(IOException.class,()->instructions.read("claude"));
        }finally{Files.deleteIfExists(path);Files.deleteIfExists(outside);}
    }
}
