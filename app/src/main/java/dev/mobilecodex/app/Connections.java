package dev.mobilecodex.app;

import dev.mobilecodex.app.core.UsageWidgetData;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;

/**
 * One Connect button per agent: installs what is missing, opens the sign-in page, notices that the
 * user is back and checks the account. Everything here runs on the engine's queue.
 */
final class Connections {
    interface Host {
        /** A request to the Node runner; the reply arrives on the engine's queue. */
        void runner(String action, JSONObject args, Engine.Reply reply);
        /** The last known check of Claude ("claude") or Gemini ("agy"), or null. */
        JSONObject provider(String runner);
        /** {authState, authError, account, accounts, models, rateLimits, observedAt} */
        JSONObject codex();
        /** The app-server's own reply to account/login/start. */
        JSONObject beginCodexLogin() throws Exception;
        void cancelCodexLogin(String loginId) throws Exception;
        void signOutCodex() throws Exception;
        JSONObject linux();
        void installLinux() throws Exception;
        void enableLinux() throws Exception;
        void cancelLinux();
        void openBrowser(String url) throws IOException;
        /** Brings the app back in front of the browser, or tells the user it is ready. */
        void finished(String message);
        void notice(String message, String tone);
        /** Runs on the engine's queue after the delay. */
        void later(long milliseconds, Runnable task);
        void changed();
    }
    private static final long SECOND = 1000, MINUTE = 60 * SECOND, FIRST_ANSWER = 8 * SECOND;
    private static final Pattern LOCATION = Pattern.compile("(?im)^location:\\s*(\\S+)");
    private static final int LOG_LIMIT = 8000, CODE_LIMIT = 4096, ADDRESS_LIMIT = 16384, PAGE_LIMIT = 1 << 20;
    private static final Set<String> SIGN_IN_HOSTS = Set.of("auth.openai.com", "chatgpt.com", "claude.com", "claude.ai",
        "platform.claude.com", "console.anthropic.com", "accounts.google.com");

    private static final class Agent {
        final String id, name, runner;
        volatile boolean connecting;
        /** Stopping: the cancelled sign-in has not ended yet. Again: Connect was pressed meanwhile. */
        boolean stopping, again, waitingForLinux, running, signedIn, needsCode;
        /** A connected agent gets its newest version. Whatever goes wrong, the one it has keeps working. */
        boolean updating;
        /** Signed out just now; the last check still says otherwise. */
        boolean signedOut;
        /** Every step has its own number, so a late timer or reply can tell that it is no longer wanted. */
        int phase;
        String step = "", detail = "", error = "", failure = "", loginId = "", secret = "";
        /** The page to open, the page that shows a code, and the page that returns to a local address. */
        String url = "", codePage = "", returnPage = "";
        Double progress;
        final StringBuilder log = new StringBuilder();
        Engine.Reply signOut;
        Agent(String id, String name, String runner) { this.id = id; this.name = name; this.runner = runner; }
        boolean codex() { return runner.isEmpty(); }
    }
    private final Map<String, Agent> agents = new LinkedHashMap<>();
    private final Host host;
    private final ProviderSettings settings;
    private boolean logChanged, checking, overdue;

    Connections(Host host, ProviderSettings settings) {
        this.host = host; this.settings = settings;
        for (Agent agent : List.of(new Agent("claude", "Claude", "claude"), new Agent("codex", "Codex", ""), new Agent("gemini", "Gemini", "agy")))
            agents.put(agent.id, agent);
    }
    boolean busy() { return agents.values().stream().anyMatch(agent -> agent.connecting || agent.stopping); }

    void handle(String action, JSONObject args, Engine.Reply reply) throws Exception {
        Agent agent = agents.get(args.optString("agent"));
        if (agent == null) throw new IOException(t("Choose Claude, Codex or Gemini."));
        switch (action) {
            case "connect.start" -> { start(agent, args.optBoolean("add"), args.optBoolean("update")); reply.complete(obj("ok", true), null); }
            case "connect.open" -> { open(agent, args.optBoolean("manual")); reply.complete(obj("ok", true), null); }
            case "connect.code" -> code(agent, args.getString("code").strip(), reply);
            case "connect.cancel" -> { cancel(agent); reply.complete(obj("ok", true), null); }
            case "connect.signOut" -> signOut(agent, reply);
            case "agent.set" -> { choose(agent, args); reply.complete(obj("ok", true), null); }
            default -> throw new IOException(t("Unsupported action."));
        }
    }

