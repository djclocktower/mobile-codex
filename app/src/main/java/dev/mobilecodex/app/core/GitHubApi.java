package dev.mobilecodex.app.core;

import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** What the app asks GitHub for. A token goes to GitHub's own address and nowhere else. */
public final class GitHubApi {
    /** GitHub no longer takes the sign-in. */
    public static final class SignedOut extends IOException { SignedOut() { super(t("GitHub no longer accepts this sign-in. Connect GitHub again.")); } }
    /** GitHub understood and said no. */
    public static final class Refused extends IOException {
        public final int status;
        Refused(int status, String message) { super(message); this.status = status; }
    }
    private static final int LIMIT = 8 << 20, REDIRECTS = 3;
    /** The web site, where people sign in and Git connects to, and the address for programs. */
    public final String site;
    private final String api;
    public GitHubApi(String site, String api) { this.site = site; this.api = api; }

    /** "owner/name" of a page address, a Git address or just that; empty for anything else. */
    public static String repository(String text, String site) {
        String host = java.util.regex.Pattern.quote(URI.create(site).getAuthority()), name = "([A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?/[A-Za-z0-9._-]+?)";
        var match = java.util.regex.Pattern.compile("(?i)(?:(?:https?://(?:[^@/\\s]+@)?)?(?:www\\.)?" + host + "/|(?:ssh://)?git@" + host + "[:/])?" + name + "(?:\\.git)?(?:/(?:tree|blob|pull|pulls|issues|commits?|actions|releases)(?:/.*)?)?/?(?:[?#].*)?").matcher(text.trim());
        return match.matches() && !match.group(1).matches(".*/\\.{1,2}") ? match.group(1) : "";
    }

    // ---- Signing in ---------------------------------------------------------------------------
    /** {device_code, user_code, verification_uri, interval, expires_in} */
    public JSONObject code(String client, String scope) throws IOException { return new Answer(form("/login/device/code", "client_id", client, "scope", scope)).object(); }
    /** {access_token} once the person agreed; until then {error: 'authorization_pending' | 'slow_down' | …}. */
    public JSONObject answer(String client, String code) throws IOException {
        return new Answer(form("/login/oauth/access_token", "client_id", client, "device_code", code, "grant_type", "urn:ietf:params:oauth:grant-type:device_code")).object();
    }

    // ---- What a signed-in person can do ---------------------------------------------------------
    public JSONObject user(String token) throws IOException { return new Answer(call("GET", "/user", token, null)).object(); }
    /** The repositories this person can use, the ones worked on last first. */
    public JSONArray repositories(String token, int page) throws IOException {
        return new Answer(call("GET", "/user/repos?per_page=100&sort=pushed&page=" + page, token, null)).array();
    }
    public JSONObject about(String token, String name) throws IOException { return new Answer(call("GET", "/repos/" + name, token, null)).object(); }
    /** The open pull request that brings this branch in, or null. */
    public JSONObject pull(String token, String name, String branch) throws IOException {
        String head = URLEncoder.encode(name.substring(0, name.indexOf('/')) + ":" + branch, "UTF-8");
        return new Answer(call("GET", "/repos/" + name + "/pulls?state=open&per_page=1&head=" + head, token, null)).array().optJSONObject(0);
    }
    public JSONObject propose(String token, String name, String branch, String base, String title, String body) throws IOException {
        return new Answer(call("POST", "/repos/" + name + "/pulls", token, obj("title", title, "body", body, "head", branch, "base", base))).object();
    }

    private record Answer(String text) {
        JSONObject object() throws IOException { try { return new JSONObject(text); } catch (JSONException odd) { throw strange(); } }
        JSONArray array() throws IOException { try { return new JSONArray(text); } catch (JSONException odd) { throw strange(); } }
        private static IOException strange() { return new IOException(t("GitHub gave an answer this app does not understand. Try again in a moment.")); }
    }
    private String form(String path, String... fields) throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) body.append(i == 0 ? "" : "&").append(fields[i]).append('=').append(URLEncoder.encode(fields[i + 1], "UTF-8"));
        return send("POST", site + path, "", "application/x-www-form-urlencoded", body.toString());
    }
    private String call(String method, String path, String token, JSONObject body) throws IOException {
        return send(method, api + path, token, "application/json", body == null ? null : body.toString());
    }
    private String send(String method, String address, String token, String type, String body) throws IOException {
        String origin = origin(address);
        for (int i = 0; ; i++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
            try {
                connection.setConnectTimeout(15_000); connection.setReadTimeout(30_000); connection.setInstanceFollowRedirects(false); connection.setUseCaches(false);
                connection.setRequestMethod(method); connection.setRequestProperty("User-Agent", "Ensemble");
                connection.setRequestProperty("Accept", address.startsWith(api) ? "application/vnd.github+json" : "application/json");
                if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
                if (body != null) {
                    connection.setDoOutput(true); connection.setRequestProperty("Content-Type", type);
                    try (OutputStream out = connection.getOutputStream()) { out.write(body.getBytes(StandardCharsets.UTF_8)); }
                }
                int status = connection.getResponseCode();
                // A renamed repository has a new address. The token does not follow to another place.
                if (status >= 300 && status < 400) {
                    String next = connection.getHeaderField("Location");
                    if (next == null || i == REDIRECTS || !method.equals("GET") || !origin(next = new URL(new URL(address), next).toString()).equals(origin)) throw new Refused(status, t("This repository has moved. Look for it under its new name."));
                    address = next; continue;
                }
                String answer = read(status < 400 ? connection.getInputStream() : connection.getErrorStream());
                if (status == 401) throw new SignedOut();
                if (status >= 400) throw new Refused(status, reason(status, answer, "0".equals(connection.getHeaderField("X-RateLimit-Remaining"))));
                return answer;
            } catch (Refused | SignedOut said) { throw said;
            } catch (UnknownHostException | SocketTimeoutException | ConnectException offline) { throw new IOException(t("GitHub cannot be reached. Check your internet connection, then try again."), offline);
            } finally { connection.disconnect(); }
        }
    }
    private static String origin(String address) throws IOException { URL url = new URL(address); return url.getProtocol() + "://" + url.getAuthority(); }
    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] block = new byte[8192];
        try (in) { for (int n; (n = in.read(block)) != -1;) { out.write(block, 0, n); if (out.size() > LIMIT) throw new IOException(t("GitHub's answer is too long.")); } }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
    /** GitHub's own words when it has some for people, such as "No commits between main and fix". */
    private static String reason(int status, String answer, boolean spent) {
        if (spent || status == 429) return t("GitHub wants a break after so many requests. Try again in a few minutes.");
        if (status >= 500) return t("GitHub has a problem at the moment. Try again in a few minutes.");
        if (status == 404) return t("GitHub does not show this to you. Check the name, and that your account may use it.");
        String said = "";
        try {
            JSONObject error = new JSONObject(answer); JSONArray more = error.optJSONArray("errors");
            said = error.optString("message");
            if (more != null) for (int i = 0; i < more.length(); i++) { JSONObject one = more.optJSONObject(i); String detail = one == null ? more.optString(i) : one.optString("message"); if (!detail.isEmpty()) said = detail; }
        } catch (JSONException none) { /* No reason given. */ }
        return said.isEmpty() ? t("GitHub did not allow this.") : "GitHub: " + (said.length() > 400 ? said.substring(0, 400) + "…" : said);
    }
}
