package dev.mobilecodex.app.core;

/** The app is English-only; t() marks user-facing text at UI and error construction sites. */
public final class Texts {
    private Texts() {}
    public static String t(String text) { return text; }
}
