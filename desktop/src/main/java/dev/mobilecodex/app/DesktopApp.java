package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The PC counterpart of the Android activity: it answers the page's bridge messages,
 * hands everything else to the shared engine, and forwards engine events to the page.
 */
final class DesktopApp implements Engine.Ui {
    /** Where events go. A response belongs to the page that asked; everything else is for every open page. */
    interface Pages {
        void broadcast(String name, JSONObject data);
        void send(String page, String name, JSONObject data);
    }
    interface Source { InputStream open() throws Exception; }
    record Download(String name, String mime, Source source, long created) { }

    private static final int MESSAGE_LIMIT = 2 * 1024 * 1024;
    private final DesktopContext context;
    private final Engine engine;
    private final String version;
    private volatile Pages pages = new Pages() {
        @Override public void broadcast(String name, JSONObject data) { }
        @Override public void send(String page, String name, JSONObject data) { }
    };
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();

    DesktopApp(DesktopContext context, String version) {
        this.context = context; this.version = version;
        // On a phone the app's own sandbox bounds what agents can touch. On a PC they run as the
        // user, so a new installation starts with approvals instead of unrestricted access.
        android.content.SharedPreferences settings = context.getSharedPreferences("settings", 0);
        if (!settings.contains("fullTeamAccess")) settings.edit().putBoolean("fullTeamAccess", false).commit();
        engine = new Engine(context, "pc", version);
        context.onBroadcast(this::taskNotification);
    }
    Engine engine() { return engine; }
    void attach(Pages value) { pages = value; }
    JSONObject textSize() { return AppTextSize.snapshot(context); }

    /** Every page has closed. What waits for an answer goes on waiting: it is in the snapshot of the next page. */
    void pagesClosed() { engine.detach(this); }
    void shutdown() { engine.stop(); }

    @Override public void event(String name, JSONObject data) {
        // Diagnostic capture feeds Android's report relay, which the PC build does not use.
        if ("diagnostics.available".equals(name) || "diagnostics.cleared".equals(name)) return;
        if ("state".equals(name)) context.getSharedPreferences("notifications", 0).edit().putString("visibleThread", data.optString("threadId", "")).apply();
        pages.broadcast(name, data);
    }
    private void taskNotification(Intent intent) {
        if (!CodexNotificationReceiver.ACTION.equals(intent.getAction())) return;
        if (!context.getSharedPreferences("notifications", 0).getBoolean("enabled", true)) return;
        pages.broadcast("desktop.notification", obj("kind", intent.getStringExtra("kind"), "title", intent.getStringExtra("title"),
            "message", intent.getStringExtra("message"), "threadId", intent.getStringExtra("threadId"), "approvalId", intent.getStringExtra("approvalId")));
    }

    private void respond(String page, String id, JSONObject result, Throwable error) {
        String message = error == null ? null : error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        pages.send(page, "response", obj("id", id, "result", result, "error", message));
    }
    private static IOException unavailable() { return new IOException(DesktopText.unavailable()); }

