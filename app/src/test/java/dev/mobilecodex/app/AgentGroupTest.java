package dev.mobilecodex.app;

import org.json.*;
import org.junit.Test;
import java.util.List;
import java.util.Set;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class AgentGroupTest {
    static JSONObject session(String... agents) throws Exception {
        JSONArray list = new JSONArray();
        for (String id : agents) list.put(AgentGroup.newAgent(id, "m", "", "chat"));
        return obj("agents", list, "messages", new JSONArray());
    }
    static JSONObject message(String id, String role, String agent, String text) throws Exception {
        JSONObject m = obj("id", id, "role", role, "text", text, "status", "complete");
        if (agent != null) m.put("agent", agent).put("agentName", AgentGroup.name(agent));
        return m;
    }
    @Test public void mentionsFollowCallOrderAndIgnoreNonCallingText() throws Exception {
        List<String> people = AgentGroup.participants(session("claude", "gemini"));
        assertEquals(List.of("gemini", "codex"), AgentGroup.mentions("@gemini's turn first, then @codex.", people));
        assertEquals(List.of("claude"), AgentGroup.mentions("@claude, what do you think?", people));
        assertEquals(List.of(), AgentGroup.mentions("mail me@claude.ai, `@claude`, ```\n@gemini\n``` @file:claude.md @claudette @claude/x", people));
        assertEquals(List.of("codex", "claude", "gemini"), AgentGroup.mentions("@all opinions", people));
        assertEquals(List.of("gemini"), AgentGroup.mentions("@agy check", people));
    }
    @Test public void everyoneAnswersWithoutMentionAndCodexAlwaysLeads() throws Exception {
        JSONObject s = session("claude", "gemini");
        assertEquals(List.of("codex", "claude", "gemini"), AgentGroup.targets("Share your opinions", s));
        assertEquals(List.of("codex", "gemini"), AgentGroup.targets("@gemini first and then @codex", s));
        assertEquals(List.of("claude"), AgentGroup.targets("@claude only", s));
        JSONObject removed = session("claude");
        removed.getJSONArray("agents").getJSONObject(0).put("enabled", false);
        assertFalse(AgentGroup.grouped(removed));
        assertEquals(List.of(), AgentGroup.mentions("@claude", AgentGroup.participants(removed)));
    }
    @Test public void agentPromptCarriesOnlyMessagesAfterItsCursor() throws Exception {
        JSONObject s = session("claude");
        JSONArray messages = s.getJSONArray("messages");
        messages.put(message("1", "user", null, "first question")).put(message("2", "assistant", null, "Codex answer"))
            .put(message("3", "assistant", "claude", "Claude answer")).put(message("4", "user", null, "second question"));
        JSONObject claude = s.getJSONArray("agents").getJSONObject(0);
        String first = AgentGroup.agentPrompt(s, claude, messages);
        assertTrue(first.contains("[User] first question")); assertTrue(first.contains("[@codex (Codex)] Codex answer"));
        claude.put("cursorId", "3");
        String next = AgentGroup.agentPrompt(s, claude, messages);
        assertFalse(next.contains("Reply now.")); assertFalse(next.contains("first question")); assertTrue(next.contains("[User] second question"));
        assertTrue(next.contains("You are @claude (Claude)"));
    }
    @Test public void imageScopeFollowsLatestUserMessageIncludingAfterAssistantReplies() throws Exception {
        JSONArray files = array(obj("id", "image", "path", "/private/original", "image", obj()));
        JSONArray messages = array(message("1", "user", null, "Image").put("attachments", files),
            message("2", "assistant", "claude", "Reply"));
        assertSame(files, AgentGroup.latestUserAttachments(messages));
        assertFalse(AgentGroup.transcript(messages, 0, messages.length(), Set.of(), 1000).contains("/private/original"));
        messages.put(message("3", "user", null, "No attachment"));
        assertEquals(0, AgentGroup.latestUserAttachments(messages).length());
    }
    @Test public void unfinishedAgentAnswersAreNotShared() throws Exception {
        JSONArray messages = new JSONArray().put(message("1", "assistant", "gemini", "partial answer").put("status", "error"))
            .put(message("2", "user", null, "the question"));
        String text = AgentGroup.transcript(messages, 0, messages.length(), Set.of(), 1000);
        assertFalse(text.contains("partial answer")); assertTrue(text.contains("the question"));
    }
    @Test public void longBacklogKeepsNewestAndSaysWhatWasOmitted() throws Exception {
        JSONArray messages = new JSONArray();
        for (int i = 0; i < 10; i++) messages.put(message(String.valueOf(i), "user", null, "message" + i + "x".repeat(40)));
        String text = AgentGroup.transcript(messages, 0, messages.length(), Set.of(), 200);
        assertTrue(text.startsWith("(7 earlier messages were omitted to fit the length limit.)")); assertTrue(text.contains("message9")); assertFalse(text.contains("message0"));
    }
    @Test public void codexContextNamesOtherParticipants() throws Exception {
        JSONObject s = session("claude", "gemini").put("codexCursorId", "1");
        JSONArray messages = s.getJSONArray("messages").put(message("1", "user", null, "seen message")).put(message("2", "assistant", "claude", "new opinion"));
        String context = AgentGroup.codexContext(s, messages, messages.length(), Set.of());
        assertTrue(context.contains("@claude (Claude), @gemini (Gemini)"));
        assertTrue(context.contains("[@claude (Claude)] new opinion")); assertFalse(context.contains("seen message"));
    }
    @Test public void customAliasesKeepCanonicalProviderIdentityAndLocalCannotAutoInvokePeers()throws Exception{
        JSONObject claude=AgentGroup.newAgent("claude","m","","chat").put("alias","reviewer").put("name","Review");
        JSONObject local=AgentGroup.newAgent("local","profile","","chat").put("alias","llm");
        JSONObject room=obj("codexAlias","builder","agents",array(claude,local));
        assertEquals(List.of("claude"),AgentGroup.targets("@reviewer verify",room));
        assertEquals(List.of("codex"),AgentGroup.targets("@builder build",room));
        assertEquals(List.of("local"),AgentGroup.targets("@llm hello",room));
        assertEquals(List.of("claude"),AgentGroup.targets("@claude verify",room));
        assertTrue(AgentGroup.followUps("@codex execute",room,"local").isEmpty());
        assertEquals("Review",AgentGroup.name(room,"claude"));
        assertThrows(IllegalArgumentException.class,()->AgentGroup.validateAliases(obj("codexAlias","reviewer","agents",array(claude))));
    }

}
