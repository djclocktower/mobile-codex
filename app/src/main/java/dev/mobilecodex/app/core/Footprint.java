package dev.mobilecodex.app.core;

import org.json.*;
import java.util.*;

/**
 * Who changed a file while an agent worked, told from what the steps of its messages say and when they ran.
 * An edit names its file. A command can have changed whatever was written while it ran.
 */
public final class Footprint {
    public enum Owner { TURN, OTHER, UNKNOWN }
    /** A step is reported a moment after it began, and a file system may round the time. */
    private static final long BEFORE = 1000, AFTER = 1000;
    /** @param path the file or folder of an edit, or empty for a command */
    private record Span(String path, long from, long to) {
        boolean names(String file) { return !path.isEmpty() && (file.equals(path) || file.startsWith(path + "/") || file.endsWith("/") && path.startsWith(file)); }
        boolean covers(long at) { return from <= at && at <= to; }
    }
    private final List<Span> own = new ArrayList<>(), others = new ArrayList<>();

    /** @param mine whether the message belongs to the turn itself, or to someone else at work in the same project */
    public Footprint add(JSONObject message, boolean mine) {
        JSONArray parts = message.optJSONArray("parts"); List<Span> spans = mine ? own : others;
        for (int i = 0; parts != null && i < parts.length(); i++) {
            JSONObject step = parts.optJSONObject(i); String kind = step.optString("kind"), state = step.optString("state"), path = clean(step.optString("path"));
            boolean edit = Set.of("edit", "create", "delete").contains(kind);
            if (state.equals("denied") || !(edit ? !path.isEmpty() : Set.of("command", "tool").contains(kind))) continue;
            long from = step.optLong("at") - BEFORE, to = state.equals("running") ? Long.MAX_VALUE : step.optLong("at") + step.optLong("ms") + AFTER;
            spans.add(new Span(edit ? path : "", from, to));
            if (edit && !step.optString("to").isEmpty()) spans.add(new Span(clean(step.optString("to")), from, to));
        }
        return this;
    }
    /** @param written when the file last changed, or 0 when that cannot be told, for example because it is gone */
    public Owner of(String path, long written) {
        boolean named = own.stream().anyMatch(span -> span.names(path));
        // An edit that names the file says more than a command that ran at the same time.
        for (boolean edit : new boolean[]{true, false}) {
            boolean mine = found(own, path, written, edit), theirs = found(others, path, written, edit);
            if (mine && theirs) return Owner.UNKNOWN;
            if (mine) return edit || written > 0 || others.isEmpty() ? Owner.TURN : Owner.UNKNOWN;
            if (theirs) return named ? Owner.UNKNOWN : Owner.OTHER;
        }
        return Owner.UNKNOWN;
    }
    private static boolean found(List<Span> spans, String path, long written, boolean edit) {
        return spans.stream().anyMatch(span -> edit ? span.names(path) && (written == 0 || span.covers(written)) : span.path.isEmpty() && (written == 0 || span.covers(written)));
    }
    /** The files the turn itself changed by name. */
    public Set<String> edited() {
        Set<String> paths = new LinkedHashSet<>();
        for (Span span : own) if (!span.path.isEmpty()) paths.add(span.path);
        return paths;
    }
    private static String clean(String path) { return path.replace('\\', '/').replaceAll("/{2,}", "/").replaceAll("^(\\./)+|/$", ""); }
}
