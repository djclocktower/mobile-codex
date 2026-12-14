package dev.mobilecodex.app;

import android.content.Context;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.*;

/** Phone control drives Android's accessibility service; there is no phone here. */
final class PhoneUseService {
    private PhoneUseService() {}
    static JSONObject status(Context context) {
        return obj("connected", false, "enabled", false, "floating", false, "floatingChatOpen", false, "status", DesktopText.unavailable());
    }
    static void stopControl() { }
    static JSONObject execute(Context context, String tool, JSONObject args) throws Exception { throw new java.io.IOException(DesktopText.unavailable()); }
}
