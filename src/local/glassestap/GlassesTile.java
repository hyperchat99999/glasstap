package local.glassestap;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile: shows whether GlassTap is on (and what it is doing) and turns it on or off. */
public class GlassesTile extends TileService {

    private static GlassesTile shown; // the tile while the Quick Settings panel is open

    /** Redraw the tile now if the panel is open (it is redrawn anyway each time the panel opens). Main thread. */
    static void refresh(Context c) {
        if (shown != null) shown.update();
    }

    @Override
    public void onStartListening() {
        shown = this;
        update();
    }

    @Override
    public void onStopListening() {
        if (shown == this) shown = null;
    }

    @Override
    public void onDestroy() {
        if (shown == this) shown = null;
        super.onDestroy();
    }

    @Override
    public void onClick() {
        SharedPreferences p = getSharedPreferences(TapService.PREFS, MODE_PRIVATE);
        boolean on = p.getBoolean("on", false) && TapService.running; // Android may have stopped it
        if (!on && !p.getBoolean("setupDone", false)) {
            openApp(); // finish setting up first
            return;
        }
        if (on) {
            p.edit().putBoolean("on", false).apply();
            if (TapService.running) stopService(new Intent(this, TapService.class));
        } else {
            p.edit().putBoolean("on", true).apply();
            try {
                startForegroundService(new Intent(this, TapService.class).setAction(TapService.ACTION_START));
            } catch (RuntimeException e) {
                Events.add("Quick Settings couldn't turn GlassTap on (" + e.getClass().getSimpleName() + "); opening the app");
                openApp(); // the app turns it on when it opens
            }
        }
        update();
    }

    private void openApp() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 2, i,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            } else {
                startActivityAndCollapseOld(i);
            }
        } catch (RuntimeException e) {
            Events.add("Quick Settings couldn't open the app: " + e.getClass().getSimpleName());
        }
    }

    @SuppressWarnings("deprecation")
    private void startActivityAndCollapseOld(Intent i) {
        startActivityAndCollapse(i); // Android 13
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = getSharedPreferences(TapService.PREFS, MODE_PRIVATE).getBoolean("on", false) && TapService.running;
        String phase = TapService.running ? TapService.phase : "off";
        String sub;
        if (!on) {
            sub = "Off";
        } else if ("away".equals(phase)) {
            sub = "Waiting for glasses";
        } else if ("live".equals(phase)) {
            sub = "Live is on";
        } else if ("gemini".equals(phase) || "starting".equals(phase)) {
            sub = "Gemini is open";
        } else if ("busy".equals(phase)) {
            sub = "Paused for audio";
        } else if ("ready".equals(phase)) {
            sub = "Ready";
        } else {
            sub = "On";
        }
        t.setLabel("GlassTap");
        t.setSubtitle(sub);
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setIcon(Icon.createWithResource(this, R.drawable.ic_glasses));
        t.updateTile();
    }
}
