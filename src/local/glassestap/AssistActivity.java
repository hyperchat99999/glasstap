package local.glassestap;

import android.app.Activity;
import android.app.KeyguardManager;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Invisible screen that asks Android to show the phone's assistant (Gemini), the same thing a long press of the
 * power button does. Activity.showAssist only works for the visible, focused, top activity, so the service opens
 * this transparent screen first and it asks once it has focus.
 *
 * It then stays, hidden under Gemini, as the app's way of knowing when Gemini is finished: Gemini's own microphone
 * use is not visible to ordinary apps, but when Gemini closes, focus comes back here (or this screen is stopped
 * because the user went elsewhere). Either way it tells the service, which may then re-arm, and closes.
 */
public class AssistActivity extends Activity {
    static final String ACTION_DONE = "local.glassestap.ASSIST_DONE";
    static final String ACTION_OPENED = "local.glassestap.ASSIST_OPENED";
    private static final long NO_SHOW_MS = 4000;   // Gemini never covered us: give up
    private static final long MAX_MS = 5 * 60_000; // safety net
    /** When this screen last opened or got a follow-up tap (elapsedRealtime): lets the service spot a blocked launch. */
    static volatile long seenAt;

    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean asked;
    private boolean covered;
    private boolean done;
    private long askedAt;
    private boolean live;
    private long createdAt;
    private long unlockBy; // elapsedRealtime (counts sleep): an unlock after this is too late to start Live
    private AppWidgetHost host;
    private AppWidgetHostView widget;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        seenAt = SystemClock.elapsedRealtime();
        createdAt = seenAt;
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        h.postDelayed(() -> finishWith("still open after 5 minutes"), MAX_MS);
        live = "live".equals(getSharedPreferences(TapService.PREFS, MODE_PRIVATE)
                .getString("act", TapService.DEFAULT_ACT));
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (live && km != null && km.isKeyguardLocked()) {
            // Google only runs Live on an unlocked phone (it waits behind the lock screen otherwise).
            // isDeviceLocked() is false when the lock screen shows but needs no PIN (for example Extend Unlock with the
            // glasses as a trusted device); then dismissing it is silent and Live can start hands-free.
            boolean needsPin = km.isDeviceLocked();
            if (!needsPin || "unlock".equals(getSharedPreferences(TapService.PREFS, MODE_PRIVATE).getString("locked", "assist"))) {
                Events.add(needsPin ? "Phone is locked: showing the unlock screen, then starting Gemini Live"
                        : "Lock screen is up but no PIN is needed (trusted device): clearing it and starting Gemini Live");
                km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override
                    public void onDismissSucceeded() {
                        if (gone()) return;
                        if (SystemClock.elapsedRealtime() > unlockBy) {
                            finishWith("unlocked too late; not starting Live"); // phone slept at the unlock screen
                            return;
                        }
                        unlockBy = 0; // unlocked in time
                        if (glassesLeft()) {
                            finishWith("the glasses disconnected before the unlock"); // don't start Live on the phone
                            return;
                        }
                        Events.add("Unlocked; starting Gemini Live");
                        if (!startLive()) fallBack("Live unavailable after unlock");
                    }

                    @Override
                    public void onDismissCancelled() {
                        if (!gone()) finishWith("unlock cancelled");
                    }

                    @Override
                    public void onDismissError() {
                        if (!gone()) finishWith("unlock screen could not be shown");
                    }
                });
                // Not unlocked within 30 s (phone put away): give up, so the next tap works again.
                unlockBy = SystemClock.elapsedRealtime() + 30_000;
                h.postDelayed(() -> {
                    if (!gone() && live && widget == null && !asked) finishWith("unlock timed out");
                }, 30_000);
                return;
            }
            Events.add("Phone is locked and Gemini Live needs unlocking, so opening the normal assistant (tap again to follow up)");
            live = false;
        }
        if (live && startLive()) return;
        live = false;
        // If focus never arrives (for example behind the lock screen), try anyway after a moment.
        h.postDelayed(() -> ask("no focus after 1.5 s"), 1500);
    }

    // ---- Live ---------------------------------------------------------------------------------

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    /** A glasses tap whose glasses have since disconnected. */
    private boolean glassesLeft() {
        return getIntent().getBooleanExtra("glasses", false)
                && (TapService.goneAt > createdAt || TapService.glassesName(this) == null);
    }

    private boolean gone() {
        return done || isFinishing() || isDestroyed();
    }

    /** Live didn't work out: drop the widget and open the normal assistant instead. */
    private void fallBack(String why) {
        releaseHost();
        live = false;
        if (hasWindowFocus()) {
            ask(why);
        } else {
            h.postDelayed(() -> ask(why + ", no focus after 1.5 s"), 1500); // or onWindowFocusChanged asks first
        }
    }

    private void releaseHost() {
        if (host != null) {
            try {
                host.stopListening();
            } catch (RuntimeException ignored) {
            }
            host = null;
        }
    }

    private boolean startLive() {
        int id = LiveWidget.boundId(this);
        if (id == 0) {
            Events.add("The Live button isn't set up yet (open the app, \"Set up Gemini Live\"); opening the normal assistant");
            return false;
        }
        try {
            AppWidgetProviderInfo info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id);
            if (info == null) return false;
            host = new AppWidgetHost(getApplicationContext(), LiveWidget.HOST_ID);
            host.startListening();
            widget = host.createView(this, id, info);
            widget.setAlpha(0f); // never seen; it only has to exist so its button can be pressed
            FrameLayout root = new FrameLayout(this);
            root.addView(widget, new FrameLayout.LayoutParams(dp(LiveWidget.W_DP), dp(LiveWidget.H_DP)));
            setContentView(root);
        } catch (RuntimeException e) {
            Events.add("Could not load Gemini's widget (" + e + "); opening the normal assistant");
            releaseHost();
            return false;
        }
        h.postDelayed(() -> pressLive(0), 300);
        return true;
    }

    private void pressLive(int attempt) {
        if (gone()) return;
        View button = LiveWidget.findLive(widget);
        if (button != null && glassesLeft()) {
            finishWith("the glasses disconnected before Live started"); // don't start Live on the phone
            return;
        }
        if (button != null) {
            boolean ok = button.performClick();
            Events.add("Pressed Gemini's \"" + LiveWidget.label(button) + "\" button" + (attempt > 0 ? " (after " + (attempt * 300) + " ms)" : "")
                    + (ok ? "" : ", but it did not respond; opening the normal assistant"));
            if (!ok) {
                fallBack("Live button did not respond");
                return;
            }
            asked = true;
            askedAt = SystemClock.elapsedRealtime();
            h.postDelayed(() -> finishWith("Live started"), 3000);
            return;
        }
        if (attempt >= 16) {
            Events.add("No Live button in Gemini's widget (" + LiveWidget.describe(widget) + "); opening the normal assistant");
            fallBack("Live button missing");
            return;
        }
        h.postDelayed(() -> pressLive(attempt + 1), 300);
    }

    /** Another tap while Gemini is still open: come back to the top and ask again (a follow-up turn). */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        seenAt = SystemClock.elapsedRealtime();
        if (live) {
            if (unlockBy > 0 && SystemClock.elapsedRealtime() > unlockBy) {
                finishWith("unlock timed out (phone slept); tap again"); // the 30 s timer doesn't run in deep sleep
                return;
            }
            Events.add("Tap while Live is starting; ignored");
            return;
        }
        h.removeCallbacksAndMessages(null);
        asked = false;
        covered = false;
        Events.add("Follow-up: asking the assistant again");
        h.postDelayed(() -> ask("follow-up, no focus after 1.5 s"), 1500);
        h.postDelayed(() -> finishWith("still open after 5 minutes"), MAX_MS);
        if (hasWindowFocus()) h.post(() -> ask("follow-up"));
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (live) return; // Live mode ends through pressLive / onStop, not focus
        if (!asked) {
            if (hasFocus && !live) h.post(() -> ask("focused"));
            return;
        }
        if (!hasFocus) {
            covered = true;
        } else if (covered || SystemClock.elapsedRealtime() - askedAt > 1500) {
            finishWith("Gemini closed");
        }
    }

    private void ask(String when) {
        if (asked || gone()) return;
        asked = true;
        askedAt = SystemClock.elapsedRealtime();
        // The system passes these with a power-button long press (AssistUtils: "invocation_type", 6 = power button
        // long press); the assistant uses them to decide whether to start listening. -1 sends no extras.
        int type = getSharedPreferences(TapService.PREFS, MODE_PRIVATE).getInt("itype", 6);
        Bundle args = null;
        if (type >= 0) {
            args = new Bundle();
            args.putInt("invocation_type", type);
            args.putLong(Intent.EXTRA_TIME, SystemClock.uptimeMillis());
            args.putBoolean(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, false);
        }
        boolean ok = showAssist(args);
        Events.add("Asked Android to show the assistant (" + when + ", type " + type + "): " + (ok ? "accepted" : "REFUSED"));
        if (!ok) {
            finishWith("assistant refused");
            return;
        }
        if (TapService.running) {
            try {
                startService(new Intent(this, TapService.class).setAction(ACTION_OPENED));
            } catch (RuntimeException e) {
                Events.add("Could not tell the service Gemini opened: " + e);
            }
        }
        h.postDelayed(() -> {
            if (!covered) finishWith("Gemini did not appear");
        }, NO_SHOW_MS);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (live && widget != null && !asked) {
            finishWith("left before Live started"); // don't press Live behind the user's back later
            return;
        }
        if (!asked) return;
        if (live) {
            finishWith("Live started");
            return;
        }
        if (!covered) {
            finishWith("left before Gemini appeared");
        } else {
            // Either Gemini fully covers us or the user went elsewhere (which also closes Gemini). We can't tell
            // which, so assume Gemini is done after a while unless focus comes back sooner.
            h.postDelayed(() -> finishWith("hidden for 20 s"), 20_000);
        }
    }

    private void finishWith(String why) {
        if (notifyDone(why)) finish();
    }

    /** Tells the service this screen is done (once); without it the service would wait for Gemini forever. */
    private boolean notifyDone(String why) {
        if (done) return false;
        done = true;
        h.removeCallbacksAndMessages(null);
        if (TapService.running) {
            try {
                startService(new Intent(this, TapService.class).setAction(ACTION_DONE).putExtra("why", why));
            } catch (RuntimeException e) {
                Events.add("Could not tell the service Gemini is done: " + e);
            }
        }
        return true;
    }

    @Override
    protected void onDestroy() {
        notifyDone("closed"); // e.g. Back pressed: still let the service move on
        h.removeCallbacksAndMessages(null);
        releaseHost();
        super.onDestroy();
    }
}
