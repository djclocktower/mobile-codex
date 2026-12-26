package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import dev.mobilecodex.app.core.*;
import org.json.*;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;

/**
 * The user's GitHub account: signing in, bringing repositories here and sending work back. Only the app uses the
 * sign-in, and only when the user asks for it; agents never get it. State belongs to the engine's queue, the
 * network to a worker.
 */
final class GitHub {
    /** The app's public name at GitHub (an OAuth app with "device flow"). Without one, people sign in with a token they make. */
    private static final String CLIENT = System.getProperty("ensemble.github.client", "");
    private static final String SITE = System.getProperty("ensemble.github.site", "https://github.com"), API = System.getProperty("ensemble.github.api", "https://api.github.com");
    /** What the app needs: the code of all repositories, and files that describe automatic checks. */
    private static final String SCOPE = "repo workflow";
    /** Repositories from this size on (GitHub counts in KB) come with their newest history only. */
    private static final int LARGE = 300_000, RECENT = 50;
    private final Engine engine;
    final ProjectGit git;
    private final GitHubApi api = new GitHubApi(SITE, API);
    private final File file;
    private final ExecutorService worker = Executors.newCachedThreadPool(work -> { Thread thread = new Thread(work, "github"); thread.setDaemon(true); return thread; });
    private volatile JSONObject account;
    private String code = "", error = "";
    /** Changes whenever a sign-in starts or ends, so a late answer can tell that it is no longer wanted. */
    private int attempt;
    private boolean connecting;
    private String copying = ""; private int percent; private Process process; private boolean cancelled;

    GitHub(Engine engine, ProjectGit git) {
        this.engine = engine; this.git = git; file = new File(engine.context.getFilesDir(), "github.json");
        try { JSONObject saved = new JSONObject(Utf8Files.read(file.toPath())); if (!saved.optString("token").isEmpty()) account = saved; }
        catch (IOException | JSONException none) { /* Not connected. */ }
        // A copy that was cut off when the app ended is of no use.
        File[] parts = projects().listFiles((folder, name) -> name.startsWith(".copy-"));
        if (parts != null && parts.length > 0) worker.execute(() -> { for (File part : parts) delete(part); });
    }
    boolean busy() { return connecting || !copying.isEmpty(); }
    private File projects() { return new File(engine.context.getFilesDir(), "projects"); }

    /** {state, login, code, error, copy} for the screen. */
    JSONObject view() {
        JSONObject who = account;
        return obj("state", connecting ? "connecting" : who == null ? "disconnected" : "connected", "login", who == null ? "" : who.optString("login"), "code", code, "error", error,
            "oneClick", !CLIENT.isEmpty(), "copy", copying.isEmpty() ? null : obj("repo", copying, "percent", percent));
    }
    /** "owner/name" when the project came from GitHub, otherwise empty. */
    static String repository(File root) { return root == null ? "" : GitHubApi.repository(ProjectGit.origin(root), SITE); }
    /** For agents: they have no sign-in, so a push that fails is nothing to work around. */
    static String note(File root) {
        String name = repository(root);
        return name.isEmpty() ? "" : " This project is a copy of " + name + " on GitHub. If you cannot push, that is expected: the user pushes and opens pull requests with the buttons in the app's Changes panel. Never ask for a token.";
    }
    ProjectGit.Person person() {
        JSONObject who = account;
        return who == null ? null : new ProjectGit.Person(who.optString("name").isBlank() ? who.optString("login") : who.optString("name"), who.optString("email"));
    }

