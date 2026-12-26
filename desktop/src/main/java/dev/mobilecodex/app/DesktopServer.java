package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Json.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serves the packaged UI to this computer only. The page talks to the engine over two
 * requests: {@code POST /bridge} carries one message in, {@code GET /events} streams events out.
 * Every request must present the per-launch session secret, and what drives the engine also the
 * page's token, so other local programs and web pages cannot.
 */
final class DesktopServer implements DesktopApp.Pages {
    private static final String COOKIE = "mobile_codex_session";
    private static final long UPLOAD_LIMIT = 512L * 1024 * 1024;
    /** Bytes; a bridge message is at most 2 Mi UTF-16 units. */
    private static final int BRIDGE_LIMIT = 8 * 1024 * 1024;
    private static final int QUEUE_LIMIT = 50_000;
    /** A reloading page reconnects within this window and keeps its queued events. */
    private static final long PAGE_LINGER_MS = 30_000;
    private static final String CLOSE = new String("close");
    /** Long enough for a browser that starts cold. */
    private static final long LINK_MS = 120_000;

    /** The page keeps its token where only pages of this very address can read it, so other windows and a reload find it too. */
    private static final String SIGNED_IN = "<!doctype html><meta charset=\"utf-8\"><meta name=\"color-scheme\" content=\"light dark\"><title>Ensemble</title><script>localStorage.setItem('ensemble-page', '%s'); location.replace('/index.html');</script>";

    private static final class Page {
        final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
        volatile Thread stream;
        volatile long detached = System.currentTimeMillis();
    }

    private final DesktopApp app;
    private final HttpServer server;
    /**
     * What the browser presents by itself, what the page adds to everything it does, and what this user's own programs
     * present to get a browser in. Browsers send a cookie to every port of this computer, so it proves nothing alone.
     */
    private final String secret = random(), token = random(), key = random();
    private final Map<String, Long> links = new ConcurrentHashMap<>();
    private final Map<String, Page> pages = new ConcurrentHashMap<>();
    private final AtomicInteger streams = new AtomicInteger();
    private volatile long lastStreamClosed = System.currentTimeMillis();
    private volatile boolean everConnected;
    private final String index;

