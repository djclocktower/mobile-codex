package dev.mobilecodex.app;

import android.app.Application;
import android.content.res.AssetManager;
import android.net.Uri;
import android.webkit.WebResourceResponse;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class PackagedAssetTest {
    /** Follows the page, its stylesheets and its modules like the WebView does: one file missing from the route would leave a blank screen. */
    @Test public void everyFileThePageNeedsPassesTheWebViewRoute() throws Exception {
        AssetManager assets = RuntimeEnvironment.getApplication().getAssets();
        var pattern = java.util.regex.Pattern.compile("(?:(?:href|src)=|from |import ?\\(?|url\\()['\"]?([A-Za-z0-9_./-]+\\.(?:css|js|woff2|svg|png))['\"]?");
        var seen = new java.util.TreeSet<String>(); var queue = new java.util.ArrayDeque<>(java.util.List.of("/index.html"));
        while (!queue.isEmpty()) {
            String path = queue.poll();
            if (!seen.add(path)) continue;
            WebResourceResponse response = MainActivity.packagedUiResponse(assets, Uri.parse("https://appassets.androidplatform.net" + path));
            assertEquals(path, 200, response.getStatusCode());
            assertEquals(path, path.endsWith(".html") ? "text/html" : path.endsWith(".css") ? "text/css" : path.endsWith(".js") ? "application/javascript"
                : path.endsWith(".woff2") ? "font/woff2" : path.endsWith(".svg") ? "image/svg+xml" : "image/png", response.getMimeType());
            String text = new String(response.getData().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(path, text.isEmpty());
            if (path.startsWith("/vendor/") || path.matches(".*\\.(?:woff2|svg|png)")) continue;
            var links = pattern.matcher(text);
            while (links.find()) queue.add(java.net.URI.create(path).resolve(links.group(1)).getPath());
        }
        for (String needed : new String[]{"/app/main.js", "/vendor/preact.js", "/styles/tokens.css", "/app/chat/Timeline.js"}) assertTrue(needed, seen.contains(needed));
        assertTrue("fonts are followed", seen.stream().anyMatch(path -> path.endsWith(".woff2")));
    }

    @Test public void packagedUiRouteKeepsUnknownPathsAndRemoteOriginsBlocked() {
        AssetManager assets = RuntimeEnvironment.getApplication().getAssets();
        for (String url : new String[]{
                "https://appassets.androidplatform.net/other.css",
                "https://appassets.androidplatform.net/app/%2e%2e/%2e%2e/rooms/service.js",
                "https://appassets.androidplatform.net/rooms/provider-runtime.py",
                "https://appassets.androidplatform.net/styles/tokens.css/extra",
                "https://appassets.androidplatform.net/../styles/tokens.css",
                "https://appassets.androidplatform.net/chat-web-custom.js",
                "https://appassets.androidplatform.net/legal/LICENSE",
                "http://appassets.androidplatform.net/styles/tokens.css",
                "https://evil.example/styles/tokens.css"}) {
            assertEquals(url, 403, MainActivity.packagedUiResponse(assets, Uri.parse(url)).getStatusCode());
        }
    }
}
