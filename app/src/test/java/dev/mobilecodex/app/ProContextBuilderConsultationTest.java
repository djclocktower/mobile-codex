package dev.mobilecodex.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ProContextBuilderConsultationTest {
    @Test public void consultationCarriesOnlyTheExactCodexPromptWithoutImplicitContextOrPluginRestrictions() throws Exception {
        String prompt = "  Review this code for race conditions → résumé.\nAlso find the material you need in the connected plugins.\n"
            + "API_KEY=example-source-line\n  ";
        JSONObject prepared = ProContextBuilder.buildConsultation(prompt);
        assertEquals(prompt, prepared.getString("prompt"));
        assertEquals(ProContextBuilder.MODEL_ID, prepared.getString("requestedModel"));
        assertEquals(0, prepared.getJSONArray("uploads").length());
        assertEquals(prompt.getBytes(StandardCharsets.UTF_8).length, prepared.getInt("contextBytes"));
        assertFalse(prepared.has("tree"));
        assertFalse(prepared.has("history"));
        assertFalse(prepared.has("instructions"));
        assertFalse(prepared.has("excluded"));
        assertEquals(prepared.getString("contextHash"), ProContextBuilder.buildConsultation(prompt).getString("contextHash"));
    }

    @Test public void blankAndOversizedConsultationsFailWithoutTruncatingTheQuestion() throws Exception {
        for (String prompt : new String[]{null, " \n\t", "x".repeat(50_001)})
            assertThrows(IOException.class, () -> ProContextBuilder.buildConsultation(prompt));
        assertEquals(50_000, ProContextBuilder.buildConsultation("x".repeat(50_000)).getString("prompt").length());
    }
}
