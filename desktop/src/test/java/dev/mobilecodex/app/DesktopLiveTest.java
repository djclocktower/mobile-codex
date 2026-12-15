package dev.mobilecodex.app;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Runs the packaged programs for real on the machine the build runs on: starts Codex, installs
 * the Claude and Gemini CLIs with their official installers and opens each sign-in. It downloads
 * from the network, so it only runs when ENSEMBLE_LIVE_TESTS is set (the PC build does that).
 */
public class DesktopLiveTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private DesktopServer server;
    private String cookie;
    private final String page = "live-page-0001";
    private final List<JSONObject> events = new ArrayList<>();
    private int next;

    private HttpURLConnection open(String method, String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(server.origin() + path).toURL().openConnection(java.net.Proxy.NO_PROXY);
        connection.setRequestMethod(method);
        if (cookie != null) connection.setRequestProperty("Cookie", cookie);
        return connection;
    }
    /** Events are kept, not consumed: a setup can report before the call that started it is answered. */
    private JSONObject await(String what, int from, int seconds, Predicate<JSONObject> wanted) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        for (int index = from; System.nanoTime() < end;) {
            JSONObject event;
            synchronized (events) { event = index < events.size() ? events.get(index) : null; }
            if (event == null) { Thread.sleep(200); continue; }
            index++;
            if (wanted.test(event)) return event;
        }
        throw new AssertionError("Timed out waiting for " + what);
    }
    private int mark() { synchronized (events) { return events.size(); } }
    private JSONObject call(String action, JSONObject args, int seconds) throws Exception {
        String id = "live-" + ++next;
        int from = mark();
        HttpURLConnection request = open("POST", "/bridge?page=" + page);
        request.setRequestProperty("X-Mobile-Codex", "1"); request.setDoOutput(true);
        request.getOutputStream().write(new JSONObject().put("id", id).put("action", action).put("args", args).toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(204, request.getResponseCode());
        JSONObject response = await(action, from, seconds, e -> e.optString("name").equals("response") && id.equals(e.optJSONObject("data").optString("id"))).getJSONObject("data");
        assertTrue(action + " failed: " + response, response.isNull("error"));
        return response.optJSONObject("result");
    }
    private static String shown(JSONObject data) {
        // Sign-in links carry one-time secrets; the build log only needs to show that one appeared.
        return (data.optString("kind") + ": " + data.optString("text", data.optString("url", data.optString("code")))).replaceAll("\\s+", " ")
            .replaceAll("(https://[^?\\s]{0,60})\\S*", "$1…");
    }
    /** Collects one provider's setup events until the predicate matches or the process ends. */
    private List<JSONObject> setup(String provider, int from, int seconds, Predicate<JSONObject> done) throws Exception {
        List<JSONObject> seen = new ArrayList<>();
        await(provider + " setup", from, seconds, e -> {
            if (!e.optString("name").equals("agents.setup")) return false;
            JSONObject data = e.optJSONObject("data");
            if (!provider.equals(data.optString("provider"))) return false;
            seen.add(data);
            System.out.println("[" + provider + "] " + shown(data));
            return data.optString("kind").equals("exit") || done.test(data);
        });
        return seen;
    }

    @Test public void bundledProgramsRunCodexAndBothAgentCommandLines() throws Exception {
        assumeTrue(System.getenv("ENSEMBLE_LIVE_TESTS") != null);
        File tools = HostPrograms.bundled();
        assertNotNull("the build must hand its bundled programs to the tests", tools);
        DesktopContext context = new DesktopContext(temporary.newFolder("data"));
        assertTrue("Codex must come from the bundle", new DevTools(context).codexBinary().toPath().startsWith(tools.toPath()));
        assertEquals("", DevTools.providerBlocker());
        if (HostPrograms.WINDOWS) {
            assertTrue(DevTools.python().toPath().startsWith(tools.toPath()));
            // A build machine's own Git for Windows must not stand in for the bundle: most PCs have none.
            File bash = HostPrograms.gitBash();
            assertTrue("Git Bash must be bundled for Claude Code, found " + bash, bash != null && bash.toPath().startsWith(tools.toPath()));
        }
        DesktopApp app = new DesktopApp(context, "test");
        server = new DesktopServer(app, 0);
        server.start();
        try {
            HttpURLConnection entry = open("GET", server.entry().substring(server.origin().length()));
            entry.setInstanceFollowRedirects(false);
            assertEquals(302, entry.getResponseCode());
            String issued = entry.getHeaderField("Set-Cookie");
            cookie = issued.substring(0, issued.indexOf(';'));
            HttpURLConnection stream = open("GET", "/events?page=" + page);
            Thread reader = new Thread(() -> {
                try (BufferedReader lines = new BufferedReader(new InputStreamReader(stream.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = lines.readLine()) != null;) if (line.startsWith("data: ")) { JSONObject event = new JSONObject(line.substring(6)); synchronized (events) { events.add(event); } }
                } catch (Exception ignored) { }
            });
            reader.setDaemon(true); reader.start();

            // What the page does on load; engine events only reach an attached page.
            call("desktop.ready", new JSONObject(), 60);
            System.out.println("devtools: " + call("devtools.check", new JSONObject(), 120));
            call("runtime.start", new JSONObject(), 120);
            JSONObject state = null;
            for (int i = 0; i < 60; i++) {
                state = call("state", new JSONObject(), 30);
                if (state.optBoolean("ready")) break;
                Thread.sleep(1000);
            }
            System.out.println("codex: ready=" + state.optBoolean("ready") + " auth=" + state.optString("authState") + " status=" + state.optString("status"));
            assertTrue("Codex did not start: " + state.optString("status"), state.optBoolean("ready"));
            assertTrue(state.getJSONObject("linux").getBoolean("enabled"));

            for (String provider : new String[] {"claude", "agy"}) {
                int from = mark();
                call("agents.provider.install", new JSONObject().put("provider", provider), 60);
                List<JSONObject> install = setup(provider, from, 600, e -> false);
                JSONObject last = install.get(install.size() - 1);
                assertEquals(provider + " install: " + install, "exit", last.optString("kind"));
                assertEquals(provider + " install: " + install, 0, last.optInt("code", -1));
            }
            JSONObject checked = call("agents.providers.check", new JSONObject().put("force", true), 320);
            JSONArray providers = checked.getJSONArray("providers");
            for (int i = 0; i < providers.length(); i++) {
                JSONObject provider = providers.getJSONObject(i);
                System.out.println("provider " + provider.optString("id") + ": state=" + provider.optString("state") + " auth=" + provider.optString("auth")
                    + " version=" + provider.optString("version") + " reason=" + provider.optString("reason"));
                assertFalse(provider.toString(), List.of("missing", "unavailable", "unsupported", "unchecked").contains(provider.optString("state")));
                assertFalse(provider.toString(), provider.optString("version").isEmpty());
            }
            // A turn is a plain pipe conversation: whatever the account's state, the CLI must receive the
            // message and answer in its stream format rather than exit without a word.
            DevTools host = new DevTools(context);
            File turn = new File(context.getFilesDir(), "rooms/work/claude/live-turn");
            assertTrue(turn.mkdirs());
            for (String name : new String[] {"provider-runtime.py", "terminal_io.py", "mobile-mcp.py"})
                java.nio.file.Files.copy(new File(context.getFilesDir(), "rooms/runtime/" + name).toPath(), new File(turn, name).toPath());
            java.nio.file.Files.writeString(new File(turn, "run.json").toPath(), new JSONObject().put("mode", "chat").put("approvalMode", "ask").toString());
            ProcessBuilder runner = new ProcessBuilder(host.providerCommand("claude", "run", turn)).directory(turn).redirectErrorStream(true);
            host.configure(runner, new File(context.getFilesDir(), ".codex"), host.aliases());
            Process running = runner.start();
            running.getOutputStream().write((new JSONObject().put("type", "user").put("message", new JSONObject().put("role", "user")
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", "Reply with the single word OK.")))) + "\n").getBytes(StandardCharsets.UTF_8));
            running.getOutputStream().close();
            java.util.concurrent.CompletableFuture<String> answer = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return new String(running.getInputStream().readAllBytes(), StandardCharsets.UTF_8); } catch (Exception e) { return "unreadable: " + e; }
            });
            boolean ended = running.waitFor(180, TimeUnit.SECONDS);
            if (!ended) running.destroyForcibly();
            String said = answer.get(30, TimeUnit.SECONDS);
            System.out.println("claude turn: ended=" + ended + " exit=" + (ended ? running.exitValue() : -1) + " said=" + said.replaceAll("\\s+", " ").substring(0, Math.min(700, said.replaceAll("\\s+", " ").length())));
            assertTrue("the CLI answered nothing on its pipes", said.contains("\"type\""));

            // A sign-in is an interactive terminal program: it must get far enough to offer its link or menu.
            for (String provider : new String[] {"claude", "agy"}) {
                int from = mark();
                call("agents.provider.login", new JSONObject().put("provider", provider), 60);
                List<JSONObject> login = setup(provider, from, 120, e -> e.optString("kind").equals("loginLink") || e.optString("text").contains("https://")
                    || (e.optString("kind").equals("screen") && e.optString("text").toLowerCase().contains("google")));
                JSONObject last = login.get(login.size() - 1);
                assertNotEquals(provider + " sign-in ended before asking anything: " + login, "exit", last.optString("kind"));
                from = mark();
                call("agents.provider.stop", new JSONObject().put("provider", provider), 60);
                setup(provider, from, 60, e -> false);
            }
        } finally {
            server.stop(); app.shutdown();
        }
    }
}
