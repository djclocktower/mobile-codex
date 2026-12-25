package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.Test;
import java.util.List;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class CodexRequestsTest {
    private static final String COMMAND = "item/commandExecution/requestApproval", FILES = "item/fileChange/requestApproval", PERMISSIONS = "item/permissions/requestApproval", QUESTION = "item/tool/requestUserInput", FORM = "mcpServer/elicitation/request";
    private static Approvals.Decision yes(boolean always, Object... answers) { return new Approvals.Decision(true, always, obj(answers), "", false); }
    private static final Approvals.Decision NO = new Approvals.Decision(false, false, obj(), "no", false);

    @Test public void aCommandIsShownAsTyped() throws Exception {
        JSONObject asked = obj("command", "/bin/bash -lc 'npm test'", "cwd", "/work", "reason", JSONObject.NULL), view = CodexRequests.view(COMMAND, asked, List.of());
        assertEquals("npm test", view.getString("command")); assertEquals("", view.getString("reason")); assertEquals("command:/work\nnpm test", CodexRequests.rule(COMMAND, asked, false));
        String always = CodexRequests.rule(COMMAND, asked, false);
        for (String same : List.of("npm test", "bash -lc 'npm test'", "/usr/bin/zsh -c 'npm test'")) assertEquals(always, CodexRequests.rule(COMMAND, obj("command", same, "cwd", "/work"), false));
        assertNotEquals("another folder is another command", always, CodexRequests.rule(COMMAND, obj("command", "npm test", "cwd", "/work/vendor"), false));
        for (String shell : List.of("/work/tools/bash", "./bash", "tools/sh", "/tmp/bin/bash", "../bin/sh")) {
            JSONObject other = obj("command", shell + " -lc 'npm test'", "cwd", "/work"); assertNotEquals(shell, always, CodexRequests.rule(COMMAND, other, false));
            assertEquals("the card shows the shell", shell + " -lc 'npm test'", CodexRequests.view(COMMAND, other, List.of()).getString("command"));
        }
        assertEquals("accept", CodexRequests.answer(COMMAND, asked, yes(false)).getString("decision")); assertEquals("the app remembers it itself", "accept", CodexRequests.answer(COMMAND, asked, yes(true)).getString("decision"));
        assertEquals("decline", CodexRequests.answer(COMMAND, asked, NO).getString("decision")); assertEquals("cancel", CodexRequests.answer(COMMAND, asked, Approvals.Decision.CANCELLED).getString("decision"));
        JSONObject network = obj("command", "curl", "networkApprovalContext", obj("host", "example.com", "protocol", "https"));
        assertEquals("Connect to example.com", CodexRequests.view(COMMAND, network, List.of()).getString("title")); assertEquals("network:example.com", CodexRequests.rule(COMMAND, network, false));
    }
    @Test public void anEditShowsWhatChanges() throws Exception {
        JSONObject view = CodexRequests.view(FILES, obj("itemId", "x"), List.of(obj("path", "a.js", "diff", "-1\n+2")));
        assertEquals("a.js", view.getString("path")); assertEquals("-1\n+2", view.getString("diff")); assertEquals("edit", CodexRequests.rule(FILES, obj(), true));
        view = CodexRequests.view(FILES, obj("grantRoot", "/other"), List.of(obj("path", "a", "diff", "A"), obj("path", "b", "diff", "B")));
        assertEquals("Change 2 files", view.getString("title")); assertEquals("A\nB", view.getString("diff")); assertTrue(view.getString("detail").contains("/other"));
        assertEquals("nor is a file that is not an ordinary one of the project", "", CodexRequests.rule(FILES, obj(), false)); assertEquals("a whole folder is never allowed for good", "", CodexRequests.rule(FILES, obj("grantRoot", "/other"), true));
    }
    @Test public void permissionsAreGrantedAsAskedOrNotAtAll() throws Exception {
        JSONObject wanted = obj("network", obj("enabled", true), "fileSystem", obj("write", array("/data"), "read", JSONObject.NULL)), asked = obj("permissions", wanted);
        JSONObject view = CodexRequests.view(PERMISSIONS, asked, List.of());
        assertEquals("Use the internet and more folders", view.getString("title")); assertEquals("Change: /data", view.getString("detail"));
        assertEquals(wanted.toString(), CodexRequests.answer(PERMISSIONS, asked, yes(true)).getJSONObject("permissions").toString()); assertEquals("session", CodexRequests.answer(PERMISSIONS, asked, yes(true)).getString("scope"));
        assertEquals(0, CodexRequests.answer(PERMISSIONS, asked, NO).getJSONObject("permissions").length());
    }
    @Test public void questionsAndFormsAreAnsweredWithTheRightTypes() throws Exception {
        JSONObject asked = obj("questions", array(obj("id", "q", "header", "H", "question", "Why?", "isSecret", true)));
        JSONObject question = CodexRequests.view(QUESTION, asked, List.of()).getJSONArray("questions").getJSONObject(0);
        assertTrue(question.getBoolean("secret")); assertTrue("without choices there is a text field", question.getBoolean("other")); assertEquals("", CodexRequests.rule(QUESTION, asked, false));
        assertEquals("{\"q\":{\"answers\":[\"x\"]}}", CodexRequests.answer(QUESTION, asked, yes(false, "q", array("x"))).getJSONObject("answers").toString()); assertEquals(0, CodexRequests.answer(QUESTION, asked, NO).getJSONObject("answers").length());
        JSONObject form = obj("serverName", "Tracker", "message", "New ticket", "requestedSchema", obj("type", "object", "properties", obj("count", obj("type", "integer"), "urgent", obj("type", "boolean"), "kind", obj("type", "string", "enum", array("bug", "idea")), "tags", obj("type", "array", "items", obj("anyOf", array(obj("const", "x")))))));
        JSONObject view = CodexRequests.view(FORM, form, List.of()); assertEquals("question", view.getString("kind")); assertEquals(4, view.getJSONArray("questions").length()); assertEquals("Asked by Tracker", view.getString("reason"));
        JSONObject content = CodexRequests.answer(FORM, form, yes(false, "count", array("3"), "urgent", array("Yes"), "kind", array("bug"), "tags", array("x"), "unknown", array("?"))).getJSONObject("content");
        assertEquals(3, content.getInt("count")); assertTrue(content.getBoolean("urgent")); assertEquals("bug", content.getString("kind")); assertEquals("x", content.getJSONArray("tags").getString(0)); assertFalse(content.has("unknown"));
        assertEquals("tool", CodexRequests.view(FORM, obj("message", "Go?"), List.of()).getString("kind")); assertEquals("decline", CodexRequests.answer(FORM, form, NO).getString("action")); assertFalse(CodexRequests.answer(FORM, form, NO).has("content"));
        assertNull(CodexRequests.view("something/new", obj(), List.of()));
    }
}
