package dev.mobilecodex.app;
import android.app.Application;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=29,application=Application.class)
public class ObserversTest {
    private Engine engine;
    @Before public void setup(){engine=new Engine(RuntimeEnvironment.getApplication());}
    @After public void cleanup(){engine.io.shutdownNow();}
    @Test public void overlaySubscriptionDoesNotReplaceActivityAndCanDetachIndependently()throws Exception{
        AtomicInteger activity=new AtomicInteger(),overlay=new AtomicInteger();
        Engine.Ui first=new Engine.Ui(){public void event(String n,JSONObject d){activity.incrementAndGet();}};
        Engine.Ui second=new Engine.Ui(){public void event(String n,JSONObject d){overlay.incrementAndGet();}};
        engine.attach(first);engine.observe(second);engine.io.submit(()->{}).get(5,TimeUnit.SECONDS);
        int original=activity.get();engine.phoneStateChanged();engine.io.submit(()->{}).get(5,TimeUnit.SECONDS);assertTrue(activity.get()>original);assertTrue(overlay.get()>0);
        engine.unobserve(second);int detached=overlay.get();engine.phoneStateChanged();engine.io.submit(()->{}).get(5,TimeUnit.SECONDS);assertEquals(detached,overlay.get());
    }
}
