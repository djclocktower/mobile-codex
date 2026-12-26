package dev.mobilecodex.app;

import android.content.Context;
import java.io.IOException;

/** On a PC the sign-in page opens in the default browser, beside the app's own window. */
final class SignInBrowser {
    private SignInBrowser() {}
    static void open(Context context, String url) throws IOException { Browser.open(url); }
    static void finished(Context context, String message) {
        context.sendBroadcast(Engine.taskNotificationIntent(context, "connected", message, "You can close the browser page.", "", ""));
    }
}
