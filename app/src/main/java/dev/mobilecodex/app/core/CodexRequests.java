package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import org.json.*;
import java.util.*;

/** What Codex asks the user, as an approval the screen can show, and the user's decision as the answer Codex expects. */
public final class CodexRequests {
    private CodexRequests() {}

    /**
     * @param step what the message already shows about the action that is asked for, or null
     * @return the approval without thread and agent, or null for a request this app does not know
     */
    public static JSONObject view(String method, JSONObject params, List<JSONObject> steps) {
        String reason = text(params, "reason");
        return switch (method) {
            case "item/commandExecution/requestApproval" -> {
                JSONObject network = params.optJSONObject("networkApprovalContext");
                if (network != null) yield obj("kind", "permission", "title", "Connect to " + network.optString("host"), "reason", reason);
                yield obj("kind", "command", "title", "Run a command", "command", ToolSteps.command(text(params, "command")), "detail", text(params, "cwd"), "reason", reason);
            }
            case "item/fileChange/requestApproval" -> {
                List<String> paths = new ArrayList<>(), diffs = new ArrayList<>();
                for (JSONObject step : steps) { paths.add(step.optString("path")); if (!step.optString("diff").isBlank()) diffs.add(step.optString("diff")); }
                String folder = text(params, "grantRoot");
                yield obj("kind", "edit", "title", paths.size() == 1 ? paths.get(0) : paths.isEmpty() ? "Change files" : "Change " + paths.size() + " files",
                    "path", paths.size() == 1 ? paths.get(0) : "", "diff", String.join("\n", diffs), "detail", folder.isEmpty() ? "" : "Also allows later changes in " + folder, "reason", reason);
            }
            case "item/permissions/requestApproval" -> obj("kind", "permission", "title", permissions(params.optJSONObject("permissions")), "detail", details(params.optJSONObject("permissions")), "reason", reason);
            case "item/tool/requestUserInput" -> obj("kind", "question", "title", "A question for you", "questions", questions(params.optJSONArray("questions")));
            case "mcpServer/elicitation/request" -> {
                JSONArray questions = fields(params.optJSONObject("requestedSchema"));
                yield obj("kind", questions.length() > 0 ? "question" : "tool", "title", text(params, "message"), "detail", text(params, "url"),
                    "reason", text(params, "serverName").isEmpty() ? "" : "Asked by " + text(params, "serverName"), "questions", questions);
            }
            default -> null;
        };
    }
    /** Whether Codex only asks to go ahead. Questions, forms and sign-ins of a tool need the user in any case. */
    public static boolean permission(String method, JSONObject params) {
        JSONObject meta = params.optJSONObject("_meta");
        return Set.of("item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/permissions/requestApproval").contains(method)
            || method.equals("mcpServer/elicitation/request") && meta != null && meta.optString("codex_approval_kind").equals("mcp_tool_call") && fields(params.optJSONObject("requestedSchema")).length() == 0;
    }
    /** What "always" stands for, or empty when the request cannot be allowed for the whole chat. {@code ordinary}: it only changes files of the project. */
    public static String rule(String method, JSONObject params, boolean ordinary) {
        JSONObject network = params.optJSONObject("networkApprovalContext");
        return switch (method) {
            case "item/commandExecution/requestApproval" -> network != null ? "network:" + network.optString("host") : "command:" + text(params, "cwd") + "\n" + ToolSteps.command(text(params, "command"));
            case "item/fileChange/requestApproval" -> ordinary && text(params, "grantRoot").isEmpty() ? "edit" : "";
            case "item/permissions/requestApproval" -> "permission:" + params.optJSONObject("permissions");
            default -> "";
        };
    }
    public static JSONObject answer(String method, JSONObject params, Approvals.Decision decision) {
        boolean yes = decision.allowed();
        return switch (method) {
            case "item/commandExecution/requestApproval", "item/fileChange/requestApproval" ->
                // "Always" is remembered by this app. If Codex kept it, it would stop asking, and nobody could keep two agents apart.
                obj("decision", yes ? "accept" : decision.cancelled() ? "cancel" : "decline");
            case "item/permissions/requestApproval" -> obj("permissions", yes ? params.optJSONObject("permissions") : obj(), "scope", decision.always() ? "session" : "turn");
            case "item/tool/requestUserInput" -> {
                JSONObject answers = obj();
                for (Iterator<String> ids = decision.answers().keys(); yes && ids.hasNext();) { String id = ids.next(); put(answers, id, obj("answers", decision.answers().optJSONArray(id))); }
                yield obj("answers", answers);
            }
            case "mcpServer/elicitation/request" -> {
                JSONObject result = obj("action", yes ? "accept" : decision.cancelled() ? "cancel" : "decline");
                if (yes && params.optJSONObject("requestedSchema") != null) put(result, "content", content(params.optJSONObject("requestedSchema"), decision.answers()));
                yield result;
            }
            default -> obj();
        };
    }