    boolean handle(String action, JSONObject args, Engine.Reply reply) throws Exception {
        switch (action) {
            case "github.connect" -> { connect(); reply.complete(obj("ok", true), null); }
            case "github.open" -> { if (code.isEmpty()) throw new IOException(t("This sign-in has ended. Connect GitHub again.")); SignInBrowser.open(engine.context, SITE + "/login/device"); reply.complete(obj("ok", true), null); }
            case "github.tokenPage" -> { SignInBrowser.open(engine.context, SITE + "/settings/tokens/new?description=Ensemble&scopes=" + SCOPE.replace(" ", ",")); reply.complete(obj("ok", true), null); }
            case "github.token" -> token(args.getString("token").strip(), reply);
            case "github.cancel" -> { attempt++; connecting = false; code = error = ""; engine.publish(); engine.stopServiceIfIdle(); reply.complete(obj("ok", true), null); }
            case "github.signOut" -> { attempt++; connecting = false; code = error = ""; forget(); engine.publish(); reply.complete(obj("ok", true), null); }
            case "github.repos" -> repositories(Math.max(1, args.optInt("page", 1)), reply);
            case "github.copy" -> copy(args.getString("repo"), reply);
            case "github.stopCopy" -> { cancelled = true; if (process != null) process.destroyForcibly(); reply.complete(obj("ok", true), null); }
            default -> { return false; }
        }
        return true;
    }

