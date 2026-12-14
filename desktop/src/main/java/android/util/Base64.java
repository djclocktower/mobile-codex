package android.util;

public final class Base64 {
    private Base64() {}
    public static final int DEFAULT = 0;
    public static final int NO_PADDING = 1, NO_WRAP = 2, URL_SAFE = 8;
    public static String encodeToString(byte[] input, int flags) {
        java.util.Base64.Encoder encoder = (flags & URL_SAFE) != 0 ? java.util.Base64.getUrlEncoder() : java.util.Base64.getEncoder();
        if ((flags & NO_PADDING) != 0) encoder = encoder.withoutPadding();
        String text = encoder.encodeToString(input);
        if ((flags & NO_WRAP) != 0) return text;
        // Android wraps at 76 columns and ends with a newline.
        StringBuilder wrapped = new StringBuilder();
        for (int at = 0; at < text.length(); at += 76) wrapped.append(text, at, Math.min(text.length(), at + 76)).append('\n');
        return wrapped.toString();
    }
    public static byte[] decode(String input, int flags) { return java.util.Base64.getMimeDecoder().decode(input); }
}
