package dev.mobilecodex.app.core;

import org.json.*;
import org.junit.Test;
import java.util.*;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

public class ApprovalsTest {
    private final Approvals approvals = new Approvals();
    private final List<Approvals.Decision> decisions = new ArrayList<>();
    private String ask(String thread, String source, String rule) { return approvals.add(obj("threadId", thread, "agent", "claude", "kind", "command", "command", "npm test", "diff", null), source, rule, true, decisions::add); }

    @Test public void waitsInOrderAndTellsTheAgentWhatTheUserWants() throws Exception {
        String first = ask("a", "run-1", "command:npm test"), second = ask("b", "run-2", "");
        JSONArray view = approvals.view();
        assertEquals(first, view.getJSONObject(0).getString("id")); assertTrue(view.getJSONObject(0).getBoolean("canAlways")); assertFalse(view.getJSONObject(1).getBoolean("canAlways"));
        for (String field : List.of("taskId", "title", "detail", "path", "diff", "reason")) assertEquals("", view.getJSONObject(0).getString(field));
        assertTrue(approvals.waiting("a")); assertTrue(decisions.isEmpty());
        approvals.respond(second, "deny", null, " use the test database ");
        assertEquals("The user declined. They said: use the test database", decisions.get(0).refusal());
        assertThrows(IllegalStateException.class, () -> approvals.respond(second, "once", null, ""));
        assertThrows(IllegalArgumentException.class, () -> approvals.respond(first, "yes", null, ""));
        assertTrue(approvals.waiting("a")); assertFalse(approvals.waiting("b"));
    }
    @Test public void alwaysCountsForThisChatAndThisRuleOnly() {
        String id = ask("a", "run-1", "command:npm test"); ask("a", "run-2", "command:npm test"); ask("a", "run-2", "command:rm x");
        approvals.respond(id, "always", null, "");
        assertEquals(2, decisions.size()); assertTrue(decisions.stream().allMatch(Approvals.Decision::allowed));
        assertEquals("", ask("a", "run-3", "command:npm test")); assertEquals(3, decisions.size());
        assertNotEquals("", ask("b", "run-3", "command:npm test"));
        approvals.forget("a"); assertNotEquals("", ask("a", "run-3", "command:npm test"));
    }
    @Test public void stoppingRefusesOnlyWhatThatRunAsked() {
        ask("a", "run-1", ""); ask("a", "run-2", "");
        assertTrue(approvals.cancel("run-1")); assertFalse(approvals.cancel("run-1"));
        assertEquals(1, decisions.size()); assertFalse(decisions.get(0).allowed()); assertEquals("This was stopped.", decisions.get(0).refusal());
        assertTrue(approvals.resolved("run-2")); assertEquals(1, decisions.size()); assertEquals(0, approvals.view().length());
    }
    @Test public void stoppingATurnAlsoRefusesWhatCodexAskedInIt() {
        ask("a", "run-1/7", ""); ask("a", "run-10/7", "");
        assertTrue(approvals.cancel("run-1")); assertEquals(1, approvals.view().length()); assertTrue(approvals.resolved("run-10/7"));
    }
    @Test public void questionsNeedAnAnswerUnlessTheyAreSkipped() throws Exception {
        JSONObject view = obj("threadId", "a", "agent", "codex", "kind", "question", "questions", array(obj("id", "q1"), obj("id", "q2")));
        String id = approvals.add(view, "run", "", false, decisions::add);
        assertThrows(IllegalArgumentException.class, () -> approvals.respond(id, "once", obj("q1", array("x")), ""));
        approvals.respond(id, "once", obj("q1", array("x"), "q2", array("y", "z")), "");
        assertEquals("z", decisions.get(0).answers().getJSONArray("q2").getString(1));
        approvals.respond(approvals.add(view, "run", "", false, decisions::add), "deny", null, null);
        assertFalse(decisions.get(1).allowed());
    }
}
