package dev.mobilecodex.app;

import static dev.mobilecodex.app.core.Texts.t;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.util.regex.*;

/** Shown in place of the screen when the part of Android that draws it is too old or missing. */
public final class UpdateWebViewActivity extends Activity {
    /** The oldest version with all the screen needs. tests/screen/older.test.cjs shows the screen without anything newer. */
    static final int OLDEST = 88;
    static boolean needed(Context context) {
        try { return tooOld(WebSettings.getDefaultUserAgent(context)); }
        catch (RuntimeException | LinkageError missing) { return true; }
    }
    static boolean tooOld(String agent) {
        Matcher version = Pattern.compile("Chrome/(\\d{1,4})\\b").matcher(agent == null ? "" : agent);
        return version.find() && Integer.parseInt(version.group(1)) < OLDEST;
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int ink = dark ? 0xFFECEDF0 : 0xFF1B1E24, page = getColor(R.color.page), wide = dp(24);
        LinearLayout column = new LinearLayout(this); column.setOrientation(LinearLayout.VERTICAL); column.setGravity(Gravity.CENTER); column.setPadding(wide, wide, wide, wide);
        TextView title = new TextView(this); title.setText(t("One update is missing")); title.setTextSize(24); title.setTypeface(Typeface.DEFAULT_BOLD); title.setTextColor(ink); title.setGravity(Gravity.CENTER); title.setAccessibilityHeading(true);
        TextView text = new TextView(this); text.setText(t("Ensemble needs a newer version of Android System WebView, the part of Android that shows its screen. Update it, then open Ensemble again.")); text.setTextSize(16); text.setTextColor(ink); text.setGravity(Gravity.CENTER); text.setPadding(0, dp(12), 0, wide);
        Button open = new Button(this); open.setId(android.R.id.button1); open.setText(t("Open the store")); open.setAllCaps(false); open.setTextSize(16); open.setTextColor(page); open.setMinHeight(dp(48)); open.setPadding(wide, 0, wide, 0); open.setStateListAnimator(null); open.setOnClickListener(view -> store());
        GradientDrawable shape = new GradientDrawable(); shape.setColor(ink); shape.setCornerRadius(dp(24)); open.setBackground(shape);
        column.addView(title); column.addView(text); column.addView(open, new LinearLayout.LayoutParams(-2, -2));
        ScrollView all = new ScrollView(this); all.setFillViewport(true); all.setFitsSystemWindows(true); all.setBackgroundColor(page); all.addView(column, new ScrollView.LayoutParams(-1, -2)); setContentView(all);
    }
    /** Back from the store. Android usually ends the app while it updates that part, then it simply starts again. */
    @Override protected void onRestart() {
        super.onRestart();
        if (!needed(this)) { startActivity(new Intent(this, MainActivity.class)); finish(); }
    }
    private void store() {
        PackageInfo used = WebView.getCurrentWebViewPackage(); String name = used == null ? "com.google.android.webview" : used.packageName;
        for (String address : new String[]{"market://details?id=", "https://play.google.com/store/apps/details?id="})
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(address + name))); return; } catch (ActivityNotFoundException next) { /* A phone without a store has a browser. */ }
        Toast.makeText(this, t("Open your app store and update Android System WebView."), Toast.LENGTH_LONG).show();
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
