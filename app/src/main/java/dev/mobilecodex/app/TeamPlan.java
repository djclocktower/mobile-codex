package dev.mobilecodex.app;

import java.util.List;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

/** Finite batches. Only the user's choice, never generated text, selects a managed plan. */
final class TeamPlan {
    private record Phase(String name, List<String> members, String instruction) {}
    private final List<Phase> phases;
    private final String mode;
    private final boolean code;
    private int at;
    private int calls;
    private final int limit;
    boolean truncated;
    String reportId = "";
    boolean reporting() { return managed() && at == phases.size()-1; }

    TeamPlan(JSONObject options, List<String> team) {
        mode = options == null ? "chat" : options.optString("mode","chat");
        code = options != null && options.optBoolean("code");
        List<String> peers = team.subList(1, team.size());
        List<String> lead = List.of("codex");
        Phase report = new Phase("Final report", lead,
            "Consolidate the work into one self-contained deliverable. Verify material claims, resolve disagreements with evidence, flag unknowns and missing responses. Include any actual file paths, test results and remaining work. Do not claim unverified changes.");
        Phase independent = new Phase("Independent answers",team,
            "Independently propose a solution with evidence and assumptions. Do not edit files during this phase.");
        phases = switch(mode) {
            case "manager" -> List.of(
                new Phase("Delegating",lead,"Act as project manager. Give each of "+String.join(", ",peers)+" one distinct named assignment and acceptance criteria. Provide the essential context from attachments. Only plan in this turn."),
                new Phase("Assignments",peers,"Complete your named assignment from the manager. Report evidence and any blockers. Respect the user's scope."),
                report);
            case "review" -> List.of(
                new Phase("Draft",lead,"Prepare a concrete draft for independent review. Explain assumptions and checks. Defer edits until final delivery."),
                new Phase("Peer review",peers,"Independently review the draft for mistakes and omissions. Rank issues, give evidence and suggest corrections. Do not edit files."),
                report);
            case "consensus" -> List.of(independent,
                new Phase("Reconciliation",team,"Read the other proposals. Test the strongest disagreement, revise your position if warranted and state any remaining dissent. Do not edit files."), report);
            case "chat" -> List.of();
            default -> throw new IllegalArgumentException("Unknown team workflow");
        };
        if (managed() && peers.isEmpty()) throw new IllegalArgumentException("Invite a teammate before starting a workflow.");
        limit = managed() ? phases.stream().mapToInt(p -> p.members.size()).sum() :
            Math.min(16,Math.max(team.size(), options == null ? 6 : options.optInt("limit",6)));
    }

    boolean managed() { return !phases.isEmpty(); }
    List<String> batch() { return phases.get(at).members; }
    boolean advance() {
        if (at + 1 >= phases.size()) return false;
        at++;
        return true;
    }
    boolean reserve() {
        if (calls >= limit) { truncated = true; return false; }
        calls++;
        return true;
    }
    String instruction(String agent) {
        String result = code ? "\n[Code Mode] Inspect the project and follow its conventions. For requested edits use minimal changes, run relevant checks if permitted and report the diff and test outcome. Never raise permissions." : "";
        if (managed()) result += "\n[Ensemble • "+phases.get(at).name+" • "+agent+"] "+
            phases.get(at).instruction+" The app schedules all turns. Do not summon agents. Respond in the user's language.";
        return result;
    }
    JSONObject view(String status) {
        return obj("mode",mode,"code",code,"status",status,"stage",managed()?phases.get(at).name:"Discussion",
            "step",at+1,"steps",phases.size(),"calls",calls,"limit",limit,"truncated",truncated,"reportId",reportId);
    }
}
