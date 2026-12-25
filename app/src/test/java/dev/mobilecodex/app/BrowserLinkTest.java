package dev.mobilecodex.app;

import android.app.Application;
import android.net.Uri;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class BrowserLinkTest {
    @Test public void onlyWebAddressesWithoutCredentialsAreOpened() {
        assertTrue(MainActivity.isBrowserUri(Uri.parse("http://example.com/docs")));
        assertTrue(MainActivity.isBrowserUri(Uri.parse("https://example.com/docs")));
        for (String url : new String[]{"javascript:alert(1)", "file:///private/auth.json", "content://provider/file", "intent://example.com", "https://user:pass@example.com", "https:///", "/relative"})
            assertFalse(url, MainActivity.isBrowserUri(Uri.parse(url)));
    }
}
