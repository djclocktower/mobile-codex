package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Texts.t;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;
import java.util.function.Predicate;

/** The known projects. A project key survives a replacement SAF URI. */
public final class ProjectRegistry {
    public static final class Project {
        public final String key, name, uri;
        Project(String key, String name, String uri) { this.key = key; this.name = name; this.uri = uri; }
    }

    private final LinkedHashMap<String, Project> projects = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> removed = new LinkedHashMap<>();
    private String selectedKey = "";

    public static ProjectRegistry fromJson(String raw) {
        ProjectRegistry result = new ProjectRegistry();
        if (raw == null || raw.isBlank()) return result;
        // An unreadable list is an error: an empty one would cut the chats off from their projects.
        JSONObject root = Json.parse(raw);
        JSONArray values = root.optJSONArray("projects");
        if (values != null) for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.optJSONObject(i);
            if (value == null) continue;
            String key = value.optString("key"), uri = value.optString("uri"), name = value.optString("name");
            if (!key.isBlank() && !name.isBlank()) result.projects.put(key, new Project(key, name, uri));
        }
        String selected = root.optString("selectedKey");
        if (result.projects.containsKey(selected)) result.selectedKey = selected;
        JSONArray tombstones = root.optJSONArray("removed");
        if (tombstones != null) for (int i = 0; i < tombstones.length(); i++) {
            JSONObject value = tombstones.optJSONObject(i); if (value == null) continue;
            String key = value.optString("key"); if (!key.isBlank() && !result.projects.containsKey(key)) result.removed.put(key, value.optString("name", t("Previous project")));
        }
        return result;
    }

    public String selectedKey() { return selectedKey; }
    public Project selected() { return projects.get(selectedKey); }
    public Project get(String key) { return projects.get(key == null ? "" : key); }
    /** The project this folder belongs to, or "". */
    public String keyOf(String uri) {
        for (Project project : projects.values()) if (project.uri.equals(uri)) return project.key;
        return "";
    }

    public Project put(String uri, String name, String keyHint) {
        if (uri == null || uri.isBlank() || name == null || name.isBlank()) throw new IllegalArgumentException(t("Invalid project information."));
        String key = keyHint == null || keyHint.isBlank() ? WorkspacePath.hash(uri) : keyHint;
        for (Project existing : projects.values()) if (existing.uri.equals(uri) && !existing.key.equals(key))
            throw new IllegalArgumentException(t("This folder already belongs to another project."));
        Project value = new Project(key, name, uri);
        projects.put(key, value);
        removed.remove(key);
        selectedKey = key;
        return value;
    }
    public boolean removed(String key) { return removed.containsKey(key == null ? "" : key); }
    public Project remove(String key) {
        Project value = projects.remove(key == null ? "" : key);
        if (value == null) throw new IllegalArgumentException(t("Registered project not found."));
        removed.put(value.key, value.name);
        if (value.key.equals(selectedKey)) selectedKey = "";
        return value;
    }

    /** Changes only the user-facing project label; the stable key and folder URI remain unchanged. */
    public Project rename(String key, String name) {
        String normalizedKey = key == null ? "" : key;
        String normalizedName = name == null ? "" : name.trim();
        Project value = projects.get(normalizedKey);
        if (value == null) throw new IllegalArgumentException(t("Registered project not found."));
        if (normalizedName.isEmpty() || normalizedName.length() > 200) throw new IllegalArgumentException(t("Enter a project name of 1–200 characters."));
        Project renamed = new Project(value.key, normalizedName, value.uri);
        projects.put(normalizedKey, renamed);
        return renamed;
    }

    public void select(String key) {
        key = key == null ? "" : key;
        if (!key.isEmpty() && !projects.containsKey(key)) throw new IllegalArgumentException(t("Registered project not found."));
        selectedKey = key;
    }

    /**
     * Keep sessions attached only while their binding still exists. Removed or
     * otherwise orphaned keys become general chats; transiently unavailable and
     * metadata-only projects remain in {@code projects} and therefore retain the
     * original key.
     */
    public String restoreLegacyKey(String sessionId, String oldKey, String oldName) {
        if (oldKey != null && !oldKey.isBlank()) return projects.containsKey(oldKey) ? oldKey : "";
        for (Project project : projects.values())
            if (project.name.equals(oldName)) return project.key;
        return "";
    }

    public JSONArray entries(Predicate<Project> available) {
        JSONArray out = new JSONArray();
        for (Project project : projects.values()) out.put(Json.obj("key", project.key, "name", project.name, "available", available.test(project)));
        return out;
    }

    public String toJson() {
        JSONArray values = new JSONArray();
        for (Project project : projects.values()) values.put(Json.obj("key", project.key, "name", project.name, "uri", project.uri));
        JSONArray tombstones = new JSONArray();
        for (Map.Entry<String, String> value : removed.entrySet()) tombstones.put(Json.obj("key", value.getKey(), "name", value.getValue()));
        return Json.obj("selectedKey", selectedKey, "projects", values, "removed", tombstones).toString();
    }
}
