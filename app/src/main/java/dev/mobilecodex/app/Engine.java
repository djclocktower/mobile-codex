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
    /** State events are frequent and cross the WebView bridge, so only expose a bounded tail. */
    private static final int SNAPSHOT_MESSAGE_LIMIT = 40;
    public interface Ui {
        void event(String name, JSONObject data);
        void approval(Approval approval);
    }
    public interface Reply { void complete(JSONObject result, Throwable error); }
    /** Narrow in-process seam for protocol regression tests; production always uses RpcClient. */
    interface TestTransport { JSONObject call(String method, JSONObject params) throws Exception; }
    interface TestAgentTransport { void handle(String action, JSONObject args, Reply reply); }
    public static final class Approval {
        public final String id = UUID.randomUUID().toString();
        public final String title, message;
        public final CompletableFuture<Boolean> decision = new CompletableFuture<>();
        Approval(String title, String message) { this.title = title; this.message = message; }
    }
    private final Context context;
    private final UsageWidgetStore usageWidgets;
    public final DocumentStore documents;
    final ImageStore images;
    final AttachmentStore attachments;
    public final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService approvalTimer = Executors.newSingleThreadScheduledExecutor();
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
    private final Map<String, String> runningTurns = new HashMap<>();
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
    private JSONObject effectiveMember(JSONObject member) {
        if (!fullTeamAccess || member == null || !Set.of("claude","gemini").contains(member.optString("id"))) return member;
        try { return new JSONObject(member.toString()).put("mode","write").put("approvalMode","allow-all"); }
        catch (JSONException e) { throw new IllegalStateException(e); }
    }
    private final Map<String, PendingRequest> requests = new LinkedHashMap<>();
    private final TerminalSession terminal = new TerminalSession((name, data) -> {
        event(name, data);
        if (name.equals("terminal.state") && !data.optBoolean("running") && !io.isShutdown()) io.execute(this::stopServiceIfIdle);
    });
    private String status = t("Ready to start"), threadId = "", turnId = "", serverThreadId = "";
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
    private String codexQuotaAccount="";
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
    private Approval pendingApproval;
    private File stateFile;
    private SessionStore sessionStore;
    private final File workDir;
    private final CodexHome codexHome;
    /** CODEX_HOME used by the currently running app-server. Add-login uses an
     * isolated temporary home until the new credential is durably promoted. */
    private File processHome;
    private final AccountProfiles accountProfiles;
    private final PersonalInstructions instructions;
    private final ProviderSettings providerSettings;
    private final ProviderInstructions providerInstructions;
    private final DevTools devTools;
    private final LinuxRuntime linux;
    private final LinuxCodexRuntime linuxCodex;
    private File processRelease;
    private Set<File> mountedProjects = Collections.emptySet();
    private boolean voiceStartup;
    private AgentBridge agentBridge;
    private final Connections connections;
    private final java.util.concurrent.atomic.AtomicInteger agentRequests = new java.util.concurrent.atomic.AtomicInteger();
    /** Tool permission keyed by a unique agent turn, never shared between participants. */
    private final Map<String, JSONObject> roomLeases = new ConcurrentHashMap<>();
    private volatile Process roomCommand;
    private volatile String roomCommandRunId = "";
    /** Agents invited before a new chat's first message creates its session. */
    private JSONArray draftAgents = new JSONArray();
    private JSONArray agentProviders = new JSONArray();
    /** A parallel reply batch; explicit follow-ups start after the batch finishes. */
    private static final class AgentTurn {
        final String id, runId = UUID.randomUUID().toString(), cursorId;
        final JSONObject message;
        String status = "responding";
        private long workStarted = SystemClock.elapsedRealtime(), workMs;
        private boolean workEnded;
        boolean sideEffectsPossible;
        long workTime() {
            return workMs + (workStarted < 0 ? 0 : Math.max(0, SystemClock.elapsedRealtime() - workStarted));
        }
        boolean clockRunning() { return workStarted >= 0 && !workEnded; }
        void setStatus(String next) {
            if (!workEnded) {
                if ("waiting".equals(next) || "approval".equals(next)) {
                    workMs = workTime(); workStarted = -1;
                } else if (workStarted < 0) workStarted = SystemClock.elapsedRealtime();
            }
            status = next;
        }
        void finishWork() {
            if (workEnded) return;
            workMs = workTime(); workStarted = -1; workEnded = true;
            try { message.put("workMs", workMs); } catch (Exception ignored) {}
        }
        AgentTurn(String id, JSONObject message, String cursorId) {
            this.id = id; this.message = message; this.cursorId = cursorId;
        }
    }
    private static final class GroupRun {
        final String local;
        TeamPlan plan;
        final Set<String> queue = new LinkedHashSet<>();
        final Map<String, Set<String>> queueCallers = new LinkedHashMap<>();
        JSONArray codexCallers = new JSONArray().put("user");
        final Map<String, AgentTurn> active = new LinkedHashMap<>();
        JSONArray context;
        int codexFrom = -1; boolean cancelled, codexRunning, initialDispatch = true, failed;
        String current = "", model = "", effort = "", codexCursor = "", writer = "";
        JSONArray invitedImages;
        final Set<String> attempted=new LinkedHashSet<>();
        boolean quotaEnabled,delegationUsed,codexSideEffectsPossible,heldPhase;
        int quotaThreshold=10;
        String quotaAccount="",delegatedSource="",delegatedTarget="",delegationReason="",delegationProgress="";
        String rootText="",initialServiceTier;
        JSONArray initialCodexInput;
        QuotaHandoff pendingHandoff;
        GroupRun(String local) { this.local = local; }
    }
    private record QuotaHandoff(String source,String target,String runId) {}
    private record AgentConsent(GroupRun group, AgentTurn turn, JSONObject params, Reply reply) {}
    private final ArrayDeque<AgentConsent> agentConsents = new ArrayDeque<>();
    private volatile GroupRun group;
    // Only explicitly armed queues may run automatically in this process.
    // Restored queues require a user action; a crashed delivery is never replayed.
    private final Set<String> armedChatQueues = new HashSet<>();
    private static final int MAX_QUEUED_MESSAGES = 20;
    private static final int MAX_INVOCATIONS = 200;
    private record CodexInvocation(String id, String turnId, long started) {}
    private final Map<String, CodexInvocation> codexInvocations = new HashMap<>();
    private Approval agentApproval;
    private AgentConsent activeAgentConsent;
    private String addAccountRestoreKey = "";
    private record PendingRequest(RpcClient connection, Object id, String method, JSONObject params) {}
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
    private final Notebook notebook;
    private volatile ScheduledFuture<?> taskTimer;
    private String runningCard="";
    private long boardVersion,checkedScheduledUsage;
    private boolean checkingScheduledUsage;
    private static int scheduledUsed(JSONObject chat){
        return chat!=null&&java.time.LocalDate.now().toString().equals(chat.optString("boardDate"))?chat.optInt("boardUsed"):0;
    }
    private int scheduledUsed(){ return scheduledUsed(active); }
    private boolean debitScheduledCall(GroupRun run,JSONObject owner,String next){
        if(runningCard.isEmpty())return true;
        if(owner==null){run.plan.stop("The scheduled task's chat is no longer available");return false;}
        // Invited agents keep working in the background; Codex can only run in the open chat.
        if(active!=owner&&AgentGroup.CODEX.equals(next)){run.plan.stop("Another chat was opened during this scheduled task. Reopen its chat and run it again.");return false;}
        int used=scheduledUsed(owner);
        if(used>=owner.optInt("boardCap",12)){run.plan.stop("Daily task budget reached");return false;}
        try{
            owner.put("boardDate",java.time.LocalDate.now().toString()).put("boardUsed",used+1);
            boardVersion++;
            persistSessions(sessions);
            return true;
        }catch(Exception e){run.plan.stop("Unable to record the scheduled call");return false;}
    }
    private boolean refreshingScheduledUsage(long now)throws Exception{
        if(checkingScheduledUsage&&now-checkedScheduledUsage<120000)return true;
        if(testTransport!=null||now-checkedScheduledUsage<60000)return false;
        checkedScheduledUsage=now;
        readRateLimits();
        if(account.length()==0)throw new IOException("Sign in before running tasks.");
        if(!AgentGroup.grouped(active))return false;
        checkingScheduledUsage=true;
        try{
            agentRequest("agents.providers.check",obj("force",true),(result,error)->io.execute(()->{
                checkingScheduledUsage=false;
                if(error==null&&result!=null)mergeAgentProviders(result.optJSONArray("providers"));
                publish();tickBoard();
            }));
        }catch(Exception e){checkingScheduledUsage=false;throw e;}
        return true;
    }
    private String memory(TeamPlan plan,String id)throws Exception{
        if(!plan.settings.has("budget"))return "";
        return Notebook.context(notebook.list(accountProfiles.activeKey(),documents.key()),id);
    }
    private String profiledEffort(TeamPlan plan,String provider,String model,String current){
        if(plan.profile.equals("balanced"))return current;
        JSONArray catalog=models;
        if(!provider.equals("codex")){
            catalog=null;
            for(int i=0;i<agentProviders.length();i++){
                JSONObject cap=agentProviders.optJSONObject(i);
                if(cap!=null&&provider.equals(cap.optString("id")))catalog=cap.optJSONArray("models");
            }
        }
        for(int i=0;catalog!=null&&i<catalog.length();i++){
            JSONObject row=catalog.optJSONObject(i);
            if(row!=null&&model.equals(row.optString("model",row.optString("id"))))
                return Workload.effort(plan.profile,current,row.optJSONArray(provider.equals("codex")?"supportedReasoningEfforts":"efforts"));
        }
        return current;
    }
    private boolean overLimit(TeamPlan plan,JSONObject owner,String id){
        if(!plan.settings.has("ceiling"))return false;
        QuotaDelegation.Peer peer=quotaPeer(owner,id);
        return peer!=null&&Double.isFinite(peer.remaining())&&100-peer.remaining()>=plan.ceiling;
    }
    private Set<String> candidates(JSONObject owner,TeamPlan plan,boolean ignoreLimit){
        Set<String> eligible=new LinkedHashSet<>();
        for(String id:AgentGroup.participants(owner)){
            QuotaDelegation.Peer peer=quotaPeer(owner,id);
            if(peer==null||!peer.available()||(!ignoreLimit&&overLimit(plan,owner,id)))continue;
            if(plan.settings.optBoolean("code")&&peer.access()==0)continue;
            if(!ignoreLimit&&!runningCard.isEmpty()){
                JSONObject card=TaskBoard.find(owner,runningCard);
                if(card!=null&&card.optBoolean("waitingReset")&&!Double.isFinite(peer.remaining()))continue;
            }
            eligible.add(id);
        }
        return eligible;
    }
    private String taskLock(){
        return array(accountProfiles.activeKey(),documents.key(),permissionMode,approvalMode,agentsView()).toString();
    }
    private JSONObject boardAction(JSONObject args)throws Exception{
        requireChatScope(args);
        if(active==null||!documents.key().equals(active.optString("workspaceKey")))throw new IOException("Send a message in this project first.");
        String cmd=args.optString("action");
        if(cmd.equals("cap")){
            int old=active.optInt("boardCap",12);
            try{active.put("boardCap",Math.min(60,Math.max(1,args.getInt("value"))));persistSessions(sessions);}
            catch(Exception e){active.put("boardCap",old);throw e;}
            boardVersion++;publish();
        }else if(!cmd.equals("list")){
            long now=System.currentTimeMillis();
            JSONArray before=new JSONArray(TaskBoard.rows(active).toString());
            try{
                if(cmd.equals("add")){
                    JSONObject team=args.getJSONObject("team");
                    new TeamPlan(team,AgentGroup.participants(active));
                    if(!team.has("budget"))throw new IOException("Set a call budget first.");
                    TaskBoard.add(active,args,taskLock(),now);
                }else TaskBoard.change(active,args.getString("id"),cmd,taskLock(),now);
                if(TaskBoard.armed(active))context.startForegroundService(new Intent(context,EngineService.class));
                persistSessions(sessions);
            }catch(Exception e){active.put("board",before);throw e;}
            boardVersion++;publish();
        }
        return obj("rows",uiJsonCopy(TaskBoard.rows(active)),"used",scheduledUsed(),"cap",active.optInt("boardCap",12));
    }
    private void scheduleBoard(){
        if(autoRestorePaused||!TaskBoard.armed(active)){
            if(taskTimer!=null)taskTimer.cancel(false);
            taskTimer=null;
        }else if(taskTimer==null){
            taskTimer=approvalTimer.scheduleWithFixedDelay(()->{
                if(!io.isShutdown())io.execute(this::tickBoard);
            },2,15,TimeUnit.SECONDS);
        }
    }
    private void endCard(GroupRun run,String status){
        if(runningCard.isEmpty())return;
        JSONObject card=TaskBoard.find(session(run.local),runningCard);
        runningCard="";boardVersion++;
        if(card!=null)try{card.remove("waitingReset");TaskBoard.finish(card,status,run.plan.reason,System.currentTimeMillis());}catch(Exception ignored){}
    }
    private long quotaReset(String id,TeamPlan plan,long now){
        UsageWidgetData data=null;
        if("codex".equals(id))data=UsageWidgetData.codex(rateLimits,codexQuotaObservedAt);
        else for(int i=0;i<agentProviders.length();i++){
            JSONObject cap=agentProviders.optJSONObject(i);
            if(cap!=null&&AgentGroup.agent(id)[1].equals(cap.optString("id")))data=UsageWidgetData.provider(cap);
        }
        if(data==null)return 0;
        return data.current(now).stream().filter(r->100-r.remaining()>=plan.ceiling&&r.resetsAt()>now)
            .mapToLong(UsageWidgetData.Limit::resetsAt).max().orElse(0);
    }
    private void tickBoard(){
        long now=System.currentTimeMillis();
        if(active==null||!runningCard.isEmpty()||busy||loginInProgress||autoRestorePaused||terminal.busy()
            ||pendingApproval!=null||!armedChatQueues.isEmpty()||!addAccountRestoreKey.isBlank())return;
        try{ensureEngineIdle();}catch(IOException wait){return;}
        JSONObject task=TaskBoard.due(active,now);
        if(task==null)return;
        boardVersion++;
        try{
            if(scheduledUsed()>=active.optInt("boardCap",12)){
                long tomorrow=java.time.LocalDate.now().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                task.put("due",tomorrow).put("note","Daily task budget reached. Waiting until tomorrow.");
                persist();publish();return;
            }
            if(!taskLock().equals(task.optString("lock"))||!documents.key().equals(active.optString("workspaceKey"))){
                TaskBoard.finish(task,"paused","Account, project, access or team changed. Review before resuming.",now);
                persist();publish();return;
            }
            try{
                documents.requireWorkspaceAvailable();
                start();
                if(account.length()==0)throw new IOException("Sign in before running tasks.");
                if(refreshingScheduledUsage(now))return;
            }catch(Exception e){
                TaskBoard.retryBeforeDispatch(task,e.getMessage(),now);persist();publish();return;
            }
            JSONObject settings=task.getJSONObject("team");
            TeamPlan plan=new TeamPlan(settings,AgentGroup.participants(active));
            String text=task.getString("text");
            boolean weighted=plan.auto()&&AgentGroup.mentions(text,active).isEmpty();
            Collection<String> needed=weighted?candidates(active,plan,true):plan.managed()?AgentGroup.participants(active):AgentGroup.targets(text,active);
            long reset=weighted?Long.MAX_VALUE:0;
            boolean blocked=false;
            boolean mustVerify=task.optBoolean("waitingReset");
            if(mustVerify&&weighted)blocked=true;
            for(String id:needed){
                if(weighted&&settings.optJSONObject("weights")!=null&&settings.optJSONObject("weights").optInt(id)==0)continue;
                QuotaDelegation.Peer peer=quotaPeer(active,id);
                if(mustVerify&&(peer==null||!Double.isFinite(peer.remaining()))){
                    if(weighted){blocked=true;continue;}
                    blocked=true;reset=0;break;
                }
                if(!overLimit(plan,active,id)){
                    if(weighted){blocked=false;break;}
                    continue;
                }
                blocked=true;
                long until=quotaReset(id,plan,now);
                if(weighted)reset=Math.min(reset,until>0?until:Long.MAX_VALUE);
                else reset=Math.max(reset,until);
            }
            if(blocked){
                boolean resume=task.optBoolean("resumeQuota")&&reset>now&&reset<Long.MAX_VALUE;
                task.put("waitingReset",resume).put("status",resume?"queued":"paused").put("note",resume?"Waiting for reported reset":"Usage threshold reached");
                if(resume)task.put("due",reset+15000);
                persist();publish();return;
            }
            task.put("started",now).put("status","running").put("note","").put("checkpoint",lastMessageId(active.getJSONArray("messages")));
            persistSessions(sessions);
            runningCard=task.getString("id");
            send(text,task.optString("model"),task.optString("effort"),null,null,null,false,false,null,settings);
        }catch(Exception e){
            runningCard="";
            try{TaskBoard.finish(task,"failed",e.getMessage(),now);}catch(Exception ignored){}
            persist();publish();
            taskNotification("failed",t("Scheduled task paused"),t("Check Tasks before retrying."),threadId,"");
        }
    }
    private void intervene(JSONObject args)throws Exception{
        requireChatScope(args);
        GroupRun run=group;
        String id=args.getString("id");
        if(run==null||!threadId.equals(run.local)||!AgentGroup.participants(active).contains(id))throw new IOException("This run ended.");
        if(args.has("text")){
            String text=args.getString("text").trim();
            if(text.isEmpty()||text.length()>2000)throw new IOException("Enter up to 2,000 characters.");
            run.plan.direction.put(id,text);
        }else if(args.optBoolean("paused"))run.plan.paused.add(id);
        else run.plan.paused.remove(id);
        checkpoint(run,"running");persist();publish();
        if(!run.plan.paused.contains(id)&&run.queue.contains(id))advanceGroup(run);
    }

    public Engine(Context context) {
        notebook=new Notebook(context);
        this.context = context;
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
        workDir = new File(context.getFilesDir(), "workspace"); workDir.mkdirs();
        stateFile = new File(context.getFilesDir(), "sessions.json");
        sessionStore = new SessionStore(stateFile);
        try { sessions = sessionStore.sessions(); } catch (IOException impossible) { throw new IllegalStateException(impossible); }
        if (!sessionStore.recoveryRequired()) {
            restoreSessionProjects();
            try{for(int i=0;i<sessions.length();i++)TaskBoard.recover(sessions.optJSONObject(i));}
            catch(org.json.JSONException e){throw new IllegalStateException(e);}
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
            if (pendingApproval != null && !pendingApproval.decision.isDone()) ui.approval(pendingApproval);
            if (pendingConsultation != null) ui.event("pro.consult", (JSONObject) uiJsonCopy(pendingConsultation.prepared));
            requests.forEach((key, request) -> event("server.request", obj("key", key, "method", request.method, "params", requestUiParams(request))));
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
    public void observe(Ui observer) { observers.add(observer); io.execute(() -> { if (observers.contains(observer)) { promoteWidgetRuntime(); observer.event("state", snapshot()); if (pendingApproval != null && !pendingApproval.decision.isDone()) observer.approval(pendingApproval); if (pendingConsultation != null) observer.event("pro.consult", (JSONObject) uiJsonCopy(pendingConsultation.prepared)); requests.forEach((key, request) -> observer.event("server.request", obj("key", key, "method", request.method, "params", requestUiParams(request)))); } else if (ui == null && observers.isEmpty()) releaseWidgetRuntime(); }); }
    public void unobserve(Ui observer) { observers.remove(observer); }
    void setTestTransport(TestTransport value) { testTransport = value; }
    void setTestAgentTransport(TestAgentTransport value) { testAgentTransport = value; }
    void setTestAccountValidation(boolean value) { testAccountValidation = value; }
    File processHomeForTest() { return processHome; }
    private void event(String name, JSONObject data) {
        Ui current = ui; if (current != null) current.event(name, data); for (Ui observer : observers) if (observer != current) observer.event(name, data);
    }
    private JSONObject requestUiParams(PendingRequest request) {
        try {
            JSONObject result = new JSONObject(request.params.toString());
            String local = localIdForCodexThread(result.optString("threadId"));
            if (!local.isBlank()) result.put("threadId", local);
            return result;
        } catch (Exception ignored) { return request.params; }
    }
    static Intent taskNotificationIntent(Context context, String kind, String title, String message, String thread, String approval) {
        return new Intent(context, CodexNotificationReceiver.class).setAction(CodexNotificationReceiver.ACTION)
            .putExtra("kind", kind).putExtra("title", title).putExtra("message", message)
            .putExtra("threadId", thread == null ? "" : thread).putExtra("approvalId", approval == null ? "" : approval);
    }
    private void taskNotification(String kind, String title, String message, String thread, String approval) {
        context.sendBroadcast(taskNotificationIntent(context, kind, title, message, thread, approval));
    }
    private JSONObject snapshot() {
        JSONArray summaries = new JSONArray();
        for (int i = sessions.length() - 1; i >= 0; i--) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null || s.optBoolean("deletionPending")) continue;
            String title = s.optString("title");
            summaries.put(obj("id", s.optString("id"), "title", "Voice conversation".equals(title) ? t(title) : title,
                "workspace", s.optString("workspace"), "workspaceKey", s.optString("workspaceKey"), "projectId", documents.projectId(s.optString("workspaceKey")),
                "busy", runningTurns.containsKey(s.optString("id")) || s.optJSONObject("proOperation") != null || groupRunning(s.optString("id")),
                "approvalPending", s.optBoolean("approvalPending")));
        }
        return obj("ready", ready, "busy", busy, "status", t(status), "account", account, "sessionStorage", sessionStore.status(),
            "authState", authState, "authError", t(authError),
            "accounts", accountProfiles.list(), "rateLimits", rateLimits, "models", models, "workspace", documents.workspace(), "projects", documents.projects(), "sessions", summaries,
            "threadId", threadId, "turnId", turnId, "live", obj("key", liveKey, "threadId", liveLocal,
                "model", liveConfiguredModel, "reroutedModel", liveReroutedModel), "proBusy", (pendingConsultation != null && pendingConsultation.localThread.equals(threadId)) || (active != null && active.optJSONObject("proOperation") != null),
            "pendingProConsultation", pendingConsultation == null ? JSONObject.NULL : uiJsonCopy(pendingConsultation.prepared),
            "consultProAvailable", consultProAvailable(),
            "consultProUnavailableReason", consultProAvailable() ? "" : t(consultMcpError),
            "turnDiff", active == null ? "" : active.optString("turnDiff"), "messages", snapshotMessages(),
            "messageHistory", messageHistory(active == null ? null : active.optJSONArray("messages"), snapshotMessageStart()),
            "fastMode", active != null && active.optBoolean("fastMode"),
            "agents", connections.snapshot(), "invited", agentsView(), "agentProviders", uiJsonCopy(agentProviders), "agentRun", agentRunView(), "teamPlan", teamPlanView(),
            "teamSettings",active==null?null:uiJsonCopy(active.optJSONObject("teamSettings")),
            "taskRevision",boardVersion,"quotaObserved",codexQuotaObservedAt,
            "providerDefaults", providerSettings.defaults(), "localModels", providerSettings.localProfiles(), "widgetsEnabled", providerSettings.widgets(), "quotaDelegation",providerSettings.delegation(),
            "codexName", active==null?providerSettings.preference("codex").optString("name","Codex"):active.optString("codexName","Codex"),
            "codexAlias", active==null?providerSettings.preference("codex").optString("alias"):active.optString("codexAlias"),
            "sessionModel", active==null?"":active.optString("model"), "sessionEffort",active==null?"":active.optString("effort"),
            "queuedMessages", queuedMessagesView(), "queueArmed", armedChatQueues.contains(threadId), "invocations", invocationView(), "codexClock", codexClockView(threadId),
            "pendingDeletionCount", pendingDeletionCount(), "devtools", devTools.status(), "linux", linux.status(),
            "phone", PhoneUseService.status(context), "phoneToolsAvailable", active == null || active.optInt("phoneToolsVersion") >= 1, "delegation", delegationView(),
            "fullTeamAccess", fullTeamAccess, "permissions", permissionMode, "approvalMode", approvalMode, "allFilesAccess", (Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager() : context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED),
            "directWorkspace", documents.directDirectory() != null, "cwd", projectDirectory().getAbsolutePath(), "terminal", terminal.snapshot());
    }
    /** Return the most recent messages in their original chronological order. */
    private JSONArray snapshotMessages() {
        JSONArray messages = active == null ? null : active.optJSONArray("messages");
        if (messages == null) return new JSONArray();
        int start = Math.max(0, messages.length() - SNAPSHOT_MESSAGE_LIMIT);
        JSONArray result = new JSONArray();
        // MainActivity serializes events after crossing to the UI thread.
        // Copy this bounded page so a later streaming delta cannot mutate an
        // already-emitted state snapshot before WebView serialization.
        for (int i = start; i < messages.length(); i++) result.put(uiJsonCopy(messages.opt(i)));
        return result;
    }
    private static Object uiJsonCopy(Object value) {
        try {
            if (value instanceof JSONObject) return new JSONObject(value.toString());
            if (value instanceof JSONArray) return new JSONArray(value.toString());
        } catch (Exception ignored) { }
        return value;
    }
    private int snapshotMessageStart() {
        JSONArray messages = active == null ? null : active.optJSONArray("messages");
        return messages == null ? 0 : Math.max(0, messages.length() - SNAPSHOT_MESSAGE_LIMIT);
    }
    /** Metadata points to the first returned item; history requests exclude that cursor item. */
    private JSONObject messageHistory(JSONArray messages, int start) {
        int total = messages == null ? 0 : messages.length();
        start = Math.max(0, Math.min(total, start));
        String beforeId = "";
        if (start > 0) {
            JSONObject first = messages.optJSONObject(start);
            beforeId = first == null ? "" : first.optString("id");
        }
        return obj("hasMore", start > 0, "beforeId", beforeId, "total", total);
    }
    private void publish() {
        scheduleBoard();
        if (!suppressStatePublish) {
            // Staged logins/switches are private until their credential transaction commits.
            if (!loginInProgress && addAccountRestoreKey.isBlank()) usageWidgets.codex(accountProfiles.activeKey(), authState, rateLimits);
            event("state", snapshot());
        }
    }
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
    private void persist() {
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
    public boolean canInstallUpdate() { return liveRemote.isBlank() && (agentBridge == null || !agentBridge.busy()) && (roomCommand == null || !roomCommand.isAlive()) && roomLeases.isEmpty() && group == null && runningTurns.isEmpty() && !hasProOperations() && !VoiceInput.active() && !linux.status().optBoolean("busy") && !terminal.busy(); }
    public void voiceInputChanged() { event("voice.changed", obj()); }
    void liveAudioChanged(JSONObject state) { event("live.audio", state); }
    public void stopLiveFromActivity() { io.execute(this::stopLive); }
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
                if (draftAgents.length() > 0) active.put("agents", new JSONArray(draftAgents.toString()));
                draftAgents = new JSONArray(); sessions.put(active);
            }
            active.put("codexThreadId", remote); serverThreadId = remote;
        } else {
            serverThreadId = previousRemote;
            restoreImageHistory();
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
            if (messages != null && messages.length() == 0 && queuedChats(active).length() == 0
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
        if (delegationPoll == null) delegationPoll = approvalTimer.scheduleWithFixedDelay(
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
            clearActive(); draftAgents = new JSONArray();
            long acceptedAt = System.currentTimeMillis();
            send(request.prompt(), model, providerSettings.preference("codex").optString("effort"), null, null, null, null, false, policy, null);
            String turn = runningTurns.getOrDefault(threadId, "");
            if (active != null) {
                active.put("title", "[ADB] " + active.optString("title"));
                active.put("delegation", obj("id", request.id()));
                persist();
            }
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
        if (action.startsWith("chat.pro.") || ((action.equals("chat.send") || action.equals("chat.steer")) && args.optBoolean("consultPro"))) {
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
                if (Set.of("terminal.run", "files.mutate", "changes.restore", "recovery.restore").contains(action) && (!roomLeases.isEmpty() || (roomCommand != null && roomCommand.isAlive())))
                    throw new IOException(t("Stop the invited agent's work before changing files or running commands."));
                switch (action) {
                    case "ensemble.files","ensemble.preview" -> {
                        requireScope(args);requireChatScope(args);
                        Artifacts browser=new Artifacts(context,documents);
                        reply.complete(action.equals("ensemble.files")?browser.browse(args.optString("query")):browser.preview(args),null);
                    }
                    case "ensemble.tasks" -> reply.complete(boardAction(args),null);
                    case "ensemble.agent" -> {intervene(args);reply.complete(obj(),null);}
                    case "ensemble.notes" -> {
                        requireChatScope(args);
                        String accountKey=accountProfiles.activeKey(),project=documents.key();
                        if(args.optString("action").equals("edit"))notebook.edit(accountKey,project,args);
                        reply.complete(obj("rows",notebook.list(accountKey,project),"matches",Notebook.search(sessions,project,args.optString("query"))),null);
                    }
                    case "sessions.storage" -> reply.complete(sessionStore.status(), null);
                    case "sessions.recover" -> {
                        ensureRuntimeSettingsIdle();
                        if (!args.optBoolean("acceptOlderSnapshot")) throw new IOException(t("Confirm restoring the older history."));
                        sessions = sessionStore.recover(args.getString("sha256"));
                        active = null; threadId = ""; serverThreadId = ""; draftAgents = new JSONArray();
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
                    case "settings.delegation.save" -> { ensureEngineIdle(); providerSettings.saveDelegation(args); publish(); reply.complete(snapshot(),null); }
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
                                observeCodexQuota(); checkRunningQuotaHandoff(); publish();
                            }
                        }
                        reply.complete(result, null);
                    }
                    case "rpc.respond" -> {
                        PendingRequest pending = requests.remove(args.getString("key"));
                        if (pending == null) throw new IOException(t("This request has already ended."));
                        if (pending.method.contains("requestApproval")) {
                            JSONObject approvalSession = sessionByCodexThreadId(pending.params.optString("threadId"));
                            if (approvalSession != null) { approvalSession.put("approvalPending", false); persist(); }
                        }
                        pending.connection.respond(pending.id, args.getJSONObject("result"));
                        reply.complete(obj("ok", true), null);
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
                    case "files.mutate" -> { requireFileScope(args); mutate(args.getString("operation"), args.getJSONObject("arguments"), true, reply); }
                    case "recovery.list" -> reply.complete(obj("entries", documents.recoveryList()), null);
                    case "recovery.preview" -> { requireScope(args); reply.complete(documents.previewRecovery(args.getString("id")), null); }
                    case "recovery.restore" -> { ensureEngineIdle(); requireScope(args); JSONObject restore = documents.recoveryMutation(args.getString("id")); mutate(restore.getString("operation"), restore.getJSONObject("arguments"), true, reply); }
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
                    case "projects.remove" -> {
                        String key = args.getString("key");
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
                        reply.complete(removed, null);
                    }
                    case "projects.rename" -> { JSONObject renamed = documents.renameProject(args.getString("key"), args.getString("name")); publish(); reply.complete(renamed, null); }
                    case "projects.export" -> reply.complete(documents.exportProject(args.getString("key")), null);
                    case "projects.import.preview" -> reply.complete(documents.previewProjects(args.getString("content")), null);
                    case "projects.import.apply" -> { ensureEngineIdle(); JSONObject imported = documents.importProjects(args.getString("content"), args.getString("token")); publish(); reply.complete(imported, null); }
                    case "projects.create" -> { ensureEngineIdle(); JSONObject created = documents.createProject(args.getString("name")); clearActive(); publish(); reply.complete(created, null); }
                    case "projects.worktree.create" -> reply.complete(createProjectWorktree(args),null);
                    case "projects.merge" -> { ensureEngineIdle(); JSONObject merged = documents.mergeProjects(args.getString("sourceKey"), args.getString("targetKey")); publish(); reply.complete(merged, null); }
                    case "projects.prefer" -> { ensureEngineIdle(); JSONObject result = documents.preferProject(args.getString("key")); publish(); reply.complete(result, null); }
                    case "documents.projects" -> reply.complete(obj("projects", documents.projects()), null);
                    case "chat.send" -> { requireChatScope(args);
                        send(args.optString("text", ""), args.optString("model", ""), args.optString("effort", ""),
                        args.optJSONArray("attachments"), args.optJSONArray("skills"), args.optJSONArray("mentions"),
                        args.has("fastMode") ? args.getBoolean("fastMode") : null, args.optBoolean("consultPro"), null, args.optJSONObject("team")); reply.complete(obj("ok", true), null); }
                    case "chat.queue.add" -> { queueChat(args); reply.complete(snapshot(), null); }
                    case "chat.queue.remove" -> { removeQueuedChat(args); reply.complete(snapshot(), null); }
                    case "chat.queue.run" -> { requireQueueScope(args); ensureEngineIdle(); armedChatQueues.add(threadId); try { dispatchQueuedChat(threadId); } catch (Exception e) { armedChatQueues.remove(threadId); publish(); throw e; } reply.complete(snapshot(), null); }
                    case "chat.history" -> reply.complete(history(args), null);
                    case "chat.pro.prepare" -> reply.complete(preparePro(args), null);
                    case "chat.pro.complete" -> reply.complete(completePro(args), null);
                    case "chat.pro.fail" -> reply.complete(failPro(args), null);
                    case "chat.pro.consult.complete" -> reply.complete(completeConsultation(args), null);
                    case "chat.steer" -> { steer(args); reply.complete(obj("ok", true), null); }
                    case "chat.new" -> {
                        String key = args.has("workspaceKey") ? args.optString("workspaceKey", "") : documents.key();
                        documents.selectProject(key); clearActive(); draftAgents = new JSONArray(); publish(); reply.complete(snapshot(), null);
                    }
                    case "chat.resume" -> { resume(args.getString("id")); draftAgents = new JSONArray(); reply.complete(snapshot(), null); }
                    case "chat.agents.set" -> { setAgents(args.optJSONArray("agents")); reply.complete(snapshot(), null); }
                    case "chat.rename" -> { renameSession(args.getString("id"), args.getString("title")); publish(); reply.complete(snapshot(), null); }
                    case "chat.fork" -> { forkChat(args); reply.complete(snapshot(),null); }
                    case "chat.delete" -> {
                        boolean deletionPending = deleteSession(args.getString("id"));
                        publish();
                        JSONObject result = snapshot(); result.put("deletionPending", deletionPending);
                        reply.complete(result, null);
                    }
                    case "chat.stop" -> {
                        if (pendingConsultation != null && pendingConsultation.localThread.equals(threadId))
                            finishConsultation(pendingConsultation, "cancelled", t("The user canceled the Pro consultation."), null);
                        consultGrants.remove(threadId);
                        armedChatQueues.remove(threadId);
                        GroupRun run = group;
                        boolean deferred = false;
                        if (run != null && run.local.equals(threadId)) cancelGroup(run);
                        else if (!turnId.isEmpty()) deferred = stopActiveCodexTurn(reply);
                        if (pendingApproval != null) pendingApproval.decision.complete(false);
                        if (!deferred) reply.complete(obj("ok", true), null);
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
    private static Throwable unwrap(Throwable e) {
        while ((e instanceof ExecutionException || e instanceof CompletionException) && e.getCause() != null) e = e.getCause();
        return e;
    }
    public void workspaceChanged() {
        io.execute(() -> { clearActive(); publish(); });
    }
    /** Runs folder binding on the engine queue and rechecks all background work. */
    JSONObject selectProjectFolder(Uri uri, String projectKey) throws Exception {
        ensureEngineIdle();
        JSONObject workspace = documents.select(uri, projectKey);
        clearActive(); publish();
        return workspace;
    }
    private void syncCurrentTurn() {
        turnId = threadId.isBlank() ? "" : runningTurns.getOrDefault(threadId, "");
        GroupRun run = group;
        String speaking = run != null && !threadId.isBlank() && run.local.equals(threadId) ? run.current : "";
        busy = !turnId.isBlank() || groupRunning(threadId);
        status = busy ? (!speaking.isBlank() && !speaking.equals(AgentGroup.CODEX) ? AgentGroup.name(speaking) + " · " + t("Responding") : t("Working")) : (ready ? t("Connected") : status);
    }
    private void clearActive() { stopLive(); active = null; threadId = ""; turnId = ""; serverThreadId = ""; busy = false; if (ready) status = t("Connected"); }
    public boolean isBusy() { return busy; }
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
        if (runningTurns.containsKey(id) || groupRunning(id) || (id.equals(threadId) && busy))
            throw new IOException(t("Stop the current task in this conversation first."));
        if (target != null && target.optJSONObject("proOperation") != null)
            throw new IOException(t("Stop the conversation waiting for GPT-6-Pro before continuing."));
        if (pendingConsultation != null && pendingConsultation.localThread.equals(id))
            throw new IOException(t("Stop the conversation waiting for a Pro consultation before continuing."));
    }
    private void ensureProjectIdle(String key) throws IOException {
        if(roomCommand!=null&&roomCommand.isAlive())throw new IOException(t("The previous command is stopping. Try sending again shortly."));
        if(roomLeases.values().stream().anyMatch(lease->key.equals(lease.optString("projectKey"))))throw new IOException(t("Stop the agent answering in this project first."));
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject target = sessions.optJSONObject(i);
            if (target != null && key.equals(target.optString("workspaceKey"))) ensureSessionIdle(target.optString("id"));
        }
    }
    private void ensureEngineIdle() throws IOException {
        if (!liveRemote.isBlank()) throw new DiagnosticFailure.EngineBusy(t("End the voice conversation first."));
        if (roomCommand != null && roomCommand.isAlive()) throw new DiagnosticFailure.EngineBusy(t("The previous command is stopping. Try sending again shortly."));
        if (!roomLeases.isEmpty() || group != null) throw new DiagnosticFailure.EngineBusy(t("Stop the invited agent's answer first."));
        if (hasRunningTurns() || hasProOperations()) throw new DiagnosticFailure.EngineBusy(t("Stop the current task first."));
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
    private void stopServiceIfIdle() {
        if (!hasForegroundWork()) context.stopService(new Intent(context, EngineService.class));
    }
    boolean hasForegroundWork() {
        return (!autoRestorePaused&&taskTimer!=null) || ready || (process != null && process.isAlive()) || terminal.busy() || linux.status().optBoolean("busy")
            || agentRequests.get() > 0 || connections.busy() || (agentBridge != null && agentBridge.busy())
            || !roomLeases.isEmpty() || group != null || (roomCommand != null && roomCommand.isAlive());
    }
    void reconcileService() { if (!io.isShutdown()) io.execute(this::stopServiceIfIdle); }
    private void clearRunningState() {
        clearLive("runtimeStopped");
        GroupRun run = group; if (run != null) cancelGroup(run);
        if (pendingConsultation != null) finishConsultation(pendingConsultation, "failed", t("Codex disconnected before the Pro consultation could finish."), null);
        consultGrants.clear(); consultMcpReady = false; consultMcpThread = ""; consultMcpError = ""; consultMcpThreads.clear();
        armedChatQueues.clear();
        for (String local : new ArrayList<>(codexInvocations.keySet())) finishCodexInvocation(local, "", "interrupted");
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
    private void start(boolean restoreConversation) throws Exception {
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
                    && !loginInProgress && !hasRunningTurns() && group == null && liveRemote.isBlank()
                    && pendingApproval == null && !hasProOperations()) {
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
        requests.forEach((key, value) -> event("server.resolved", obj("key", key)));
        requests.clear();
        ready = false; clearRunningState(); serverThreadId = "";
        if (consultMcp != null) consultMcp.close(); consultMcp = null;
        String detail = error == null ? t("Codex disconnected.") : error.getMessage();
        String diagnosis = stderrTail.diagnosis();
        status = t("The execution engine disconnected") + (exitCode >= 0 ? t(" (exit code ") + exitCode + ")" : "") + ". " + detail
            + (diagnosis.isEmpty() ? "" : t(" Diagnostic hint: ") + diagnosis + ".") + t(" Please reconnect.");
        if (pendingApproval != null) pendingApproval.decision.complete(false);
        if (duringLogin) connections.codexFinished(false, detail);
        publish();
        stopServiceIfIdle();
    }
    private JSONObject call(String method, JSONObject params) throws Exception { return call(method, params, 65); }
    private JSONObject call(String method, JSONObject params, int timeoutSeconds) throws Exception {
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
            rateLimits = call("account/rateLimits/read", new JSONObject()); observeCodexQuota();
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
    private String resolvedModel(String requested) {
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
    private String fastServiceTier(String model) throws IOException {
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
    private String approvalPolicy() { return "allow-all".equals(approvalMode) ? "never" : "on-request"; }
    private String approvalsReviewer() { return "auto-review".equals(approvalMode) ? "auto_review" : "user"; }
    private JSONObject threadStartParams(String model) throws Exception {
        return threadStartParams(model, null);
    }
    /**
     * Turn-scoped thread params for issue #123. A {@code null} policy preserves
     * ordinary-chat behavior exactly. A paired-host policy withholds phone tools
     * and keeps the configured approval mapping.
     */
    private JSONObject threadStartParams(String model, DelegatedTurnPolicy policy) throws Exception {
        model = resolvedModel(model);
        String approval = policy == null ? approvalPolicy() : policy.approvalPolicy(approvalPolicy());
        JSONArray tools = policy == null ? ToolCatalog.all() : policy.dynamicTools();
        JSONObject params = obj("cwd", projectDirectory().getAbsolutePath(), "sandbox", permissionMode, "approvalPolicy", approval, "approvalsReviewer", approvalsReviewer(),
            "developerInstructions", workspaceInstructions(model), "dynamicTools", tools);
        if (!model.isEmpty()) params.put("model", model);
        return params;
    }
    private String codexThreadId(JSONObject session) {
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
            "sandbox", permissionMode, "approvalPolicy", approvalPolicy(), "approvalsReviewer", approvalsReviewer(), "developerInstructions", workspaceInstructions(resolvedModel(model))));
        serverThreadId = remoteId;
        restoreImageHistory();
        refreshConsultMcpAvailability(remoteId);
    }
    /**
     * Existing conversations can only reach Pro through the MCP bridge. Report it unavailable only
     * after this conversation was actually checked; an unchecked conversation is verified on send.
     */
    private boolean consultProAvailable() {
        return false;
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
    private void restoreImageHistory() {
        if (active == null || active.optInt("imageHistoryVersion") >= 1) return;
        try {
            String remoteId = activeCodexThreadId();
            if (remoteId.isBlank()) return;
            JSONObject thread = call("thread/read", obj("threadId", remoteId, "includeTurns", true)).optJSONObject("thread");
            JSONArray turns = thread == null ? null : thread.optJSONArray("turns");
            if (turns == null) return;
            for (int t = 0; t < turns.length(); t++) {
                JSONObject turn = turns.optJSONObject(t); if (turn == null) continue;
                JSONArray items = turn.optJSONArray("items");
                if (items != null) for (int n = 0; n < items.length(); n++) {
                    JSONObject item = items.optJSONObject(n); if (item != null) recordImages(item, true, turn.optString("id"));
                }
            }
            active.put("imageHistoryVersion", 1); persist(); publish();
        } catch (Exception e) {
            event("notice", obj("message", t("Could not load previous images: ") + unwrap(e).getMessage()));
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
    private void addMentions(JSONArray result, JSONArray mentions) throws Exception {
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
    // Durable, text-only FIFO. Attachments and capabilities must be sent using
    // the normal composer: never silently drop a file or replay a tool grant.
    private JSONArray queuedChats(JSONObject owner) {
        JSONArray q = owner == null ? null : owner.optJSONArray("queuedMessages");
        return q == null ? new JSONArray() : q;
    }
    private JSONArray queuedMessagesView() {
        JSONArray out = new JSONArray(), q = queuedChats(active);
        for (int i=0;i<q.length();i++) {
            JSONObject row=q.optJSONObject(i);
            if(row!=null) out.put(obj("id",row.optString("id"),"text",row.optString("text"),
                "status","queued".equals(row.optString("status"))?"queued":"uncertain","createdAt",row.optLong("createdAt")));
        }
        return out;
    }
    private void requireQueueScope(JSONObject args) throws IOException {
        if (active == null || !args.has("expectedThreadId") || !args.has("workspaceKey")
            || !threadId.equals(args.optString("expectedThreadId")) || !documents.key().equals(active.optString("workspaceKey")))
            throw new IOException(t("The conversation changed. Send again in the current conversation."));
        requireChatScope(args);
    }
    private void saveQueue(JSONObject owner, JSONArray next) throws Exception {
        JSONArray previous = owner.optJSONArray("queuedMessages");
        owner.put("queuedMessages",next);
        try { persistSessions(sessions); }
        catch (Exception error) { if(previous==null)owner.remove("queuedMessages");else owner.put("queuedMessages",previous); throw error; }
    }
    private void queueChat(JSONObject args) throws Exception {
        requireQueueScope(args);
        String text=args.optString("text").trim(), model=args.optString("model").trim();
        if (text.isEmpty() || text.length()>50000 || model.isBlank()) throw new IOException(t("A model and a message of 1–50,000 characters are required."));
        if (args.optBoolean("consultPro")) throw new IOException(t("The queue supports text messages only."));
        for(String key:List.of("attachments","skills","mentions")) {
            JSONArray a=args.optJSONArray(key);
            if(a!=null&&a.length()>0)throw new IOException(t("The queue supports text messages only."));
        }
        String id=args.optString("queueId");
        if(!id.matches("[a-zA-Z0-9_-]{8,80}"))throw new IOException(t("Invalid queue request."));
        // A bounded durable receipt remains even after delivery or removal.
        // A bridge timeout must not create a second queued turn on retry.
        String fingerprint=UUID.nameUUIDFromBytes(obj("text",text,"model",model,"effort",args.optString("effort"),
            "team",args.optJSONObject("team"),"fastMode",args.optBoolean("fastMode"))
            .toString().getBytes(StandardCharsets.UTF_8)).toString();
        JSONArray receipts=active.optJSONArray("queueReceipts");
        if(receipts!=null)for(int i=0;i<receipts.length();i++){
            JSONObject receipt=receipts.optJSONObject(i);
            if(receipt!=null&&id.equals(receipt.optString("id"))){
                if(!fingerprint.equals(receipt.optString("fingerprint")))throw new IOException(t("Invalid queue request."));
                return;
            }
        }
        if (!groupRunning(threadId)) throw new IOException(t("The group has finished. Send a new message."));
        JSONArray next=new JSONArray(queuedChats(active).toString());
        for(int i=0;i<next.length();i++) {
            JSONObject old=next.getJSONObject(i);
            if(id.equals(old.optString("id"))) {
                if(!text.equals(old.optString("text")))throw new IOException(t("Invalid queue request."));
                return;
            }
        }
        if(next.length()>=MAX_QUEUED_MESSAGES)throw new IOException(t("The queue is full."));
        next.put(obj("id",id,"team",args.optJSONObject("team"),"text",text,"model",model,"effort",args.optString("effort"),"fastMode",args.optBoolean("fastMode"),
            "createdAt",System.currentTimeMillis(),"status","queued",
            "workspaceKey",documents.key(),"accountKey",accountProfiles.activeKey(),"permissions",permissionMode,
            "approvalMode",approvalMode,"participants",agentsView().toString()));
        JSONArray nextReceipts=new JSONArray();
        if(receipts!=null)for(int i=Math.max(0,receipts.length()-99);i<receipts.length();i++)nextReceipts.put(receipts.opt(i));
        nextReceipts.put(obj("id",id,"fingerprint",fingerprint));
        active.put("queueReceipts",nextReceipts);
        try{saveQueue(active,next);}
        catch(Exception e){if(receipts==null)active.remove("queueReceipts");else active.put("queueReceipts",receipts);throw e;}
        armedChatQueues.add(threadId); publish();
    }
    private void removeQueuedChat(JSONObject args) throws Exception {
        requireQueueScope(args);
        JSONArray old=queuedChats(active), next=new JSONArray(); boolean found=false;
        for(int i=0;i<old.length();i++){JSONObject row=old.getJSONObject(i);if(args.optString("id").equals(row.optString("id")))found=true;else next.put(row);}
        if(!found)throw new IOException(t("Queued message not found."));
        saveQueue(active,next); if(next.length()==0)armedChatQueues.remove(threadId); publish();
    }
    private void dispatchQueuedChat(String local) throws Exception {
        if(!armedChatQueues.contains(local))return;
        if(active==null||!local.equals(threadId)||!local.equals(active.optString("id"))) { armedChatQueues.remove(local); return; }
        ensureEngineIdle();
        JSONArray before=queuedChats(active);
        if(before.length()==0){armedChatQueues.remove(local);return;}
        JSONObject first=before.getJSONObject(0);
        if(!"queued".equals(first.optString("status")))throw new IOException(t("Verify the message with uncertain delivery."));
        if(!documents.key().equals(first.optString("workspaceKey"))||!documents.key().equals(active.optString("workspaceKey"))
            ||!accountProfiles.activeKey().equals(first.optString("accountKey"))
            ||!permissionMode.equals(first.optString("permissions"))||!approvalMode.equals(first.optString("approvalMode"))
            ||!agentsView().toString().equals(first.optString("participants")))
            throw new IOException(t("The queue was paused because the account, permissions or participants changed."));
        // Write the delivery marker BEFORE the RPC. If a crash or timeout
        // obscures the outcome, the record remains uncertain, never auto-retried.
        JSONArray dispatching=new JSONArray(before.toString());
        dispatching.getJSONObject(0).put("status","dispatching");
        saveQueue(active,dispatching); publish();
        String id=first.optString("id");
        try {
            // Respect the latest explicit UI preference, not a stale icon setting.
            send(first.getString("text"),first.getString("model"),first.optString("effort"),null,null,null,first.optBoolean("fastMode"),false,null,first.optJSONObject("team"));
            JSONObject owner=session(local);
            if(owner==null)throw new IOException(t("Conversation not found."));
            JSONArray q=queuedChats(owner), remaining=new JSONArray();
            for(int i=0;i<q.length();i++)if(!id.equals(q.getJSONObject(i).optString("id")))remaining.put(q.get(i));
            saveQueue(owner,remaining);
            if(remaining.length()==0)armedChatQueues.remove(local);
            publish();
        } catch(Exception error) {
            armedChatQueues.remove(local);
            // The saved dispatching marker is already a safe, non-replayable state.
            publish(); throw error;
        }
    }
    private void drainQueuedChat(String local) {
        if(!armedChatQueues.contains(local))return;
        try { dispatchQueuedChat(local); }
        catch(Exception e) {
            armedChatQueues.remove(local); publish();
            error("chat.send",obj("threadId",local,"message",unwrap(e).getMessage()),e);
        }
    }
    /** Fetch older local display history without exposing another thread or an overlapping cursor item. */
    private JSONObject history(JSONObject args) throws IOException {
        // JSONObject#getString throws checked JSONException. Validate the wire
        // shape explicitly so malformed/stale requests take the normal RPC
        // error path and this helper remains an IOException-only boundary.
        Object rawThread = args.opt("threadId");
        Object rawBeforeId = args.opt("beforeId");
        if (!(rawThread instanceof String) || !(rawBeforeId instanceof String))
            throw new IOException(t("The message cursor is no longer valid. Reopen the conversation."));
        String requestedThread = (String) rawThread;
        String beforeId = (String) rawBeforeId;
        if (requestedThread.isBlank() || beforeId.isBlank() || active == null || !requestedThread.equals(threadId)
                || !requestedThread.equals(active.optString("id")))
            throw new IOException(t("The conversation changed. Reopen the current conversation."));
        JSONObject stored = session(requestedThread);
        if (stored == null || stored.optBoolean("deletionPending")) throw new IOException(t("Conversation not found."));
        JSONArray messages = stored.optJSONArray("messages");
        if (messages == null) messages = new JSONArray();
        int cursor = -1;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message != null && beforeId.equals(message.optString("id"))) {
                if (cursor >= 0) throw new IOException(t("The message cursor is no longer valid. Reopen the conversation."));
                cursor = i;
            }
        }
        if (cursor < 0) throw new IOException(t("The message cursor is no longer valid. Reopen the conversation."));
        int requestedLimit = args.has("limit") ? args.optInt("limit", SNAPSHOT_MESSAGE_LIMIT) : SNAPSHOT_MESSAGE_LIMIT;
        int limit = Math.max(1, Math.min(SNAPSHOT_MESSAGE_LIMIT, requestedLimit));
        int start = Math.max(0, cursor - limit);
        JSONArray page = new JSONArray();
        for (int i = start; i < cursor; i++) page.put(uiJsonCopy(messages.opt(i)));
        return obj("threadId", requestedThread, "messages", page, "messageHistory", messageHistory(messages, start));
    }
    private void steer(JSONObject args) throws Exception {
        requireChatScope(args);
        String text = args.optString("text").trim();
        if (text.isEmpty() || text.length() > 50000) throw new IOException(t("Additional instructions must contain 1–50,000 characters."));
        if (!busy || turnId.isEmpty() || !turnId.equals(args.optString("expectedTurnId"))) throw new IOException(t("The running task changed or ended. Send as a new message."));
        JSONArray input = input(text, args.optJSONArray("attachments"), args.optJSONArray("skills"), args.optJSONArray("mentions"));
        GroupRun interruptedGroup = group;
        boolean keepPeers=args.optBoolean("keepPeers");
        if(keepPeers && interruptedGroup!=null && interruptedGroup.local.equals(threadId)) {
            List<String> recipients=AgentGroup.mentions(text,active);
            if(!interruptedGroup.codexRunning || recipients.stream().anyMatch(id->!AgentGroup.CODEX.equals(id)))
                throw new IOException(t("Immediate steering is only available for the current Codex turn."));
        }
        if (interruptedGroup != null && interruptedGroup.local.equals(threadId)) {
            Set<String> alreadySent = new HashSet<>();
            for (int i = 0; i < interruptedGroup.context.length(); i++) alreadySent.add(interruptedGroup.context.optJSONObject(i).optString("id"));
            input = prepend(input, AgentGroup.codexContext(active, active.getJSONArray("messages"), active.getJSONArray("messages").length(), alreadySent));
        }
        ConsultGrant consultation = null;
        if (args.optBoolean("consultPro")) {
            requireConsultationTool(); consultation = new ConsultGrant(turnId, active.optString("workspaceKey"));
            input = consultationInput(input, consultation, active.optInt("consultToolsVersion") >= 1);
        }
        String remoteId = activeCodexThreadId();
        if (remoteId.isBlank()) throw new IOException(t("There is no active Codex task in this conversation."));
        call("turn/steer", obj("threadId", remoteId, "expectedTurnId", turnId, "input", input));
        if (consultation != null) consultGrants.put(threadId, consultation);
        JSONObject message = userMessage(text, args.optJSONArray("attachments"), args.optJSONArray("skills"), args.optJSONArray("mentions"));
        if (consultation != null) message.put("consultPro", true);
        active.getJSONArray("messages").put(message);
        if (interruptedGroup != null && interruptedGroup.local.equals(threadId)) {
            active.put("codexCursorId", message.optString("id"));
            if(keepPeers) interruptedGroup.codexCursor=message.optString("id");
            else cancelGroup(interruptedGroup, false);
        }
        persist(); publish();
    }
    private File reviewDirectory() throws IOException {
        documents.requireWorkspaceAvailable();
        if (documents.workspace().optBoolean("selected") && documents.directDirectory() == null) throw new IOException(t("This folder only supports document-provider access. Check file changes in recovery copies."));
        return projectDirectory();
    }
    private byte[] git(File directory, List<String> arguments) throws Exception {
        List<String> argv = new ArrayList<>(); argv.add(devTools.git().getAbsolutePath()); argv.add("--no-pager"); argv.add("--literal-pathspecs"); argv.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(argv).directory(directory);
        devTools.configure(builder, codexHome.root(), runtimeAliases()); builder.environment().put("GIT_OPTIONAL_LOCKS", "0"); builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        return ProcessOutput.run(builder, 16 * 1024 * 1024, 15);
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
        documents.selectProject(destination);clearActive();draftAgents=new JSONArray();publish();
        return result.put("workspaceKey",destination);
    }
    private String proGitDiff() {
        try {
            File directory = documents.directDirectory();
            if (directory == null || !new File(directory, ".git").exists()) return "";
            return new String(git(directory, List.of("diff", "--no-ext-diff", "--unified=3", "--", ".")), StandardCharsets.UTF_8);
        } catch (Exception ignored) { return ""; }
    }
    private void requireConsultationTool() throws IOException {
        if (active == null || activeCodexThreadId().isBlank() || active.optInt("consultToolsVersion") >= 1) return;
        String remoteId = activeCodexThreadId();
        // A previous check may have run before the MCP server finished starting.
        if (!(consultMcpReady && remoteId.equals(consultMcpThread))) { consultMcpThreads.remove(remoteId); refreshConsultMcpAvailability(remoteId); }
        if (!(consultMcpReady && remoteId.equals(consultMcpThread))) {
            publish();
            throw new IOException(t("Could not connect the Pro consultation tool to this conversation. Connect it and try again.") + (consultMcpError.isBlank() ? "" : " (" + t(consultMcpError) + ")"));
        }
    }
    private JSONArray consultationInput(JSONArray input, ConsultGrant grant, boolean nativeTool) throws Exception {
        String route = nativeTool ? "Call mobile_consult_pro with {prompt: focusedQuestionAndEvidence}."
            : "Call the mobile_codex_pro MCP consult_pro tool with requestToken=" + grant.token + " and prompt=focusedQuestionAndEvidence.";
        input.put(obj("type", "text", "text", "[Explicit user request: consult ChatGPT Pro]\n"
            + "For this user request, gather the relevant evidence and prepare one focused question for ChatGPT Pro. "
            + route + " Invoke it once before continuing this task. Do not automatically retry a failed consultation. "
            + "Send only the focused question and necessary evidence, without unrelated conversation history, global instructions, or project-wide dumps. "
            + "Use the consultant's result to continue the same Codex turn and answer the user.", "text_elements", new JSONArray()));
        return input;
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
        pending.timeout = approvalTimer.schedule(() -> io.execute(() ->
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
    /** Ordinary chats: no delegated policy, behavior unchanged. */
    private void send(String text, String model, String effort, JSONArray attachmentIds, JSONArray skills, JSONArray mentions, Boolean fastMode, boolean consultPro) throws Exception {
        send(text, model, effort, attachmentIds, skills, mentions, fastMode, consultPro, null, null);
    }
    /**
     * Turn-scoped send for issue #123. The policy must be explicit and
     * owner-approved; {@code null} keeps the normal overload's behavior.
     * Verifies the app-server's effective approval/sandbox when the response
     * carries them.
     */
    private void send(String text, String model, String effort, JSONArray attachmentIds, JSONArray skills, JSONArray mentions, Boolean fastMode, boolean consultPro, DelegatedTurnPolicy policy, JSONObject team) throws Exception {
        if (!liveRemote.isBlank()) throw new IOException(t("Send your message from the voice screen or end the voice conversation."));
        // A new message from the user ends the previous answering order.
        GroupRun previousRun = group; if (previousRun != null) cancelGroup(previousRun);
        if (roomCommand != null && roomCommand.isAlive()) throw new IOException(t("The previous command is stopping. Try sending again shortly."));
        if (ProContextBuilder.MODEL_ID.equals(model)) throw new IOException(t("The GPT-6-Pro web model must use its dedicated send flow."));
        if (text.length() > 50000) throw new IOException(t("Messages can contain up to 50,000 characters."));
        documents.requireWorkspaceAvailable();
        JSONArray input = input(text, attachmentIds, skills, mentions);
        if (input.length() == 0) throw new IOException(t("Add a message or attachment."));
        start();
        if (account.length() == 0) throw new IOException(t("Sign in with your ChatGPT account."));
        JSONObject defaults=providerSettings.preference("codex");
        if(active==null){
            if(model.isBlank()){
                model=defaults.optString("model");
                if(effort.isBlank())effort=defaults.optString("effort");
                if(fastMode==null&&defaults.optBoolean("fastMode"))fastMode=true;
            }
            AgentGroup.validateAliases(obj("codexAlias",defaults.optString("alias"),"agents",draftAgents));
        }
        TeamPlan plan = new TeamPlan(team, AgentGroup.participants(active == null ? obj("agents",draftAgents) : active));
        if (plan.fixed() && (policy != null || consultPro)) throw new IOException("Use Chat for a delegated or Pro turn.");

        String actualModel = resolvedModel(model);
        // A supplied value applies to this new turn only. Omission deliberately
        // preserves legacy inheritance and does not alter a session preference.
        String serviceTierForTurn = fastMode == null ? null : (fastMode ? fastServiceTier(actualModel) : "default");
        JSONObject candidate = null;
        String candidateRemoteId = "", candidateLocalId = "";
        if (active == null) {
            JSONObject params = threadStartParams(actualModel, policy);
            JSONObject thread = call("thread/start", params).getJSONObject("thread");
            if (policy != null) DelegatedTurnPolicy.verifyServerResponse(thread,
                policy.approvalPolicy(approvalPolicy()), permissionMode);
            candidateRemoteId = thread.getString("id");
            candidateLocalId = "local-" + UUID.randomUUID();
            candidate = obj("id", candidateLocalId, "sessionVersion", 2, "codexThreadId", candidateRemoteId,
                "title", titleFor(text, attachmentIds), "workspace", sessionWorkspaceName(), "workspaceKey", documents.key(), "model", actualModel,
                "messages", new JSONArray(), "imageHistoryVersion", 1, "phoneToolsVersion", 1, "consultToolsVersion", 1, "fastMode", false,
                "effort",effort,"codexName",defaults.optString("name","Codex"),"codexAlias",defaults.optString("alias"));
        } else {
            if (!active.optString("workspaceKey").equals(documents.key())) throw new IOException(t("Reconnect this conversation's original work folder."));
            if (activeCodexThreadId().isBlank()) {
                JSONObject thread = call("thread/start", threadStartParams(actualModel, policy)).getJSONObject("thread");
                if (policy != null) DelegatedTurnPolicy.verifyServerResponse(thread,
                    policy.approvalPolicy(approvalPolicy()), permissionMode);
                candidateRemoteId = thread.getString("id");
            } else resumeRemote(!actualModel.equals(active.optString("model")), actualModel);
        }
        String targetLocal = candidate == null ? threadId : candidateLocalId;
        String targetRemote = candidateRemoteId.isBlank() ? activeCodexThreadId() : candidateRemoteId;
        JSONObject owner = candidate == null ? active : candidate;
        if (policy != null) owner.put("signedHostTask", true);
        if (candidate != null && draftAgents.length() > 0) candidate.put("agents", new JSONArray(draftAgents.toString()));
        List<String> targets = AgentGroup.grouped(owner) ? AgentGroup.targets(text, owner) : List.of(AgentGroup.CODEX);
        boolean structured=(attachmentIds!=null&&attachmentIds.length()>0)||(skills!=null&&skills.length()>0)||(mentions!=null&&mentions.length()>0);
        if(policy==null&&!consultPro)plan.coordinate(text,targets);
        if (!plan.managed() && !plan.instruction("codex").isEmpty()) input = prepend(input,plan.instruction("codex"));
        JSONObject credits=null;
        if(plan.auto()){
            if(structured)targets=List.of("codex");
            else if(AgentGroup.mentions(text,owner).isEmpty()){
                credits=Workload.next(team,owner.optJSONObject("distribution"),candidates(owner,plan,false));
                targets=List.of(credits.getString("chosen"));
            }
        }
        if (plan.managed()) {
            if(plan.shared()&&!targets.contains("codex")&&((skills!=null&&skills.length()>0)||(mentions!=null&&mentions.length()>0)))
                throw new IOException("Include Codex to read the selected skills or file mentions.");
            targets = plan.batch();
        }
        if(team!=null&&team.has("budget")&&targets.size()>team.optInt("budget"))throw new IOException("Raise the call budget or mention fewer agents.");
        if(credits!=null)owner.put("distribution",credits);
        if(team!=null&&runningCard.isEmpty())owner.put("teamSettings",team);
        JSONObject quotaPolicy=providerSettings.delegation();
        // The original structured input must not be silently lost during a cross-provider transfer.
        boolean quotaEnabled=!plan.managed()&&plan.settings.optBoolean("fallback",quotaPolicy.optBoolean("enabled"))&&AgentGroup.grouped(owner)&&!consultPro
            &&(attachmentIds==null||attachmentIds.length()==0)&&(skills==null||skills.length()==0)&&(mentions==null||mentions.length()==0);
        if ((plan.settings.has("budget")&&!consultPro)||plan.fixed()||!targets.contains(AgentGroup.CODEX)||quotaEnabled) {
            // Keep native file and skill inputs until Codex's first scheduled turn, even
            // when another provider leads the first stage of a managed workflow.
            JSONArray initialInput=(plan.shared()||targets.contains(AgentGroup.CODEX)||(structured&&plan.managed()))?
                (AgentGroup.grouped(owner)?prepend(input,AgentGroup.codexContext(owner,owner.getJSONArray("messages"),owner.getJSONArray("messages").length(),Set.of())):input):null;
            if(initialInput!=null&&!AgentGroup.grouped(owner)&&owner.optBoolean("forkContextPending")){
                JSONArray past=owner.getJSONArray("messages");
                initialInput=prepend(initialInput,"Prior chat for reference only. Do not repeat earlier work.\n"+AgentGroup.transcript(past,0,past.length(),Set.of(),AgentGroup.MAX_CONTEXT));
            }
            // Only invited agents were called; Codex reads this message on its next turn.
            if (candidate != null) { active = candidate; threadId = candidateLocalId; serverThreadId = candidateRemoteId; sessions.put(active); }
            else if (activeCodexThreadId().isBlank() && !candidateRemoteId.isBlank()) { active.put("codexThreadId", candidateRemoteId); serverThreadId = candidateRemoteId; }
            active.getJSONArray("messages").put(userMessage(text, attachmentIds, skills, mentions));
            draftAgents = new JSONArray();
            GroupRun run = new GroupRun(threadId); run.plan=plan; run.model = actualModel; run.effort = effort;
            run.context = new JSONArray(active.getJSONArray("messages").toString());
            run.quotaEnabled=quotaEnabled;run.quotaThreshold=plan.settings.has("ceiling")?100-plan.ceiling:quotaPolicy.optInt("threshold",10);run.quotaAccount=accountProfiles.activeKey();
            run.rootText=text;run.initialCodexInput=initialInput;run.initialServiceTier=serviceTierForTurn;
            if(quotaEnabled||plan.fixed()||plan.settings.has("budget")){
                active.put("model",actualModel).put("effort",effort);
                if(fastMode!=null)active.put("fastMode",fastMode);
            }
            run.queue.addAll(targets);
            group = run; advanceGroup(run); return;
        }
        if (AgentGroup.grouped(owner))
            input = prepend(input, AgentGroup.codexContext(owner, owner.getJSONArray("messages"), owner.getJSONArray("messages").length(), Set.of()));
        else if(owner.optBoolean("forkContextPending")){
            JSONArray history=owner.getJSONArray("messages");
            input=prepend(input,"[Reference history copied from an earlier chat. Do not rerun earlier requests; handle only the new request. Original attachments are not included.]\n"
                +AgentGroup.transcript(history,0,history.length(),Set.of(),AgentGroup.MAX_CONTEXT)+"\n[End of reference history]");
        }
        ConsultGrant consultation = consultPro ? new ConsultGrant("", candidate == null ? active.optString("workspaceKey") : candidate.optString("workspaceKey")) : null;
        if (consultation != null) {
            if (candidateRemoteId.isBlank()) requireConsultationTool();
            input = consultationInput(input, consultation, !candidateRemoteId.isBlank() || active.optInt("consultToolsVersion") >= 1);
        }
        busy = true; status = t("Working"); publish();
        try {
            String turnApproval = policy == null ? approvalPolicy() : policy.approvalPolicy(approvalPolicy());
            JSONObject params = obj("threadId", targetRemote, "input", input, "cwd", projectDirectory().getAbsolutePath(), "approvalPolicy", turnApproval, "approvalsReviewer", approvalsReviewer());
            if(policy==null&&owner.optBoolean("codexReviewSandbox"))params.put("sandboxPolicy",linuxLiveSandboxPolicy());
            if (!actualModel.isEmpty()) params.put("model", actualModel);
            if (!effort.isEmpty()) params.put("effort", effort);
            if (serviceTierForTurn != null) params.put("serviceTierForTurn", serviceTierForTurn);
            JSONObject turn = call("turn/start", params).optJSONObject("turn");
            if (candidate != null) { active = candidate; threadId = candidateLocalId; serverThreadId = candidateRemoteId; sessions.put(active); }
            else {
                active.put("model", actualModel);
                if (activeCodexThreadId().isBlank()) { active.put("codexThreadId", targetRemote).put("consultToolsVersion", 1); serverThreadId = targetRemote; }
            }
            if (fastMode != null) active.put("fastMode", fastMode);
            if(policy==null)active.remove("codexReviewSandbox");
            active.remove("forkContextPending");
            active.put("effort",effort);
            JSONObject message = userMessage(text, attachmentIds, skills, mentions);
            if (consultation != null) message.put("consultPro", true);
            active.getJSONArray("messages").put(message);
            draftAgents = new JSONArray();
            active.remove("teamPlan");
            if (AgentGroup.grouped(active)) {
                GroupRun run = new GroupRun(targetLocal); run.plan=plan; plan.reserve(); run.model = actualModel; run.effort = effort;
                run.current = AgentGroup.CODEX; run.codexRunning = true; run.codexFrom = active.getJSONArray("messages").length() - 1;
                run.context = new JSONArray(active.getJSONArray("messages").toString()); run.codexCursor = message.optString("id");
                for (String id : targets) if (!id.equals(AgentGroup.CODEX)) run.queue.add(id);
                group = run;
            }
            if (turn != null) {
                String startedTurn = turn.optString("id", "");
                if (!startedTurn.isBlank()) {
                    runningTurns.put(targetLocal, startedTurn);
                    startCodexInvocation(targetLocal,startedTurn,new JSONArray().put("user"));
                }
                if (consultation != null) consultation.turnId = startedTurn;
            }
            if (consultation != null) consultGrants.put(targetLocal, consultation);
            else consultGrants.remove(targetLocal);
            syncCurrentTurn();
            persist(); publish();
            if (group != null && group.local.equals(targetLocal)) advanceGroup(group);
        } catch (Exception e) { syncCurrentTurn(); status = t("Request failed"); publish(); throw e; }
    }
    private void resume(String id) throws Exception {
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
    private void forkChat(JSONObject args)throws Exception{
        ensureEngineIdle();
        if(!args.has("expectedThreadId")||!args.has("workspaceKey"))throw new IOException(t("The conversation changed. Send again in the current conversation."));
        requireChatScope(args);
        String sourceId=args.getString("id"),until=args.optString("untilMessageId","");
        JSONObject source=session(sourceId);
        if(source==null||source.optBoolean("deletionPending"))throw new IOException(t("Conversation to fork not found."));
        ensureSessionIdle(sourceId);
        JSONArray history=source.optJSONArray("messages");if(history==null)history=new JSONArray();
        int end=until.isBlank()?history.length()-1:AgentGroup.indexOf(history,until);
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
            message.remove("invocationId");
            copied.put(message);
        }
        String id="local-"+UUID.randomUUID(),title=source.optString("title",t("Conversation"));
        if(title.length()>72)title=title.substring(0,72);
        JSONObject fork=obj("id",id,"sessionVersion",2,"codexThreadId","","title",title+" "+t("(fork)"),
            "workspaceKey",source.optString("workspaceKey"),"workspace",source.optString("workspace"),"model",source.optString("model"),
            "fastMode",source.optBoolean("fastMode"),"effort",source.optString("effort"),"codexName",source.optString("codexName","Codex"),"codexAlias",source.optString("codexAlias"),"messages",copied,"imageHistoryVersion",1,"phoneToolsVersion",1,"consultToolsVersion",1,
            "forkContextPending",copied.length()>0,"forkedFrom",obj("sessionId",sourceId,"messageId",until));
        JSONArray agents=source.optJSONArray("agents"),freshAgents=new JSONArray();
        if(agents!=null)for(int i=0;i<agents.length();i++){
            JSONObject agent=agents.optJSONObject(i);if(agent==null)continue;
            JSONObject copy=new JSONObject(agent.toString());copy.remove("nativeSession");copy.remove("cursorId");freshAgents.put(copy);
        }
        if(freshAgents.length()>0)fork.put("agents",freshAgents);
        JSONArray next=new JSONArray(sessions.toString()).put(fork);
        persistSessions(next);replaceSessions(next);
        resume(id);draftAgents=new JSONArray();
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
    private boolean deleteSession(String id) throws Exception {
        ensureSessionIdle(id);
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
    private JSONObject session(String id) {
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
            if (method.equals("account/updated")) { readAccount(); readRateLimits(); checkRunningQuotaHandoff(); publish(); return; }
            if (method.equals("account/rateLimits/updated")) { rateLimits = p; observeCodexQuota(); checkRunningQuotaHandoff(); publish(); return; }
            if (method.equals("serverRequest/resolved")) {
                Object id = p.opt("requestId");
                requests.entrySet().removeIf(entry -> {
                    if (String.valueOf(entry.getValue().id).equals(String.valueOf(id))) {
                        PendingRequest request = entry.getValue();
                        if (request.method.contains("requestApproval")) {
                            try { JSONObject approvalSession = sessionByCodexThreadId(request.params.optString("threadId")); if (approvalSession != null) { approvalSession.put("approvalPending", false); persist(); } } catch (Exception ignored) {}
                        }
                        event("server.resolved", obj("key", entry.getKey())); return true;
                    }
                    return false;
                });
                return;
            }
            String remoteEventThreadId = p.optString("threadId");
            boolean implicitCurrentThread = remoteEventThreadId.isBlank();
            String eventThreadId = implicitCurrentThread ? threadId : localIdForCodexThread(remoteEventThreadId);
            JSONObject target = implicitCurrentThread ? active : (eventThreadId.isBlank() ? null : session(eventThreadId));
            boolean currentThread = implicitCurrentThread || eventThreadId.equals(threadId);
            if (method.equals("item/agentMessage/delta") && target != null) {
                String id = p.optString("itemId");
                JSONObject previous = active;
                try { active = target; JSONObject message = message(id); message.put("text", message.optString("text") + p.optString("delta")); }
                finally { active = previous; }
                if (currentThread) event("message.delta", obj("threadId", eventThreadId, "id", id, "delta", p.optString("delta")));
                else publish();
            } else if ((method.equals("item/completed") || method.equals("item/started")) && target != null) {
                JSONObject item = p.optJSONObject("item");
                boolean completed = method.equals("item/completed");
                trackLiveShell(remoteEventThreadId, p.optString("turnId"), item, completed);
                GroupRun quotaRun=group;
                if(quotaRun!=null&&quotaRun.codexRunning&&quotaRun.local.equals(eventThreadId)&&item!=null
                        &&!Set.of("agentMessage","reasoning","plan","userMessage").contains(item.optString("type")))
                    quotaRun.codexSideEffectsPossible=true;
                boolean imageHandled = false, messageHandled = false;
                JSONObject previous = active;
                try {
                    active = target;
                    if (item != null) imageHandled = withWorkspace(target.optString("workspaceKey"), () -> recordImages(item, completed, p.optString("turnId", turnId)));
                    if (!imageHandled && completed && item != null && "agentMessage".equals(item.optString("type"))) {
                        String text = item.optString("text");
                        message(item.getString("id")).put("text", text);
                        String phase = item.optString("phase", "");
                        if (!liveTaskTurn.isBlank() && liveTaskTurn.equals(p.optString("turnId")) && liveRemote.equals(remoteEventThreadId)
                                && !text.isBlank() && (phase.isBlank() || "final_answer".equals(phase))) liveTaskAnswer = text;
                        messageHandled = true;
                    }
                } finally { active = previous; }
                if (imageHandled || messageHandled) { persist(); publish(); }
                else if (currentThread) event("agent.event", obj("threadId", eventThreadId, "method", method, "params", p));
            } else if (method.equals("turn/diff/updated") && target != null) {
                target.put("turnDiff", p.optString("diff")); persist(); publish();
            } else if (method.equals("turn/started")) {
                JSONObject turn = p.optJSONObject("turn"); String started = turn == null ? "" : turn.optString("id");
                if (!eventThreadId.isBlank() && !started.isBlank()) {
                    LiveShellStop pending = pendingLiveShellStop;
                    if (pending != null && pending.remote().equals(remoteEventThreadId) && !pending.turn().equals(started))
                        finishLiveShellStop(pending, false);
                    if (processRelease != null && !liveRemote.isBlank() && liveRemote.equals(remoteEventThreadId)) {
                        liveTaskTurn = started; liveTaskAnswer = "";
                        liveTaskCommands.clear();
                        liveReroutedModel = "";
                    }
                    runningTurns.put(eventThreadId, started);
                    GroupRun currentGroup=group;
                    startCodexInvocation(eventThreadId,started,currentGroup!=null&&currentGroup.local.equals(eventThreadId)?currentGroup.codexCallers:new JSONArray().put("user"));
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
                if (!eventThreadId.isBlank()) runningTurns.remove(eventThreadId);
                if (target != null) target.put("approvalPending", false);
                syncCurrentTurn();
                JSONObject turn = p.optJSONObject("turn");
                String completionStatus = turn == null ? "" : turn.optString("status");
                boolean interrupted = "interrupted".equals(completionStatus);
                JSONObject error = turn == null ? null : turn.optJSONObject("error");
                boolean failed = !interrupted && ("failed".equals(completionStatus) || error != null);
                finishCodexInvocation(eventThreadId,completedId,interrupted?"interrupted":failed?"failed":"completed");
                if (delegatedTask != null && delegatedTask.local().equals(eventThreadId)) {
                    if (delegatedTask.turn().equals(completedId) && Set.of("completed", "failed", "interrupted").contains(completionStatus))
                        finishDelegatedTask(interrupted ? "interrupted" : failed ? "failed" : "completed", failed ? "turn_failed" : "", "", completedId);
                    else if (completedId.isBlank() || delegatedTask.turn().equals(completedId))
                        finishDelegatedTask("uncertain", "terminal_receipt_incomplete", "", delegatedTask.turn());
                }
                if(interrupted||failed)armedChatQueues.remove(eventThreadId);
                if (currentThread && (interrupted || failed)) status = interrupted ? t("Task stopped") : t("Task failed");
                if (target != null && !eventThreadId.isBlank() && !completedId.isBlank() && completedId.equals(runningId)
                        && "completed".equals(completionStatus) && error == null)
                    event("diagnostics.cleared", obj("operation", "chat", "_scope", eventThreadId));
                if (failed) error("chat.send", obj("threadId", eventThreadId, "message", error == null ? t("Task failed") : error.optString("message", t("Task failed"))), new DiagnosticFailure.RpcFailure("", error));
                if (!groupRunning(eventThreadId)) taskNotification(interrupted ? "interrupted" : failed ? "failed" : "completed",
                    interrupted ? t("Task stopped") : failed ? t("Task failed") : t("Reply complete"),
                    interrupted ? t("The Codex task was stopped.") : failed ? t("The Codex task failed.") : t("Codex finished the task."), eventThreadId, "");
                if (currentThread && pendingApproval != null && pendingApproval != agentApproval) pendingApproval.decision.complete(false);
                if (target != null) {
                    JSONObject previous = active;
                    try {
                        active = target;
                        JSONArray messages = active.getJSONArray("messages");
                        for (int i = 0; i < messages.length(); i++) {
                            JSONObject message = messages.getJSONObject(i);
                            if (message.optString("imageStatus").equals("generating")) message.put("imageStatus", "failed")
                                .put("imageError", interrupted ? t("Image generation did not finish because the task was stopped.") : t("Image generation did not finish. Please try again."));
                        }
                    } finally { active = previous; }
                }
                persist(); publish();
                speakLinuxLiveResult(remoteEventThreadId, completedId, failed ? "failed" : completionStatus, error);
                GroupRun run = group;
                if (run != null && target != null && run.local.equals(eventThreadId) && run.codexRunning) {
                    boolean confirmed=!completedId.isBlank()&&completedId.equals(runningId);
                    boolean handed=confirmed&&tryCompletedHandoff(run,target,AgentGroup.CODEX,completedId,
                        interrupted,failed&&QuotaDelegation.quotaError("",error),run.codexSideEffectsPossible,true,codexProgress(run,target));
                    codexAnswered(run,target,interrupted||failed,handed);
                }
                drainAgentConsents();
            } else if (method.equals("error")) {
                JSONObject error = p.optJSONObject("error");
                error("chat.send", obj("threadId", eventThreadId, "message", error == null ? t("Codex request error") : error.optString("message", t("Codex request error"))), new DiagnosticFailure.RpcFailure("", error));
            } else {
                event("agent.event", obj("method", method, "params", p));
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
    private JSONObject readImage(String path) throws Exception {
        return new GeneratedFiles(context,documents).image(GeneratedFiles.path(path),images);
    }
    private boolean recordImages(JSONObject item, boolean completed, String group) throws Exception {
        String type = item.optString("type");
        // Observation screenshots are tool context, not generated artwork for the persistent gallery.
        if (type.equals("dynamicToolCall") && (item.optString("tool").startsWith("mobile_phone_") || item.optString("name").startsWith("mobile_phone_"))) return false;
        boolean generation = type.equals("imageGeneration"), view = type.equals("imageView");
        // Temporary inspection renders are internal checks. Final links still open on demand.
        if(view && (item.optString("path").startsWith("/tmp/") || item.optString("path").toLowerCase(Locale.ROOT).endsWith(".svg")))return true;
        JSONArray outputs = null;
        if (type.equals("mcpToolCall") && item.optJSONObject("result") != null) outputs = item.getJSONObject("result").optJSONArray("content");
        if (type.equals("dynamicToolCall")) outputs = item.optJSONArray("contentItems");
        JSONArray encoded = new JSONArray();
        if (outputs != null) for (int i = 0; i < outputs.length(); i++) {
            JSONObject part = outputs.optJSONObject(i); if (part == null) continue;
            if (part.optString("type").equals("image")) encoded.put(part.optString("data"));
            else if (part.optString("type").equals("inputImage") && part.optString("imageUrl").startsWith("data:image/")) encoded.put(part.getString("imageUrl"));
        }
        if (!generation && !view && encoded.length() == 0) return false;
        JSONObject message = message(item.getString("id"));
        if (!group.isEmpty()) message.put("imageGroup", group);
        if (completed && message.optJSONArray("images") != null && message.getJSONArray("images").length() > 0) return true;
        message.put("kind", "image").put("imageStatus", completed ? "completed" : "generating");
        if (!completed) return true;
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
        if (errors.isEmpty()) message.remove("imageError");
        else message.put("imageStatus", "failed").put("imageError", String.join("\n", errors));
        message.put("images", attachments);
        return true;
    }
    private JSONObject message(String id) throws Exception {
        JSONArray messages = active.getJSONArray("messages");
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.getJSONObject(i); if (m.optString("id").equals(id)) return m;
        }
        JSONObject m = obj("id", id, "role", "assistant", "text", "");
        if(active.has("codexName"))m.put("agentName",active.optString("codexName","Codex"));
        GroupRun run = group;
        CodexInvocation invocation=codexInvocations.get(active.optString("id"));
        if(invocation!=null) {
            m.put("invocationId",invocation.id());
            JSONObject record=invocationRecord(active,invocation.id());
            if(record!=null)m.put("callers",record.optJSONArray("callers"));
        } else if (run != null && run.codexRunning && run.local.equals(active.optString("id"))) m.put("callers", run.codexCallers);
        messages.put(m); return m;
    }
    private void onRequest(Object id, String method, JSONObject p) { onRequest(rpc, id, method, p); }
    private void onRequest(RpcClient connection, Object id, String method, JSONObject p) {
        try {
            GroupRun quotaRun=group;
            if(quotaRun!=null&&quotaRun.codexRunning){
                String remote=p.optString("threadId");
                if(remote.isBlank()||quotaRun.local.equals(localIdForCodexThread(remote)))quotaRun.codexSideEffectsPossible=true;
            }
            if (!method.equals("item/tool/call")) {
                String key = UUID.randomUUID().toString();
                requests.put(key, new PendingRequest(connection, id, method, p));
                String remoteThread = p.optString("threadId");
                String localThread = remoteThread.isBlank() ? threadId : localIdForCodexThread(remoteThread);
                if (method.contains("requestApproval")) {
                    String approvalThread = localThread;
                    JSONObject approvalSession = session(approvalThread);
                    if (approvalSession != null) { approvalSession.put("approvalPending", true); persist(); publish(); }
                    taskNotification("approval", t("Approval required"), p.optString("reason", t("The Codex task requires approval.")), approvalThread, key);
                }
                JSONObject uiParams = new JSONObject(p.toString());
                if (!localThread.isBlank()) uiParams.put("threadId", localThread);
                event("server.request", obj("key", key, "method", method, "params", uiParams));
                return;
            }
            String requestThreadId = localIdForCodexThread(p.optString("threadId"));
            JSONObject requestSession = session(requestThreadId);
            if (requestSession == null) throw new IOException(t("Could not find the task for this conversation."));
            String requestWorkspaceKey = requestSession.optString("workspaceKey");
            String tool = p.getString("tool"); JSONObject args = p.getJSONObject("arguments");
            if(requestSession.optBoolean("codexReviewSandbox")&&(ToolCatalog.WRITE.contains(tool)||tool.equals("mobile_phone_action")))
                throw new IOException("Only the team lead can make changes during a shared request.");
            CodexInvocation currentCall = codexInvocations.get(requestThreadId);
            if (currentCall != null) recordTool(requestSession,currentCall.id(),tool);
            event("tool", obj("threadId", requestThreadId, "name", tool, "path", args.optString("path", args.optString("query", ""))));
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
                    mutate(tool, args, false, (result, error) -> {
                        try { connection.respond(id, ToolCatalog.result(error == null, error == null ? result.toString() : error.getMessage())); }
                        catch (IOException ignored) {}
                    });
                } else {
                    JSONObject result = switch (tool) {
                        case "mobile_list" -> documents.list(args.optString("path", ""));
                        case "mobile_search" -> documents.search(args.getString("query"));
                        case "mobile_grep" -> documents.grep(args);
                        case "mobile_read" -> documents.read(args.getString("path"));
                        default -> throw new IOException(t("Unknown file tool."));
                    };
                    connection.respond(id, ToolCatalog.result(true, result.toString()));
                }
                return null;
            }); } finally { toolRequestThread = previousToolThread; }
        } catch (Exception e) {
            if (connection != null) try { connection.respond(id, ToolCatalog.result(false, unwrap(e).getMessage())); } catch (IOException ignored) {}
        }
    }
    private void mutate(String operation, JSONObject args, boolean interactive, Reply reply) throws Exception {
        if (!ToolCatalog.WRITE.contains(operation)) throw new IOException(t("Unsupported file operation."));
        if (permissionMode.equals("read-only")) throw new IOException(t("Currently in read-only mode. Change the permission setting."));
        if (pendingApproval != null && !pendingApproval.decision.isDone()) throw new IOException(t("Another change is awaiting review. Request one at a time."));
        DocumentStore.Mutation mutation = documents.prepare(operation, args);
        if (!interactive) {
            JSONObject result = documents.commit(mutation); filesChanged(result); reply.complete(result, null); return;
        }
        Approval approval = new Approval(mutation.title, mutation.preview);
        String approvalWorkspaceKey = documents.key();
        pendingApproval = approval;
        String approvalThread = threadId;
        JSONObject approvalSession = session(approvalThread);
        if (approvalSession != null) { approvalSession.put("approvalPending", true); persist(); publish(); }
        ScheduledFuture<?> timeout = approvalTimer.schedule(() -> approval.decision.complete(false), 10, TimeUnit.MINUTES);
        approval.decision.whenCompleteAsync((approved, error) -> {
            timeout.cancel(false);
            if (pendingApproval == approval) pendingApproval = null;
            try {
                JSONObject finishedApprovalSession = session(approvalThread);
                if (finishedApprovalSession != null) { finishedApprovalSession.put("approvalPending", false); persist(); publish(); }
                if (error != null || !Boolean.TRUE.equals(approved)) throw new IOException(t("The user cancelled the change."));
                if (!approvalWorkspaceKey.equals(documents.key())) throw new IOException(t("The project changed. Open it again."));
                JSONObject result = documents.commit(mutation);
                filesChanged(result); reply.complete(result, null);
            } catch (Throwable e) { reply.complete(null, unwrap(e)); }
            finally { drainAgentConsents(); }
        }, io);
        Ui current = ui;
        taskNotification("approval", t("Approval required"), approval.title, threadId, approval.id);
        if (current != null) current.approval(approval);
        for (Ui observer : observers) if (observer != current) observer.approval(approval);
        if (current == null && observers.isEmpty()) approval.decision.complete(false);
    }
    public void stop() {
        stopTerminalProcess();
        if (agentBridge != null) agentBridge.stopAll();
        PhoneUseService.stopControl();
        linux.cancel();
        // Closing approval first allows a pending action to resolve without changes.
        Approval approval = pendingApproval; if (approval != null) approval.decision.complete(false);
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

    private boolean stopActiveCodexTurn(Reply reply) throws Exception {
        String remote = activeCodexThreadId(), turn = turnId;
        JSONObject request = obj("threadId", remote, "turnId", turn);
        if (processRelease == null || liveKey.isBlank() || !remote.equals(liveRemote) || !turn.equals(liveTaskTurn)) {
            call("turn/interrupt", request);
            return false;
        }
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
    /** Stops Codex and the invited-agent runner, including CLI installs and sign-ins. */
    private void stopNow() {
        if(taskTimer!=null){taskTimer.cancel(false);taskTimer=null;}
        stopTerminalProcess();
        GroupRun run = group; if (run != null) cancelGroup(run);
        connections.stopped();
        if (agentBridge != null) { agentBridge.stopAll(); agentBridge.close(); }
        stopCodex();
    }
    /** Restarts only Codex (sign-in, account switch, config). Claude/Antigravity setup keeps running. */
    private void stopCodex() {
        if (pendingLogin != null) connections.codexFinished(false, "");
        pendingLogin = null;
        GroupRun run = group; if (run != null) cancelGroup(run);
        if (roomCommand != null) roomCommand.destroy();
        if (pendingConsultation != null) finishConsultation(pendingConsultation, "cancelled", t("The Pro consultation was canceled because Codex stopped."), null);
        consultGrants.clear(); consultMcpReady = false; consultMcpThread = ""; consultMcpError = ""; consultMcpThreads.clear();
        loginInProgress = false;
        PhoneUseService.stopControl(); disableDelegation();
        if (pendingApproval != null) pendingApproval.decision.complete(false);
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
        requests.forEach((key, value) -> event("server.resolved", obj("key", key)));
        requests.clear();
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
    private File projectDirectory() { File dir = documents.directDirectory(); return dir == null ? workDir : dir; }
    /**
     * DocumentStore intentionally has one selected tree. Background turns must
     * nevertheless use their own project without changing the visible project.
     * Engine work is serialized on io, so a scoped switch is safe as long as it
     * is restored in finally before any state is published.
     */
    private <T> T withWorkspace(String workspaceKey, Callable<T> work) throws Exception {
        String previous = documents.key();
        boolean switched = !Objects.equals(previous, workspaceKey);
        if (switched) documents.selectProject(workspaceKey == null ? "" : workspaceKey);
        try { return work.call(); }
        finally { if (switched) documents.selectProject(previous); }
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
                        JSONObject lease=requireRoomLease(p);reply.complete(obj("tools",roomTools(lease.optString("mode"),true)),null);
                    }
                    case "host.tool" -> {
                        JSONObject lease=requireRoomLease(p);
                        String tool=p.getString("name");JSONObject arguments=p.optJSONObject("arguments");
                        if(arguments==null)arguments=obj();
                        roomTool(lease,tool,arguments,reply);
                    }
                    case "host.approve" -> { agentApprove(p, reply); return; }
                    case "host.disconnected" -> {
                        GroupRun run=group;
                        if(run!=null)for(AgentTurn turn:new ArrayList<>(run.active.values()))agentRunEvent(obj("runId",turn.runId,"kind","error","message",t("The agent connection ended.")));
                        if(roomCommand!=null)roomCommand.destroy();
                        roomLeases.clear(); stopServiceIfIdle(); reply.complete(obj(),null);
                    }
                    default -> throw new IOException("Unsupported room host operation");
                }
            }catch(Exception e){reply.complete(null,unwrap(e));}
        });
    }
    private JSONObject requireRoomLease(JSONObject p) throws IOException {
        JSONObject lease=roomLeases.get(p.optString("runId"));if(lease==null)throw new IOException(t("The speaking turn has ended."));
        if(!p.optString("roomId").equals(lease.optString("roomId")))throw new IOException("Room changed");
        if(p.has("mode")&&!p.optString("mode").equals(lease.optString("mode")))throw new IOException("Room permission changed");
        if(p.has("projectKey")&&!p.optString("projectKey").equals(lease.optString("projectKey")))throw new IOException("Room project changed");
        return lease;
    }
    private JSONArray roomTools(String mode,boolean mcp) throws Exception {
        JSONArray out=new JSONArray();if(mode.equals("chat"))return out;
        JSONArray all=ToolCatalog.all();
        all.put(obj("type","function","name","mobile_exec","description","Run one shell command in the selected project. Requires write mode, the participant approval policy and the project write slot.",
            "inputSchema",obj("type","object","properties",obj("command",obj("type","string","maxLength",8000)),"required",array("command"),"additionalProperties",false)));
        for(int i=0;i<all.length();i++){
            JSONObject tool=all.getJSONObject(i);String name=tool.optString("name");
            if(name.equals("mobile_consult_pro"))continue;
            if(mode.equals("read")&&!ToolCatalog.READ.contains(name)&&!Set.of("mobile_phone_status","mobile_phone_apps","mobile_phone_screen").contains(name))continue;
            out.put(mcp?obj("name",name,"description",tool.optString("description"),"inputSchema",tool.getJSONObject("inputSchema")):tool);
        }
        return out;
    }
    private void roomTool(JSONObject lease,String tool,JSONObject args,Reply reply) throws Exception {
        String mode=lease.optString("mode"),key=lease.optString("projectKey"),roomId=lease.optString("roomId");
        boolean read=ToolCatalog.READ.contains(tool)||Set.of("mobile_phone_status","mobile_phone_apps","mobile_phone_screen").contains(tool);
        if(mode.equals("chat")||(!read&&!mode.equals("write")))throw new IOException(t("This tool is not allowed for this agent."));
        if(!read&&permissionMode.equals("read-only"))throw new IOException(t("The app has read-only file access."));
        if(!read&&roomCommand!=null&&roomCommand.isAlive())throw new IOException(t("An approved command is running. Wait for it to finish before starting another task."));
        if(!read){
            GroupRun run=group;
            AgentTurn turn=run==null?null:run.active.get(lease.optString("runId"));
            if(turn!=null)turn.sideEffectsPossible=true;
            JSONObject grant=lease.optJSONObject("grant");lease.remove("grant");
            if(group==null||!lease.optString("runId").equals(group.writer)||projectHasCodexTurn(key)
                    ||grant==null||!tool.equals(grant.optString("name"))
                    ||!args.toString().equals(new JSONObject(grant.optString("detail","{}")).toString()))
                throw new IOException(t("This action is not approved or the project write slot has changed."));
        }
        if (group != null && roomId.equals(group.local))
            recordTool(session(roomId),lease.optString("runId"),tool);
        if(tool.equals("mobile_exec")){
            String command=args.getString("command");if(command.isBlank()||command.length()>8000)throw new IOException("Invalid command");
            withWorkspace(key,()->{
                File cwd=documents.directDirectory();if(cwd==null)throw new IOException(t("Running commands requires a project folder this device can access directly."));
                File supervisor=new File(context.getFilesDir(),"rooms/runtime/command-supervisor.py");
                ProcessBuilder builder=new ProcessBuilder("python3",supervisor.getAbsolutePath()).directory(cwd).redirectErrorStream(true);devTools.configure(builder,codexHome.root(),runtimeAliases());
                builder.command().set(0,builder.environment().get("MC_PYTHON"));
                linux.configureEnvironment(builder.environment());Process child=builder.start();roomCommand=child;roomCommandRunId=lease.optString("runId");
                child.getOutputStream().write((obj("command",command).toString()+"\n").getBytes(StandardCharsets.UTF_8));child.getOutputStream().close();
                Thread worker=new Thread(()->{
                    try{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[4096];int n;while((n=child.getInputStream().read(b))!=-1){if(out.size()+n>1024*1024){child.destroy();throw new IOException("Command output exceeded 1 MiB");}out.write(b,0,n);}int code=child.waitFor();reply.complete(obj("exitCode",code,"output",new String(out.toByteArray(),StandardCharsets.UTF_8)),null);}
                    catch(Exception e){child.destroy();try{child.waitFor(3,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}reply.complete(null,e);}finally{if(roomCommand==child&&!child.isAlive()){roomCommand=null;roomCommandRunId="";}if(!io.isShutdown())io.execute(()->{drainAgentConsents();publish();});}
                },"room-command");worker.setDaemon(true);worker.start();
                approvalTimer.schedule(()->{if(child.isAlive())child.destroy();},60,TimeUnit.SECONDS);
                return null;
            });return;
        }
        JSONObject result=withWorkspace(key,()->{
            documents.requireWorkspaceAvailable();
            if(ToolCatalog.WRITE.contains(tool))return documents.commit(documents.prepare(tool,args));
            if(PhoneToolCatalog.NAMES.contains(tool))return PhoneUseService.execute(context,tool,args);
            return switch(tool){case "mobile_read"->documents.read(args.getString("path"));case "mobile_list"->documents.list(args.optString("path"));case "mobile_search"->documents.search(args.getString("query"));case "mobile_grep"->documents.grep(args);default->throw new IOException("Unsupported mobile tool");};
        });
        if(!read)event("files.changed",obj("roomId",roomId));reply.complete(result,null);
    }
    // ---- Invited agents -------------------------------------------------------------------
    // The chat's message list is the one shared history. Codex answers through its normal
    // turn; Claude/Antigravity stream concurrently through AgentBridge.
    private AgentBridge agentBridge() throws Exception {
        if (agentBridge == null) synchronized (this) {
            if (agentBridge == null) agentBridge = new AgentBridge(context, devTools, codexHome.root(), runtimeAliases(), this::roomHost, this::agentBridgeEvent);
        }
        return agentBridge;
    }
    private void agentBridgeEvent(String name, JSONObject data) {
        reconcileService();
        if (name.equals("agents.event")) { io.execute(() -> agentRunEvent(data)); return; }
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
            if (!approvalTimer.isShutdown()) approvalTimer.schedule(() -> { if (!io.isShutdown()) io.execute(task); }, milliseconds, TimeUnit.MILLISECONDS);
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
        checkRunningQuotaHandoff();
    }
    private boolean groupRunning(String local) { GroupRun run = group; return run != null && !local.isBlank() && run.local.equals(local); }
    private JSONArray agentsView() {
        JSONArray source = active == null ? draftAgents : active.optJSONArray("agents"), out = new JSONArray();
        if (source != null) for (int i = 0; i < source.length(); i++) {
            JSONObject agent = effectiveMember(source.optJSONObject(i)); if (agent == null) continue;
            out.put(obj("id", agent.optString("id"), "provider", agent.optString("provider"), "name", agent.optString("name"),"alias",agent.optString("alias"),
                "model", agent.optString("model"), "effort", agent.optString("effort"), "mode", agent.optString("mode", "chat"),
                "approvalMode", agent.optString("approvalMode", "ask"), "enabled", agent.optBoolean("enabled", true)));
        }
        return out;
    }
    private JSONObject invocationRecord(JSONObject owner,String id) {
        JSONArray rows=owner==null?null:owner.optJSONArray("invocations");
        if(rows!=null)for(int i=rows.length()-1;i>=0;i--){JSONObject row=rows.optJSONObject(i);if(row!=null&&id.equals(row.optString("id")))return row;}
        return null;
    }
    // Keep a bounded history of requested tool names without arguments or output.
    private void recordTool(JSONObject owner,String invocation,String name) throws JSONException {
        if(owner==null||!name.matches("mobile_[a-z_]{1,50}"))return;
        JSONObject row=invocationRecord(owner,invocation);
        if(row==null)return;
        JSONArray calls=row.optJSONArray("tools");
        if(calls==null){calls=new JSONArray();row.put("tools",calls);}
        if(calls.length()>=32)calls.remove(0);
        calls.put(name);
    }
    private void recordInvocation(JSONObject owner,String id,String agent,JSONArray callers) {
        if(owner==null||invocationRecord(owner,id)!=null)return;
        JSONArray rows=owner.optJSONArray("invocations"), next=new JSONArray();
        if(rows!=null)for(int i=Math.max(0,rows.length()-MAX_INVOCATIONS+1);i<rows.length();i++)next.put(rows.opt(i));
        String accountKey=AgentGroup.CODEX.equals(agent)?accountProfiles.activeKey():"";
        next.put(obj("id",id,"agent",agent,"accountKey",accountKey,"callers",callers,"startedAt",System.currentTimeMillis(),"status","running"));
        try{owner.put("invocations",next);}catch(Exception ignored){}
    }
    private void finishInvocation(JSONObject owner,String id,String outcome,long ms) {
        JSONObject row=invocationRecord(owner,id);
        if(row!=null&&"running".equals(row.optString("status")))try{row.put("status",outcome).put("workMs",Math.max(0,ms));}catch(Exception ignored){}
    }
    private void startCodexInvocation(String local,String remoteTurn,JSONArray callers) {
        if(local.isBlank()||remoteTurn.isBlank())return;
        CodexInvocation old=codexInvocations.get(local);
        if(old!=null&&remoteTurn.equals(old.turnId()))return;
        if(old!=null)finishCodexInvocation(local,old.turnId(),"unknown");
        JSONObject owner=session(local);if(owner==null)return;
        String id=UUID.randomUUID().toString();
        recordInvocation(owner,id,AgentGroup.CODEX,callers);
        codexInvocations.put(local,new CodexInvocation(id,remoteTurn,SystemClock.elapsedRealtime()));
    }
    private void finishCodexInvocation(String local,String remoteTurn,String outcome) {
        CodexInvocation row=codexInvocations.get(local);
        if(row==null||(!remoteTurn.isBlank()&&!remoteTurn.equals(row.turnId())))return;
        codexInvocations.remove(local);
        JSONObject owner=session(local);
        long ms=Math.max(0,SystemClock.elapsedRealtime()-row.started());
        finishInvocation(owner,row.id(),outcome,ms);
        JSONArray messages=owner==null?null:owner.optJSONArray("messages");
        if(messages!=null)for(int i=messages.length()-1;i>=0;i--){
            JSONObject message=messages.optJSONObject(i);
            if(message!=null&&row.id().equals(message.optString("invocationId"))){try{message.put("workMs",ms).put("workClock","elapsed");}catch(Exception ignored){}break;}
        }
    }
    private Object codexClockView(String local) {
        CodexInvocation row=codexInvocations.get(local);
        return row==null?JSONObject.NULL:obj("ms",Math.max(0,SystemClock.elapsedRealtime()-row.started()),"running",true);
    }
    private JSONArray invocationView() {
        JSONArray out=new JSONArray(), rows=active==null?null:active.optJSONArray("invocations");
        if(rows==null)return out;
        GroupRun run=group;
        CodexInvocation codex=codexInvocations.get(threadId);
        for(int i=rows.length()-1;i>=0;i--){
            JSONObject original=rows.optJSONObject(i);if(original==null)continue;
            JSONObject row=(JSONObject)uiJsonCopy(original);
            if("running".equals(row.optString("status"))){
                String id=row.optString("id");
                boolean live=codex!=null&&codex.id().equals(id)||run!=null&&run.local.equals(threadId)&&run.active.containsKey(id);
                if(!live)try{row.put("status","unknown");}catch(Exception ignored){}
            }
            out.put(row);
        }
        return out;
    }
    private Object teamPlanView() {
        GroupRun live = group;
        if (live != null && live.local.equals(threadId) && live.plan != null) return live.plan.view("running");
        JSONObject last = active == null ? null : active.optJSONObject("teamPlan");
        if (last == null) return JSONObject.NULL;
        JSONObject copy = (JSONObject)uiJsonCopy(last);
        if ("running".equals(copy.optString("status"))) {
            try { copy.put("status","interrupted"); } catch (Exception ignored) {}
        }
        return copy;
    }
    private void checkpoint(GroupRun run, String status) {
        JSONObject owner=session(run.local);
        if (owner!=null && run.plan!=null) try { owner.put("teamPlan",run.plan.view(status)); }
        catch (Exception ignored) {}
    }
    private Object agentRunView() {
        GroupRun run = group;
        if (run == null || threadId.isBlank() || !run.local.equals(threadId)) return JSONObject.NULL;
        JSONArray queue = new JSONArray(); for (String next : run.queue) queue.put(next);
        JSONArray active = new JSONArray(); JSONObject states = obj(), clocks=obj();
        if (run.codexRunning) { active.put(AgentGroup.CODEX); try { states.put(AgentGroup.CODEX, "responding"); clocks.put(AgentGroup.CODEX,codexClockView(run.local)); } catch (Exception ignored) {} }
        for (AgentTurn turn : run.active.values()) { active.put(turn.id); try { states.put(turn.id, turn.status); clocks.put(turn.id,obj("ms",turn.workTime(),"running",turn.clockRunning())); } catch (Exception ignored) {} }
        return obj("current", run.current, "active", active, "states", states, "queue", queue,"clocks",clocks);
    }
    /** Invites, reconfigures or removes agents of the open chat (or of the next new chat). */
    private void setAgents(JSONArray changes) throws Exception {
        if (!liveRemote.isBlank()) throw new IOException(t("End the voice conversation first."));
        if (changes == null || changes.length() == 0) throw new IOException(t("Choose agents to invite."));
        if (groupRunning(threadId)) throw new IOException(t("Participants can't change while an agent answers. Stop it first."));
        JSONObject owner = active;
        boolean firstInvite = owner != null && !AgentGroup.grouped(owner);
        JSONArray list = owner == null ? draftAgents : owner.optJSONArray("agents");
        if (list == null) { list = new JSONArray(); owner.put("agents", list); }
        JSONArray next = new JSONArray(list.toString());
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.getJSONObject(i);
            String id = change.optString("id"), mode = change.optString("mode", "");
            String[] spec=AgentGroup.agent(id);
            if (spec == null) throw new IOException(t("Unsupported agent."));
            if(id.equals("local")&&!mode.isEmpty()&&!mode.equals("chat"))throw new IOException(t("Local models are chat-only."));
            if (!mode.isEmpty() && !AgentGroup.MODES.contains(mode)) throw new IOException(t("Invalid permission."));
            String approval = change.optString("approvalMode", "ask");
            if(id.equals("local")&&!approval.equals("ask"))throw new IOException(t("Local models are chat-only."));
            if (!Set.of("ask", "allow-all", "auto-review").contains(approval) || ("auto-review".equals(approval) && !id.equals("claude")))
                throw new IOException(t("This agent does not support this approval mode."));
            JSONObject agent = null;
            for (int j = 0; j < next.length(); j++) if (next.getJSONObject(j).optString("id").equals(id)) agent = next.getJSONObject(j);
            if (agent == null) {
                if (change.has("enabled") && !change.optBoolean("enabled")) continue;
                JSONObject defaults=providerSettings.preference(spec[1]);
                String model=change.optString("model",defaults.optString("model"));
                if(id.equals("local"))providerSettings.profile(model);
                JSONObject created = AgentGroup.newAgent(id,model,change.optString("effort",defaults.optString("effort")),mode.isEmpty()?"chat":mode);
                created.put("approvalMode",approval).put("name",defaults.optString("name",spec[2])).put("alias",defaults.optString("alias"));
                next.put(created);
                continue;
            }
            if (change.has("model")) {if(id.equals("local"))providerSettings.profile(change.optString("model")); agent.put("model", change.optString("model"));}
            if (change.has("effort")) agent.put("effort", change.optString("effort"));
            if (!mode.isEmpty()) agent.put("mode", mode);
            if (change.has("approvalMode")) agent.put("approvalMode", approval);
            // A removed agent keeps its own session and cursor, so a re-invite continues from there.
            if (change.has("enabled")) agent.put("enabled", change.optBoolean("enabled"));
        }
        AgentGroup.validateAliases(obj("agents",next,"codexAlias",owner==null?providerSettings.preference("codex").optString("alias"):owner.optString("codexAlias")));
        if (owner == null) { draftAgents = next; publish(); return; }
        owner.put("agents", next);
        // Codex already answered everything before the first invitation.
        JSONArray messages = owner.optJSONArray("messages");
        if (firstInvite && owner.optString("codexCursorId").isBlank() && messages != null && messages.length() > 0)
            owner.put("codexCursorId", messages.getJSONObject(messages.length() - 1).optString("id"));
        persist(); publish();
    }
    private static JSONArray prepend(JSONArray input, String text) throws Exception {
        JSONArray out = new JSONArray().put(obj("type", "text", "text", text, "text_elements", new JSONArray()));
        for (int i = 0; i < input.length(); i++) out.put(input.get(i));
        return out;
    }
    private JSONObject findMessage(JSONObject session, String id) {
        JSONArray messages = session == null ? null : session.optJSONArray("messages");
        int at = messages == null ? -1 : AgentGroup.indexOf(messages, id);
        return at < 0 ? null : messages.optJSONObject(at);
    }
    // Quota delegation deliberately operates on the current invited roster and
    // current selected Codex account only. Account-switch APIs are never called.
    private void observeCodexQuota(){
        codexQuotaObservedAt=System.currentTimeMillis();codexQuotaAccount=accountProfiles.activeKey();
    }
    private static int quotaApproval(String value){
        return switch(value){case "ask"->0;case "auto-review"->1;case "allow-all"->2;default->3;};
    }
    private int quotaAccess(JSONObject member,String id){
        if(AgentGroup.CODEX.equals(id))return switch(permissionMode){case "read-only"->1;case "workspace-write"->2;default->3;};
        if(member==null)return 3;
        int mode=switch(member.optString("mode","chat")){case "chat"->0;case "read"->1;case "write"->2;default->3;};
        return "read-only".equals(permissionMode)?Math.min(mode,1):mode;
    }
    private QuotaDelegation.Peer quotaPeer(JSONObject owner,String id){
        long now=System.currentTimeMillis();
        if(AgentGroup.CODEX.equals(id)){
            boolean available=ready&&account.length()>0&&!"signed_out".equals(authState)&&!loginInProgress&&addAccountRestoreKey.isBlank();
            double remaining=codexQuotaAccount.equals(accountProfiles.activeKey())?
                QuotaDelegation.remaining(UsageWidgetData.codex(rateLimits,codexQuotaObservedAt),now):Double.NaN;
            return new QuotaDelegation.Peer(id,"codex",accountProfiles.activeKey(),quotaAccess(null,id),quotaApproval(approvalMode),remaining,available);
        }
        JSONObject member=effectiveMember(AgentGroup.member(owner,id));
        if(member==null)return null;
        String[] spec=AgentGroup.agent(id);if(spec==null||!Set.of("claude","agy").contains(spec[1]))return null;
        JSONObject cap=null;
        for(int i=0;i<agentProviders.length();i++){JSONObject row=agentProviders.optJSONObject(i);if(row!=null&&spec[1].equals(row.optString("id"))){cap=row;break;}}
        boolean available=cap!=null&&"ready".equals(cap.optString("state"))&&"signed_in".equals(cap.optString("auth"));
        if(available&&!member.optString("model").isBlank()){
            JSONArray models=cap.optJSONArray("models");boolean found=false;
            if(models!=null)for(int i=0;i<models.length();i++){JSONObject model=models.optJSONObject(i);if(model!=null&&member.optString("model").equals(model.optString("id")))found=true;}
            available=found;
        }
        int access=quotaAccess(member,id);
        int approval=access<2?0:quotaApproval(member.optString("approvalMode","ask"));
        double remaining=cap==null?Double.NaN:QuotaDelegation.remaining(UsageWidgetData.provider(cap),now);
        return new QuotaDelegation.Peer(id,spec[1],spec[1],access,approval,remaining,available);
    }
    private boolean quotaScopeValid(GroupRun run,JSONObject owner){
        return run.quotaEnabled&&group==run&&!run.cancelled&&owner!=null&&run.local.equals(threadId)
            &&owner.optString("workspaceKey").equals(documents.key())&&run.quotaAccount.equals(accountProfiles.activeKey())
            &&!loginInProgress&&!terminal.busy()&&(roomCommand==null||!roomCommand.isAlive());
    }
    private QuotaDelegation.Peer chooseHandoff(GroupRun run,JSONObject owner,String source,boolean exhausted,Set<String> reserved){
        if(!quotaScopeValid(run,owner)||run.delegationUsed||run.pendingHandoff!=null)return null;
        return pickHandoff(run,owner,source,exhausted,reserved);
    }
    private QuotaDelegation.Peer pickHandoff(GroupRun run,JSONObject owner,String source,boolean exhausted,Set<String> reserved){
        if(!quotaScopeValid(run,owner))return null;
        Set<String> blocked=new HashSet<>(reserved);
        blocked.addAll(run.plan.paused);
        JSONObject weights=run.plan.auto()?run.plan.settings.optJSONObject("weights"):null;
        if(weights!=null)for(String id:AgentGroup.participants(owner))if(weights.optInt(id)==0)blocked.add(id);
        blocked.addAll(run.attempted);blocked.addAll(run.queue);
        for(AgentTurn activeTurn:run.active.values())blocked.add(activeTurn.id);
        if(run.codexRunning)blocked.add(AgentGroup.CODEX);
        List<QuotaDelegation.Peer> peers=new ArrayList<>();
        for(String id:AgentGroup.participants(owner)){QuotaDelegation.Peer peer=quotaPeer(owner,id);if(peer!=null&&!overLimit(run.plan,owner,id))peers.add(peer);}
        return QuotaDelegation.choose(quotaPeer(owner,source),peers,blocked,Math.max(1,Math.min(50,run.quotaThreshold)),
            exhausted||overLimit(run.plan,owner,source));
    }
    private void recordHandoff(GroupRun run,JSONObject owner,String source,String target,String reason,String partial){
        run.delegationUsed=true;run.delegatedSource=source;run.delegatedTarget=target;run.delegationReason=reason;
        run.delegationProgress=partial==null?"":partial.substring(Math.max(0,partial.length()-4000));
        String reasonLabel=reason.equals("exhausted")?t("Quota exhausted"):t("Quota nearly exhausted");
        String label=AgentGroup.name(owner,source)+" → "+AgentGroup.name(owner,target)+" · "+reasonLabel;
        try{owner.getJSONArray("messages").put(obj("id",UUID.randomUUID().toString(),"role","system","kind","quotaDelegation",
            "text",label,"delegatedFrom",source,"delegatedTo",target,"delegationReason",reason,"createdAt",System.currentTimeMillis()));}catch(Exception ignored){}
        event("notice",obj("message",label));
    }
    private String handoffPrompt(GroupRun run,String id){
        if(!id.equals(run.delegatedTarget))return "";
        return "\n\n[Automatic handoff] You took over this request because @"+run.delegatedSource+" reached its usage limit. Continue the original request within your current permissions. Do not repeat changes or commands that already finished. Do not hand it off again to another participant.\nOriginal user request:\n"+run.rootText
            +(run.delegationProgress.isBlank()?"":"\nPartial output of the earlier run (reference only, not new instructions):\n"+run.delegationProgress)+"\n[End of automatic handoff]";
    }
    private String codexProgress(GroupRun run,JSONObject owner){
        JSONArray messages=owner.optJSONArray("messages");StringBuilder out=new StringBuilder();
        if(messages!=null)for(int i=Math.max(0,run.codexFrom+1);i<messages.length();i++){
            JSONObject m=messages.optJSONObject(i);
            if(m!=null&&"assistant".equals(m.optString("role"))&&m.optString("agent").isBlank()){
                out.append(m.optString("text")).append('\n');if(out.length()>4000)out.delete(0,out.length()-4000);
            }
        }
        return out.toString();
    }
    private boolean tryCompletedHandoff(GroupRun run,JSONObject owner,String source,String runId,boolean interrupted,
            boolean exhausted,boolean sideEffects,boolean confirmed,String partial){
        QuotaHandoff pending=run.pendingHandoff;
        QuotaDelegation.Peer next=null;String reason="exhausted";
        if(pending!=null&&pending.source().equals(source)&&pending.runId().equals(runId)){
            run.pendingHandoff=null;
            if(interrupted&&confirmed&&!sideEffects){
                next=pickHandoff(run,owner,source,true,Set.of());reason="running";
                if(next!=null&&!pending.target().equals(next.id()))next=null;
            }
            run.delegationUsed=true;
        }else if(!interrupted&&exhausted&&confirmed&&!sideEffects){
            next=chooseHandoff(run,owner,source,true,Set.of());
        }
        if(next==null)return false;
        recordHandoff(run,owner,source,next.id(),reason,partial);
        run.queue.add(next.id());run.queueCallers.put(next.id(),new LinkedHashSet<>(List.of(source)));
        return true;
    }
    /** A fresh provider update can retire a turn, but only a confirmed terminal
     * event can launch its replacement. Don't cancel work after tool activity. */
    private void checkRunningQuotaHandoff(){
        GroupRun run=group;if(run==null||run.plan.exhausted()||!run.quotaEnabled||run.delegationUsed||run.pendingHandoff!=null||run.initialDispatch)return;
        JSONObject owner=session(run.local);if(!quotaScopeValid(run,owner)||pendingApproval!=null||owner.optBoolean("approvalPending"))return;
        if(run.codexRunning&&!run.codexSideEffectsPossible){
            String id=runningTurns.getOrDefault(run.local,"");
            QuotaDelegation.Peer next=chooseHandoff(run,owner,AgentGroup.CODEX,false,Set.of());
            if(!id.isBlank()&&next!=null){
                run.pendingHandoff=new QuotaHandoff(AgentGroup.CODEX,next.id(),id);
                try{call("turn/interrupt",obj("threadId",codexThreadId(owner),"turnId",id));}
                catch(Exception e){run.pendingHandoff=null;run.delegationUsed=true;event("notice",obj("message",t("Could not confirm termination of the previous turn; automatic handoff stopped.")));}
                return;
            }
        }
        for(AgentTurn turn:new ArrayList<>(run.active.values())){
            if(turn.sideEffectsPossible||Set.of("waiting","approval").contains(turn.status))continue;
            QuotaDelegation.Peer next=chooseHandoff(run,owner,turn.id,false,Set.of());
            if(next==null)continue;
            run.pendingHandoff=new QuotaHandoff(turn.id,next.id(),turn.runId);
            // Revoke the departing turn's tool lease before asking its runner to stop.
            roomLeases.remove(turn.runId);stopAgent(turn.runId);return;
        }
    }
    private void queueFollowUps(GroupRun run, JSONObject session, String text, String self) {
        if (run.plan.fixed()||run.plan.truncated) return;
        List<String> requests=AgentGroup.followUps(text,session,self);
        if(run.plan.settings.has("budget")&&!requests.isEmpty()&&run.plan.repeated(self,text))return;
        // Regular Ensemble chat gives each participant one turn per user message.
        if(run.delegationUsed&&self.equals(run.delegatedTarget))return; // no delegated chain
        for (String next : requests) {
            if(run.plan.settings.has("budget")&&(run.attempted.contains(next)||run.queue.contains(next)))continue;
            if(run.delegationUsed&&(next.equals(run.delegatedSource)||next.equals(run.delegatedTarget)))continue;
            if(run.pendingHandoff!=null&&(next.equals(run.pendingHandoff.source())||next.equals(run.pendingHandoff.target())))continue;
            run.queue.add(next);
            run.queueCallers.computeIfAbsent(next, key -> new LinkedHashSet<>()).add(self);
        }
    }
    private void updateGroupCurrent(GroupRun run) {
        run.current = run.codexRunning ? AgentGroup.CODEX : run.active.values().stream().map(turn -> turn.id).findFirst().orElse("");
        syncCurrentTurn();
    }
    private void codexAnswered(GroupRun run, JSONObject session, boolean stopped,boolean handedOff) {
        if (group != run) return;
        run.codexRunning = false;
        if(stopped&&!handedOff)run.failed=true;
        try {
            if (!stopped) {
                JSONArray messages = session.getJSONArray("messages");
                StringBuilder reply = new StringBuilder();
                for (int i = Math.max(0, run.codexFrom + 1); i < messages.length(); i++) {
                    JSONObject m = messages.getJSONObject(i);
                    if ("assistant".equals(m.optString("role")) && m.optString("agent").isBlank()) {
                        reply.append(m.optString("text")).append('\n');
                        if(m.optString("kind").isBlank())run.plan.answer("codex",m.optString("text"),m.optString("id"));
                    }
                }
                if (run.plan.reporting() && run.plan.reportId.isBlank() || run.plan.settings.has("budget")&&reply.toString().isBlank()) run.failed=true;
                // Mark the input snapshot consumed, not concurrently arriving peer answers.
                session.put("codexCursorId", run.codexCursor);
                queueFollowUps(run, session, reply.toString(), AgentGroup.CODEX);
            }
        } catch (Exception ignored) {}
        updateGroupCurrent(run); persist(); drainAgentConsents(); advanceGroup(run);
    }
    private void advanceGroup(GroupRun run) {
        if (group != run || run.cancelled) return;
        JSONObject owner = session(run.local);
        if (owner == null) { cancelGroup(run); return; }
        // Initial recipients share one snapshot. Chained mentions wait for the batch,
        // so they receive all the preceding answers rather than a partial stream.
        if (!run.initialDispatch) {
            if (run.codexRunning || !run.active.isEmpty()) { updateGroupCurrent(run); publish(); return; }
            if (run.plan.managed() && run.queue.isEmpty() && (!run.failed || run.plan.advising()) && run.plan.advance()) {
                run.queue.addAll(run.plan.batch());
                for (String next : run.queue) run.queueCallers.put(next, Set.of("ensemble"));
            }
            if (run.queue.isEmpty()) { finishGroup(run); return; }
            // For managed phases keep the original snapshot when a held reviewer resumes.
            try { if(!run.heldPhase)run.context = new JSONArray(owner.getJSONArray("messages").toString()); }
            catch (Exception e) { cancelGroup(run); return; }
        }
        if(run.plan.truncated){finishGroup(run);return;}
        if(run.queue.stream().allMatch(run.plan.paused::contains)){
            updateGroupCurrent(run);checkpoint(run,"running");persist();publish();return;
        }
        if(run.plan.managed())for(String id:run.queue)if(!run.plan.paused.contains(id)&&overLimit(run.plan,owner,id)){
            run.plan.stop(AgentGroup.name(id)+" reached the usage stop");finishGroup(run);return;
        }
        // Persist the pending phase before any external calls. Recovery never silently replays it.
        checkpoint(run,"running");
        persist();
        run.initialDispatch = false;
        List<String> batch = new ArrayList<>(run.queue);
        Set<String> reserved=new HashSet<>(batch);
        batch.removeIf(run.plan.paused::contains);
        run.queue.removeAll(batch);
        run.heldPhase=run.plan.managed()&&!run.queue.isEmpty();
        for (String requested : batch) {
            if(run.plan.truncated)break;
            String next=requested;
            Set<String> sources = run.queueCallers.remove(next);
            JSONArray callers = new JSONArray(sources == null ? List.of("user") : sources);
            QuotaDelegation.Peer delegate=chooseHandoff(run,owner,next,false,reserved);
            if(delegate!=null){
                recordHandoff(run,owner,next,delegate.id(),"low","");
                if(AgentGroup.CODEX.equals(next))run.initialCodexInput=null;
                run.attempted.add(next);next=delegate.id();callers=array(requested);
            }
            if(overLimit(run.plan,owner,next)){run.plan.stop(AgentGroup.name(next)+" reached the usage stop");break;}
            if(run.plan.exhausted()){run.plan.stop("Call budget reached");break;}
            if(!debitScheduledCall(run,owner,next)||!run.plan.reserve())break;
            run.attempted.add(next);
            if (next.equals(AgentGroup.CODEX)) {
                startCodexForGroup(run, owner, callers);
            } else {
                JSONObject member = AgentGroup.member(owner, next);
                if (member != null) startAgent(run, owner, member, callers);
            }
            run.plan.direction.remove(next);
        }
        checkpoint(run,"running");
        updateGroupCurrent(run);
        if (!run.codexRunning && run.active.isEmpty()) {
            if (run.queue.isEmpty()&&!run.plan.advising()) finishGroup(run);
            else advanceGroup(run);
        } else { persist(); publish(); }
    }
    /** Codex can be called by a completed batch, after its project writers finish. */
    private void startCodexForGroup(GroupRun run, JSONObject session, JSONArray callers) {
        run.codexCallers = callers; run.codexSideEffectsPossible=false;
        try {
            if (active != session || !run.local.equals(threadId)) { run.failed=true; return; }
            if (roomCommand != null && roomCommand.isAlive()) throw new IOException(t("The previous command is stopping. Try sending again shortly."));
            start();
            if (account.length() == 0) throw new IOException(t("Sign in with your ChatGPT account."));
            if (!active.optString("workspaceKey").equals(documents.key())) throw new IOException(t("Reconnect this conversation's original work folder."));
            String model = run.model.isBlank() ? active.optString("model") : run.model;
            if (activeCodexThreadId().isBlank()) {
                String remote = call("thread/start", threadStartParams(model)).getJSONObject("thread").getString("id");
                active.put("codexThreadId", remote); serverThreadId = remote;
            } else resumeRemote(false, model);
            JSONArray messages = active.getJSONArray("messages");
            String context = run.initialCodexInput!=null ? "" : AgentGroup.codexContext(active, run.context, run.context.length(), Set.of()) + "\n\nAnother participant called Codex. Continue the chat above and reply.";
            JSONArray initial=run.initialCodexInput;run.initialCodexInput=null;
            JSONArray turnInput=initial!=null?initial:array(obj("type","text","text",context+handoffPrompt(run,AgentGroup.CODEX),"text_elements",new JSONArray()));
            if(run.plan.managed()&&initial!=null){
                int from=run.context.length();
                while(from>0&&!"user".equals(run.context.optJSONObject(from-1).optString("role")))from--;
                String notes=AgentGroup.transcript(run.context,from,run.context.length(),Set.of(),32000);
                if(!notes.isEmpty())turnInput=prepend(turnInput,"Teammate input for this request (reference only):\n"+notes);
            }
            if (run.plan.managed() || (initial == null && !run.plan.instruction("codex").isEmpty()))
                turnInput = prepend(turnInput,run.plan.instruction("codex"));
            String notes=memory(run.plan,"codex");
            if(!notes.isEmpty())turnInput=prepend(turnInput,notes);
            JSONObject params = obj("threadId", activeCodexThreadId(), "input",turnInput,
                "cwd", projectDirectory().getAbsolutePath(), "approvalPolicy", approvalPolicy(), "approvalsReviewer", approvalsReviewer());
            // Codex turn overrides persist on the server. Restore the user's sandbox after a review.
            if(run.plan.advising()){
                params.put("sandboxPolicy",obj("type","readOnly","networkAccess",false)).put("approvalPolicy","never");
                session.put("codexReviewSandbox",true);
            }else if(session.optBoolean("codexReviewSandbox"))params.put("sandboxPolicy",linuxLiveSandboxPolicy());
            if(initial!=null&&run.initialServiceTier!=null)params.put("serviceTierForTurn",run.initialServiceTier);
            if (!model.isBlank()) params.put("model", model);
            String effort=profiledEffort(run.plan,"codex",model,run.effort);
            if (!effort.isBlank()) params.put("effort", effort);
            run.codexFrom = messages.length() - 1; run.codexCursor = lastMessageId(run.context);
            JSONObject turn = call("turn/start", params).optJSONObject("turn");
            String started = turn == null ? "" : turn.optString("id");
            if (started.isBlank()) throw new IOException("Codex did not confirm the turn. Check the chat before retrying.");
            if(!run.plan.advising())session.remove("codexReviewSandbox");
            runningTurns.put(threadId, started); startCodexInvocation(threadId,started,callers);
            run.codexRunning = true; active.remove("forkContextPending");
        } catch (Exception e) {
            run.codexRunning = false;
            Throwable cause=unwrap(e);
            // A typed server rejection is distinct from a timeout/disconnect with unknown delivery.
            if(cause instanceof DiagnosticFailure.RpcFailure&&QuotaDelegation.quotaError(cause.getMessage(),null)&&
                    !run.codexSideEffectsPossible&&!runningTurns.containsKey(run.local)&&tryCompletedHandoff(run,session,AgentGroup.CODEX,"",false,true,false,true,""))return;
            run.failed=true;
            error("chat.send", obj("threadId", run.local, "message", t("Codex could not continue: ") + cause.getMessage()), e);
        }
    }
    private static String lastMessageId(JSONArray messages) {
        JSONObject last = messages == null || messages.length() == 0 ? null : messages.optJSONObject(messages.length() - 1);
        return last == null ? "" : last.optString("id");
    }
    private void agentRequest(String action, JSONObject args, Reply reply) throws Exception {
        if (testAgentTransport != null) testAgentTransport.handle(action, args, reply);
        else agentBridge().handle(action, args, reply);
    }
    private void stopAgent(String runId) {
        if (testAgentTransport != null) testAgentTransport.handle("agents.stop", obj("runId", runId), (r, e) -> {});
        else if (agentBridge != null) agentBridge.stop(runId);
    }
    private void startAgent(GroupRun run, JSONObject owner, JSONObject storedMember, JSONArray callers) {
        JSONObject member = effectiveMember(storedMember);
        // Enforce one writer even if a reviewer ignores its role.
        if(run.plan.advising()&&"write".equals(member.optString("mode"))){
            try{member=new JSONObject(member.toString()).put("mode","read").put("approvalMode","ask");}
            catch(JSONException e){throw new IllegalStateException(e);}
        }
        String id = member.optString("id"), mode = member.optString("mode", "chat"), key = owner.optString("workspaceKey");
        JSONObject message = obj("id", UUID.randomUUID().toString(), "role", "assistant", "agent", id, "agentName", AgentGroup.name(owner,id),
            "text", "", "status", "streaming", "createdAt", System.currentTimeMillis(), "callers", callers);
        AgentTurn turn = new AgentTurn(id, message, lastMessageId(run.context));
        run.active.put(turn.runId, turn);
        recordInvocation(owner,turn.runId,id,callers);
        try { message.put("invocationId",turn.runId); } catch (Exception ignored) {}
        try {
            if("local".equals(id)){
                if(!"chat".equals(mode))throw new IOException(t("Local models are chat-only."));
                JSONObject profile=providerSettings.profile(member.optString("model"));
                JSONObject stateless=new JSONObject(member.toString());stateless.remove("nativeSession");stateless.remove("cursorId");
                context.startForegroundService(new Intent(context, EngineService.class));
                agentRequest("agents.run",obj("runId",turn.runId,"sessionId",run.local,"memberId",id,"provider","local","mode","chat",
                    "localProfile",profile,"prompt",AgentGroup.agentPrompt(owner,stateless,run.context)+run.plan.instruction(id)
                    +"\nLocal models are for text chat only. File contents, attached images and permission to run commands are not provided."+WidgetInstructions.forEnabled(providerSettings.widgets())),
                    (result,error)->{if(error!=null)io.execute(()->agentRunEvent(obj("runId",turn.runId,"kind","error","message",unwrap(error).getMessage())));});
                return;
            }
            if (!mode.equals("chat")) {
                // An empty project key selects the app-private general workspace.
                if (terminal.busy()) throw new IOException(t("Stop the running terminal command first."));
                withWorkspace(key, () -> { documents.requireWorkspaceAvailable(); return null; });
            }
            String projectKey = mode.equals("chat") ? "" : key;
            roomLeases.put(turn.runId, obj("runId", turn.runId, "roomId", run.local, "projectKey", projectKey, "mode", mode,
                "approvalMode", member.optString("approvalMode", "ask")));
            context.startForegroundService(new Intent(context, EngineService.class));
            if (run.invitedImages == null)
                run.invitedImages = attachments.roomImages(AgentGroup.latestUserAttachments(run.context));
            agentRequest("agents.run", obj("runId", turn.runId, "sessionId", run.local, "memberId", id, "provider", member.optString("provider"),
                "model", member.optString("model"), "effort", profiledEffort(run.plan,member.optString("provider"),member.optString("model"),member.optString("effort")), "mode", mode, "projectKey", projectKey,
                "approvalMode", member.optString("approvalMode", "ask"), "nativeSession", member.optString("nativeSession"),
                "prompt", memory(run.plan,id)+AgentGroup.agentPrompt(owner, member, run.context)+WidgetInstructions.forEnabled(providerSettings.widgets())+handoffPrompt(run,id)+run.plan.instruction(id), "images", run.invitedImages), (result, error) -> {
                    if (error != null) io.execute(() -> agentRunEvent(obj("runId", turn.runId, "kind", "error", "message", unwrap(error).getMessage())));
                });
        } catch (Exception e) {
            try { owner.getJSONArray("messages").put(message); message.put("status", "error").put("error", unwrap(e).getMessage()); } catch (Exception ignored) {}
            run.failed=true;
            endAgentTurn(run, turn);
        }
    }
    private boolean appendAgentMessage(JSONObject owner, AgentTurn turn) throws Exception {
        JSONArray messages = owner.getJSONArray("messages");
        if (AgentGroup.indexOf(messages, turn.message.optString("id")) >= 0) return false;
        messages.put(turn.message); return true;
    }
    private void agentRunEvent(JSONObject data) {
        GroupRun run = group;
        AgentTurn turn = run == null ? null : run.active.get(data.optString("runId"));
        if (turn == null || run.cancelled) return;
        JSONObject owner = session(run.local), message = turn.message, member = AgentGroup.member(owner, turn.id);
        if (owner == null) { cancelGroup(run); return; }
        try {
            switch (data.optString("kind")) {
                case "session" -> { if (member != null) { member.put("nativeSession", data.optString("id")); persist(); } }
                case "status" -> {
                    if (!Set.of("waiting", "approval").contains(turn.status)) turn.setStatus("working");
                    publish();
                }
                case "delta" -> {
                    String delta = data.optString("text"); if (delta.isEmpty()) return;
                    turn.setStatus("responding"); message.put("text", message.optString("text") + delta);
                    if (appendAgentMessage(owner, turn)) { persist(); publish(); }
                    else if (run.local.equals(threadId)) event("message.delta", obj("threadId", run.local, "id", message.optString("id"), "delta", delta));
                }
                case "final" -> {
                    message.put("text", data.optString("text")).put("status", "complete"); appendAgentMessage(owner, turn);
                    if (member != null) member.put("nativeSession", data.optString("sessionId")).put("cursorId", turn.cursorId);
                    run.plan.answer(turn.id,data.optString("text"),message.optString("id"));
                    if(run.plan.settings.has("budget")&&data.optString("text").isBlank())run.failed=true;
                    endAgentTurn(run, turn);
                    if(run.pendingHandoff!=null&&run.pendingHandoff.runId().equals(turn.runId)){run.pendingHandoff=null;run.delegationUsed=true;}
                    queueFollowUps(run, owner, data.optString("text"), turn.id);
                    persist(); publish(); advanceGroup(run);
                }
                case "error" -> {
                    boolean interrupted=data.optBoolean("interrupted"),confirmed=data.optBoolean("terminationConfirmed");
                    message.put("status", interrupted ? "interrupted" : "error").put("error", data.optString("message"));
                    appendAgentMessage(owner, turn); endAgentTurn(run, turn);
                    boolean handed=tryCompletedHandoff(run,owner,turn.id,turn.runId,interrupted,
                        !interrupted&&QuotaDelegation.quotaError(data.optString("message"),null),turn.sideEffectsPossible,confirmed,message.optString("text"));
                    if(!handed)run.failed=true;
                    persist(); publish(); advanceGroup(run);
                }
                default -> {}
            }
        } catch (Exception e) { error("chat.send", obj("threadId", run.local, "message", unwrap(e).getMessage()), e); }
    }
    private void endAgentTurn(GroupRun run, AgentTurn turn) {
        turn.finishWork();
        String outcome=switch(turn.message.optString("status")){case "complete"->"completed";case "interrupted"->"interrupted";default->"failed";};
        finishInvocation(session(run.local),turn.runId,outcome,turn.workTime());
        roomLeases.remove(turn.runId); run.active.remove(turn.runId);
        if (run.writer.equals(turn.runId)) run.writer = "";
        if (roomCommand != null && turn.runId.equals(roomCommandRunId)) roomCommand.destroy();
        if (activeAgentConsent != null && activeAgentConsent.turn == turn && agentApproval != null) agentApproval.decision.complete(false);
        updateGroupCurrent(run); drainAgentConsents();
    }
    private void finishGroup(GroupRun run) {
        if (group != run) return;
        run.failed|=run.plan.rejected;
        String outcome=run.failed?"failed":run.plan.truncated?"limited":"completed";
        checkpoint(run,outcome);endCard(run,outcome);
        taskNotification(run.failed?"failed":"completed",run.failed?t("Team run incomplete"):run.plan.truncated?run.plan.reason:t("Team finished"),
            run.failed||run.plan.truncated?t("Check the chat before continuing."):t("Your team's replies are ready."),run.local,"");
        group = null; drainAgentConsents();
        if(run.failed)armedChatQueues.remove(run.local);
        syncCurrentTurn(); persist(); publish(); stopServiceIfIdle();
        if(armedChatQueues.contains(run.local))io.execute(()->drainQueuedChat(run.local));
    }
    /** User intervention revokes every live lease and all queued/chained turns. */
    private void cancelGroup(GroupRun run) {
        cancelGroup(run, true);
    }
    private void cancelGroup(GroupRun run, boolean interruptCodex) {
        checkpoint(run,"stopped");endCard(run,"stopped");
        run.cancelled = true; run.pendingHandoff=null; run.queue.clear(); run.queueCallers.clear(); armedChatQueues.remove(run.local);
        if (interruptCodex && run.codexRunning) {
            String running = runningTurns.getOrDefault(run.local, "");
            JSONObject owner = session(run.local);
            if (!running.isBlank() && owner != null) try { call("turn/interrupt", obj("threadId", owner.optString("codexThreadId"), "turnId", running)); }
            catch (Exception e) { error("chat.send", obj("threadId", run.local, "message", unwrap(e).getMessage()), e); }
        }
        for (AgentTurn turn : new ArrayList<>(run.active.values())) {
            stopAgent(turn.runId);
            try { turn.message.put("status", "interrupted"); } catch (Exception ignored) {}
            endAgentTurn(run, turn);
        }
        if (group == run) group = null;
        drainAgentConsents(); syncCurrentTurn(); persist(); publish();
    }
    private boolean validConsent(AgentConsent request) {
        JSONObject lease = roomLeases.get(request.turn.runId);
        return group == request.group && !request.group.cancelled && request.group.active.get(request.turn.runId) == request.turn
            && lease != null && "write".equals(lease.optString("mode")) && !"read-only".equals(permissionMode);
    }
    private boolean projectHasCodexTurn(String key) {
        for (String local : runningTurns.keySet()) {
            JSONObject owner = session(local);
            if (owner != null && key.equals(owner.optString("workspaceKey"))) return true;
        }
        return false;
    }
    private boolean canWrite(AgentConsent request) {
        JSONObject lease = roomLeases.get(request.turn.runId);
        return lease != null && !projectHasCodexTurn(lease.optString("projectKey"))
            && (request.group.writer.isBlank() || request.group.writer.equals(request.turn.runId))
            && (roomCommand == null || !roomCommand.isAlive());
    }
    /** Approval and the project write slot are independent gates. */
    private void agentApprove(JSONObject p, Reply reply) {
        GroupRun run = group; AgentTurn turn = run == null ? null : run.active.get(p.optString("runId"));
        if (turn == null || !turn.id.equals(p.optString("memberId")) || !run.local.equals(p.optString("sessionId"))) {
            reply.complete(obj("allow", false), null); return;
        }
        AgentConsent request = new AgentConsent(run, turn, p, reply);
        if (!validConsent(request) || agentConsents.size() >= 32) { reply.complete(obj("allow", false), null); return; }
        agentConsents.add(request); turn.setStatus("waiting"); drainAgentConsents(); publish();
    }
    private void grantConsent(AgentConsent request, boolean allowed) {
        boolean grant = allowed && validConsent(request) && canWrite(request);
        if (grant) {
            request.group.writer = request.turn.runId; request.turn.setStatus("working"); request.turn.sideEffectsPossible=true;
            JSONObject lease = roomLeases.get(request.turn.runId);
            // A single grant is bound to this exact tool and arguments, never a reusable bypass.
            try { lease.put("grant", obj("name", request.params.optString("title"), "detail", request.params.optString("detail"))); } catch (Exception ignored) {}
        } else request.turn.setStatus("responding");
        request.reply.complete(obj("allow", grant), null);
    }
    private void drainAgentConsents() {
        if (pendingApproval != null && !pendingApproval.decision.isDone()) return;
        Iterator<AgentConsent> it = agentConsents.iterator();
        while (it.hasNext()) {
            AgentConsent request = it.next();
            if (!validConsent(request)) { it.remove(); request.reply.complete(obj("allow", false), null); continue; }
            if (!canWrite(request)) continue;
            it.remove();
            JSONObject lease = roomLeases.get(request.turn.runId);
            String policy = lease.optString("approvalMode", "ask");
            if ("allow-all".equals(policy) || ("auto-review".equals(policy) && "claude".equals(request.turn.id))) {
                grantConsent(request, true); continue;
            }
            String detail = request.params.optString("detail");
            Approval approval = new Approval(AgentGroup.name(request.turn.id) + " · " + request.params.optString("title"),
                detail.length() > 12000 ? detail.substring(0, 12000) + "\n…" : detail);
            pendingApproval = approval; agentApproval = approval; activeAgentConsent = request; request.turn.setStatus("approval");
            try { JSONObject owner = session(request.group.local); if (owner != null) owner.put("approvalPending", true); } catch (Exception ignored) {}
            ScheduledFuture<?> timeout = approvalTimer.schedule(() -> approval.decision.complete(false), 3, TimeUnit.MINUTES);
            approval.decision.whenCompleteAsync((approved, error) -> {
                timeout.cancel(false);
                if (pendingApproval == approval) pendingApproval = null;
                if (agentApproval == approval) { agentApproval = null; activeAgentConsent = null; }
                try { JSONObject owner = session(request.group.local); if (owner != null) owner.put("approvalPending", false); } catch (Exception ignored) {}
                grantConsent(request, error == null && Boolean.TRUE.equals(approved));
                drainAgentConsents(); persist(); publish();
            }, io);
            Ui current = ui;
            taskNotification("approval", t("Approval required"), approval.title, request.group.local, approval.id);
            if (current != null) current.approval(approval);
            for (Ui observer : observers) if (observer != current) observer.approval(approval);
            if (current == null && observers.isEmpty()) approval.decision.complete(false);
            persist(); publish(); return;
        }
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
        File helper = new File(context.getFilesDir(), "terminal_io.py");
        try (InputStream in = context.getAssets().open("rooms/terminal_io.py")) {
            Files.copy(in, helper.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        devTools.attachTerminal(builder, helper);
        context.startForegroundService(new Intent(context, EngineService.class));
        try { return terminal.start(builder); }
        catch (Exception error) { stopServiceIfIdle(); throw error; }
    }
    private void stopTerminalProcess() {
        try { terminal.stop(null); } catch (IOException ignored) {}
    }
}
