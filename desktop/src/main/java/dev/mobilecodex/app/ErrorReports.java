package dev.mobilecodex.app;

import org.json.JSONObject;
import java.util.Set;
import static dev.mobilecodex.app.core.Json.*;

/** The diagnostic relay only accepts Android reports, so the PC build never offers to send one. */
final class ErrorReports {
    private ErrorReports() {}
    static JSONObject withOperation(JSONObject value, String action) {
        JSONObject result = parse(value.toString());
        String operation = Set.of("auth.login", "auth.add", "auth.relogin").contains(action) || action.startsWith("auth.") ? "login" : action.equals("runtime.start") ? "start" : action.startsWith("chat.") ? "chat" : "other";
        try { result.put("operation", operation); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        return result;
    }
}
