package local.glassestap;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.format.DateUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.function.IntConsumer;

/**
 * The app, built in code (no layout files), as three screens in one activity:
 * <ul>
 * <li>Setup: a short first-run checklist, then "try a tap".</li>
 * <li>Home: one card that says what GlassTap is doing right now, at most one thing to fix, and how to use it.</li>
 * <li>Settings: every choice, grouped, each opening a small picker.</li>
 * </ul>
 */
public class MainActivity extends Activity {
    private static final int REQ_BIND = 7;
    private static final int REQ_NOTIF = 1;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int SETUP = 0, HOME = 1, SETTINGS = 2;
    private static final String[] MODE_LABELS = {
        "", "Keep a faint sound playing", "Keep silence playing", "Short silence, shown as playing", "Standard"
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private AudioManager am;
    private Typeface medium;
    private boolean syncing;
    private int screen = HOME;
    private long seenTapAt;   // the last tap this screen has shown (to notice a new one)
    private long tryStart;    // when "try a tap" began (0 = not trying)
    private int versionTaps;
    private Dialog openDialog;

    // colours
    private boolean night;
    private int bg, surface, surface2, ink, ink2, line, accent, onAccent, accentSoft, onAccentSoft, good, goodSoft,
            warn, warnSoft, bad, badSoft;

    private FrameLayout root;
    private View setupView, homeView, settingsView;

    // setup
    private View setupList, tryPanel;
    private Step overlayStep, liveStep, notifStep, batteryStep;
    private View liveDivider, pinDivider, afterDivider;
    private TextView setupCta, setupSecondary, tryTitle, trySub, tryStatus;

    // home
    private LinearLayout hero, heroFooter;
    private FrameLayout heroBadge;
    private ImageView heroIcon;
    private TextView heroPill, heroTitle, heroSub, heroOn, glassesText, lastTapText;
    private View glassesDot;
    private Switch heroSwitch;
    private LinearLayout banner;
    private ImageView bannerIcon;
    private TextView bannerTitle, bannerText, bannerButton;
    private Runnable bannerAction;
    private String bannerKey;
    private ImageView bannerClose;
    private LinearLayout tip;
    private TextView tipTitle, tipText, tipButton, tipLater;
    private ImageView tipClose;
    private ImageView gest1Icon, gest2Icon;
    private TextView gest1Title, gest1Text, gest2Title, gest2Text, lockLine, mediaLine;

    // settings
    private Row actRow, afterRow, graceRow, extendRow, pinRow, worksRow, batteryRow, lastTapRow, modeRow;
    private View lockSection;
    private LinearLayout devCard;
    private Switch launchSwitch;
    private TextView logView, logToggle;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        prefs = getSharedPreferences(TapService.PREFS, MODE_PRIVATE);
        am = getSystemService(AudioManager.class);
        // People who used an earlier version have already set it up.
        if (!prefs.getBoolean("setupDone", false) && prefs.contains("on")) {
            prefs.edit().putBoolean("setupDone", true).apply();
        }
        if (!prefs.contains("act")) prefs.edit().putString("act", "live").apply(); // Live is the recommended choice
        buildUi();
        screen = prefs.getBoolean("setupDone", false) ? HOME : SETUP;
        if (saved != null) {
            screen = saved.getInt("screen", screen);
            tryStart = saved.getLong("tryStart", 0);
        }
        if (saved == null) handleExtras(getIntent()); // not again after a rotation
        show(screen);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("screen", screen);
        out.putLong("tryStart", tryStart);
    }

    @Override
    protected void onDestroy() {
        if (openDialog != null) openDialog.dismiss();
        hookBack(false);
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleExtras(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Events.listen(this::refresh);
        am.registerAudioDeviceCallback(devices, ui);
        if (prefs.getBoolean("on", false) && !TapService.running) startTap(TapService.ACTION_START);
        seenTapAt = lastTapAt();
        refresh();
        ui.postDelayed(tick, 30_000);
    }

    @Override
    protected void onPause() {
        Events.listen(null);
        am.unregisterAudioDeviceCallback(devices);
        ui.removeCallbacksAndMessages(null);
        super.onPause();
    }

    /** Keeps "Last tap 2 minutes ago" current. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 30_000);
        }
    };

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            refresh();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            refresh();
        }
    };

    /** Back from settings (or from "try a tap") goes home; on home, back leaves the app as usual. */
    private final OnBackInvokedCallback back = () -> show(HOME);
    private boolean backHooked;

    private void hookBack(boolean want) {
        if (want == backHooked) return;
        backHooked = want;
        if (want) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        }
    }

    /**
     * Test switches over adb: --ei mode 1..4, --ez launch, --ez on, --ez fire, --es act live|assist, --es locked,
     * --es screen setup|home|settings.
     */
    private void handleExtras(Intent i) {
        if (i == null) return;
        if ("android.service.quicksettings.action.QS_TILE_PREFERENCES".equals(i.getAction())) {
            show(prefs.getBoolean("setupDone", false) ? SETTINGS : SETUP);
            setIntent(new Intent(this, MainActivity.class));
            return;
        }
        if (i.getExtras() == null || !prefs.getBoolean("dev", false)) return;
        boolean changed = false;
        if (i.hasExtra("mode")) {
            int m = i.getIntExtra("mode", 4);
            if (m >= 1 && m <= 4) {
                prefs.edit().putInt("mode", m).apply();
                changed = true;
            }
        }
        if (i.hasExtra("launch")) {
            prefs.edit().putBoolean("launch", i.getBooleanExtra("launch", true)).apply();
            changed = true;
        }
        if (i.getBooleanExtra("clear", false)) Events.clear();
        String act = i.getStringExtra("act");
        if ("live".equals(act) || "assist".equals(act)) prefs.edit().putString("act", act).apply();
        String locked = i.getStringExtra("locked");
        if ("unlock".equals(locked) || "assist".equals(locked)) prefs.edit().putString("locked", locked).apply();
        if (i.hasExtra("itype")) prefs.edit().putInt("itype", i.getIntExtra("itype", 6)).apply();
        if (i.getBooleanExtra("bindlive", false)) setUpLive();
        if (i.hasExtra("on")) {
            setOn(i.getBooleanExtra("on", false));
        } else if (changed && prefs.getBoolean("on", false)) {
            startTap(TapService.ACTION_START);
        }
        if (i.getBooleanExtra("fire", false)) {
            startForegroundService(new Intent(this, TapService.class).setAction(TapService.ACTION_FIRE)
                    .putExtra("delay", i.getIntExtra("delay", 10)));
        }
        String s = i.getStringExtra("screen");
        if ("setup".equals(s)) {
            tryStart = 0;
            show(SETUP);
        } else if ("home".equals(s)) {
            show(HOME);
        } else if ("settings".equals(s)) {
            show(SETTINGS);
        }
        setIntent(new Intent(this, MainActivity.class));
        refresh();
    }

    // ---- state ----------------------------------------------------------------------------------

    private boolean isLive() {
        return "live".equals(prefs.getString("act", TapService.DEFAULT_ACT));
    }

