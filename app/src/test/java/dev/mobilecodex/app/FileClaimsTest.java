package dev.mobilecodex.app;

import org.junit.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

public class FileClaimsTest {
    private final FileClaims claims = new FileClaims("/work/My App/");

    @Test public void onePathHasOneName() {
        for (String path : List.of("src/a.js", "./src/a.js", "src//a.js", "src/x/../a.js", "src\\a.js", "/work/My App/src/a.js", " src/a.js "))
            assertEquals(path, "src/a.js", claims.canonical(path));
        assertEquals("src/a.js", new FileClaims("C:\\Work\\app").canonical("c:\\work\\App\\src\\a.js"));
        assertEquals("a..b/.env", claims.canonical("a..b/.env"));
        for (String path : List.of("../a.js", "src/../../a.js", "/etc/passwd", "/work/My Apple/a.js", "D:\\a.js"))
            assertTrue(path, assertThrows(IllegalArgumentException.class, () -> claims.canonical(path)).getMessage().contains("outside the project"));
        for (String path : new String[]{"", ".", "src/..", "/work/My App", null}) assertThrows(IllegalArgumentException.class, () -> claims.canonical(path));
    }
    @Test public void aFileBelongsToTheFirstUntilReleased() {
        assertNull(claims.blocking("src/a.js", "codex"));
        claims.take("src/a.js", "codex", "t1");
        claims.take("src/a.js", "codex", "t1");
        assertEquals(1, claims.all().size());
        assertNull("its owner goes on", claims.blocking("src/a.js", "codex"));
        FileClaims.Claim other = claims.blocking("SRC/A.js", "gemini");
        assertEquals("codex", other.owner);
        assertEquals("t1", other.taskId);
        assertNull(claims.blocking("src/a.jsx", "gemini"));
        claims.refuse(other, "gemini");
        assertEquals(Map.of(), claims.release("claude"));
        assertEquals(Map.of("src/a.js", Set.of("gemini")), claims.release("codex"));
        assertEquals(Map.of(), claims.release("codex"));
        assertNull(claims.blocking("src/a.js", "gemini"));
    }
    @Test public void aFolderCannotBeMovedAwayFromUnderATeammate() {
        claims.take("src/ui/a.js", "codex", "t1");
        assertNotNull(claims.blocking("src", "gemini"));
        assertNotNull(claims.blocking("src/ui", "gemini"));
        assertNull(claims.blocking("src/u", "gemini"));
        claims.take("lib", "gemini", "t2");
        assertEquals("lib", claims.blocking("lib/new.js", "codex").path);
    }
    @Test public void theJsonNamesPathOwnerAndTask() {
        claims.take("a.js", "codex", "t1");
        org.json.JSONObject row = claims.json().optJSONObject(0);
        assertEquals(List.of("a.js", "codex", "t1"), List.of(row.optString("path"), row.optString("owner"), row.optString("taskId")));
        assertEquals(List.of("a.js"), claims.of("codex"));
        claims.clear();
        assertEquals(0, claims.json().length());
    }
}
