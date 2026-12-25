package dev.mobilecodex.app.core;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.*;

/** Says in plain words why an agent could not answer, from what its tool or service printed. */
public final class AgentErrors {
    private static final Pattern LIMIT = pattern("usage ?limit|session limit|weekly limit|limit reached|hit your .{0,24}limit|out of (?:extra )?(?:usage|credits)|quota|resource.?exhausted|insufficient credits|workspace.*(?:credits|usage)"),
        BUSY = pattern("overloaded|rate.?limit|too many requests|at capacity|\\b(?:429|502|503|529)\\b"),
        SIGNED_OUT = pattern("\\b401\\b|unauthori[sz]ed|not (?:logged|signed) in|invalid (?:api key|authentication|bearer)|authentication_error|please run /login|sign in with|token (?:has )?expired|refresh token"),
        OFFLINE = pattern("ENOTFOUND|ECONN|ETIMEDOUT|EAI_AGAIN|fetch failed|network|dns|connection (?:error|refused|reset)|unable to connect|response ?stream ?(?:connection|disconnected)|error sending request"),
        TOO_LONG = pattern("context.?window|prompt is too long|too many tokens|maximum context"),
        IN = pattern("(?:reset|again|retry)\\D{0,24}?(?=\\d)(?:(\\d+)d)?\\s*(?:(\\d+)h)?\\s*(?:(\\d+)m)?\\s*(?:(\\d+)(?:\\.\\d+)?s)?(?=\\W|$)"),
        AT = pattern("resets?(?: at)? ([^·\\n.()]{2,40})");
    /** Whether trying again can help: not before a limit is renewed, and not before someone signs in. */
    public enum Kind { LIMIT, SIGNED_OUT, OTHER }
    private AgentErrors() {}

    public static Kind kind(String message) {
        String text = message == null ? "" : message;
        return LIMIT.matcher(text).find() ? Kind.LIMIT : SIGNED_OUT.matcher(text).find() ? Kind.SIGNED_OUT : Kind.OTHER;
    }

    /** `resetsAt` is when a used-up limit is renewed, in milliseconds, or 0 when the service did not say. */
    public static String explain(String name, String message, long resetsAt, long now, ZoneId zone) {
        String text = message == null ? "" : message.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "").trim();
        if (LIMIT.matcher(text).find()) return name + " has reached its limit." + reset(text, resetsAt, now, zone);
        if (SIGNED_OUT.matcher(text).find()) return name + " is signed out. Connect it again in Settings.";
        if (TOO_LONG.matcher(text).find()) return "This chat has become too long for " + name + ". Start a new chat.";
        if (BUSY.matcher(text).find()) return name + " is busy right now. Try again in a moment.";
        if (OFFLINE.matcher(text).find()) return "Could not reach " + name + ". Check the internet connection and try again.";
        if (text.isEmpty() || text.startsWith("{")) return name + " stopped unexpectedly. Try again.";
        return text.length() > 600 ? text.substring(0, 600) + "…" : text;
    }
    private static String reset(String text, long resetsAt, long now, ZoneId zone) {
        if (resetsAt <= now) {
            Matcher in = IN.matcher(text);
            while (resetsAt <= now && in.find())
                resetsAt = now + 1000 * (number(in, 1) * 86400 + number(in, 2) * 3600 + number(in, 3) * 60 + number(in, 4));
        }
        if (resetsAt > now) {
            ZonedDateTime at = Instant.ofEpochMilli(resetsAt).atZone(zone), today = Instant.ofEpochMilli(now).atZone(zone);
            String time = at.format(DateTimeFormatter.ofPattern("HH:mm"));
            long days = Duration.between(today.toLocalDate().atStartOfDay(), at.toLocalDate().atStartOfDay()).toDays();
            return " It resets " + (days == 0 ? "" : days == 1 ? "tomorrow " : "on " + at.format(DateTimeFormatter.ofPattern(days < 7 ? "EEEE" : "d MMMM", Locale.ENGLISH)) + " ") + "at " + time + ".";
        }
        Matcher at = AT.matcher(text);
        return at.find() ? " It resets at " + at.group(1).trim() + "." : "";
    }
    private static long number(Matcher found, int group) { return found.group(group) == null ? 0 : Long.parseLong(found.group(group)); }
    private static Pattern pattern(String expression) { return Pattern.compile(expression, Pattern.CASE_INSENSITIVE); }
}