    private boolean notificationsAllowed() {
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean batteryFree() {
        PowerManager pm = getSystemService(PowerManager.class);
        return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private long lastTapAt() {
        return Math.max(TapService.lastTapAt, prefs.getLong("lastTapAt", 0));
    }

    private String lastTapLabel() {
        long at = lastTapAt();
        if (at == 0) return "No taps yet";
        long ago = System.currentTimeMillis() - at;
        if (ago < 60_000) return "Just now";
        return DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString();
    }

    private static String graceLabel(int seconds) {
        return seconds >= 120 ? "2 minutes" : seconds + " seconds";
    }

    /**
     * What the phone has shown about Extend Unlock: 0 no screen lock, 1 working, 2 worked before but asked to unlock
     * last time, 3 nothing seen yet, 4 asked to unlock and never seen working.
     */
    private int lockState() {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km != null && !km.isDeviceSecure()) return 0;
        long trustAt = prefs.getLong("trustAt", 0);
        long pinAt = prefs.getLong("pinAt", 0);
        if (trustAt > 0 && pinAt <= trustAt) return 1;
        if (trustAt > 0) return 2;
        return pinAt > 0 ? 4 : 3;
    }

    // ---- actions --------------------------------------------------------------------------------

    /** One-time: give this app its hidden copy of Gemini's widget, whose Live button AssistActivity presses. */
    private void setUpLive() {
        if (!LiveWidget.geminiAppInstalled(this)) {
            fixLive();
            return;
        }
        Intent ask = LiveWidget.bind(this);
        if (ask == null) {
            Toast.makeText(this, "Gemini Live is connected", Toast.LENGTH_SHORT).show();
            refresh();
            return;
        }
        Toast.makeText(this, "Tap Create (or Allow) on the next screen", Toast.LENGTH_LONG).show();
        try {
            startActivityForResult(ask, REQ_BIND);
        } catch (RuntimeException e) {
            Events.add("Could not show the widget permission screen: " + e);
            LiveWidget.afterBind(this, false);
        }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_BIND) {
            LiveWidget.afterBind(this, result == RESULT_OK);
            refresh();
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        refresh();
    }

    private void fixOverlay() {
        Toast.makeText(this, "Find GlassTap and switch it on", Toast.LENGTH_LONG).show();
        openPage(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
    }

    private void fixNotifications() {
        if (!prefs.getBoolean("askedNotif", false)
                || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            prefs.edit().putBoolean("askedNotif", true).apply();
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } else {
            openPage(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        }
    }

    /** Asks (with the phone's own dialog) to be left out of battery saving; if already allowed, opens the app page. */
    private void fixBattery() {
        prefs.edit().putBoolean("askedBattery", true).apply();
        if (!batteryFree()) {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
                return;
            } catch (RuntimeException e) {
                // not offered on this phone: fall through to the app's page
            }
        }
        Toast.makeText(this, "Set battery use to “No restrictions”, and allow Autostart if you see it",
                Toast.LENGTH_LONG).show();
        openPage(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    private void fixLive() {
        if (LiveWidget.geminiAppInstalled(this)) {
            setUpLive();
            return;
        }
        String pkg = LiveWidget.PROVIDER.getPackageName();
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)));
        } catch (RuntimeException e) {
            openPage(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)));
        }
    }

    private void openPage(Intent i) {
        try {
            startActivity(i);
        } catch (RuntimeException e) { // not on this phone, or the phone refused
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (RuntimeException ignored) {
                Toast.makeText(this, "Couldn't open that settings page", Toast.LENGTH_SHORT).show();
            }
        }
    }

    /**
     * Opens the phone's Extend Unlock settings: on this phone (and most Android 15+ phones) it is the first entry of
     * "More security settings"; otherwise the main security page.
     */
    private void openExtendUnlock() {
        prefs.edit().putBoolean("euOpened", true).apply();
        Toast.makeText(this, "Open “Extend Unlock” and add your glasses as a trusted device", Toast.LENGTH_LONG).show();
        Intent[] pages = {
            new Intent("com.android.settings.security.SECURITY_ADVANCED_SETTINGS"),
            new Intent(Settings.ACTION_SECURITY_SETTINGS),
        };
        for (Intent page : pages) {
            try {
                startActivity(page);
                return;
            } catch (RuntimeException e) {
                // not on this phone, or not open to apps: try the next one
            }
        }
        openPage(new Intent(Settings.ACTION_SETTINGS));
    }

    private void testWithoutGlasses() {
        if (!requiredDone()) {
            Toast.makeText(this, "Finish setting up first", Toast.LENGTH_SHORT).show();
            show(SETUP);
            return;
        }
        startTap(TapService.ACTION_FIRE);
        Toast.makeText(this, "Gemini opens in 10 seconds. Go to the home screen or lock your phone.",
                Toast.LENGTH_LONG).show();
    }

    private void setOn(boolean on) {
        prefs.edit().putBoolean("on", on).apply();
        if (on) {
            startTap(TapService.ACTION_START);
        } else {
            stopService(new Intent(this, TapService.class));
        }
        GlassesTile.refresh(this);
        refresh();
    }

    private void startTap(String action) {
        startForegroundService(new Intent(this, TapService.class).setAction(action));
    }

    private void restartIfOn() {
        if (prefs.getBoolean("on", false)) startTap(TapService.ACTION_START);
    }

    // ---- look -----------------------------------------------------------------------------------

    private void palette() {
        night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = night ? 0xFF0F1116 : 0xFFF5F6FA;
        surface = night ? 0xFF1A1D25 : 0xFFFFFFFF;
        surface2 = night ? 0xFF232733 : 0xFFEEF0F6;
        ink = night ? 0xFFECEDF2 : 0xFF15171E;
        ink2 = night ? 0xFFA3A8B8 : 0xFF5D6273;
        line = night ? 0xFF2B2F3B : 0xFFE3E5ED;
        accent = night ? 0xFFAAB4FF : 0xFF4757E0;
        onAccent = night ? 0xFF101A66 : 0xFFFFFFFF;
        accentSoft = night ? 0xFF262D63 : 0xFFE7EAFF;
        onAccentSoft = night ? 0xFFDDE1FF : 0xFF1D2A8A;
        good = night ? 0xFF78D69B : 0xFF1B8A4B;
        goodSoft = night ? 0xFF15301F : 0xFFE3F4EA;
        warn = night ? 0xFFFFBE66 : 0xFF9A5B00;
        warnSoft = night ? 0xFF362811 : 0xFFFFF0DA;
        bad = night ? 0xFFFF8A80 : 0xFFC62828;
        badSoft = night ? 0xFF3A1A1A : 0xFFFDE8E8;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable round(int color, int radiusDp, int stroke, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(radiusDp));
        d.setColor(color);
        if (strokeDp > 0) d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    private GradientDrawable oval(int color, int stroke, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        if (strokeDp > 0) d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    private Drawable ripple(Drawable content, int radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(night ? 0x33FFFFFF : 0x1F000000), content,
                round(0xFFFFFFFF, radiusDp, 0, 0));
    }

    private TextView tv(String s, float sp, int color, boolean strong) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (strong) t.setTypeface(medium);
        t.setLineSpacing(0, 1.12f);
        return t;
    }

    private ImageView icon(int res, int color, int sizeDp, LinearLayout parent) {
        ImageView i = new ImageView(this);
        i.setImageResource(res);
        i.setImageTintList(ColorStateList.valueOf(color));
        if (parent != null) parent.addView(i, new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return i;
    }

    private LinearLayout horizontal() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout vertical() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(topDp);
        return p;
    }

    private LinearLayout card(LinearLayout parent, int topDp) {
        LinearLayout c = vertical();
        c.setBackground(round(surface, 24, 0, 0));
        c.setClipToOutline(true);
        parent.addView(c, lp(MATCH, WRAP, topDp));
        return c;
    }

    private TextView pill(String s, int fill, int text, View.OnClickListener l) {
        TextView b = tv(s, 15, text, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(18), dp(10), dp(18), dp(10));
        b.setMinHeight(dp(44));
        b.setBackground(ripple(round(fill, 100, 0, 0), 100));
        b.setOnClickListener(l);
        return b;
    }

    /** The big main button of a screen. */
    private TextView bigButton(String s, View.OnClickListener l) {
        TextView b = pill(s, accent, onAccent, l);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        b.setMinHeight(dp(56));
        return b;
    }

    private void styleSwitch(Switch s, boolean onColour) {
        int[][] states = {{android.R.attr.state_checked}, {}};
        if (onColour) {
            s.setThumbTintList(new ColorStateList(states, new int[] {0xFFFFFFFF, 0xFFE0E0E0}));
            s.setTrackTintList(new ColorStateList(states, new int[] {0x80FFFFFF, 0x40FFFFFF}));
        } else {
            s.setThumbTintList(new ColorStateList(states, new int[] {accent, night ? 0xFF9A9FAE : 0xFFFFFFFF}));
            s.setTrackTintList(new ColorStateList(states, new int[] {night ? 0x80AAB4FF : 0x664757E0, line}));
        }
    }

    private ScrollView scroller(LinearLayout col) {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setBackgroundColor(bg);
        s.addView(col);
        return s;
    }

    /** The bar at the top of a screen: an optional back arrow, a title, an optional icon button on the right. */
    private LinearLayout topBar(String title, boolean back, int actionIcon, String actionLabel, View.OnClickListener action) {
        LinearLayout bar = horizontal();
        bar.setMinimumHeight(dp(64));
        bar.setPadding(dp(back ? 4 : 20), 0, dp(8), 0);
        if (back) {
            ImageView b = iconButton(R.drawable.ic_back, "Back", v -> show(HOME));
            bar.addView(b, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        TextView t = tv(title, 22, ink, true);
        t.setPadding(dp(back ? 8 : 0), 0, 0, 0);
        bar.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (actionIcon != 0) bar.addView(iconButton(actionIcon, actionLabel, action),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    private ImageView iconButton(int res, String label, View.OnClickListener l) {
        ImageView i = new ImageView(this);
        i.setImageResource(res);
        i.setImageTintList(ColorStateList.valueOf(ink));
        i.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        i.setPadding(dp(12), dp(12), dp(12), dp(12));
        i.setBackground(new RippleDrawable(ColorStateList.valueOf(night ? 0x33FFFFFF : 0x1F000000), null,
                oval(0xFFFFFFFF, 0, 0)));
        i.setContentDescription(label);
        i.setOnClickListener(l);
        return i;
    }

    private TextView sectionHead(LinearLayout parent, String s) {
        TextView t = tv(s.toUpperCase(), 13, ink2, true);
        t.setLetterSpacing(0.06f);
        t.setPadding(dp(8), dp(24), 0, dp(8));
        parent.addView(t);
        return t;
    }

    private void divider(LinearLayout parent, int insetDp) {
        View d = new View(this);
        d.setBackgroundColor(line);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(1) / 2));
        p.leftMargin = dp(insetDp);
        parent.addView(d, p);
    }

    // ---- screens --------------------------------------------------------------------------------

    private void buildUi() {
        palette();
        medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        getWindow().getDecorView().setBackgroundColor(bg);
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(night ? 0 : light, light);
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets s = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(s.left, s.top, s.right, s.bottom);
            return WindowInsets.CONSUMED;
        });
        setupView = buildSetup();
        homeView = buildHome();
        settingsView = buildSettings();
        root.addView(setupView, new FrameLayout.LayoutParams(MATCH, MATCH));
        root.addView(homeView, new FrameLayout.LayoutParams(MATCH, MATCH));
        root.addView(settingsView, new FrameLayout.LayoutParams(MATCH, MATCH));
        setContentView(root);
    }

    private void show(int which) {
        screen = which;
        setupView.setVisibility(which == SETUP ? View.VISIBLE : View.GONE);
        homeView.setVisibility(which == HOME ? View.VISIBLE : View.GONE);
        settingsView.setVisibility(which == SETTINGS ? View.VISIBLE : View.GONE);
        if (which != SETUP) tryStart = 0;
        hookBack(which == SETTINGS
                || (which == SETUP && (tryStart != 0 || prefs.getBoolean("setupDone", false))));
        refresh();
    }

    // ---- setup ----------------------------------------------------------------------------------

    private View buildSetup() {
        LinearLayout page = vertical();
        page.setBackgroundColor(bg);
        FrameLayout body = new FrameLayout(this);
        page.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));

        // the checklist
        LinearLayout col = vertical();
        col.setPadding(dp(20), dp(16), dp(20), dp(24));
        FrameLayout badge = badge(R.drawable.ic_glasses, accentSoft, accent, 28);
        col.addView(badge, new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView h = tv("Talk to Gemini from your glasses", 24, ink, true);
        h.setPadding(0, dp(14), 0, 0);
        col.addView(h);
        TextView s = tv("Tap your Meta glasses to talk to Gemini. A few quick permissions first.", 16, ink2, false);
        s.setPadding(0, dp(8), 0, 0);
        col.addView(s);

        sectionHead(col, "Needed");
        LinearLayout need = card(col, 0);
        overlayStep = new Step(need, "Open Gemini from any screen",
                "Lets a tap open Gemini over other apps and on the lock screen.", v -> fixOverlay());
        divider(need, 68);
        liveDivider = need.getChildAt(need.getChildCount() - 1);
        liveStep = new Step(need, "Connect to Gemini Live", "", v -> fixLive());

        sectionHead(col, "Recommended");
        LinearLayout rec = card(col, 0);
        batteryStep = new Step(rec, "Keep working in the background",
                "Stops your phone from putting GlassTap to sleep, so taps keep working.", v -> fixBattery());
        divider(rec, 68);
        notifStep = new Step(rec, "Show a small status notification",
                "Shows what GlassTap is doing, and helps it keep running.", v -> fixNotifications());
        setupList = scroller(col);
        body.addView(setupList, new FrameLayout.LayoutParams(MATCH, MATCH));

        // "try a tap"
        LinearLayout t = vertical();
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setPadding(dp(28), dp(72), dp(28), dp(24));
        t.addView(badge(R.drawable.ic_check, goodSoft, good, 48), new LinearLayout.LayoutParams(dp(96), dp(96)));
        tryTitle = tv("", 28, ink, true);
        tryTitle.setGravity(Gravity.CENTER);
        tryTitle.setPadding(0, dp(28), 0, 0);
        t.addView(tryTitle);
        trySub = tv("", 16, ink2, false);
        trySub.setGravity(Gravity.CENTER);
        trySub.setPadding(0, dp(10), 0, 0);
        t.addView(trySub);
        tryStatus = tv("", 15, onAccentSoft, true);
        tryStatus.setGravity(Gravity.CENTER);
        tryStatus.setPadding(dp(18), dp(10), dp(18), dp(10));
        tryStatus.setBackground(round(accentSoft, 100, 0, 0));
        t.addView(tryStatus, lp(WRAP, WRAP, 28));
        tryPanel = scroller(t);
        body.addView(tryPanel, new FrameLayout.LayoutParams(MATCH, MATCH));

        // pinned buttons
        View footLine = new View(this);
        footLine.setBackgroundColor(line);
        page.addView(footLine, new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(1) / 2)));
        LinearLayout foot = vertical();
        foot.setPadding(dp(20), dp(12), dp(20), dp(12));
        setupCta = bigButton("", v -> setupNext());
        foot.addView(setupCta, new LinearLayout.LayoutParams(MATCH, WRAP));
        setupSecondary = tv("", 15, accent, true);
        setupSecondary.setGravity(Gravity.CENTER);
        setupSecondary.setMinHeight(dp(48));
        setupSecondary.setBackground(ripple(round(bg, 100, 0, 0), 100));
        setupSecondary.setOnClickListener(v -> {
            if (tryStart != 0) {
                testWithoutGlasses();
            } else if (prefs.getBoolean("setupDone", false)) {
                show(HOME);
            } else if (!requiredDone()) {
                prefs.edit().putString("act", "assist").apply(); // Live can't be connected: quick questions work
                refresh();
            } else {
                finishSetup();
            }
        });
        foot.addView(setupSecondary, lp(MATCH, WRAP, 4));
        page.addView(foot, new LinearLayout.LayoutParams(MATCH, WRAP));
        return page;
    }

    private FrameLayout badge(int res, int fill, int tint, int iconDp) {
        FrameLayout b = new FrameLayout(this);
        b.setBackground(oval(fill, 0, 0));
        ImageView i = new ImageView(this);
        i.setImageResource(res);
        i.setImageTintList(ColorStateList.valueOf(tint));
        b.addView(i, new FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER));
        return b;
    }

    private boolean requiredDone() {
        boolean live = isLive();
        return Settings.canDrawOverlays(this) && (!live || LiveWidget.boundId(this) != 0);
    }

    /** The main setup button: do the next needed step; once those are done, finish. */
    private void setupNext() {
        if (tryStart != 0) {
            show(HOME);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            fixOverlay();
        } else if (isLive() && LiveWidget.boundId(this) == 0) {
            fixLive();
        } else if (!batteryFree() && !prefs.getBoolean("askedBattery", false)) {
            fixBattery();
        } else if (!notificationsAllowed() && !prefs.getBoolean("askedNotif", false)) {
            fixNotifications();
        } else if (prefs.getBoolean("setupDone", false)) {
            show(HOME); // setup shown again: nothing left to do
        } else {
            finishSetup();
        }
    }

    private void finishSetup() {
        prefs.edit().putBoolean("setupDone", true).apply();
        setOn(true);
        tryStart = System.currentTimeMillis();
        hookBack(true);
        refresh();
    }

    private void refreshSetup() {
        boolean trying = tryStart != 0;
        setupList.setVisibility(trying ? View.GONE : View.VISIBLE);
        tryPanel.setVisibility(trying ? View.VISIBLE : View.GONE);
        if (trying) {
            String glasses = TapService.glassesName(this, true);
            boolean tapped = lastTapAt() > tryStart;
            if (tapped) {
                tryTitle.setText("It works!");
                trySub.setText(isLive() ? "Gemini Live opens when you tap. Double-tap your glasses to end it."
                        : "Gemini opens when you tap. Ask your question.");
                tryStatus.setText("Tap received");
                tryStatus.setTextColor(good);
                tryStatus.setBackground(round(goodSoft, 100, 0, 0));
            } else if (glasses != null) {
                tryTitle.setText("You're ready. Try a tap!");
                trySub.setText("Tap the side of your glasses once.");
                tryStatus.setText("Listening for your first tap…");
                tryStatus.setTextColor(onAccentSoft);
                tryStatus.setBackground(round(accentSoft, 100, 0, 0));
            } else {
                tryTitle.setText("All set");
                trySub.setText("Connect your glasses, then tap them once to talk to Gemini. GlassTap rests until "
                        + "they connect, so it uses almost no battery.");
                tryStatus.setText("Waiting for your glasses");
                tryStatus.setTextColor(ink2);
                tryStatus.setBackground(round(surface2, 100, 0, 0));
            }
            setupCta.setText("Done");
            setupSecondary.setText("Test on the phone instead");
            setupSecondary.setVisibility(tapped ? View.GONE : View.VISIBLE);
            return;
        }
        boolean overlay = Settings.canDrawOverlays(this);
        boolean gemini = LiveWidget.geminiAppInstalled(this);
        boolean live = isLive();
        overlayStep.set(overlay, true, "Allow");
        liveStep.title.setText(gemini ? "Connect to Gemini Live" : "Install the Gemini app");
        liveStep.desc.setText(gemini ? "A one-time OK so GlassTap can start Live for you."
                : "Gemini Live needs Google's Gemini app.");
        liveStep.set(LiveWidget.boundId(this) != 0, live, gemini ? "Connect" : "Get it");
        liveDivider.setVisibility(live ? View.VISIBLE : View.GONE);
        batteryStep.set(batteryFree(), true, "Allow");
        notifStep.set(notificationsAllowed(), true, "Allow");
        boolean req = requiredDone();
        boolean recDone = batteryFree() && notificationsAllowed();
        String next = !overlay ? "Allow Gemini over other apps"
                : live && LiveWidget.boundId(this) == 0 ? (gemini ? "Connect Gemini Live" : "Get the Gemini app")
                : !batteryFree() && !prefs.getBoolean("askedBattery", false) ? "Allow background running"
                : !notificationsAllowed() && !prefs.getBoolean("askedNotif", false) ? "Allow notifications"
                : "Finish setup";
        boolean again = prefs.getBoolean("setupDone", false);
        boolean finishing = "Finish setup".equals(next);
        setupCta.setText(again && finishing ? "Done" : next);
        boolean liveStuck = overlay && live && LiveWidget.boundId(this) == 0;
        setupSecondary.setText(again ? "Back" : liveStuck ? "Use quick questions instead" : "Skip for now");
        setupSecondary.setVisibility((again ? !finishing : liveStuck || (req && !recDone)) ? View.VISIBLE : View.GONE);
    }

    // ---- home -----------------------------------------------------------------------------------

    private View buildHome() {
        LinearLayout page = vertical();
        page.setBackgroundColor(bg);
        page.addView(topBar("GlassTap", false, R.drawable.ic_settings, "Settings", v -> show(SETTINGS)));
        LinearLayout col = vertical();
        col.setPadding(dp(16), 0, dp(16), dp(28));
        page.addView(scroller(col), new LinearLayout.LayoutParams(MATCH, 0, 1));

        // the status card
        hero = vertical();
        hero.setPadding(dp(22), dp(20), dp(22), dp(20));
        col.addView(hero, lp(MATCH, WRAP, 4));
        LinearLayout top = horizontal();
        heroBadge = new FrameLayout(this);
        heroIcon = new ImageView(this);
        heroIcon.setImageResource(R.drawable.ic_glasses);
        heroBadge.addView(heroIcon, new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER));
        top.addView(heroBadge, new LinearLayout.LayoutParams(dp(56), dp(56)));
        heroPill = tv("", 13, ink, true);
        heroPill.setPadding(dp(12), dp(5), dp(12), dp(5));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(WRAP, WRAP);
        pp.leftMargin = dp(12);
        top.addView(heroPill, pp);
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        heroSwitch = new Switch(this);
        heroSwitch.setContentDescription("GlassTap on or off");
        heroSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (!syncing) setOn(checked);
        });
        top.addView(heroSwitch);
        hero.addView(top);

        heroTitle = tv("", 26, ink, true);
        heroTitle.setPadding(0, dp(18), 0, 0);
        hero.addView(heroTitle);
        heroSub = tv("", 16, ink2, false);
        heroSub.setPadding(0, dp(6), 0, 0);
        hero.addView(heroSub);
        heroOn = bigButton("Turn on", v -> {
            if (!requiredDone()) {
                show(SETUP);
            } else {
                setOn(true);
            }
        });
        hero.addView(heroOn, lp(MATCH, WRAP, 20));

        heroFooter = horizontal();
        heroFooter.setPadding(0, dp(16), 0, 0);
        glassesDot = new View(this);
        heroFooter.addView(glassesDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        glassesText = tv("", 14, ink2, true);
        glassesText.setSingleLine(true);
        glassesText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        glassesText.setPadding(dp(8), 0, dp(8), 0);
        heroFooter.addView(glassesText, new LinearLayout.LayoutParams(0, WRAP, 1));
        lastTapText = tv("", 14, ink2, false);
        heroFooter.addView(lastTapText);
        hero.addView(heroFooter);

        // the one thing to fix, if any
        banner = vertical();
        banner.setPadding(dp(16), dp(8), dp(4), dp(16));
        LinearLayout bh = horizontal();
        bh.setGravity(Gravity.CENTER_VERTICAL);
        bh.setMinimumHeight(dp(48));
        bannerIcon = icon(R.drawable.ic_warn, warn, 24, bh);
        bannerTitle = tv("", 16, ink, true);
        bannerTitle.setPadding(dp(12), 0, dp(4), 0);
        bh.addView(bannerTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        bannerClose = iconButton(R.drawable.ic_close, "Dismiss", v -> {
            if (bannerKey != null) prefs.edit().putBoolean("hide_" + bannerKey, true).apply();
            refresh();
        });
        bannerClose.setImageTintList(ColorStateList.valueOf(ink2));
        bh.addView(bannerClose, new LinearLayout.LayoutParams(dp(48), dp(48)));
        banner.addView(bh);
        bannerText = tv("", 14, ink2, false);
        bannerText.setPadding(dp(36), 0, dp(12), 0);
        banner.addView(bannerText);
        bannerButton = pill("", warn, warnSoft, v -> {
            if (bannerAction != null) bannerAction.run();
        });
        LinearLayout.LayoutParams bbl = new LinearLayout.LayoutParams(WRAP, WRAP);
        bbl.leftMargin = dp(36);
        bbl.topMargin = dp(12);
        banner.addView(bannerButton, bbl);
        col.addView(banner, lp(MATCH, WRAP, 12));

        // Extend Unlock tip
        tip = vertical();
        tip.setPadding(dp(18), dp(16), dp(10), dp(14));
        tip.setBackground(round(accentSoft, 22, 0, 0));
        LinearLayout tipHead = horizontal();
        icon(R.drawable.ic_lock, onAccentSoft, 22, tipHead);
        tipTitle = tv("", 16, onAccentSoft, true);
        tipTitle.setPadding(dp(10), 0, dp(4), 0);
        tipHead.addView(tipTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        tipClose = iconButton(R.drawable.ic_close, "Dismiss", v -> {
            prefs.edit().putBoolean("euTipDismissed", true).apply();
            refresh();
        });
        tipClose.setImageTintList(ColorStateList.valueOf(onAccentSoft));
        tipHead.addView(tipClose, new LinearLayout.LayoutParams(dp(40), dp(40)));
        tip.addView(tipHead);
        tipText = tv("", 14, onAccentSoft, false);
        tipText.setPadding(dp(32), dp(2), dp(8), 0);
        tip.addView(tipText);
        LinearLayout tipButtons = horizontal();
        tipButtons.setPadding(dp(32), dp(12), 0, 0);
        tipButton = pill("Set up", accent, onAccent, v -> openExtendUnlock());
        tipButtons.addView(tipButton);
        tipLater = pill("Not now", accentSoft, onAccentSoft, v -> {
            prefs.edit().putBoolean("euTipDismissed", true).apply();
            refresh();
        });
        LinearLayout.LayoutParams lpl = new LinearLayout.LayoutParams(WRAP, WRAP);
        lpl.leftMargin = dp(4);
        tipButtons.addView(tipLater, lpl);
        tip.addView(tipButtons);
        col.addView(tip, lp(MATCH, WRAP, 12));

        // how to use
        LinearLayout how = card(col, 12);
        how.setPadding(dp(20), dp(18), dp(20), dp(18));
        how.addView(tv("How to use", 18, ink, true));
        LinearLayout g1 = gestureRow(how);
        gest1Icon = (ImageView) ((FrameLayout) g1.getChildAt(0)).getChildAt(0);
        gest1Title = (TextView) ((LinearLayout) g1.getChildAt(1)).getChildAt(0);
        gest1Text = (TextView) ((LinearLayout) g1.getChildAt(1)).getChildAt(1);
        LinearLayout g2 = gestureRow(how);
        gest2Icon = (ImageView) ((FrameLayout) g2.getChildAt(0)).getChildAt(0);
        gest2Title = (TextView) ((LinearLayout) g2.getChildAt(1)).getChildAt(0);
        gest2Text = (TextView) ((LinearLayout) g2.getChildAt(1)).getChildAt(1);
        View gap = new View(this);
        how.addView(gap, new LinearLayout.LayoutParams(MATCH, dp(16)));
        divider(how, 0);
        lockLine = noteLine(how, R.drawable.ic_lock);
        mediaLine = noteLine(how, R.drawable.ic_music);
        return page;
    }

    private LinearLayout gestureRow(LinearLayout parent) {
        LinearLayout r = horizontal();
        r.setPadding(0, dp(16), 0, 0);
        FrameLayout b = badge(R.drawable.ic_tap1, accentSoft, accent, 24);
        r.addView(b, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout texts = vertical();
        texts.setPadding(dp(14), 0, 0, 0);
        texts.addView(tv("", 16, ink, true));
        texts.addView(tv("", 14, ink2, false));
        r.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1));
        parent.addView(r);
        return r;
    }

    private TextView noteLine(LinearLayout parent, int res) {
        LinearLayout r = horizontal();
        r.setGravity(Gravity.TOP);
        r.setPadding(dp(2), dp(14), 0, 0);
        ImageView i = icon(res, ink2, 18, r);
        ((LinearLayout.LayoutParams) i.getLayoutParams()).topMargin = dp(1);
        TextView t = tv("", 14, ink2, false);
        t.setPadding(dp(12), 0, 0, 0);
        r.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1));
        parent.addView(r);
        return t;
    }

    private void refreshHome() {
        boolean on = prefs.getBoolean("on", false);
        boolean live = isLive();
        boolean overlay = Settings.canDrawOverlays(this);
        boolean gemini = LiveWidget.geminiAppInstalled(this);
        boolean liveReady = LiveWidget.boundId(this) != 0;
        boolean blocked = !overlay || (live && !liveReady);
        String phase = TapService.running ? TapService.phase : "off";
        String glasses = TapService.glassesName(this, "away".equals(phase) || "off".equals(phase));
        int grace = prefs.getInt("musicGrace", 30);

        // A tap just arrived: a little buzz and a pulse, so it is clear it was heard.
        long tapAt = lastTapAt();
        if (tapAt > seenTapAt) {
            seenTapAt = tapAt;
            hero.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            heroBadge.animate().scaleX(1.18f).scaleY(1.18f).setDuration(140)
                    .withEndAction(() -> heroBadge.animate().scaleX(1f).scaleY(1f).setDuration(220).start()).start();
        }

        // status card
        int kind; // 0 off, 1 soft, 2 ready, 3 live, 4 attention
        String pillText, title, sub;
        if ("fire".equals(phase)) {
            kind = 1;
            pillText = "Test";
            title = "Test running";
            sub = "Gemini opens in a few seconds. Go to the home screen or lock your phone.";
        } else if (!on) {
            kind = 0;
            pillText = "Off";
            title = "GlassTap is off";
            sub = "Turn it on to talk to Gemini with a tap on your glasses.";
        } else if (blocked) {
            kind = 4;
            pillText = "Needs attention";
            title = "One more thing";
            sub = "Fix the item below so a tap can open Gemini.";
        } else if (!TapService.running || "off".equals(phase)) {
            kind = 1;
            pillText = "Starting";
            title = "Starting…";
            sub = "One moment.";
        } else if ("away".equals(phase) || ("ready".equals(phase) && glasses == null)) {
            kind = 1;
            pillText = "Resting";
            title = "Waiting for your glasses";
            sub = "Uses almost no battery. Wakes up by itself when your glasses connect.";
        } else if ("settling".equals(phase)) {
            kind = 1;
            pillText = "One moment";
            title = "Getting ready";
            sub = "Gemini just closed. Taps work again in a few seconds.";
        } else if ("live".equals(phase)) {
            kind = 3;
            pillText = "Live";
            title = "Gemini Live is on";
            sub = "Just talk. Double-tap your glasses when you're done.";
        } else if ("starting".equals(phase)) {
            kind = 3;
            pillText = "Live";
            title = "Starting Gemini Live…";
            sub = "Start talking in a moment.";
        } else if ("gemini".equals(phase)) {
            kind = 3;
            pillText = "Listening";
            title = "Gemini is listening";
            sub = "Ask your question.";
        } else if ("busy".equals(phase)) {
            kind = 1;
            pillText = "Paused";
            boolean call = am.getMode() != AudioManager.MODE_NORMAL;
            title = call ? "Paused for a call" : "Paused for music";
            sub = call ? "During a call, taps control the call. They go back to Gemini when it ends."
                    : "Taps play and pause it as usual. They go back to Gemini " + graceLabel(grace) + " after it stops.";
        } else if ("test".equals(phase)) {
            kind = 1;
            pillText = "Test mode";
            title = "Recording taps only";
            sub = "Gemini won't open. Turn “Open Gemini when I tap” back on in Settings.";
        } else {
            kind = 2;
            pillText = "Ready";
            title = "Ready";
            sub = live ? "Tap your glasses to talk to Gemini Live." : "Tap your glasses to ask Gemini a question.";
        }
        styleHero(kind);
        heroPill.setText(pillText);
        heroPill.setVisibility(pillText.equals(title) ? View.GONE : View.VISIBLE);
        heroTitle.setText(title);
        heroSub.setText(sub);
        syncing = true;
        heroSwitch.setChecked(on);
        syncing = false;
        heroSwitch.setVisibility(on ? View.VISIBLE : View.GONE);
        heroOn.setVisibility(on || "fire".equals(phase) ? View.GONE : View.VISIBLE);
        heroFooter.setVisibility(on && !blocked ? View.VISIBLE : View.GONE);
        boolean vivid = kind == 2 || kind == 3;
        glassesText.setText(glasses != null ? glasses : "Glasses not connected");
        glassesDot.setBackground(oval(glasses != null ? (vivid ? 0xFF8CF5B4 : good) : (vivid ? 0xB3FFFFFF : ink2), 0, 0));
        lastTapText.setText(lastTapAt() == 0 ? "" : "Last tap " + lastTapLabel().toLowerCase());

        // one thing to fix: the most important first
        bannerAction = null;
        bannerKey = null;
        boolean red = false;
        String bt = null, bx = null, bb = null;
        if (!overlay) {
            red = true;
            bt = "Gemini can't open over other apps";
            bx = "Allow “Display over other apps” so a tap works on any screen.";
            bb = "Fix";
            bannerAction = this::fixOverlay;
        } else if (live && !gemini) {
            red = true;
            bt = "The Gemini app is missing";
            bx = "Gemini Live needs Google's Gemini app.";
            bb = "Get it";
            bannerAction = this::fixLive;
        } else if (live && !liveReady) {
            red = true;
            bt = "Gemini Live isn't connected";
            bx = "A one-time OK so GlassTap can start Live for you.";
            bb = "Connect";
            bannerAction = this::setUpLive;
        } else if (on && !batteryFree() && !prefs.getBoolean("hide_battery", false)) {
            bt = "Keep taps working in the background";
            bx = "Your phone may pause GlassTap to save battery.";
            bb = "Allow";
            bannerKey = "battery";
            bannerAction = this::fixBattery;
        } else if (on && !notificationsAllowed() && !prefs.getBoolean("hide_notif", false)) {
            bt = "Notifications are off";
            bx = "The status notification helps GlassTap keep running.";
            bb = "Allow";
            bannerKey = "notif";
            bannerAction = this::fixNotifications;
        }
        banner.setVisibility(bt == null ? View.GONE : View.VISIBLE);
        if (bt != null) {
            banner.setBackground(round(red ? badSoft : warnSoft, 20, 0, 0));
            bannerIcon.setImageTintList(ColorStateList.valueOf(red ? bad : warn));
            bannerTitle.setText(bt);
            bannerText.setText(bx);
            bannerButton.setText(bb);
            bannerButton.setBackground(ripple(round(red ? bad : warn, 100, 0, 0), 100));
            bannerButton.setTextColor(red ? badSoft : warnSoft);
            bannerClose.setVisibility(red ? View.INVISIBLE : View.VISIBLE);
        }

        // Extend Unlock tip: only once everything else is fine, and only until it is seen working or dismissed
        int lock = lockState();
        boolean showTip = on && live && bt == null && lock >= 2
                && !prefs.getBoolean("euTipDismissed", false);
        tip.setVisibility(showTip ? View.VISIBLE : View.GONE);
        if (showTip) {
            boolean opened = prefs.getBoolean("euOpened", false);
            if (lock == 4) {
                tipTitle.setText("Your phone asked to unlock");
                tipText.setText("Add your glasses as a trusted device in Extend Unlock, so a tap starts Live without "
                        + "unlocking.");
                tipButton.setVisibility(View.VISIBLE);
                tipLater.setVisibility(View.GONE);
                tipClose.setVisibility(View.VISIBLE);
            } else if (!opened && lock == 3) {
                tipTitle.setText("Start Live without unlocking");
                tipText.setText("Add your glasses as a trusted device in Extend Unlock. Then a tap starts Live even "
                        + "when your phone is locked.");
                tipButton.setVisibility(View.VISIBLE);
                tipLater.setVisibility(View.VISIBLE);
                tipClose.setVisibility(View.GONE);
            } else {
                tipTitle.setText(lock == 2 ? "Your phone asked to unlock" : "Lock your phone once to check");
                tipText.setText(lock == 2
                        ? "That's normal after a restart or a few hours without use. If it keeps asking, check that "
                                + "your glasses are still a trusted device in Extend Unlock."
                        : "With your glasses connected, lock your phone. After a minute, tap your glasses before "
                                + "you touch the phone. GlassTap will notice if Extend Unlock is working.");
                tipButton.setVisibility(lock == 2 ? View.VISIBLE : View.GONE);
                tipLater.setVisibility(View.GONE);
                tipClose.setVisibility(View.VISIBLE);
            }
        }

        // how to use
        gest1Icon.setImageResource(R.drawable.ic_tap1);
        gest1Title.setText("Tap once");
        gest1Text.setText(live ? "Start Gemini Live. Just speak naturally." : "Ask Gemini a question.");
        gest2Icon.setImageResource(live ? R.drawable.ic_tap2 : R.drawable.ic_tap1);
        gest2Title.setText(live ? "Double-tap" : "Tap again");
        gest2Text.setText(live ? "End the conversation." : "Ask a follow-up while Gemini is still open.");
        boolean unlock = "unlock".equals(prefs.getString("locked", "assist"));
        lockLine.setText(!live ? "Works from the lock screen too."
                : lock == 0 || lock == 1 ? "Starts Live from the lock screen, no unlocking needed."
                : unlock ? "When your phone is locked, it asks you to unlock first, then Live starts."
                : "When your phone is locked, Gemini answers one question. Unlock for a conversation.");
        mediaLine.setText("While music plays or during a call, taps control those as usual.");
    }

    private void styleHero(int kind) {
        int titleC, subC, badgeC, iconC, pillFill, pillText;
        boolean onColour = kind == 2 || kind == 3;
        if (onColour) {
            int[] colors = kind == 3 ? new int[] {0xFF0E9F77, 0xFF1477B8} : new int[] {0xFF3F4AC7, 0xFF6B39B5};
            GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
            d.setCornerRadius(dp(28));
            hero.setBackground(d);
            titleC = 0xFFFFFFFF;
            subC = 0xE6FFFFFF;
            badgeC = 0x33FFFFFF;
            iconC = 0xFFFFFFFF;
            pillFill = 0x33FFFFFF;
            pillText = 0xFFFFFFFF;
        } else if (kind == 4) {
            hero.setBackground(round(badSoft, 28, 0, 0));
            titleC = ink;
            subC = ink2;
            badgeC = surface;
            iconC = bad;
            pillFill = surface;
            pillText = bad;
        } else if (kind == 1) {
            hero.setBackground(round(accentSoft, 28, 0, 0));
            titleC = onAccentSoft;
            subC = onAccentSoft;
            badgeC = surface;
            iconC = accent;
            pillFill = surface;
            pillText = onAccentSoft;
        } else {
            hero.setBackground(round(surface, 28, line, 1));
            titleC = ink;
            subC = ink2;
            badgeC = accentSoft;
            iconC = accent;
            pillFill = surface2;
            pillText = ink2;
        }
        heroTitle.setTextColor(titleC);
        heroSub.setTextColor(subC);
        glassesText.setTextColor(subC);
        lastTapText.setTextColor(subC);
        heroBadge.setBackground(oval(badgeC, 0, 0));
        heroIcon.setImageTintList(ColorStateList.valueOf(iconC));
        heroPill.setBackground(round(pillFill, 100, 0, 0));
        heroPill.setTextColor(pillText);
        styleSwitch(heroSwitch, onColour);
    }

    // ---- settings -------------------------------------------------------------------------------

    private View buildSettings() {
        LinearLayout page = vertical();
        page.setBackgroundColor(bg);
        page.addView(topBar("Settings", true, 0, null, null));
        divider(page, 0);
        LinearLayout col = vertical();
        col.setPadding(dp(16), 0, dp(16), dp(32));
        page.addView(scroller(col), new LinearLayout.LayoutParams(MATCH, 0, 1));

        sectionHead(col, "Tap behavior");
        LinearLayout c1 = card(col, 0);
        actRow = new Row(c1, "A tap starts", v -> pickAct());
        divider(c1, 20);
        afterDivider = c1.getChildAt(c1.getChildCount() - 1);
        afterRow = new Row(c1, "When you end Live", v -> pickAfter());
        divider(c1, 20);
        graceRow = new Row(c1, "After you pause music", v -> pickGrace());

        LinearLayout lock = vertical();
        sectionHead(lock, "Lock screen");
        LinearLayout c2 = card(lock, 0);
        extendRow = new Row(c2, "Extend Unlock", v -> openExtendUnlock());
        divider(c2, 20);
        pinDivider = c2.getChildAt(c2.getChildCount() - 1);
        pinRow = new Row(c2, "If your phone asks to unlock", v -> pickLocked());
        col.addView(lock);
        lockSection = lock;

        sectionHead(col, "Devices and reliability");
        LinearLayout c3 = card(col, 0);
        worksRow = new Row(c3, "Works with", v -> pickWorks());
        divider(c3, 20);
        batteryRow = new Row(c3, "Background running", v -> fixBattery());
        divider(c3, 20);
        Row bt = new Row(c3, "Bluetooth settings", v -> openPage(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        bt.value.setVisibility(View.GONE);

        sectionHead(col, "Troubleshooting");
        LinearLayout c4 = card(col, 0);
        lastTapRow = new Row(c4, "Last tap", null);
        divider(c4, 20);
        Row test = new Row(c4, "Test without the glasses", v -> testWithoutGlasses());
        test.value.setText("Opens Gemini after 10 seconds, so you can lock the phone first");
        divider(c4, 20);
        modeRow = new Row(c4, "Tap detection", v -> pickMode());

        // developer tools: tap the version 7 times
        devCard = vertical();
        sectionHead(devCard, "Developer");
        LinearLayout c5 = card(devCard, 0);
        LinearLayout sw = horizontal();
        sw.setMinimumHeight(dp(56));
        sw.setPadding(dp(20), dp(8), dp(12), dp(8));
        TextView swt = tv("Open Gemini when I tap", 16, ink, false);
        sw.addView(swt, new LinearLayout.LayoutParams(0, WRAP, 1));
        launchSwitch = new Switch(this);
        styleSwitch(launchSwitch, false);
        launchSwitch.setContentDescription("Open Gemini when I tap");
        launchSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (syncing) return;
            prefs.edit().putBoolean("launch", checked).apply();
            restartIfOn();
        });
        sw.addView(launchSwitch);
        c5.addView(sw);
        divider(c5, 20);
        Row logRow = new Row(c5, "Activity log", v -> {
            boolean showLog = logView.getVisibility() != View.VISIBLE;
            logView.setVisibility(showLog ? View.VISIBLE : View.GONE);
            refresh();
        });
        logToggle = logRow.value;
        divider(c5, 20);
        Row clear = new Row(c5, "Clear the log", v -> Events.clear());
        clear.value.setVisibility(View.GONE);
        divider(c5, 20);
        Row again = new Row(c5, "Show setup again", v -> {
            tryStart = 0;
            show(SETUP);
        });
        again.value.setVisibility(View.GONE);
        logView = tv("", 12, ink2, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(12), dp(12), dp(12), dp(12));
        logView.setBackground(round(surface2, 14, 0, 0));
        logView.setVisibility(View.GONE);
        devCard.addView(logView, lp(MATCH, WRAP, 12));
        col.addView(devCard);

        TextView version = tv("GlassTap 1.0", 13, ink2, false);
        version.setGravity(Gravity.CENTER);
        version.setPadding(0, dp(28), 0, dp(8));
        version.setOnClickListener(v -> {
            if (prefs.getBoolean("dev", false)) return;
            if (++versionTaps >= 7) {
                prefs.edit().putBoolean("dev", true).apply();
                Toast.makeText(this, "Developer options are on", Toast.LENGTH_SHORT).show();
                refresh();
            }
        });
        col.addView(version);
        return page;
    }

    private void refreshSettings() {
        boolean live = isLive();
        int grace = prefs.getInt("musicGrace", 30);
        actRow.value.setText(live ? "Gemini Live" : "A quick question");
        afterRow.row.setVisibility(live ? View.VISIBLE : View.GONE);
        afterDivider.setVisibility(live ? View.VISIBLE : View.GONE);
        afterRow.value.setText("home".equals(prefs.getString("afterLive", "home")) ? "Go to the home screen"
                : "Stay in Gemini");
        graceRow.value.setText("Taps control the music for " + graceLabel(grace));
        int lock = lockState();
        lockSection.setVisibility(live ? View.VISIBLE : View.GONE);
        extendRow.value.setText(lock == 0 ? "Your phone has no screen lock, so it isn't needed"
                : lock == 1 ? "Working: Live starts without unlocking"
                : lock == 2 ? "Set up, but your phone asked to unlock last time"
                : lock == 4 ? "Your phone asked to unlock. Set it up to skip unlocking"
                : "Not seen yet. Set it up to skip unlocking");
        extendRow.value.setTextColor(lock == 1 ? good : ink2);
        pinRow.row.setVisibility(lock == 0 ? View.GONE : View.VISIBLE);
        pinDivider.setVisibility(lock == 0 ? View.GONE : View.VISIBLE);
        pinRow.value.setText("unlock".equals(prefs.getString("locked", "assist")) ? "Unlock, then start Live"
                : "Ask a quick question instead");
        worksRow.value.setText(prefs.getBoolean("onlyGlasses", true) ? "Meta glasses only" : "Any Bluetooth headset");
        boolean free = batteryFree();
        batteryRow.value.setText(free ? "Battery allowed. Tap to check Autostart" : "Restricted. Tap to allow");
        batteryRow.value.setTextColor(free ? ink2 : warn);
        lastTapRow.value.setText(lastTapLabel());
        modeRow.value.setText(MODE_LABELS[Math.max(1, Math.min(4, prefs.getInt("mode", 4)))]);
        boolean dev = prefs.getBoolean("dev", false);
        devCard.setVisibility(dev ? View.VISIBLE : View.GONE);
        if (dev) {
            syncing = true;
            launchSwitch.setChecked(prefs.getBoolean("launch", true));
            syncing = false;
            boolean showLog = logView.getVisibility() == View.VISIBLE;
            logToggle.setText(showLog ? "Showing" : "Hidden");
            if (showLog) {
                String log = Events.text();
                logView.setText(log.isEmpty() ? "(nothing yet)" : log);
            }
        }
    }

    // ---- pickers --------------------------------------------------------------------------------

    private void pickAct() {
        picker("A tap starts", null, new String[][] {
            {"Gemini Live", "Recommended", "A back-and-forth conversation. Double-tap to end it."},
            {"A quick question", null, "Gemini answers one question, then closes."},
        }, isLive() ? 0 : 1, i -> {
            prefs.edit().putString("act", i == 0 ? "live" : "assist").apply();
            if (i == 0 && LiveWidget.boundId(this) == 0) setUpLive();
        });
    }

    private void pickAfter() {
        picker("When you end Live", "When you double-tap your glasses to end Gemini Live.", new String[][] {
            {"Go to the home screen", "Recommended", "Gemini closes when the phone is in your pocket, its screen is "
                    + "off or the lock screen shows. If you've unlocked it, whatever is on screen is left as it is."},
            {"Stay in Gemini", null, "Gemini stays open, with the conversation on screen."},
        }, "home".equals(prefs.getString("afterLive", "home")) ? 0 : 1,
                i -> prefs.edit().putString("afterLive", i == 0 ? "home" : "stay").apply());
    }

    private void pickGrace() {
        int g = prefs.getInt("musicGrace", 30);
        picker("After you pause music", "For a while after you pause, taps still play and pause the music. After that, taps go back to Gemini.",
                new String[][] {{"5 seconds", null, null}, {"30 seconds", "Recommended", null}, {"2 minutes", null, null}},
                g == 5 ? 0 : g == 120 ? 2 : 1,
                i -> prefs.edit().putInt("musicGrace", i == 0 ? 5 : i == 2 ? 120 : 30).apply());
    }

    private void pickLocked() {
        picker("If your phone asks to unlock",
                "This can happen after a restart, or when you haven't used your phone for a few hours.",
                new String[][] {
                    {"Unlock, then start Live", null, "Your phone asks for your fingerprint, face or PIN, then Live starts."},
                    {"Ask a quick question instead", null, "Gemini answers from the lock screen. Unlock for a conversation."},
                }, "unlock".equals(prefs.getString("locked", "assist")) ? 0 : 1,
                i -> prefs.edit().putString("locked", i == 0 ? "unlock" : "assist").apply());
    }

    private void pickWorks() {
        picker("Works with", "GlassTap rests while your glasses are away, so it uses almost no battery.",
                new String[][] {
                    {"Meta glasses only", "Recommended", "Wakes up when glasses with “Meta” in their name connect."},
                    {"Any Bluetooth headset", null, "Use this if your glasses' name doesn't include “Meta”."},
                }, prefs.getBoolean("onlyGlasses", true) ? 0 : 1, i -> {
                    prefs.edit().putBoolean("onlyGlasses", i == 0).apply();
                    restartIfOn();
                });
    }

    private void pickMode() {
        int m = Math.max(1, Math.min(4, prefs.getInt("mode", 4)));
        picker("Tap detection", "Change this only if your taps aren't being noticed.", new String[][] {
            {MODE_LABELS[4], "Recommended", "Works for most people."},
            {MODE_LABELS[3], null, "Try this if taps are missed now and then."},
            {MODE_LABELS[2], null, "Try this if taps stop working after a few minutes. Keeps audio running, "
                    + "so it uses a little more battery."},
            {MODE_LABELS[1], null, "Last resort. Keeps a sound running, so it uses more battery."},
        }, 4 - m, i -> {
            prefs.edit().putInt("mode", 4 - i).apply();
            restartIfOn();
        });
    }

    /** A small sheet with a title, an optional note and option cards; choosing one applies it and closes. */
    private void picker(String title, String note, String[][] options, int selected, IntConsumer pick) {
        if (openDialog != null) openDialog.dismiss();
        Dialog d = new Dialog(this);
        openDialog = d;
        d.setOnDismissListener(x -> {
            if (openDialog == d) openDialog = null;
        });
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout c = vertical();
        c.setPadding(dp(20), dp(22), dp(20), dp(12));
        c.setBackground(round(surface, 28, 0, 0));
        c.addView(tv(title, 20, ink, true));
        if (note != null) {
            TextView n = tv(note, 14, ink2, false);
            n.setPadding(0, dp(6), 0, dp(4));
            c.addView(n);
        }
        for (int i = 0; i < options.length; i++) {
            final int which = i;
            Choice ch = new Choice(c, options[i][0], options[i][1], options[i][2], v -> {
                pick.accept(which);
                d.dismiss();
                refresh();
            });
            ch.set(i == selected);
        }
        TextView cancel = tv("Cancel", 15, accent, true);
        cancel.setGravity(Gravity.CENTER);
        cancel.setMinHeight(dp(48));
        cancel.setPadding(dp(20), 0, dp(20), 0);
        cancel.setBackground(ripple(round(surface, 100, 0, 0), 100));
        cancel.setOnClickListener(v -> d.dismiss());
        LinearLayout.LayoutParams cl = lp(WRAP, WRAP, 8);
        cl.gravity = Gravity.END;
        c.addView(cancel, cl);
        ScrollView s = new ScrollView(this);
        s.addView(c);
        d.setContentView(s);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.setLayout(getResources().getDisplayMetrics().widthPixels - dp(32), WRAP);
        }
        d.show();
    }

    // ---- refresh --------------------------------------------------------------------------------

    private void refresh() {
        if (root == null || isFinishing() || isDestroyed()) return;
        if (screen == SETUP) refreshSetup();
        if (screen == HOME) refreshHome();
        if (screen == SETTINGS) refreshSettings();
    }

    // ---- parts ----------------------------------------------------------------------------------

    /** A setup checklist line: a tick or an empty ring, what is needed and why, and a button to do it. */
    private final class Step {
        final LinearLayout row;
        final FrameLayout mark;
        final ImageView tick;
        final TextView title, desc, action;

        Step(LinearLayout parent, String t, String d, View.OnClickListener l) {
            row = horizontal();
            row.setMinimumHeight(dp(64));
            row.setPadding(dp(18), dp(12), dp(14), dp(12));
            row.setOnClickListener(l);
            mark = new FrameLayout(MainActivity.this);
            tick = new ImageView(MainActivity.this);
            tick.setImageResource(R.drawable.ic_check);
            tick.setImageTintList(ColorStateList.valueOf(goodSoft));
            mark.addView(tick, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
            row.addView(mark, new LinearLayout.LayoutParams(dp(32), dp(32)));
            LinearLayout texts = vertical();
            texts.setPadding(dp(16), 0, dp(10), 0);
            title = tv(t, 16, ink, true);
            desc = tv(d, 14, ink2, false);
            texts.addView(title);
            texts.addView(desc);
            row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1));
            action = pill("", accentSoft, onAccentSoft, l);
            action.setMinHeight(dp(40));
            action.setPadding(dp(16), dp(8), dp(16), dp(8));
            row.addView(action);
            parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        void set(boolean done, boolean shown, String button) {
            row.setVisibility(shown ? View.VISIBLE : View.GONE);
            mark.setBackground(done ? oval(good, 0, 0) : oval(0, ink2, 2));
            tick.setVisibility(done ? View.VISIBLE : View.GONE);
            action.setText(button);
            action.setVisibility(done ? View.GONE : View.VISIBLE);
            row.setClickable(!done);
            row.setBackground(done ? null : ripple(new ColorDrawable(0), 0));
            title.setTextColor(done ? ink2 : ink);
            desc.setVisibility(done ? View.GONE : View.VISIBLE);
            row.setContentDescription(title.getText() + (done ? ". Done." : ". " + desc.getText()));
        }
    }

    /** A settings line: a title, its current value under it, and a chevron if it can be tapped. */
    private final class Row {
        final LinearLayout row;
        final TextView title, value;

        Row(LinearLayout parent, String t, View.OnClickListener l) {
            row = horizontal();
            row.setMinimumHeight(dp(64));
            row.setPadding(dp(20), dp(12), dp(12), dp(12));
            LinearLayout texts = vertical();
            title = tv(t, 16, ink, false);
            value = tv("", 14, ink2, false);
            value.setPadding(0, dp(2), 0, 0);
            texts.addView(title);
            texts.addView(value);
            row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1));
            if (l != null) {
                row.setOnClickListener(l);
                row.setBackground(ripple(new ColorDrawable(0), 0));
                icon(R.drawable.ic_chevron, ink2, 20, row);
            }
            parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
    }

    /** A selectable option card with a radio ring, a title, an optional badge and a description. */
    private final class Choice {
        final LinearLayout box;
        final FrameLayout ring;
        final View dot;
        final String label;
        TextView badgeView;

        Choice(LinearLayout parent, String t, String badge, String d, View.OnClickListener l) {
            label = d == null ? t + "." : t + ". " + d;
            box = horizontal();
            box.setMinimumHeight(dp(56));
            box.setPadding(dp(16), dp(14), dp(16), dp(14));
            box.setOnClickListener(l);
            ring = new FrameLayout(MainActivity.this);
            dot = new View(MainActivity.this);
            ring.addView(dot, new FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER));
            box.addView(ring, new LinearLayout.LayoutParams(dp(22), dp(22)));
            LinearLayout texts = vertical();
            texts.setPadding(dp(14), 0, 0, 0);
            LinearLayout head = horizontal();
            TextView tt = tv(t, 16, ink, true);
            head.addView(tt, new LinearLayout.LayoutParams(badge == null ? 0 : WRAP, WRAP, badge == null ? 1 : 0));
            if (badge != null) {
                TextView b = tv(badge, 12, onAccentSoft, true);
                b.setMaxLines(1);
                badgeView = b;
                b.setPadding(dp(8), dp(2), dp(8), dp(2));
                b.setBackground(round(accentSoft, 100, 0, 0));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(WRAP, WRAP);
                blp.leftMargin = dp(8);
                head.addView(b, blp);
            }
            texts.addView(head);
            if (d != null) texts.addView(tv(d, 14, ink2, false));
            box.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1));
            parent.addView(box, lp(MATCH, WRAP, 10));
        }

        void set(boolean selected) {
            box.setBackground(ripple(round(selected ? accentSoft : surface, 18, selected ? accent : line,
                    selected ? 2 : 1), 18));
            ring.setBackground(oval(0, selected ? accent : ink2, 2));
            dot.setBackground(oval(accent, 0, 0));
            dot.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            if (badgeView != null) {
                badgeView.setBackground(round(selected ? accent : accentSoft, 100, 0, 0));
                badgeView.setTextColor(selected ? onAccent : onAccentSoft);
            }
            box.setSelected(selected);
            box.setContentDescription(label + (selected ? " Selected." : ""));
        }
    }
}
