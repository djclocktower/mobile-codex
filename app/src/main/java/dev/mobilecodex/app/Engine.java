package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import dev.mobilecodex.app.core.*;
import static dev.mobilecodex.app.core.Json.*;

/** Owns one local app-server process, outside Activity/WebView lifecycle. */
public final class Engine {
    // Only used on the engine queue; each action/notification gets a fresh identity.
    private Object diagnosticOperation = new Object();
    private void publishDiagnostic(JSONObject value, String action) {
        publishDiagnostic(value, action, threadId);
    }
    private void publishDiagnostic(JSONObject value, String action, String scope) {
        try {
            JSONObject diagnostic = ErrorReports.withOperation(value, action);
            // Native correlation only; ErrorReports never includes this in a report.
            if ("chat".equals(diagnostic.optString("operation"))) diagnostic.put("_scope", scope);
            event("diagnostics.available", diagnostic);
        } catch (Exception ignored) { /* Diagnostic handling must preserve the original failure. */ }
    }
    private void error(String action, JSONObject data) {
        error(action, data, null);
    }
    private void error(String action, JSONObject data, Throwable failure) {
        JSONObject diagnostic = DiagnosticFailure.snapshot(failure, diagnosticOperation);
        if (failure == null) {
            String code = action.equals("auth.login") ? "login_failed" : action.equals("sessions.save") ? "storage_failure" : "operation_failed";
            diagnostic = obj("errorCode", code, "stage", "unknown", "homeKind", "unknown");
        }
        publishDiagnostic(diagnostic, action, data.has("threadId") ? data.optString("threadId") : threadId);
        event("error", data);
    }
    public interface Ui {
        void event(String name, JSONObject data);
    }
    public interface Reply { void complete(JSONObject result, Throwable error); }
    /** Narrow in-process seam for protocol regression tests; production always uses RpcClient. */
    interface TestTransport { JSONObject call(String method, JSONObject params) throws Exception; }
    interface TestAgentTransport { void handle(String action, JSONObject args, Reply reply); }
    final Context context;
    private final String platform, version;
    final Turns turns = new Turns(this);
    final Rewind rewind;
    final Chats chats;
    private final UsageWidgetStore usageWidgets;
    public final DocumentStore documents;
    final ImageStore images;
    final AttachmentStore attachments;
    public final ExecutorService io = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "engine"); thread.setUncaughtExceptionHandler(this::survive); return thread;
    });
    final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile Ui ui;
    private final Set<Ui> observers = new CopyOnWriteArraySet<>();
    private final ChangeReview changes;
    private Process process;
    // Only this exact process may be released by a widget-only refresh.
    private Process widgetProcess;
    private RpcClient rpc;
    private TestTransport testTransport;
    private TestAgentTransport testAgentTransport;
    // Test-only startup validation keeps account-switch rollback tests on the
    // same account/read + rate-limit path as the real app-server startup.
    private boolean testAccountValidation;
    private volatile boolean ready, busy;
    /** Turn ids are scoped to their server thread. The UI may move to another
     * conversation while an earlier thread continues in the same app-server. */
    final Map<String, String> runningTurns = new HashMap<>();
    private final Map<String, ConsultGrant> consultGrants = new HashMap<>();
    private volatile PendingConsultation pendingConsultation;
    private boolean consultMcpReady;
    private String consultMcpThread = "";
    private String consultMcpError = "";
    private final Set<String> consultMcpThreads = new HashSet<>();
    private ProConsultMcp consultMcp;
    private static final class ConsultGrant {
        final String token = UUID.randomUUID().toString();
        final String workspaceKey;
        String turnId;
        boolean consumed;
        ConsultGrant(String turnId, String workspaceKey) { this.turnId = turnId; this.workspaceKey = workspaceKey; }
    }
    private interface ConsultResponder { void respond(JSONObject result) throws IOException; }
    private static final class PendingConsultation {
        final RpcClient connection;
        final Object requestId;
        final String operationId, localThread, remoteThread, turnId, messageId, grantToken;
        final JSONObject prepared;
        final ConsultResponder responder;
        ScheduledFuture<?> timeout;
        PendingConsultation(RpcClient connection, Object requestId, String operationId, String localThread,
                String remoteThread, String turnId, String messageId, String grantToken, JSONObject prepared, ConsultResponder responder) {
            this.connection = connection; this.requestId = requestId; this.operationId = operationId;
            this.localThread = localThread; this.remoteThread = remoteThread; this.turnId = turnId;
            this.messageId = messageId; this.prepared = prepared;
            this.grantToken = grantToken;
            this.responder = responder;
        }
    }
    private String toolRequestThread = "";
    private String permissionMode, approvalMode;
    private boolean fullTeamAccess;
    // Overlay the user's normal settings so disabling team access restores them.
    private void loadTeamAccess() {
        var prefs = context.getSharedPreferences("settings", 0);
        fullTeamAccess = prefs.getBoolean("fullTeamAccess", true);
        permissionMode = fullTeamAccess ? "danger-full-access" : prefs.getString("permissions", "workspace-write");
        approvalMode = fullTeamAccess ? "allow-all" : prefs.getString("approvalMode", "ask");
    }
    private final TerminalSession terminal = new TerminalSession((name, data) -> {
        event(name, data);
        if (name.equals("terminal.state") && !data.optBoolean("running") && !io.isShutdown()) io.execute(this::stopServiceIfIdle);
    });
    private String status = t("Ready to start"), turnId = "", serverThreadId = "";
    String threadId = "";
    private JSONObject account = new JSONObject();
    // Unknown is not signed out. Keep startup/refresh mechanics out of the login UI.
    private String authState = "unknown", authError = "";
    private long lastAccountCheckElapsed = -1, lastAgentCheckElapsed = -1;
    private boolean autoRestorePaused, loginInProgress;
    // Only match elapsed time to its own sign-in request. The protocol ID never enters a diagnostic.
    private record PendingLogin(String id, long began) {}
    private PendingLogin pendingLogin;
    private JSONObject rateLimits = new JSONObject();
    private long codexQuotaObservedAt;
    /** Do not publish a staged target until account/rate-limit validation passes. */
    private boolean suppressStatePublish;
    private boolean stagedSwitchValidation;
    private String stagedSwitchKey = "";
    private JSONArray models = new JSONArray();
    private JSONArray sessions = new JSONArray();
    private JSONObject active;
    private volatile String liveRemote = "", liveLocal = "", liveKey = "";
    private String liveTaskTurn = "", liveTaskAnswer = "";
    private final Map<String, String> liveTaskCommands = new LinkedHashMap<>();
    private LiveShellStop pendingLiveShellStop;
    private record LiveShellStop(RpcClient connection, String key, String remote, String turn,
                                 Map<String, String> commands, Reply reply) {}
    private String liveConfiguredModel = "", liveReroutedModel = "";
    private boolean liveDeviceSpeech;
    private String liveDeviceInstructions = "";
    private File stateFile;
    private SessionStore sessionStore;
    private final File workDir;
    private final CodexHome codexHome;
    /** CODEX_HOME used by the currently running app-server. Add-login uses an
     * isolated temporary home until the new credential is durably promoted. */
    private File processHome;
    private final AccountProfiles accountProfiles;
    private final PersonalInstructions instructions;
    final ProviderSettings providerSettings;
    private final ProviderInstructions providerInstructions;
    private final DevTools devTools;
    private final LinuxRuntime linux;
    private final LinuxCodexRuntime linuxCodex;
    private File processRelease;
    private Set<File> mountedProjects = Collections.emptySet();
    private boolean voiceStartup;
    private AgentBridge agentBridge;
    final Connections connections;
    private final java.util.concurrent.atomic.AtomicInteger agentRequests = new java.util.concurrent.atomic.AtomicInteger();
    /** Tool permission keyed by a unique agent turn, never shared between participants. */
    final Map<String, JSONObject> roomLeases = new ConcurrentHashMap<>();
    private JSONArray agentProviders = new JSONArray();
    private String addAccountRestoreKey = "";
    /** Debug-build ADB task intake (see docs/adb-task-intake.md). Null in release builds: no mailbox exists. */
    private final DelegationMailbox delegation;
    /** Explicit per-process UI opt-in, independent of phone control. Never persisted. */
    private volatile boolean delegationEnabled;
    private ScheduledFuture<?> delegationPoll;
    private dev.mobilecodex.app.core.hostproof.HostTaskAuthorization signedHostAuthorization;
    private long signedHostChallengeDeadline;
    private record DelegatedTask(String id, String local, String turn, String model, long createdAtMs, long acceptedAtMs) {}
    private DelegatedTask delegatedTask;
    /** Live per-turn authorization for the delegated turn; null means ordinary-chat behavior. */
    private DelegatedTurnPolicy delegatedPolicy;
    static final long DELEGATION_POLL_MS = 1500;
    /** A gate failure after claim. The id is consumed and the receipt names the gate. */
    private static final class DelegationGate extends IOException {
        final String code;
        DelegationGate(String code, String message) { super(message); this.code = code; }
    }

    String currentDraft(){return array(documents.key(),threadId.isEmpty()?"new":threadId).toString().replace("\\/","/");}

    public Engine(Context context) { this(context, "android", ""); }
    public Engine(Context context, String platform, String version) {
        this.context = context; this.platform = platform; this.version = version;
        usageWidgets = new UsageWidgetStore(context);
        loadTeamAccess();
        documents = new DocumentStore(context);
        images = new ImageStore(context);
        attachments = new AttachmentStore(context, images);
        try { codexHome = CodexHome.open(context); }
        catch (IOException e) { throw new IllegalStateException(t("Could not prepare the Codex home."), e); }
        try { accountProfiles = new AccountProfiles(codexHome.root(), context.getFilesDir()); }
        catch (IOException e) { throw new IllegalStateException(t("Could not prepare account profiles."), e); }
        if (!accountProfiles.hasSavedLogin()) authState = "signed_out";
        processHome = codexHome.root();
        instructions = new PersonalInstructions(codexHome);
        providerSettings=new ProviderSettings(context); providerInstructions=new ProviderInstructions(context);
        connections = new Connections(new ConnectionsHost(), providerSettings);
        devTools = new DevTools(context);
        linux = new LinuxRuntime(context, devTools, this::linuxChanged);
        linuxCodex = new LinuxCodexRuntime(context.getFilesDir(), new File(context.getApplicationInfo().nativeLibraryDir == null ? "/missing-native" : context.getApplicationInfo().nativeLibraryDir),
            () -> linux.status().optBoolean("enabled"));
        changes = new ChangeReview(new File(context.getFilesDir(), "change-backups"), this::git);
        rewind = new Rewind(this, new Checkpoints(new File(context.getFilesDir(), "checkpoints"), this::gitCommand));
        chats = new Chats(this, new ProjectGit(this::gitCommand));
        workDir = new File(context.getFilesDir(), "workspace"); workDir.mkdirs();
        stateFile = new File(context.getFilesDir(), "sessions.json");
        sessionStore = new SessionStore(stateFile);
        long saved = stateFile.lastModified();
        try { sessions = sessionStore.sessions(); } catch (IOException impossible) { throw new IllegalStateException(impossible); }
        if (!sessionStore.recoveryRequired()) {
            restoreSessionProjects();
            for (int i = 0; i < sessions.length(); i++) Turns.recover(sessions.optJSONObject(i), saved);
            rewind.recover();
            if (sessions.length() > 0) later(() -> leftovers().tidy(Leftovers.ids(sessions), System.currentTimeMillis()));
        }
        // The installed debuggable flag is exactly what makes run-as possible; release builds get no mailbox.
        DelegationMailbox mailbox = null;
        if ((context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            try { mailbox = new DelegationMailbox(new File(context.getFilesDir(), "delegation")); mailbox.prepare(); mailbox.reconcile("process_restarted"); }
            catch (IOException unavailable) { mailbox = null; }
        }
        delegation = mailbox;
    }
    public void attach(Ui ui) {
        this.ui = ui;
        io.execute(() -> {
            if (this.ui == ui) { promoteWidgetRuntime(); linuxCodex.check(); }
            else if (this.ui == null && observers.isEmpty()) releaseWidgetRuntime();
            publish();
            if (pendingConsultation != null) ui.event("pro.consult", (JSONObject) uiJsonCopy(pendingConsultation.prepared));
        });
    }
    public void detach(Ui ui) { if (this.ui == ui) this.ui = null; }
    /** Called by the visible Codex Activity, never by the remote Chat WebView. */
    public void restoreAccount() {
        // First, because starting Codex holds this queue until it answers.
        io.execute(this::checkAgents);
        io.execute(() -> {
            // Lifecycle callbacks can arrive together. All checks and mutations
            // share the same queue as logout, account switching, and runtime stop.
            if (autoRestorePaused || loginInProgress || hasRunningTurns()) return;
            long cooldown = "error".equals(authState) ? 10_000 : 60_000;
            if (lastAccountCheckElapsed >= 0 && SystemClock.elapsedRealtime() - lastAccountCheckElapsed < cooldown) return;
            try { refreshAccount(); }
            catch (Exception ignored) { /* State carries the failure; no startup toast/dialog. */ }
        });
    }
    /** Finds out which agents are signed in. Needs neither Codex nor its account; recent answers are reused. */
    private void checkAgents() {
        connections.checking();
        if (agentRequests.get() > 0 || connections.busy() || !linux.status().optBoolean("enabled")) return;
        long now = SystemClock.elapsedRealtime();
        if (lastAgentCheckElapsed >= 0 && now - lastAgentCheckElapsed < 300_000) return;
        lastAgentCheckElapsed = now;
        bridgeRequest("agents.providers.check", new JSONObject(), (result, error) -> { });
    }
    private void refreshAccount() throws Exception {
        if (loginInProgress) return;
        lastAccountCheckElapsed = SystemClock.elapsedRealtime();
        if (!ready && !accountProfiles.hasSavedLogin()) {
            account = new JSONObject(); rateLimits = new JSONObject();
            authState = "signed_out"; authError = ""; publish(); return;
        }
        // Retain a previously confirmed account while refreshing in the background.
        authState = "checking"; authError = "";
        try {
            if (!ready || (testTransport == null && !processIsAlive())) start();
            else { readAccount(); readRateLimits(); publish(); }
        } catch (Exception error) {
            if (!"signed_out".equals(authState)) {
                authState = "error";
                authError = t("Could not load account details. Please try again.");
            }
            publish(); throw error;
        } finally { lastAccountCheckElapsed = SystemClock.elapsedRealtime(); }
    }
    public void observe(Ui observer) { observers.add(observer); io.execute(() -> { if (observers.contains(observer)) { promoteWidgetRuntime(); observer.event("state", snapshot()); if (pendingConsultation != null) observer.event("pro.consult", (JSONObject) uiJsonCopy(pendingConsultation.prepared)); } else if (ui == null && observers.isEmpty()) releaseWidgetRuntime(); }); }
    public void unobserve(Ui observer) { observers.remove(observer); }
    void setTestTransport(TestTransport value) { testTransport = value; }
    void setTestAgentTransport(TestAgentTransport value) { testAgentTransport = value; }
    void setTestAccountValidation(boolean value) { testAccountValidation = value; }
    File processHomeForTest() { return processHome; }
    void event(String name, JSONObject data) {
        Ui current = ui; if (current != null) current.event(name, data); for (Ui observer : observers) if (observer != current) observer.event(name, data);
    }
    static Intent taskNotificationIntent(Context context, String kind, String title, String message, String thread, String approval) {
        return new Intent(context, CodexNotificationReceiver.class).setAction(CodexNotificationReceiver.ACTION)
            .putExtra("kind", kind).putExtra("title", title).putExtra("message", message)
            .putExtra("threadId", thread == null ? "" : thread).putExtra("approvalId", approval == null ? "" : approval);
    }
    void taskNotification(String kind, String title, String message, String thread, String approval) {
        context.sendBroadcast(taskNotificationIntent(context, kind, title, message, thread, approval));
    }
    private JSONObject snapshot() {
        turns.flush();
        JSONObject view = obj("ready", ready, "version", version, "platform", platform, "busy", busy, "status", t(status), "account", account, "sessionStorage", sessionStore.status(),
            "authState", authState, "authError", t(authError),
            "accounts", accountProfiles.list(), "rateLimits", rateLimits, "models", models, "workspace", documents.workspace(),
            "threadId", threadId, "turnId", turnId, "live", obj("key", liveKey, "threadId", liveLocal,
                "model", liveConfiguredModel, "reroutedModel", liveReroutedModel), "proBusy", (pendingConsultation != null && pendingConsultation.localThread.equals(threadId)) || (active != null && active.optJSONObject("proOperation") != null),
            "fastMode", active != null && active.optBoolean("fastMode"),
            "agents", connections.snapshot(), "agentProviders", uiJsonCopy(agentProviders), "localModels", providerSettings.localProfiles(),
            "pendingDeletionCount", pendingDeletionCount(), "linux", linux.status(),
            "phone", PhoneUseService.status(context), "phoneToolsAvailable", active == null || active.optInt("phoneToolsVersion") >= 1,
            "fullTeamAccess", fullTeamAccess, "approvalMode", approvalMode, "permissions", obj("allFilesAccess", (Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager() : context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED)),
            "cwd", projectDirectory().getAbsolutePath(), "terminal", terminal.snapshot());
        chats.addTo(view);
        return view;
    }
    private static Object uiJsonCopy(Object value) {
        try {
            if (value instanceof JSONObject) return new JSONObject(value.toString());
            if (value instanceof JSONArray) return new JSONArray(value.toString());
        } catch (Exception ignored) { }
        return value;
    }
    void publish() {
        // A turn in the background briefly works with another project; the screen must not see it.
        if (borrowed > 0) { publishLater = true; return; }
        if (!suppressStatePublish) {
            // Staged logins/switches are private until their credential transaction commits.
            if (!loginInProgress && addAccountRestoreKey.isBlank()) usageWidgets.codex(accountProfiles.activeKey(), authState, rateLimits);
            long began = System.nanoTime();
            event("state", snapshot()); turns.published();
            publishCost = (System.nanoTime() - began) / 1_000_000;
        }
    }
    private int borrowed;
    private boolean publishLater, publishing, persisting;
    private long publishCost;
    /** Publishes once for everything that happens in the next moment. A big chat is sent less often than a small one. */
    void publishSoon() {
        if (publishing) return;
        publishing = true;
        timer.schedule(() -> later(() -> { publishing = false; publish(); }), Math.min(1000, 120 + 5 * publishCost), TimeUnit.MILLISECONDS);
    }
    /** Streaming only reaches the disk now and then; the end of a turn is always saved. */
    void persistSoon() {
        if (persisting) return;
        persisting = true;
        timer.schedule(() -> later(() -> { if (persisting) persist(); }), 10, TimeUnit.SECONDS);
    }
    /** A mistake in one piece of work is told, but does not end the app and with it every agent at work. */
    private void survive(Thread thread, Throwable failure) {
        Thread.UncaughtExceptionHandler end = Thread.getDefaultUncaughtExceptionHandler();
        if (!(failure instanceof Exception) && end != null) { end.uncaughtException(thread, failure); return; }
        failure.printStackTrace();
        event("error", obj("operation", "engine", "message", t("Something went wrong in the app. If an agent does not go on, stop it and try again.")));
        later(this::publish);
    }
    void later(Runnable work) { if (!io.isShutdown()) io.execute(work); }
    /** A JobService owns the execution window; quota refresh never sends a model prompt. */
    void refreshUsageWidget(String provider, Reply reply) {
        io.execute(() -> {
            if (provider.equals("codex")) {
                boolean temporary = !ready;
                try {
                    if (autoRestorePaused || loginInProgress || hasRunningTurns() || accountProfiles.hasPendingAddLogin()) {
                        reply.complete(obj(), null); return;
                    }
                    if (!accountProfiles.hasSavedLogin()) {
                        usageWidgets.codex("", "signed_out", obj());
                    } else if (temporary) start(false, false);
                    else readRateLimits();
                    if (temporary && (ui != null || !observers.isEmpty())) promoteWidgetRuntime();
                    publish(); reply.complete(obj(), null);
                } catch (Exception error) { reply.complete(null, error); }
                finally { if (temporary && ui == null && observers.isEmpty()) releaseWidgetRuntime(); }
            } else {
                try {
                    agentBridge().handle("agents.providers.check", obj("provider", provider), (result, error) -> {
                        io.execute(() -> {
                            if (error == null && result != null) { mergeAgentProviders(result.optJSONArray("providers")); publish(); }
                            reply.complete(result, error);
                        });
                    });
                } catch (Exception error) { reply.complete(null, error); }
            }
        });
    }
    /** Release only the transport started by a quota job, preserving phone consent and chats. */
    private void releaseWidgetRuntime() {
        if (widgetProcess == null || process != widgetProcess) return;
        Process previous = process; RpcClient connection = rpc;
        widgetProcess = null; process = null; rpc = null; ready = false;
        if (connection != null) connection.close();
        if (previous != null && previous.isAlive()) previous.destroy();
    }
    /** A visible consumer or ordinary start takes ownership of a widget-started transport once. */
    private void promoteWidgetRuntime() {
        if (widgetProcess == null || process != widgetProcess || !ready || !process.isAlive() || rpc == null || rpc.isClosed()) return;
        context.startForegroundService(new Intent(context, EngineService.class));
        widgetProcess = null;
        try { models = call("model/list", obj("limit", 100, "includeHidden", false)).optJSONArray("data"); }
        catch (Exception ignored) { models = new JSONArray(); }
        if (models == null) models = new JSONArray();
    }
    void persist() {
        persisting = false; turns.flush();
        try { persistSessions(sessions); }
        catch (IOException e) { error("sessions.save", obj("message", t("Could not save conversation history."))); }
    }
    /** Writes an already-staged session state. Mutating RPCs use this directly so they cannot report a durable success on I/O failure. */
    private void persistSessions(JSONArray value) throws IOException {
        try { sessionStore.save(value); }
        catch (IOException e) { throw new DiagnosticFailure.StorageFailure(t(sessionStore.recoveryRequired()
            ? "Chat history could not be loaded. The original is preserved. Restore it before continuing."
            : "Could not save conversation history."), e); }
    }
    private int pendingDeletionCount() {
        int count = 0;
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session != null && session.optBoolean("deletionPending")) count++;
        }
        return count;
    }
    /** Test-only state-store seam for durable-write failure coverage. */
    void setStateFileForTest(File file) { stateFile = file; sessionStore = new SessionStore(file); }
    /** Reconcile durable sessions with current bindings without changing chat identity or contents. */
    private void restoreSessionProjects() {
        boolean changed = false, generalized = false;
        String original = sessions.toString();
        JSONObject proJournal = null;
        try {
            String saved = context.getSharedPreferences("pro-web-operation", 0).getString("value", "");
            if (!saved.isBlank()) proJournal = new JSONObject(saved);
        } catch (Exception ignored) { }
        for (int i = 0; i < sessions.length(); i++) {
            try {
                JSONObject session = sessions.optJSONObject(i); if (session == null) continue;
                // Conversations belong to this app installation, not to the
                // credential currently used for the next Codex request.
                if (session.has("accountProfileKey")) { session.remove("accountProfileKey"); changed = true; }
                // Legacy records used the Codex server thread as the local UI id.
                // Preserve that local id for drafts while recording the remote id explicitly.
                if (!session.has("sessionVersion") && !session.optString("id").isBlank()) {
                    session.put("codexThreadId", session.optString("id")); session.put("sessionVersion", 2); changed = true;
                }
                if (session.optBoolean("deletionPending")) continue;
                if (!session.has("workspaceKey")) {
                    String key = documents.restoreProjectKey(session.optString("id"), "", session.optString("workspace"));
                    session.put("workspaceKey", key);
                    if (key.isBlank() && !session.optString("workspace").isBlank()) { session.put("workspace", ""); generalized = true; }
                    changed = true;
                } else if (!session.optString("workspaceKey").isBlank()) {
                    String key = documents.restoreProjectKey(session.optString("id"), session.optString("workspaceKey"), session.optString("workspace"));
                    if (!key.equals(session.optString("workspaceKey"))) {
                        session.put("workspaceKey", key);
                        if (key.isBlank()) session.put("workspace", "");
                        changed = true; generalized |= key.isBlank();
                    }
                } else if (!session.optString("workspace").isBlank()) {
                    session.put("workspace", ""); changed = true; generalized = true;
                }
                if (!session.has("messages") || session.optJSONArray("messages") == null) { session.put("messages", new JSONArray()); changed = true; }
                JSONArray restoredMessages = session.getJSONArray("messages");
                for (int m = 0; m < restoredMessages.length(); m++) {
                    JSONObject message = restoredMessages.optJSONObject(m);
                    if (message != null && "proConsultation".equals(message.optString("kind")) && "pending".equals(message.optString("status"))) {
                        message.put("status", "failed").put("text", t("The app closed before the Pro consultation result could be delivered to the original Codex task. It will not be resent automatically."));
                        changed = true;
                    }
                }
                JSONObject interruptedPro = session.optJSONObject("proOperation");
                if (interruptedPro != null) {
                    if (proJournal != null && session.optString("id").equals(proJournal.optString("threadId"))
                            && interruptedPro.optString("id").equals(proJournal.optString("operationId"))) {
                        String recoveredConversation = boundedRemoteId(proJournal.optString("chatConversationId"));
                        String recoveredProject = boundedProjectPath(proJournal.optString("chatProjectPath"));
                        if (!recoveredConversation.isBlank()) session.put("chatConversationId", recoveredConversation);
                        if (!recoveredProject.isBlank()) session.put("chatProjectPath", recoveredProject);
                        String effectiveProject = recoveredProject.isBlank() ? session.optString("chatProjectPath") : recoveredProject;
                        String recoveredPath = boundedConversationPath(proJournal.optString("chatConversationPath"), recoveredConversation, effectiveProject);
                        if (!recoveredPath.isBlank()) session.put("chatConversationPath", recoveredPath);
                    }
                    JSONObject message = messageIn(session, interruptedPro.optString("messageId"));
                    if (message != null && "sending".equals(message.optString("status"))) message.put("status", "uncertain")
                        .put("error", t("The app closed before it could verify delivery. Check the ChatGPT web conversation before resending."));
                    session.remove("proOperation"); changed = true;
                }
            } catch (Exception ignored) { }
        }
        if (changed) {
            try {
                if (generalized) backupSessionsBeforeGeneralMigration(original);
                persistSessions(sessions);
            } catch (IOException error) {
                try { sessions = new JSONArray(original); } catch (Exception ignored) { }
                throw new IllegalStateException(t("Could not save the conversation's workspace move."), error);
            }
        }
    }
    private void backupSessionsBeforeGeneralMigration(String original) throws IOException {
        File backup = new File(stateFile.getParentFile(), "sessions-before-general-workspace-v1.json");
        if (backup.exists()) return;
        File pending = new File(stateFile.getParentFile(), "sessions-before-general-workspace-v1.json.tmp");
        try {
            dev.mobilecodex.app.core.Utf8Files.write(pending.toPath(), original);
            try { Files.move(pending.toPath(), backup.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException ignored) { Files.move(pending.toPath(), backup.toPath()); }
        } catch (Exception error) {
            pending.delete(); throw new IOException(t("Could not save a backup of the conversation before moving it."), error);
        }
    }
    private void backupSessionsForProjectRemoval(String original) throws IOException {
        File backup = new File(stateFile.getParentFile(), "sessions-before-project-remove-" + UUID.randomUUID() + ".json");
        File pending = new File(backup.getPath() + ".tmp");
        try {
            dev.mobilecodex.app.core.Utf8Files.write(pending.toPath(), original);
            try { Files.move(pending.toPath(), backup.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException ignored) { Files.move(pending.toPath(), backup.toPath()); }
        } catch (Exception error) {
            pending.delete(); throw new IOException(t("Could not back up the conversation before unlinking the project."), error);
        }
    }
    private int moveSessionsToGeneral(JSONArray values, String workspaceKey) throws Exception {
        if (workspaceKey == null || workspaceKey.isBlank()) return 0;
        int moved = 0;
        for (int i = 0; i < values.length(); i++) {
            JSONObject session = values.optJSONObject(i);
            if (session == null || !workspaceKey.equals(session.optString("workspaceKey"))) continue;
            session.put("workspaceKey", "").put("workspace", ""); moved++;
        }
        return moved;
    }
    public void updatesChanged(JSONObject data) { event("updates.changed", data); }
    public boolean canInstallUpdate() { return liveRemote.isBlank() && (agentBridge == null || !agentBridge.busy()) && roomLeases.isEmpty() && turns.idle() && runningTurns.isEmpty() && !hasProOperations() && !VoiceInput.active() && !linux.status().optBoolean("busy") && !terminal.busy(); }
    public void voiceInputChanged() { event("voice.changed", obj()); }
    void liveAudioChanged(JSONObject state) { event("live.audio", state); }
    private JSONObject startLive(JSONObject args) throws Exception {
        ensureEngineIdle();
        String key = args.getString("key"), sdp = args.optString("sdp");
        boolean deviceSpeech = args.optBoolean("deviceSpeech");
        String language = args.optString("language", "auto");
        if (!Set.of("auto", "en").contains(language)) throw new IOException(t("This language setting is not supported."));
        String effectiveLanguage = language.equals("auto") ? AppLanguage.locale(context).getLanguage() : language;
        String replyLanguage = switch (effectiveLanguage) {
            case "en" -> " Respond in English unless the user asks to switch languages.";
            default -> "";
        };
        if (key.isBlank() || key.length() > 100 || (!deviceSpeech && (!sdp.startsWith("v=0") || sdp.length() > 100000)))
            throw new IOException(t("Invalid voice connection request."));
        if (deviceSpeech && !linux.voiceEnabled()) throw new IOException(t("Enable Linux Codex for Live first."));
        documents.requireWorkspaceAvailable(); startVoiceEngine();
        if (deviceSpeech && processRelease == null) throw new IOException(t("Enable Linux Codex for Live first."));
        if (account.length() == 0) throw new IOException(t("Sign in with your ChatGPT account."));
        String voice = "";
        if (!deviceSpeech) {
            JSONObject catalog = call("thread/realtime/listVoices", obj()).getJSONObject("voices");
            JSONArray voices = catalog.optJSONArray("v3");
            if (voices == null || voices.length() == 0) voices = catalog.getJSONArray("v1");
            voice = args.optString("voice", catalog.optString("defaultV1"));
            boolean found = false;
            for (int i = 0; i < voices.length(); i++) if (voice.equals(voices.optString(i))) found = true;
            if (!found) throw new IOException(t("This voice is not supported. Refresh the voice list."));
        }
        String model = resolvedModel(args.optString("model"));
        JSONObject config = obj();
        if (!args.optString("effort").isBlank()) config.put("model_reasoning_effort", args.getString("effort"));
        if (processRelease != null && "workspace-write".equals(permissionMode))
            config.put("sandbox_workspace_write", obj("writable_roots", array(), "network_access", false,
                "exclude_tmpdir_env_var", false, "exclude_slash_tmp", false));
        JSONObject params = threadStartParams(model);
        params.put("config", config);
        params.put("serviceTier", args.optBoolean("fastMode") ? fastServiceTier(model) : "default");
        String confirmedModel = "";
        String previousRemote = activeCodexThreadId();
        JSONObject resumed = previousRemote.isBlank() ? null : resumeLiveThread(previousRemote, params);
        if (resumed == null) {
            JSONObject started = call("thread/start", params);
            if (processRelease != null) confirmedModel = requireLinuxLiveSettings(started, model);
            String remote = started.getJSONObject("thread").getString("id");
            if (active == null) {
                threadId = "local-" + UUID.randomUUID();
                active = obj("id", threadId, "sessionVersion", 2, "title", t("Voice conversation"), "workspace", sessionWorkspaceName(),
                    "workspaceKey", documents.key(), "model", model, "messages", new JSONArray(), "imageHistoryVersion", 1, "phoneToolsVersion", 1);
                sessions.put(active);
            }
            active.put("codexThreadId", remote); serverThreadId = remote;
        } else {
            serverThreadId = previousRemote;
            restoreImageHistory(active);
            if (processRelease != null) confirmedModel = updateLinuxLiveSettings(model, args.optString("effort"), params.getString("serviceTier"), resumed);
        }
        active.put("model", model).put("fastMode", args.optBoolean("fastMode")); persist();
        liveRemote = activeCodexThreadId(); liveLocal = threadId; liveKey = key;
        liveConfiguredModel = confirmedModel;
        liveDeviceSpeech = deviceSpeech;
        if (deviceSpeech) {
            // Loaded thread/resume does not replace developer instructions. Scope this to the current input.
            liveDeviceInstructions = "For this reply only, the final answer is read aloud as written. Keep it concise unless the user asks otherwise. For a tool or device request, report the actual result or a concrete failure without guessing."
                + replyLanguage;
            publish();
            return obj("key", key, "threadId", threadId);
        }
        String instructions = "You are the voice interface for this Codex conversation. Delegate requested file and coding work to Codex. Existing permissions and approvals apply. Do not treat ordinary speech interruption as cancelling work.";
        boolean clientReadsResults = processRelease != null;
        if (clientReadsResults) instructions += " For any request requiring a tool or device information, delegate it to Codex. Do not guess results or announce success, refusal, or failure yourself. Wait for the client to supply the completed task result for you to read aloud. Read that result faithfully, including exact values.";
        if (language.equals("en")) instructions += " Speak English unless the user requests another language.";
        JSONObject request = obj("threadId", liveRemote, "version", "v3", "outputModality", "audio", "voice", voice,
            "transport", obj("type", "webrtc", "sdp", sdp), "clientManagedHandoffs", clientReadsResults,
            "includeStartupContext", true, "prompt", instructions, "realtimeSessionId", key);
        if (clientReadsResults) request.put("realtimeStartInstructions", "Your completed answer will be read aloud. For tool or device requests, base it on the actual completed tool result. If a check failed, state what failed without guessing the result. Keep the answer concise and preserve exact values.");
        try { call("thread/realtime/start", request); publish(); return obj("key", key, "threadId", threadId); }
        catch (Exception error) { stopLive(); throw error; }
    }
    /** A null result allows one fresh thread for an empty local chat whose rollout never materialized. */
    private JSONObject resumeLiveThread(String remote, JSONObject startParams) throws Exception {
        if (!active.optString("workspaceKey").equals(documents.key()))
            throw new IOException(t("Reconnect this conversation's original work folder."));
        JSONObject resumeParams = new JSONObject(startParams.toString());
        resumeParams.remove("dynamicTools");
        resumeParams.put("threadId", remote).put("excludeTurns", true);
        try {
            return call("thread/resume", resumeParams);
        } catch (Exception failure) {
            Throwable cause = unwrap(failure);
            if (!(cause instanceof DiagnosticFailure.RpcFailure rpcFailure) || !rpcFailure.hasCode(-32600)
                    || !("no rollout found for thread id " + remote).equals(rpcFailure.getMessage()))
                throw failure;
            // An absent rollout alone does not make a saved chat disposable.
            JSONArray messages = active.optJSONArray("messages");
            if (messages != null && messages.length() == 0
                    && !active.optBoolean("deletionPending") && !active.optBoolean("approvalPending")
                    && active.optString("turnDiff").isBlank() && !loginInProgress && stagedSwitchKey.isBlank()
                    && !accountProfiles.hasPendingAddLogin() && processHome.equals(codexHome.root()))
                return null;
            throw new IOException(t("Live could not reopen this conversation. Its history is still saved in the app. Start a new chat to use Live."), cause);
        }
    }
    private String linuxLiveSandboxType() {
        return switch (permissionMode) {
            case "read-only" -> "readOnly";
            case "danger-full-access" -> "dangerFullAccess";
            default -> "workspaceWrite";
        };
    }
    private JSONObject linuxLiveSandboxPolicy() {
        return switch (linuxLiveSandboxType()) {
            case "dangerFullAccess" -> obj("type", "dangerFullAccess");
            case "readOnly" -> obj("type", "readOnly", "networkAccess", false);
            default -> obj("type", "workspaceWrite", "networkAccess", false, "writableRoots", array(),
                "excludeTmpdirEnvVar", false, "excludeSlashTmp", false);
        };
    }
    private boolean matchesLinuxLiveSandbox(JSONObject policy) {
        if (policy == null || !linuxLiveSandboxType().equals(policy.optString("type"))) return false;
        if ("dangerFullAccess".equals(policy.optString("type"))) return true;
        if (!Boolean.FALSE.equals(policy.opt("networkAccess"))) return false;
        if (!"workspaceWrite".equals(policy.optString("type"))) return true;
        JSONArray roots = policy.optJSONArray("writableRoots");
        return roots != null && roots.length() == 0 && Boolean.FALSE.equals(policy.opt("excludeTmpdirEnvVar"))
            && Boolean.FALSE.equals(policy.opt("excludeSlashTmp"));
    }
    private String updateLinuxLiveSettings(String model, String effort, String serviceTier, JSONObject resumed) throws Exception {
        String remote = activeCodexThreadId();
        JSONObject settings = obj("threadId", remote, "approvalPolicy", approvalPolicy(),
            "approvalsReviewer", approvalsReviewer(), "serviceTier", serviceTier);
        if (!model.isBlank()) settings.put("model", model);
        if (!effort.isBlank()) settings.put("effort", effort);
        if (!matchesLinuxLiveSandbox(resumed.optJSONObject("sandbox"))) settings.put("sandboxPolicy", linuxLiveSandboxPolicy());
        // A resume of a loaded thread can return its old model and policy.
        call("thread/settings/update", settings);
        return requireLinuxLiveSettings(call("thread/resume", obj("threadId", remote, "excludeTurns", true)), model);
    }
    private String requireLinuxLiveSettings(JSONObject effective, String requested) throws IOException {
        String model = effective.optString("model");
        if (model.isBlank() || (!requested.isBlank() && !requested.equals(model)))
            throw new IOException(t("Linux Live could not apply the selected model.") + " " + requested);
        String reviewer = effective.optString("approvalsReviewer");
        if ("guardian_subagent".equals(reviewer)) reviewer = "auto_review";
        if (!matchesLinuxLiveSandbox(effective.optJSONObject("sandbox"))
                || !approvalPolicy().equals(effective.optString("approvalPolicy")) || !approvalsReviewer().equals(reviewer)
                || !matchesLinuxLiveWorkspaceRoots(effective.optJSONArray("runtimeWorkspaceRoots")))
            throw new IOException(t("Linux Live could not apply the selected permissions. Check your settings and start a new voice chat."));
        return model;
    }
    private boolean matchesLinuxLiveWorkspaceRoots(JSONArray roots) throws IOException {
        if (!"workspace-write".equals(permissionMode) || roots == null) return true;
        File workspace = projectDirectory().getCanonicalFile();
        for (int i = 0; i < roots.length(); i++) {
            String root = roots.optString(i);
            if (root.isBlank() || !new File(root).isAbsolute() || !workspace.equals(new File(root).getCanonicalFile())) return false;
        }
        return true;
    }
    private void clearLive(String reason) {
        if (liveKey.isBlank()) return;
        String key = liveKey;
        liveRemote = ""; liveLocal = ""; liveKey = "";
        liveTaskTurn = ""; liveTaskAnswer = "";
        liveTaskCommands.clear();
        liveConfiguredModel = ""; liveReroutedModel = "";
        if (liveDeviceSpeech) serverThreadId = "";
        liveDeviceSpeech = false;
        liveDeviceInstructions = "";
        event("live.event", obj("key", key, "method", "thread/realtime/closed", "params", obj("reason", reason)));
    }
    private void speakLinuxLiveResult(String remote, String turn, String status, JSONObject failure) {
        if (turn.isBlank() || !turn.equals(liveTaskTurn) || !remote.equals(liveRemote)) return;
        String result = switch (status) {
            case "completed" -> liveTaskAnswer.isBlank() ? t("Codex finished without a result to read aloud.") : liveTaskAnswer;
            case "interrupted" -> t("The Codex turn was interrupted.");
            default -> failure == null ? t("The Codex task failed.") : failure.optString("message", t("The Codex task failed."));
        };
        liveTaskTurn = ""; liveTaskAnswer = "";
        if (liveDeviceSpeech) {
            event("live.event", obj("key", liveKey, "method", "deviceSpeech.result", "params", obj("text", result)));
            return;
        }
        try { call("thread/realtime/appendSpeech", obj("threadId", remote, "text", result), 5); }
        catch (Exception e) { error("live.result", obj("threadId", liveLocal, "message", unwrap(e).getMessage()), e); }
    }
    private void stopLive() {
        String remote = liveRemote;
        boolean deviceSpeech = liveDeviceSpeech;
        clearLive("requested");
        if (!remote.isBlank() && !deviceSpeech) try { call("thread/realtime/stop", obj("threadId", remote), 10); } catch (Exception ignored) { }
    }
    private void liveNotification(String method, JSONObject params) throws Exception {
        // An earlier Realtime session can still emit events for the thread while Android owns speech.
        boolean currentLive = !liveDeviceSpeech && !liveRemote.isBlank() && liveRemote.equals(params.optString("threadId"));
        if (currentLive) event("live.event", obj("key", liveKey, "method", method, "params", params));
        if (method.equals("thread/realtime/item/completed")) {
            // Canonical transcript tails may arrive after stop was acknowledged.
            JSONObject item = params.optJSONObject("item"), owner = sessionByCodexThreadId(params.optString("threadId"));
            if (item != null && owner != null && "transcriptSegment".equals(item.optString("type")) && !item.optString("text").isBlank()) {
                String id = "live-" + item.getString("id"), role = item.getString("role");
                JSONArray messages = owner.getJSONArray("messages");
                boolean exists = false;
                for (int i = 0; i < messages.length(); i++) if (id.equals(messages.getJSONObject(i).optString("id"))) exists = true;
                if (!exists && Set.of("user", "assistant").contains(role)) {
                    messages.put(obj("id", id, "role", role, "text", item.getString("text"), "kind", "liveTranscript", "createdAt", System.currentTimeMillis()));
                    persist(); publish();
                }
            }
        }
        if (currentLive && method.equals("thread/realtime/error")) stopLive();
        else if (currentLive && method.equals("thread/realtime/closed")) clearLive("closed");
    }
    public void phoneStateChanged() {
        io.execute(() -> {
            publish();
        });
    }

    // ---- Debug-build ADB task intake -------------------------------------------------------------
    private JSONObject delegationView() {
        return obj("supported", delegation != null, "enabled", delegationEnabled, "busy", delegatedTask != null,
            "root", delegation == null ? "" : delegation.root().getAbsolutePath(), "pollMs", DELEGATION_POLL_MS);
    }
    boolean isDelegationSupported() { return delegation != null; }
    void enrollSignedHostFromUi(dev.mobilecodex.app.core.hostproof.HostEnrollment host, Reply reply) {
        io.execute(() -> {
            try {
                if (delegation == null) throw new IllegalStateException("Debug host intake is unavailable.");
                requireDelegationUnlockedSurface();
                ensureEngineIdle();
                clearSignedHostChallenge();
                signedHostAuthorization = null;
                String enrollmentId = UUID.randomUUID().toString();
                boolean saved = context.getSharedPreferences("debug_host_enrollment", 0).edit()
                        .putString("key", host.canonicalKey()).putString("id", enrollmentId).commit();
                if (!saved) throw new IOException("Could not save host enrollment.");
                signedHostAuthorization = new dev.mobilecodex.app.core.hostproof.HostTaskAuthorization(
                        host.publicKey(), enrollmentId, java.time.Clock.systemUTC());
                delegationEnabled = true;
                scheduleDelegationPoll();
                publish();
                reply.complete(delegationView().put("enrolled", true).put("fingerprint", host.fingerprint()), null);
            } catch (Exception error) { reply.complete(null, error); }
        });
    }

    void revokeSignedHostFromUi(Reply reply) {
        io.execute(() -> {
            try {
                if (delegation == null) throw new IllegalStateException("Debug host intake is unavailable.");
                requireDelegationUnlockedSurface();
                revokeDelegation("host_revoked");
                if (!context.getSharedPreferences("debug_host_enrollment", 0).edit().clear().commit())
                    throw new IOException("Could not remove host enrollment.");
                publish();
                reply.complete(delegationView().put("enrolled", false), null);
            } catch (Exception error) { reply.complete(null, error); }
        });
    }
    /** Only the visible Activity's native consent dialog calls this; never the WebView bridge or a model tool. */
    void enableDelegationFromUi(Reply reply) {
        io.execute(() -> {
            try {
                if (delegation == null) throw new IOException(t("ADB task intake is only available in debug builds."));
                requireDelegationUnlockedSurface();
                var enrollment = context.getSharedPreferences("debug_host_enrollment", 0);
                String key = enrollment.getString("key", "");
                String id = enrollment.getString("id", "");
                if (key.isBlank() || id.isBlank())
                    throw new IOException(t("Pair a development host first."));
                {
                    var host = dev.mobilecodex.app.core.hostproof.HostEnrollment.parse(key);
                    signedHostAuthorization = new dev.mobilecodex.app.core.hostproof.HostTaskAuthorization(
                            host.publicKey(), id, java.time.Clock.systemUTC());
                    signedHostChallengeDeadline = 0;
                }
                delegationEnabled = true;
                scheduleDelegationPoll();
                publish(); reply.complete(delegationView(), null);
            } catch (Exception e) { reply.complete(null, e); }
        });
    }
    private void scheduleDelegationPoll() {
        if (delegationPoll == null) delegationPoll = timer.scheduleWithFixedDelay(
                () -> { if (!io.isShutdown()) io.execute(this::scanDelegation); },
                0, DELEGATION_POLL_MS, TimeUnit.MILLISECONDS);
    }

    /** Revoked by the user, by runtime stop/disconnect, and implicitly by process restart. */
    private void disableDelegation() {
        delegationEnabled = false;
        clearSignedHostChallenge();
        signedHostAuthorization = null;
        if (delegationPoll != null) { delegationPoll.cancel(false); delegationPoll = null; }
    }
    private void clearSignedHostChallenge() {
        if (signedHostAuthorization != null) signedHostAuthorization.revoke();
        signedHostChallengeDeadline = 0;
        if (delegation != null) {
            try { delegation.clearChallenge(); }
            catch (IOException ignored) { /* A stale file cannot authorize an in-memory challenge. */ }
        }
    }

    private void refreshSignedHostChallenge() throws IOException {
        if (signedHostAuthorization == null) return;
        requireDelegationUnlockedSurface();
        // A published challenge remains valid until its advertised deadline or consumption.
        if (signedHostChallengeDeadline > System.currentTimeMillis()) return;
        var challenge = signedHostAuthorization.issueChallenge();
        try {
            delegation.publishChallenge(challenge);
            signedHostChallengeDeadline = challenge.expiryMs();
        } catch (IOException error) {
            clearSignedHostChallenge();
            throw error;
        }
    }

    private void revokeDelegation(String code) {
        disableDelegation();
        DelegatedTask task = delegatedTask;
        if (task == null) return;
        JSONObject owner = session(task.local());
        String remote = owner == null ? "" : codexThreadId(owner);
        if (!remote.isBlank()) {
            try {
                call("turn/interrupt", obj("threadId", remote, "turnId", task.turn()), 10);
                // The exact terminal event, not this acknowledgement, establishes interruption.
                return;
            } catch (Exception ignored) { }
        }
        finishDelegatedTask("uncertain", code, "", task.turn());
    }
    private void requireDelegationUnlockedSurface() throws DelegationGate {
        if (ui == null) throw new DelegationGate("app_not_visible", t("ADB tasks are accepted only while the app screen is visible."));
        KeyguardManager lock = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        if ((lock != null && lock.isDeviceLocked()) || (power != null && !power.isInteractive()))
            throw new DelegationGate("device_locked", t("Unlock your device and turn on the screen yourself."));
    }
    /** Engine-queue scan: claim bounded inbox entries, dispatch at most one, receipt the rest. */
    private void scanDelegation() {
        if (delegation == null || (!delegationEnabled && signedHostAuthorization == null)) return;
        try { refreshSignedHostChallenge(); }
        catch (IOException unavailable) { clearSignedHostChallenge(); }
        List<java.nio.file.Path> pending;
        try { pending = delegation.pending(); } catch (IOException unreadable) { return; }
        for (java.nio.file.Path file : pending) {
            DelegationMailbox.Request request;
            try { request = delegation.claim(file); }
            catch (DelegationMailbox.Rejected receipted) { continue; }
            catch (IOException unreadable) { continue; }
            dispatchDelegated(request);
        }
    }
    /** The configured default for new chats, verified against the live catalog. Nothing is substituted. */
    private String delegationModel() throws DelegationGate {
        JSONObject defaults = providerSettings.preference("codex");
        String configured = defaults.optString("model");
        if (models.length() == 0) throw new DelegationGate("model_catalog_unavailable", t("The model list has not been loaded yet."));
        if (configured.isBlank()) throw new DelegationGate("model_unavailable", t("No default model is configured."));
        for (int i = 0; i < models.length(); i++) {
            JSONObject candidate = models.optJSONObject(i);
            if (candidate != null && (configured.equals(candidate.optString("model")) || configured.equals(candidate.optString("id")))) return configured;
        }
        throw new DelegationGate("model_unavailable", t("The configured default model is not in the current model list."));
    }
    private void dispatchDelegated(DelegationMailbox.Request request) {
        JSONObject receipt = delegation.receipt(request.id(), "rejected", "", "");
        DelegationMailbox.set(receipt, "createdAtMs", request.createdAtMs());
        try {
            var signed = request.signedMode();
            if (signed == null) throw new DelegationGate("host_proof_required", "");
            requireDelegationUnlockedSurface();
            if (delegatedTask != null) throw new DelegationGate("busy", t("The previous ADB task is still running."));
            if (sessionStore.recoveryRequired()) throw new DelegationGate("storage_recovery_required", t("Chat history cannot be saved until recovery. The original is preserved."));
            try { ensureEngineIdle(); } catch (IOException busy) { throw new DelegationGate("engine_busy", busy.getMessage()); }
            try { start(); } catch (Exception failure) { throw new DelegationGate("runtime_unavailable", unwrap(failure).getMessage()); }
            // Start can revoke enrollment during a runtime swap.
            requireDelegationUnlockedSurface();
            if (signedHostAuthorization == null) throw new DelegationGate("host_not_enrolled", "");
            try {
                signedHostAuthorization.authorize(signed.proof(), request.prompt());
                clearSignedHostChallenge();
            } catch (dev.mobilecodex.app.core.hostproof.ProofException invalid) {
                throw new DelegationGate("host_proof_rejected", "");
            }
            DelegatedTurnPolicy policy = DelegatedTurnPolicy.pairedHost(request.id(), "");
            String model = delegationModel();
            DelegationMailbox.set(receipt, "model", model);
            // A dedicated chat in the selected project, like chat.new; never a user's existing thread.
            clearActive();
            long acceptedAt = System.currentTimeMillis();
            sendDelegated(request.prompt(), model, providerSettings.preference("codex").optString("effort"), policy);
            String turn = runningTurns.getOrDefault(threadId, "");
            active.put("title", "[ADB] " + active.optString("title"));
            active.put("delegation", obj("id", request.id()));
            persist();
            DelegationMailbox.set(receipt, "threadId", threadId); DelegationMailbox.set(receipt, "acceptedAtMs", acceptedAt);
            if (turn.isBlank()) {
                // The runtime accepted the turn without a receipt we can correlate: never resubmit.
                DelegationMailbox.set(receipt, "status", "uncertain"); DelegationMailbox.set(receipt, "code", "turn_receipt_missing");
                delegation.publish(receipt); publish(); return;
            }
            DelegationMailbox.set(receipt, "turnId", turn); DelegationMailbox.set(receipt, "status", "running");
            delegatedPolicy = DelegatedTurnPolicy.pairedHost(threadId, turn);
            delegatedTask = new DelegatedTask(request.id(), threadId, turn, model, request.createdAtMs(), acceptedAt);
            delegation.publish(receipt); publish();
        } catch (Exception failure) {
            if (delegatedTask == null && request.signedMode() != null) serverThreadId = "";
            Throwable cause = unwrap(failure);
            boolean ambiguous = cause instanceof TimeoutException;
            String code = cause instanceof DelegationGate gate ? gate.code : ambiguous ? "dispatch_timeout" : "dispatch_failed";
            DelegationMailbox.set(receipt, "status", ambiguous ? "uncertain" : "rejected");
            DelegationMailbox.set(receipt, "code", code);
            DelegationMailbox.set(receipt, "reason", "");
            try { delegation.publish(receipt); } catch (IOException ignored) { /* The work file remains; restart reconciliation reports it. */ }
            publish();
        }
    }
    /** Starts the chat of a delegated task. The policy limits this one turn, and the server has to confirm it. */
    private void sendDelegated(String text, String model, String effort, DelegatedTurnPolicy policy) throws Exception {
        if (!liveRemote.isBlank()) throw new IOException(t("Send your message from the voice screen or end the voice conversation."));
        documents.requireWorkspaceAvailable();
        if (text.isBlank()) throw new IOException(t("Add a message or attachment."));
        if (text.length() > 50000) throw new IOException(t("Messages can contain up to 50,000 characters."));
        if (account.length() == 0) throw new IOException(t("Sign in with your ChatGPT account."));
        String actualModel = resolvedModel(model), approval = policy.approvalPolicy(approvalPolicy());
        JSONObject thread = call("thread/start", threadStartParams(actualModel, policy)).getJSONObject("thread");
        DelegatedTurnPolicy.verifyServerResponse(thread, approval, permissionMode);
        String remote = thread.getString("id"), local = "local-" + UUID.randomUUID();
        busy = true; status = t("Working"); publish();
        try {
            JSONObject params = obj("threadId", remote, "input", array(obj("type", "text", "text", text, "text_elements", new JSONArray())),
                "cwd", projectDirectory().getAbsolutePath(), "approvalPolicy", approval, "approvalsReviewer", approvalsReviewer());
            if (!actualModel.isEmpty()) params.put("model", actualModel);
            if (!effort.isEmpty()) params.put("effort", effort);
            JSONObject turn = call("turn/start", params).optJSONObject("turn");
            JSONObject question = obj("role", "user", "text", text, "id", UUID.randomUUID().toString(), "createdAt", System.currentTimeMillis());
            active = obj("id", local, "sessionVersion", 2, "codexThreadId", remote, "title", titleFor(text, null), "workspace", sessionWorkspaceName(),
                "workspaceKey", documents.key(), "model", actualModel, "effort", effort, "messages", array(question), "signedHostTask", true,
                "imageHistoryVersion", 1, "phoneToolsVersion", 1, "consultToolsVersion", 1);
            threadId = local; serverThreadId = remote; sessions.put(active);
            if (turn != null && !turn.optString("id").isBlank()) runningTurns.put(local, turn.optString("id"));
            syncCurrentTurn(); persist(); publish();
        } catch (Exception e) { syncCurrentTurn(); status = t("Request failed"); publish(); throw e; }
    }
    /** Exactly one terminal receipt per accepted id, written on the engine queue. */
    private void finishDelegatedTask(String status, String code, String reason, String turn) {
        DelegatedTask task = delegatedTask;
        if (task == null || delegation == null) return;
        delegatedTask = null;
        // A regular follow-up must restore the normal app-server approval settings.
        if (delegatedPolicy != null) serverThreadId = "";
        delegatedPolicy = null;
        JSONObject receipt = delegation.receipt(task.id(), status, code, reason);
        DelegationMailbox.set(receipt, "threadId", task.local()); DelegationMailbox.set(receipt, "turnId", turn == null || turn.isBlank() ? task.turn() : turn);
        DelegationMailbox.set(receipt, "model", task.model()); DelegationMailbox.set(receipt, "createdAtMs", task.createdAtMs());
        DelegationMailbox.set(receipt, "acceptedAtMs", task.acceptedAtMs()); DelegationMailbox.set(receipt, "finishedAtMs", System.currentTimeMillis());
        try { delegation.publish(receipt); } catch (IOException ignored) { /* Restart reconciliation marks the surviving work file uncertain. */ }
    }
    /** A request to the runner of Claude and Gemini that keeps the app alive until it is answered. */
    private void bridgeRequest(String action, JSONObject args, Reply reply) {
        agentRequests.incrementAndGet();
        try {
            context.startForegroundService(new Intent(context, EngineService.class));
            agentRequest(action, args, (result, error) -> {
                try {
                    if (error == null && result != null && action.equals("agents.providers.check")) {
                        JSONArray providers = result.optJSONArray("providers");
                        io.execute(() -> { mergeAgentProviders(providers); publish(); });
                    }
                    reply.complete(result, error);
                } finally {
                    agentRequests.decrementAndGet();
                    reconcileService();
                }
            });
        } catch (Exception e) { agentRequests.decrementAndGet(); reconcileService(); reply.complete(null, e); }
    }
    public void handle(String action, JSONObject args, Reply reply) {
        // The terminal owns its bounded writer and stop deadline. These controls
        // must also respond while the Codex queue is waiting on an RPC.
        if (Set.of("terminal.input", "terminal.stop", "terminal.state").contains(action)) {
            try {
                JSONObject result;
                if (action.equals("terminal.input")) result = terminal.input(args.getString("id"), args.getString("text"));
                else { if (action.equals("terminal.stop")) terminal.stop(args.getString("id")); result = terminal.snapshot(); }
                reply.complete(result, null);
            } catch (Exception error) { reply.complete(null, unwrap(error)); }
            return;
        }
        if (action.startsWith("agents.")) {
            // Native run/stop/setup RPCs are internal; the WebView only requests the catalog.
            if(!Set.of("agents.providers","agents.providers.check","agents.local.models").contains(action)){
                reply.complete(null,new IOException(t("This agent request is not supported.")));return;
            }
            if(action.equals("agents.local.models"))try{ProviderSettings.localBase(args.optString("baseUrl"));}
            catch(Exception error){reply.complete(null,error);return;}
            bridgeRequest(action, args, reply);
            return;
        }
        if (action.startsWith("chat.pro.")) {
            reply.complete(null, new IOException(t("This feature has been removed."))); return;
        }
        // Never queue consent revocation behind a slow engine/tool operation.
        if (Set.of("phone.stop", "chat.stop", "runtime.stop", "auth.logout").contains(action)) PhoneUseService.stopControl();
        // Installation cancellation must not queue behind a long Codex RPC.
        if (action.equals("linux.cancel")) { linux.cancel(); reply.complete(linux.status(), null); return; }
        io.execute(() -> {
            Object previousOperation = diagnosticOperation;
            diagnosticOperation = new Object();
            try {
                if (sessionStore.recoveryRequired() && action.startsWith("chat.") && !action.equals("chat.stop"))
                    throw new DiagnosticFailure.StorageFailure(t("Chat history cannot be saved until recovery. The original is preserved."), null);
                if (Set.of("changes.restore", "recovery.restore").contains(action) && !roomLeases.isEmpty())
                    throw new IOException(t("Stop the agents' work before you change files."));
                if (chats.handle(action, args, reply)) return;
                switch (action) {
                    case "ensemble.files","ensemble.preview" -> {
                        requireScope(args);requireChatScope(args);
                        Artifacts browser=new Artifacts(context,documents);
                        reply.complete(action.equals("ensemble.files")?browser.browse(args.optString("query")):browser.preview(args),null);
                    }
                    case "sessions.storage" -> reply.complete(sessionStore.status(), null);
                    case "sessions.recover" -> {
                        ensureRuntimeSettingsIdle();
                        if (!args.optBoolean("acceptOlderSnapshot")) throw new IOException(t("Confirm restoring the older history."));
                        sessions = sessionStore.recover(args.getString("sha256"));
                        active = null; threadId = ""; serverThreadId = "";
                        restoreSessionProjects(); publish(); reply.complete(sessionStore.status(), null);
                    }
                    case "live.voices" -> { startVoiceEngine(); reply.complete(call("thread/realtime/listVoices", obj()), null); }
                    case "live.start" -> { requireChatScope(args); reply.complete(startLive(args), null); }
                    case "live.stop" -> { if (args.optString("key").equals(liveKey)) stopLive(); reply.complete(obj("ok", true), null); }
                    case "live.text" -> {
                        if (liveRemote.isBlank() || !args.optString("key").equals(liveKey)) throw new IOException(t("The voice connection has ended."));
                        String text = args.optString("text").trim();
                        if (text.isEmpty() || text.length() > 50000) throw new IOException(t("Messages can contain up to 50,000 characters."));
                        JSONObject result;
                        if (liveDeviceSpeech) {
                            if (runningTurns.containsKey(liveLocal)) throw new IOException(t("Wait until the current Codex task finishes before speaking again."));
                            result = call("turn/start", obj("threadId", liveRemote, "model", liveConfiguredModel,
                                "input", array(obj("type", "text", "text", text),
                                    obj("type", "text", "text", liveDeviceInstructions))));
                            String started = result.getJSONObject("turn").getString("id");
                            runningTurns.put(liveLocal, started);
                            syncCurrentTurn();
                        } else result = call("thread/realtime/appendText", obj("threadId", liveRemote, "role", "user", "text", text));
                        JSONObject owner = session(liveLocal);
                        if (owner != null) { owner.getJSONArray("messages").put(obj("id", UUID.randomUUID().toString(), "role", "user", "kind", "liveText", "text", text, "createdAt", System.currentTimeMillis())); persist(); publish(); }
                        reply.complete(result, null);
                    }
                    case "state" -> reply.complete(snapshot(), null);
                    case "phone.stop" -> { publish(); reply.complete(snapshot(), null); }
                    case "delegation.status" -> reply.complete(delegationView(), null);
                    case "delegation.disable" -> { revokeDelegation("operator_disabled"); publish(); reply.complete(delegationView(), null); }
                    case "delegation.scan" -> { scanDelegation(); reply.complete(delegationView(), null); }
                    case "runtime.start" -> { autoRestorePaused = false; start(); event("diagnostics.cleared", obj("operation", "start")); reply.complete(snapshot(), null); }
                    case "auth.refresh" -> { refreshAccount(); reply.complete(snapshot(), null); }
                    case "models.refresh" -> {
                        start();
                        JSONArray latest = call("model/list", obj("limit", 100, "includeHidden", false), 10).optJSONArray("data");
                        if (latest == null) throw new IOException(t("Invalid model list response."));
                        models = latest; publish(); reply.complete(obj("models", models), null);
                    }
                    case "devtools.check" -> { JSONObject result = devTools.check(codexHome.root(), runtimeAliases()); publish(); reply.complete(result, null); }
                    case "linux.status" -> reply.complete(linux.status(), null);
                    case "linux.repairAgents" -> {
                        ensureRuntimeSettingsIdle();
                        if(loginInProgress||agentRequests.get()>0)throw new IOException("Wait for account checks to finish.");
                        context.startForegroundService(new Intent(context,EngineService.class));
                        try{
                            linux.repairAgents(codexHome.root(),runtimeAliases());
                            if(agentBridge!=null){agentBridge.close();agentBridge=null;}
                            agentProviders=new JSONArray();
                            publish();reply.complete(linux.status(),null);
                        }catch(Exception e){stopServiceIfIdle();throw e;}
                    }
                    case "linux.install" -> {
                        context.startForegroundService(new Intent(context, EngineService.class));
                        try { linux.install(codexHome.root(), runtimeAliases()); reply.complete(linux.status(), null); }
                        catch (Exception error) { stopServiceIfIdle(); throw error; }
                    }
                    case "linux.enable" -> {
                        ensureRuntimeSettingsIdle();
                        if (loginInProgress) throw new IOException(t("Finish signing in and try again."));
                        linux.setEnabled(args.getBoolean("enabled"));
                        if (!args.getBoolean("enabled") && processRelease != null) stopCodex();
                        linuxCodex.check();
                        // Re-read developer instructions on the next turn, including restored chats.
                        serverThreadId = ""; publish(); reply.complete(linux.status(), null);
                    }
                    case "linux.voice" -> {
                        ensureRuntimeSettingsIdle();
                        if (loginInProgress) throw new IOException(t("Finish signing in and try again."));
                        linux.setVoiceEnabled(args.getBoolean("enabled"));
                        linuxCodex.check();
                        publish(); reply.complete(linux.status(), null);
                    }
                    case "linux.remove" -> {
                        ensureRuntimeSettingsIdle();
                        if (loginInProgress) throw new IOException(t("Finish signing in and try again."));
                        if (processRelease != null) stopCodex();
                        linux.remove(); serverThreadId = "";
                        publish(); reply.complete(linux.status(), null);
                    }
                    case "runtime.stop" -> { autoRestorePaused = true; linux.cancel(); stopNow(); reply.complete(snapshot(), null); }
                    case "auth.login" -> reply.complete(beginLogin(false), null);
                    case "auth.add" -> reply.complete(beginLogin(true), null);
                    case "auth.cancel" -> reply.complete(cancelLogin(args), null);
                    case "connect.start", "connect.open", "connect.code", "connect.cancel", "connect.signOut", "agent.set" -> connections.handle(action, args, reply);
                    case "auth.switch", "connect.switch" -> { switchAccount(args.getString("key")); reply.complete(snapshot(), null); }
                    case "auth.remove", "connect.remove" -> { accountProfiles.delete(args.getString("key")); publish(); reply.complete(snapshot(), null); }
                    case "auth.logout" -> { logout(); reply.complete(obj("ok", true), null); }
                    case "team.access.set" -> {
                        ensureEngineIdle();
                        boolean enabled = args.getBoolean("enabled");
                        context.getSharedPreferences("settings",0).edit().putBoolean("fullTeamAccess",enabled).apply();
                        loadTeamAccess();
                        // Rebind the Codex sandbox before the next turn, even if currently offline.
                        serverThreadId = "";
                        publish(); reply.complete(snapshot(),null);
                    }
                    case "permissions.set" -> {
                        ensureEngineIdle();
                        String mode = args.getString("mode");
                        if (!Set.of("read-only", "workspace-write", "danger-full-access").contains(mode)) throw new IOException(t("Invalid permission mode."));
                        if(fullTeamAccess)throw new IOException("Turn off Full tool access in the chat menu first.");
                        permissionMode = mode;
                        context.getSharedPreferences("settings", 0).edit().putString("permissions", mode).apply();
                        if (active != null && ready) resumeRemote(true);
                        publish(); reply.complete(obj("ok", true), null);
                    }
                    case "approvals.set" -> {
                        ensureEngineIdle(); String mode = args.getString("mode");
                        if (!Set.of("ask", "auto-review", "allow-all").contains(mode)) throw new IOException(t("Invalid approval handling mode."));
                        if(fullTeamAccess)throw new IOException("Turn off Full tool access in the chat menu first.");
                        approvalMode = mode; context.getSharedPreferences("settings", 0).edit().putString("approvalMode", mode).apply();
                        if (active != null && ready) resumeRemote(true);
                        publish(); reply.complete(obj("ok", true), null);
                    }
                    case "config.read" -> { File config = new File(codexHome.root(), "config.toml"); reply.complete(obj("content", config.exists() ? dev.mobilecodex.app.core.Utf8Files.read(config.toPath()) : ""), null); }
                    case "config.save" -> {
                        ensureEngineIdle(); dev.mobilecodex.app.core.Utf8Files.write(new File(codexHome.root(), "config.toml").toPath(), args.getString("content"));
                        stopCodex(); reply.complete(obj("ok", true), null);
                    }
                    case "settings.provider.save" -> { ensureEngineIdle(); providerSettings.saveDefault(args); publish(); reply.complete(snapshot(),null); }
                    case "settings.local.add" -> { ensureEngineIdle(); providerSettings.addLocal(args); publish(); reply.complete(snapshot(),null); }
                    case "settings.local.remove" -> { ensureEngineIdle(); providerSettings.removeLocal(args.getString("key")); publish(); reply.complete(snapshot(),null); }
                    case "settings.widgets.set" -> { ensureEngineIdle(); providerSettings.setWidgets(args.getBoolean("enabled")); serverThreadId=""; publish(); reply.complete(snapshot(),null); }
                    case "instructions.provider.read" -> {
                        if(!linux.status().optBoolean("installed"))throw new IOException(t("Install the Linux environment first."));
                        reply.complete(providerInstructions.read(args.getString("provider")),null);
                    }
                    case "instructions.provider.save" -> {
                        ensureRuntimeSettingsIdle();
                        if(agentRequests.get()>0||!linux.status().optBoolean("installed"))throw new IOException(t("Check Linux and agent status first."));
                        JSONObject saved=providerInstructions.save(args.getString("provider"),args.getString("content"),args.getString("revision"));
                        if(agentBridge!=null)agentBridge.close();
                        reply.complete(saved,null);
                    }
                    case "instructions.read" -> reply.complete(instructions.read(), null);
                    case "instructions.save" -> {
                        ensureEngineIdle(); JSONObject saved = instructions.save(args.getString("content"));
                        // AGENTS files are read when Codex starts a new execution; force that boundary after a successful write.
                        stopCodex(); reply.complete(saved, null);
                    }
                    case "rpc" -> {
                        start();
                        String method = args.getString("method");
                        JSONObject rpcParams = args.optJSONObject("params") == null ? new JSONObject() : new JSONObject(args.getJSONObject("params").toString());
                        if (rpcParams.has("threadId")) {
                            JSONObject local = session(rpcParams.optString("threadId"));
                            String remote = codexThreadId(local);
                            if (remote.isBlank()) rpcParams.remove("threadId"); else rpcParams.put("threadId", remote);
                        }
                        JSONObject result = call(method, rpcParams);
                        // Usage reads and reset-credit redemption may rotate an
                        // expired access/refresh token inside app-server.auth.
                        // Keep the profile copy in sync before the next
                        // account switch or process restart can restore the
                        // pre-rotation token.
                        if ((method.equals("account/rateLimits/read") || method.equals("account/rateLimitResetCredit/consume")) && account.length() > 0) {
                            accountProfiles.saveCurrentSnapshot(account);
                            if (method.equals("account/rateLimits/read")) {
                                rateLimits = result == null ? new JSONObject() : result;
                                codexQuotaObservedAt = System.currentTimeMillis(); publish();
                            }
                        }
                        reply.complete(result, null);
                    }
                    case "terminal.run" -> reply.complete(runTerminal(args.getString("command")), null);
                    case "files.list" -> { requireFileScope(args); reply.complete(documents.list(args.optString("path", "")), null); }
                    case "files.search" -> { requireFileScope(args); reply.complete(documents.search(args.getString("query")), null); }
                    case "files.read" -> { requireFileScope(args); reply.complete(documents.read(args.getString("path")), null); }
                    case "files.resolveLink" -> {
                        if(!args.has("expectedThreadId")||!args.has("workspaceKey"))throw new IOException(t("The conversation changed. Send again in the current conversation."));
                        requireChatScope(args); reply.complete(documents.localLink(args.getString("path")),null);
                    }
                    case "files.mention" -> { requireFileScope(args); reply.complete(documents.mention(args.getString("path"), attachments), null); }
                    case "outputs.prepare" -> {
                        requireScope(args);
                        if(!args.has("expectedThreadId"))throw new IOException("Missing conversation.");
                        requireChatScope(args);
                        reply.complete(new GeneratedFiles(context,documents).prepare(GeneratedFiles.path(args.getString("path")),attachments),null);
                    }
                    case "images.read" -> { requireChatScope(args); reply.complete(readImage(args.getString("path")), null); }
                    case "recovery.list" -> reply.complete(obj("entries", documents.recoveryList()), null);
                    case "recovery.preview" -> { requireScope(args); reply.complete(documents.previewRecovery(args.getString("id")), null); }
                    case "recovery.restore" -> { ensureEngineIdle(); requireScope(args); JSONObject restore = documents.recoveryMutation(args.getString("id")); reply.complete(mutate(restore.getString("operation"), restore.getJSONObject("arguments")), null); }
                    case "changes.list" -> { requireScope(args); reply.complete(changes.list(reviewDirectory()), null); }
                    case "changes.history" -> { requireScope(args); reply.complete(obj("entries", changes.history(reviewDirectory())), null); }
                    case "changes.preview" -> { requireScope(args); reply.complete(changes.preview(reviewDirectory(), args.getString("path")), null); }
                    case "changes.backupPreview" -> { requireScope(args); reply.complete(changes.previewBackup(reviewDirectory(), args.getString("id")), null); }
                    case "changes.hunks" -> { requireScope(args); reply.complete(changes.hunks(reviewDirectory(),args.getString("path"),args.optString("kind","unstaged")),null); }
                    case "changes.hunk.apply" -> {
                        ensureEngineIdle(); requireScope(args);
                        if(permissionMode.equals("read-only"))throw new IOException(t("Git mutations are disabled in read-only mode."));
                        if(terminal.busy())throw new IOException(t("Stop the running terminal command first."));
                        JSONObject result=changes.applyHunk(reviewDirectory(),args.getString("token"),args.getString("action"));
                        event("files.changed",result); reply.complete(result,null);
                    }
                    case "changes.restore" -> {
                        ensureEngineIdle(); requireScope(args);
                        if (permissionMode.equals("read-only")) throw new IOException(t("Cannot restore in read-only mode."));
                        if (terminal.busy()) throw new IOException(t("Stop the running terminal command first."));
                        JSONObject result = changes.restore(reviewDirectory(), args.getString("token")); event("files.changed", result); reply.complete(result, null);
                    }
                    case "projects.select" -> { documents.selectProject(args.optString("key", "")); clearActive(); publish(); reply.complete(snapshot(), null); }
                    case "projects.remove" -> reply.complete(removeProject(args.getString("key")), null);
                    case "projects.rename" -> { JSONObject renamed = documents.renameProject(args.getString("key"), args.getString("name")); publish(); reply.complete(renamed, null); }
                    case "projects.export" -> reply.complete(documents.exportProject(args.getString("key")), null);
                    case "projects.import.preview" -> reply.complete(documents.previewProjects(args.getString("content")), null);
                    case "projects.import.apply" -> { ensureEngineIdle(); JSONObject imported = documents.importProjects(args.getString("content"), args.getString("token")); publish(); reply.complete(imported, null); }
                    case "projects.create" -> { ensureEngineIdle(); JSONObject created = documents.createProject(args.getString("name")); clearActive(); publish(); reply.complete(created, null); }
                    case "projects.worktree.create" -> reply.complete(createProjectWorktree(args),null);
                    case "projects.merge" -> { ensureEngineIdle(); JSONObject merged = documents.mergeProjects(args.getString("sourceKey"), args.getString("targetKey")); publish(); reply.complete(merged, null); }
                    case "projects.prefer" -> { ensureEngineIdle(); JSONObject result = documents.preferProject(args.getString("key")); publish(); reply.complete(result, null); }
                    case "documents.projects" -> reply.complete(obj("projects", documents.projects()), null);
                    case "chat.pro.prepare" -> reply.complete(preparePro(args), null);
                    case "chat.pro.complete" -> reply.complete(completePro(args), null);
                    case "chat.pro.fail" -> reply.complete(failPro(args), null);
                    case "chat.pro.consult.complete" -> reply.complete(completeConsultation(args), null);
                    case "chat.rename" -> { renameSession(args.getString("id"), args.getString("title")); publish(); reply.complete(obj("ok", true), null); }
                    case "chat.fork" -> { forkChat(args.getString("id"),args.optString("messageId")); reply.complete(obj("ok",true,"id",threadId),null); }
                    case "chat.delete" -> {
                        boolean deletionPending = deleteSession(args.getString("id"), args.optJSONArray("keep"));
                        publish();
                        reply.complete(obj("ok", true, "deletionPending", deletionPending), null);
                    }
                    default -> throw new IOException(t("Unsupported request: ") + action);
                }
            } catch (Throwable e) {
                publishDiagnostic(DiagnosticFailure.snapshot(e, diagnosticOperation), action);
                reply.complete(null, unwrap(e));
            } finally {
                diagnosticOperation = previousOperation;
            }
        });
    }
    static Throwable unwrap(Throwable e) {
        while ((e instanceof ExecutionException || e instanceof CompletionException) && e.getCause() != null) e = e.getCause();
        return e;
    }
    /** Forgets the project. Its folder stays, and its chats move to those without a project. */
    JSONObject removeProject(String key) throws Exception {
        ensureProjectIdle(key);
        boolean activeProjectRemoved = active != null && key.equals(active.optString("workspaceKey"));
        JSONArray replacement = new JSONArray(sessions.toString()); int moved = moveSessionsToGeneral(replacement, key);
        if (moved > 0) backupSessionsForProjectRemoval(sessions.toString());
        JSONObject removed = documents.removeProject(key);
        if (moved > 0) {
            try { persistSessions(replacement); }
            catch (IOException error) {
                // The durable project tombstone is itself the recovery journal:
                // startup will idempotently generalize the still-intact sessions file.
                replaceSessions(replacement); if (activeProjectRemoved) serverThreadId = ""; syncCurrentTurn(); publish();
                throw new IOException(t("The project link was removed, but conversation history could not finish saving. Conversations are preserved and migration to General chat will retry when the app restarts."), error);
            }
            replaceSessions(replacement); if (activeProjectRemoved) serverThreadId = ""; syncCurrentTurn();
        }
        publish();
        removed.put("movedChats", moved).put("workspace", documents.workspace());
        return removed;
    }
    /** Runs folder binding on the engine queue and rechecks all background work. */
    JSONObject selectProjectFolder(Uri uri, String projectKey) throws Exception {
        ensureEngineIdle();
        JSONObject workspace = documents.select(uri, projectKey);
        clearActive(); publish();
        return workspace;
    }
    /** Opens the folder the user picked. A project whose folder was lost is connected again when a folder of the same name comes back. */
    JSONObject openFolder(Uri uri) throws Exception {
        String name = documents.folderName(uri), lost = ""; JSONArray known = documents.projects();
        for (int i = 0; i < known.length(); i++) if (!known.optJSONObject(i).optBoolean("available") && name.equals(known.optJSONObject(i).optString("name"))) lost = known.optJSONObject(i).optString("key");
        if (!lost.isEmpty()) ensureProjectIdle(lost);
        documents.select(uri, lost); clearActive(); publish(); rewind.prepare(documents.key());
        return chats.opened();
    }
    void syncCurrentTurn() {
        turnId = threadId.isBlank() ? "" : runningTurns.getOrDefault(threadId, "");
        busy = !turnId.isBlank() || !threadId.isBlank() && turns.busy(threadId);
        status = busy ? t("Working") : ready ? t("Connected") : status;
    }
    void clearActive() { stopLive(); active = null; threadId = ""; turnId = ""; serverThreadId = ""; busy = false; if (ready) status = t("Connected"); }
    private boolean hasRunningTurns() { return !runningTurns.isEmpty(); }
    private boolean hasProOperations() {
        if (pendingConsultation != null) return true;
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session != null && session.optJSONObject("proOperation") != null) return true;
        }
        return false;
    }
    private void ensureSessionIdle(String id) throws IOException {
        if (!liveLocal.isBlank() && liveLocal.equals(id)) throw new IOException(t("End the voice conversation first."));
        JSONObject target = session(id);
        if (runningTurns.containsKey(id) || turns.busy(id))
            throw new IOException(t("Stop the current task in this conversation first."));
        if (target != null && target.optJSONObject("proOperation") != null)
            throw new IOException(t("Stop the conversation waiting for GPT-6-Pro before continuing."));
        if (pendingConsultation != null && pendingConsultation.localThread.equals(id))
            throw new IOException(t("Stop the conversation waiting for a Pro consultation before continuing."));
    }
    private void ensureProjectIdle(String key) throws IOException {
        if(turns.working(key))throw new IOException(t("Stop the agent answering in this project first."));
        if(roomLeases.values().stream().anyMatch(lease->key.equals(lease.optString("projectKey"))))throw new IOException(t("Stop the agent answering in this project first."));
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject target = sessions.optJSONObject(i);
            if (target != null && key.equals(target.optString("workspaceKey"))) ensureSessionIdle(target.optString("id"));
        }
    }
    private void ensureEngineIdle() throws IOException {
        if (!liveRemote.isBlank()) throw new DiagnosticFailure.EngineBusy(t("End the voice conversation first."));
        if (!roomLeases.isEmpty()) throw new DiagnosticFailure.EngineBusy(t("Stop the current task first."));
        if (!turns.idle() || hasRunningTurns() || hasProOperations()) throw new DiagnosticFailure.EngineBusy(t("Stop the current task first."));
    }
    private void ensureRuntimeSettingsIdle() throws IOException {
        ensureEngineIdle();
        if(agentBridge!=null&&agentBridge.busy())throw new IOException(t("Finish the agent installation, sign-in, or disconnect first."));
        if (terminal.busy()) throw new IOException(t("Finish the terminal command before changing Linux settings."));
        if (linux.status().optBoolean("busy")) throw new IOException(t("Finish the Linux installation task, then try again."));
    }
    private void linuxChanged() {
        if (io.isShutdown()) return;
        io.execute(() -> { event("linux.changed", linux.status()); connections.linuxChanged(); stopServiceIfIdle(); });
    }
    void stopServiceIfIdle() {
        if (!hasForegroundWork()) context.stopService(new Intent(context, EngineService.class));
    }
    boolean hasForegroundWork() {
        return ready || (process != null && process.isAlive()) || terminal.busy() || linux.status().optBoolean("busy")
            || agentRequests.get() > 0 || connections.busy() || (agentBridge != null && agentBridge.busy())
            || !roomLeases.isEmpty() || !turns.idle();
    }
    void reconcileService() { if (!io.isShutdown()) io.execute(this::stopServiceIfIdle); }
    private void clearRunningState() {
        clearLive("runtimeStopped");
        turns.codexGone("");
        if (pendingConsultation != null) finishConsultation(pendingConsultation, "failed", t("Codex disconnected before the Pro consultation could finish."), null);
        consultGrants.clear(); consultMcpReady = false; consultMcpThread = ""; consultMcpError = ""; consultMcpThreads.clear();
        // The transport is gone before the turn's own completion was observed: keep that ambiguity.
        finishDelegatedTask("uncertain", "runtime_stopped", "", "");
        runningTurns.clear();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject value = sessions.optJSONObject(i);
            if (value != null) try { value.put("approvalPending", false); } catch (Exception ignored) {}
        }
        busy = false; turnId = "";
    }
    private void startVoiceEngine() throws Exception {
        voiceStartup = true;
        // Voice catalog loading only needs the engine. Live owns resuming the selected chat.
        try { start(false); } finally { voiceStartup = false; }
    }

    private void start() throws Exception {
        start(true);
    }
    /** Authentication can start in an empty HOME without touching saved threads. */
    void start(boolean restoreConversation) throws Exception {
        start(restoreConversation, true);
    }
    private void start(boolean restoreConversation, boolean foregroundRuntime) throws Exception {
        StartupDiagnostics diagnostic = new StartupDiagnostics();
        RuntimeFailure.Tail stderrTail = new RuntimeFailure.Tail();
        boolean replacing = false, spawnAttempted = false, handshakeCompleted = false;
        boolean linuxVoiceStartup = voiceStartup && linux.voiceEnabled();
        File preferred = null;
        try {
            diagnostic.stage("runtime_prepare");
            restoreConversation = restoreConversation && !loginInProgress && processHome.equals(codexHome.root());
            autoRestorePaused = false;
            if (foregroundRuntime) promoteWidgetRuntime();
            if (testTransport != null) {
                ready = true;
                if (testAccountValidation) { readAccount(); readRateLimits(); }
                if (restoreConversation) restoreConversation();
                return;
            }
            linuxCodex.check();
            if (linuxVoiceStartup || (!voiceStartup && liveRemote.isBlank())) preferred = linuxCodex.selected();
            if (linuxVoiceStartup && preferred == null) {
                JSONObject environment = linux.status();
                if (!environment.optBoolean("installed"))
                    throw new IOException(t("The Linux environment required by Live is unavailable. Repair the installation or turn off Use Linux Codex for Live."));
                if (!environment.optBoolean("enabled"))
                    throw new IOException(t("Enable the Linux environment to use Linux Live, or turn off Use Linux Codex for Live."));
                throw new IOException(t("No usable official Codex CLI is available for Linux Live. Check the installation or turn off Use Linux Codex for Live."));
            }
            if (ready && process != null && process.isAlive() && rpc != null && !rpc.isClosed()
                    && (!Objects.equals(preferred, processRelease) || (processRelease != null && !mountedProjects.contains(projectDirectory())))
                    && !loginInProgress && !hasRunningTurns()  && liveRemote.isBlank()
                    && !hasProOperations()) {
                stopCodex();
            }
            if (ready && process != null && process.isAlive() && rpc != null && !rpc.isClosed()) {
                if (linuxVoiceStartup && processRelease == null)
                    throw new DiagnosticFailure.EngineBusy(t("Finish the current Codex task before starting Linux voice."));
                if (restoreConversation) retryPendingDeletions();
                publish();
                return;
            }
            // A stdout disconnect can race with queued UI RPCs. Never reuse its closed writer or
            // leave the old child around while replacing it.
            replacing = true;
            Process staleProcess = process; RpcClient staleRpc = rpc;
            pendingLogin = null;
            widgetProcess = null; process = null; rpc = null; ready = false;
            // Loaded thread ids and running turns belong to the old transport. A queued
            // disconnect callback is ignored after replacement, so invalidate them here
            // before restoreConversation() can mistake a saved id for a loaded thread.
            serverThreadId = "";
            clearRunningState();
            if (staleRpc != null) staleRpc.close();
            if (staleProcess != null && staleProcess.isAlive()) staleProcess.destroyForcibly();
            diagnostic.stage("runtime_check");
            File binary = devTools.codexBinary();
            status = t("Starting Codex"); publish();
            // Keep upstream Codex tools/features available; preserve user configuration.
            diagnostic.stage("config_prepare");
            File config = new File(processHome, "config.toml");
            if (!config.exists()) dev.mobilecodex.app.core.Utf8Files.write(config.toPath(), "cli_auth_credentials_store = \"file\"\napproval_policy = \"on-request\"\n");
            ProcessBuilder builder = new ProcessBuilder(binary.getAbsolutePath(), "app-server", "--listen", "stdio://");
            diagnostic.stage("environment_prepare");
            builder.directory(projectDirectory());
            devTools.configure(builder, processHome, runtimeAliases());
            // Retire the app-owned Pro bridge left in old configurations. Only disable an entry
            // that exists: Codex rejects an MCP server that has no transport and will not start.
            if (retiredProBridgeConfigured(config)) builder.command().addAll(List.of("-c", "mcp_servers.mobile_codex_pro.enabled=false"));
            linux.configureEnvironment(builder.environment());
            builder.environment().put("CODEX_SELF_EXE", binary.getAbsolutePath());
            if (preferred != null) {
                File cwd = builder.directory();
                mountedProjects = documents.codexDirectories();
                // The Linux launcher also binds the exact working-directory path.
                mountedProjects.add(cwd);
                Set<File> mounts = new LinkedHashSet<>(mountedProjects);
                mounts.add(new File(context.getFilesDir(), "images"));
                mounts.add(new File(context.getFilesDir(), "attachments"));
                builder = linuxCodex.server(preferred, processHome, cwd,
                    builder.command().subList(1, builder.command().size()), mounts.toArray(new File[0]));
            }
            processRelease = preferred;
            diagnostic.stage("service_start");
            if (foregroundRuntime) context.startForegroundService(new Intent(context, EngineService.class));
            diagnostic.stage("before_spawn");
            spawnAttempted = true;
            process = builder.start();
            widgetProcess = foregroundRuntime ? null : process;
            diagnostic.spawned();
            Process launched = process;
            Thread errors = new Thread(() -> {
                // Drain stderr to avoid deadlock. Keep only a bounded private tail for allow-listed diagnostics.
                try (InputStream stderr = launched.getErrorStream()) { byte[] buffer = new byte[4096]; int count; while ((count = stderr.read(buffer)) != -1) { diagnostic.stderr(count); stderrTail.append(buffer, count); } }
                catch (IOException ignored) {}
            }, "codex-stderr"); errors.setDaemon(true); errors.start();
            final RpcClient[] launchedConnection = new RpcClient[1];
            rpc = new RpcClient(process.getInputStream(), process.getOutputStream(), new RpcClient.Listener() {
                @Override public void notification(String method, JSONObject params) { io.execute(() -> { if (process == launched && rpc == launchedConnection[0]) onNotification(method, params); }); }
                @Override public void request(Object id, String method, JSONObject params) { io.execute(() -> { if (process == launched && rpc == launchedConnection[0]) onRequest(launchedConnection[0], id, method, params); }); }
                @Override public void disconnected(Throwable error) {
                    io.execute(() -> codexDisconnected(launched, launchedConnection[0], error, stderrTail));
                }
            }, diagnostic);
            launchedConnection[0] = rpc;
            rpc.start();
            diagnostic.initializing();
            call("initialize", obj("clientInfo", obj("name", "mobile_codex", "title", "Mobile Codex", "version", "0.1.11"),
                "capabilities", obj("experimentalApi", true)));
            handshakeCompleted = true;
            diagnostic.initialized();
            rpc.notify("initialized", new JSONObject());
            ready = true; status = t("Connected");
            diagnostic.stage("account_read");
            readAccount();
            diagnostic.stage("limits_read");
            readRateLimits();
            if (foregroundRuntime) try { models = call("model/list", obj("limit", 100, "includeHidden", false)).optJSONArray("data"); }
            catch (Exception ignored) { models = new JSONArray(); }
            if (models == null) models = new JSONArray();
            diagnostic.stage("conversation_restore");
            if (restoreConversation) restoreConversation();
            diagnostic.ready();
            publish();
        } catch (Exception e) {
            // Keep nested measurements from this exact operation, not a recovery attempt.
            if (e instanceof DiagnosticFailure) throw e;
            Process failed = process; int exitCode = -1;
            try { if (failed != null) exitCode = failed.exitValue(); } catch (IllegalThreadStateException ignored) { }
            String errorCode = DiagnosticFailure.snapshot(e, diagnosticOperation).optString("errorCode", "start_failure");
            if ("operation_failed".equals(errorCode)) errorCode = "start_failure";
            if ("initialize_sent".equals(diagnostic.stage()) && unwrap(e) instanceof TimeoutException) errorCode = "initialize_timeout";
            JSONObject measured = diagnostic.snapshot(errorCode, processHome.equals(codexHome.root()) ? "active" : "pending", failed != null && failed.isAlive(), exitCode, stderrTail.category());
            String diagnosis = stderrTail.diagnosis();
            String detail = t("Could not start Codex") + (exitCode >= 0 ? t(" (exit code ") + exitCode + ")" : "") + ": " + unwrap(e).getMessage()
                + (diagnosis.isEmpty() ? "" : t(" (diagnostic hint: ") + diagnosis + ")");
            // Pre-launch failures previously reached callers unchanged. Diagnostics
            // must not alter their user-facing message or recovery contract.
            if (!spawnAttempted) detail = unwrap(e).getMessage();
            if (replacing) { if (foregroundRuntime) stopCodex(); else releaseWidgetRuntime(); }
            if (preferred != null && !handshakeCompleted) {
                linuxCodex.reject(preferred);
                if (!linuxVoiceStartup) {
                    start(restoreConversation, foregroundRuntime);
                    return;
                }
            }
            if (linuxVoiceStartup && preferred != null)
                detail = t("Linux Live could not start the official Codex runtime.") + " " + detail;
            throw new DiagnosticFailure(detail, e, diagnosticOperation, measured);
        }
    }
    private void restoreConversation() throws Exception {
        // Retry tombstones only in the conversation's HOME, before resuming it.
        retryPendingDeletions();
        if (active != null && active.optString("workspaceKey").equals(documents.key()) && documents.workspace().optBoolean("available")) resumeRemote(false);
    }
    void codexDisconnected(Process launched, RpcClient connection, Throwable error, RuntimeFailure.Tail stderrTail) {
        if (process != launched || rpc != connection) return;
        int exitCode = -1;
        try { exitCode = launched.exitValue(); } catch (IllegalThreadStateException ignored) { }
        boolean duringLogin = pendingLogin != null || loginInProgress;
        JSONObject diagnostic = obj("errorCode", "transport_closed", "stage", pendingLogin != null ? "login_wait" : "running",
            "homeKind", processHome.equals(codexHome.root()) ? "active" : "pending",
            "processAlive", launched.isAlive(), "exitCode", exitCode, "stderrCategory", stderrTail.category());
        if (duringLogin) {
            try {
                diagnostic.put("failureKind", "unknown");
                if (pendingLogin != null) diagnostic.put("elapsedMs", loginElapsed(pendingLogin.began()));
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        pendingLogin = null;
        publishDiagnostic(diagnostic, duringLogin ? "auth.login" : hasRunningTurns() ? "chat.send" : "runtime.start");
        if (launched.isAlive()) launched.destroyForcibly();
        PhoneUseService.stopControl(); disableDelegation();
        widgetProcess = null; process = null; rpc = null;
        ready = false; turns.codexGone("Codex stopped unexpectedly. Try again."); clearRunningState(); serverThreadId = "";
        if (consultMcp != null) consultMcp.close(); consultMcp = null;
        String detail = error == null ? t("Codex disconnected.") : error.getMessage();
        String diagnosis = stderrTail.diagnosis();
        status = t("The execution engine disconnected") + (exitCode >= 0 ? t(" (exit code ") + exitCode + ")" : "") + ". " + detail
            + (diagnosis.isEmpty() ? "" : t(" Diagnostic hint: ") + diagnosis + ".") + t(" Please reconnect.");
        if (duringLogin) connections.codexFinished(false, detail);
        publish();
        stopServiceIfIdle();
    }
    JSONObject call(String method, JSONObject params) throws Exception { return call(method, params, 65); }
    JSONObject call(String method, JSONObject params, int timeoutSeconds) throws Exception {
        if (testTransport != null) return testTransport.call(method, params);
        if (rpc == null) throw new IOException(t("Start Codex first."));
        return rpc.request(method, params).get(timeoutSeconds, TimeUnit.SECONDS);
    }
    private JSONObject requestAccount() throws Exception {
        // Do not force a refresh here. In app-server v0.155.1,
        // account/read(refreshToken:true) unconditionally consumes and rotates
        // the refresh token, even when the access token is still fresh. The
        // normal auth() path refreshes only when needed; profile snapshots are
        // updated after account/rateLimits/read if that path rotates auth.
        return call("account/read", obj("refreshToken", false));
    }
    private void readAccount() throws Exception {
        applyAccount(requestAccount());
    }
    private void applyAccount(JSONObject data) throws Exception {
        account = data.optJSONObject("account"); if (account == null) account = new JSONObject();
        if (account.length() > 0) {
            boolean activate = !stagedSwitchValidation && !(addAccountRestoreKey != null
                && !addAccountRestoreKey.isBlank() && accountProfiles.hasPendingAddLogin());
            if (activate) {
                accountProfiles.saveCurrent(account);
                // If the app restarted after a successful add-login but
                // before cleanup, the live account is the new one. Persist it
                // and clear only that completion marker; do not restore old auth.
                if (accountProfiles.isAddLoginCompleting()) accountProfiles.finishAddLogin(account);
            } else accountProfiles.saveCurrentSnapshot(account);
        }
        authState = account.length() > 0 ? "signed_in" : "signed_out";
        authError = ""; lastAccountCheckElapsed = SystemClock.elapsedRealtime();
        // Account display must not wait for quota/model network requests.
        // An isolated login is not active until its credential promotion commits.
        if (addAccountRestoreKey.isBlank() || !accountProfiles.hasPendingAddLogin()) publish();
    }
    private void readRateLimits() throws Exception {
        if (account.length() == 0) { rateLimits = new JSONObject(); return; }
        try {
            rateLimits = call("account/rateLimits/read", new JSONObject()); codexQuotaObservedAt = System.currentTimeMillis();
            // auth() may have refreshed credentials while fetching limits.
            // Persist that generation to the currently selected profile.
            accountProfiles.saveCurrentSnapshot(account);
        }
        catch (Exception error) {
            rateLimits = new JSONObject();
            String message = unwrap(error).getMessage();
            if (message != null && (message.contains("token_revoked") || message.contains("invalidated oauth token") || message.contains("401")))
                {
                    String invalidKey = stagedSwitchKey.isBlank() ? accountProfiles.activeKey() : stagedSwitchKey;
                    try { accountProfiles.markNeedsLogin(invalidKey); } catch (Exception ignored) { }
                    account = new JSONObject(); authState = "signed_out";
                    authError = t("The saved sign-in token has been revoked. Sign in to this account again.");
                    throw new IOException(authError, error);
                }
        }
    }
    private JSONObject beginLogin(boolean add) throws Exception {
        long began = SystemClock.elapsedRealtime();
        String stage = "login_prepare";
        boolean preparing = false;
        try {
            ensureEngineIdle();
            autoRestorePaused = false;
            // Re-login must not validate a revoked token before reaching the sign-in.
            // Use the existing isolated transaction so cancellation preserves the profile.
            stage = "login_profile_check";
            // Settings exposes Add account even when there is no current login to preserve.
            if (add && accountProfiles.hasNoActiveLogin()) add = false;
            else if (!add && accountProfiles.needsIsolatedRelogin()) add = true;
            preparing = true;
            pendingLogin = null;
            if (add) {
                // Recovery must not validate the existing account first: a
                // token_revoked account cannot reach the sign-in otherwise.
                // Snapshot only while a live server is available, then cross the
                // process boundary before starting the isolated login home. Never logout.
                boolean snapshotted = ready && processIsAlive() && accountProfiles.hasSavedLogin();
                stage = "login_profile_snapshot";
                if (snapshotted) accountProfiles.saveCurrentForAddLogin(account);
                stage = "login_home_prepare";
                stopCodex();
                JSONObject profile = accountProfiles.prepareAddLogin(account, snapshotted);
                addAccountRestoreKey = profile.optString("key");
                account = new JSONObject(); rateLimits = new JSONObject(); publish();
                File pendingHome = accountProfiles.pendingLoginHome();
                if (pendingHome == null) throw new IOException(t("Could not prepare a new sign-in environment."));
                processHome = pendingHome;
            } else {
                addAccountRestoreKey = "";
            }
            loginInProgress = true;
            stage = "login_runtime_start";
            start(false);
            stage = "login_rpc";
            JSONObject result;
            try { result = call("account/login/start", obj("type", "chatgpt")); }
            // The page returns to one of two fixed local ports. When other programs hold both, a code still works.
            catch (Exception noReturn) { result = call("account/login/start", obj("type", "chatgptDeviceCode")); }
            if (result.opt("loginId") instanceof String id && !id.isBlank()) pendingLogin = new PendingLogin(id, began);
            return result;
        } catch (Exception error) {
            DiagnosticFailure failure = loginFailure(error, stage, began);
            if (preparing) {
                loginInProgress = false;
                try { restoreAccountAfterCancelledLogin(); }
                catch (Exception restoreError) { failure.addSuppressed(restoreError); }
            }
            throw failure;
        }
    }

    private JSONObject cancelLogin(JSONObject params) throws Exception {
        Long began = loginStartFor(params);
        try { return call("account/login/cancel", params); }
        catch (Exception error) { throw loginFailure(error, "login_cancel", began); }
        finally {
            loginInProgress = false; pendingLogin = null;
            try { restoreAccountAfterCancelledLogin(); }
            catch (Exception error) { throw loginFailure(error, "login_restore", began); }
        }
    }
    private void logout() throws Exception {
        ensureEngineIdle(); start(); call("account/logout", new JSONObject());
        pendingLogin = null;
        accountProfiles.removeActiveProfile();
        account = new JSONObject(); rateLimits = new JSONObject(); authState = "signed_out"; authError = "";
        autoRestorePaused = true; publish();
    }
    private Long loginStartFor(JSONObject params) {
        return pendingLogin != null && pendingLogin.id().equals(params.opt("loginId")) ? pendingLogin.began() : null;
    }
    private static long loginElapsed(long began) {
        return Math.max(0, Math.min(600000, SystemClock.elapsedRealtime() - began)) / 100 * 100;
    }
    private DiagnosticFailure loginFailure(Exception error, String stage, Long began) throws org.json.JSONException {
        return DiagnosticFailure.login(error, diagnosticOperation, stage, processHome.equals(codexHome.root()) ? "active" : "pending",
            began == null ? null : loginElapsed(began));
    }
    private boolean processIsAlive() {
        return process != null && process.isAlive() && rpc != null && !rpc.isClosed();
    }
    private void restoreAccountAfterCancelledLogin() throws Exception {
        if (addAccountRestoreKey.isBlank() && !accountProfiles.hasPendingAddLogin()) return;
        addAccountRestoreKey = "";
        stopCodex(); accountProfiles.restorePreparedAddLogin(); processHome = codexHome.root(); account = new JSONObject(); rateLimits = new JSONObject(); start();
    }
    private void switchAccount(String key) throws Exception {
        ensureEngineIdle();
        String previous = accountProfiles.activeKey();
        if (key.equals(previous)) return;
        if (account.length() > 0) accountProfiles.saveCurrent(account);
        suppressStatePublish = true;
        stopCodex();
        stagedSwitchValidation = true;
        stagedSwitchKey = key;
        try {
            accountProfiles.stageSwitch(key);
            account = new JSONObject(); rateLimits = new JSONObject(); start();
            // Only now expose the target as the active account. If validation
            // fails, the marker and live auth still point to the old account.
            accountProfiles.commitStagedSwitch(key);
        } catch (Exception error) {
            try { stopCodex(); } catch (Exception ignored) { }
            try { accountProfiles.rollbackStagedSwitch(); } catch (Exception ignored) { }
            account = new JSONObject(); rateLimits = new JSONObject();
            try { stagedSwitchValidation = false; start(); } catch (Exception ignored) { }
            throw error;
        } finally {
            stagedSwitchValidation = false;
            stagedSwitchKey = "";
            suppressStatePublish = false;
            publish();
        }
    }
    String resolvedModel(String requested) {
        if (ProContextBuilder.MODEL_ID.equals(requested))
            throw new IllegalArgumentException(t("The GPT-6-Pro web model cannot be used in Codex requests."));
        if (requested != null && !requested.isBlank()) return requested;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model != null && model.optBoolean("isDefault")) return model.optString("model", model.optString("id"));
        }
        return "";
    }
    /** Catalog-driven Fast selection. Do not infer support from a model id or display name. */
    String fastServiceTier(String model) throws IOException {
        JSONObject selected = null;
        for (int i = 0; i < models.length(); i++) {
            JSONObject candidate = models.optJSONObject(i);
            if (candidate != null && (model.equals(candidate.optString("model")) || model.equals(candidate.optString("id")))) {
                selected = candidate; break;
            }
        }
        if (selected != null) {
            JSONArray tiers = selected.optJSONArray("serviceTiers");
            for (String desired : new String[]{"fast", "priority"}) {
                if (tiers != null) for (int i = 0; i < tiers.length(); i++) {
                    JSONObject tier = tiers.optJSONObject(i);
                    if (tier != null && desired.equals(tier.optString("id"))) return desired;
                }
            }
            JSONArray legacy = selected.optJSONArray("additionalSpeedTiers");
            for (String desired : new String[]{"fast", "priority"}) {
                if (legacy != null) for (int i = 0; i < legacy.length(); i++)
                    if (desired.equals(legacy.optString(i))) return desired;
            }
        }
        throw new IOException(t("The selected model does not support Fast mode."));
    }
    private String workspaceInstructions(String model) {
        JSONObject workspace = documents.workspace();
        return ToolCatalog.INSTRUCTIONS + AgentGroup.FILES + " In everyday conversation answer naturally. Keep setup details, team mechanics and tool permissions out of replies unless relevant. Selected Android folder: " + workspace.optString("name", "none")
            + ". Folder available: " + workspace.optBoolean("available") + ". Direct shell access to that folder: "
            + (documents.directDirectory() != null) + ". The exact model requested for this thread is "
            + (model == null || model.isBlank() ? "not available from the runtime" : model)
            + ". When the user asks which model you are, report that exact requested model id."
            + linuxInstructions(linux.status(), processRelease != null) + WidgetInstructions.forEnabled(providerSettings.widgets());
    }
    static String linuxInstructions(JSONObject state, boolean officialLinuxRuntime) {
        // A host that is itself the development environment has no guest to describe.
        if (state.optBoolean("native")) return "";
        if (!state.optBoolean("installed") || !state.optBoolean("enabled"))
            return " Optional Linux development environment is disabled. Do not download or enable it automatically. The user can install and enable it in Settings > Tools.";
        String shell = officialLinuxRuntime
            ? "The Codex shell is already inside Arch Linux ARM64. Run Linux commands directly in the selected project's working directory. "
            : "Optional Arch Linux ARM64 environment is enabled. For Linux development commands use the existing shell tool with `mc-linux -- /bin/bash -lc 'command'`; `mc-linux status` reports readiness. "
                + "It uses the shell's current working directory as /workspace in Linux, so change the host working directory to the requested project first. Files in /workspace are the same project files. ";
        return " " + shell + "Linux packages and /root persist separately from the Android toolchain. Check available commands before assuming a compiler or package is installed. "
            + "Use the normal approval policy for Linux commands and package installations. PRoot does not grant Android root or provide a security sandbox. "
            + "Host credentials are not automatically available inside Linux. Do not copy them to work around login requirements. Model inference remains online.";
    }
    /** What Codex may do in the open chat when it is not told so for a single turn. */
    private JSONObject openLimits() {
        return active != null && active.has("access") ? Turns.codexLimits(chats.access(active), false) : obj("sandbox", permissionMode, "approvalPolicy", approvalPolicy());
    }
    private String approvalPolicy() { return "allow-all".equals(approvalMode) ? "never" : "on-request"; }
    private String approvalsReviewer() { return "auto-review".equals(approvalMode) ? "auto_review" : "user"; }
    JSONObject threadStartParams(String model) throws Exception {
        return threadStartParams(model, null);
    }
    /**
     * Turn-scoped thread params for issue #123. A {@code null} policy preserves
     * ordinary-chat behavior exactly. A paired-host policy withholds phone tools
     * and keeps the configured approval mapping.
     */
    private JSONObject threadStartParams(String model, DelegatedTurnPolicy policy) throws Exception {
        model = resolvedModel(model);
        String approval = policy == null ? openLimits().optString("approvalPolicy") : policy.approvalPolicy(approvalPolicy());
        JSONArray tools = policy == null ? ToolCatalog.all() : policy.dynamicTools();
        JSONObject params = obj("cwd", projectDirectory().getAbsolutePath(), "sandbox", policy == null ? openLimits().opt("sandbox") : permissionMode, "approvalPolicy", approval, "approvalsReviewer", approvalsReviewer(),
            "developerInstructions", workspaceInstructions(model), "dynamicTools", tools);
        if (!model.isEmpty()) params.put("model", model);
        return params;
    }
    String codexThreadId(JSONObject session) {
        if (session == null) return "";
        if (session.has("codexThreadId")) return session.optString("codexThreadId");
        return session.has("sessionVersion") ? "" : session.optString("id");
    }
    private String activeCodexThreadId() { return codexThreadId(active); }
    private JSONObject sessionByCodexThreadId(String remoteId) {
        if (remoteId == null || remoteId.isBlank()) return null;
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject value = sessions.optJSONObject(i);
            if (value != null && remoteId.equals(codexThreadId(value))) return value;
        }
        return null;
    }
    private String localIdForCodexThread(String remoteId) {
        JSONObject value = sessionByCodexThreadId(remoteId);
        return value == null ? "" : value.optString("id");
    }
    /** thread/resume schema accepts cwd and instructions but not dynamicTools. */
    private void resumeRemote(boolean force) throws Exception { resumeRemote(force, active == null ? "" : active.optString("model")); }
    private void resumeRemote(boolean force, String model) throws Exception {
        String remoteId = activeCodexThreadId();
        if (active == null || remoteId.isEmpty() || (!force && remoteId.equals(serverThreadId))) return;
        if (!active.optString("workspaceKey").equals(documents.key()))
            throw new IOException(t("Reconnect this conversation's original work folder."));
        documents.requireWorkspaceAvailable();
        call("thread/resume", obj("threadId", remoteId, "excludeTurns", true, "cwd", projectDirectory().getAbsolutePath(),
            "sandbox", openLimits().opt("sandbox"), "approvalPolicy", openLimits().opt("approvalPolicy"), "approvalsReviewer", approvalsReviewer(), "developerInstructions", workspaceInstructions(resolvedModel(model))));
        serverThreadId = remoteId;
        restoreImageHistory(active);
        refreshConsultMcpAvailability(remoteId);
    }
    private void refreshConsultMcpAvailability(String remoteId) {
        if (consultMcp == null || testTransport != null) return;
        consultMcpThread = remoteId;
        if (consultMcpThreads.contains(remoteId)) { consultMcpReady = true; consultMcpError = ""; return; }
        consultMcpReady = false;
        long deadline = SystemClock.elapsedRealtime() + 20000;
        // The stdio MCP server starts asynchronously after thread/resume; retry while it comes up.
        for (int attempt = 0; attempt < 4; attempt++) {
            if (attempt > 0) {
                if (deadline - SystemClock.elapsedRealtime() < 1500) break;
                SystemClock.sleep(1500);
            }
            try {
                String result = findConsultMcpTool(remoteId, deadline);
                if (result.isEmpty()) { consultMcpThreads.add(remoteId); consultMcpReady = true; consultMcpError = ""; return; }
                consultMcpError = result;
            } catch (Exception error) {
                consultMcpError = t("Could not check the Pro consultation tool: ") + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
            }
        }
    }
    /** @return an empty string when consult_pro is listed, otherwise the reason it is unavailable. */
    private String findConsultMcpTool(String remoteId, long deadline) throws Exception {
        String cursor = "", reason = "The Pro consultation MCP server (mobile_codex_pro) did not start.";
        for (int page = 0; page < 20; page++) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            JSONObject params = obj("detail", "toolsAndAuthOnly", "limit", 100);
            if (!remoteId.isBlank()) params.put("threadId", remoteId);
            if (!cursor.isBlank()) params.put("cursor", cursor);
            JSONObject response = call("mcpServerStatus/list", params, Math.max(1, (int) ((remaining + 999) / 1000)));
            JSONArray data = response.optJSONArray("data");
            if (data != null) for (int i = 0; i < data.length(); i++) {
                JSONObject server = data.optJSONObject(i);
                if (server == null || !"mobile_codex_pro".equals(server.optString("name"))) continue;
                if (hasConsultTool(server.opt("tools"))) return "";
                String toolsError = server.optString("toolsError", server.optString("error"));
                reason = toolsError.isBlank() ? t("The Pro consultation MCP server has no consult_pro tool.") : t("Pro consultation MCP server error: ") + toolsError;
            }
            String next = response.optString("nextCursor");
            if (next.isBlank() || next.equals(cursor) || "null".equals(next)) break;
            cursor = next;
        }
        return reason;
    }
    /** Tool maps may be keyed by plain or server-qualified names; arrays carry a name field. */
    static boolean hasConsultTool(Object tools) {
        if (tools instanceof JSONObject map) {
            for (java.util.Iterator<String> keys = map.keys(); keys.hasNext(); ) if (isConsultToolName(keys.next())) return true;
        } else if (tools instanceof JSONArray list) {
            for (int i = 0; i < list.length(); i++) {
                Object item = list.opt(i);
                String name = item instanceof JSONObject tool ? tool.optString("name") : String.valueOf(item);
                if (isConsultToolName(name)) return true;
            }
        }
        return false;
    }
    private static boolean isConsultToolName(String name) {
        return "consult_pro".equals(name) || name.endsWith("__consult_pro") || name.endsWith(".consult_pro") || name.endsWith("/consult_pro");
    }
    /** Old local records predate persisted image IDs; only recover them after a server resume. */
    void restoreImageHistory(JSONObject chat) {
        if (chat == null || chat.optInt("imageHistoryVersion") >= 1) return;
        try {
            String remoteId = codexThreadId(chat);
            if (remoteId.isBlank()) return;
            JSONObject thread = call("thread/read", obj("threadId", remoteId, "includeTurns", true)).optJSONObject("thread");
            JSONArray turns = thread == null ? null : thread.optJSONArray("turns");
            if (turns == null) return;
            for (int t = 0; t < turns.length(); t++) {
                JSONArray items = turns.optJSONObject(t) == null ? null : turns.optJSONObject(t).optJSONArray("items");
                for (int n = 0; items != null && n < items.length(); n++) {
                    JSONObject item = items.optJSONObject(n);
                    if (item == null || Handoff.indexOf(chat.getJSONArray("messages"), item.optString("id")) >= 0) continue;
                    JSONObject image = image(item, true);
                    if (image != null) new Activity(message(chat.optString("id"), item.getString("id")).put("agent", "codex")).image(item.getString("id") + "-image", image);
                }
            }
            chat.put("imageHistoryVersion", 1); persist(); publish();
        } catch (Exception e) {
            event("notice", obj("message", t("Could not load previous images: ") + unwrap(e).getMessage(), "tone", "error"));
        }
    }
    private JSONArray input(String text, JSONArray attachmentIds, JSONArray skills, JSONArray mentions) throws Exception {
        JSONArray result = new JSONArray();
        if (!text.isBlank()) result.put(obj("type", "text", "text", text, "text_elements", new JSONArray()));
        addSkills(result, skills);
        addMentions(result, mentions);
        JSONArray attachmentsInput = attachments.inputs(attachmentIds);
        for (int i = 0; i < attachmentsInput.length(); i++) {
            JSONObject value = attachmentsInput.getJSONObject(i);
            if ("text".equals(value.optString("type")) && !value.has("text_elements")) value.put("text_elements", new JSONArray());
            result.put(value);
        }
        return result;
    }
    private void addSkills(JSONArray result, JSONArray skills) throws Exception {
        if (skills == null) return;
        if (skills.length() > 32) throw new IOException(t("You can add up to 32 skills per message."));
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < skills.length(); i++) {
            JSONObject value = skills.optJSONObject(i); if (value == null) throw new IOException(t("Invalid skill information."));
            String name = value.optString("name"), path = value.optString("path");
            if (name.isBlank() || path.isBlank() || !seen.add(path)) throw new IOException(t("Invalid skill information."));
            result.put(obj("type", "skill", "name", name, "path", path));
        }
    }
    void addMentions(JSONArray result, JSONArray mentions) throws Exception {
        if (mentions == null) return;
        if (mentions.length() > 64) throw new IOException(t("You can add up to 64 mentions per message."));
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < mentions.length(); i++) {
            JSONObject value = mentions.optJSONObject(i); if (value == null) throw new IOException(t("Invalid mention information."));
            String name = value.optString("name"), path = value.optString("path");
            if (name.isBlank() || path.isBlank() || !seen.add(path)) throw new IOException(t("Invalid mention information."));
            if (path.startsWith("app://") || path.startsWith("plugin://")) result.put(obj("type", "mention", "name", name, "path", path));
            else if (new File(path).isAbsolute()) {
                File file = new File(path).getCanonicalFile();
                if (!file.isFile() || !allowedMentionFile(file)) throw new IOException(t("Cannot read the mentioned file."));
                result.put(obj("type", "mention", "name", name, "path", file.getAbsolutePath()));
                result.put(obj("type", "text", "text", "Mentioned file is available at this absolute path: " + file.getAbsolutePath(), "text_elements", new JSONArray()));
            }
            else {
                JSONObject file = documents.mention(path, attachments);
                result.put(obj("type", "mention", "name", file.getString("name"), "path", file.getString("path")));
                result.put(obj("type", "text", "text", "Mentioned file is available at this absolute path: " + file.getString("path"), "text_elements", new JSONArray()));
            }
        }
    }
    private boolean allowedMentionFile(File file) throws IOException {
        File privateAttachments = new File(context.getFilesDir(), "attachments").getCanonicalFile();
        if (file.getPath().startsWith(privateAttachments.getPath() + File.separator)) return true;
        File workspace = documents.directDirectory();
        return workspace != null && file.getPath().startsWith(workspace.getCanonicalPath() + File.separator);
    }
    private String titleFor(String text, JSONArray attachmentIds) {
        if (!text.isBlank()) return text.substring(0, Math.min(40, text.length()));
        if (attachmentIds != null && attachmentIds.length() > 0) return t("Attachments: ") + attachmentIds.length() + t(" total");
        return t("Untitled conversation");
    }
    private String sessionWorkspaceName() {
        return documents.key().isBlank() ? "" : documents.workspace().optString("name");
    }
    private JSONObject userMessage(String text, JSONArray attachmentIds, JSONArray skills, JSONArray mentions) throws Exception {
        JSONObject message = obj("role", "user", "text", text, "id", UUID.randomUUID().toString(), "createdAt", System.currentTimeMillis());
        if (skills != null && skills.length() > 0) message.put("skills", new JSONArray(skills.toString()));
        if (mentions != null && mentions.length() > 0) message.put("mentions", new JSONArray(mentions.toString()));
        if (attachmentIds != null && attachmentIds.length() > 0) {
            JSONArray stored = new JSONArray();
            HashSet<String> seen = new HashSet<>();
            for (int i = 0; i < attachmentIds.length(); i++) {
                String id = attachmentIds.getString(i);
                if (seen.add(id)) stored.put(attachments.get(id));
            }
            message.put("attachments", stored);
        }
        return message;
    }
    private void requireScope(JSONObject args) throws IOException {
        if (!args.has("workspaceKey") || !args.optString("workspaceKey").equals(documents.key())) throw new IOException(t("The project changed. Open it again."));
    }
    private void requireFileScope(JSONObject args) throws IOException {
        // Older packaged UIs omitted this field. Scoped requests must match before any I/O.
        if (args.has("workspaceKey")) requireScope(args);
    }
    private void requireChatScope(JSONObject args) throws IOException {
        if (args.has("expectedThreadId") && !args.optString("expectedThreadId").equals(threadId)) throw new IOException(t("The conversation changed. Send again in the current conversation."));
        if (args.has("workspaceKey")) requireScope(args);
    }
    private File reviewDirectory() throws IOException {
        documents.requireWorkspaceAvailable();
        if (documents.workspace().optBoolean("selected") && documents.directDirectory() == null) throw new IOException(t("This folder only supports document-provider access. Check file changes in recovery copies."));
        return projectDirectory();
    }
    private byte[] git(File directory, List<String> arguments) throws Exception { return ProcessOutput.run(gitCommand(directory, arguments), 16 * 1024 * 1024, 15); }
    /** Git with the user's own settings, which never waits for a password. */
    private ProcessBuilder gitCommand(File directory, List<String> arguments) throws Exception {
        List<String> argv = new ArrayList<>(); argv.add(devTools.git().getAbsolutePath()); argv.add("--no-pager"); argv.add("--literal-pathspecs"); argv.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(argv).directory(directory);
        devTools.configure(builder, codexHome.root(), runtimeAliases()); builder.environment().put("GIT_OPTIONAL_LOCKS", "0"); builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        return builder;
    }
    /** Worktree checkout into a separate, explicitly granted empty project. */
    private JSONObject createProjectWorktree(JSONObject args) throws Exception {
        ensureEngineIdle();
        if(terminal.busy())throw new IOException(t("Stop the running terminal command first."));
        if("read-only".equals(permissionMode))throw new IOException(t("Git mutations are disabled in read-only mode."));
        if(!args.has("workspaceKey")||!args.has("expectedThreadId"))throw new IOException(t("The project changed. Open it again."));
        requireChatScope(args);
        String source=args.getString("sourceKey"),destination=args.getString("destinationKey");
        if(source.isBlank()||destination.isBlank()||source.equals(destination))throw new IOException(t("Choose different projects."));
        File root=withWorkspace(source,()->{if(!source.equals(documents.key()))throw new IOException(t("The project changed. Open it again."));documents.requireWorkspaceAvailable();return documents.directDirectory();});
        File target=withWorkspace(destination,()->{if(!destination.equals(documents.key()))throw new IOException(t("The project changed. Open it again."));documents.requireWorkspaceAvailable();return documents.directDirectory();});
        if(root==null||target==null)throw new IOException(t("Worktrees require directly accessible local folders."));
        JSONObject result=ProjectWorktrees.create(root,target,this::git);
        // Never delete a worktree or its branch automatically; the two projects
        // are independent bindings, and removing either from the UI is non-destructive.
        documents.selectProject(destination);clearActive();publish();
        return result.put("workspaceKey",destination);
    }
    private String proGitDiff() {
        try {
            File directory = documents.directDirectory();
            if (directory == null || !new File(directory, ".git").exists()) return "";
            return new String(git(directory, List.of("diff", "--no-ext-diff", "--unified=3", "--", ".")), StandardCharsets.UTF_8);
        } catch (Exception ignored) { return ""; }
    }
    /** Authenticated MCP clients pass an opaque per-request grant; they never choose the target conversation. */
    void consultPro(String requestToken, String prompt, Reply reply) {
        io.execute(() -> {
            try {
                String local = ""; ConsultGrant grant = null;
                for (Map.Entry<String, ConsultGrant> entry : consultGrants.entrySet()) {
                    if (entry.getValue().token.equals(requestToken)) { local = entry.getKey(); grant = entry.getValue(); break; }
                }
                if (grant == null) throw new IOException(t("This request is not authorized to start a Pro consultation."));
                if (!ready || rpc == null || rpc.isClosed()) throw new IOException(t("Codex disconnected."));
                JSONObject target = session(local);
                if (target == null) throw new IOException(t("Could not find the task for this conversation."));
                RpcClient connection = rpc;
                beginConsultation(connection, requestToken, local, codexThreadId(target), grant.turnId, prompt,
                    result -> reply.complete(result, null));
            } catch (Exception error) { reply.complete(ToolCatalog.result(false, unwrap(error).getMessage()), null); }
        });
    }
    void cancelProConsultation(String requestToken) {
        io.execute(() -> {
            PendingConsultation pending = pendingConsultation;
            if (pending != null && pending.grantToken.equals(requestToken))
                finishConsultation(pending, "cancelled", t("The Pro consultation connection was canceled."), null);
        });
    }
    private void beginConsultation(RpcClient connection, Object requestId, String localThread, String remoteThread,
            String requestTurn, String prompt, ConsultResponder responder) throws Exception {
        if (connection == null || connection.isClosed()) throw new IOException(t("Codex disconnected."));
        if (prompt == null || prompt.isBlank() || prompt.length() > 50000)
            throw new IOException(t("Enter 1 to 50,000 characters for the Pro consultation."));
        ConsultGrant grant = consultGrants.get(localThread);
        String running = runningTurns.get(localThread);
        if (grant == null || grant.consumed || requestTurn == null || requestTurn.isBlank()
                || !requestTurn.equals(running) || (!grant.turnId.isBlank() && !grant.turnId.equals(requestTurn)))
            throw new IOException(t("This request's Pro consultation permission is missing or has already been used."));
        JSONObject target = session(localThread);
        if (target == null || target.optBoolean("deletionPending") || !remoteThread.equals(codexThreadId(target))
                || !grant.workspaceKey.equals(target.optString("workspaceKey")))
            throw new IOException(t("Could not find the task for this conversation."));
        grant.turnId = requestTurn; grant.consumed = true;
        if (hasProOperations()) throw new IOException(t("Another Pro consultation is in progress. This request will not be sent again automatically."));
        String operationId = UUID.randomUUID().toString(), messageId = UUID.randomUUID().toString();
        JSONObject prepared = ProContextBuilder.buildConsultation(prompt);
        String consultProject = target.optString("proConsultProjectPath");
        if (consultProject.isBlank()) consultProject = target.optString("chatProjectPath");
        prepared.put("operationId", operationId).put("threadId", localThread).put("turnId", requestTurn)
            .put("chatConversationId", target.optString("proConsultConversationId"))
            .put("chatConversationPath", target.optString("proConsultConversationPath"))
            .put("chatProjectPath", consultProject);
        JSONArray replacement = new JSONArray(sessions.toString());
        JSONObject staged = sessionIn(replacement, localThread);
        staged.getJSONArray("messages").put(obj("id", messageId, "role", "assistant", "kind", "proConsultation",
            "backend", "chatgpt-web", "source", "ChatGPT Pro", "text", t("Consulting ChatGPT Pro."),
            "prompt", prompt, "status", "pending", "operationId", operationId, "callId", String.valueOf(requestId), "createdAt", System.currentTimeMillis()));
        persistSessions(replacement); replaceSessions(replacement);
        PendingConsultation pending = new PendingConsultation(connection, requestId, operationId, localThread,
            remoteThread, requestTurn, messageId, grant.token, prepared, responder);
        pendingConsultation = pending;
        pending.timeout = timer.schedule(() -> io.execute(() ->
            finishConsultation(pending, "timeout", t("The Pro consultation timed out. It will not be resent automatically."), null)), 640, TimeUnit.SECONDS);
        publish(); event("pro.consult", (JSONObject) uiJsonCopy(prepared));
    }
    private JSONObject completeConsultation(JSONObject args) throws Exception {
        PendingConsultation pending = pendingConsultation;
        if (pending == null || !pending.operationId.equals(args.optString("operationId")) || !pending.localThread.equals(args.optString("threadId")))
            return obj("ok", true, "stale", true);
        String status = args.optString("status", "completed");
        if (!Set.of("completed", "failed", "cancelled", "timeout").contains(status)) {
            finishConsultation(pending, "failed", t("The Pro consultation returned an invalid response status."), null);
            return obj("ok", true);
        }
        String text = "completed".equals(status) ? args.optString("reply") : args.optString("reason", t("The Pro consultation failed."));
        if ("completed".equals(status) && (text.isBlank() || text.length() > 200000)) {
            finishConsultation(pending, "failed", t("The Pro reply length is invalid."), null);
            return obj("ok", true);
        }
        if (!"completed".equals(status)) text = text.isBlank() ? t("Could not complete the Pro consultation.") : text.substring(0, Math.min(1000, text.length()));
        if (!pending.turnId.equals(runningTurns.get(pending.localThread)) || pending.connection.isClosed()) {
            finishConsultation(pending, "failed", t("The original Codex task or connection ended before the Pro result could be delivered."), null);
            return obj("ok", true, "stale", true);
        }
        finishConsultation(pending, status, text, args);
        return obj("ok", true);
    }
    /** Clear the live waiter before any callback so cancellation and late web replies cannot answer twice. */
    private void finishConsultation(PendingConsultation pending, String status, String text, JSONObject args) {
        if (pending == null || pendingConsultation != pending) return;
        pendingConsultation = null;
        if (pending.timeout != null) pending.timeout.cancel(false);
        JSONObject target = session(pending.localThread), message = target == null ? null : messageIn(target, pending.messageId);
        if (message == null) { status = "failed"; text = t("Could not find the original Pro consultation conversation."); }
        else {
            try {
                message.put("status", status).put("text", text);
                if (args != null && "completed".equals(status)) {
                    String remoteMessage = boundedRemoteId(args.optString("remoteMessageId"));
                    String conversation = boundedRemoteId(args.optString("chatConversationId"));
                    String project = boundedProjectPath(args.optString("chatProjectPath"));
                    if (!remoteMessage.isBlank()) message.put("remoteMessageId", remoteMessage);
                    if (!conversation.isBlank()) target.put("proConsultConversationId", conversation);
                    if (!project.isBlank()) target.put("proConsultProjectPath", project);
                    String effectiveProject = target.optString("proConsultProjectPath");
                    if (effectiveProject.isBlank()) effectiveProject = target.optString("chatProjectPath");
                    String path = boundedConversationPath(args.optString("chatConversationPath"), conversation, effectiveProject);
                    if (!path.isBlank()) target.put("proConsultConversationPath", path);
                }
                persistSessions(sessions);
            } catch (Exception error) {
                status = "failed"; text = t("Could not save the Pro consultation result. It will not be resent automatically.");
                try { message.put("status", status).put("text", text); } catch (Exception ignored) {}
                error("sessions.save", obj("threadId", pending.localThread, "message", text));
            }
        }
        try { pending.responder.respond(ToolCatalog.result("completed".equals(status), text)); }
        catch (IOException error) {
            status = "failed";
            if (message != null) try {
                message.put("status", "failed").put("deliveryStatus", "failed").put("error", t("Could not deliver the Pro result to the original Codex connection."));
                persistSessions(sessions);
            } catch (Exception ignored) {}
        }
        publish(); event("pro.consult.resolved", obj("operationId", pending.operationId, "threadId", pending.localThread, "status", status));
    }
    private JSONObject preparePro(JSONObject args) throws Exception {
        requireChatScope(args);
        if (!ProContextBuilder.MODEL_ID.equals(args.optString("model"))) throw new IOException(t("Invalid GPT-6-Pro model request."));
        if (busy) throw new IOException(t("Stop the current Codex task first."));
        if (hasProOperations()) throw new IOException(t("Waiting for a GPT-6-Pro reply."));
        JSONArray skills = args.optJSONArray("skills");
        if (skills != null && skills.length() > 0) throw new IOException(t("Skills are unavailable in GPT-6-Pro read-only mode."));
        documents.requireWorkspaceAvailable();
        String text = args.optString("text", "");
        JSONObject contextBundle = new ProContextBuilder(documents, attachments, instructions).build(
            text, args.optJSONArray("attachments"), args.optJSONArray("mentions"), active, proGitDiff());
        String operationId = UUID.randomUUID().toString();
        String localId = active == null ? "local-" + UUID.randomUUID() : threadId;
        JSONArray replacement = new JSONArray(sessions.toString());
        JSONObject target = null;
        for (int i = 0; i < replacement.length(); i++) {
            JSONObject value = replacement.optJSONObject(i);
            if (value != null && localId.equals(value.optString("id"))) { target = value; break; }
        }
        if (target == null) {
            target = obj("id", localId, "sessionVersion", 2, "title", titleFor(text, args.optJSONArray("attachments")),
                "workspace", sessionWorkspaceName(), "workspaceKey", documents.key(),
                "messages", new JSONArray(), "imageHistoryVersion", 1, "phoneToolsVersion", 1, "fastMode", false);
            replacement.put(target);
        }
        JSONObject message = userMessage(text, args.optJSONArray("attachments"), null, args.optJSONArray("mentions"));
        message.put("backend", "chatgpt-web").put("source", "ChatGPT Pro")
            .put("requestedModel", ProContextBuilder.MODEL_ID).put("displayModel", ProContextBuilder.DISPLAY_MODEL)
            .put("operationId", operationId).put("contextHash", contextBundle.getString("contextHash")).put("status", "sending");
        target.getJSONArray("messages").put(message);
        target.put("lastBackend", "chatgpt-web").put("proOperation", obj("id", operationId,
            "messageId", message.getString("id"), "contextHash", contextBundle.getString("contextHash"),
            "startedAt", System.currentTimeMillis()));
        persistSessions(replacement);
        replaceSessions(replacement);
        threadId = localId; active = session(localId); syncCurrentTurn(); status = t("Pro is responding"); publish();
        JSONObject result = new JSONObject(contextBundle.toString());
        result.put("operationId", operationId).put("threadId", localId)
            .put("requestedModel", ProContextBuilder.MODEL_ID).put("displayModel", ProContextBuilder.DISPLAY_MODEL)
            .put("chatConversationId", active.optString("chatConversationId"))
            .put("chatConversationPath", active.optString("chatConversationPath"))
            .put("chatProjectPath", active.optString("chatProjectPath"));
        return result;
    }
    private JSONObject completePro(JSONObject args) throws Exception {
        String localId = args.getString("threadId"), operationId = args.getString("operationId");
        String reply = args.optString("reply").trim();
        if (reply.isEmpty() || reply.length() > 200_000) throw new IOException(t("The ChatGPT Pro reply length is invalid."));
        JSONArray replacement = new JSONArray(sessions.toString());
        JSONObject target = sessionIn(replacement, localId);
        if (target == null) throw new IOException(t("Conversation not found."));
        if (hasCompletedPro(target, operationId)) return obj("ok", true, "duplicate", true);
        JSONObject operation = target.optJSONObject("proOperation");
        if (operation == null || !operationId.equals(operation.optString("id"))) throw new IOException(t("The GPT-6-Pro task has changed."));
        JSONObject user = messageIn(target, operation.optString("messageId"));
        if (user == null || !operationId.equals(user.optString("operationId"))) throw new IOException(t("Could not find the user's GPT-6-Pro message."));
        user.put("status", "completed");
        JSONObject assistant = obj("id", UUID.randomUUID().toString(), "role", "assistant", "text", reply,
            "backend", "chatgpt-web", "source", "ChatGPT Pro", "requestedModel", ProContextBuilder.MODEL_ID,
            "displayModel", ProContextBuilder.DISPLAY_MODEL, "operationId", operationId,
            "contextHash", user.optString("contextHash"), "status", "completed");
        String remoteMessageId = boundedRemoteId(args.optString("remoteMessageId"));
        if (!remoteMessageId.isBlank()) assistant.put("remoteMessageId", remoteMessageId);
        String conversationId = boundedRemoteId(args.optString("chatConversationId"));
        if (!conversationId.isBlank()) target.put("chatConversationId", conversationId);
        String projectPath = boundedProjectPath(args.optString("chatProjectPath"));
        if (!projectPath.isBlank()) target.put("chatProjectPath", projectPath);
        String effectiveProject = projectPath.isBlank() ? target.optString("chatProjectPath") : projectPath;
        String conversationPath = boundedConversationPath(args.optString("chatConversationPath"), conversationId, effectiveProject);
        if (!conversationPath.isBlank()) target.put("chatConversationPath", conversationPath);
        target.getJSONArray("messages").put(assistant); target.remove("proOperation");
        persistSessions(replacement);
        replaceSessions(replacement);
        if (localId.equals(threadId)) { active = session(localId); status = ready ? t("Connected") : t("Ready to start"); }
        publish();
        taskNotification("completed", t("Reply complete"), t("ChatGPT Pro finished replying."), localId, "");
        return obj("ok", true, "threadId", localId);
    }
    private JSONObject failPro(JSONObject args) throws Exception {
        String localId = args.getString("threadId"), operationId = args.getString("operationId");
        String resultStatus = args.optString("status", "failed");
        if (!Set.of("not_sent", "uncertain", "failed").contains(resultStatus)) throw new IOException(t("Invalid GPT-6-Pro task status."));
        JSONArray replacement = new JSONArray(sessions.toString());
        JSONObject target = sessionIn(replacement, localId);
        if (target == null) throw new IOException(t("Conversation not found."));
        if (hasCompletedPro(target, operationId)) return obj("ok", true, "completed", true);
        JSONObject operation = target.optJSONObject("proOperation");
        if (operation == null || !operationId.equals(operation.optString("id"))) return obj("ok", true, "stale", true);
        JSONObject user = messageIn(target, operation.optString("messageId"));
        if (user != null) {
            user.put("status", resultStatus);
            String reason = args.optString("reason");
            if (!reason.isBlank()) user.put("error", reason.substring(0, Math.min(1000, reason.length())));
        }
        String conversationId = boundedRemoteId(args.optString("chatConversationId"));
        if (!conversationId.isBlank()) target.put("chatConversationId", conversationId);
        String projectPath = boundedProjectPath(args.optString("chatProjectPath"));
        if (!projectPath.isBlank()) target.put("chatProjectPath", projectPath);
        String effectiveProject = projectPath.isBlank() ? target.optString("chatProjectPath") : projectPath;
        String conversationPath = boundedConversationPath(args.optString("chatConversationPath"), conversationId, effectiveProject);
        if (!conversationPath.isBlank()) target.put("chatConversationPath", conversationPath);
        target.remove("proOperation");
        persistSessions(replacement); replaceSessions(replacement);
        if (localId.equals(threadId)) { active = session(localId); status = resultStatus.equals("uncertain") ? t("Delivery status needs checking") : t("Request failed"); }
        publish(); return obj("ok", true, "status", resultStatus);
    }
    private static JSONObject sessionIn(JSONArray values, String id) {
        for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.optJSONObject(i);
            if (value != null && id.equals(value.optString("id"))) return value;
        }
        return null;
    }
    private static JSONObject messageIn(JSONObject session, String id) {
        JSONArray messages = session.optJSONArray("messages"); if (messages == null) return null;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject value = messages.optJSONObject(i);
            if (value != null && id.equals(value.optString("id"))) return value;
        }
        return null;
    }
    private static boolean hasCompletedPro(JSONObject session, String operationId) {
        JSONArray messages = session.optJSONArray("messages"); if (messages == null) return false;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject value = messages.optJSONObject(i);
            if (value != null && "assistant".equals(value.optString("role")) && operationId.equals(value.optString("operationId"))
                    && "completed".equals(value.optString("status"))) return true;
        }
        return false;
    }
    private static String boundedRemoteId(String value) {
        if (value == null || value.length() > 200 || !value.matches("[A-Za-z0-9_-]*")) return "";
        return value;
    }
    private static String boundedProjectPath(String value) {
        if (value == null) return "";
        String normalized = value.replaceAll("/$", "");
        return normalized.matches("/g/g-p-[A-Za-z0-9_-]+/project|/projects/[A-Za-z0-9_-]+") ? normalized : "";
    }
    private static String boundedConversationPath(String value, String conversationId, String projectPath) {
        if (value == null || conversationId == null || conversationId.isBlank()) return "";
        String normalized = value.replaceAll("/$", "");
        if (normalized.equals("/c/" + conversationId)) return normalized;
        String scoped = "";
        if (projectPath != null && projectPath.matches("/g/g-p-[A-Za-z0-9_-]+/project"))
            scoped = projectPath.substring(0, projectPath.length() - "/project".length()) + "/c/" + conversationId;
        else if (projectPath != null && projectPath.matches("/projects/[A-Za-z0-9_-]+")) scoped = projectPath + "/c/" + conversationId;
        return normalized.equals(scoped) ? normalized : "";
    }
    /** Every chat that was not deleted, oldest first. */
    List<JSONObject> chats() {
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < sessions.length(); i++) if (sessions.optJSONObject(i) != null && !sessions.optJSONObject(i).optBoolean("deletionPending")) out.add(sessions.optJSONObject(i));
        return out;
    }
    JSONObject newChat(String title) throws IOException {
        JSONObject chat = chats.create(title);
        sessions.put(chat); active = chat; threadId = chat.optString("id"); serverThreadId = "";
        return chat;
    }
    List<String> members(JSONObject chat) { return chats.members(chat); }
    String access(JSONObject chat) { return chats.access(chat); }
    /** What the app-wide settings before the choice per chat allow. */
    String legacyAccess() { return permissionMode.equals("read-only") ? "read" : fullTeamAccess || approvalMode.equals("allow-all") ? "full" : "ask"; }
    boolean working(String id) { return turns.busy(id) || runningTurns.containsKey(id); }
    boolean speaking() { return !liveRemote.isBlank(); }
    /** Whether an agent can be used; null while that is not known yet. */
    Boolean connected(String agent) {
        Boolean known = connections.connected(agent);
        return Boolean.FALSE.equals(known) && agent.equals("codex") && accountProfiles.hasSavedLogin() ? null : known;
    }
    /** {model, effort, fast} for a new turn. */
    JSONObject choice(String agent) { return connections.choice(agent); }
    boolean codexConnected() { return account.length() > 0 || testTransport != null; }
    /** When the used-up Codex limit starts over, or 0. */
    long codexResetsAt() {
        JSONObject limits = rateLimits.optJSONObject("rateLimits") == null ? rateLimits : rateLimits.optJSONObject("rateLimits"); long latest = 0;
        for (String window : List.of("primary", "secondary")) {
            JSONObject limit = limits.optJSONObject(window);
            if (limit != null && limit.optDouble("usedPercent") >= 100) latest = Math.max(latest, limit.optLong("resetsAt") * 1000);
        }
        return latest;
    }
    void requireFolder(JSONObject chat) throws Exception { withWorkspace(chat.optString("workspaceKey"), () -> { documents.requireWorkspaceAvailable(); return null; }); }
    /** The files a message brings along, as far as the screen needs to know them. */
    JSONArray attached(JSONArray ids) throws Exception {
        JSONArray files = new JSONArray(); Set<String> seen = new HashSet<>();
        for (int i = 0; ids != null && i < ids.length(); i++) if (seen.add(ids.getString(i))) files.put(attachments.get(ids.getString(i)));
        return Chats.attachments(files);
    }
    void resume(String id) throws Exception {
        if (!id.equals(threadId)) stopLive();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.getJSONObject(i);
            if (!session.optBoolean("deletionPending") && session.optString("id").equals(id)) {
                String key = session.optString("workspaceKey");
                try { documents.selectProject(key); }
                catch (Exception ignored) { documents.selectProject(""); }
                threadId = id; serverThreadId = ""; active = session; syncCurrentTurn();
                publish(); return;
            }
        }
        throw new IOException(t("Conversation not found."));
    }
    /** Like CodePet: fork display history, never reuse another CLI's native session. */
    private void forkChat(String sourceId,String until)throws Exception{
        JSONObject source=session(sourceId);
        if(source==null||source.optBoolean("deletionPending"))throw new IOException(t("Conversation to fork not found."));
        ensureSessionIdle(sourceId);
        JSONArray history=source.optJSONArray("messages");if(history==null)history=new JSONArray();
        int end=until.isBlank()?history.length()-1:Handoff.indexOf(history,until);
        if(!until.isBlank()&&end<0)throw new IOException(t("Message to fork not found."));
        JSONArray copied=new JSONArray();
        for(int i=0;i<=end;i++){
            JSONObject row=history.optJSONObject(i);
            if(row==null)continue;
            JSONObject message=new JSONObject(row.toString());
            // Preserve visible history and immutable attachment/image references.
            // Never share pending native requests, running operation IDs or queue receipts.
            if(Set.of("streaming","sending","pending","uncertain").contains(message.optString("status")))
                message.put("status","interrupted");
            if("generating".equals(message.optString("imageStatus")))message.put("imageStatus","failed");
            message.remove("checkpoint");message.remove("snapshot");
            copied.put(message);
        }
        JSONArray runs=new JSONArray(),before=source.optJSONArray("runs");
        for(int i=0;before!=null&&i<before.length();i++)if(Handoff.indexOf(copied,before.optJSONObject(i).optString("messageId"))>=0){
            JSONObject run=copy(before.optJSONObject(i));run.remove("checkpoint");runs.put(run);
        }
        String id="local-"+UUID.randomUUID(),title=source.optString("title",t("Conversation"));
        if(title.length()>72)title=title.substring(0,72);
        JSONObject fork=obj("id",id,"sessionVersion",2,"codexThreadId","","title",title+" "+t("(fork)"),
            "workspaceKey",source.optString("workspaceKey"),"workspace",source.optString("workspace"),"model",source.optString("model"),
            "fastMode",source.optBoolean("fastMode"),"effort",source.optString("effort"),"messages",copied,"runs",runs,"imageHistoryVersion",1,"phoneToolsVersion",1,"consultToolsVersion",1,
            "members",new JSONArray(members(source)),"lead",members(source).get(0),"access",access(source),"updatedAt",System.currentTimeMillis(),"forkContextPending",copied.length()>0,"forkedFrom",obj("sessionId",sourceId,"messageId",until));
        JSONArray next=new JSONArray(sessions.toString()).put(fork);
        persistSessions(next);replaceSessions(next);
        resume(id);
    }
    private void renameSession(String id, String title) throws Exception {
        // Titles are Mobile Codex local aliases: they remain available without starting or signing in to Codex.
        String trimmed = title.trim();
        if (trimmed.isEmpty()) throw new IOException(t("Enter a conversation title."));
        JSONArray replacement = new JSONArray(sessions.toString());
        boolean found = false;
        for (int i = 0; i < replacement.length(); i++) {
            JSONObject session = replacement.getJSONObject(i);
            if (!session.optBoolean("deletionPending") && session.optString("id").equals(id)) {
                session.put("title", trimmed);
                found = true;
                break;
            }
        }
        if (!found) throw new IOException(t("Conversation not found."));
        persistSessions(replacement);
        replaceSessions(replacement);
    }
    /**
     * First persist a hidden tombstone. This makes an offline request durable before any
     * server mutation. A connected runtime then deletes the real Codex thread immediately;
     * failed server calls leave the tombstone to retry on the next start/reconnect.
     */
    private boolean deleteSession(String id, JSONArray unsent) throws Exception {
        turns.stop(id); ensureSessionIdle(id);
        boolean found = false;
        JSONArray marked = new JSONArray(sessions.toString());
        for (int i = 0; i < marked.length(); i++) {
            JSONObject session = marked.getJSONObject(i);
            if (!session.optBoolean("deletionPending") && session.optString("id").equals(id)) {
                session.put("deletionPending", true);
                found = true;
                break;
            }
        }
        if (!found) throw new IOException(t("Conversation not found."));
        // Do not clear the visible/active conversation until its pending-deletion record is durable.
        persistSessions(marked);
        replaceSessions(marked);
        if (id.equals(threadId)) clearActive();
        turns.approvals.forget(id); rewind.drop(session(id)); discardFiles(session(id), unsent);
        JSONObject markedSession = session(id);
        String remoteId = codexThreadId(markedSession);
        if (!remoteId.isBlank() && (!ready || !deleteRemote(remoteId, false))) return true;

        JSONArray remaining = withoutPendingSession(id);
        try {
            persistSessions(remaining);
            replaceSessions(remaining);
            return false;
        } catch (IOException e) {
            // The already durable tombstone remains in sessions and will be reconciled later.
            event("notice", obj("message", t("The Codex conversation was deleted, but list cleanup will be retried later.")));
            return true;
        }
    }
    private Leftovers leftovers() { return new Leftovers(context.getFilesDir()); }
    /** @param unsent attachments that messages on the screen have, which are not sent yet */
    private void discardFiles(JSONObject deleted, JSONArray unsent) {
        Set<String> unused = Leftovers.ids(deleted), used = Leftovers.ids(new JSONArray(chats()));
        for (int i = 0; unsent != null && i < unsent.length(); i++) try { used.addAll(Leftovers.ids(attachments.get(unsent.optString(i)))); } catch (Exception gone) { /* Then there is nothing to keep. */ }
        unused.removeAll(used);
        leftovers().remove(unused);
    }
    JSONObject session(String id) {
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session != null && session.optString("id").equals(id)) return session;
        }
        return null;
    }
    /** A staged JSON copy invalidates JSONObject references, including an unrelated active conversation. */
    private void replaceSessions(JSONArray replacement) {
        sessions = replacement;
        if (active != null) {
            JSONObject restored = session(threadId);
            if (restored == null) clearActive();
            else active = restored;
        }
        turns.rebind();
    }
    private JSONArray withoutPendingSession(String id) {
        JSONArray remaining = new JSONArray();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session != null && session.optBoolean("deletionPending") && session.optString("id").equals(id)) continue;
            remaining.put(sessions.opt(i));
        }
        return remaining;
    }
    private boolean deleteRemote(String id, boolean retry) {
        try {
            call("thread/delete", obj("threadId", id));
            return true;
        } catch (Exception e) {
            // app-server v0.155.1 reports a missing root thread as "thread not found: <id>".
            // For a durable deletion tombstone that is already the requested end state.
            String message = unwrap(e).getMessage();
            if (retry && ("thread not found: " + id).equals(message)) return true;
            if (retry) event("notice", obj("message", t("Pending Codex conversations could not be deleted yet.")));
            else event("notice", obj("message", t("Codex conversation deletion will be retried later.")));
            return false;
        }
    }
    private void retryPendingDeletions() {
        if (!ready) return;
        ArrayList<String> completed = new ArrayList<>();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session != null && session.optBoolean("deletionPending")) {
                String remoteId = codexThreadId(session);
                if (remoteId.isBlank() || deleteRemote(remoteId, true)) completed.add(session.optString("id"));
            }
        }
        for (String id : completed) {
            JSONArray remaining = withoutPendingSession(id);
            try {
                persistSessions(remaining);
                replaceSessions(remaining);
            } catch (IOException e) {
                error("sessions.save", obj("message", t("Could not save conversation history.")));
                return;
            }
        }
    }
    private void onNotification(String method, JSONObject p) {
        Object previousOperation = diagnosticOperation;
        diagnosticOperation = new Object();
        try {
            if (method.startsWith("thread/realtime/")) { liveNotification(method, p); return; }
            if (method.equals("account/login/completed")) {
                // A cancelled sign-in may still report its end after the next one has begun.
                if (pendingLogin != null && p.opt("loginId") instanceof String id && !id.equals(pendingLogin.id())) return;
                Long began = loginStartFor(p);
                if (began != null) pendingLogin = null;
                loginInProgress = false;
                if (p.optBoolean("success")) {
                    boolean adding = false;
                    boolean previousSuppression = suppressStatePublish;
                    String stage = "login_mark_complete";
                    try {
                        adding = !addAccountRestoreKey.isBlank() && accountProfiles.hasPendingAddLogin();
                        if (adding) {
                            suppressStatePublish = true;
                            accountProfiles.markAddLoginCompleting();
                        }
                        stage = "login_account_read";
                        JSONObject accountData = requestAccount();
                        stage = "login_account_apply";
                        applyAccount(accountData);
                        stage = "login_limits_read";
                        readRateLimits();
                        if (adding) {
                            // Stop the isolated server before promoting its
                            // auth.json, so no late refresh write can race the
                            // promotion into the primary CODEX_HOME.
                            stage = "login_promote";
                            stopCodex();
                            accountProfiles.finishAddLogin(account);
                            processHome = codexHome.root();
                            stage = "login_restart";
                            start(false);
                        }
                        addAccountRestoreKey = ""; status = t("Connected");
                        try { JSONArray data = call("model/list", obj("limit", 100)).optJSONArray("data"); if (data != null) models = data; } catch (Exception ignored) {}
                    } catch (Exception loginError) {
                        DiagnosticFailure failure = loginFailure(loginError, stage, began);
                        if (adding) {
                            try {
                                stopCodex();
                                accountProfiles.restorePreparedAddLogin(true);
                            } catch (Exception restoreError) {
                                error("auth.login", obj("message", t("Could not restore the previous account: ") + unwrap(restoreError).getMessage()),
                                    loginFailure(restoreError, "login_restore", began));
                            }
                            addAccountRestoreKey = "";
                            processHome = codexHome.root();
                            account = new JSONObject(); rateLimits = new JSONObject();
                            try { start(); } catch (Exception ignored) { }
                        }
                        error("auth.login", obj("message", unwrap(loginError).getMessage()), failure);
                        JSONObject failed = new JSONObject(p.toString()); failed.put("success", false);
                        failed.put("error", unwrap(loginError).getMessage());
                        connections.codexFinished(false, failed.optString("error"));
                        event("login.completed", failed); publish(); return;
                    } finally {
                        suppressStatePublish = previousSuppression;
                        if (adding) publish();
                    }
                    event("diagnostics.cleared", obj("operation", "login"));
                    // Authentication already committed. A missing rollout must not
                    // turn a successful login into a failed credential transaction.
                    try { restoreConversation(); }
                    catch (Exception restoreError) { error("chat.resume", obj("message", unwrap(restoreError).getMessage()), restoreError); }
                } else {
                    error("auth.login", obj("message", p.optString("error", t("Login cancelled."))), loginFailure(null, "login_result", began));
                    try { restoreAccountAfterCancelledLogin(); }
                    catch (Exception restoreError) {
                        error("auth.login", obj("message", t("Could not restore the previous account: ") + unwrap(restoreError).getMessage()),
                            loginFailure(restoreError, "login_restore", began));
                    }
                }
                connections.codexFinished(p.optBoolean("success"), p.isNull("error") ? "" : p.optString("error"));
                event("login.completed", p); publish(); return;
            }
            if (method.equals("account/updated")) { readAccount(); readRateLimits(); publish(); return; }
            if (method.equals("account/rateLimits/updated")) { rateLimits = p; codexQuotaObservedAt = System.currentTimeMillis(); publish(); return; }
            if (method.equals("serverRequest/resolved")) {
                turns.codexSettled(p.opt("requestId")); return;
            }
            String remoteEventThreadId = p.optString("threadId");
            boolean implicitCurrentThread = remoteEventThreadId.isBlank();
            String eventThreadId = implicitCurrentThread ? threadId : localIdForCodexThread(remoteEventThreadId);
            JSONObject target = implicitCurrentThread ? active : (eventThreadId.isBlank() ? null : session(eventThreadId));
            boolean currentThread = implicitCurrentThread || eventThreadId.equals(threadId);
            if (method.startsWith("item/") && target != null) {
                JSONObject item = p.optJSONObject("item");
                boolean completed = method.equals("item/completed");
                trackLiveShell(remoteEventThreadId, p.optString("turnId"), item, completed);
                if (completed && item != null && item.optString("type").equals("agentMessage") && !item.optString("text").isBlank()
                        && !liveTaskTurn.isBlank() && liveTaskTurn.equals(p.optString("turnId")) && liveRemote.equals(remoteEventThreadId)
                        && Set.of("", "final_answer").contains(item.optString("phase"))) liveTaskAnswer = item.optString("text");
                turns.item(eventThreadId, method, p);
            } else if (method.equals("turn/started")) {
                JSONObject turn = p.optJSONObject("turn"); String started = turn == null ? "" : turn.optString("id");
                if (!eventThreadId.isBlank() && !started.isBlank() && !turns.owns(eventThreadId, started)) {
                    LiveShellStop pending = pendingLiveShellStop;
                    if (pending != null && pending.remote().equals(remoteEventThreadId) && !pending.turn().equals(started))
                        finishLiveShellStop(pending, false);
                    if (processRelease != null && !liveRemote.isBlank() && liveRemote.equals(remoteEventThreadId)) {
                        liveTaskTurn = started; liveTaskAnswer = "";
                        liveTaskCommands.clear();
                        liveReroutedModel = "";
                    }
                    runningTurns.put(eventThreadId, started);
                    persist();
                }
                ConsultGrant grant = consultGrants.get(eventThreadId);
                if (grant != null && grant.turnId.isBlank()) grant.turnId = started;
                syncCurrentTurn(); publish();
            } else if (method.equals("model/rerouted") && !liveTaskTurn.isBlank() && liveTaskTurn.equals(p.optString("turnId"))
                    && liveRemote.equals(remoteEventThreadId) && !p.optString("toModel").isBlank()) {
                liveReroutedModel = p.optString("toModel");
                publish();
            } else if (method.equals("turn/completed")) {
                JSONObject completedTurn = p.optJSONObject("turn");
                String completedId = completedTurn == null ? "" : completedTurn.optString("id");
                String runningId = runningTurns.get(eventThreadId);
                if (!completedId.isBlank() && runningId != null && !completedId.equals(runningId)) return;
                if (pendingConsultation != null && pendingConsultation.localThread.equals(eventThreadId))
                    finishConsultation(pendingConsultation, "cancelled", t("The Pro consultation was canceled because the original Codex task ended."), null);
                consultGrants.remove(eventThreadId);
                if (turns.owns(eventThreadId, completedId)) { turns.codexCompleted(eventThreadId, completedTurn); return; }
                if (!eventThreadId.isBlank()) runningTurns.remove(eventThreadId);
                if (target != null) { target.put("approvalPending", false); turns.codexCompleted(eventThreadId, completedTurn); }
                syncCurrentTurn();
                JSONObject turn = p.optJSONObject("turn");
                String completionStatus = turn == null ? "" : turn.optString("status");
                boolean interrupted = "interrupted".equals(completionStatus);
                JSONObject error = turn == null ? null : turn.optJSONObject("error");
                boolean failed = !interrupted && ("failed".equals(completionStatus) || error != null);
                if (delegatedTask != null && delegatedTask.local().equals(eventThreadId)) {
                    if (delegatedTask.turn().equals(completedId) && Set.of("completed", "failed", "interrupted").contains(completionStatus))
                        finishDelegatedTask(interrupted ? "interrupted" : failed ? "failed" : "completed", failed ? "turn_failed" : "", "", completedId);
                    else if (completedId.isBlank() || delegatedTask.turn().equals(completedId))
                        finishDelegatedTask("uncertain", "terminal_receipt_incomplete", "", delegatedTask.turn());
                }
                if (currentThread && (interrupted || failed)) status = interrupted ? t("Task stopped") : t("Task failed");
                if (target != null && !eventThreadId.isBlank() && !completedId.isBlank() && completedId.equals(runningId)
                        && "completed".equals(completionStatus) && error == null)
                    event("diagnostics.cleared", obj("operation", "chat", "_scope", eventThreadId));
                if (failed) error("chat.send", obj("threadId", eventThreadId, "message", error == null ? t("Task failed") : error.optString("message", t("Task failed"))), new DiagnosticFailure.RpcFailure("", error));
                taskNotification(interrupted ? "interrupted" : failed ? "failed" : "completed",
                    interrupted ? t("Task stopped") : failed ? t("Task failed") : t("Reply complete"),
                    interrupted ? t("The Codex task was stopped.") : failed ? t("The Codex task failed.") : t("Codex finished the task."), eventThreadId, "");
                persist(); publish();
                speakLinuxLiveResult(remoteEventThreadId, completedId, failed ? "failed" : completionStatus, error);
            } else if (method.equals("error")) {
                // Codex tries again by itself, or ends the turn and says why.
                if (p.optBoolean("willRetry") || turns.owns(eventThreadId, p.optString("turnId"))) return;
                JSONObject error = p.optJSONObject("error");
                error("chat.send", obj("threadId", eventThreadId, "message", error == null ? t("Codex request error") : error.optString("message", t("Codex request error"))), new DiagnosticFailure.RpcFailure("", error));
            }
        } catch (Exception e) {
            String remoteFailedThread = p.optString("threadId");
            String failedThread = remoteFailedThread.isBlank() ? threadId : localIdForCodexThread(remoteFailedThread);
            error(method.startsWith("account/") ? "auth.refresh" : method.startsWith("thread/") || method.startsWith("turn/") || method.startsWith("item/") || method.equals("error") ? "chat.send" : "other",
                obj("threadId", failedThread, "message", unwrap(e).getMessage()), e);
        } finally {
            diagnosticOperation = previousOperation;
        }
    }
    /** The stored picture behind an id of a picture or of an attachment. */
    String picture(String id) throws IOException {
        try { images.mime(id); return id; }
        catch (IOException notAPicture) {
            try { return attachments.get(id).getJSONObject("image").getString("id"); }
            catch (Exception notAnAttachment) { throw notAPicture; }
        }
    }
    private JSONObject readImage(String path) throws Exception {
        return new GeneratedFiles(context,documents).image(GeneratedFiles.path(path),images);
    }
    /** The pictures an item made or looked at, stored and described as an image part; null when it has none. */
    JSONObject image(JSONObject item, boolean completed) throws Exception {
        String type = item.optString("type");
        // Observation screenshots are tool context, not generated artwork for the persistent gallery.
        if (type.equals("dynamicToolCall") && (item.optString("tool").startsWith("mobile_phone_") || item.optString("name").startsWith("mobile_phone_"))) return null;
        boolean generation = type.equals("imageGeneration"), view = type.equals("imageView");
        // Temporary inspection renders are internal checks. Final links still open on demand.
        if(view && (item.optString("path").startsWith("/tmp/") || item.optString("path").toLowerCase(Locale.ROOT).endsWith(".svg")))return null;
        JSONArray outputs = null;
        if (type.equals("mcpToolCall") && item.optJSONObject("result") != null) outputs = item.getJSONObject("result").optJSONArray("content");
        if (type.equals("dynamicToolCall")) outputs = item.optJSONArray("contentItems");
        JSONArray encoded = new JSONArray();
        if (outputs != null) for (int i = 0; i < outputs.length(); i++) {
            JSONObject part = outputs.optJSONObject(i); if (part == null) continue;
            if (part.optString("type").equals("image")) encoded.put(part.optString("data"));
            else if (part.optString("type").equals("inputImage") && part.optString("imageUrl").startsWith("data:image/")) encoded.put(part.getString("imageUrl"));
        }
        if (!generation && !view && encoded.length() == 0) return null;
        if (!completed) return obj("images", new JSONArray(), "state", "generating");
        JSONArray attachments = new JSONArray();
        List<String> errors = new ArrayList<>();
        try {
            if (generation) {
                if (!item.isNull("failure") || item.optString("status").equals("failed"))
                    throw new IOException(t("Image generation failed. ") + (item.optJSONObject("failure") != null && "usageLimitExceeded".equals(item.getJSONObject("failure").optString("type")) ? t("Check your image usage limit.") : t("Please try again.")));
                String path = item.optString("savedPath", ""), result = item.optString("result", "");
                if (!path.isEmpty()) {
                    try { attachments.put(GeneratedFiles.guest(path) ? readImage(path) : images.importFile(new File(path))); }
                    catch (Exception e) { if (result.isEmpty()) throw e; attachments.put(images.importBase64(result, "")); }
                } else if (!result.isEmpty()) attachments.put(images.importBase64(result, ""));
                else throw new IOException(t("No image file in the result. Please generate it again."));
            } else if (view) attachments.put(readImage(item.getString("path")));
        } catch (Exception e) { errors.add(unwrap(e).getMessage()); }
        for (int i = 0; i < encoded.length(); i++) {
            try { attachments.put(images.importBase64(encoded.getString(i), "")); }
            catch (Exception e) { errors.add(t("Image ") + (i + 1) + ": " + unwrap(e).getMessage()); }
        }
        return obj("images", attachments, "state", errors.isEmpty() ? "completed" : "failed", "error", String.join("\n", errors));
    }
    /** The answer with this id, which is new in the chat when Codex starts one by itself. */
    JSONObject message(String local, String id) throws Exception {
        JSONObject chat = session(local); JSONArray messages = chat.getJSONArray("messages");
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.getJSONObject(i); if (m.optString("id").equals(id)) return m;
        }
        JSONObject m = obj("id", id, "role", "assistant", "text", "");
        messages.put(m); return m;
    }
    private void onRequest(Object id, String method, JSONObject p) { onRequest(rpc, id, method, p); }
    private void onRequest(RpcClient connection, Object id, String method, JSONObject p) {
        try {
            if (!method.equals("item/tool/call")) {
                String asking = p.optString("threadId").isBlank() ? threadId : localIdForCodexThread(p.optString("threadId")); JSONObject about = p;
                // A helper that Codex started itself has a conversation this app does not know. It asks for the turn that started it.
                if (asking.isEmpty() && runningTurns.size() == 1) { asking = runningTurns.keySet().iterator().next(); about = copy(p); about.remove("turnId"); }
                if (asking.isEmpty()) connection.respond(id, CodexRequests.answer(method, p, Approvals.Decision.CANCELLED));
                else if (!turns.codexAsks(asking, id, method, about, answer -> { try { connection.respond(id, answer); } catch (IOException gone) { /* Codex ended meanwhile. */ } }))
                    connection.reject(id, "This request is not supported.");
                return;
            }
            String requestThreadId = localIdForCodexThread(p.optString("threadId"));
            JSONObject requestSession = session(requestThreadId);
            if (requestSession == null) throw new IOException(t("Could not find the task for this conversation."));
            String requestWorkspaceKey = requestSession.optString("workspaceKey");
            String tool = p.getString("tool"); JSONObject args = p.getJSONObject("arguments");
            if (turns.codexTool(requestThreadId, p, (result, error) -> {
                try { connection.respond(id, error != null ? ToolCatalog.result(false, unwrap(error).getMessage()) : ToolCatalog.result(result)); }
                catch (IOException gone) { /* Codex ended meanwhile. */ }
            })) return;
            if (tool.equals("mobile_consult_pro")) {
                if (connection != rpc) throw new IOException(t("The Codex connection has changed."));
                if (args.length() != 1 || !(args.opt("prompt") instanceof String)) throw new IOException(t("Invalid Pro consultation details."));
                beginConsultation(connection, id, requestThreadId, p.optString("threadId"), p.optString("turnId"), args.getString("prompt"),
                    result -> connection.respond(id, result));
                return;
            }
            String previousToolThread = toolRequestThread;
            toolRequestThread = requestThreadId;
            try { withWorkspace(requestWorkspaceKey, () -> {
                if (PhoneToolCatalog.NAMES.contains(tool)) {
                    DelegatedTurnPolicy.checkPhoneToolForTurn(delegatedPolicy,
                        requestSession.optBoolean("signedHostTask"),
                        requestThreadId, p.optString("turnId"), tool);
                    if (tool.equals("mobile_phone_action") && permissionMode.equals("read-only"))
                        throw new IOException(t("Read-only mode permits screen inspection only. Change work permissions to control the device."));
                    connection.respond(id, PhoneUseService.execute(context, tool, args));
                } else if (ToolCatalog.WRITE.contains(tool)) {
                    connection.respond(id, ToolCatalog.result(true, mutate(tool, args).toString()));
                } else connection.respond(id, ToolCatalog.result(true, look(tool, args).toString()));
                return null;
            }); } finally { toolRequestThread = previousToolThread; }
        } catch (Exception e) {
            if (connection != null) try { connection.respond(id, ToolCatalog.result(false, unwrap(e).getMessage())); } catch (IOException ignored) {}
        }
    }
    private JSONObject mutate(String operation, JSONObject args) throws Exception {
        if (!ToolCatalog.WRITE.contains(operation)) throw new IOException(t("Unsupported file operation."));
        if (permissionMode.equals("read-only")) throw new IOException(t("Currently in read-only mode. Change the permission setting."));
        JSONObject result = documents.commit(documents.prepare(operation, args)); filesChanged(result);
        return result;
    }
    /** The tools that only look at the project. */
    JSONObject look(String tool, JSONObject args) throws Exception {
        return switch (tool) {
            case "mobile_list" -> documents.list(args.optString("path"));
            case "mobile_search" -> documents.search(args.getString("query"));
            case "mobile_grep" -> documents.grep(args);
            case "mobile_read" -> documents.read(args.getString("path"));
            default -> throw new IOException(t("Unknown file tool."));
        };
    }
    public void stop() {
        stopTerminalProcess();
        if (agentBridge != null) agentBridge.stopAll();
        PhoneUseService.stopControl();
        linux.cancel();
        io.execute(() -> { autoRestorePaused = true; stopNow(); });
    }
    private void trackLiveShell(String remote, String turn, JSONObject item, boolean completed) {
        if (remote.isBlank() || turn.isBlank() || item == null || !"commandExecution".equals(item.optString("type"))
                || !"unifiedExecStartup".equals(item.optString("source"))) return;
        if (!(item.opt("id") instanceof String itemId) || itemId.isBlank()) return;
        String processId = item.opt("processId") instanceof String id ? id : "";
        if (liveRemote.equals(remote) && liveTaskTurn.equals(turn))
            updateLiveCommand(liveTaskCommands, itemId, processId, item, completed);
        LiveShellStop pending = pendingLiveShellStop;
        if (pending != null && pending.remote().equals(remote) && pending.turn().equals(turn))
            updateLiveCommand(pending.commands(), itemId, processId, item, completed);
    }

    private static void updateLiveCommand(Map<String, String> commands, String itemId, String processId,
                                          JSONObject item, boolean completed) {
        if (completed) {
            if (commands.containsKey(itemId) && Objects.equals(commands.get(itemId), processId)
                    && item.opt("exitCode") instanceof Number)
                commands.remove(itemId);
        } else {
            // An ambiguous or missing process identity is never a termination target.
            commands.merge(itemId, processId, (first, next) -> first.equals(next) ? first : "");
        }
    }

    /** Stops what Codex does for a voice conversation on Linux, and the commands it left running. False when that is not what runs in this chat. */
    boolean stopLiveTurn(String local, Reply reply) throws Exception {
        String remote = liveRemote, turn = liveTaskTurn;
        if (processRelease == null || liveKey.isBlank() || !local.equals(liveLocal) || turn.isBlank() || !turn.equals(runningTurns.get(local))) return false;
        JSONObject request = obj("threadId", remote, "turnId", turn);
        if (pendingLiveShellStop != null) throw liveShellStopUncertain();
        LiveShellStop stop = new LiveShellStop(rpc, liveKey, remote, turn, new LinkedHashMap<>(liveTaskCommands), reply);
        pendingLiveShellStop = stop;
        try {
            call("turn/interrupt", request);
        } catch (Exception failure) {
            pendingLiveShellStop = null;
            throw failure;
        }
        // Drain notifications the transport queued before acknowledging the interrupt.
        io.execute(() -> listLiveShells(stop));
        return true;
    }

    private boolean liveShellStopCurrent(LiveShellStop stop) {
        return stop.connection() == rpc && stop.key().equals(liveKey) && stop.remote().equals(liveRemote);
    }

    private void listLiveShells(LiveShellStop stop) {
        if (pendingLiveShellStop != stop) return;
        if (!liveShellStopCurrent(stop)) {
            finishLiveShellStop(stop, false);
            return;
        }
        if (stop.commands().isEmpty()) {
            finishLiveShellStop(stop, true);
            return;
        }
        try {
            JSONArray terminals = call("thread/backgroundTerminals/list", obj("threadId", stop.remote()), 5).getJSONArray("data");
            // A newer turn or replacement connection may have been queued while list was in flight.
            io.execute(() -> terminateNextLiveShell(stop, terminals, 0, new HashSet<>()));
        } catch (Exception failure) {
            finishLiveShellStop(stop, false);
        }
    }

    private void terminateNextLiveShell(LiveShellStop stop, JSONArray terminals, int start,
                                        Set<String> attemptedProcesses) {
        if (pendingLiveShellStop != stop) return;
        if (!liveShellStopCurrent(stop)) {
            finishLiveShellStop(stop, false);
            return;
        }
        for (int i = start; i < terminals.length(); i++) {
            JSONObject terminal = terminals.optJSONObject(i);
            if (terminal == null) continue;
            if (!(terminal.opt("itemId") instanceof String itemId)
                    || !(terminal.opt("processId") instanceof String processId)) continue;
            if (processId.isBlank() || !processId.equals(stop.commands().get(itemId))
                    || !attemptedProcesses.add(processId)) continue;
            try {
                // The API cannot compare the item ID again after list or attest to OS exit.
                JSONObject result = call("thread/backgroundTerminals/terminate", obj("threadId", stop.remote(), "processId", processId), 5);
                if (result.optBoolean("terminated")) stop.commands().remove(itemId);
            } catch (Exception failure) {
                // Leave the command unresolved. A timed-out request must not be replayed.
            }
            int next = i + 1;
            // Process queued Live or turn changes before another request or the final reply.
            io.execute(() -> terminateNextLiveShell(stop, terminals, next, attemptedProcesses));
            return;
        }
        finishLiveShellStop(stop, stop.commands().isEmpty());
    }

    private void finishLiveShellStop(LiveShellStop stop, boolean requested) {
        pendingLiveShellStop = null;
        if (requested) stop.reply().complete(obj("ok", true), null);
        else stop.reply().complete(null, liveShellStopUncertain());
    }

    private IOException liveShellStopUncertain() {
        return new IOException(t("Could not confirm that all matching shell commands stopped."));
    }
    /** Stops Codex and the runner of Claude and Gemini, including installs and sign-ins. */
    private void stopNow() {
        stopTerminalProcess();
        turns.stopAll(); connections.stopped();
        if (agentBridge != null) { agentBridge.stopAll(); agentBridge.close(); }
        stopCodex();
    }
    /** Restarts only Codex (sign-in, account switch, config). Claude/Antigravity setup keeps running. */
    private void stopCodex() {
        if (pendingLogin != null) connections.codexFinished(false, "");
        pendingLogin = null;
        if (pendingConsultation != null) finishConsultation(pendingConsultation, "cancelled", t("The Pro consultation was canceled because Codex stopped."), null);
        consultGrants.clear(); consultMcpReady = false; consultMcpThread = ""; consultMcpError = ""; consultMcpThreads.clear();
        loginInProgress = false;
        PhoneUseService.stopControl(); disableDelegation();
        Process old = process; widgetProcess = null; process = null;
        if (old != null) {
            old.destroyForcibly();
            // Account switching replaces auth.json immediately after this
            // method returns. Wait briefly for the old app-server to exit so a
            // pending refresh cannot write its rotated auth after the target
            // profile has been staged.
            try { if (!old.waitFor(2, TimeUnit.SECONDS) && old.isAlive()) old.destroyForcibly(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        if (rpc != null) rpc.close(); rpc = null;
        if (consultMcp != null) consultMcp.close(); consultMcp = null;
        clearRunningState();
        ready = false; serverThreadId = ""; status = t("Disconnected");
        persist(); publish();
        stopServiceIfIdle();
    }
    /** Whether a config still declares the retired Pro MCP server (table or dotted keys). */
    static boolean retiredProBridgeConfigured(File config) {
        try { return config.isFile() && java.util.regex.Pattern.compile("(?m)^\\s*\\[?\\s*mcp_servers\\.\"?mobile_codex_pro\\b").matcher(dev.mobilecodex.app.core.Utf8Files.read(config.toPath())).find(); }
        catch (Exception e) { return false; }
    }
    File projectDirectory() { File dir = documents.directDirectory(); return dir == null ? workDir : dir; }
    /**
     * DocumentStore intentionally has one selected tree. Background turns must
     * nevertheless use their own project without changing the visible project.
     * Engine work is serialized on io, so a scoped switch is safe as long as it
     * is restored in finally before any state is published.
     */
    <T> T withWorkspace(String workspaceKey, Callable<T> work) throws Exception {
        String previous = documents.key();
        boolean switched = !Objects.equals(previous, workspaceKey);
        if (!switched) return work.call();
        borrowed++;
        try { documents.selectProject(workspaceKey == null ? "" : workspaceKey); return work.call(); }
        finally {
            documents.selectProject(previous);
            if (--borrowed == 0 && publishLater) { publishLater = false; publish(); }
        }
    }
    private void filesChanged(JSONObject result) {
        try {
            JSONObject payload = new JSONObject(result.toString());
            payload.put("threadId", toolRequestThread.isBlank() ? threadId : toolRequestThread);
            event("files.changed", payload);
        } catch (Exception ignored) { event("files.changed", result); }
    }
    static String providerBootstrap(String action,String binary,String install){
        String check="/usr/bin/python3 -c 'import ssl, json, pty' >/dev/null 2>&1 && /usr/bin/curl --version >/dev/null 2>&1 && test -s /etc/ssl/certs/ca-certificates.crt";
        if(action.equals("connect"))
            return "if ! ( "+check+" ); then "+install+" || exit $?; fi; ";
        if(action.equals("probe")){
            return "if [ ! -x "+binary+" ]; then printf '%s\\n' '{\"kind\":\"probe\",\"state\":\"missing\",\"auth\":\"signed_out\",\"models\":[]}'; exit 0; fi; "
                +"if ! ( "+check+" ); then printf '%s\\n' '{\"kind\":\"probe\",\"state\":\"unavailable\",\"auth\":\"unknown\",\"reason\":\"Phone tools need repair.\",\"models\":[]}'; exit 0; fi; ";
        }
        return "if [ ! -x "+binary+" ] || ! ( "+check+" ); then echo 'The agent is not installed.' >&2; exit 1; fi; ";
    }
    /** Every room tool is authorized again here, below the CLI/MCP boundary. */
    private void roomHost(String method, JSONObject p, Reply reply) {
        io.execute(() -> {
            try {
                switch (method) {
                    case "host.launch" -> {
                        String provider=p.getString("provider"),action=p.getString("action");
                        if(!Set.of("claude","agy").contains(provider)||!Set.of("probe","connect","logout","run").contains(action))throw new IOException("Invalid provider operation");
                        File directory=new File(p.getString("directory")).getCanonicalFile();
                        File allowed=new File(context.getFilesDir(),"rooms/work").getCanonicalFile();
                        if(!directory.toPath().startsWith(allowed.toPath()))throw new IOException("Invalid provider directory");
                        // A PC host runs the provider runtime itself; the phone runs it in its Linux guest below.
                        List<String> direct=devTools.providerCommand(provider,action,directory);
                        if(direct!=null){reply.complete(obj("argv",new JSONArray(direct)),null);return;}
                        // Rootfs snapshots can retain sync databases whose timestamps make -Sy
                        // skip a download. Force fresh metadata before the full upgrade; old
                        // package versions may already have disappeared from rolling mirrors.
                        // PRoot maps guest root to the app UID, so pacman's default
                        // DownloadUser=alpm cannot write the app-owned sync directory.
                        String configureDownloadUser =
                            "if [ \"$(pacman-conf DownloadUser 2>/dev/null)\" != root ]; then "
                            + "sed -i -e '/^[[:space:]]*DownloadUser[[:space:]]*=/d' "
                            + "-e '/^[[:space:]]*\\[options\\][[:space:]]*$/a DownloadUser = root' /etc/pacman.conf && "
                            + "[ \"$(pacman-conf DownloadUser)\" = root ] || { echo 'Could not configure the guest pacman download user.' >&2; exit 1; }; fi; ";
                        // Claude and Antigravity share one rootfs, so their package steps take turns
                        // (flock on fd 9, released as soon as pacman returns). A db.lck left by an
                        // interrupted pacman (cancelled setup, killed app) is removed only when no
                        // pacman process is alive; otherwise it would block every later sign-in.
                        String guardPackages =
                            "mc_db=${MC_PACMAN_DB:-/var/lib/pacman}; "
                            + "mc_busy() { for c in /proc/[0-9]*/cmdline; do a=$(tr '\\000' '\\n' < \"$c\" 2>/dev/null | head -n 1); [ \"${a##*/}\" = pacman ] && return 0; done; return 1; }; "
                            + "if command -v flock >/dev/null 2>&1 && mkdir -p \"$mc_db\" 2>/dev/null && [ -w \"$mc_db\" ]; then exec 9>\"$mc_db/.mobile-codex-setup.lock\"; "
                            + "flock -n 9 || { echo 'Waiting for another Claude or Gemini setup to finish installing packages...' >&2; "
                            + "flock -w 900 9 || { echo 'Another setup is still installing packages. Try again after it finishes.' >&2; exit 75; }; }; fi; "
                            + "mc_i=0; while [ -e \"$mc_db/db.lck\" ]; do "
                            + "if ! mc_busy; then echo 'Removing a package lock left by an interrupted install.' >&2; rm -f \"$mc_db/db.lck\" || exit 1; break; fi; "
                            + "[ $mc_i -eq 0 ] && echo 'Waiting for another package install to finish...' >&2; "
                            + "mc_i=$((mc_i+1)); [ $mc_i -ge 600 ] && { echo 'Another package install is still running. Try again after it finishes.' >&2; exit 75; }; sleep 1; done; "
                            + "mc_pacman() { pacman \"$@\" >&2; mc_s=$?; exec 9>&-; "
                            + "[ $mc_s -eq 0 ] || [ ! -e \"$mc_db/db.lck\" ] || echo 'The package database is locked by another install. Wait for it to finish, then tap Try again.' >&2; return $mc_s; }; ";
                        // Only explicit installation may modify packages. Read-only probes also work before Python exists.
                        String installPackages = "mc_pacman -Syyu --noconfirm --needed python curl ca-certificates";
                        String binary="/root/mobile-codex/"+provider+"/.local/bin/"+provider;
                        String bootstrap=providerBootstrap(action,binary,guardPackages+configureDownloadUser+installPackages);
                        ProcessBuilder builder=linux.agentCommand(bootstrap+"exec /usr/bin/python3 /workspace/provider-runtime.py "+provider+" "+action,directory,codexHome.root(),runtimeAliases());
                        reply.complete(obj("argv",new JSONArray(builder.command())),null);
                    }
                    case "host.tools" -> {
                        JSONObject lease=requireRoomLease(p);reply.complete(obj("tools",roomTools(lease.optString("mode"),lease.optBoolean("team"))),null);
                    }
                    case "host.tool" -> {
                        requireRoomLease(p);
                        String tool=p.getString("name");JSONObject arguments=p.optJSONObject("arguments");
                        if(arguments==null)arguments=obj();
                        Turns.Turn turn=turns.turn(p.optString("runId"));
                        if(turn==null)throw new IOException(t("The speaking turn has ended."));
                        turns.tool(turn,tool,arguments,callId(p),reply);
                    }
                    case "host.approve" -> {
                        Turns.Turn turn=turns.turn(p.optString("runId"));
                        if(turn==null){reply.complete(obj("allow",false),null);return;}
                        turns.permit(turn,p.getString("title"),parse(p.optString("detail","{}")),callId(p),decision->reply.complete(obj("allow",decision.allowed(),"note",decision.note()),null));
                    }
                    case "host.disconnected" -> {
                        turns.roomsGone();roomLeases.clear(); stopServiceIfIdle(); reply.complete(obj(),null);
                    }
                    default -> throw new IOException("Unsupported room host operation");
                }
            }catch(Exception e){reply.complete(null,unwrap(e));}
        });
    }
    private static String callId(JSONObject p) { return p.optString("callId", UUID.randomUUID().toString()); }
    private JSONObject requireRoomLease(JSONObject p) throws IOException {
        JSONObject lease=roomLeases.get(p.optString("runId"));if(lease==null)throw new IOException(t("The speaking turn has ended."));
        if(!p.optString("roomId").equals(lease.optString("roomId")))throw new IOException("Room changed");
        if(p.has("mode")&&!p.optString("mode").equals(lease.optString("mode")))throw new IOException("Room permission changed");
        if(p.has("projectKey")&&!p.optString("projectKey").equals(lease.optString("projectKey")))throw new IOException("Room project changed");
        return lease;
    }
    private JSONArray roomTools(String mode,boolean team) throws Exception {
        JSONArray out=new JSONArray();if(mode.equals("chat"))return out;
        JSONArray all=ToolCatalog.all();
        all.put(obj("type","function","name","mobile_exec","description","Run one shell command in the selected project. A command may run for up to 10 minutes; its output comes back when it ends.",
            "inputSchema",obj("type","object","properties",obj("command",obj("type","string","maxLength",8000)),"required",array("command"),"additionalProperties",false)));
        if(team)for(JSONArray more=ToolCatalog.team();more.length()>0;)all.put(more.remove(0));
        for(int i=0;i<all.length();i++){
            JSONObject tool=all.getJSONObject(i);String name=tool.optString("name");
            if(name.equals("mobile_consult_pro"))continue;
            if(mode.equals("read")&&!ToolCatalog.READ.contains(name)&&!ToolCatalog.TEAM.contains(name)&&!Set.of("mobile_phone_status","mobile_phone_apps","mobile_phone_screen").contains(name))continue;
            out.put(obj("name",name,"description",tool.optString("description"),"inputSchema",tool.getJSONObject("inputSchema")));
        }
        return out;
    }
    /** The supervisor for one shell command of an agent; the command itself goes to its input. */
    ProcessBuilder commandBuilder(File directory) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("python3", script("command-supervisor.py").getAbsolutePath()).directory(directory);
        devTools.configure(builder, codexHome.root(), runtimeAliases());
        builder.command().set(0, builder.environment().get("MC_PYTHON"));
        linux.configureEnvironment(builder.environment());
        return builder;
    }
    /** A helper program of the app, ready to run. */
    private File script(String name) throws IOException {
        File file = new File(context.getFilesDir(), name);
        try (InputStream in = context.getAssets().open("rooms/" + name)) { Files.copy(in, file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        return file;
    }
    private AgentBridge agentBridge() throws Exception {
        if (agentBridge == null) synchronized (this) {
            if (agentBridge == null) agentBridge = new AgentBridge(context, devTools, codexHome.root(), runtimeAliases(), this::roomHost, this::agentBridgeEvent);
        }
        return agentBridge;
    }
    private void agentBridgeEvent(String name, JSONObject data) {
        reconcileService();
        if (name.equals("agents.event")) { io.execute(() -> turns.event(data)); return; }
        if (name.equals("agents.setup")) { io.execute(() -> connections.runnerEvent(data)); return; }
        if (name.equals("agents.error") || name.equals("agents.lifecycle")) io.execute(connections::runnerLost);
        if (name.equals("agents.providers")) io.execute(() -> { mergeAgentProviders(data.optJSONArray("providers")); publish(); });
        event(name, data);
    }
    /** What Connections needs from the rest of the engine. */
    private final class ConnectionsHost implements Connections.Host {
        public void runner(String action, JSONObject args, Reply reply) {
            bridgeRequest(action, args, (result, error) -> io.execute(() -> reply.complete(result, error)));
        }
        public JSONObject provider(String runner) {
            for (int i = 0; i < agentProviders.length(); i++) if (agentProviders.optJSONObject(i).optString("id").equals(runner)) return agentProviders.optJSONObject(i);
            return null;
        }
        public JSONObject codex() {
            JSONArray rows = (JSONArray) uiJsonCopy(models);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                boolean fast;
                try { fast = !fastServiceTier(row.optString("model", row.optString("id"))).isEmpty(); } catch (IOException none) { fast = false; }
                try { row.put("fast", fast); } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
            }
            return obj("authState", authState, "authError", t(authError), "account", account, "accounts", accountProfiles.list(), "models", rows,
                "rateLimits", rateLimits, "observedAt", codexQuotaObservedAt);
        }
        public JSONObject beginCodexLogin() throws Exception { return beginLogin(true); }
        public void cancelCodexLogin(String loginId) throws Exception { cancelLogin(obj("loginId", loginId)); }
        public void signOutCodex() throws Exception { logout(); }
        public JSONObject linux() { return linux.status(); }
        public void installLinux() throws Exception {
            context.startForegroundService(new Intent(context, EngineService.class));
            linux.install(codexHome.root(), runtimeAliases());
        }
        public void enableLinux() {
            linux.setEnabled(true); linuxCodex.check();
            // Restored chats learn about the new tools on their next turn; one that is running is left alone.
            if (!hasRunningTurns()) serverThreadId = "";
        }
        public void cancelLinux() { linux.cancel(); }
        public void openBrowser(String url) throws IOException { SignInBrowser.open(context, url); }
        public void finished(String message) { SignInBrowser.finished(context, message); notice(message, "success"); }
        public void notice(String message, String tone) { event("notice", obj("message", message, "tone", tone)); }
        public void later(long milliseconds, Runnable task) {
            if (!timer.isShutdown()) timer.schedule(() -> { if (!io.isShutdown()) io.execute(task); }, milliseconds, TimeUnit.MILLISECONDS);
        }
        public void changed() { publish(); }
    }
    private void mergeAgentProviders(JSONArray providers) {
        if (providers == null) return;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject provider = providers.optJSONObject(i); if (provider == null) continue;
            usageWidgets.provider(provider);
            int at = -1;
            for (int j = 0; j < agentProviders.length(); j++) if (agentProviders.optJSONObject(j).optString("id").equals(provider.optString("id"))) at = j;
            try { if (at < 0) agentProviders.put(provider); else agentProviders.put(at, provider); } catch (Exception ignored) {}
            connections.providerChecked(provider.optString("id"));
        }
    }
    void agentRequest(String action, JSONObject args, Reply reply) throws Exception {
        if (testAgentTransport != null) testAgentTransport.handle(action, args, reply);
        else agentBridge().handle(action, args, reply);
    }
    void stopAgent(String runId) {
        if (testAgentTransport != null) testAgentTransport.handle("agents.stop", obj("runId", runId), (r, e) -> {});
        else if (agentBridge != null) agentBridge.stop(runId);
    }
    private File runtimeAliases() throws Exception { return devTools.aliases(); }
    private JSONObject runTerminal(String command) throws Exception {
        if (terminal.busy()) throw new IOException(t("A terminal command is running."));
        if (command.isBlank()) throw new IOException(t("Enter a command."));
        documents.requireWorkspaceAvailable();
        if (documents.workspace().optBoolean("selected") && documents.directDirectory() == null)
            throw new IOException(t("Cannot run a shell in this document-provider folder. Check device file access or use the app-internal workspace in a general chat."));
        ProcessBuilder builder;
        boolean useLinux = linux.status().optBoolean("enabled");
        if (useLinux) builder = linux.command(command, projectDirectory(), codexHome.root(), runtimeAliases());
        else {
            builder = new ProcessBuilder(devTools.shell(command)).directory(projectDirectory());
            devTools.configure(builder, codexHome.root(), runtimeAliases());
            linux.configureEnvironment(builder.environment());
        }
        builder.redirectErrorStream(true);
        devTools.attachTerminal(builder, script("terminal_io.py"));
        context.startForegroundService(new Intent(context, EngineService.class));
        try { return terminal.start(builder); }
        catch (Exception error) { stopServiceIfIdle(); throw error; }
    }
    private void stopTerminalProcess() {
        try { terminal.stop(null); } catch (IOException ignored) {}
    }
}
