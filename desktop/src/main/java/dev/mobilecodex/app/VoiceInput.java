package dev.mobilecodex.app;

/** Dictation uses Android's speech services; the PC build has none running. */
final class VoiceInput {
    private VoiceInput() {}
    static boolean active() { return false; }
}
