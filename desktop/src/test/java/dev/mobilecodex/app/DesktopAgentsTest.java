package dev.mobilecodex.app;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.List;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Claude and Gemini run directly on a PC instead of inside the phone's Linux guest. */
public class DesktopAgentsTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void providerRuntimeIsLaunchedFromTheTurnFolderWithItsOwnHomes() throws Exception {
        assumeTrue(DevTools.providerBlocker().isEmpty());
        DesktopContext context = new DesktopContext(temporary.newFolder("data"));
        DevTools tools = new DevTools(context);
        File work = new File(context.getFilesDir(), "rooms/work/claude/setup");
        List<String> argv = tools.providerCommand("claude", "probe", work);
        assertTrue(new File(argv.get(0)).canExecute());
        assertEquals(List.of(new File(work, "provider-runtime.py").getAbsolutePath(), "claude", "probe"), argv.subList(1, argv.size()));

        ProcessBuilder builder = new ProcessBuilder("true");
        tools.configure(builder, new File(context.getFilesDir(), ".codex"), tools.aliases());
        File homes = new File(builder.environment().get("MC_PROVIDER_HOMES"));
        // Personal instructions for each agent are read from this same place.
        assertEquals(homes.toPath().resolve("claude/.claude/CLAUDE.md").toFile().getCanonicalFile(), ProviderInstructions.target(context.getFilesDir(), "claude").toFile());
        assertTrue(homes.isDirectory());
        assertNotNull(builder.environment().get("MC_NODE"));
    }

    @Test public void thisComputerStandsInForTheLinuxEnvironment() throws Exception {
        DesktopContext context = new DesktopContext(temporary.newFolder("data"));
        DevTools tools = new DevTools(context);
        LinuxRuntime linux = new LinuxRuntime(context, tools, () -> { });
        JSONObject status = linux.status();
        boolean ready = DevTools.providerBlocker().isEmpty();
        assertTrue(status.getBoolean("native"));
        assertEquals(ready, status.getBoolean("installed"));
        assertEquals(ready, status.getBoolean("enabled"));
        assertEquals(ready, status.getString("error").isEmpty());
        // Codex is not told about a guest that does not exist.
        assertEquals("", Engine.linuxInstructions(status, false));
        File project = temporary.newFolder("project");
        ProcessBuilder terminal = linux.command("echo hi", project, new File(context.getFilesDir(), ".codex"), tools.aliases());
        assertEquals(project, terminal.directory());
        assertEquals(tools.shell("echo hi"), terminal.command());
    }
}
