package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class ConnectionsTest {
    private static final String CODE_PAGE = "https://claude.ai/oauth/authorize?z-1";
    private final FakeHost host = new FakeHost();
    private Connections connections;

    /** Stands in for the engine: requests are recorded, timers run only when a test lets time pass. */
    private static final class FakeHost implements Connections.Host {
        record Timer(long at, Runnable task) {}
        final List<String> calls = new ArrayList<>(), opened = new ArrayList<>(), finished = new ArrayList<>(), notices = new ArrayList<>();
        final Map<String, JSONObject> checks = new HashMap<>();
        final Map<String, Engine.Reply> replies = new HashMap<>();
        final List<Timer> timers = new ArrayList<>();
        JSONObject linux = obj("supported", true, "installed", true, "enabled", true), login = obj();
        JSONObject codex = obj("authState", "signed_out");
        Exception loginError; IOException browserError;
        long now;
        public void runner(String action, JSONObject args, Engine.Reply reply) {
            String name = action.substring("agents.provider.".length()) + " " + args.optString("provider") + (args.has("text") ? " " + args.optString("text").strip() : "");
            calls.add(name); replies.put(name, reply);
        }
        public JSONObject provider(String runner) { return checks.get(runner); }
        public JSONObject codex() { return codex; }
        public JSONObject beginCodexLogin() throws Exception { calls.add("codex login"); if (loginError != null) throw loginError; return login; }
        public void cancelCodexLogin(String loginId) { calls.add("codex cancel " + loginId); }
        public void signOutCodex() { calls.add("codex logout"); codex = obj("authState", "signed_out"); }
        public JSONObject linux() { return linux; }
        public void installLinux() throws Exception { calls.add("linux install"); linux.put("busy", true).put("state", "downloading").put("totalBytes", 200); }
        public void enableLinux() throws Exception { calls.add("linux enable"); linux.put("enabled", true); }
        public void cancelLinux() { calls.add("linux cancel"); }
        public void openBrowser(String url) throws IOException { if (browserError != null) throw browserError; opened.add(url); }
        public void finished(String message) { finished.add(message); }
        public void notice(String message, String tone) { notices.add(tone + ": " + message); }
        public void later(long milliseconds, Runnable task) { timers.add(new Timer(now + milliseconds, task)); }
        public void changed() { }
        void pass(long minutes) {
            now += minutes * 60_000;
            for (Timer timer; (timer = timers.stream().filter(t -> t.at() <= now).findFirst().orElse(null)) != null;) { timers.remove(timer); timer.task().run(); }
        }
    }

    @Before public void before() {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("provider-defaults-v1", 0).edit().clear().commit();
        connections = new Connections(host, new ProviderSettings(context));
    }
    private CompletableFuture<JSONObject> send(String action, Object... args) throws Exception {
        CompletableFuture<JSONObject> done = new CompletableFuture<>();
        connections.handle(action, obj(args), (result, error) -> { if (error == null) done.complete(result); else done.completeExceptionally(error); });
        return done;
    }
    private void start(String agent) throws Exception { send("connect.start", "agent", agent).get(); host.pass(0); }
    private JSONObject agent(String id) { return connections.snapshot().optJSONObject(id); }
    private void state(String id, String state, String step) {
        JSONObject agent = agent(id);
        assertEquals(agent.toString(), state, agent.optString("state")); assertEquals(agent.toString(), step, agent.optString("step"));
    }
    private void event(String provider, String kind, Object... more) throws Exception {
        JSONObject data = obj(more).put("provider", provider).put("kind", kind);
        connections.runnerEvent(data);
    }
    private void checked(String provider, JSONObject check) { host.checks.put(provider, check); connections.providerChecked(provider); }
    private static JSONObject ready() {
        return obj("state", "ready", "auth", "signed_in", "account", "sam@example.test", "plan", "Max",
            "models", array(obj("id", "opus", "label", "Opus", "efforts", array("low", "high")), obj("id", "haiku", "label", "Haiku", "efforts", array())),
            "usage", array(obj("label", "Current week", "limit", "week", "remainingPercent", 40.6, "resetsAt", "2099-01-01T00:00:00Z")));
    }
    private static String page(String host, String redirect) {
        return "https://" + host + "/authorize?state=s1&redirect_uri=" + URLEncoder.encode(redirect, StandardCharsets.UTF_8);
    }
    private static String claudePage() { return page("claude.com", "http://localhost:4000/callback"); }
    private static void refused(String expected, org.junit.function.ThrowingRunnable action) {
        Throwable error = assertThrows(Throwable.class, action);
        if (error.getCause() != null && error instanceof java.util.concurrent.ExecutionException) error = error.getCause();
        assertTrue(error.getMessage(), error.getMessage().contains(expected));
    }

    @Test public void onePressInstallsSignsInChecksAndReturns() throws Exception {
        host.linux = obj("supported", true, "installed", false, "requiredFreeBytes", 10, "availableBytes", 20);
        state("claude", "disconnected", "");
        start("claude");
        state("claude", "connecting", "installing");
        assertEquals(List.of("linux install"), host.calls);
        host.linux.put("downloadedBytes", 50); connections.linuxChanged();
        assertEquals(0.25, agent("claude").getDouble("progress"), 0);
        host.linux.put("state", "extracting"); connections.linuxChanged();
        assertTrue("an unknown amount of work has no number", agent("claude").isNull("progress"));
        host.linux = obj("supported", true, "installed", true, "enabled", false); connections.linuxChanged();
        assertEquals(List.of("linux install", "linux enable", "connect claude"), host.calls);
        state("claude", "connecting", "preparing");
        event("claude", "step", "step", "installing");
        assertEquals("Installing Claude. This happens once.", agent("claude").getString("detail"));
        event("claude", "step", "step", "opening");
        event("claude", "signInPage", "url", claudePage());
        state("claude", "connecting", "waiting");
        assertEquals(List.of(claudePage()), host.opened);
        assertEquals(claudePage(), agent("claude").getString("url"));
        assertFalse(agent("claude").getBoolean("needsCode"));
        event("claude", "step", "step", "finishing");
        event("claude", "exit", "code", 0);
        state("claude", "connecting", "finishing");
        assertTrue(host.finished.isEmpty());
        checked("claude", ready());
        state("claude", "connected", "");
        assertEquals(List.of("Claude is connected"), host.finished);
        assertFalse(connections.busy());
        JSONObject claude = agent("claude");
        assertEquals("sam@example.test", claude.getString("account")); assertEquals("Max", claude.getString("plan"));
        assertEquals("", claude.getString("url"));
        assertEquals("opus", claude.getString("model"));
        assertEquals("[{\"label\":\"Week\",\"remaining\":41,\"resetsAt\":4070908800000}]", claude.getJSONArray("usage").toString());
    }

    @Test public void theSnapshotHasEveryFieldOfTheContract() throws Exception {
        for (String id : List.of("claude", "codex", "gemini")) {
            Set<String> keys = new TreeSet<>(); agent(id).keys().forEachRemaining(keys::add);
            assertEquals(new TreeSet<>(List.of("id", "name", "state", "step", "progress", "detail", "url", "needsCode", "log", "error",
                "account", "plan", "accounts", "models", "model", "effort", "fast", "usage")), keys);
        }
    }

    @Test public void pressingTwiceStartsOnceAndAConnectedAgentIsLeftAlone() throws Exception {
        start("gemini"); start("gemini");
        assertEquals(List.of("connect agy"), host.calls);
        event("agy", "exit", "code", 0); checked("agy", ready());
        start("gemini");
        assertEquals("a late second press must not replace the account", List.of("connect agy"), host.calls);
        state("gemini", "connected", "");
    }

    @Test public void agentsConnectIndependently() throws Exception {
        host.login = obj("loginId", "l1", "authUrl", page("auth.openai.com", "http://localhost:1455/auth/callback"));
        start("claude"); start("gemini"); start("codex");
        event("claude", "signInPage", "url", claudePage());
        state("claude", "connecting", "waiting"); state("gemini", "connecting", "preparing"); state("codex", "connecting", "waiting");
        event("agy", "error", "text", "Could not install Gemini. Check your internet connection and free space, then press Connect again.");
        event("agy", "exit", "code", 1);
        state("gemini", "error", "");
        assertTrue(agent("gemini").getString("error").startsWith("Could not install Gemini."));
        event("claude", "exit", "code", 0); checked("claude", ready());
        state("claude", "connected", "");
        state("codex", "connecting", "waiting");
    }

    @Test public void twoAgentsShareOneLinuxDownloadAndCancellingOneKeepsIt() throws Exception {
        host.linux = obj("supported", true, "installed", false);
        start("claude"); start("gemini");
        assertEquals(List.of("linux install"), host.calls);
        send("connect.cancel", "agent", "claude").get();
        assertEquals(List.of("linux install"), host.calls);
        host.linux = obj("supported", true, "installed", true, "enabled", true); connections.linuxChanged();
        assertEquals(List.of("linux install", "connect agy"), host.calls);
        send("connect.cancel", "agent", "gemini").get();
        assertFalse(host.calls.contains("linux cancel"));
    }

    @Test public void problemsBeforeTheInstallSayWhatToDo() throws Exception {
        host.linux = obj("supported", true, "installed", false, "requiredFreeBytes", 3_000_000_000L, "availableBytes", 1_500_000_000L);
        start("claude");
        assertEquals("Claude needs 1.5 GB more free space on this phone. Free some up, then press Connect again.", agent("claude").getString("error"));
        host.linux = obj("supported", false, "installed", false);
        start("gemini");
        assertTrue(agent("gemini").getString("error").contains("Codex still works"));
        host.linux = obj("supported", true, "installed", false, "hasFiles", true);
        start("claude");
        assertTrue(agent("claude").getString("error").contains("Remove the Linux tools in Settings"));
        host.linux = obj("native", true, "supported", true, "installed", false, "error", "Python 3 was not found.");
        start("claude");
        assertEquals("Python 3 was not found.", agent("claude").getString("error"));
        host.linux = obj("supported", true, "installed", false);
        start("claude");
        host.linux = obj("supported", true, "installed", false, "error", "The download failed."); connections.linuxChanged();
        assertEquals("The download failed.", agent("claude").getString("error"));
        send("connect.cancel", "agent", "claude").get();
        state("claude", "disconnected", "");
        assertFalse(host.calls.contains("connect claude"));
    }

    @Test public void cancelStopsTheProgramsAndANewStartWaitsForThem() throws Exception {
        start("claude"); event("claude", "signInPage", "url", claudePage());
        send("connect.cancel", "agent", "claude").get();
        assertEquals(List.of("connect claude", "stop claude"), host.calls);
        assertEquals("", agent("claude").getString("url"));
        event("claude", "exit", "code", 143);
        assertEquals("a cancelled sign-in is not an error", "", agent("claude").getString("error"));
        assertTrue("the app stays alive until the programs have ended", connections.busy());
        start("claude");
        state("claude", "connecting", "preparing");
        assertEquals("the old sign-in must be gone first", 2, host.calls.size());
        host.replies.get("stop claude").complete(obj(), null);
        assertEquals(List.of("connect claude", "stop claude", "connect claude"), host.calls);
    }

    @Test public void everyStepGivesUpWithAPlainSentence() throws Exception {
        start("claude"); event("claude", "step", "step", "opening"); host.pass(4);
        assertEquals("Claude did not offer a sign-in page. Check your internet connection, then press Connect again.", agent("claude").getString("error"));
        assertTrue(host.calls.contains("stop claude"));
        host.replies.get("stop claude").complete(obj(), null);
        start("claude"); event("claude", "signInPage", "url", claudePage()); host.pass(14);
        state("claude", "connecting", "waiting");
        host.pass(2);
        assertEquals("Nobody finished signing in. Press Connect when you are ready.", agent("claude").getString("error"));
        assertFalse(host.finished.contains("Claude is connected"));
    }

    @Test public void aReplyFromAnOldAttemptChangesNothing() throws Exception {
        start("claude");
        Engine.Reply old = host.replies.get("connect claude");
        send("connect.cancel", "agent", "claude").get(); host.replies.get("stop claude").complete(obj(), null);
        start("claude");
        old.complete(null, new IOException("late"));
        host.pass(1);
        state("claude", "connecting", "preparing");
    }

    @Test public void onlyKnownSignInPagesAreOpened() throws Exception {
        for (String url : List.of("http://claude.com/x", "https://claude.com.evil.test/x", "https://evil.test/claude.com", "https://user@claude.com/x", "https://claude.com:8443/x", "javascript:alert(1)", "file:///etc/passwd", "")) {
            assertFalse(url, Connections.signInPage(url));
            start("claude"); event("claude", "signInPage", "url", url);
            state("claude", "error", "");
            host.replies.get("stop claude").complete(obj(), null);
        }
        assertTrue(host.opened.isEmpty());
        assertTrue(Connections.signInPage(claudePage()));
    }

    @Test public void aBrowserThatDoesNotOpenKeepsTheSignInAlive() throws Exception {
        host.browserError = new IOException("none");
        start("claude"); event("claude", "signInPage", "url", claudePage());
        state("claude", "connecting", "waiting");
        assertEquals("Your browser did not open. Press Open again.", agent("claude").getString("detail"));
        host.browserError = null;
        send("connect.open", "agent", "claude").get();
        assertEquals(List.of(claudePage()), host.opened);
    }

    @Test public void aPageTheCliOpenedItselfIsNotOpenedTwice() throws Exception {
        // Windows: the CLI opens the default browser and prints only the page that shows a code.
        start("claude"); event("claude", "codePage", "url", CODE_PAGE);
        event("claude", "signInPage", "url", CODE_PAGE, "opened", true, "needsCode", false);
        assertTrue(host.opened.isEmpty()); assertFalse(agent("claude").getBoolean("needsCode"));
        send("connect.open", "agent", "claude").get();
        assertEquals(List.of(CODE_PAGE), host.opened);
        assertTrue("the reopened page ends in a code", agent("claude").getBoolean("needsCode"));
    }

    @Test public void aCodeIsAskedForOnlyWhenTheReturnFailed() throws Exception {
        start("claude"); event("claude", "codePage", "url", CODE_PAGE); event("claude", "signInPage", "url", claudePage());
        assertFalse(agent("claude").getBoolean("needsCode"));
        send("connect.open", "agent", "claude", "manual", true).get();
        assertTrue(agent("claude").getBoolean("needsCode"));
        assertEquals(List.of(claudePage(), CODE_PAGE), host.opened);
        refused("does not look like", () -> send("connect.code", "agent", "claude", "code", "two words"));
        CompletableFuture<JSONObject> sent = send("connect.code", "agent", "claude", "code", " secret#state \n");
        assertEquals("input claude secret#state", host.calls.get(host.calls.size() - 1));
        host.replies.get("input claude secret#state").complete(obj("ok", true), null); sent.get();
        event("claude", "output", "text", "got secret#state from https://claude.com/x?code=1\n");
        assertEquals("got … from (address hidden)\n", agent("claude").getString("log"));

        start("gemini"); event("agy", "signInPage", "url", page("accounts.google.com", "https://antigravity.google/oauth-callback"), "needsCode", true);
        assertTrue(agent("gemini").getBoolean("needsCode"));
        send("connect.code", "agent", "gemini", "code", "4/abc");
        assertEquals("input agy 4/abc", host.calls.get(host.calls.size() - 1));
    }

    @Test public void aPastedReturnAddressReachesTheWaitingCli() throws Exception {
        try (ServerSocket cli = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            String back = "http://localhost:" + cli.getLocalPort() + "/auth/callback";
            CompletableFuture<String> request = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = cli.accept()) {
                    String line = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
                    socket.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: https://evil.test/\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    return line;
                } catch (IOException error) { throw new java.io.UncheckedIOException(error); }
            });
            start("gemini"); event("agy", "signInPage", "url", page("accounts.google.com", back));
            send("connect.open", "agent", "gemini", "manual", true).get();
            assertTrue(agent("gemini").getString("detail").contains("starting with http://"));
            refused("Paste the whole address", () -> send("connect.code", "agent", "gemini", "code", "4/abc"));
            for (String wrong : List.of(back.replace("/auth/callback", "/other") + "?code=c&state=s1", back + "?code=c&state=s2", back + "?code=c", back + "?code=c&state=s1&state=s1",
                    back.replace("localhost", "192.0.2.1") + "?code=c&state=s1", back.replace("localhost", "user@localhost") + "?code=c&state=s1",
                    back + "?code=c&state=s1#x", "http://localhost:1/auth/callback?code=c&state=s1"))
                refused("not from this sign-in", () -> send("connect.code", "agent", "gemini", "code", wrong));
            assertFalse(request.isDone());
            send("connect.code", "agent", "gemini", "code", back + "?code=c%2F1&state=s1").get(10, TimeUnit.SECONDS);
            assertEquals("GET /auth/callback?code=c%2F1&state=s1 HTTP/1.1", request.get(10, TimeUnit.SECONDS));
        }
    }

    @Test public void codexReturnsByItselfAndFallsBackToACode() throws Exception {
        String page = page("auth.openai.com", "http://localhost:1455/auth/callback");
        host.login = obj("type", "chatgpt", "loginId", "l1", "authUrl", page);
        start("codex");
        assertEquals(List.of(page), host.opened); state("codex", "connecting", "waiting");
        host.codex = obj("authState", "signed_in", "account", obj("email", "sam@example.test", "planType", "pro"), "accounts",
            array(obj("key", "a", "email", "sam@example.test", "planType", "team", "active", true)),
            "models", array(obj("id", "x", "model", "gpt-9", "displayName", "GPT-9", "isDefault", true, "fast", true, "description", "For hard work.", "defaultReasoningEffort", "high", "supportedReasoningEfforts", array(obj("reasoningEffort", "high")))),
            "rateLimits", obj("rateLimits", obj("primary", obj("usedPercent", 12, "windowDurationMins", 300, "resetsAt", 4070908800L))));
        connections.codexFinished(true, "");
        state("codex", "connected", "");
        JSONObject codex = agent("codex");
        assertEquals("Pro", codex.getString("plan"));
        assertEquals("[{\"key\":\"a\",\"email\":\"sam@example.test\",\"plan\":\"Team\",\"active\":true}]", codex.getJSONArray("accounts").toString());
        assertEquals("{\"id\":\"gpt-9\",\"label\":\"GPT-9\",\"efforts\":[\"high\"],\"default\":true,\"fast\":true,\"defaultEffort\":\"high\",\"hint\":\"For hard work.\"}", codex.getJSONArray("models").getString(0));
        assertEquals("[{\"label\":\"Session\",\"remaining\":88,\"resetsAt\":4070908800000}]", codex.getJSONArray("usage").toString());

        start("codex");
        assertEquals("a late second press adds no account", List.of("codex login"), host.calls);
        host.login = obj("type", "chatgptDeviceCode", "loginId", "l2", "userCode", "ABCD-1234", "verificationUrl", "https://auth.openai.com/codex/device");
        send("connect.start", "agent", "codex", "add", true).get(); host.pass(0);
        assertEquals("Enter the code ABCD-1234 in your browser. This page updates by itself.", agent("codex").getString("detail"));
        assertFalse("nothing has to be pasted into the app", agent("codex").getBoolean("needsCode"));
        connections.codexFinished(false, "expired");
        state("codex", "connected", "");
        assertEquals(List.of("error: Codex did not finish signing in. Press Connect to try again."), host.notices);
    }

    @Test public void codexCancelAndStartFailure() throws Exception {
        host.login = obj("loginId", "l1", "authUrl", page("auth.openai.com", "http://localhost:1455/auth/callback"));
        start("codex"); send("connect.cancel", "agent", "codex").get();
        assertEquals(List.of("codex login", "codex cancel l1"), host.calls);
        connections.codexFinished(false, "cancelled");
        state("codex", "disconnected", "");
        host.loginError = new IOException("Stop the current task first.");
        start("codex");
        state("codex", "error", ""); assertEquals("Stop the current task first.", agent("codex").getString("error"));
        assertFalse(connections.busy());
    }

    @Test public void aRestartOrALostRunnerEndsCleanly() throws Exception {
        start("claude"); event("claude", "signInPage", "url", claudePage());
        connections.runnerLost();
        assertEquals("The setup was interrupted. Press Connect to try again.", agent("claude").getString("error"));
        start("claude"); connections.stopped();
        assertFalse(connections.busy());
        // A new process knows nothing about the sign-in the old one had open.
        connections = new Connections(host, new ProviderSettings(RuntimeEnvironment.getApplication()));
        state("claude", "unknown", "");
        checked("claude", obj("state", "login_required", "auth", "signed_out"));
        state("claude", "disconnected", "");
        host.linux = obj("supported", true, "installed", false);
        state("gemini", "disconnected", "");
    }

    @Test public void aCheckWithoutAnAnswerDoesNotDisconnect() throws Exception {
        start("claude"); event("claude", "exit", "code", 0);
        checked("claude", obj("state", "unverified", "reason", "slow", "models", new JSONArray()));
        state("claude", "connected", "");
        checked("agy", obj("state", "unverified", "reason", "Could not check.", "models", new JSONArray()));
        state("gemini", "error", ""); assertEquals("Could not check.", agent("gemini").getString("error"));
        checked("agy", obj("state", "unavailable"));
        assertEquals("Gemini did not start. Press Connect to repair it.", agent("gemini").getString("error"));
    }

    @Test public void theFirstCheckKeepsNobodyWaiting() throws Exception {
        host.codex = obj("authState", "checking");
        connections.checking(); connections.checking();
        for (String id : List.of("claude", "codex", "gemini")) state(id, "unknown", "");
        checked("agy", ready());
        host.pass(1);
        state("claude", "disconnected", ""); state("codex", "disconnected", ""); state("gemini", "connected", "");
        checked("claude", ready());
        state("claude", "connected", "");
    }

    @Test public void aReturnThatEndsOnASecondLocalPageIsFollowedThere() throws Exception {
        try (ServerSocket cli = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            String base = "http://127.0.0.1:" + cli.getLocalPort();
            CompletableFuture<List<String>> requests = CompletableFuture.supplyAsync(() -> {
                List<String> lines = new ArrayList<>();
                for (String reply : List.of("302 Found\r\nlocation: http://localhost:" + cli.getLocalPort() + "/success?id=1", "200 OK"))
                    try (Socket socket = cli.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        lines.add(in.readLine()); while (!in.readLine().isEmpty()) { }
                        socket.getOutputStream().write(("HTTP/1.1 " + reply + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException error) { throw new java.io.UncheckedIOException(error); }
                return lines;
            });
            host.login = obj("loginId", "l1", "authUrl", page("auth.openai.com", base + "/auth/callback"));
            start("codex"); send("connect.code", "agent", "codex", "code", base + "/auth/callback?code=c&state=s1").get(10, TimeUnit.SECONDS);
            assertEquals(List.of("GET /auth/callback?code=c&state=s1 HTTP/1.1", "GET /success?id=1 HTTP/1.1"), requests.get(10, TimeUnit.SECONDS));
        }
    }

    @Test public void signingOutWaitsForTheCli() throws Exception {
        host.checks.put("claude", ready());
        CompletableFuture<JSONObject> done = send("connect.signOut", "agent", "claude");
        assertEquals(List.of("logout claude"), host.calls); assertFalse(done.isDone());
        event("claude", "exit", "code", 0); assertTrue(done.get().getBoolean("ok"));
        checked("claude", obj("state", "login_required"));
        state("claude", "disconnected", "");
        CompletableFuture<JSONObject> failed = send("connect.signOut", "agent", "claude");
        event("claude", "error", "text", "Could not sign out of Claude. Try again in a moment."); event("claude", "exit", "code", 1);
        refused("Could not sign out of Claude", failed::get);
        send("connect.signOut", "agent", "codex").get();
        assertTrue(host.calls.contains("codex logout"));
    }

    @Test public void googleCountsItsOwnModelsApart() throws Exception {
        JSONObject check = ready(); put(check, "models", array(obj("id", "gemini-3-flash-high", "label", "Flash"), obj("id", "claude-sonnet-5", "label", "Sonnet")));
        put(check, "usage", array(obj("label", "Gemini Models", "limit", "Weekly", "remainingPercent", 80), obj("label", "Claude and GPT models", "limit", "Weekly", "remainingPercent", 3)));
        host.checks.put("agy", check);
        assertTrue(agent("gemini").getJSONArray("models").getJSONObject(0).getString("hint").contains("uses more of your plan")); assertFalse(agent("gemini").getJSONArray("models").getJSONObject(1).has("hint"));
        // The limit with the least left comes first.
        JSONArray usage = agent("gemini").getJSONArray("usage");
        assertTrue(usage.toString(), usage.getJSONObject(0).getBoolean("other")); assertFalse(usage.getJSONObject(1).has("other"));
        send("agent.set", "agent", "gemini", "model", "claude-sonnet-5").get();
        usage = agent("gemini").getJSONArray("usage");
        assertFalse(usage.getJSONObject(0).has("other")); assertTrue(usage.getJSONObject(1).getBoolean("other"));
    }

    @Test public void choicesStayWithinWhatTheModelOffers() throws Exception {
        host.checks.put("claude", ready());
        send("agent.set", "agent", "claude", "effort", "high").get();
        assertEquals("opus", agent("claude").getString("model")); assertEquals("high", agent("claude").getString("effort"));
        send("agent.set", "agent", "claude", "model", "haiku", "fast", true).get();
        assertEquals("haiku", agent("claude").getString("model"));
        assertEquals("", agent("claude").getString("effort")); assertFalse(agent("claude").getBoolean("fast"));
        refused("Choose Claude", () -> send("agent.set", "agent", "other"));
    }
}
