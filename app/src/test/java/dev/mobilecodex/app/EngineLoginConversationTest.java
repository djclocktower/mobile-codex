package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class EngineLoginConversationTest {
    private Context context;
    private Engine engine;
    private File home, sessionsFile;
    private AccountProfiles profiles;
    private byte[] originalAuth;
    private String originalKey;
    private boolean failLogin, failStartup, failResume, portTaken;
    private final List<String> loginTypes = new ArrayList<>();
    private final List<String> threadCalls = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final JSONObject oldAccount = obj("type", "chatgpt", "email", "old@example.test");
    private final JSONObject newAccount = obj("type", "chatgpt", "email", "new@example.test");

    @Before public void before() throws Exception {
        context = RuntimeEnvironment.getApplication();
        home = new File(context.getFilesDir(), ".codex");
        sessionsFile = new File(context.getFilesDir(), "sessions.json");
        remove(home); remove(new File(context.getFilesDir(), "account-profiles"));
        Files.deleteIfExists(sessionsFile.toPath());
        context.getSharedPreferences("projects", 0).edit().clear().commit();
        context.getSharedPreferences("workspace", 0).edit().clear().commit();
        home.mkdirs();
        dev.mobilecodex.app.core.Utf8Files.write(new File(home, "auth.json").toPath(), obj("tokens", obj("access_token", "old-test-secret")).toString());
        originalAuth = Files.readAllBytes(new File(home, "auth.json").toPath());
        profiles = new AccountProfiles(home, context.getFilesDir());
        originalKey = profiles.saveCurrent(oldAccount).getString("key");
    }
    @After public void after() {
        if (engine != null) engine.io.shutdownNow();
        remove(home); remove(new File(context.getFilesDir(), "account-profiles")); remove(sessionsFile);
    }
    private static void remove(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) remove(child);
        file.delete();
    }
    private void create(boolean selected) throws Exception {
        if (selected) dev.mobilecodex.app.core.Utf8Files.write(sessionsFile.toPath(), array(
            obj("id", "local-saved", "sessionVersion", 2, "codexThreadId", "remote-saved", "title", "Saved",
                "workspace", "", "workspaceKey", "", "imageHistoryVersion", 1, "phoneToolsVersion", 1,
                "messages", array(obj("id", "message-saved", "role", "user", "text", "Keep this conversation"))),
            obj("id", "pending-delete", "deletionPending", true)).toString());
        engine = new Engine(context);
        engine.setTestAccountValidation(true);
        engine.setTestTransport((method, args) -> {
            File currentHome = engine.processHomeForTest();
            File auth = new File(currentHome, "auth.json");
            boolean pending = !home.equals(currentHome);
            if (method.startsWith("thread/")) {
                assertFalse("authentication HOME must never access conversations", pending);
                threadCalls.add(method);
                if (method.equals("thread/resume")) {
                    assertEquals("remote-saved", args.getString("threadId"));
                    if (failResume) throw new IOException("rollout not found");
                }
                return obj();
            }
            if (method.equals("account/read")) {
                if (pending && failStartup) throw new IOException("startup unavailable");
                return obj("account", !auth.isFile() ? JSONObject.NULL : dev.mobilecodex.app.core.Utf8Files.read(auth.toPath()).contains("new-test-secret") ? newAccount : oldAccount);
            }
            if (method.equals("account/rateLimits/read")) return obj();
            if (method.equals("model/list")) return obj("data", new JSONArray());
            if (method.equals("account/login/start")) {
                assertTrue("login must start before any thread operation", threadCalls.isEmpty());
                loginTypes.add(args.getString("type"));
                if (failLogin || portTaken && args.getString("type").equals("chatgpt")) throw new IOException("device login unavailable");
                return portTaken ? obj("loginId", "login-test", "userCode", "ABCD-1234", "verificationUrl", "https://auth.openai.com/codex/device")
                    : obj("loginId", "login-test", "authUrl", "https://auth.openai.com/oauth/authorize?state=s&redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fauth%2Fcallback");
            }
            if (method.equals("account/login/cancel")) return obj();
            throw new AssertionError(method);
        });
        engine.attach(new Engine.Ui() {
            @Override public void event(String name, JSONObject data) {
                if (name.equals("error")) errors.add(data.optString("message"));
            }
        });
        if (selected) open("local-saved");
        else handle("state", obj());
    }
    private JSONObject open(String id) throws Exception { handle("chat.open", obj("id", id)); return handle("state", obj()); }
    private JSONObject handle(String action, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.handle(action, args, (value, error) -> {
            if (error == null) result.complete(value); else result.completeExceptionally(error);
        });
        return result.get(5, TimeUnit.SECONDS);
    }
    private void completed(boolean success) throws Exception { completed(obj("success", success)); }
    private void completed(JSONObject params) throws Exception {
        CompletableFuture<Void> result = new CompletableFuture<>();
        engine.io.execute(() -> {
            try {
                Method method = Engine.class.getDeclaredMethod("onNotification", String.class, JSONObject.class);
                method.setAccessible(true); method.invoke(engine, "account/login/completed", params);
                result.complete(null);
            } catch (Throwable error) { result.completeExceptionally(error); }
        });
        result.get(5, TimeUnit.SECONDS);
    }
    private JSONObject codex(String state) throws Exception {
        JSONObject codex = null;
        for (int i = 0; i < 100; i++) {
            codex = handle("state", obj()).getJSONObject("agents").getJSONObject("codex");
            if (codex.getString("state").equals(state)) return codex;
            Thread.sleep(20);
        }
        throw new AssertionError("expected " + state + ": " + codex);
    }
    @Test public void connectSignsInThroughTheBrowserAndCancelRestoresTheAccount() throws Exception {
        create(false); engine.restoreAccount(); assertEquals("old@example.test", codex("connected").getString("account"));
        handle("connect.start", obj("agent", "codex", "add", true));
        JSONObject waiting = codex("connecting");
        for (int i = 0; i < 100 && !waiting.getString("step").equals("waiting"); i++) { Thread.sleep(20); waiting = codex("connecting"); }
        assertEquals("waiting", waiting.getString("step")); assertTrue(waiting.getString("url").startsWith("https://auth.openai.com/oauth/"));
        assertEquals(List.of("chatgpt"), loginTypes);
        assertTrue("the app must survive while the user is in the browser", engine.hasForegroundWork());
        handle("connect.cancel", obj("agent", "codex"));
        assertEquals("old@example.test", codex("connected").getString("account"));
        assertArrayEquals(originalAuth, Files.readAllBytes(new File(home, "auth.json").toPath()));
    }
    @Test public void aTakenPortFallsBackToACode() throws Exception {
        portTaken = true;
        create(false); handle("connect.start", obj("agent", "codex", "add", true));
        JSONObject waiting = codex("connecting");
        for (int i = 0; i < 100 && !waiting.getString("detail").contains("ABCD-1234"); i++) { Thread.sleep(20); waiting = codex("connecting"); }
        assertTrue(waiting.getString("detail"), waiting.getString("detail").contains("ABCD-1234"));
        assertEquals(List.of("chatgpt", "chatgptDeviceCode"), loginTypes);
    }
    private void assertConversationPreserved() throws Exception {
        JSONObject state = handle("state", obj());
        assertEquals("local-saved", state.getString("threadId"));
        assertEquals("Keep this conversation", state.getJSONObject("thread").getJSONArray("messages").getJSONObject(0).getString("text"));
        JSONObject stored = new JSONArray(dev.mobilecodex.app.core.Utf8Files.read(sessionsFile.toPath())).getJSONObject(0);
        assertEquals("remote-saved", stored.getString("codexThreadId"));
    }
    private void assertOriginalAccount() throws Exception {
        assertEquals(home, engine.processHomeForTest());
        assertEquals(originalKey, profiles.activeKey());
        assertArrayEquals(originalAuth, Files.readAllBytes(new File(home, "auth.json").toPath()));
        assertFalse(profiles.hasPendingAddLogin());
        assertConversationPreserved();
    }
    @Test public void addingFromSelectedChatDefersAllThreadWorkUntilCancellationReturnsHome() throws Exception {
        create(true);
        assertEquals("login-test", handle("auth.add", obj()).getString("loginId"));
        File pending = engine.processHomeForTest(); assertNotEquals(home, pending);
        assertTrue(threadCalls.isEmpty()); assertConversationPreserved();
        // Even a manual start while the login is open must not resume in its HOME.
        handle("runtime.start", obj()); assertTrue(threadCalls.isEmpty());
        handle("auth.cancel", obj());
        assertOriginalAccount(); assertFalse(pending.exists());
        assertEquals(List.of("thread/delete", "thread/resume"), threadCalls);
    }
    @Test public void addingFromNewChatStillStartsDeviceLogin() throws Exception {
        create(false); assertEquals("login-test", handle("auth.add", obj()).getString("loginId"));
        assertTrue(threadCalls.isEmpty());
        handle("auth.cancel", obj()); assertEquals(home, engine.processHomeForTest());
    }
    @Test public void accountAddWithNoActiveLoginStartsNormallyAndLeavesOtherProfilesUntouched() throws Exception {
        File auth = new File(home, "auth.json");
        dev.mobilecodex.app.core.Utf8Files.write(auth.toPath(), obj("tokens", obj("access_token", "other-test-secret")).toString());
        String otherKey = profiles.saveCurrentSnapshot(obj("type", "chatgpt", "email", "other@example.test")).getString("key");
        File otherAuth = new File(context.getFilesDir(), "account-profiles/profiles/" + otherKey + "/auth.json");
        byte[] otherBytes = Files.readAllBytes(otherAuth.toPath());
        profiles.removeActiveProfile();
        Files.delete(auth.toPath());

        create(false);
        assertEquals("login-test", handle("auth.add", obj()).getString("loginId"));
        assertEquals(home, engine.processHomeForTest());
        assertFalse(profiles.hasPendingAddLogin());
        handle("auth.cancel", obj());
        assertEquals("login-test", handle("auth.add", obj()).getString("loginId"));
        dev.mobilecodex.app.core.Utf8Files.write(auth.toPath(), obj("tokens", obj("access_token", "new-test-secret")).toString());
        completed(true);
        assertTrue(errors.toString(), errors.isEmpty());
        assertNotEquals(otherKey, profiles.activeKey());
        assertArrayEquals(otherBytes, Files.readAllBytes(otherAuth.toPath()));
    }

    @Test public void addingAnotherAccountCanBeCancelledAndRetriedWithoutChangingTheOriginal() throws Exception {
        create(false);
        assertEquals("login-test", handle("auth.add", obj()).getString("loginId"));
        File first = engine.processHomeForTest();
        assertNotEquals(home, first);
        handle("auth.cancel", obj());
        assertEquals("login-test", handle("auth.add", obj()).getString("loginId"));
        File second = engine.processHomeForTest();
        assertNotEquals(home, second);
        assertNotEquals(first, second);
        assertFalse(first.exists());
        handle("auth.cancel", obj());
        assertFalse(second.exists());
        assertEquals(originalKey, profiles.activeKey());
        assertArrayEquals(originalAuth, Files.readAllBytes(new File(home, "auth.json").toPath()));
    }

    @Test public void accountAddRecoversMissingLiveAuthBeforeRequestingTheDeviceCode() throws Exception {
        assertMissingLiveLoginIsolated("auth.add");
    }
    @Test public void markedReloginWithMissingLiveAuthStillUsesAnIsolatedHome() throws Exception {
        profiles.markNeedsLogin(originalKey);
        assertMissingLiveLoginIsolated("auth.login");
    }
    private void assertMissingLiveLoginIsolated(String action) throws Exception {
        create(true);
        Files.delete(new File(home, "auth.json").toPath());
        assertEquals("login-test", handle(action, obj()).getString("loginId"));
        File pending = engine.processHomeForTest();
        assertNotEquals(home, pending);
        assertFalse(new File(pending, "auth.json").exists());
        assertArrayEquals(originalAuth, Files.readAllBytes(new File(home, "auth.json").toPath()));
        handle("auth.cancel", obj());
        assertOriginalAccount();
        assertFalse(pending.exists());
    }
    @Test public void revokedAccountReloginAlsoSkipsConversationRestore() throws Exception {
        profiles.markNeedsLogin(originalKey); create(true);
        assertEquals("login-test", handle("auth.login", obj()).getString("loginId"));
        assertNotEquals(home, engine.processHomeForTest()); assertTrue(threadCalls.isEmpty());
        handle("auth.cancel", obj()); assertOriginalAccount();
    }
    @Test public void ordinaryLoginWithSelectedChatDoesNotResumeBeforeDeviceCode() throws Exception {
        create(true); assertEquals("login-test", handle("auth.login", obj()).getString("loginId"));
        assertEquals(home, engine.processHomeForTest()); assertTrue(threadCalls.isEmpty());
        handle("auth.cancel", obj()); assertConversationPreserved();
    }
    @Test public void startRequestFailureRollsBackTheIsolatedHome() throws Exception {
        create(true); failLogin = true;
        try { handle("auth.add", obj()); fail("failure must reach the caller"); }
        catch (ExecutionException expected) { assertEquals("device login unavailable", expected.getCause().getMessage()); }
        assertOriginalAccount(); assertEquals(List.of("thread/delete", "thread/resume"), threadCalls);
    }
    @Test public void isolatedEngineStartupFailureAlsoRollsBack() throws Exception {
        create(true); failStartup = true;
        try { handle("auth.add", obj()); fail("startup failure must reach the caller"); }
        catch (ExecutionException expected) { assertEquals("startup unavailable", expected.getCause().getMessage()); }
        assertOriginalAccount();
    }
    @Test public void theLateEndOfACancelledSignInDoesNotEndTheNextOne() throws Exception {
        create(true); handle("auth.add", obj());
        completed(obj("success", false, "loginId", "login-before"));
        assertTrue(profiles.hasPendingAddLogin()); assertTrue(errors.isEmpty());
        completed(obj("success", false, "loginId", "login-test"));
        assertOriginalAccount(); assertEquals(1, errors.size());
    }
    @Test public void unsuccessfulCompletionRestoresOldHomeAndConversation() throws Exception {
        create(true); handle("auth.add", obj()); completed(false);
        assertOriginalAccount(); assertFalse(errors.isEmpty());
    }
    @Test public void failedPromotionRestoresTheOldAccount() throws Exception {
        create(true); handle("auth.add", obj());
        completed(true); // The synthetic server supplies no new credential file.
        assertOriginalAccount();
    }
    @Test public void successfulLoginPromotesAuthBeforeResumingExactlyOnce() throws Exception {
        assertSuccessfulLogin(false);
        assertEquals(List.of("thread/delete", "thread/resume"), threadCalls);
    }
    @Test public void missingRolloutAfterPromotionDoesNotInvalidateSuccessfulAuthentication() throws Exception {
        assertSuccessfulLogin(true);
    }
    private void assertSuccessfulLogin(boolean missingRollout) throws Exception {
        create(true); handle("auth.add", obj());
        File pending = engine.processHomeForTest();
        dev.mobilecodex.app.core.Utf8Files.write(new File(pending, "auth.json").toPath(), obj("tokens", obj("access_token", "new-test-secret")).toString());
        failResume = missingRollout; completed(true);
        assertEquals(home, engine.processHomeForTest()); assertFalse(pending.exists());
        assertTrue(dev.mobilecodex.app.core.Utf8Files.read(new File(home, "auth.json").toPath()).contains("new-test-secret"));
        assertNotEquals(originalKey, profiles.activeKey()); assertFalse(profiles.hasPendingAddLogin());
        assertEquals("new@example.test", handle("state", obj()).getJSONObject("account").getString("email"));
        assertEquals(missingRollout ? List.of("rollout not found") : List.of(), errors); assertConversationPreserved();
    }
    @Test public void normalEngineStartStillRestoresSavedChatAndRetriesTombstones() throws Exception {
        create(true); handle("runtime.start", obj());
        assertEquals(List.of("thread/delete", "thread/resume"), threadCalls);
        assertConversationPreserved();
    }
}
