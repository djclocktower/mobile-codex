package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.Test;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class HandoffTest {
    private static JSONObject user(String id, String text) { return obj("id", id, "role", "user", "text", text); }
    private static JSONObject reply(String id, String agent, String text, Object... parts) { return obj("id", id, "role", "assistant", "agent", agent, "text", text, "status", "complete", "parts", array(parts)); }
    private final JSONArray messages = array(user("u1", "Add a map."), reply("a1", "claude", "Done.", obj("type", "step", "kind", "edit", "title", "src/map.js", "state", "done"), obj("type", "step", "kind", "command", "title", "npm test", "state", "done"), obj("type", "step", "kind", "command", "title", "rm -rf /", "state", "denied")),
        user("u2", "Now test it."), reply("a2", "codex", "Tested."), user("u3", "Thanks, go on."));

    @Test public void anAgentThatSawEverythingIsToldNothing() {
        assertEquals("", Handoff.missed(messages, "codex", "a2", true, 4));
        assertEquals("", Handoff.missed(array(user("u1", "Hi")), "claude", "", false, 0));
    }
    @Test public void aReturningAgentGetsOnlyWhatOthersDidMeanwhile() {
        String told = Handoff.missed(messages, "claude", "a1", true, 4);
        assertTrue(told, told.contains("User: Now test it.\n\nCodex: Tested.")); assertFalse(told.contains("Add a map")); assertTrue(told.endsWith("[New message]\n"));
        // Its own later replies are in its own session.
        assertFalse(Handoff.missed(messages, "codex", "u1", true, 4).contains("Tested"));
    }
    @Test public void aNewAgentGetsTheChatAndWhatWasChanged() {
        String told = Handoff.missed(messages, "gemini", "", false, 4);
        assertTrue(told, told.contains("User: Add a map.\n\nClaude: Done.\n(changed: src/map.js)\n(ran: npm test)")); assertFalse(told.contains("rm -rf"));
    }
    @Test public void aStoppedOrFailedReplyIsNotLost() throws Exception {
        messages.getJSONObject(3).put("status", "interrupted");
        assertTrue(Handoff.missed(messages, "codex", "u1", true, 4).contains("Codex (was stopped): Tested."));
        assertTrue(Handoff.missed(messages, "codex", "gone", false, 4).contains("Add a map"));
        // "Ask Codex" after Claude ran into its limit, before it had written anything.
        messages.getJSONObject(1).put("status", "error").put("text", "");
        String told = Handoff.missed(messages, "codex", "", false, 2);
        assertTrue(told, told.contains("Claude (failed before finishing): \n(changed: src/map.js)\n(ran: npm test)"));
    }
    @Test public void longChatsAreCutFromTheOldEnd() {
        JSONArray many = new JSONArray();
        for (int i = 0; i < 200; i++) many.put(user("u" + i, "Message " + i + " " + "word ".repeat(2000)));
        String told = Handoff.missed(many, "claude", "", false, 200);
        assertTrue(told.length() < 62_000); assertTrue(told.contains("Message 199")); assertFalse(told.contains("Message 1 ")); assertTrue(told.contains("oldest messages are left out")); assertTrue(told.contains("[…]"));
    }
    @Test public void aLaterAgentSeesWhatOthersAnswered() {
        assertEquals("", Handoff.replies(messages, 4)); String told = Handoff.replies(messages, 2);
        assertTrue(told, told.contains("Codex: Tested.")); assertFalse(told.contains("Thanks"));
    }
    @Test public void whatATeamSaidAmongItselfStaysThere() throws Exception {
        JSONArray team = array(user("u1", "Add a map."), reply("p", "claude", "I split the work.").put("phase", "plan"), reply("t", "gemini", "The map is there.").put("phase", "task"),
            reply("r", "codex", "Looks right.").put("phase", "review"), reply("e", "claude", "All done.").put("phase", "report"), user("u2", "Thanks."));
        String told = Handoff.missed(team, "codex", "", false, 5);
        assertTrue(told, told.contains("Gemini: The map is there.") && told.contains("Claude: All done.")); assertFalse(told, told.contains("split") || told.contains("Looks right"));
    }
    @Test public void filesAreNamedWithAnAt() {
        assertEquals(java.util.List.of("src/a.js", "my file.md", "b.js"), Handoff.mentions("Compare @src/a.js, @\"my file.md\" and (@b.js) and @src/a.js. Not me@example.com or @ alone."));
    }
}
