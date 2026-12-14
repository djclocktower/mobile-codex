package dev.mobilecodex.app;

import java.util.*;
import java.io.IOException;
import org.json.*;
import static dev.mobilecodex.app.core.Json.obj;

/** Finite batches. Model output cannot authorize extra work beyond the user's budget. */
final class TeamPlan {
    private record Phase(String name, List<String> members, String instruction) {}
    private final List<Phase> phases = new ArrayList<>();
    final String mode, lead, profile;
    final JSONObject settings;
    final int ceiling;
    private final boolean code;
    private String maker;
    private static final java.util.regex.Pattern CREATION=java.util.regex.Pattern.compile(
        "(?iu)\\b(create|make|design|draft|draw|build|generate|render|export|produce|write|revise|redraw|redesign|implement|develop|illustrate|update|edit|fix|save|convert|sketch|model a|send me|give me a file|put it in|turn it into|change it|refine|improve it|blueprints?|drawings?|pdf|svg|png|spreadsheet|slides|diagram|cad|deliverable|work together)\\b");
    boolean shared(){return maker!=null;}
    boolean advising(){return shared() && at==0;}
    // Keep the user's actual request and attachments intact for a single final maker.
    void coordinate(String text,List<String> targets) {
        if(!mode.equals("chat")||!settings.has("budget")||targets.size()<2)return;
        if(!code&&!settings.optBoolean("together")&&!CREATION.matcher(text).find())return;
        if(targets.size()>limit)throw new IllegalArgumentException("Raise the call budget or mention fewer agents.");
        maker=targets.contains(lead)?lead:targets.stream().filter(id->!id.equals("local")).findFirst().orElse(null);
        if(maker==null)return;
        List<String> peers=new ArrayList<>(targets); peers.remove(maker);
        phases.add(new Phase("Team input",peers,AgentGroup.name(maker)+" will produce the shared result after this round. Give only short, concrete input for the lead. Do not produce an alternative, create files, publish links or claim delivery."));
        phases.add(new Phase("Delivery",List.of(maker),"You are the sole maker. Incorporate useful teammate input into a single shared result. Make only the requested versions. Verify the actual output, then provide one final answer with working file links."));
    }
    private int at, calls;
    private final int limit;
    private final Set<String> passed=new HashSet<>(), seen=new HashSet<>();
    final Map<String,String> direction=new HashMap<>();
    final Set<String> paused=new LinkedHashSet<>();
    boolean truncated, rejected;
    String reportId="", reason="";
    boolean reporting() { return managed() && at==phases.size()-1; }
    boolean auto(){return mode.equals("auto");}
    boolean fixed(){return managed()||auto();}
    boolean managed(){return !phases.isEmpty();}
    boolean exhausted(){return calls>=limit;}
    void stop(String why){truncated=true;reason=why;}