    /** One bridge message from a page: {@code {id, action, args}}. */
    void message(String page, String raw) {
        if (raw == null || raw.length() > MESSAGE_LIMIT) return;
        String requestId = null;
        try {
            JSONObject message = parse(raw);
            String id = message.getString("id"), action = message.getString("action");
            requestId = id;
            JSONObject args = message.optJSONObject("args") == null ? new JSONObject() : message.optJSONObject("args");
            switch (action) {
                case "desktop.ready" -> {
                    engine.attach(this); engine.restoreAccount();
                    pages.send(page, "viewport", obj("keyboardVisible", false));
                    respond(page, id, obj("version", version, "home", System.getProperty("user.home")), null);
                }
                case "desktop.browse" -> respond(page, id, browse(args.optString("path")), null);
                case "desktop.draft" -> respond(page, id, obj("draftKey", engine.io.submit(engine::currentDraft).get()), null);
                case "desktop.mkdir" -> {
                    File parent = new File(args.getString("path")); String name = args.getString("name").strip();
                    dev.mobilecodex.app.core.WorkspacePath.checkName(name);
                    if (!parent.isAbsolute() || !parent.isDirectory()) throw new IOException(t("Not a folder."));
                    File created = new File(parent, name);
                    Files.createDirectory(created.toPath());
                    respond(page, id, browse(created.getPath()), null);
                }
                case "reports.status" -> respond(page, id, obj("available", false), null);
                case "reports.invalidLoginResponse", "reports.cancel" -> respond(page, id, obj("ok", true), null);
                case "reports.preview", "reports.send" -> respond(page, id, obj("status", "failed"), null);
                case "live.status" -> respond(page, id, obj("key", ""), null);
                case "live.stop" -> engine.handle("live.stop", args, (result, error) -> respond(page, id, result, error));
                case "live.microphone", "live.start", "live.mute", "live.listen", "live.text",
                     "voice.start", "ui.floatingChat", "ui.phoneSettings", "ui.phoneEnable", "ui.delegationEnable",
                     "updates.check", "updates.download", "updates.install", "updates.permission" ->
                    respond(page, id, null, unavailable());
                case "voice.recover" -> respond(page, id, obj("receipts", new JSONArray(), "active", false), null);
                case "voice.ack", "voice.stop", "voice.cancel", "ui.theme", "ui.storageAccess", "notifications.openSettings", "attachments.ack" ->
                    respond(page, id, obj("ok", true), null);
                case "attachments.recover" -> respond(page, id, obj("attachments", new JSONArray()), null);
                case "attachments.export" -> {
                    JSONObject attachment = engine.attachments.get(args.getString("id"));
                    String attachmentId = attachment.getString("id");
                    offer(page, attachment.optString("name", "attachment"), attachment.optString("mime", "application/octet-stream"), () -> engine.attachments.open(attachmentId));
                    respond(page, id, obj("ok", true), null);
                }
                case "images.export" -> {
                    String imageId = args.getString("id");
                    offer(page, args.optString("name", "codex-image.png"), engine.images.mime(imageId), () -> engine.images.open(imageId));
                    respond(page, id, obj("ok", true), null);
                }
                case "recovery.export" -> {
                    String recoveryId = args.getString("id");
                    offer(page, args.getString("name"), "application/octet-stream", () -> {
                        File copy = File.createTempFile("recovery-", ".bin", context.getCacheDir());
                        try {
                            engine.documents.exportRecovery(recoveryId, Uri.parse("content://" + DocumentsContract.AUTHORITY + "/document/" + Uri.encode(DocumentsContract.documentId(copy))));
                            return new java.io.ByteArrayInputStream(Files.readAllBytes(copy.toPath()));
                        } finally { copy.delete(); }
                    });
                    respond(page, id, obj("ok", true), null);
                }
                case "ui.projects.exportFile" -> {
                    String content = args.getString("content");
                    dev.mobilecodex.app.core.sync.PortableProjects.parse(content, true);
                    offer(page, "mobile-codex-project.json", "application/json", () -> new java.io.ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
                    respond(page, id, obj("saved", true), null);
                }
                case "notifications.state" -> respond(page, id, notifications(), null);
                case "notifications.configure" -> {
                    context.getSharedPreferences("notifications", 0).edit().putBoolean("enabled", args.optBoolean("enabled", true)).putBoolean("vibration", false).apply();
                    respond(page, id, notifications(), null);
                }
                case "updates.state", "updates.configure", "updates.cancel", "updates.clear" -> respond(page, id, updates(), null);
                case "ensemble.zip" -> {
                    if (!engine.documents.key().equals(args.getString("workspaceKey"))) throw new IOException("Project changed.");
                    offer(page, "Ensemble-project.zip", "application/zip", () -> {
                        File file = new Artifacts(context, engine.documents).zip();
                        try { return new java.io.ByteArrayInputStream(Files.readAllBytes(file.toPath())); } finally { file.delete(); }
                    });
                    respond(page, id, obj("saved", true), null);
                }
                case "ui.textSize" -> {
                    if (args.has("percent")) AppTextSize.set(context, AppTextSize.requireSupportedNumber(args.get("percent")));
                    respond(page, id, AppTextSize.snapshot(context), null);
                }
                case "ui.externalBrowser", "ui.openLink" -> {
                    boolean messageLink = action.equals("ui.openLink");
                    URI link = web(args.getString("url"), messageLink);
                    if (link == null) throw new IllegalArgumentException(messageLink ? t("Only valid HTTP or HTTPS addresses can be opened.") : t("Only HTTPS addresses can be opened."));
                    Browser.open(link.toString()); respond(page, id, obj("ok", true), null);
                }
                case "ui.loginBrowser" -> {
                    URI link = web(args.getString("url"), false);
                    if (link == null || !Set.of("auth.openai.com", "chatgpt.com").contains(link.getHost())) throw new IllegalArgumentException(t("Invalid sign-in address."));
                    Browser.open(link.toString()); respond(page, id, obj("ok", true), null);
                }
                case "ui.providerLoginBrowser" -> {
                    URI link = web(args.getString("url"), false);
                    if (link == null || !Set.of("claude.ai", "claude.com", "www.claude.com", "console.anthropic.com", "platform.claude.com", "auth.anthropic.com", "accounts.google.com", "antigravity.google", "antigravity.google.com").contains(link.getHost()))
                        throw new IllegalArgumentException(t("Only an official provider sign-in address can be opened."));
                    Browser.open(link.toString()); respond(page, id, obj("ok", true), null);
                }
                case "project.pick" -> {
                    // The page's folder picker supplies the path; an empty one means it was dismissed.
                    if (args.optString("path").isEmpty()) respond(page, id, obj("cancelled", true), null); else open(page, id, tree(args.getString("path")));
                }
                case "project.create" -> {
                    String name = args.getString("name").strip(); dev.mobilecodex.app.core.WorkspacePath.checkName(name);
                    File documents = new File(System.getProperty("user.home"), "Documents");
                    File parent = !args.optString("parent").isEmpty() ? new File(args.getString("parent")) : new File(documents.isDirectory() ? documents : documents.getParentFile(), "Ensemble");
                    File folder = new File(parent, name);
                    if (folder.exists()) throw new IOException("There already is a folder with this name in " + parent + ". Choose another name, or open that folder.");
                    Files.createDirectories(folder.toPath());
                    open(page, id, tree(folder.getPath()));
                }
                case "files.pick" -> {
                    String path = args.optString("path"), projectKey = args.optString("projectKey", "");
                    if (path.isEmpty()) { respond(page, id, obj("cancelled", true), null); return; }
                    Uri tree = tree(path);
                    context.getContentResolver().takePersistableUriPermission(tree, 0);
                    engine.io.execute(() -> {
                        try { respond(page, id, engine.selectProjectFolder(tree, projectKey), null); }
                        catch (Exception e) { respond(page, id, null, e); }
                    });
                }
                case "skills.import" -> {
                    String path = args.optString("path");
                    if (path.isEmpty()) { respond(page, id, obj("cancelled", true), null); return; }
                    Uri tree = tree(path);
                    engine.io.execute(() -> {
                        try { respond(page, id, obj("path", SkillImporter.install(context, tree)), null); }
                        catch (Exception e) { respond(page, id, null, e); }
                    });
                }
                default -> {
                    if (action.startsWith("chat.pro.") || action.equals("ui.chatLogin") || action.equals("ui.chat.open")) { respond(page, id, null, new IllegalStateException(t("This feature has been removed."))); return; }
                    if (action.startsWith("desktop.")) { respond(page, id, null, new IllegalArgumentException("Unknown action")); return; }
                    engine.handle(action, args, (value, error) -> respond(page, id, value, error));
                }
            }
        } catch (Exception e) {
            if (requestId != null) respond(page, requestId, null, e);
            else pages.send(page, "error", obj("message", e.getMessage()));
        }
    }

    private void open(String page, String id, Uri tree) {
        context.getContentResolver().takePersistableUriPermission(tree, 0);
        engine.io.execute(() -> {
            try { respond(page, id, engine.openFolder(tree), null); }
            catch (Exception e) { respond(page, id, null, e); }
        });
    }
    private JSONObject notifications() {
        return obj("enabled", context.getSharedPreferences("notifications", 0).getBoolean("enabled", true), "vibration", false, "permission", true);
    }
    /** The PC build is updated by installing a newer package; it never downloads one itself. */
    private JSONObject updates() {
        return obj("hasDownload", false, "revision", 0, "available", false, "status", "idle", "message", "Install a newer package to update the PC version.",
            "busy", false, "ready", false, "received", 0, "candidate", JSONObject.NULL, "repository", "", "prereleases", false,
            "versionName", version, "versionCode", "PC", "canInstall", false, "canCancel", false);
    }
    private static URI web(String value, boolean allowHttp) {
        try {
            URI link = new URI(value);
            boolean scheme = "https".equals(link.getScheme()) || (allowHttp && "http".equals(link.getScheme()));
            return scheme && link.getHost() != null && !link.getHost().isEmpty() && link.getRawUserInfo() == null ? link : null;
        } catch (Exception invalid) { return null; }
    }
    private static Uri tree(String path) throws IOException {
        File folder = new File(path);
        if (!folder.isAbsolute() || !folder.isDirectory()) throw new IOException(t("Choose a folder."));
        return DocumentsContract.treeUri(folder);
    }

    /** Folders only: the listing behind the page's "choose a folder" dialog. */
    private JSONObject browse(String requested) throws IOException {
        File folder = requested == null || requested.isBlank() ? new File(System.getProperty("user.home")) : new File(requested);
        if (!folder.isAbsolute()) throw new IOException(t("Choose a folder."));
        folder = folder.getCanonicalFile();
        if (!folder.isDirectory()) throw new IOException(t("Not a folder."));
        File[] children = folder.listFiles(File::isDirectory);
        if (children == null) throw new IOException(t("Cannot open the folder."));
        Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        JSONArray entries = new JSONArray();
        for (File child : children) if (!child.isHidden() && !child.getName().startsWith(".")) entries.put(obj("name", child.getName(), "path", child.getPath()));
        JSONArray roots = new JSONArray();
        for (File root : File.listRoots()) roots.put(obj("name", root.getPath(), "path", root.getPath()));
        File parent = folder.getParentFile();
        return obj("path", folder.getPath(), "name", folder.getName().isEmpty() ? folder.getPath() : folder.getName(),
            "parent", parent == null ? "" : parent.getPath(), "home", System.getProperty("user.home"), "roots", roots, "entries", entries,
            "writable", folder.canWrite());
    }

    private void offer(String page, String name, String mime, Source source) {
        long now = System.currentTimeMillis();
        downloads.values().removeIf(download -> now - download.created() > 120_000);
        String ticket = UUID.randomUUID().toString();
        downloads.put(ticket, new Download(name, mime, source, now));
        pages.send(page, "desktop.download", obj("url", "/download/" + ticket, "name", name));
    }
    /** A saved file is offered once; the page turns the ticket into an ordinary browser download. */
    Download download(String ticket) { return ticket == null ? null : downloads.remove(ticket); }

    /** Files the user picked in the page's own file dialog, stored like Android's document picks. */
    JSONObject upload(String name, String mime, InputStream body) throws Exception {
        String safe = name == null || name.isBlank() ? "attachment" : new File(name.replace('\\', '/')).getName();
        return engine.io.submit(() -> engine.attachments.store(body, safe, mime == null || mime.isBlank() ? "application/octet-stream" : mime)).get();
    }
    InputStream image(String id) throws Exception { return engine.images.open(engine.picture(id)); }
    String imageMime(String id) throws Exception { return engine.images.mime(engine.picture(id)); }
}
