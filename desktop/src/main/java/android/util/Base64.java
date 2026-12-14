package android.util;

public final class Base64 {
    private Base64() {}
    public static final int DEFAULT = 0;
    public static final int NO_WRAP = 2;
    public static String encodeToString(byte[] input, int flags) {
        return (flags & NO_WRAP) != 0 ? java.util.Base64.getEncoder().encodeToString(input) : java.util.Base64.getMimeEncoder(76, new byte[]{'\n'}).encodeToString(input) + "\n";
    }
    public static byte[] decode(String input, int flags) { return java.util.Base64.getMimeDecoder().decode(input); }
}
