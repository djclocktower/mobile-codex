package dev.mobilecodex.app;

/** Messages that exist only in the PC build, in the app's two languages. */
final class DesktopText {
    private DesktopText() {}
    private static volatile boolean korean;
    static void configure(boolean value) { korean = value; }
    static String pick(String koreanText, String englishText) { return korean ? koreanText : englishText; }
    static String unavailable() { return pick("PC 버전에서는 지원하지 않는 기능입니다.", "This feature is not available in the PC version."); }
}