    // ---- Connecting -----------------------------------------------------------------------
    private void start(Agent agent, boolean add, boolean update) throws IOException {
        if (agent.connecting) return;
        // Only Codex keeps several accounts. The others would lose the one they have.
        boolean connected = "connected".equals(settledState(agent));
        if (update && agent.codex()) throw new IOException(t("Codex is updated together with the app."));
        if (connected && !update && !(add && agent.codex())) return;
        agent.connecting = true; agent.updating = update && connected;
        agent.signedIn = agent.needsCode = false;
        agent.error = agent.failure = agent.url = agent.codePage = agent.returnPage = agent.loginId = agent.secret = "";
        agent.log.setLength(0);
        step(agent, "preparing", t("Getting ") + agent.name + t(" ready."), 0);
        if (agent.stopping) agent.again = true;
        else begin(agent);
    }
    private void begin(Agent agent) {
        // Starting Codex blocks this queue for a while: let the screen show the first step before that.
        if (agent.codex()) { int phase = agent.phase; host.later(0, () -> { if (agent.phase == phase) codexLogin(agent); }); }
        else prepareLinux(agent);
    }
    private void codexLogin(Agent agent) {
        try {
            JSONObject login = host.beginCodexLogin();
            agent.loginId = login.optString("loginId");
            String code = login.optString("userCode");
            if (code.isEmpty()) { page(agent, login.optString("authUrl"), false, false); return; }
            page(agent, login.optString("verificationUrl"), false, false);
            if (agent.connecting) { agent.detail = t("Enter the code ") + code + t(" in your browser. This page updates by itself."); host.changed(); }
        } catch (Exception error) { fail(agent, plain(error)); }
    }
    private void prepareLinux(Agent agent) {
        JSONObject linux = host.linux();
        long missing = linux.optLong("requiredFreeBytes") - linux.optLong("availableBytes");
        try {
            if (linux.optBoolean("installed")) {
                if (!linux.optBoolean("enabled")) host.enableLinux();
                connect(agent); return;
            }
            // On a PC there is nothing to download: the message says which program is missing.
            if (linux.optBoolean("native")) throw new IOException(linux.optString("error"));
            if (!linux.optBoolean("supported")) throw new IOException(agent.name + t(" does not run on this phone. Codex still works."));
            if (!linux.optBoolean("busy")) {
                if (linux.optBoolean("hasFiles")) throw new IOException(t("An earlier setup was left unfinished. Remove the Linux tools in Settings, then press Connect again."));
                if (missing > 0) throw new IOException(agent.name + t(" needs ") + String.format(Locale.ROOT, "%.1f", missing / 1e9) + t(" GB more free space on this phone. Free some up, then press Connect again."));
                host.installLinux();
            }
            agent.waitingForLinux = true;
            step(agent, "installing", t("Downloading the tools ") + agent.name + t(" needs. This happens once."), 0);
            linuxChanged();
        } catch (Exception error) { fail(agent, plain(error)); }
    }
    /** The download of the Linux tools moved on, ended or failed. */
    void linuxChanged() {
        JSONObject linux = host.linux();
        for (Agent agent : agents.values()) {
            if (!agent.waitingForLinux) continue;
            if (linux.optBoolean("installed") && !linux.optBoolean("busy")) { agent.waitingForLinux = false; prepareLinux(agent); continue; }
            if (!linux.optBoolean("busy")) {
                String reason = linux.optString("error");
                fail(agent, reason.isEmpty() ? t("The download stopped. Press Connect to try again.") : reason); continue;
            }
            long total = linux.optLong("totalBytes");
            // Only the download has a known size; whole percents keep the screen from being redrawn for nothing.
            Double progress = "downloading".equals(linux.optString("state")) && total > 0 ? Math.min(100, linux.optLong("downloadedBytes") * 100 / total) / 100.0 : null;
            if (!Objects.equals(progress, agent.progress)) { agent.progress = progress; host.changed(); }
        }
    }
    private void connect(Agent agent) {
        agent.running = true;
        step(agent, "preparing", t("Getting ") + agent.name + t(" ready."), 40 * MINUTE);
        int phase = agent.phase;
        host.runner(agent.updating ? "agents.provider.update" : "agents.provider.connect", obj("provider", agent.runner), (result, error) -> {
            if (error != null && agent.phase == phase) { agent.running = false; fail(agent, plain(error)); }
        });
    }
    /** What the runner reports while it installs, signs in or signs out. */
    void runnerEvent(JSONObject data) {
        Agent agent = byRunner(data.optString("provider"));
        if (agent == null) return;
        String kind = data.optString("kind"), text = data.optString("text");
        if (agent.signOut != null) {
            if (kind.equals("error")) agent.failure = text;
            if (kind.equals("exit")) {
                Engine.Reply reply = agent.signOut; agent.signOut = null;
                if (data.optInt("code", -1) == 0) { agent.signedOut = true; host.changed(); reply.complete(obj("ok", true), null); }
                else reply.complete(null, new IOException(agent.failure.isEmpty() ? t("Could not sign out. Try again in a moment.") : agent.failure));
            }
            return;
        }
        if (!agent.connecting || !agent.running) return;
        switch (kind) {
            case "step" -> {
                switch (data.optString("step")) {
                    case "installing" -> step(agent, "installing", agent.updating ? t("Downloading the newest version of ") + agent.name + "." : t("Installing ") + agent.name + t(". This happens once."), 30 * MINUTE);
                    case "opening" -> step(agent, "opening", t("Opening your browser."), 3 * MINUTE);
                    case "finishing" -> step(agent, "finishing", t("Checking your account."), 5 * MINUTE);
                    default -> { }
                }
            }
            case "signInPage" -> page(agent, data.optString("url"), data.optBoolean("opened"), data.optBoolean("needsCode"));
            case "codePage" -> { if (signInPage(data.optString("url"))) agent.codePage = data.optString("url"); }
            case "output" -> log(agent, text);
            case "error" -> { agent.failure = text; log(agent, text + "\n"); }
            case "exit" -> {
                agent.running = false;
                if (data.optInt("code", -1) != 0)
                    fail(agent, !agent.failure.isEmpty() ? agent.failure : agent.updating ? notUpdated(agent) : agent.name + t(" could not be set up. Press Connect to try again."));
                else { agent.signedIn = true; step(agent, "finishing", t("Checking your account."), 5 * MINUTE); }
            }
            default -> { }
        }
    }
    /** A check of Claude or Gemini arrived. It ends a sign-in, and may also explain one that did not work. */
    void providerChecked(String runner) {
        Agent agent = byRunner(runner);
        if (agent != null) agent.signedOut = false;
        if (agent == null || !agent.connecting || !agent.signedIn) return;
        JSONObject check = host.provider(runner);
        String state = check == null ? "" : check.optString("state");
        // The CLI itself confirmed the account; a check that got no answer does not take that back.
        if (Set.of("ready", "unverified").contains(state)) succeed(agent);
        else if (state.equals("login_required")) fail(agent, agent.name + t(" did not finish signing in. Press Connect to try again."));
        else if (!Set.of("", "login").contains(state)) fail(agent, brokenReason(agent));
    }
    /** The app opened and its agents are being checked. The screen waits only a moment; a later answer still corrects it. */
    void checking() {
        if (checking) return;
        checking = true;
        host.later(FIRST_ANSWER, () -> { overdue = true; host.changed(); });
    }
    void runnerLost() {
        for (Agent agent : agents.values()) {
            agent.stopping = false;
            if (agent.signOut != null) { Engine.Reply reply = agent.signOut; agent.signOut = null; reply.complete(null, new IOException(t("Could not sign out. Try again in a moment."))); }
            if (agent.connecting && agent.running) { agent.running = false; fail(agent, agent.updating ? notUpdated(agent) : t("The setup was interrupted. Press Connect to try again.")); }
        }
    }
    /** Codex reports the end of its own sign-in, successful or not. */
    void codexFinished(boolean success, String reason) {
        Agent agent = agents.get("codex");
        if (!agent.connecting || agent.loginId.isEmpty()) return;
        agent.loginId = "";
        if (success) { succeed(agent); return; }
        if (!reason.isBlank()) log(agent, reason + "\n");
        fail(agent, t("Codex did not finish signing in. Press Connect to try again."));
    }
    /** The user closed the engine: every program behind a sign-in is being ended. */
    void stopped() {
        for (Agent agent : agents.values()) if (agent.connecting) end(agent);
    }

