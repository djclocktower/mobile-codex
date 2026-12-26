package android.webkit;

import java.net.URLConnection;
import java.util.Locale;
import java.util.Map;

public final class MimeTypeMap {
    private static final MimeTypeMap INSTANCE = new MimeTypeMap();
    // Types the JDK's table lacks or names differently from Android.
    private static final Map<String, String> EXTRA = Map.ofEntries(
        Map.entry("md", "text/markdown"), Map.entry("csv", "text/csv"), Map.entry("json", "application/json"),
        Map.entry("js", "text/javascript"), Map.entry("css", "text/css"), Map.entry("svg", "image/svg+xml"),
        Map.entry("webp", "image/webp"), Map.entry("zip", "application/zip"), Map.entry("pdf", "application/pdf"),
        Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"));
    private MimeTypeMap() {}
    public static MimeTypeMap getSingleton() { return INSTANCE; }
    public String getMimeTypeFromExtension(String extension) {
        if (extension == null || extension.isEmpty()) return null;
        String key = extension.toLowerCase(Locale.ROOT), known = EXTRA.get(key);
        return known != null ? known : URLConnection.guessContentTypeFromName("file." + key);
    }
}
