package dev.mobilecodex.app;

import org.json.*;
import java.io.*;
import java.util.*;
import java.util.regex.*;

/** Pictures and attached files that no chat shows any more. Copied chats share them, and unsent messages have some too. */
final class Leftovers {
    /** A file that nothing refers to may still wait in an unsent message, which only the screen knows. */
    static final long UNSENT = 30L * 24 * 60 * 60 * 1000;
    private static final Pattern ID = Pattern.compile("(?<![0-9a-f])(?:[0-9a-f]{64}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})(?![0-9a-f])");
    private final File pictures, files;
    Leftovers(File home) { pictures = new File(home, "images"); files = new File(home, "attachments"); }

    /** Every name of a picture or file that is mentioned anywhere in there. What commands printed does not count. */
    static Set<String> ids(Object json) { Set<String> out = new HashSet<>(); collect(json, out); return out; }
    private static void collect(Object value, Set<String> out) {
        if (value instanceof JSONObject object) for (Iterator<String> names = object.keys(); names.hasNext();) { String name = names.next(); if (!name.equals("output") && !name.equals("diff")) collect(object.opt(name), out); }
        else if (value instanceof JSONArray list) for (int i = 0; i < list.length(); i++) collect(list.opt(i), out);
        else if (value instanceof String text) for (Matcher id = ID.matcher(text); id.find();) out.add(id.group());
    }
    /** Those of them that are kept here. */
    Set<String> known(JSONObject chat) {
        Set<String> out = new TreeSet<>(), ids = ids(chat);
        for (File folder : List.of(pictures, files)) for (String name : folder.list() == null ? new String[0] : folder.list()) if (ids.contains(name)) out.add(name);
        return out;
    }
    void remove(Set<String> unused) { for (String id : unused) { delete(new File(files, id)); delete(new File(pictures, id)); } }
    /** Also what a cut off import left behind. */
    void tidy(Set<String> used, long now) {
        for (File folder : List.of(pictures, files)) {
            File[] found = folder.listFiles();
            for (File file : found == null ? new File[0] : found) if (!used.contains(file.getName()) && now - file.lastModified() > UNSENT) delete(file);
        }
    }
    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) child.delete();
        file.delete();
    }
}