    private void step(Agent agent, String step, String detail, long timeout) {
        int phase = ++agent.phase;
        agent.step = step; agent.detail = detail; agent.progress = null;
        if (timeout > 0) host.later(timeout, () -> { if (agent.phase == phase) timedOut(agent); });
        host.changed();
    }
    private void timedOut(Agent agent) {
        String message = agent.updating ? notUpdated(agent) : switch (agent.step) {
            case "waiting" -> t("Nobody finished signing in. Press Connect when you are ready.");
            case "opening" -> agent.name + t(" did not offer a sign-in page. Check your internet connection, then press Connect again.");
            case "finishing" -> t("Checking the account took too long. Press Connect to try again.");
            default -> t("Setting up ") + agent.name + t(" took too long. Check your internet connection, then press Connect again.");
        };
        stop(agent);
        fail(agent, message);
    }
    private void succeed(Agent agent) {
        boolean updated = agent.updating;
        end(agent);
        agent.error = "";
        host.changed();
        if (updated) host.notice(agent.name + t(" is up to date"), "success");
        else host.finished(agent.name + t(" is connected"));
    }
    private void fail(Agent agent, String message) {
        if (!agent.connecting) return;
        boolean updating = agent.updating;
        end(agent);
        agent.error = updating ? "" : message;
        host.changed();
        // With another account still connected the card keeps showing that one.
        if (updating || "connected".equals(settledState(agent))) host.notice(message, "error");
    }
    private static String notUpdated(Agent agent) { return agent.name + t(" was not updated. The version you have still works."); }
    private void end(Agent agent) {
        agent.phase++;
        agent.connecting = agent.updating = agent.waitingForLinux = agent.running = agent.needsCode = agent.again = false;
        agent.step = agent.detail = agent.url = agent.codePage = agent.returnPage = agent.loginId = agent.secret = "";
        agent.progress = null;
    }
    private void cancel(Agent agent) {
        if (agent.connecting) { stop(agent); end(agent); }
        agent.error = "";
        host.changed();
    }
    /** Ends the sign-in's own programs, which also frees the local port they listen on. */
    private void stop(Agent agent) {
        if (agent.waitingForLinux && agents.values().stream().noneMatch(other -> other != agent && other.waitingForLinux)) host.cancelLinux();
        if (agent.codex() && !agent.loginId.isEmpty()) {
            String login = agent.loginId;
            agent.loginId = "";
            try { host.cancelCodexLogin(login); } catch (Exception error) { log(agent, plain(error)); }
        }
        if (!agent.running) return;
        agent.running = false; agent.stopping = true;
        host.runner("agents.provider.stop", obj("provider", agent.runner), (result, error) -> {
            agent.stopping = false;
            if (agent.again) { agent.again = false; begin(agent); }
            host.changed();
        });
    }