    TeamPlan(JSONObject options,List<String> team){
        settings=options==null?new JSONObject():options;
        mode=settings.optString("mode","chat");
        code=settings.optBoolean("code");
        profile=settings.optString("profile","balanced");
        ceiling=Math.min(100,Math.max(1,settings.optInt("ceiling",100)));
        lead=settings.isNull("leader")?(team.contains("claude")?"claude":"codex"):settings.optString("leader");
        if("local".equals(lead)||!team.contains(lead))throw new IllegalArgumentException("Invite the selected lead first.");
        List<String> peers=new ArrayList<>(team);peers.remove(lead);
        List<String> primary=List.of(lead);
        Phase independent=new Phase("Independent answers",team,"Work independently on the original request. State assumptions and evidence. Do not edit files.");
        Phase draft=new Phase("Draft",primary,"Prepare a concrete draft for review. Explain assumptions and checks. Defer edits until delivery.");
        Phase report=new Phase("Final report",primary,"Consolidate into one self-contained deliverable. Verify material claims, resolve disagreements with evidence and flag unknowns. Include actual file paths, test results and remaining work. Never claim unverified changes.");
        switch(mode){
            case "manager","hierarchy" -> {
                phases.add(new Phase("Delegating",primary,"As project manager give each of "+String.join(", ",peers)+" one distinct named assignment and acceptance criteria. Summarize attachment context. Only plan this turn."));
                if(mode.equals("hierarchy") && peers.size()>1) {
                    phases.add(new Phase("Subtasks",List.of(peers.get(0)),"Break down the manager's plan into named subtasks for "+String.join(", ",peers)+". Specify how to verify them."));
                }
                phases.add(new Phase("Assignments",peers,"Complete your named assignment. Report evidence and blockers. Respect the user's scope."));
            }
            case "review","devil","gate" -> {
                phases.add(draft);
                phases.add(switch(mode){
                    case "devil" -> new Phase("Devil’s advocate",peers,"Stress-test the draft. Find the strongest counterexample, failure scenarios and invalid assumptions. Do not edit files.");
                    case "gate" -> new Phase("Approval gate",peers,"Independently verify the draft against the original request. Do not edit files. Begin with a line containing only PASS if acceptable or FAIL if any material problem remains. Give evidence.");
                    default -> new Phase("Peer review",peers,"Independently review the draft for mistakes and omissions. Rank issues, give evidence and suggest corrections. Do not edit files.");
                });
            }
            case "consensus","blind","debate" -> {
                phases.add(independent);
                int rounds=mode.equals("blind")?0:mode.equals("debate")?Math.max(1,Math.min(4,settings.optInt("rounds",2))):1;
                for(int i=1;i<=rounds;i++) phases.add(new Phase(mode.equals("debate")?"Debate "+i:"Reconciliation",team,
                    "Compare the other proposals. Test the strongest disagreement, revise your position if warranted and state remaining dissent. Do not edit files. Begin with AGREED on its own line only when the team agrees."));
            }
            case "chat","auto" -> {}
            default -> throw new IllegalArgumentException("Unknown workflow");
        }
        if(managed()){
            if(peers.isEmpty())throw new IllegalArgumentException("Invite a teammate before starting a workflow.");
            phases.add(report);
        }
        int needed=phases.stream().mapToInt(p->p.members.size()).sum();
        limit=Math.min(20,Math.max(1,settings.optInt("budget",managed()?needed:settings.optInt("limit",6))));
        if(needed>limit)throw new IllegalArgumentException("This workflow needs "+needed+" calls. Increase the budget or select a shorter workflow.");
    }
    List<String> batch(){return phases.get(at).members;}
    void answer(String id,String message,String messageId){
        if(reporting() && (shared()?maker:lead).equals(id) && !message.isBlank()) reportId=messageId;
        String first=signal(message);
        if(mode.equals("gate") && at==1 && first.equals("PASS"))passed.add(id);
        if(mode.equals("debate") && at>0 && first.equals("AGREED"))passed.add(id);
    }
    /** The first line as a bare upper-case word: models often write **PASS**, `PASS`, "Pass." or "# AGREED". */
    static String signal(String message){
        String first=message.strip().split("\\R",2)[0];
        return first.replaceAll("^[\\s>#*_`\"'\\[(-]+|[\\s*_`\"'\\])!.:;,-]+$","").trim().toUpperCase(Locale.ROOT);
    }
    boolean repeated(String id,String reply) {
        String clean=reply.trim().replaceAll("\\s+"," ").toLowerCase(Locale.ROOT);
        if(clean.length()<18)return false;
        if(seen.add(id+"\n"+clean))return false;
        stop("Repeated handoff stopped");return true;
    }
    boolean advance(){
        if(truncated||at+1>=phases.size())return false;
        if(mode.equals("gate") && at==1 && !passed.containsAll(batch())){
            rejected=true;reason="Reviewers did not all approve the draft";return false;
        }
        if(mode.equals("debate") && at>0 && passed.containsAll(batch()))at=phases.size()-1;
        else at++;
        passed.clear(); return true;
    }
    boolean reserve(){
        if(exhausted()){stop("Call budget reached");return false;}
        calls++;return true;
    }
    String instruction(String id){
        String result=code?"\n[Code Mode] Inspect the project and follow its conventions. Use minimal changes, run relevant checks if permitted and report the diff and test outcome. Never raise permissions.":"";
        if(managed())result+="\n[Ensemble • "+phases.get(at).name+" • "+id+"] "+phases.get(at).instruction+" The app schedules turns. Do not summon agents. Respond in the user's language.";
        if(advising())result+=id.equals("codex")?" Check feasibility and supply relevant details from attached inputs. Do not modify anything.":id.equals("claude")?" Focus on design decisions and constraints.":" Focus on independent checks and likely mistakes.";
        if(auto())result+="\n[Auto] You own this request. Answer directly without summoning other agents.";
        if(profile.equals("economy"))result+="\nPrefer a concise answer and avoid unnecessary tools.";
        if(profile.equals("speed"))result+="\nPrioritize the quickest verifiable solution.";
        if(profile.equals("deep"))result+="\nCheck assumptions and independently verify the result before concluding.";
        if(direction.containsKey(id))result+="\nUser redirection for this turn: "+direction.get(id);
        return result;
    }
    JSONObject view(String status){
        return obj("mode",mode,"code",code,"status",status,"stage",managed()?phases.get(at).name:auto()?"Automatic routing":"Discussion",
            "step",at+1,"steps",phases.size(),"calls",calls,"limit",limit,"truncated",truncated,"reportId",reportId,"reason",reason,
            "leader",shared()?maker:lead,"paused",new JSONArray(paused),"redirected",new JSONArray(direction.keySet()));
    }
}
