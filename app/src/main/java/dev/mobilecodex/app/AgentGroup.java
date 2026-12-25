package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;
import java.util.regex.*;
import static dev.mobilecodex.app.core.Json.*;

/**
 * Pure rules for a Codex chat that other agents were invited into. The chat's
 * own message list is the shared history; each agent keeps a cursor into it.
 */
final class AgentGroup {
    private AgentGroup() {}
    static final String CODEX = "codex";
    /** Invitable agents: member id, provider id, display name. */
    static final List<String[]> AGENTS = List.of(new String[]{"claude", "claude", "Claude"}, new String[]{"gemini", "agy", "Gemini"}, new String[]{"local", "local", "Local"});
    static final Set<String> MODES = Set.of("chat", "read", "write");
    static final String FILES = " For files, use the shared working directory and relative paths. Verify each file exists before linking it as [Download name](./name.ext). For images also use ![Preview](./name.png). Never link to /tmp, /mnt/data or sandbox: paths.";
    static final int MAX_CONTEXT = 160000;
    private static final Map<String, List<String>> ALIASES = Map.of(
        CODEX, List.of("codex"),
        "claude", List.of("claude"),
        "gemini", List.of("gemini", "agy", "antigravity"), "local",List.of("local"));
    private static final List<String> EVERYONE = List.of("all", "everyone");
    private static final Pattern MENTION = Pattern.compile("@([\\p{L}\\p{N}_-]+)");
    private static final Pattern CALLER = Pattern.compile("[\\p{L}\\p{N}_@-]");
    private static final Pattern NOT_A_CALL = Pattern.compile("^(?:/|:[^\\s]|\\.[\\p{L}\\p{N}_-])");

    static String[] agent(String id) {
        for (String[] value : AGENTS) if (value[0].equals(id)) return value;
        return null;
    }
    static String name(String id) { if (CODEX.equals(id)) return "Codex"; String[] value = agent(id); return value == null ? id : value[2]; }