    // ---- The sign-in page -----------------------------------------------------------------
    private void page(Agent agent, String url, boolean opened, boolean needsCode) {
        boolean first = agent.url.isEmpty();
        if (!signInPage(url)) { stop(agent); fail(agent, agent.name + t(" offered a sign-in page this app does not know, so it was not opened.")); return; }
        agent.url = url;
        agent.needsCode = needsCode;
        if (returnAddress(url) != null) agent.returnPage = url;
        step(agent, "waiting", waitingText(needsCode), 15 * MINUTE);
        if (first && !opened) openPage(agent);
    }
    private static String waitingText(boolean needsCode) {
        return needsCode ? t("Finish signing in in your browser, then paste the code it shows here.")
            : t("Finish signing in in your browser. This page updates by itself.");
    }
    private void openPage(Agent agent) {
        try { host.openBrowser(agent.url); }
        catch (IOException error) { agent.detail = t("Your browser did not open. Press Open again."); host.changed(); }
    }
    /** Opens the page again; {@code manual} when the user says the browser did not come back. */
    private void open(Agent agent, boolean manual) throws IOException {
        if (!agent.connecting || agent.url.isEmpty()) throw new IOException(t("There is no sign-in page to open. Press Connect first."));
        if (manual) {
            agent.needsCode = true;
            // Claude has a page that shows a code. The others leave it in the address the browser could not load.
            if (agent.codePage.isEmpty()) {
                agent.detail = t("Copy the whole address of the page that did not load, starting with http://, and paste it here.");
                host.changed(); return;
            }
            agent.url = agent.codePage;
            agent.detail = waitingText(true);
        } else if (agent.url.equals(agent.codePage)) agent.needsCode = true;
        host.changed();
        openPage(agent);
    }
    private void code(Agent agent, String code, Engine.Reply reply) throws IOException {
        if (!agent.connecting || agent.url.isEmpty()) throw new IOException(t("There is no sign-in to finish. Press Connect first."));
        if (code.isEmpty()) throw new IOException(t("Paste the code first."));
        if (code.regionMatches(true, 0, "http://", 0, 7)) {
            URI callback = callback(code, agent.returnPage);
            agent.secret = code;
            // The CLI may answer only after it has talked to its server; the queue must not wait for that.
            Thread visit = new Thread(() -> {
                try { visit(callback); reply.complete(obj("ok", true), null); }
                catch (Exception error) { reply.complete(null, error); }
            }, "sign-in-return");
            visit.setDaemon(true); visit.start();
            return;
        }
        // Without a page that shows a code, only the address itself can finish the sign-in.
        if (agent.codex() || (agent.codePage.isEmpty() && !agent.returnPage.isEmpty()))
            throw new IOException(t("Paste the whole address from your browser, starting with http://."));
        if (code.length() > CODE_LIMIT || code.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
            throw new IOException(t("That does not look like a sign-in code. Copy it again and paste it here."));
        agent.secret = code;
        host.runner("agents.provider.input", obj("provider", agent.runner, "text", code + "\n"), reply);
    }
    static boolean signInPage(String url) {
        try {
            URI page = new URI(url);
            return "https".equals(page.getScheme()) && page.getHost() != null && SIGN_IN_HOSTS.contains(page.getHost()) && page.getRawUserInfo() == null && page.getPort() == -1;
        } catch (Exception invalid) { return false; }
    }
    @SuppressWarnings("CharsetObjectCanBeUsed") // Android has the other form only since version 13.
    private static String decoded(String text) {
        try { return URLDecoder.decode(text, "UTF-8"); } catch (java.io.UnsupportedEncodingException impossible) { throw new IllegalStateException(impossible); }
    }
    private static Map<String, List<String>> query(URI uri) {
        Map<String, List<String>> out = new HashMap<>();
        for (String pair : (uri.getRawQuery() == null ? "" : uri.getRawQuery()).split("&")) {
            int at = pair.indexOf('=');
            if (at > 0) out.computeIfAbsent(decoded(pair.substring(0, at)), key -> new ArrayList<>())
                .add(decoded(pair.substring(at + 1)));
        }
        return out;
    }
    /** The local address a sign-in page returns to, or null when it ends on a page showing a code. */
    private static URI returnAddress(String page) {
        try {
            URI target = new URI(query(new URI(page)).getOrDefault("redirect_uri", List.of("")).get(0));
            return "http".equals(target.getScheme()) && Set.of("localhost", "127.0.0.1").contains(String.valueOf(target.getHost())) && target.getPort() > 0 ? target : null;
        } catch (Exception invalid) { return null; }
    }
    /** Accepts only the address this very sign-in is waiting for. Adapted from T3 Code (MIT). */
    static URI callback(String pasted, String page) throws IOException {
        try {
            URI expected = returnAddress(page), given = new URI(pasted);
            List<String> state = query(new URI(page)).get("state");
            if (pasted.length() <= ADDRESS_LIMIT && expected != null && "http".equalsIgnoreCase(given.getScheme())
                    && Set.of("localhost", "127.0.0.1").contains(String.valueOf(given.getHost())) && given.getPort() == expected.getPort()
                    && Objects.equals(given.getPath(), expected.getPath()) && given.getRawUserInfo() == null && given.getRawFragment() == null
                    && state != null && state.size() == 1 && state.equals(query(given).get("state"))) return given;
        } catch (Exception invalid) { /* Explained below. */ }
        throw new IOException(t("That address is not from this sign-in. Copy the whole address from your browser and paste it here."));
    }
    /** What the browser would have done. A plain socket: Android blocks unencrypted HTTP, and no proxy may see the code. */
    private static void visit(URI callback) throws IOException {
        String path = callback.getRawPath() + "?" + callback.getRawQuery();
        // Codex sends the browser on to a second page of its own and is only done once that was read.
        for (int page = 0; page < 3 && path != null; page++) {
            String reply;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", callback.getPort()), 5000);
                socket.setSoTimeout(30_000);
                socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost:" + callback.getPort()
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                reply = read(socket.getInputStream());
            } catch (SocketTimeoutException slow) {
                return; // The CLI has the code and reports the result itself.
            } catch (IOException gone) {
                if (page > 0) return;
                throw new IOException(t("The sign-in is no longer waiting. Press Cancel, then Connect again."));
            }
            if (!reply.matches("(?s)HTTP/1\\.[01] [23]\\d\\d.*")) throw new IOException(t("The sign-in did not accept that address. Press Cancel, then Connect again."));
            path = nextPage(reply, callback.getPort());
        }
    }
    /** The whole reply: hanging up early can interrupt the CLI before it has finished. */
    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream reply = new ByteArrayOutputStream();
        byte[] part = new byte[8192];
        try { for (int count; reply.size() < PAGE_LIMIT && (count = in.read(part)) != -1;) reply.write(part, 0, count); }
        catch (IOException ended) { if (reply.size() == 0) throw ended; }
        return new String(reply.toByteArray(), StandardCharsets.ISO_8859_1);
    }
    /** Where a reply redirects to, when that is the same local listener; other pages are only for the user's eyes. */
    private static String nextPage(String reply, int port) {
        Matcher location = LOCATION.matcher(reply.split("\r?\n\r?\n", 2)[0]);
        if (!location.find()) return null;
        try {
            URI next = new URI(location.group(1));
            boolean same = next.getRawAuthority() == null ? next.getScheme() == null
                : "http".equalsIgnoreCase(next.getScheme()) && Set.of("localhost:" + port, "127.0.0.1:" + port).contains(next.getRawAuthority());
            if (!same || next.getRawPath() == null || !next.getRawPath().startsWith("/")) return null;
            return next.getRawPath() + (next.getRawQuery() == null ? "" : "?" + next.getRawQuery());
        } catch (URISyntaxException invalid) { return null; }
    }

    // ---- Accounts and choices -------------------------------------------------------------
    private void signOut(Agent agent, Engine.Reply reply) throws Exception {
        if (agent.connecting) cancel(agent);
        agent.error = "";
        if (agent.codex()) { host.signOutCodex(); host.changed(); reply.complete(obj("ok", true), null); return; }
        if (agent.stopping || agent.signOut != null) throw new IOException(t("Wait a moment, then try again."));
        agent.signOut = reply; agent.failure = ""; agent.signedIn = false;
        host.runner("agents.provider.logout", obj("provider", agent.runner), (result, error) -> {
            if (error != null && agent.signOut == reply) { agent.signOut = null; reply.complete(null, error); }
        });
    }
    private void choose(Agent agent, JSONObject args) throws Exception {
        String provider = agent.codex() ? "codex" : agent.runner;
        JSONObject wanted = settings.preference(provider);
        String model = args.optString("model", wanted.optString("model")), effort = args.optString("effort", wanted.optString("effort"));
        JSONObject row = model(models(agent), model);
        // An effort or speed the newly chosen model does not have falls back to its default.
        if (row != null && !contains(row.optJSONArray("efforts"), effort)) effort = "";
        boolean fast = args.optBoolean("fast", wanted.optBoolean("fastMode")) && (row == null || row.optBoolean("fast"));
        settings.saveDefault(provider, model, effort, fast);
        host.changed();
    }

    // ---- What the screen sees -------------------------------------------------------------
    JSONObject snapshot() {
        JSONObject out = new JSONObject();
        for (Agent agent : agents.values()) try { out.put(agent.id, view(agent)); } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        return out;
    }
    private JSONObject view(Agent agent) {
        String settled = settledState(agent), state = agent.connecting ? "connecting" : !agent.error.isEmpty() && !settled.equals("connected") ? "error" : settled;
        JSONObject choice = settings.preference(agent.codex() ? "codex" : agent.runner);
        JSONArray models = models(agent);
        JSONObject row = model(models, choice.optString("model"));
        String account = "", plan = "";
        JSONArray accounts = new JSONArray();
        UsageWidgetData usage;
        if (agent.codex()) {
            JSONObject codex = host.codex(), current = codex.optJSONObject("account");
            if (current != null) { account = text(current, "email"); plan = plan(text(current, "planType")); }
            JSONArray saved = codex.optJSONArray("accounts");
            for (int i = 0; saved != null && i < saved.length(); i++) {
                JSONObject one = saved.optJSONObject(i);
                accounts.put(obj("key", one.optString("key"), "email", one.optString("email"), "plan", plan(one.optString("planType")), "active", one.optBoolean("active")));
            }
            usage = UsageWidgetData.codex(codex.optJSONObject("rateLimits"), codex.optLong("observedAt"));
        } else {
            JSONObject check = host.provider(agent.runner);
            if (check == null) check = new JSONObject();
            account = text(check, "account"); plan = text(check, "plan");
            usage = UsageWidgetData.provider(check);
        }
        JSONArray limits = new JSONArray();
        for (UsageWidgetData.Limit limit : usage.current(System.currentTimeMillis())) {
            JSONObject one = obj("label", capital(limit.label()), "remaining", Math.round(limit.remaining()), "resetsAt", limit.resetsAt());
            // Google counts Gemini models and those of other companies apart. Only the limit of the model in use matters.
            if (agent.id.equals("gemini") && row != null && !google(limit.label()).isEmpty() && !google(row.optString("id")).isEmpty() && !google(limit.label()).equals(google(row.optString("id")))) put(one, "other", true);
            limits.put(one);
        }
        return obj("id", agent.id, "name", agent.name, "state", state, "step", agent.step, "progress", agent.progress, "detail", agent.detail,
            "url", agent.url, "needsCode", agent.needsCode, "log", agent.log.toString(),
            "error", !agent.error.isEmpty() ? agent.error : state.equals("error") ? brokenReason(agent) : "",
            "account", account, "plan", plan, "accounts", accounts, "models", models,
            "model", row == null ? "" : row.optString("id"),
            "effort", row != null && contains(row.optJSONArray("efforts"), choice.optString("effort")) ? choice.optString("effort") : "",
            "fast", row != null && row.optBoolean("fast") && choice.optBoolean("fastMode"), "usage", limits);
    }
    /** Whether an agent can be used; null while nobody knows yet. */
    Boolean connected(String id) {
        return switch (settledState(agents.get(id))) { case "connected" -> Boolean.TRUE; case "unknown" -> null; default -> Boolean.FALSE; };
    }
    /** What a new turn uses: the user's choice as far as it is still offered. */
    JSONObject choice(String id) {
        Agent agent = agents.get(id);
        JSONObject saved = settings.preference(agent.codex() ? "codex" : agent.runner), row = model(models(agent), saved.optString("model"));
        if (row == null) return obj("model", saved.optString("model"), "effort", saved.optString("effort"), "fast", saved.optBoolean("fastMode"));
        return obj("model", row.optString("id"), "effort", contains(row.optJSONArray("efforts"), saved.optString("effort")) ? saved.optString("effort") : "", "fast", row.optBoolean("fast") && saved.optBoolean("fastMode"));
    }
    /** The state apart from anything being connected right now. */
    private String settledState(Agent agent) {
        if (agent.codex()) {
            JSONObject codex = host.codex(), account = codex.optJSONObject("account");
            if (account != null && account.length() > 0) return "connected";
            return switch (codex.optString("authState")) {
                case "signed_out" -> codex.optString("authError").isEmpty() ? "disconnected" : "error";
                case "error" -> "error";
                default -> overdue ? "disconnected" : "unknown";
            };
        }
        if (agent.signedOut) return "disconnected";
        JSONObject check = host.provider(agent.runner);
        String state = check == null ? "unchecked" : check.optString("state");
        return switch (state) {
            case "ready" -> "connected";
            // No answer this time: an account that worked before, or that the CLI just confirmed, still counts.
            case "unverified" -> agent.signedIn || check.optJSONArray("models") != null && check.optJSONArray("models").length() > 0 ? "connected" : "error";
            case "missing", "login_required", "unsupported" -> "disconnected";
            case "unavailable" -> host.linux().optBoolean("enabled") ? "error" : "disconnected";
            default -> host.linux().optBoolean("enabled") && !overdue ? "unknown" : "disconnected";
        };
    }
    private String brokenReason(Agent agent) {
        if (agent.codex()) return host.codex().optString("authError");
        JSONObject check = host.provider(agent.runner);
        return check != null && check.optString("state").equals("unverified") ? check.optString("reason")
            : agent.name + t(" did not start. Press Connect to repair it.");
    }
    private JSONArray models(Agent agent) {
        JSONArray out = new JSONArray();
        JSONObject source = agent.codex() ? host.codex() : host.provider(agent.runner);
        JSONArray rows = source == null ? null : source.optJSONArray("models");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            if (!agent.codex()) {
                JSONArray efforts = row.optJSONArray("efforts");
                // Both CLIs list the model they use by themselves first.
                JSONObject one = obj("id", row.optString("id"), "label", row.optString("label", row.optString("id")), "efforts", efforts == null ? new JSONArray() : efforts, "default", out.length() == 0, "fast", false);
                // Google offers each level as a model of its own.
                if (agent.id.equals("gemini") && row.optString("id").matches(".*-(medium|high|xhigh|max)")) put(one, "hint", t("Thinks longer and uses more of your plan than the lower levels of this model."));
                out.put(one);
                continue;
            }
            String id = row.optString("model", row.optString("id"));
            JSONArray efforts = new JSONArray(), supported = row.optJSONArray("supportedReasoningEfforts");
            for (int j = 0; supported != null && j < supported.length(); j++) efforts.put(supported.optJSONObject(j).optString("reasoningEffort"));
            out.put(obj("id", id, "label", row.optString("displayName", id), "efforts", efforts, "default", row.optBoolean("isDefault"), "fast", row.optBoolean("fast"),
                "defaultEffort", text(row, "defaultReasoningEffort"), "hint", text(row, "description")));
        }
        return out;
    }
    /** The chosen model, or the default when nothing (or something no longer offered) is chosen. */
    private static JSONObject model(JSONArray models, String id) {
        JSONObject fallback = null;
        for (int i = 0; i < models.length(); i++) {
            JSONObject row = models.optJSONObject(i);
            if (row.optString("id").equals(id)) return row;
            if (row.optBoolean("default")) fallback = row;
        }
        return fallback;
    }
    private static boolean contains(JSONArray values, String wanted) {
        for (int i = 0; values != null && i < values.length(); i++) if (wanted.equals(values.optString(i))) return true;
        return false;
    }
    // Android's optString renders an explicit JSON null as the text "null".
    private static String text(JSONObject value, String key) { return value.isNull(key) ? "" : value.optString(key); }
    private static String google(String name) { String lower = name.toLowerCase(java.util.Locale.ROOT); return lower.contains("gemini") ? "own" : lower.matches(".*(claude|gpt).*") ? "foreign" : ""; }
    private static String capital(String text) { return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1); }
    private static String plan(String type) { return type.equals("unknown") ? "" : type.equals("prolite") ? "Pro Lite" : capital(type.replace('_', ' ')); }
    private Agent byRunner(String runner) {
        for (Agent agent : agents.values()) if (!agent.codex() && agent.runner.equals(runner)) return agent;
        return null;
    }
    /** Sign-in addresses and codes are secrets: the details shown on screen never contain them. */
    private void log(Agent agent, String text) {
        String safe = text.replaceAll("https?://\\S+", t("(address hidden)"));
        if (!agent.secret.isEmpty()) safe = safe.replace(agent.secret, "…");
        agent.log.append(safe);
        if (agent.log.length() > LOG_LIMIT) agent.log.delete(0, agent.log.length() - LOG_LIMIT);
        // An installer prints many lines a second; the screen needs only some of these states.
        if (logChanged) return;
        logChanged = true;
        host.later(500, () -> { logChanged = false; host.changed(); });
    }
    private static String plain(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? t("Something went wrong. Press Connect to try again.") : message;
    }
}
