package android.net;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Hierarchical URIs only: scheme://authority/path. Queries and fragments are kept but not parsed. */
public final class Uri {
    private final String text, scheme, authority, encodedPath;
    private Uri(String text) {
        this.text = text;
        int colon = text.indexOf(':');
        scheme = colon > 0 ? text.substring(0, colon) : null;
        String rest = colon > 0 ? text.substring(colon + 1) : text;
        int end = rest.length();
        for (char stop : new char[]{'?', '#'}) { int at = rest.indexOf(stop); if (at >= 0 && at < end) end = at; }
        rest = rest.substring(0, end);
        if (rest.startsWith("//")) {
            int slash = rest.indexOf('/', 2);
            authority = slash < 0 ? rest.substring(2) : rest.substring(2, slash);
            encodedPath = slash < 0 ? "" : rest.substring(slash);
        } else { authority = null; encodedPath = rest; }
    }
    public static Uri parse(String value) { return new Uri(value); }
    public String getScheme() { return scheme; }
    public String getAuthority() { return authority; }
    public String getHost() {
        if (authority == null) return null;
        String host = authority.substring(authority.lastIndexOf('@') + 1);
        int port = host.lastIndexOf(':');
        return port >= 0 && host.indexOf(']') < port ? host.substring(0, port) : host;
    }
    public String getEncodedPath() { return encodedPath; }
    public String getPath() { return decode(encodedPath); }
    public List<String> getPathSegments() {
        List<String> segments = new ArrayList<>();
        for (String part : encodedPath.split("/")) if (!part.isEmpty()) segments.add(decode(part));
        return segments;
    }
    public String getLastPathSegment() { List<String> segments = getPathSegments(); return segments.isEmpty() ? null : segments.get(segments.size() - 1); }
    /** Percent-encodes everything except RFC 2396 unreserved characters, like Android. */
    public static String encode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 255;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || "_-!.~'()*".indexOf(c) >= 0) out.append((char) c);
            else out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16))).append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
        }
        return out.toString();
    }
    public static String decode(String value) {
        if (value == null) return null;
        if (value.indexOf('%') < 0) return value;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '%' && i + 2 < bytes.length && Character.digit(bytes[i + 1], 16) >= 0 && Character.digit(bytes[i + 2], 16) >= 0) {
                out.write(Character.digit(bytes[i + 1], 16) * 16 + Character.digit(bytes[i + 2], 16)); i += 2;
            } else out.write(bytes[i]);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
    @Override public String toString() { return text; }
    @Override public boolean equals(Object other) { return other instanceof Uri uri && uri.text.equals(text); }
    @Override public int hashCode() { return text.hashCode(); }
}