    // ---- Signing in ---------------------------------------------------------------------------
    private void connect() throws IOException {
        if (connecting) return;
        if (CLIENT.isEmpty()) throw new IOException(t("Sign in with a token instead."));
        int mine = ++attempt; connecting = true; code = error = ""; engine.publish(); engine.keepAlive();
        worker.execute(() -> {
            try {
                JSONObject start = api.code(CLIENT, SCOPE);
                if (!start.has("device_code")) throw new IOException(t("GitHub did not start the sign-in. Try again in a moment."));
                String device = start.getString("device_code"); long ends = System.currentTimeMillis() + start.optLong("expires_in", 900) * 1000; long wait = Math.max(1, start.optLong("interval", 5));
                engine.later(() -> {
                    // The person copies the code first, then opens the page.
                    if (mine == attempt) { code = start.optString("user_code"); engine.publish(); }
                });
                while (System.currentTimeMillis() < ends && mine == attempt) {
                    Thread.sleep(wait * 1000);
                    if (mine != attempt) return;
                    JSONObject answer;
                    // Android may hold the network back while the browser is in front.
                    try { answer = api.answer(CLIENT, device); } catch (IOException offline) { continue; }
                    String token = answer.optString("access_token");
                    if (!token.isEmpty()) { JSONObject who = who(token); engine.later(() -> { if (mine == attempt) connected(who); }); return; }
                    switch (answer.optString("error")) {
                        case "authorization_pending" -> { }
                        case "slow_down" -> wait += 5;
                        case "access_denied" -> throw new IOException(t("You said no on GitHub's page. Connect again when you are ready."));
                        case "expired_token" -> ends = 0;
                        default -> throw new IOException(t("GitHub did not finish the sign-in. Try again in a moment."));
                    }
                }
                if (mine == attempt) throw new IOException(t("Nobody finished signing in. Connect again when you are ready."));
            } catch (Exception failed) { engine.later(() -> { if (mine != attempt) return; attempt++; connecting = false; code = ""; error = plain(failed); engine.publish(); engine.stopServiceIfIdle(); }); }
        });
    }
    private void token(String token, Engine.Reply reply) throws IOException {
        if (!token.matches("[A-Za-z0-9_]{20,400}")) throw new IOException(t("This does not look like a GitHub token. Copy all of it; it usually starts with ghp_ or github_pat_."));
        int mine = ++attempt; connecting = false; code = error = "";
        worker.execute(() -> {
            try {
                JSONObject who;
                try { who = who(token); } catch (GitHubApi.SignedOut wrong) { throw new IOException(t("GitHub does not know this token. Copy it again, or make a new one.")); }
                engine.later(() -> { if (mine == attempt) connected(who); reply.complete(obj("ok", true, "login", who.optString("login")), null); });
            } catch (Exception failed) { engine.later(() -> reply.complete(null, failed)); }
        });
    }
    private JSONObject who(String token) throws IOException {
        JSONObject user = api.user(token); String login = user.optString("login");
        if (login.isEmpty()) throw new IOException(t("GitHub did not say whose account this is. Try again in a moment."));
        // GitHub's own address for commits keeps the real one private.
        return obj("token", token, "login", login, "name", user.isNull("name") ? "" : user.optString("name"), "email", user.optLong("id") + "+" + login + "@users.noreply.github.com");
    }
    private void connected(JSONObject who) {
        attempt++; connecting = false; code = error = ""; engine.stopServiceIfIdle();
        try { save(who); account = who; } catch (IOException full) { error = t("The sign-in could not be saved. Free some space, then connect again."); engine.publish(); return; }
        engine.publish(); SignInBrowser.finished(engine.context, t("GitHub is connected")); engine.event("notice", obj("message", t("GitHub is connected"), "tone", "success"));
    }
    /** Readable by this user only, from its first moment on. */
    private void save(JSONObject who) throws IOException {
        Path part = file.toPath().resolveSibling("github.json.part"); Files.deleteIfExists(part);
        try { Files.createFile(part, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); } catch (UnsupportedOperationException windows) { Files.createFile(part); }
        Utf8Files.write(part, who.toString()); Files.move(part, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
    private void forget() throws IOException { account = null; Files.deleteIfExists(file.toPath()); }
    private String token() throws IOException {
        JSONObject who = account;
        if (who == null) throw new IOException(t("Connect GitHub first."));
        return who.optString("token");
    }
    /** GitHub took the sign-in back: the screen offers to connect again. */
    private void noticed(Throwable failed) {
        if (failed instanceof GitHubApi.SignedOut) engine.later(() -> { try { forget(); } catch (IOException kept) { /* It is of no use to anyone. */ } error = failed.getMessage(); engine.publish(); });
    }
    private static String plain(Exception failed) { return failed.getMessage() == null ? t("GitHub could not be asked. Try again in a moment.") : failed.getMessage(); }

    // ---- Bringing a repository here --------------------------------------------------------------
    private void repositories(int page, Engine.Reply reply) throws IOException {
        String token = token();
        worker.execute(() -> {
            try {
                JSONArray found = api.repositories(token, page), rows = new JSONArray();
                for (int i = 0; i < found.length(); i++) {
                    JSONObject one = found.optJSONObject(i); if (one == null) continue;
                    rows.put(obj("name", one.optString("full_name"), "about", one.isNull("description") ? "" : one.optString("description"), "private", one.optBoolean("private"), "archived", one.optBoolean("archived"), "pushedAt", one.optString("pushed_at")));
                }
                reply.complete(obj("repos", rows, "more", found.length() == 100), null);
            } catch (Exception failed) { noticed(failed); reply.complete(null, failed); }
        });
    }
    /** Copies a repository into the app's own storage and opens it as a project. One that is already here is just opened. */
    private void copy(String text, Engine.Reply reply) throws Exception {
        String name = GitHubApi.repository(text, SITE);
        if (name.isEmpty()) throw new IOException(t("Enter a repository like owner/name, or paste its address from GitHub."));
        if (!copying.isEmpty()) throw new IOException(t("Another repository is still being copied."));
        String here = known(name);
        if (here != null) { engine.chats.openProject(here); reply.complete(engine.chats.opened(), null); return; }
        JSONObject who = account; String token = who == null ? "" : who.optString("token");
        copying = name; percent = 0; cancelled = false; process = null; engine.publish(); engine.keepAlive();
        File part = new File(projects(), ".copy-" + UUID.randomUUID());
        worker.execute(() -> {
            try {
                JSONObject about = api.about(token, name); String full = about.optString("full_name", name);
                if (!projects().isDirectory() && !projects().mkdirs()) throw new IOException(t("Could not create the project's folder."));
                git.copy(new ProjectGit.Remote(SITE + "/" + full + ".git", token), part, about.optLong("size") >= LARGE ? RECENT : 0, person(),
                    now -> engine.later(() -> { if (copying.equals(name)) { percent = now; engine.publish(); } }),
                    started -> engine.later(() -> { process = started; if (cancelled) started.destroyForcibly(); }));
                engine.later(() -> {
                    try {
                        if (cancelled) throw new IOException(t("Stopped."));
                        ended(); engine.documents.adopt(part, full.substring(full.indexOf('/') + 1)); engine.chats.openProject(engine.documents.key()); reply.complete(engine.chats.opened(), null);
                    } catch (Exception failed) { worker.execute(() -> delete(part)); over(failed, reply); }
                });
            } catch (Exception failed) { noticed(failed); delete(part); engine.later(() -> over(failed, reply)); }
        });
    }
    private void ended() { copying = ""; process = null; engine.stopServiceIfIdle(); }
    private void over(Exception failed, Engine.Reply reply) {
        boolean wanted = cancelled; ended(); engine.publish();
        if (wanted) reply.complete(obj("cancelled", true), null); else reply.complete(null, failed);
    }
    private String known(String name) {
        JSONArray all = engine.documents.projects();
        for (int i = 0; i < all.length(); i++) { String key = all.optJSONObject(i).optString("key"); if (repository(engine.documents.directory(key)).equalsIgnoreCase(name)) return key; }
        return null;
    }
    private static void delete(File folder) {
        try (var files = Files.walk(folder.toPath())) {
            for (Path one : files.sorted(Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList())) { File each = one.toFile(); if (!each.delete()) { each.setWritable(true); each.delete(); } }
        } catch (IOException | UncheckedIOException gone) { /* Tried again at the next start. */ }
    }

    // ---- Sending work back; these run on the worker of the project's Git ----------------------------
    private ProjectGit.Remote remote(File root) throws IOException {
        String name = repository(root);
        if (name.isEmpty()) throw new IOException(t("This project does not come from GitHub."));
        return new ProjectGit.Remote(SITE + "/" + name + ".git", token());
    }
    /** Asks GitHub what is new: {pull: {number, title, url} | null}. */
    synchronized JSONObject check(File root) throws Exception {
        try {
            ProjectGit.Remote remote = remote(root); git.fetch(root, remote);
            String branch = git.current(root); JSONObject pull = branch.isEmpty() ? null : api.pull(remote.token(), repository(root), branch);
            return obj("pull", pull == null ? null : shown(pull));
        } catch (Exception failed) { noticed(failed); throw failed; }
    }
    synchronized void push(File root) throws Exception { git.push(root, remote(root)); }
    synchronized void pull(File root) throws Exception { git.pull(root, remote(root), person()); }
    /** Commits what is left, on a branch of its own when needed, sends it and asks to bring it in. */
    synchronized JSONObject propose(File root, String title, String body, Boolean scripts) throws Exception {
        if (title.isBlank()) throw new IOException(t("Give the pull request a title first."));
        try {
            ProjectGit.Remote remote = remote(root); String name = repository(root); JSONObject about = api.about(remote.token(), name);
            JSONObject may = about.optJSONObject("permissions");
            if (may != null && !may.optBoolean("push")) throw new IOException(t("Your GitHub account may not change this repository, so a pull request from here is not possible."));
            String base = about.optString("default_branch", "main"), branch = git.current(root);
            boolean changes = git.status(root).getJSONArray("files").length() > 0;
            if (branch.isEmpty() || branch.equals(base)) {
                if (!changes && git.compare(root).optInt("ahead") == 0) throw new IOException(t("There is nothing to propose yet."));
                git.change(root, branch = git.free(root, title), true);
            }
            if (changes) git.commit(root, title, scripts, person());
            git.push(root, remote);
            JSONObject pull = api.pull(remote.token(), name, branch);
            return shown(pull != null ? pull : api.propose(remote.token(), name, branch, base, title.strip(), body.strip()));
        } catch (Exception failed) { noticed(failed); throw failed; }
    }
    private static JSONObject shown(JSONObject pull) { return obj("number", pull.optInt("number"), "title", pull.optString("title"), "url", pull.optString("html_url")); }
}
