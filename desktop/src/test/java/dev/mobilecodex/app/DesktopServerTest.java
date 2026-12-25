package dev.mobilecodex.app;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DesktopServerTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private DesktopApp app;
    private DesktopServer server;
    private String cookie, token;

    @Before public void start() throws Exception {
        app = new DesktopApp(new DesktopContext(temporary.newFolder("data")), "test");
        server = new DesktopServer(app, 0);
        server.start();
        cookie = signIn(server.entry());
    }
    @After public void stop() { server.stop(); app.shutdown(); }

    private HttpURLConnection open(String method, String path, String session) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(server.origin() + path).toURL().openConnection(java.net.Proxy.NO_PROXY);
        connection.setRequestMethod(method);
        if (session != null) connection.setRequestProperty("Cookie", session);
        return connection;
    }
    private String signIn(String address) throws Exception {
        HttpURLConnection entry = open("GET", address.substring(server.origin().length()), null);
        assertEquals(200, entry.getResponseCode());
        String page = body(entry); assertTrue(page.contains("location.replace('/index.html')"));
        java.util.regex.Matcher kept = java.util.regex.Pattern.compile("'ensemble-page', '([0-9a-f]{64})'").matcher(page); assertTrue(kept.find()); token = kept.group(1);
        String issued = entry.getHeaderField("Set-Cookie");
        assertTrue(issued.contains("HttpOnly") && issued.contains("SameSite=Strict"));
        return issued.substring(0, issued.indexOf(';'));
    }
    private static String body(HttpURLConnection connection) throws Exception {
        return new String(connection.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test public void pageIsServedOnlyToTheSignedInBrowser() throws Exception {
        assertEquals(403, open("GET", "/index.html", null).getResponseCode());
        assertEquals(403, open("GET", "/index.html", "mobile_codex_session=" + "0".repeat(64)).getResponseCode());
        for (String wrong : new String[] {"/?key=", "/?code=", "/link?key="}) assertEquals(wrong, 403, open("GET", wrong + "0".repeat(64), null).getResponseCode());
        HttpURLConnection page = open("GET", "/index.html", cookie);
        assertEquals(200, page.getResponseCode());
        String html = body(page);
        assertTrue(html.contains("connect-src 'self'"));
        assertFalse(html.contains("connect-src 'none'"));
        // The bridge must be defined before the app's own scripts run.
        assertTrue(html.contains("<title>Ensemble</title>"));
        assertTrue(html.indexOf("desktop/shim.js") > 0 && html.indexOf("desktop/shim.js") < html.indexOf("app/main.js"));
    }

    @Test public void aLinkForTheBrowserWorksOnceAndGivesNothingElseAway() throws Exception {
        String link = body(open("GET", server.entry().substring(server.origin().length()).replace("/?", "/link?"), null)), path = link.substring(server.origin().length());
        assertTrue(path, path.startsWith("/?code=")); assertNotEquals(link, server.link());
        String signed = signIn(link); assertEquals(200, open("GET", "/index.html", signed).getResponseCode());
        assertEquals("used", 403, open("GET", path, null).getResponseCode());
        String code = path.substring(path.indexOf('=') + 1); assertFalse("the link is not the cookie", signed.contains(code) || server.entry().contains(code) || server.entry().contains(signed.substring(signed.indexOf('=') + 1)));
        assertEquals(403, open("GET", "/link?key=" + code, null).getResponseCode()); assertEquals("a signed-in page cannot make links", 403, open("GET", "/link?key=" + signed.substring(signed.indexOf('=') + 1), null).getResponseCode());
    }

    @Test public void foreignHostAndCrossSiteWritesAreRefused() throws Exception {
        // Raw socket: HttpURLConnection will not send a forged Host header.
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", server.port())) {
            socket.getOutputStream().write(("GET /index.html HTTP/1.1\r\nHost: attacker.example\r\nCookie: " + cookie + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            String status = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(status, status.contains(" 403 "));
        }
        String page = "/bridge?page=test-page-0001";
        HttpURLConnection plain = open("POST", page, cookie);
        plain.setDoOutput(true); plain.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
        assertEquals("a form post carries no bridge header", 403, plain.getResponseCode());
        // Raw socket again: HttpURLConnection drops a caller-supplied Origin header.
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", server.port())) {
            socket.getOutputStream().write(("POST " + page + " HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nCookie: " + cookie
                + "\r\nX-Mobile-Codex: " + token + "\r\nOrigin: https://attacker.example\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}").getBytes(StandardCharsets.US_ASCII));
            String status = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(status, status.contains(" 403 "));
        }
    }

    @Test public void theCookieAloneDrivesNothing() throws Exception {
        String value = cookie.substring(cookie.indexOf('=') + 1); assertFalse(token.equals(value) || server.entry().contains(token));
        for (String path : new String[] {"/bridge", "/upload"}) for (String wrong : new String[] {"1", value, "", token.substring(1)}) {
            HttpURLConnection request = open("POST", path + "?page=test-page-0003&name=x", cookie); request.setRequestProperty("X-Mobile-Codex", wrong); request.setDoOutput(true); request.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
            assertEquals(path + " " + wrong, 403, request.getResponseCode());
        }
        for (String wrong : new String[] {"", "&token=", "&token=1", "&token=" + value}) assertEquals(wrong, 403, open("GET", "/events?page=test-page-0003" + wrong, cookie).getResponseCode());
        // Nothing the cookie does open tells the token.
        for (String path : new String[] {"/index.html", "/desktop/shim.js"}) assertFalse(path, body(open("GET", path, cookie)).contains(token));
        assertEquals("nor does the token work without the cookie", 403, open("GET", "/events?page=test-page-0003&token=" + token, null).getResponseCode());
    }

    @Test public void assetsAreLimitedToThePackagedUi() throws Exception {
        assertEquals(200, open("GET", "/app/main.js", cookie).getResponseCode());
        assertEquals("image/svg+xml", open("GET", "/icon.svg", cookie).getContentType());
        assertEquals("font/woff2", open("GET", "/fonts/jetbrains-mono.woff2", cookie).getContentType());
        assertEquals(200, open("GET", "/desktop/shim.js", cookie).getResponseCode());
        assertEquals(404, open("GET", "/..%2Fpro-consult-mcp.py", cookie).getResponseCode());
        assertEquals(404, open("GET", "/../rooms/service.cjs", cookie).getResponseCode());
        assertEquals(404, open("GET", "/download/not-a-ticket", cookie).getResponseCode());
        assertEquals(404, open("GET", "/images/" + "a".repeat(64), cookie).getResponseCode());
    }

    @Test public void bridgeAnswersThePageThatAsked() throws Exception {
        String page = "test-page-0002";
        HttpURLConnection events = open("GET", "/events?page=" + page + "&token=" + token, cookie);
        events.setReadTimeout(15_000);
        BufferedReader stream = new BufferedReader(new InputStreamReader(events.getInputStream(), StandardCharsets.UTF_8));
        HttpURLConnection request = open("POST", "/bridge?page=" + page, cookie);
        request.setRequestProperty("X-Mobile-Codex", token); request.setDoOutput(true);
        request.getOutputStream().write(new JSONObject().put("id", "7").put("action", "state").toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(204, request.getResponseCode());
        JSONObject response = null;
        for (String line; response == null && (line = stream.readLine()) != null;) {
            if (!line.startsWith("data: ")) continue;
            JSONObject event = new JSONObject(line.substring(6));
            if (event.getString("name").equals("response")) response = event.getJSONObject("data");
        }
        assertNotNull(response);
        assertEquals("7", response.getString("id"));
        JSONObject state = response.getJSONObject("result");
        assertEquals("signed_out", state.getString("authState"));
        assertTrue(state.getJSONObject("linux").getBoolean("native"));
        assertTrue(state.getJSONObject("workspace").getBoolean("available"));
        events.disconnect();
    }
}
