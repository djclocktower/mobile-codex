package android.os;

import java.util.Locale;

public final class LocaleList {
    private LocaleList() {}
    public static LocaleList getDefault() { return new LocaleList(); }
    public Locale get(int index) { return Locale.getDefault(); }
}
