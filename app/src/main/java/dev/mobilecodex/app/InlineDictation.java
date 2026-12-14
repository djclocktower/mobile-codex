package dev.mobilecodex.app;

import android.content.*;
import android.os.*;
import android.speech.*;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.function.Consumer;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;

/** Owns one microphone session. Results use the same durable, scoped receipts as floating chat. */
final class InlineDictation {
    private final Context context;
    private final Consumer<JSONObject> events;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SpeechRecognizer recognizer;
    private JSONObject request;
    private String phase = "idle", partial = "";
    private long started;
    private float level;
    private Runnable deadline;
    InlineDictation(Context context, Consumer<JSONObject> events) { this.context = context; this.events = events; }
    JSONObject prepare(JSONObject draft) throws Exception {
        request = VoiceInput.begin(context, "main", draft);
        partial = ""; level = 0; started = 0;
        phase = "permission"; emit();
        return obj("requestId", request.optString("receiptId"));
    }
    boolean waitingPermission() { return phase.equals("permission"); }
    JSONObject snapshot() { return obj("phase", phase, "partial", partial, "level", level, "elapsedMs", started == 0 ? 0 : SystemClock.elapsedRealtime() - started); }
    private void emit() { events.accept(snapshot()); }
    void start() {
        if (request == null || !waitingPermission()) return;
        if (!SpeechRecognizer.isRecognitionAvailable(context)) { finish("", t("Your device’s speech recognition service is unavailable. Enable it in device settings.")); return; }
        final JSONObject session = request;
        try {
            phase = "starting"; emit();
            recognizer = SpeechRecognizer.createSpeechRecognizer(context);
            recognizer.setRecognitionListener(new RecognitionListener() {
                private boolean current() { return request == session; }
                public void onReadyForSpeech(Bundle params) { if (current() && phase.equals("starting")) { phase = "listening"; started = SystemClock.elapsedRealtime(); emit(); if (deadline != null) handler.removeCallbacks(deadline); } }
                public void onBeginningOfSpeech() { }
                public void onRmsChanged(float rms) { if (current() && phase.equals("listening")) { level = Math.max(0, Math.min(1, (rms + 2) / 12)); emit(); } }
                public void onBufferReceived(byte[] buffer) { }
                public void onEndOfSpeech() { if (current()) transcribing(); }
                public void onError(int error) { if (current()) finish("", errorMessage(error)); }
                public void onResults(Bundle results) {
                    if (!current()) return;
                    String text = resultText(results);
                    finish(text, text.isEmpty() ? t("Speech was not recognized. Please try again.") : "");
                }
                public void onPartialResults(Bundle results) { if (current()) { partial = resultText(results); emit(); } }
                public void onEvent(int type, Bundle params) { }
            });
            Intent intent = VoiceInputActivity.recognitionIntent(AppLanguage.locale(context))
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            recognizer.startListening(intent);
            timeout(15000);
        } catch (RuntimeException error) { finish("", t("Could not start the microphone. Check microphone permission and speech recognition settings.")); }
    }
    static String resultText(Bundle results) {
        ArrayList<String> values = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (values != null) for (String value : values) if (value != null && !value.isBlank()) return value.trim();
        return "";
    }
    static String errorMessage(int code) {
        return switch (code) {
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> t("Microphone permission is required. Allow microphone access in app permissions.");
            case SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> t("Speech was not recognized. Please try again.");
            case SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> t("Could not connect to the speech recognition service. Check your internet connection.");
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> t("Another app is using speech recognition. Try again shortly.");
            default -> t("Speech recognition stopped. Please try again.");
        };
    }
    void denied() { if (waitingPermission()) finish("", errorMessage(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)); }
    void stop() { if (recognizer != null && (phase.equals("listening") || phase.equals("starting"))) { transcribing(); try { recognizer.stopListening(); } catch (RuntimeException error) { finish("", errorMessage(SpeechRecognizer.ERROR_CLIENT)); } } }
    private void transcribing() { phase = "transcribing"; level = 0; emit(); timeout(15000); }
    private void timeout(long delay) {
        if (deadline != null) handler.removeCallbacks(deadline);
        JSONObject session = request;
        deadline = () -> { if (request == session && session != null) { if (phase.equals("listening")) stop(); else finish("", t("Speech recognition timed out. Please try again.")); } };
        handler.postDelayed(deadline, delay);
    }
    void cancel() { if (request != null) finish("", ""); }
    private void finish(String text, String error) {
        if (request == null) return;
        JSONObject completed = request;
        request = null; // Invalidate late callbacks before cancel/destroy.
        if (deadline != null) handler.removeCallbacks(deadline);
        if (recognizer != null) { SpeechRecognizer old = recognizer; recognizer = null; try { old.cancel(); } catch (RuntimeException ignored) {} old.destroy(); }
        phase = "idle"; partial = ""; level = 0; started = 0;
        try { VoiceInput.complete(context, completed, text, error); }
        catch (Exception failure) {
            // Do not discard a transcript when durable storage is full. Offer a selectable copy.
            VoiceInput.release(context, completed.optString("receiptId"));
            android.widget.TextView message = new android.widget.TextView(context); message.setPadding(32, 24, 32, 24); message.setTextIsSelectable(true);
            message.setText(text.isEmpty() ? t("Could not save the voice input result.") : text);
            new android.app.AlertDialog.Builder(context).setTitle(t("Could not save the voice result"))
                .setView(message).setPositiveButton(t("Copy and close"), (dialog, which) -> {
                    if (!text.isEmpty()) context.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(t("Dictation"), text));
                }).show();
        }
        emit();
    }
}
