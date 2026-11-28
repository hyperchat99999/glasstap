package local.glassestap;

import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.SizeF;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Gemini Live can only be started by Google's own apps: the Google app logs "Unauthorized caller ... attempting to
 * launch conversation mode" for anyone else. Gemini's home-screen widget has a Live button, and a widget button is a
 * PendingIntent made by the Gemini app itself, so when it is pressed the Google app sees Gemini as the caller.
 *
 * So this app keeps its own hidden copy of that widget (Android asks the user once to allow it) and AssistActivity
 * presses its Live button.
 */
final class LiveWidget {
    static final int HOST_ID = 0x4754;
    static final ComponentName PROVIDER = new ComponentName("com.google.android.apps.bard",
            "com.google.android.apps.bard.widget.RobinToolBarAppWidgetReceiver");
    /** A roomy size so the widget shows its full row of buttons, Live included. */
    static final int W_DP = 340;
    static final int H_DP = 150;
    private static final String PREF_ID = "widgetId";

    private LiveWidget() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(TapService.PREFS, Context.MODE_PRIVATE);
    }

    static Bundle sizeOptions() {
        Bundle b = new Bundle();
        b.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, W_DP);
        b.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, W_DP);
        b.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, H_DP);
        b.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, H_DP);
        ArrayList<SizeF> sizes = new ArrayList<>();
        sizes.add(new SizeF(W_DP, H_DP));
        b.putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, sizes);
        return b;
    }

    /** The widget id when Gemini's widget is bound to this app, else 0. */
    static int boundId(Context c) {
        int id = prefs(c).getInt(PREF_ID, 0);
        if (id == 0) return 0;
        AppWidgetProviderInfo info = AppWidgetManager.getInstance(c).getAppWidgetInfo(id);
        return info != null && PROVIDER.equals(info.provider) ? id : 0;
    }

    static boolean geminiAppInstalled(Context c) {
        try {
            c.getPackageManager().getPackageInfo(PROVIDER.getPackageName(), 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Binds Gemini's widget to this app. Returns null when it is already bound (or was bound silently because the
     * user ticked "always allow" before); otherwise the intent for Android's one-time "allow widgets" dialog.
     */
    static Intent bind(Context c) {
        if (boundId(c) != 0) return null;
        AppWidgetHost host = new AppWidgetHost(c.getApplicationContext(), HOST_ID);
        int old = prefs(c).getInt(PREF_ID, 0);
        if (old != 0) host.deleteAppWidgetId(old);
        int id = host.allocateAppWidgetId();
        prefs(c).edit().putInt(PREF_ID, id).apply();
        AppWidgetManager mgr = AppWidgetManager.getInstance(c);
        if (mgr.bindAppWidgetIdIfAllowed(id, PROVIDER, sizeOptions())) {
            Events.add("Gemini widget set up for the Live button");
            return null;
        }
        return new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, PROVIDER)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_OPTIONS, sizeOptions());
    }

    /** After the dialog: make sure the widget knows its size so it draws the Live button. */
    static void afterBind(Context c, boolean allowed) {
        int id = prefs(c).getInt(PREF_ID, 0);
        if (allowed && boundId(c) != 0) {
            AppWidgetManager.getInstance(c).updateAppWidgetOptions(id, sizeOptions());
            Events.add("Gemini widget allowed; the Live button is ready");
        } else {
            if (id != 0) {
                new AppWidgetHost(c.getApplicationContext(), HOST_ID).deleteAppWidgetId(id);
                prefs(c).edit().remove(PREF_ID).apply();
            }
            Events.add("Widget permission was not given, so taps keep opening the normal assistant");
        }
    }

    // ---- finding the button -------------------------------------------------------------------

    /**
     * The voice-only Live button: labelled "Live" / "Talk with Gemini Live". The widget also has Camera ("Use camera
     * with Gemini", which starts Live with the camera on) and Screen share ("Share screen with Gemini Live"), so a
     * loose "contains live" match is wrong.
     */
    static View findLive(View root) {
        List<View> clickable = new ArrayList<>();
        collectClickable(root, clickable);
        for (View v : clickable) {
            List<String> labels = new ArrayList<>();
            collectLabels(v, labels, true);
            boolean live = false;
            boolean other = false;
            for (String l : labels) {
                if (l.equals("live") || l.equals("talk with gemini live")) live = true;
                if (l.contains("camera") || l.contains("screen") || l.contains("video") || l.contains("share")
                        || l.contains("mic") || l.contains("gallery") || l.contains("file") || l.contains("ask")) {
                    other = true;
                }
            }
            if (live && !other) return v;
        }
        return null;
    }

    private static void collectClickable(View v, List<View> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        // RemoteViews.setOnClickPendingIntent always attaches a listener; a bare clickable child doesn't fire.
        if (v.hasOnClickListeners() && v.isEnabled()) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectClickable(g.getChildAt(i), out);
        }
    }

    /** The view's own label and those of its non-clickable children (a button's icon and caption). */
    private static void collectLabels(View v, List<String> out, boolean top) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (!top && v.hasOnClickListeners()) return;
        add(out, v.getContentDescription());
        if (v instanceof TextView) add(out, ((TextView) v).getText());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectLabels(g.getChildAt(i), out, false);
        }
    }

    private static void add(List<String> out, CharSequence s) {
        if (s != null && s.length() > 0) out.add(s.toString().trim().toLowerCase(Locale.ROOT));
    }

    /** Labels of the widget's buttons, for the log when Live isn't found (widget labels only, no user content). */
    static String describe(View root) {
        List<View> clickable = new ArrayList<>();
        collectClickable(root, clickable);
        StringBuilder sb = new StringBuilder();
        for (View v : clickable) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(label(v));
        }
        return clickable.isEmpty() ? "no buttons drawn yet" : clickable.size() + " buttons: " + sb;
    }

    static String label(View v) {
        if (v.getContentDescription() != null) return v.getContentDescription().toString();
        if (v instanceof TextView) return ((TextView) v).getText().toString();
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                String s = label(g.getChildAt(i));
                if (!s.equals("?")) return s;
            }
        }
        return "?";
    }
}
