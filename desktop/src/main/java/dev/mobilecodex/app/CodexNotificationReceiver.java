package dev.mobilecodex.app;

/** Names the task-notification broadcast; the PC host turns it into a browser notification. */
final class CodexNotificationReceiver {
    private CodexNotificationReceiver() {}
    static final String ACTION = "dev.mobilecodex.app.TASK_NOTIFICATION";
}
