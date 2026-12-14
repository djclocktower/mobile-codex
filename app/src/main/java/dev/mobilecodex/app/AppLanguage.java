package dev.mobilecodex.app;

import android.content.Context;
import java.util.Locale;

/** The app is English-only; speech and date formatting follow the device locale. */
final class AppLanguage {
    private AppLanguage() {}
    static Locale locale(Context context) { return context.getResources().getConfiguration().getLocales().get(0); }
}