    private static String permissions(JSONObject wanted) {
        boolean network = wanted != null && !wanted.isNull("network"), files = wanted != null && !wanted.isNull("fileSystem");
        return network && files ? "Use the internet and more folders" : network ? "Use the internet" : "Use more folders";
    }
    private static String details(JSONObject wanted) {
        JSONObject files = wanted == null ? null : wanted.optJSONObject("fileSystem");
        List<String> lines = new ArrayList<>();
        JSONArray entries = files == null ? null : files.optJSONArray("entries");
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i), path = entry.optJSONObject("path"), special = path == null ? null : path.optJSONObject("value");
            String place = special != null ? switch (special.optString("kind")) { case "root" -> "everything on this device"; case "project_roots" -> "the project"; default -> "temporary files"; }
                : path == null ? entry.optString("path") : path.optString("path", path.optString("pattern"));
            lines.add((entry.optString("access").equals("write") ? "Change: " : "Read: ") + place);
        }
        // Older versions list plain paths.
        if (entries == null) for (String access : List.of("write", "read")) {
            JSONArray paths = files == null ? null : files.optJSONArray(access);
            for (int i = 0; paths != null && i < paths.length(); i++) lines.add((access.equals("write") ? "Change: " : "Read: ") + paths.optString(i));
        }
        return String.join("\n", lines);
    }
    private static JSONArray questions(JSONArray asked) {
        JSONArray out = new JSONArray();
        for (int i = 0; asked != null && i < asked.length(); i++) {
            JSONObject question = asked.optJSONObject(i); JSONArray options = question.optJSONArray("options");
            out.put(obj("id", question.optString("id"), "header", question.optString("header"), "question", question.optString("question"), "options", options == null ? new JSONArray() : options,
                "multiple", false, "secret", question.optBoolean("isSecret"), "other", question.optBoolean("isOther") || options == null || options.length() == 0));
        }
        return out;
    }
    /** The fields of a form, each as one question. */
    private static JSONArray fields(JSONObject schema) {
        JSONArray out = new JSONArray(); JSONObject fields = schema == null ? null : schema.optJSONObject("properties");
        for (Iterator<String> names = fields == null ? Collections.emptyIterator() : fields.keys(); names.hasNext();) {
            String name = names.next(); JSONObject field = fields.optJSONObject(name), items = field.optJSONObject("items");
            boolean multiple = field.optString("type").equals("array");
            JSONArray options = new JSONArray();
            if (field.optString("type").equals("boolean")) { options.put(obj("label", "Yes", "description", "")); options.put(obj("label", "No", "description", "")); }
            JSONArray values = choices(multiple ? items : field);
            for (int i = 0; i < values.length(); i++) options.put(obj("label", values.optString(i), "description", ""));
            out.put(obj("id", name, "header", "", "question", field.optString("description", field.optString("title", name)), "options", options, "multiple", multiple, "secret", false, "other", options.length() == 0));
        }
        return out;
    }
    private static JSONArray choices(JSONObject field) {
        JSONArray out = new JSONArray();
        if (field == null) return out;
        if (field.optJSONArray("enum") != null) return field.optJSONArray("enum");
        for (String name : List.of("oneOf", "anyOf")) {
            JSONArray titled = field.optJSONArray(name);
            for (int i = 0; titled != null && i < titled.length(); i++) out.put(titled.optJSONObject(i).optString("const"));
        }
        return out;
    }
    private static JSONObject content(JSONObject schema, JSONObject answers) {
        JSONObject out = obj(), fields = schema.optJSONObject("properties");
        for (Iterator<String> names = answers.keys(); names.hasNext();) {
            String name = names.next(); JSONArray given = answers.optJSONArray(name);
            JSONObject field = fields == null ? null : fields.optJSONObject(name);
            if (field == null || given == null || given.length() == 0) continue;
            String first = given.optString(0).trim();
            put(out, name, switch (field.optString("type")) {
                case "array" -> given;
                case "boolean" -> first.equalsIgnoreCase("yes") || first.equalsIgnoreCase("true");
                case "integer", "number" -> number(first);
                default -> given.optString(0);
            });
        }
        return out;
    }
    private static Object number(String value) {
        try { return value.matches("-?\\d+") ? (Object) Long.parseLong(value) : (Object) Double.parseDouble(value); }
        catch (NumberFormatException notANumber) { return value; }
    }
    private static String text(JSONObject value, String name) { return value.isNull(name) ? "" : value.optString(name); }
}
