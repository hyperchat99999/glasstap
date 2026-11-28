package local.glassestap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** After the phone restarts, turn GlassTap back on if it was on (it then rests until the glasses connect). */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!c.getSharedPreferences(TapService.PREFS, Context.MODE_PRIVATE).getBoolean("on", false)) return;
        try {
            c.startForegroundService(new Intent(c, TapService.class).setAction(TapService.ACTION_START));
            Events.add("Phone restarted; GlassTap is back on");
        } catch (RuntimeException e) {
            Events.add("Phone restarted, but Android didn't let GlassTap start: " + e);
        }
    }
}
