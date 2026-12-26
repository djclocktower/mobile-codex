package dev.mobilecodex.app.core;

import org.junit.Test;
import java.time.*;
import static org.junit.Assert.*;

public class AgentErrorsTest {
    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    private static final long NOW = ZonedDateTime.of(2026, 3, 4, 11, 30, 0, 0, ZONE).toInstant().toEpochMilli(), HOUR = 3_600_000;
    private static String say(String name, String message, long resetsAt) { return AgentErrors.explain(name, message, resetsAt, NOW, ZONE); }

    @Test public void limitsSayWhenTheyEnd() {
        assertEquals("Claude has reached its limit. It resets at 14:00.", say("Claude", "You've hit your session limit · resets 2pm", NOW + 5 * HOUR / 2));
        assertEquals("Claude has reached its limit. It resets tomorrow at 11:30.", say("Claude", "Claude AI usage limit reached", NOW + 24 * HOUR));
        assertEquals("Codex has reached its limit. It resets on Saturday at 11:30.", say("Codex", "usageLimitExceeded: You've hit your usage limit.", NOW + 72 * HOUR));
        assertEquals("Codex has reached its limit. It resets on 24 March at 11:30.", say("Codex", "You've hit your usage limit.", NOW + 480 * HOUR));
        assertEquals("Claude has reached its limit. It resets at 2pm.", say("Claude", "You've hit your session limit · resets 2pm (Europe/Berlin)", 0));
        assertEquals("Gemini has reached its limit. It resets at 14:42.", say("Gemini", "RESOURCE_EXHAUSTED: You have exhausted your capacity. Your quota will reset after 3h12m5s.", 0));
        assertEquals("Gemini has reached its limit.", say("Gemini", "Quota exceeded for this model.", 0));
    }
    @Test public void commonFailuresSayWhatToDo() {
        assertEquals("Claude is signed out. Connect it again in Settings.", say("Claude", "API Error: 401 {\"type\":\"error\",\"error\":{\"type\":\"authentication_error\"}}", 0));
        assertEquals("Claude is busy right now. Try again in a moment.", say("Claude", "API Error: 529 Overloaded", 0));
        assertEquals("Could not reach Gemini. Check the internet connection and try again.", say("Gemini", "getaddrinfo ENOTFOUND example.com", 0));
        assertEquals("This chat has become too long for Codex. Start a new chat.", say("Codex", "contextWindowExceeded", 0));
        assertEquals("Codex stopped unexpectedly. Try again.", say("Codex", "", 0));
        assertEquals("Claude stopped unexpectedly. Try again.", say("Claude", "{\"code\":1}", 0));
        assertEquals("The model does not exist.", say("Claude", "\u001b[31mThe model does not exist.\u001b[0m", 0));
    }
    @Test public void onlyLimitsAndLostAccountsMoveWorkToSomeoneElse() {
        for (String limit : new String[]{"usageLimitExceeded null", "RESOURCE_EXHAUSTED", "You've hit your weekly limit"}) assertEquals(limit, AgentErrors.Kind.LIMIT, AgentErrors.kind(limit));
        assertEquals(AgentErrors.Kind.SIGNED_OUT, AgentErrors.kind("Not logged in. Please run /login"));
        for (String other : new String[]{"connection timed out", "contextWindowExceeded", "HTTP 429", "", null}) assertEquals(other, AgentErrors.Kind.OTHER, AgentErrors.kind(other));
    }
}
