package local.glassestap;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** In-memory event log (nothing is written to storage) mirrored to logcat under one tag. */
final class Events {
    static final String TAG = "GlassesTap";
    private static final int MAX = 80;
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Runnable listener;
    private static final SimpleDateFormat STAMP = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US); // used under the lock

    private Events() {}

    static synchronized void add(String msg) {
        Log.i(TAG, msg);
        String stamp = STAMP.format(new Date());
        lines.addFirst(stamp + "  " + msg);
        while (lines.size() > MAX) lines.removeLast();
        Runnable l = listener;
        if (l != null) {
            main.removeCallbacks(l); // one refresh for a burst of lines
            main.post(l);
        }
    }

    static synchronized String text() {
        return String.join("\n", lines);
    }

    static synchronized void clear() {
        lines.clear();
        Runnable l = listener;
        if (l != null) {
            main.removeCallbacks(l); // one refresh for a burst of lines
            main.post(l);
        }
    }

    /** Tells the app screen something changed without adding a log line. */
    static synchronized void ping() {
        Runnable l = listener;
        if (l != null) {
            main.removeCallbacks(l); // one refresh for a burst of lines
            main.post(l);
        }
    }

    static synchronized void listen(Runnable r) {
        if (listener != null) main.removeCallbacks(listener);
        listener = r;
    }
}
