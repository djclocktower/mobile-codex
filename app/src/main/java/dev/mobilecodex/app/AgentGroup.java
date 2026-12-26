package dev.mobilecodex.app;

import org.json.*;
import java.util.*;

/** The agents by name, and how earlier versions stored which of them a chat had: Codex was always there, others were invited. */
final class AgentGroup {
    private AgentGroup() {}
    static final String FILES = " For files, use the shared working directory and relative paths. Verify each file exists before linking it as [Download name](./name.ext). For images also use ![Preview](./name.png). Never link to /tmp, /mnt/data or sandbox: paths.";
    private static final Map<String, String> NAMES = Map.of("codex", "Codex", "claude", "Claude", "gemini", "Gemini", "local", "Local");

    static String name(String agent) { return NAMES.getOrDefault(agent, agent); }
    /** The invited agents of an old chat, in the order they were added. */
    private static List<JSONObject> invited(JSONObject chat) {
        List<JSONObject> out = new ArrayList<>(); JSONArray agents = chat.optJSONArray("agents");
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent != null && agent.optBoolean("enabled", true) && NAMES.containsKey(agent.optString("id"))) out.add(agent);
        }
        return out;
    }
    static boolean grouped(JSONObject chat) { return !invited(chat).isEmpty(); }
    /** What an old chat remembers of an invited agent, or null. */
    static JSONObject member(JSONObject chat, String agent) {
        return invited(chat).stream().filter(row -> row.optString("id").equals(agent)).findFirst().orElse(null);
    }
    static List<String> participants(JSONObject chat) {
        List<String> agents = new ArrayList<>(List.of("codex"));
        for (JSONObject agent : invited(chat)) agents.add(agent.optString("id"));
        return agents;
    }
}
