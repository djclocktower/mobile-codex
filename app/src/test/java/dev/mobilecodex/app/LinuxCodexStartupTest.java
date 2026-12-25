package dev.mobilecodex.app;

import android.app.Application;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowBuild;
import static dev.mobilecodex.app.core.Json.obj;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class, shadows = LinuxCodexStartupTest.HostSymlinks.class)
public class LinuxCodexStartupTest {
    private Application app;
    private Engine engine;
    private LinuxCodexRuntime linuxCodex;
    private Path nativeDir;

    @Implements(Os.class)
    public static class HostSymlinks {
        @Implementation protected static String readlink(String path) throws ErrnoException {
            try { return Files.readSymbolicLink(java.nio.file.Paths.get(path)).toString(); }
            catch (IOException error) { throw new ErrnoException("readlink", OsConstants.ENOENT, error); }
        }
    }

    @Before public void setUp() throws Exception {
        ShadowBuild.setSupportedAbis(new String[]{"arm64-v8a"});
        app = RuntimeEnvironment.getApplication();
        nativeDir = Files.createDirectory(app.getCacheDir().toPath().resolve("codex-startup-test"));
        app.getApplicationInfo().nativeLibraryDir = nativeDir.toString();
        executable("libcodex.so", """
            printf 'bundled\n' >> "$0.launches"
            while IFS= read -r line; do
              case "$line" in *'"id":'*) ;; *) continue ;; esac
              id=${line#*'"id":'}
              id=${id%%[!0-9]*}
              case "$line" in
                *'"account'*'read"'*) result='{"account":{"type":"chatgpt","email":"fixture@example.test"}}' ;;
                *) result='{}' ;;
              esac
              printf '{"id":%s,"result":%s}\n' "$id" "$result"
            done
            """);
        executable("libproot.so", """
            printf 'linux\n' >> "$0.launches"
            exit 29
            """);
        Files.createFile(nativeDir.resolve("libproot_loader.so"));
        Path aliases = Files.createDirectory(app.getFilesDir().toPath().resolve("runtime-bin"));
        Files.createSymbolicLink(aliases.resolve("codex"), nativeDir.resolve("libcodex.so"));
        Files.createSymbolicLink(aliases.resolve("codex-code-mode-host"), nativeDir.resolve("libcodexmodehostx.so"));
        Path auth = Files.createDirectory(app.getFilesDir().toPath().resolve(".codex")).resolve("auth.json");
        Files.write(auth, obj("tokens", obj("access_token", "synthetic-test-token")).toString().getBytes(StandardCharsets.UTF_8));
        engine = new Engine(app);
        linuxCodex = (LinuxCodexRuntime) field(Engine.class, "linuxCodex").get(engine);
        // Treat bundled developer tools as already unpacked, and keep the unrelated
        // update downloader idle. Startup still performs real selection, spawn and RPC.
        Object devTools = field(Engine.class, "devTools").get(engine);
        field(DevTools.class, "prepared").setBoolean(devTools, true);
        field(LinuxCodexRuntime.class, "checking").setBoolean(linuxCodex, true);
    }

    @After public void tearDown() throws Exception {
        if (engine == null) return;
        try { call("runtime.stop", obj()); }
        finally {
            engine.io.shutdownNow();
            ((ScheduledExecutorService) field(Engine.class, "timer").get(engine)).shutdownNow();
            ((LinuxRuntime) field(Engine.class, "linux").get(engine)).close();
        }
    }

    @Test public void aLinuxCodexThatCannotStartGivesWayToTheBundledOne() throws Exception {
        installLinuxFixture();
        call("linux.enable", obj("enabled", true));
        call("rpc", obj("method", "skills/list"));
        assertEquals(List.of("linux"), launches("libproot.so"));
        assertEquals(List.of("bundled"), launches("libcodex.so"));
        assertNull(linuxCodex.selected());
    }

    @Test public void aRejectedLinuxCodexIsNotTriedAgain() throws Exception {
        Path release = installLinuxFixture();
        call("linux.enable", obj("enabled", true));
        linuxCodex.reject(release.toFile());
        call("rpc", obj("method", "skills/list"));
        assertTrue(launches("libproot.so").isEmpty());
        assertEquals(List.of("bundled"), launches("libcodex.so"));
    }

    private Path installLinuxFixture() throws Exception {
        Path marker = app.getFilesDir().toPath().resolve("linux/rootfs/.mobile-codex-ready");
        Files.createDirectories(marker.getParent());
        try (InputStream input = app.getAssets().open("linux/manifest.json")) {
            String id = new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getString("id");
            Files.write(marker, id.getBytes(StandardCharsets.UTF_8));
        }
        Path release = app.getFilesDir().toPath().resolve("codex-linux-releases/0.174.0");
        Path binary = release.resolve("package/vendor/aarch64-unknown-linux-musl/bin/codex");
        Files.createDirectories(binary.getParent());
        Files.createFile(binary);
        Files.write(release.getParent().resolve("current"), "0.174.0".getBytes(StandardCharsets.UTF_8));
        return release;
    }

    private void executable(String name, String body) throws Exception {
        Path file = nativeDir.resolve(name);
        Files.write(file, ("#!/bin/sh\n" + body).getBytes(StandardCharsets.UTF_8));
        assertTrue(file.toFile().setExecutable(true));
    }

    private List<String> launches(String name) throws Exception {
        Path file = nativeDir.resolve(name + ".launches");
        return Files.exists(file) ? Files.readAllLines(file) : List.of();
    }

    private JSONObject call(String action, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        engine.handle(action, args, (value, error) -> {
            if (error == null) result.complete(value); else result.completeExceptionally(error);
        });
        return result.get(10, TimeUnit.SECONDS);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