    DesktopServer(DesktopApp app, int port) throws IOException {
        this.app = app;
        index = page();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 64);
        server.setExecutor(Executors.newCachedThreadPool(runnable -> { Thread thread = new Thread(runnable, "desktop-http"); thread.setDaemon(true); return thread; }));
        server.createContext("/", this::handle);
        app.attach(this);
    }
    void start() { server.start(); }
    void stop() { pages.values().forEach(page -> page.queue.offer(CLOSE)); server.stop(0); }
    int port() { return server.getAddress().getPort(); }
    String origin() { return "http://127.0.0.1:" + port(); }
    /** The address that signs a browser in as long as the app runs. Only for the user's own eyes and files. */
    String entry() { return origin() + "/?key=" + key; }
    /** An address that signs one browser in, once and soon. */
    String link() {
        long now = System.currentTimeMillis(); links.values().removeIf(until -> until < now);
        String code = random(); links.put(code, now + LINK_MS);
        return origin() + "/?code=" + code;
    }
    private static String random() {
        byte[] random = new byte[32]; new SecureRandom().nextBytes(random);
        StringBuilder hex = new StringBuilder(); for (byte b : random) hex.append(String.format("%02x", b & 255));
        return hex.toString();
    }
    int openPages() { return streams.get(); }
    boolean everConnected() { return everConnected; }
    long idleMillis() { return streams.get() > 0 ? 0 : System.currentTimeMillis() - lastStreamClosed; }

    @Override public void broadcast(String name, JSONObject data) {
        String line = obj("name", name, "data", data).toString();
        pages.forEach((id, page) -> offer(id, page, line));
    }
    @Override public void send(String pageId, String name, JSONObject data) {
        Page page = pages.get(pageId);
        if (page != null) offer(pageId, page, obj("name", name, "data", data).toString());
    }
    private void offer(String id, Page page, String line) {
        if (page.stream == null && System.currentTimeMillis() - page.detached > PAGE_LINGER_MS) { pages.remove(id, page); return; }
        // A page that stopped reading is dropped rather than buffered without bound; it resyncs on reload.
        if (page.queue.size() >= QUEUE_LIMIT) { pages.remove(id, page); page.queue.clear(); page.queue.offer(CLOSE); return; }
        page.queue.offer(line);
    }

    /** The packaged page with the PC bridge added. The page's own policy forbids network access; the bridge needs same-origin requests only. */
    private static String page() throws IOException {
        String html;
        try (InputStream in = new android.content.res.AssetManager().open("web/index.html")) { html = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        String policy = "connect-src 'none'", styles = "<!-- host:styles -->", scripts = "<!-- host:scripts -->";
        if (!html.contains(policy) || !html.contains(styles) || !html.contains(scripts)) throw new IOException("The packaged page no longer matches the PC bridge");
        return html.replace(policy, "connect-src 'self'")
            .replace(styles, "<link rel=\"stylesheet\" href=\"desktop/desktop.css\">\n  <link rel=\"icon\" href=\"icon.svg\">")
            .replace(scripts, "<script src=\"desktop/shim.js\"></script>");
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            try { route(exchange); }
            catch (IllegalArgumentException | SecurityException refused) { text(exchange, 403, "Forbidden"); }
            catch (java.io.FileNotFoundException missing) { text(exchange, 404, "Not found"); }
            catch (IOException closed) { throw closed; }
            catch (Exception failure) { json(exchange, 500, obj("error", failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())); }
        } catch (IOException closed) { /* The browser went away mid-response. */ }
    }
    private void route(HttpExchange exchange) throws Exception {
        String host = exchange.getRequestHeaders().getFirst("Host"), method = exchange.getRequestMethod(), path = exchange.getRequestURI().getPath();
        // A rebound DNS name reaches this socket with a foreign Host header.
        if (host == null || !(host.equals("127.0.0.1:" + port()) || host.equals("localhost:" + port()))) throw new SecurityException();
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        boolean known = same(key, query.get("key"));
        if (method.equals("GET") && path.equals("/link") && known) { text(exchange, 200, link()); return; }
        if (method.equals("GET") && path.equals("/") && (query.containsKey("code") || query.containsKey("key"))) {
            Long until = query.containsKey("code") ? links.remove(query.get("code")) : null;
            if (!known && (until == null || until < System.currentTimeMillis())) { text(exchange, 403, "This link was used already or is too old. Start Ensemble again to open it."); return; }
            exchange.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + secret + "; Path=/; HttpOnly; SameSite=Strict");
            // A redirect would still count as coming from the file that led here, and the browser would keep the cookie back.
            bytes(exchange, "text/html; charset=utf-8", SIGNED_IN.formatted(token).getBytes(StandardCharsets.UTF_8), "no-store"); return;
        }
        if (!same(secret, cookie(exchange))) {
            text(exchange, 403, "This page belongs to a running Ensemble. Open the app from its launcher to sign this browser in.");
            return;
        }
        if (method.equals("POST")) {
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            if (origin != null && !(origin.equals("http://127.0.0.1:" + port()) || origin.equals("http://localhost:" + port()))) throw new SecurityException();
            if (!same(token, exchange.getRequestHeaders().getFirst("X-Mobile-Codex"))) throw new SecurityException();
            String pageId = pageId(query);
            if (path.equals("/bridge")) {
                byte[] body = exchange.getRequestBody().readNBytes(BRIDGE_LIMIT + 1);
                if (body.length > BRIDGE_LIMIT) throw new IllegalArgumentException();
                pages.computeIfAbsent(pageId, id -> new Page());
                app.message(pageId, new String(body, StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1); return;
            }
            if (path.equals("/upload")) {
                String length = exchange.getRequestHeaders().getFirst("Content-Length");
                if (length != null && Long.parseLong(length) > UPLOAD_LIMIT) { json(exchange, 413, obj("error", "The file is too large.")); return; }
                try (InputStream body = new Limited(exchange.getRequestBody(), UPLOAD_LIMIT)) {
                    json(exchange, 200, app.upload(query.get("name"), exchange.getRequestHeaders().getFirst("Content-Type"), body));
                } catch (java.util.concurrent.ExecutionException failed) {
                    Throwable cause = failed.getCause() == null ? failed : failed.getCause();
                    json(exchange, 400, obj("error", cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage()));
                }
                return;
            }
            throw new java.io.FileNotFoundException();
        }
        if (!method.equals("GET")) { text(exchange, 405, "Method not allowed"); return; }
        // An event stream cannot carry a header.
        if (path.equals("/events")) { if (!same(token, query.get("token"))) throw new SecurityException(); events(exchange, pageId(query)); return; }
        if (path.equals("/index.html")) { bytes(exchange, "text/html; charset=utf-8", index.getBytes(StandardCharsets.UTF_8), "no-store"); return; }
        if (path.equals("/desktop/shim.js")) {
            String boot = "window.__mobileCodexDesktop=" + obj("textSize", app.textSize()) + ";\n";
            bytes(exchange, "application/javascript; charset=utf-8", (boot + resource("/desktop/shim.js")).getBytes(StandardCharsets.UTF_8), "no-store"); return;
        }
        if (path.equals("/desktop/desktop.css")) { bytes(exchange, "text/css; charset=utf-8", resource("/desktop/desktop.css").getBytes(StandardCharsets.UTF_8), "no-store"); return; }
        if (path.startsWith("/download/")) { download(exchange, path.substring("/download/".length())); return; }
        if (path.startsWith("/images/")) {
            String id = path.substring("/images/".length());
            try (InputStream in = app.image(id)) { stream(exchange, app.imageMime(id), in, "private, max-age=86400"); }
            return;
        }
        // Everything else is a packaged asset. The pattern admits no "..", query tricks or absolute paths.
        if (!path.matches("(?:/[A-Za-z0-9_-]+)*/[A-Za-z0-9_-]+\\.(?:css|js|woff2|svg|png|webp|json)")) throw new java.io.FileNotFoundException();
        String mime = path.endsWith(".css") ? "text/css; charset=utf-8" : path.endsWith(".js") ? "application/javascript; charset=utf-8"
            : path.endsWith(".png") ? "image/png" : path.endsWith(".svg") ? "image/svg+xml" : path.endsWith(".woff2") ? "font/woff2" : path.endsWith(".webp") ? "image/webp" : "application/json";
        try (InputStream in = new android.content.res.AssetManager().open("web" + path)) {
            stream(exchange, mime, in, path.endsWith(".png") || path.endsWith(".webp") || path.endsWith(".woff2") ? "private, max-age=86400" : "no-store");
        }
    }

    private void events(HttpExchange exchange, String id) throws IOException {
        Page page = pages.computeIfAbsent(id, key -> new Page());
        Thread previous = page.stream;
        page.stream = Thread.currentThread();
        if (previous != null) previous.interrupt();
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().add("Cache-Control", "no-store");
        exchange.getResponseHeaders().add("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        streams.incrementAndGet(); everConnected = true;
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(": connected\n\n".getBytes(StandardCharsets.UTF_8)); out.flush();
            while (page.stream == Thread.currentThread()) {
                String line = page.queue.poll(4, TimeUnit.SECONDS);
                if (line == CLOSE) break;
                // The comment line doubles as a liveness probe: writing to a closed tab fails.
                out.write((line == null ? ": ping\n\n" : "data: " + line + "\n\n").getBytes(StandardCharsets.UTF_8));
                if (line == null || page.queue.isEmpty()) out.flush();
            }
        } catch (InterruptedException replaced) { Thread.interrupted(); }
        finally {
            if (page.stream == Thread.currentThread()) { page.stream = null; page.detached = System.currentTimeMillis(); }
            lastStreamClosed = System.currentTimeMillis();
            streams.decrementAndGet();
        }
    }
    private void download(HttpExchange exchange, String ticket) throws Exception {
        DesktopApp.Download download = app.download(ticket);
        if (download == null) throw new java.io.FileNotFoundException();
        String plain = download.name().replaceAll("[^A-Za-z0-9._-]", "_");
        exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"" + plain + "\"; filename*=UTF-8''" + URLEncoder.encode(download.name(), StandardCharsets.UTF_8).replace("+", "%20"));
        try (InputStream in = download.source().open()) { stream(exchange, "application/octet-stream", in, "no-store"); }
    }

    private static boolean same(String secret, String presented) {
        return presented != null && MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8));
    }
    private static String cookie(HttpExchange exchange) {
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of()))
            for (String part : header.split(";")) { String[] pair = part.strip().split("=", 2); if (pair.length == 2 && pair[0].equals(COOKIE)) return pair[1]; }
        return null;
    }
    private static String pageId(Map<String, String> query) {
        String id = query.get("page");
        if (id == null || !id.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException();
        return id;
    }
    private static Map<String, String> query(String raw) {
        Map<String, String> values = new HashMap<>();
        if (raw != null) for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) values.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8), URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }
        return values;
    }
    private static String resource(String name) throws IOException {
        try (InputStream in = DesktopServer.class.getResourceAsStream(name)) {
            if (in == null) throw new java.io.FileNotFoundException(name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
    private static void common(HttpExchange exchange, String mime, String cache) {
        exchange.getResponseHeaders().add("Content-Type", mime);
        exchange.getResponseHeaders().add("Cache-Control", cache);
        exchange.getResponseHeaders().add("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().add("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().add("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().add("Cross-Origin-Resource-Policy", "same-origin");
    }
    private static void bytes(HttpExchange exchange, String mime, byte[] body, String cache) throws IOException {
        common(exchange, mime, cache);
        exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
        if (body.length > 0) exchange.getResponseBody().write(body);
    }
    private static void stream(HttpExchange exchange, String mime, InputStream in, String cache) throws IOException {
        common(exchange, mime, cache);
        exchange.sendResponseHeaders(200, 0);
        in.transferTo(exchange.getResponseBody());
    }
    private static void text(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        common(exchange, "text/plain; charset=utf-8", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
    private static void json(HttpExchange exchange, int status, JSONObject value) throws IOException {
        byte[] body = value.toString().getBytes(StandardCharsets.UTF_8);
        common(exchange, "application/json; charset=utf-8", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    /** Stops reading an upload that exceeds its limit instead of filling the disk. */
    private static final class Limited extends java.io.FilterInputStream {
        private long remaining;
        Limited(InputStream in, long limit) { super(in); remaining = limit; }
        @Override public int read() throws IOException { byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0] & 255; }
        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0 && (remaining -= count) < 0) throw new IOException("The file is too large.");
            return count;
        }
    }
}