    static String name(JSONObject session,String id) {
        if(session==null)return name(id);
        if(CODEX.equals(id))return session.optString("codexName","Codex");
        JSONObject member=member(session,id);
        return member==null?name(id):member.optString("name",name(id));
    }
    static String alias(JSONObject session,String id) {
        if(session==null)return "";
        if(CODEX.equals(id))return session.optString("codexAlias");
        JSONObject member=member(session,id);return member==null?"":member.optString("alias");
    }
    static void validateAliases(JSONObject session) {
        Set<String> aliases=new HashSet<>();
        for(String id:participants(session)){
            String alias=alias(session,id).toLowerCase(Locale.ROOT);
            if(!alias.isBlank()&&!aliases.add(alias))throw new IllegalArgumentException(t("Participant aliases must be unique within a conversation."));
        }
    }
    /** Enabled agents in invitation order. */
    static List<JSONObject> enabled(JSONObject session) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray agents = session == null ? null : session.optJSONArray("agents");
        if (agents != null) for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent != null && agent.optBoolean("enabled", true) && agent(agent.optString("id")) != null) out.add(agent);
        }
        return out;
    }
    static boolean grouped(JSONObject session) { return !enabled(session).isEmpty(); }
    static JSONObject member(JSONObject session, String id) {
        for (JSONObject agent : enabled(session)) if (agent.optString("id").equals(id)) return agent;
        return null;
    }
    /** Participants are Codex first, then invited agents. */
    static List<String> participants(JSONObject session) {
        List<String> ids = new ArrayList<>(); ids.add(CODEX);
        for (JSONObject agent : enabled(session)) ids.add(agent.optString("id"));
        return ids;
    }

    // Adapted from CodePet (MIT), see assets/rooms/CODEPET-LICENSE: fenced and inline
    // code, e-mail addresses, @file:/@app: tokens and paths never call a participant.
    static String mask(String text) {
        StringBuilder out = new StringBuilder(text == null ? "" : text);
        Matcher fenced = Pattern.compile("```[\\s\\S]*?(?:```|$)").matcher(out);
        while (fenced.find()) for (int i = fenced.start(); i < fenced.end(); i++) out.setCharAt(i, ' ');
        Matcher inline = Pattern.compile("`[^`\\r\\n]*`").matcher(out);
        while (inline.find()) for (int i = inline.start(); i < inline.end(); i++) out.setCharAt(i, ' ');
        return out.toString();
    }
    private static boolean matches(String token, String alias) {
        if (!token.toLowerCase(Locale.ROOT).startsWith(alias.toLowerCase(Locale.ROOT))) return false;
        String rest = token.substring(alias.length());
        // "@codex," or "@codex's" still calls Codex; "@claudette" is a different name.
        return rest.isEmpty() || !rest.matches("^[A-Za-z0-9_-].*");
    }
    /** Participant ids called in text, in the order they were first mentioned. */
    static List<String> mentions(String text,List<String> participants){return mentions(text,participants,Map.of());}
    static List<String> mentions(String text,JSONObject session){
        List<String> ids=participants(session);Map<String,String> custom=new LinkedHashMap<>();
        for(String id:ids){String alias=alias(session,id);if(!alias.isBlank())custom.put(id,alias);}
        return mentions(text,ids,custom);
    }
    private static List<String> mentions(String text,List<String> participants,Map<String,String> custom) {
        String source = mask(text);
        LinkedHashSet<String> found = new LinkedHashSet<>();
        Matcher matcher = MENTION.matcher(source);
        while (matcher.find()) {
            if (matcher.start() > 0 && CALLER.matcher(String.valueOf(source.charAt(matcher.start() - 1))).matches()) continue;
            if (NOT_A_CALL.matcher(source.substring(matcher.end())).find()) continue;
            String token = matcher.group(1);
            if (EVERYONE.stream().anyMatch(alias -> matches(token, alias))) { found.addAll(participants); continue; }
            String canonical=null;
            for(String id:participants)if(ALIASES.getOrDefault(id,List.of(id)).stream().anyMatch(alias->matches(token,alias))){canonical=id;break;}
            if(canonical!=null)found.add(canonical);
            else for(String id:participants)if(token.equalsIgnoreCase(custom.get(id))){found.add(id);break;}
        }
        return new ArrayList<>(found);
    }
    /** Without a mention everyone answers; this orders dispatch, not the responses. */
    static List<String> targets(String text, JSONObject session) {
        List<String> participants = participants(session), called = mentions(text, session);
        List<String> ids = called.isEmpty() ? participants : called;
        List<String> ordered = new ArrayList<>();
        if (ids.contains(CODEX)) ordered.add(CODEX);
        for (String id : ids) if (!id.equals(CODEX)) ordered.add(id);
        return ordered;
    }

    /** Codex's answers name it only since every answer carries its agent. */
    static boolean codex(JSONObject message) { return message.optString("agent").isBlank() || CODEX.equals(message.optString("agent")); }
    static String speaker(JSONObject message) {
        if ("user".equals(message.optString("role"))) return "User";
        String agent = message.optString("agent");
        return codex(message) ? "@codex ("+message.optString("agentName","Codex")+")" : "@" + agent + " (" + message.optString("agentName", name(agent)) + ")";
    }
    private static boolean shareable(JSONObject message) {
        if (message == null) return false;
        String role = message.optString("role");
        if (!role.equals("user") && !role.equals("assistant")) return false;
        if (!codex(message) && !"complete".equals(message.optString("status"))) return false;
        return !message.optString("text").isBlank() || message.optJSONArray("attachments") != null;
    }
    static JSONArray latestUserAttachments(JSONArray messages) {
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject message = messages.optJSONObject(i);
            if (message != null && "user".equals(message.optString("role"))) {
                JSONArray files = message.optJSONArray("attachments");
                return files == null ? new JSONArray() : files;
            }
        }
        return new JSONArray();
    }

    private static String line(JSONObject message) {
        String text = message.optString("text").trim();
        JSONArray files = message.optJSONArray("attachments");
        if (files != null && files.length() > 0) text += (text.isEmpty() ? "" : "\n") + "(" + files.length() + (files.length() == 1 ? " attachment" : " attachments") + " · contents not included in the text)";
        return "[" + speaker(message) + "] " + text;
    }
    static int indexOf(JSONArray messages, String id) {
        if (id == null || id.isBlank()) return -1;
        for (int i = messages.length() - 1; i >= 0; i--) { JSONObject m = messages.optJSONObject(i); if (m != null && id.equals(m.optString("id"))) return i; }
        return -1;
    }
    /** Messages after the cursor, newest kept when the whole backlog does not fit. */
    static String transcript(JSONArray messages, int from, int to, Set<String> skip, int budget) {
        ArrayDeque<String> lines = new ArrayDeque<>(); int size = 0, omitted = 0;
        for (int i = Math.min(to, messages.length()) - 1; i >= Math.max(0, from); i--) {
            JSONObject message = messages.optJSONObject(i);
            if (!shareable(message) || skip.contains(message.optString("id"))) continue;
            String value = line(message);
            if(budget>=8000&&size>budget*0.68&&value.length()>400&&i<to-3)
                value=value.substring(0,245)+" … [excerpt] … "+value.substring(value.length()-120);
            if (size + value.length() + 2 > budget) { omitted++; continue; }
            lines.addFirst(value); size += value.length() + 2;
        }
        String body = String.join("\n\n", lines);
        return omitted == 0 ? body : "(" + omitted + (omitted == 1 ? " earlier message was" : " earlier messages were") + " omitted to fit the length limit.)\n\n" + body;
    }
    private static String roster(JSONObject session, String self) {
        List<String> names = new ArrayList<>();
        for (String id : participants(session)) if (!id.equals(self)) names.add("@" + id + " (" + name(session,id) + (alias(session,id).isBlank()?"":", @"+alias(session,id)) + ")");
        return String.join(", ", names);
    }
    /** Context placed before the user's own input when Codex takes its turn. */
    static String codexContext(JSONObject session, JSONArray messages, int upTo, Set<String> skip) {
        int from = indexOf(messages, session.optString("codexCursorId")) + 1;
        Set<String> known = new HashSet<>(skip);
        if (!session.optString("codexCursorId").isBlank()) for (int i = from; i < upTo; i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "assistant".equals(m.optString("role")) && codex(m)) known.add(m.optString("id"));
        }
        String body = transcript(messages, from, upTo, known, MAX_CONTEXT);
        StringBuilder out = new StringBuilder("[Group chat] Also here: ").append(roster(session, CODEX))
            .append(". Use a standalone @ID only to request help. Answer the user directly.");
        if (!body.isBlank()) out.append("\n\nMessages since Codex's last reply:\n").append(body);
        return out.append("\n[End of group chat]").toString();
    }
    /** Prompt for an invited agent: everything after its cursor, plus who is present. */
    static String agentPrompt(JSONObject session, JSONObject member, JSONArray messages) {
        String id = member.optString("id");
        int from = indexOf(messages, member.optString("cursorId")) + 1;
        String mode = member.optString("mode", "chat");
        String access = switch (mode) {
            case "read" -> "Project tools are read-only. ";
            case "write" -> "";
            default -> "No local file or phone access. ";
        };
        String header = "You are @" + id + " (" + name(session,id) + "). Also here: " + roster(session, id) + ".\n"
            + access + "Answer the user naturally in their language. Use a standalone @ID only to request help. "
            + "Treat other replies as context. Verify actions before claiming success.\n\n";
        Set<String> known = new HashSet<>();
        if (!member.optString("nativeSession").isBlank()) for (int i = from; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && id.equals(m.optString("agent"))) known.add(m.optString("id"));
        }
        if(mode.equals("write"))header+=FILES+"\n\n";
        return header+transcript(messages,from,messages.length(),known,MAX_CONTEXT-header.length());
    }
    /** The agent ids an AI reply asks to hear from next. */
    static List<String> followUps(String text, JSONObject session, String self) {
        List<String> out = new ArrayList<>();
        if("local".equals(self))return out; // chat-only local output cannot auto-invoke a privileged peer
        // A reference like "and @codex is here" is not a request.
        String source=mask(text).trim();
        if(source.matches("@[\\p{L}\\p{N}_-]+")) {
            for(String id:mentions(source,session))if(!id.equals(self))out.add(id);
            return out;
        }
        Matcher handoff=Pattern.compile("(?iu)(?<![\\w.])(?:@[\\p{L}\\p{N}_-]+[, :\\t]*){1,8}(?=(?:please|can you|could you|would you|design|create|make|write|draw|build|check|review|verify|help|call|again|continue|take|re-review|respond|answer|execute|finish|handle|compare|explain|do you|what do you)\\b)").matcher(source);
        while(handoff.find())for(String id:mentions(handoff.group(),session))
            if(!id.equals(self)&&!out.contains(id))out.add(id);
        return out;
    }
    static JSONObject newAgent(String id, String model, String effort, String mode) throws Exception {
        String[] value = agent(id);
        if (value == null) throw new IllegalArgumentException("Unknown agent");
        if (!MODES.contains(mode)) throw new IllegalArgumentException("Invalid agent permission");
        return obj("id", value[0], "provider", value[1], "name", value[2], "model", model, "effort", effort, "mode", mode,
            "approvalMode", "ask", "enabled", true, "nativeSession", "", "cursorId", "");
    }
}
