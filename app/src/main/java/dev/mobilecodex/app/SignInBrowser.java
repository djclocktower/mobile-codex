package dev.mobilecodex.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import static dev.mobilecodex.app.core.Texts.t;

/** Shows a sign-in page over the app and brings the app back afterwards. */
final class SignInBrowser {
    private SignInBrowser() {}
    /** The app's own screen: a page opened from it stays in its task, which is what lets the app return to the front. */
    private static volatile WeakReference<Activity> screen = new WeakReference<>(null);
    static void screen(Activity activity) { screen = new WeakReference<>(activity); }

    static void open(Context context, String url) throws IOException {
        // A browser that knows Custom Tabs shows one because of this extra; any other just opens the page.
        Bundle session = new Bundle();
        session.putBinder("android.support.customtabs.extra.SESSION", null);
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).putExtras(session);
        Activity activity = screen.get();
        try {
            if (activity == null || activity.isDestroyed()) context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            else {
                FutureTask<Void> opening = new FutureTask<>(() -> { activity.startActivity(intent); return null; });
                activity.runOnUiThread(opening);
                opening.get(10, TimeUnit.SECONDS);
            }
        } catch (Exception none) { throw new IOException(t("No browser was found on this phone."), none); }
    }
    static void finished(Context context, String message) {
        if (inFront(context)) return;
        Activity activity = screen.get();
        Intent app = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (activity != null && !activity.isDestroyed()) activity.runOnUiThread(() -> activity.startActivity(app));
        else context.startActivity(app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        // Android may ignore that silently when the user has moved on to another app.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (!inFront(context)) context.sendBroadcast(Engine.taskNotificationIntent(context, "connected", message, t("Tap to return."), "", ""));
        }, 2000);
    }
    private static boolean inFront(Context context) { return context.getSharedPreferences("notifications", 0).getBoolean("foreground", false); }
}
