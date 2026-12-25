package dev.mobilecodex.app;

import android.content.Intent;
import android.view.View;
import android.webkit.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import static org.junit.Assert.*;

/** The part of Android that draws the screen can end at any time, be too old or be missing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = MobileCodexApp.class)
public class ScreenPartTest {
    private static final String AGENT = "Mozilla/5.0 (Linux; Android 10; Pixel; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/%s Mobile Safari/537.36";
    @After public void reset() { ShadowWebSettings.setDefaultUserAgent("user"); }
    private static WebView web(MainActivity activity) throws Exception { Field field = MainActivity.class.getDeclaredField("web"); field.setAccessible(true); return (WebView) field.get(activity); }

    @Test public void whenAndroidEndsTheScreenOnlyTheScreenStartsAgain() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            WebView first = web(controller.get()); WebViewClient client = Shadows.shadowOf(first).getWebViewClient(); client.onPageFinished(first, "https://" + MainActivity.HOST + "/index.html");
            assertTrue("otherwise Android ends the app and every agent in it", client.onRenderProcessGone(first, null)); ShadowLooper.idleMainLooper();
            WebView second = web(controller.get()); assertNotSame(first, second); assertTrue(second.isAttachedToWindow() || second.getParent() != null); assertEquals("https://" + MainActivity.HOST + "/index.html", Shadows.shadowOf(second).getLastLoadedUrl());
            assertTrue(Shadows.shadowOf(first).wasDestroyCalled()); assertNull(first.getParent());
            // One that cannot even start is tried again after a pause.
            Shadows.shadowOf(second).getWebViewClient().onRenderProcessGone(second, null); ShadowLooper.idleMainLooper(); assertSame(second, web(controller.get()));
            ShadowLooper.idleMainLooper(4, java.util.concurrent.TimeUnit.SECONDS); assertNotSame(second, web(controller.get()));
        }
    }
    @Test public void anOldWebViewLeadsToTheStoreAndANewOneBackToTheScreen() throws Exception {
        ShadowWebSettings.setDefaultUserAgent(AGENT.formatted("77.0.3865.92"));
        try (var main = Robolectric.buildActivity(MainActivity.class).create()) {
            assertTrue(main.get().isFinishing()); assertNull(web(main.get())); assertEquals(UpdateWebViewActivity.class.getName(), Shadows.shadowOf(main.get()).getNextStartedActivity().getComponent().getClassName());
        }
        try (var page = Robolectric.buildActivity(UpdateWebViewActivity.class).setup()) {
            page.get().findViewById(android.R.id.button1).performClick(); Intent store = Shadows.shadowOf(page.get()).getNextStartedActivity(); assertEquals("market://details?id=com.google.android.webview", store.getDataString());
            page.pause().stop(); page.restart().start().resume(); assertFalse(page.get().isFinishing());
            ShadowWebSettings.setDefaultUserAgent(AGENT.formatted("138.0.7204.63")); page.pause().stop(); page.restart(); assertTrue(page.get().isFinishing());
            assertEquals(MainActivity.class.getName(), Shadows.shadowOf(page.get()).getNextStartedActivity().getComponent().getClassName());
        }
    }
    @Test public void onlyAVersionKnownToBeTooOldIsTurnedAway() throws Exception {
        assertTrue(UpdateWebViewActivity.tooOld(AGENT.formatted("87.0.4280.101"))); assertFalse(UpdateWebViewActivity.tooOld(AGENT.formatted("88.0.4324.93"))); assertFalse(UpdateWebViewActivity.tooOld(AGENT.formatted("138.0.7204.63")));
        assertFalse(UpdateWebViewActivity.tooOld("something else")); assertFalse(UpdateWebViewActivity.tooOld(null));
        String check = new String(Files.readAllBytes(Paths.get("../tests/screen/older.test.cjs")), StandardCharsets.UTF_8); assertTrue("the screen is checked with the same version", check.contains("Android WebView " + UpdateWebViewActivity.OLDEST + ","));
    }
}
