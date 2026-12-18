package local.glassestap;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Holds the glasses' tap button by being the phone's current media player, then opens Gemini voice
 * when a tap arrives. Four arming styles (tests 1-4) exist so we can learn which one the glasses need:
 *  1 a faint tone on loop, shown as playing (same situation as YouTube playing: known to receive taps)
 *  2 silence on loop, shown as playing
 *  3 1.5 s of silence once, shown as playing
 *  4 1.5 s of silence once, shown as paused (the default: works with Ray-Ban Meta glasses)
 */
public class TapService extends Service {
    static final String ACTION_START = "local.glassestap.START";
    static final String ACTION_STOP = "local.glassestap.STOP";
    static final String ACTION_FIRE = "local.glassestap.FIRE";
    static final String PREFS = "gt";
    /**
     * "assist" = open AssistActivity, which calls Activity.showAssist (the power-button route to the default assistant).
     * Intent routes tried on 2026-11-27 (iQOO 15, Google app): VOICE_COMMAND and VOICE_SEARCH_HANDS_FREE are refused for
     * ordinary apps ("THIRD_PARTY ... not authorized"); ASSIST opens the Google home screen; VOICE_ASSIST opens the old
     * Google voice search, not Gemini; Samsung's AI_ASSIST reaches GeminiGatewayActivity but it wants a deep link.
     */
    static final String DEFAULT_ACT = "assist";
    private static final String CHANNEL = "ready";
    private static final long QUIET_MS = 4000;        // audio and mic both idle this long before re-arming
    private static final long LAUNCH_SETTLE_MS = 6000; // give Gemini time to grab the mic before judging "quiet"
    private static final long LOCK_SURE_MS = 30_000;   // screen off this long: the phone is surely locked by now
    private static final long CONNECT_QUIET_MS = 4000; // ignore taps this long after the glasses connect

    static volatile boolean running;
    static volatile String status = "Off";
    /** For the app screen: off, ready, test, busy, starting, live, gemini or fire. */
    static volatile String phase = "off";
    /** When the screen last turned off (elapsedRealtime), 0 if not seen. */
    static volatile long screenOffAt;
    /** The user unlocked since the last "needed the PIN" was counted. */
    static volatile boolean unlockedSincePin = true;
    /** When the last tap arrived (wall clock), for the app screen. */
    static volatile long lastTapAt;
    /** When the glasses last disconnected (elapsedRealtime), so a pending unlock-then-Live can be dropped. */
    static volatile long goneAt;

    private final Handler h = new Handler(Looper.getMainLooper());
    private AudioManager am;
    private PowerManager pm;
    private PowerManager.WakeLock pocket; // screen off while the phone is covered (in a pocket), as during a call
    private boolean pocketWanted;         // a glasses tap is starting Live: turn the pocket guard on once it runs
    private NotificationManager nm;
    private MediaSession session;
    private MediaPlayer player;
    private AudioFocusRequest focusRequest;
    private int mode = 4;
    private boolean launch;
    private boolean armed;
    private boolean yielded;
    private boolean assistantOpen; // AssistActivity is waiting under Gemini
    private boolean liveLaunch;    // the last launch was Gemini Live (it holds the audio until it ends)
    private boolean liveActive;    // Live was started and we have not re-armed since
    private boolean unlockedDuringLive; // user unlocked the phone after Live started (may be in another app)
    private boolean callOnGlasses; // the phone's call audio (Live runs as a call) is on the glasses
    private long hangupAt;         // when the glasses' double-tap hang-up was seen
    private int liveRetries;       // times the audio was taken again because Live came back after a hang-up
    private int denials;           // audio refused this many times in a row (another app holding it)
    private long leaveAt;          // hang-up seen: go to the home screen once Live has let go of the call audio
    private long nudgedAt;         // last audio, mic or mode change
    private PowerManager.WakeLock rearmLock; // keeps the CPU up for the quiet countdown, so re-arming isn't missed
    private AlarmManager alarms;
    private boolean retrySet;      // the retry alarm is set
    private int liveMode = -1;     // the phone's audio mode while Live runs (7 on Android 17); -1 = not seen yet
    private boolean resting;       // no glasses connected: holding nothing until they come back
    private boolean sawMedia;      // music or a video played while we were stepped aside
    private long lastTap;
    private long ignoreTapsUntil;  // just after the glasses connect (they may send a "play" of their own)
    private long launchedAt;
    private long quietSince;
    private String lastPlayers = "";
    private String lastMic = "";
    private String lastWait = "";

    static String modeName(int m) {
        switch (m) {
            case 1: return "faint tone on loop, shown as playing";
            case 2: return "silence on loop, shown as playing";
            case 3: return "short silence, shown as playing";
            default: return "short silence, shown as paused";
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        am = getSystemService(AudioManager.class);
        pm = getSystemService(PowerManager.class);
        alarms = getSystemService(AlarmManager.class);
        nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "GlassTap ready", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        session = new MediaSession(this, "GlassesTap");
        session.setCallback(callback, h);
        session.setSessionActivity(PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "GlassTap")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Tap your glasses to talk to Gemini")
                .build());

        am.registerAudioPlaybackCallback(playbackCallback, h);
        am.registerAudioRecordingCallback(recordingCallback, h);
        am.registerAudioDeviceCallback(deviceCallback, h);
        callOnGlasses = isGlasses(am.getCommunicationDevice());
        am.addOnCommunicationDeviceChangedListener(getMainExecutor(), commListener);
        am.addOnModeChangedListener(getMainExecutor(), modeListener);
        IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        screen.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, screen, Context.RECEIVER_NOT_EXPORTED);
        registerReceiver(scoReceiver, new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                Context.RECEIVER_NOT_EXPORTED);
        running = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (AssistActivity.ACTION_DONE.equals(action)) {
            h.removeCallbacks(rearmAfterTalk);
            if ("Live started".equals(intent.getStringExtra("why")) && (!armed || resting)) {
                Events.add("Gemini Live started (GlassTap isn't holding the tap button right now)");
                liveLaunch = false;
                pocketOff();
                stopChime();
                if (resting && SystemClock.elapsedRealtime() - launchedAt < 30_000) {
                    h.removeCallbacks(endStrayLive);
                    h.postDelayed(endStrayLive, 1500); // once Live has taken its audio
                }
            } else if ("Live started".equals(intent.getStringExtra("why"))) {
                // Give Live the full settle time from the press (an unlock can take a while), and watch for the
                // glasses hanging up.
                liveActive = true;
                launchedAt = SystemClock.elapsedRealtime();
                quietSince = 0;
                callOnGlasses = isGlasses(am.getCommunicationDevice());
                // Live switches the phone into its call mode a moment after this, so usually this is still -1 and
                // modeListener fills it in.
                liveMode = liveModeCandidate(am.getMode()) ? am.getMode() : -1;
                if (liveMode != -1) pocketSoon();
                if (chimeFor != 0) { // Live is up: its chime comes within a few seconds now
                    h.removeCallbacks(stopChimeLater);
                    h.postDelayed(stopChimeLater, 10_000);
                }
                setStatus("live", "Gemini Live is on · double-tap your glasses to end");
            } else {
                liveLaunch = false;
                pocketOff();
                stopChime();
                if (yielded) setStatus("settling", "Getting ready for the next tap");
            }
            if (assistantOpen) {
                assistantOpen = false;
                Events.add("Gemini finished (" + intent.getStringExtra("why") + ")");
            }
            nudgeWatch();
            boolean on = prefs().getBoolean("on", false);
            if (!on && !armed && !yielded) stopSelf(); // the "try it" test is over
            return on ? START_STICKY : START_NOT_STICKY;
        }
        if (AssistActivity.ACTION_OPENED.equals(action)) {
            // The normal assistant opened (also when Live fell back to it, e.g. on a locked phone): follow-up taps
            // work the normal way.
            liveLaunch = false;
            pocketOff();
            stopChime();
            if (yielded) setStatus("gemini", "Gemini is listening");
            return prefs().getBoolean("on", false) ? START_STICKY : START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            prefs().edit().putBoolean("on", false).apply();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!goForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        readPrefs();
        if (ACTION_FIRE.equals(action)) {
            int delay = intent.getIntExtra("delay", 10);
            if (delay > 0) Events.add("Launch test: Gemini opens in " + delay + " s. Go to the home screen or lock the phone now.");
            h.postDelayed(() -> {
                launchGemini(delay + "-second test");
                h.postDelayed(() -> {
                    if (!prefs().getBoolean("on", false)) stopSelf();
                }, 1500);
            }, delay * 1000L);
            boolean on = prefs().getBoolean("on", false);
            if (!on) setStatus("fire", "Opening Gemini in " + delay + " seconds");
            return on ? START_STICKY : START_NOT_STICKY;
        }
        if (intent == null && !prefs().getBoolean("on", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (glassesName(this, !armed || resting) == null) {
            rest("no glasses connected");
            return START_STICKY;
        }
        if (intent != null && armed && yielded && !resting) {
            // Gemini, a call or music is using the audio: re-arming now would cut it off. The new settings apply
            // when we re-arm after it.
            Events.add("Settings saved; they apply once the current audio is finished");
            return START_STICKY;
        }
        wakeUp(intent == null ? "restarted by Android" : "turned on or settings changed");
        return START_STICKY;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void readPrefs() {
        mode = prefs().getInt("mode", 4);
        launch = prefs().getBoolean("launch", true);
    }

    private boolean goForeground() {
        try {
            startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            return true;
        } catch (RuntimeException e) {
            try {
                startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                Events.add("Started in the foreground as a connected-device service (" + e.getClass().getSimpleName() + ")");
                return true;
            } catch (RuntimeException e2) {
                Events.add("Could not start in the foreground: " + e2);
                return false;
            }
        }
    }

    private Notification buildNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent off = PendingIntent.getService(this, 1,
                new Intent(this, TapService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Action offAction = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Turn off", off).build();
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("GlassTap")
                .setContentText(status)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(offAction)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0))
                .build();
    }

    private void setStatus(String newPhase, String s) {
        if (newPhase.equals(phase) && s.equals(status)) return;
        phase = newPhase;
        status = s;
        nm.notify(1, buildNotification());
        GlassesTile.refresh(this);
        Events.ping();
    }

    // ---- arming -------------------------------------------------------------------------------

    private AudioAttributes attrs() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    private void arm(String why) {
        pocketOff();
        stopChime();
        h.removeCallbacks(leaveLater);
        releaseRearm();
        if (glassesName(this, !armed || resting) == null) {
            rest("no glasses connected");
            return;
        }
        resting = false;
        h.removeCallbacks(watch);
        h.removeCallbacks(rearmAfterTalk);
        h.removeCallbacks(finishLive);
        h.removeCallbacks(checkLiveGone);
        h.removeCallbacks(releaseFocus);
        liveActive = false;
        liveLaunch = false;
        yielded = false;
        lastWait = "";
        stopPlayer();
        long sinceHangup = SystemClock.elapsedRealtime() - hangupAt;
        if (hangupAt == 0 || sinceHangup > 10_000) { // Live is over: forget its audio mode (an app call may use it)
            hangupAt = 0;
            liveMode = -1;
        }
        boolean focus = am.requestAudioFocus(focus()) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!focus) {
            // Another app (a call, an alarm) won't let go of the audio: without it the taps don't reach us, so don't
            // claim to be ready; wait for it to finish and try again, a little later each time.
            denials++;
            waitQuietly("Couldn't get the audio (" + why + "): another app is holding it; waiting for it to finish");
            retryIn(1000); // the first look, even if the phone sleeps first
            return;
        }
        denials = 0;
        setState(mode == 4 ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING);
        session.setActive(true);
        boolean played = startPlayer();
        armed = true;
        Events.add("Armed (" + why + "): test " + mode + " = " + modeName(mode)
                + "; focus granted"
                + "; audio " + (played ? "started" : "FAILED")
                + "; Bluetooth audio " + a2dpNames()
                + "; open Gemini on tap " + (launch ? "ON" : "off"));
        setStatus(launch ? "ready" : "test", launch ? "Ready · tap your glasses to talk to Gemini"
                : "Recording taps only (Gemini won't open)");
    }

    private AudioFocusRequest focus() {
        if (focusRequest == null) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs())
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusListener, h)
                    .build();
        }
        return focusRequest;
    }

    /** Something is using the audio or the mic right now: music, navigation, an alarm, a call, Gemini. */
    private boolean busyNow() {
        return am.getMode() != AudioManager.MODE_NORMAL || assistantOpen
                || am.getActivePlaybackConfigurations().size() > (player != null ? 1 : 0)
                || (player == null && am.isMusicActive())
                || !am.getActiveRecordingConfigurations().isEmpty();
    }

    /** Step aside without having been asked: wait (the watch loop) until the audio and mic are quiet, then arm. */
    private void waitQuietly(String log) {
        h.removeCallbacks(watch);
        stopPlayer();
        liveActive = false;
        liveLaunch = false;
        armed = true;
        yielded = true;
        sawMedia = otherMediaPlaying();
        quietSince = 0;
        lastWait = "";
        setState(PlaybackState.STATE_PAUSED);
        Events.add(log);
        setStatus("busy", "Paused while other audio plays");
        h.postDelayed(watch, 1000);
    }

    /**
     * Get ready for taps, unless something is using the audio right now (music through the glasses that just
     * connected, a call): then wait for it to finish, the same way as after stepping aside, instead of cutting it off.
     */
    private void wakeUp(String why) {
        if (glassesName(this, !armed || resting) == null) {
            rest("no glasses connected");
            return;
        }
        if (!busyNow()) {
            arm(why);
            return;
        }
        resting = false;
        h.removeCallbacks(rearmAfterTalk);
        h.removeCallbacks(finishLive);
        h.removeCallbacks(checkLiveGone);
        h.removeCallbacks(releaseFocus);
        if (focusRequest != null) am.abandonAudioFocusRequest(focusRequest); // (e.g. still held after a disconnect)
        // The media session stays as it was (inactive after resting), so taps keep going to whatever is playing.
        waitQuietly("Ready (" + why + "), but other audio or the mic is in use, so waiting for it to finish first");
    }

    private void setState(int state) {
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(state, 0, 1.0f)
                .build());
    }

    private boolean startPlayer() {
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setAudioAttributes(attrs());
            try (AssetFileDescriptor afd = getResources().openRawResourceFd(mode == 1 ? R.raw.tone : R.raw.silence)) {
                mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            }
            mp.setLooping(mode <= 2);
            mp.setOnCompletionListener(p -> {
                if (player == p) {
                    p.release();
                    player = null;
                    Events.add("Short silence finished; waiting for a tap");
                }
            });
            mp.setOnErrorListener((p, what, extra) -> {
                Events.add("Player error " + what + "/" + extra);
                return false;
            });
            mp.prepare();
            mp.start();
            player = mp;
            return true;
        } catch (Exception e) {
            mp.release();
            Events.add("Audio failed: " + e);
            return false;
        }
    }

    private void stopPlayer() {
        MediaPlayer p = player;
        player = null;
        if (p != null) {
            try {
                p.stop();
            } catch (IllegalStateException ignored) {
                // already stopped
            }
            p.release();
        }
    }

    /** Get out of the way while something else (Gemini, music, a call) uses audio; re-arm once all is quiet. */
    private void yieldTo(String why) {
        if (!armed) return;
        if (yielded) {
            if (SystemClock.elapsedRealtime() - launchedAt < 1500) { // a tap while Gemini was already open
                quietSince = 0;
                h.removeCallbacks(watch);
                h.postDelayed(watch, 1000);
                setStatus(liveLaunch ? "starting" : "gemini", liveLaunch ? "Starting Gemini Live" : "Gemini is listening");
            }
            return;
        }
        h.removeCallbacks(rearmAfterTalk);
        yielded = true;
        sawMedia = false;
        stopPlayer();
        setState(PlaybackState.STATE_PAUSED);
        Events.add("Stepped aside: " + why);
        if (SystemClock.elapsedRealtime() - launchedAt < 1500) {
            setStatus(liveLaunch ? "starting" : "gemini", liveLaunch ? "Starting Gemini Live" : "Gemini is listening");
        } else {
            setStatus("busy", "Paused while other audio plays");
        }
        quietSince = 0;
        h.removeCallbacks(watch);
        h.postDelayed(watch, 1000);
    }

    private final Runnable watch = new Runnable() {
        @Override
        public void run() {
            if (!yielded || !running) return;
            long now = SystemClock.elapsedRealtime();
            if (assistantOpen && ((AssistActivity.seenAt < launchedAt && now - launchedAt > 5000)
                    || now - launchedAt > 6 * 60_000)) {
                assistantOpen = false;
                liveLaunch = false;
                pocketOff();
                stopChime();
                Events.add("Gemini's screen never opened or never reported back; getting ready again");
            }
            boolean mic = !am.getActiveRecordingConfigurations().isEmpty();
            boolean audio = !am.getActivePlaybackConfigurations().isEmpty() || am.isMusicActive();
            boolean settling = launchedAt > 0 && now - launchedAt < LAUNCH_SETTLE_MS;
            // Live (and any phone call) keeps the phone out of normal audio mode for its whole length, even when
            // paused or silent; re-arming then would take the audio and end it.
            boolean call = am.getMode() != AudioManager.MODE_NORMAL;
            if (otherMediaPlaying()) sawMedia = true;
            // After music or a video, wait longer: a paused song or podcast should still resume with a tap for a
            // while (the tap goes to the music app as long as we are stepped aside).
            long need = (sawMedia ? musicGraceMs() : QUIET_MS) + Math.min(denials, 6) * 10_000L;
            String wait = assistantOpen ? "Gemini open" : call ? "call or Live in progress" : mic ? "mic in use"
                    : audio ? "audio playing" : settling ? "Gemini starting" : "";
            if (!wait.equals(lastWait)) {
                lastWait = wait;
                Events.add(wait.isEmpty() ? "All quiet; re-arming in " + need / 1000 + " s" : "Waiting: " + wait);
            }
            if (!wait.isEmpty()) {
                quietSince = 0;
            } else if (quietSince == 0) {
                quietSince = now;
            }
            if (quietSince > 0 && now - quietSince >= need) {
                arm("audio and mic quiet");
                return;
            }
            // Busy: look again in 15 s (playback, mic and audio-mode changes look sooner, see nudgeWatch); right
            // after a launch, at the end of the settle time and then every second for a while, in case Gemini's
            // screen never appears. Quiet: wake exactly when the quiet time is up.
            boolean tail = audio && am.getActivePlaybackConfigurations().isEmpty(); // only isMusicActive() says busy
            long next = quietSince > 0 ? quietSince + need - now
                    : settling ? LAUNCH_SETTLE_MS - (now - launchedAt)
                    : now - launchedAt < 10_000 || (tail && now - nudgedAt < 20_000) ? 1000 : 15_000;
            // Counting down (or music just stopping) with the screen off: keep the CPU up until the next look
            // (at most about 2 minutes), or deep sleep could skip the re-arm and the next tap would resume the
            // paused music. Not while another app refuses us the audio, which could last indefinitely.
            boolean counting = quietSince > 0 || (tail && now - nudgedAt < 20_000);
            if (counting && denials == 0) holdForRearm(next + 2000);
            else releaseRearm();
            // After a refusal: no wake lock (it may go on for long), but a wake-up alarm for the next look, so deep
            // sleep can't stall the retry either. Android may run it a little late; that's fine here.
            if (denials > 0 && (counting || settling)) retryIn(Math.max(250, next));
            h.postDelayed(this, Math.max(250, next));
        }
    };

    private final AlarmManager.OnAlarmListener retryAlarm = () -> {
        retrySet = false;
        if (!running || resting) return;
        h.removeCallbacks(this.watch);
        this.watch.run();
    };

    private void retryIn(long ms) {
        if (alarms != null) {
            retrySet = true;
            alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ms, "GlassesTap:retry",
                    retryAlarm, h);
        }
    }

    /** Something changed in the audio, the mic or the call mode: while stepped aside, check right away. */
    private void nudgeWatch() {
        if (!yielded || resting) return;
        nudgedAt = SystemClock.elapsedRealtime();
        h.removeCallbacks(watch);
        h.post(watch);
    }

    private final Runnable rearmAfterTalk = () -> {
        if (!yielded || !assistantOpen || liveLaunch) return;
        long wait = LAUNCH_SETTLE_MS - (SystemClock.elapsedRealtime() - launchedAt);
        if (wait > 0) {
            h.postDelayed(this.rearmAfterTalk, wait + 100); // a quick answer: try again once Gemini has settled
            return;
        }
        if (am.getMode() != AudioManager.MODE_NORMAL) return;
        if (!am.getActiveRecordingConfigurations().isEmpty() || am.isMusicActive()) {
            Events.add("Gemini still busy after giving focus back; waiting");
            return;
        }
        arm("Gemini finished talking; ready for a follow-up tap");
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                h.removeCallbacks(rearmAfterTalk);
                Events.add("Audio focus lost");
                yieldTo("another app took the audio");
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                h.removeCallbacks(rearmAfterTalk);
                Events.add("Audio focus lost for a moment");
                yieldTo("another app is using the audio for a moment");
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                Events.add("Audio focus: asked to duck (ignored, we are silent)");
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                Events.add("Audio focus back");
                // Gemini hands focus back when it stops talking. Its window may stay open, but the glasses' buttons
                // drift to another media app (YouTube) at that moment, so take them back now: the next tap is then
                // a follow-up in the same Gemini window.
                if (yielded && assistantOpen && !liveLaunch) {
                    h.removeCallbacks(rearmAfterTalk);
                    h.postDelayed(rearmAfterTalk, 600);
                }
                break;
            default:
                Events.add("Audio focus change " + change);
        }
    };

    // ---- ending Live from the glasses ----------------------------------------------------------

    private boolean isGlasses(AudioDeviceInfo d) {
        if (d == null || (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                && d.getType() != AudioDeviceInfo.TYPE_BLE_HEADSET)) {
            return false;
        }
        String name = d.getProductName() == null ? "" : d.getProductName().toString();
        return name.isEmpty() || nameCounts(this, name); // a missing name is not held against it
    }

    /**
     * Live runs as a phone call, so a double-tap on the glasses hangs it up. Gemini then sets up a new call at once
     * and carries on, but for a moment the call audio leaves the glasses. Seen while Live runs, that is the user
     * asking to stop: taking the audio focus back ends Live (verified) and gets us ready for the next tap.
     */
    private final AudioManager.OnCommunicationDeviceChangedListener commListener = dev -> {
        boolean glasses = isGlasses(dev);
        boolean was = callOnGlasses;
        callOnGlasses = glasses;
        chimeRouteChanged(glasses);
        if (!liveActive || glasses == was) return;
        Events.add("Call audio moved " + (glasses ? "to the glasses" : "off the glasses"));
        if (glasses) liveElsewhere = false;
        if (glasses && liveActive) pocketIfWanted(); // Live is talking through the glasses: it is fully up
        // Only once Live is really running as a call (its audio mode seen), so a hiccup while it starts is ignored.
        if (was && !glasses && liveMode != -1) {
            // A double-tap drops the glasses' call link, so the audio falls back to the phone's earpiece (seen on this
            // phone). Moving Live to the speaker or a car on purpose is not a hang-up.
            if (dev == null || dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                endLive("the call audio left the glasses");
            } else {
                liveElsewhere = true;
                Events.add("Live's audio was moved to " + (dev.getProductName() == null ? "another device"
                        : dev.getProductName()) + "; Live stays on");
            }
        }
    };

    /**
     * The glasses' call link. A double-tap always drops it, also when Android keeps the call audio pointed at the
     * glasses throughout (seen: then commListener hears nothing). (While vivo's battery freezer holds the app frozen,
     * nothing reaches it, this included: only the vivo battery setting "Allow" prevents that.)
     */
    private int scoState = AudioManager.SCO_AUDIO_STATE_DISCONNECTED;
    private boolean liveElsewhere; // Live's audio was moved off the glasses on purpose (speaker, car, wired)
    private final BroadcastReceiver scoReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR);
            int was = scoState;
            scoState = st;
            int prev = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, was);
            if (isInitialStickyBroadcast() || resting || !liveActive || (st == was && st == prev)) return;
            Events.add("Glasses call link " + (st == AudioManager.SCO_AUDIO_STATE_CONNECTED ? "up"
                    : st == AudioManager.SCO_AUDIO_STATE_DISCONNECTED ? "dropped" : "state " + st));
            boolean wasUp = was == AudioManager.SCO_AUDIO_STATE_CONNECTED || prev == AudioManager.SCO_AUDIO_STATE_CONNECTED;
            if (st == AudioManager.SCO_AUDIO_STATE_DISCONNECTED && wasUp && liveMode != -1
                    && (am.getMode() == liveMode || am.getMode() == AudioManager.MODE_NORMAL) && !liveElsewhere) {
                endLive("the glasses' call link dropped"); // finishLive checks it wasn't moved on purpose
            }
        }
    };

    /** Learns Live's own audio mode (it switches a moment after it starts), so real calls can be told apart. */
    private final AudioManager.OnModeChangedListener modeListener = mode -> {
        if (resting) return;
        nudgeWatch();
        if (liveModeCandidate(mode)) checkChime(am.getActivePlaybackConfigurations()); // a chime may have just begun
        if (mode != liveMode && (liveMode != -1 || (mode == AudioManager.MODE_NORMAL && liveActive))) {
            pocketOff(); // Live is over, however it ended (a phone call has its own pocket handling)
            stopChime();
        }
        if (mode == AudioManager.MODE_NORMAL) {
            if (leaveAt > 0 && SystemClock.elapsedRealtime() - leaveAt < 10_000) leaveGemini();
            leaveAt = 0;
        }
        if (!liveActive) return;
        Events.add("Phone audio mode changed to " + mode);
        if (liveMode == -1 && liveModeCandidate(mode)) liveMode = mode;
        if (liveModeCandidate(mode)) pocketSoon(); // Live is running: from now a covered screen can go dark
    };

    /** How long taps stay with a paused song or video before they go back to Gemini (setting, in seconds). */
    private long musicGraceMs() {
        return Math.max(QUIET_MS, prefs().getInt("musicGrace", 30) * 1000L);
    }

    private static boolean liveModeCandidate(int mode) {
        return mode > AudioManager.MODE_COMMUNICATION_REDIRECT; // Gemini's "assistant conversation" (7), not a call
    }

    /** A real phone call, or an app call (WhatsApp and so on) in a mode other than Live's, is using the audio. */
    private boolean otherCall() {
        int m = am.getMode();
        if (m == AudioManager.MODE_NORMAL) return false;
        if (!liveModeCandidate(m)) return true; // modes 1-6 are calls, never Live
        return liveMode != -1 && m != liveMode;
    }

    /** Music, a video or a game is playing (Gemini's own voice is "assistant"; our own silent clip doesn't count). */
    private boolean otherMediaPlaying() {
        int media = 0;
        for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) {
            int u = c.getAudioAttributes().getUsage();
            if (u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME) media++;
        }
        return media > (player != null ? 1 : 0);
    }

    /** An alarm, a timer or a ringtone is sounding. */
    private boolean ringing() {
        for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) {
            int u = c.getAudioAttributes().getUsage();
            if (u == AudioAttributes.USAGE_ALARM || u == AudioAttributes.USAGE_NOTIFICATION_RINGTONE) return true;
        }
        return false;
    }

    private void endLive(String sign) {
        if (!liveActive) return;
        stopChime();
        liveActive = false;
        hangupAt = SystemClock.elapsedRealtime();
        liveRetries = 0;
        Events.add("Call audio left the glasses (" + sign + ")");
        h.removeCallbacks(finishLive);
        h.postDelayed(finishLive, 300); // lets a call or newly started music show itself first
    }

    /** Shortly after the call audio left the glasses: end Live, unless something else took over the audio. */
    private final Runnable finishLive = () -> {
        AudioDeviceInfo now = am.getCommunicationDevice();
        if (now != null && now.getType() != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE && !isGlasses(now)) {
            // Moved to the speaker, a car or a wired headset on purpose (its call link drops too): not a hang-up.
            liveElsewhere = true;
            Events.add("Live's audio was moved to " + (now.getProductName() == null ? "another device"
                    : now.getProductName()) + "; Live stays on");
            keepWatchingLive();
            return;
        }
        if (ringing()) {
            Events.add("An alarm or a call is ringing; leaving it alone");
            keepWatchingLive();
            return; // the watch re-arms once it is quiet
        }
        if (otherCall()) {
            Events.add("A phone call is using the audio; leaving it alone until the call ends");
            keepWatchingLive();
            return; // the watch re-arms once the call is over and all is quiet
        }
        if (otherMediaPlaying()) {
            Events.add("Music or a video started; leaving it alone (taps return to Gemini once it stops)");
            keepWatchingLive();
            return;
        }
        if (glassesName(this) == null) {
            glassesGone();
            return;
        }
        Events.add("The glasses hung up (double-tap), so ending Gemini Live and getting ready for the next tap");
        arm("Live ended from the glasses");
        leaveAfterHangup();
        h.removeCallbacks(this.checkLiveGone);
        h.postDelayed(this.checkLiveGone, 1000);
    };

    /** The hang-up was overtaken by an alarm, a call or music: if Live is still running, keep watching it. */
    private void keepWatchingLive() {
        hangupAt = 0;
        liveActive = liveMode != -1 && am.getMode() == liveMode;
    }

    /** For 8 s after a hang-up: if Live comes back (Gemini re-creates its call), take the audio again (twice at most). */
    private final Runnable checkLiveGone = new Runnable() {
        @Override
        public void run() {
            if (hangupAt == 0 || SystemClock.elapsedRealtime() - hangupAt > 8000) {
                boolean still = hangupAt > 0 && liveMode != -1 && am.getMode() == liveMode;
                hangupAt = 0;
                if (still) { // Live kept going: watch for the next double-tap
                    liveActive = true;
                    callOnGlasses = isGlasses(am.getCommunicationDevice());
                    Events.add("Gemini Live is still on; double-tap again to end it");
                    return;
                }
                liveMode = -1; // Live is over
                return;
            }
            boolean liveStill = liveMode != -1 && am.getMode() == liveMode;
            if (liveStill && liveRetries < 2 && !otherMediaPlaying() && !ringing()) {
                liveRetries++;
                Events.add("Live came back after the hang-up; taking the audio again");
                arm("ending Live again");
                leaveAfterHangup();
            }
            h.postDelayed(this, 1000);
        }
    };

    // ---- resting while the glasses are away ----------------------------------------------------

    /**
     * The connected glasses' name, or null. Normally only Meta glasses count (Ray-Ban Meta, Oakley Meta: their
     * Bluetooth names contain "Meta"); with "onlyGlasses" off, any Bluetooth headset does.
     */
    static String glassesName(Context c) {
        return glassesName(c, false);
    }

    /**
     * mediaOnly: only their media audio counts (it carries the taps, and it connects a moment after the call audio).
     * Otherwise the call-audio entry counts too, so the glasses still count while a call has their audio.
     */
    static String glassesName(Context c, boolean mediaOnly) {
        for (AudioDeviceInfo d : c.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && (mediaOnly || t != AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                    && t != AudioDeviceInfo.TYPE_BLE_HEADSET && t != AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                continue;
            }
            String name = d.getProductName() == null ? "" : d.getProductName().toString();
            if (nameCounts(c, name)) return name.isEmpty() ? "Bluetooth headset" : name;
        }
        return null;
    }

    /** With "Only with Meta glasses" on, a Bluetooth name counts only if it looks like Meta glasses. */
    static boolean nameCounts(Context c, String name) {
        if (!c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("onlyGlasses", true)) return true;
        String low = name.toLowerCase(Locale.ROOT);
        return low.contains("meta") || low.contains("ray-ban") || low.contains("oakley");
    }

    /** No glasses: hold nothing (no audio, no media buttons, no timers) until they connect again. */
    private void rest(String why) {
        rest(why, false);
    }

    private void rest(String why, boolean holdFocus) {
        pocketOff();
        stopChime();
        releaseRearm();
        leaveAt = 0;
        h.removeCallbacks(watch);
        h.removeCallbacks(rearmAfterTalk);
        h.removeCallbacks(finishLive);
        h.removeCallbacks(checkLiveGone);
        h.removeCallbacks(releaseFocus);
        h.removeCallbacks(lockCheck);
        stopPlayer();
        if (focusRequest != null) {
            if (holdFocus) {
                h.postDelayed(releaseFocus, 1500); // give Live a moment to notice it lost the audio
            } else {
                am.abandonAudioFocusRequest(focusRequest);
            }
        }
        setState(PlaybackState.STATE_STOPPED);
        session.setActive(false);
        armed = false;
        yielded = false;
        liveActive = false;
        liveLaunch = false;
        liveMode = -1;
        hangupAt = 0;
        assistantOpen = false;
        denials = 0;
        if (!resting) Events.add("Resting until the glasses connect (" + why + ")");
        resting = true;
        setStatus("away", "Waiting for your glasses");
    }

    /** The glasses went away. If Gemini Live was running through them, end it rather than leave it listening. */
    private void glassesGone() {
        if (resting) return;
        goneAt = SystemClock.elapsedRealtime();
        boolean hold = false;
        boolean justHungUp = hangupAt > 0 && SystemClock.elapsedRealtime() - hangupAt < 2000; // glasses folded mid-Live
        if (liveActive || justHungUp || (liveMode != -1 && am.getMode() == liveMode)) {
            if (!otherCall() && !otherMediaPlaying() && !ringing()) {
                // Live ends when it loses the audio; rest() hands it back
                hold = am.requestAudioFocus(focus()) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                Events.add("Glasses disconnected during Gemini Live; " + (hold ? "ending it" : "couldn't take the audio"));
                if (hold) h.postDelayed(leaveLater, 1200);
            }
        }
        rest("glasses disconnected", hold);
    }

    private final Runnable releaseFocus = () -> {
        if (resting && focusRequest != null) am.abandonAudioFocusRequest(focusRequest);
    };

    /** Live started for glasses that left meanwhile: take the audio for a moment, which ends it. */
    private final Runnable endStrayLive = () -> {
        if (!resting || !liveModeCandidate(am.getMode()) || focusRequest == null) return;
        Events.add("The glasses left while Gemini Live was starting; ending it");
        am.requestAudioFocus(focus());
        h.removeCallbacks(releaseFocus);
        h.postDelayed(releaseFocus, 1500);
    };

    // ---- lock screen: is Extend Unlock keeping the phone unlocked? ------------------------------

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                screenOffAt = SystemClock.elapsedRealtime();
                h.removeCallbacks(lockCheck);
                if (!resting) h.postDelayed(lockCheck, LOCK_SURE_MS + 35_000);
            } else if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                h.removeCallbacks(lockCheck);
                screenOffAt = 0;
            } else if (Intent.ACTION_USER_PRESENT.equals(i.getAction())) {
                unlockedSincePin = true;
                if (liveActive) unlockedDuringLive = true;
            }
        }
    };

    private final Runnable lockCheck = () -> {
        if (!pm.isInteractive()) noteLock(this, "screen off for a minute");
    };

    /**
     * Remembers whether the lock screen needed a PIN while the glasses were connected. "No PIN needed" means Extend
     * Unlock (the glasses as a trusted device) is keeping the phone unlocked, so Live can start without unlocking.
     * Only checked while the screen is still off (a fingerprint or face unlock on waking would look like "no PIN"), and
     * once it has been off for a while (just after it turns off, the phone may not be locked yet).
     */
    static void noteLock(Context c, String when) {
        KeyguardManager km = c.getSystemService(KeyguardManager.class);
        PowerManager power = c.getSystemService(PowerManager.class);
        if (km == null || power == null || power.isInteractive() || !km.isKeyguardLocked() || !km.isDeviceSecure()) {
            return;
        }
        long off = screenOffAt;
        if (off == 0 || SystemClock.elapsedRealtime() - off < LOCK_SURE_MS) return;
        if (glassesName(c) == null) return;
        boolean trusted = !km.isDeviceLocked();
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String kind = trusted ? "trusted" : "pin";
        boolean changed = !kind.equals(p.getString("lockKind", ""));
        int streak = trusted ? 0 : p.getInt("pinStreak", 0) + (unlockedSincePin ? 1 : 0);
        if (!trusted) unlockedSincePin = false;
        SharedPreferences.Editor e = p.edit().putLong(trusted ? "trustAt" : "pinAt", System.currentTimeMillis())
                .putString("lockKind", kind).putInt("pinStreak", streak);
        if (streak >= 3 && p.getLong("trustAt", 0) > 0) {
            e.putLong("trustAt", 0); // asked for the PIN three times in a row: Extend Unlock is probably off now
            Events.add("The phone needed its PIN three times in a row with the glasses connected");
        }
        e.apply();
        if (changed) {
            Events.add("Phone locked with the glasses connected (" + when + "): "
                    + (trusted ? "no PIN needed, Extend Unlock is keeping it unlocked" : "it needs the PIN"));
        }
        Events.ping();
    }

    // ---- taps ---------------------------------------------------------------------------------

    private final MediaSession.Callback callback = new MediaSession.Callback() {
        @Override
        public boolean onMediaButtonEvent(Intent intent) {
            KeyEvent e = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class);
            if (e == null) {
                Events.add("Media button event without a key");
                return true;
            }
            Events.add("Key " + KeyEvent.keyCodeToString(e.getKeyCode())
                    + (e.getAction() == KeyEvent.ACTION_DOWN ? " down" : " up")
                    + (e.getRepeatCount() > 0 ? " repeat " + e.getRepeatCount() : ""));
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                switch (e.getKeyCode()) {
                    case KeyEvent.KEYCODE_MEDIA_PLAY:
                    case KeyEvent.KEYCODE_MEDIA_PAUSE:
                    case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    case KeyEvent.KEYCODE_HEADSETHOOK:
                        onTap(KeyEvent.keyCodeToString(e.getKeyCode()));
                        break;
                    default:
                        break;
                }
            }
            return true;
        }

        @Override
        public void onPlay() {
            onTap("play command");
        }

        @Override
        public void onPause() {
            onTap("pause command");
        }

        @Override
        public void onStop() {
            Events.add("Stop command (ignored)");
        }

        @Override
        public void onSkipToNext() {
            Events.add("Next-track command (ignored)");
        }

        @Override
        public void onSkipToPrevious() {
            Events.add("Previous-track command (ignored)");
        }
    };

    private void onTap(String how) {
        long now = SystemClock.elapsedRealtime();
        if (now < ignoreTapsUntil) {
            Events.add("Tap ignored: the glasses only just connected (" + how + ")");
            return;
        }
        if (now - lastTap < 1500) {
            Events.add("Tap ignored, too soon after the last one (" + how + ")");
            return;
        }
        lastTap = now;
        Events.add("TAP RECEIVED (" + how + ")" + (yielded ? " while stepped aside" : ""));
        int m = am.getMode();
        if (m == AudioManager.MODE_RINGTONE || m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
                || m == AudioManager.MODE_CALL_SCREENING || m == AudioManager.MODE_CALL_REDIRECT
                || m == AudioManager.MODE_COMMUNICATION_REDIRECT) {
            Events.add("A call is ringing or in progress, so the tap is left to the call");
            return;
        }
        if (liveActive || (liveMode != -1 && m == liveMode)) {
            Events.add("Gemini Live is already on, so a single tap does nothing (double-tap ends it)");
            return;
        }
        if (ringing()) {
            Events.add("An alarm or a ringtone is sounding, so the tap does nothing");
            return;
        }
        boolean followUp = yielded && assistantOpen && !liveLaunch;
        if (yielded && !followUp && (!am.getActivePlaybackConfigurations().isEmpty() || am.isMusicActive()
                || !am.getActiveRecordingConfigurations().isEmpty())) {
            Events.add("Tap ignored: another app is using the audio or the mic right now");
            return;
        }
        lastTapAt = System.currentTimeMillis(); // a tap that does something
        prefs().edit().putLong("lastTapAt", lastTapAt).apply();
        Events.ping();
        if (launch) {
            launchGemini("glasses tap");
        } else {
            Events.add("Open-Gemini is off (test mode), so nothing opens");
        }
    }

    /**
     * The phone was asleep when the tap came, so it may be in a pocket. Android's proximity screen-off lock (the one
     * the phone app uses during calls) keeps the screen dark and ignores touches while the sensor is covered. The phone
     * still has to wake for Live to start (Android pauses app screens while the display is held dark), so this is
     * taken only once Live runs (pocketSoon): the screen lights, dimmed, for about a second.
     */
    private void pocketOn() {
        if (pocket == null) {
            if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return;
            pocket = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "GlassesTap:pocket");
            pocket.setReferenceCounted(false);
        }
        pocket.acquire(20 * 60_000L); // a safety limit; normally released when Live ends
        Events.add("Pocket guard on: the screen stays off while the phone is covered");
    }

    private void holdForRearm(long ms) {
        if (rearmLock == null) {
            rearmLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GlassesTap:rearm");
            rearmLock.setReferenceCounted(false);
        }
        rearmLock.acquire(Math.max(1000, ms));
    }

    private void releaseRearm() {
        if (rearmLock != null && rearmLock.isHeld()) rearmLock.release();
        if (retrySet && alarms != null) alarms.cancel(retryAlarm);
        retrySet = false;
    }

    private final Runnable pocketLater = this::pocketIfWanted;

    /** Live has entered its call mode: give it half a second to finish starting before a covered screen goes dark. */
    private void pocketSoon() {
        if (!pocketWanted) return;
        h.removeCallbacks(pocketLater);
        h.postDelayed(pocketLater, 500);
    }

    private void pocketIfWanted() {
        if (!pocketWanted) return;
        pocketWanted = false;
        pocketOn();
    }


    private void pocketOff() {
        pocketWanted = false;
        h.removeCallbacks(pocketLater);
        if (pocket != null && pocket.isHeld()) {
            pocket.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY); // still in the pocket: stay dark
            Events.add("Pocket guard off");
        }
    }

    /** We hold the audio again after a hang-up: go home now, or once Live has let go of its call mode. */
    private void leaveAfterHangup() {
        if (!armed || yielded) return;
        if (am.getMode() == AudioManager.MODE_NORMAL) leaveGemini();
        else leaveAt = SystemClock.elapsedRealtime(); // modeListener goes home then
    }

    private final Runnable leaveLater = this::leaveGemini;

    /** After the glasses end Live: leave Gemini's screen by going to the home screen (setting "afterLive"). */
    private void leaveGemini() {
        if (!"home".equals(prefs().getString("afterLive", "home"))) return;
        if (am.getMode() != AudioManager.MODE_NORMAL) return; // Live (or a call) is still on
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (unlockedDuringLive && screenLit() && (km == null || !km.isKeyguardLocked())) {
            // Unlocked while Live was running: in a pocket (display reports "on" while pocket guard keeps it
            // dark), or out and in use, where what's on screen may be an app they opened during Live. Ask the
            // proximity sensor. Otherwise (started unlocked, screen dark, or lock screen showing), go home.
            long launch = launchedAt;
            whenCovered(covered -> {
                if (launchedAt != launch || am.getMode() != AudioManager.MODE_NORMAL) return; // a new tap meanwhile
                if (covered) goHome();
                else Events.add("Not going to the home screen: the phone is out, unlocked and in use");
            });
            return;
        }
        goHome();
    }

    private void goHome() {
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Events.add("Asked for the home screen (to leave Gemini)");
        } catch (RuntimeException e) {
            Events.add("Could not leave Gemini: " + e.getClass().getSimpleName());
        }
    }

    /** Tells (within 0.6 s) whether something covers the proximity sensor: the phone is in a pocket or bag. */
    private void whenCovered(java.util.function.Consumer<Boolean> then) {
        SensorManager sm = getSystemService(SensorManager.class);
        Sensor prox = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        if (prox == null) {
            then.accept(false);
            return;
        }
        cancelProx();
        SensorEventListener l = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent e) {
                if (proxListener != this) return;
                cancelProx();
                if (running) then.accept(e.values[0] < Math.min(prox.getMaximumRange(), 5f)); // "near": 0 or max
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {
            }
        };
        proxSensors = sm;
        proxListener = l;
        proxTimeout = () -> {
            cancelProx();
            if (running) then.accept(false); // no answer: assume it's out, and leave the screen alone
        };
        if (!sm.registerListener(l, prox, SensorManager.SENSOR_DELAY_NORMAL, h)) { // reports the current state first
            proxTimeout.run();
            return;
        }
        h.postDelayed(proxTimeout, 600);
    }

    private SensorManager proxSensors;
    private SensorEventListener proxListener;
    private Runnable proxTimeout;

    private void cancelProx() {
        if (proxListener != null && proxSensors != null) proxSensors.unregisterListener(proxListener);
        if (proxTimeout != null) h.removeCallbacks(proxTimeout);
        proxListener = null;
        proxTimeout = null;
    }

    /** The screen is actually lit (a screen blanked by the pocket guard still counts as "interactive"). */
    private boolean screenLit() {
        if (!pm.isInteractive()) return false;
        DisplayManager dm = getSystemService(DisplayManager.class);
        Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        return d == null || d.getState() == Display.STATE_ON;
    }

    private void launchGemini(String why) {
        boolean overlay = Settings.canDrawOverlays(this);
        boolean screenOn = screenLit();
        if (!screenOn) noteLock(this, "tap"); // before waking: is the lock screen going to want the PIN?
        if (!screenOn) {
            @SuppressWarnings("deprecation")
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "GlassesTap:wake");
            wl.acquire(5000);
        }
        String act = "live".equals(prefs().getString("act", DEFAULT_ACT)) ? "live" : "assist";
        Events.add("Opening Gemini " + (act.equals("live") ? "Live" : "(quick question)") + " (" + why + "); screen "
                + (screenOn ? "on" : "off, waking it") + (overlay ? "" : "; display over other apps NOT allowed"));
        h.removeCallbacks(rearmAfterTalk);
        h.removeCallbacks(finishLive);
        h.removeCallbacks(checkLiveGone);
        cancelProx();
        hangupAt = 0;
        liveElsewhere = false;
        liveLaunch = "live".equals(act);
        // Pocket guard: not yet. While the proximity sensor holds the screen dark, Android pauses every app screen
        // ("sleep"), and Gemini's launch screen then waits until the phone comes out of the pocket. So the screen
        // lights (dimmed) for the second or so Live needs to start, and the guard goes on once Live runs.
        pocketWanted = liveLaunch && "glasses tap".equals(why);
        liveActive = false;
        unlockedDuringLive = false;
        liveMode = -1;    // learned again for this Live
        sawMedia = false; // this is a Gemini launch, not paused music
        leaveAt = 0;
        denials = 0;
        h.removeCallbacks(leaveLater);
        try {
            startActivity(new Intent(this, AssistActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                    .putExtra("glasses", "glasses tap".equals(why)));
            assistantOpen = true;
        } catch (RuntimeException e) {
            Events.add("Assistant screen failed: " + e);
            pocketOff();
            liveLaunch = false; // so no chime is listened for
        }
        launchedAt = SystemClock.elapsedRealtime();
        if (liveLaunch) listenForChime();
        else stopChime();
        yieldTo("Gemini is opening");
    }

    // ---- Gemini's start chime: replace it when it never reached the glasses ----------------------
    // Gemini chimes as Live starts, often before the glasses' call link is up: the chime then plays on the phone and
    // is lost (seen: only 47 ms of it reached the glasses). If less than CHIME_HEARD_MS of it plays while the call
    // audio is on the glasses, a soft chime of ours plays there once it is. Never when theirs was heard.
    // (Android doesn't tell other apps which device a sound plays on, but Gemini's chime follows the call audio:
    // both were seen moving to the glasses within about 10 ms.)

    private static final long CHIME_HEARD_MS = 60; // 77 ms of it was heard; 47 ms wasn't
    private static final int CHIME = 1, ON_GLASSES = 2, SPEECH = 4;
    private long chimeFor;          // listening for the start chime of the Live launched at this time; 0 = not
    private boolean chimeOld;       // a chime from before this launch (Live's end chime) is still playing: skip it
    private boolean chimePlaying;   // Gemini's start chime is playing right now
    private boolean chimeOwed;      // it was lost: ours plays once the call audio is on the glasses
    private long chimeGlassesMs;    // how long it played on the glasses
    private long chimeGlassesSince;
    private AudioTrack ownChime;

    private void listenForChime() {
        stopChime();
        chimeFor = launchedAt;
        chimeOld = (chimeState(am.getActivePlaybackConfigurations()) & CHIME) != 0;
        h.postDelayed(stopChimeLater, 40_000); // covers an unlock (up to 30 s); "Live started" shortens it
    }

    private void stopChime() {
        chimeFor = 0;
        chimeOld = chimePlaying = chimeOwed = false;
        chimeGlassesMs = chimeGlassesSince = 0;
        h.removeCallbacks(chimeDecide);
        h.removeCallbacks(playChime);
        h.removeCallbacks(stopChimeLater);
        releaseOwnChime.run();
    }

    private final Runnable stopChimeLater = this::stopChime;

    /** What Gemini's assistant sounds are doing right now (bits CHIME, ON_GLASSES, SPEECH). */
    private int chimeState(List<AudioPlaybackConfiguration> configs) {
        int st = 0;
        for (AudioPlaybackConfiguration c : configs) {
            AudioAttributes a = c.getAudioAttributes();
            if (a.getUsage() != AudioAttributes.USAGE_ASSISTANT) continue;
            if (a.getContentType() == AudioAttributes.CONTENT_TYPE_SPEECH) st |= SPEECH;
            if (a.getContentType() != AudioAttributes.CONTENT_TYPE_SONIFICATION) continue;
            st |= CHIME;
            if (callOnGlasses && liveModeCandidate(am.getMode())) st |= ON_GLASSES;
        }
        return st;
    }

    /** Called on every playback change while listening: adds up how long the chime plays on the glasses. */
    private void checkChime(List<AudioPlaybackConfiguration> configs) {
        if (chimeFor == 0) return;
        int st = chimeState(configs);
        if (chimeOld) {
            if ((st & CHIME) == 0) chimeOld = false;
            return;
        }
        if (!liveModeCandidate(am.getMode())) return; // Live hasn't switched the audio over yet: not its chime
        long now = SystemClock.elapsedRealtime();
        if (chimeGlassesSince > 0) chimeGlassesMs += now - chimeGlassesSince;
        chimeGlassesSince = (st & ON_GLASSES) != 0 ? now : 0;
        if (chimeOwed) { // ours is waiting: Gemini's own chime coming through after all, or Gemini talking, cancels it
            if ((st & SPEECH) != 0 || chimeGlassesMs >= CHIME_HEARD_MS) {
                Events.add("Our start chime skipped (" + ((st & SPEECH) != 0 ? "Gemini is talking"
                        : "Gemini's chime came through") + ")");
                stopChime();
            }
            return;
        }
        boolean playing = (st & CHIME) != 0;
        if (playing && !chimePlaying) {
            h.removeCallbacks(chimeDecide);
        } else if (!playing && chimePlaying) {
            h.postDelayed(chimeDecide, 600); // Gemini pauses and restarts it when the audio moves: wait for the end
        }
        chimePlaying = playing;
    }

    private final Runnable chimeDecide = () -> {
        if (chimeFor == 0) return;
        if (chimeGlassesMs >= CHIME_HEARD_MS) {
            Events.add("Gemini's start chime reached the glasses (" + chimeGlassesMs + " ms)");
            stopChime();
            return;
        }
        Events.add("Gemini's start chime was lost (" + chimeGlassesMs + " ms on the glasses); ours will play");
        chimeOwed = true;
        h.removeCallbacks(stopChimeLater);
        h.postDelayed(stopChimeLater, 5000); // the call audio should reach the glasses well within this
        if (callOnGlasses) playChimeSoon();
    };

    /** The call audio moved: the chime may have moved with it, and an owed chime can play once it's on the glasses. */
    private void chimeRouteChanged(boolean glasses) {
        if (chimeFor == 0) return;
        checkChime(am.getActivePlaybackConfigurations());
        if (glasses && chimeOwed) playChimeSoon();
    }

    /** A short settle first: the glasses' call link has just come up and clips the first moment of sound. */
    private void playChimeSoon() {
        h.removeCallbacks(playChime);
        h.postDelayed(playChime, 250);
    }

    private final Runnable playChime = () -> {
        if (!chimeOwed) return;
        int st = chimeState(am.getActivePlaybackConfigurations());
        // Gemini's own chime came back on the glasses, Gemini is already talking, or Live isn't running: skip ours.
        boolean live = liveMode != -1 ? am.getMode() == liveMode : liveModeCandidate(am.getMode());
        if ((st & (ON_GLASSES | SPEECH)) != 0 || chimeGlassesMs >= CHIME_HEARD_MS || !live) {
            Events.add("Our start chime skipped (" + ((st & ON_GLASSES) != 0 ? "Gemini's chime came through"
                    : (st & SPEECH) != 0 ? "Gemini is talking" : "Live isn't running") + ")");
            stopChime();
            return;
        }
        if (!callOnGlasses) return; // the call audio isn't on the glasses yet: commListener tries again
        stopChime();
        playOwnChime();
    };

    /** About 0.4 s: two soft notes, synthesized (no sound file), on Live's assistant audio path to the glasses. */
    private void playOwnChime() {
        releaseOwnChime.run();
        AudioDeviceInfo d = am.getCommunicationDevice();
        if (!isGlasses(d)) { // the glasses' call link dropped just now: don't play it on the phone instead
            Events.add("Our start chime skipped (the call audio left the glasses)");
            return;
        }
        final int rate = 16_000;
        final int n = rate * 450 / 1000; // the notes, then a little silence so the link doesn't clip the end
        short[] pcm = new short[n];
        for (int i = 0; i < n; i++) {
            double t = (double) i / rate;
            pcm[i] = (short) (8000 * (note(t, 0, 659.25) + note(t, 0.11, 880))); // about -12 dB
        }
        try {
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(n * 2)
                    .build();
            ownChime = t;
            t.write(pcm, 0, n);
            t.setPreferredDevice(d);
            t.play(); // no audio focus: asking for it would end Live
            Events.add("Played our start chime in the glasses");
        } catch (RuntimeException e) {
            Events.add("Our start chime failed: " + e.getClass().getSimpleName());
            releaseOwnChime.run();
            return;
        }
        h.postDelayed(releaseOwnChime, 650); // a static track counts as playing until released
    }

    /** A sine note starting at {@code start} s: a quick fade-in, then a soft decay. */
    private static double note(double t, double start, double hz) {
        double x = t - start;
        if (x < 0 || x > 0.26) return 0;
        return Math.min(1, x / 0.008) * Math.exp(-x / 0.08) * Math.sin(2 * Math.PI * hz * x);
    }

    private final Runnable releaseOwnChime = () -> {
        h.removeCallbacks(this.releaseOwnChime);
        AudioTrack t = ownChime;
        ownChime = null;
        if (t != null) t.release();
    };

    // ---- diagnostics --------------------------------------------------------------------------

    private String a2dpNames() {
        List<String> names = new ArrayList<>();
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) names.add(String.valueOf(d.getProductName()));
        }
        return names.isEmpty() ? "none connected" : String.join(", ", names);
    }

    private static String usage(int u) {
        switch (u) {
            case AudioAttributes.USAGE_MEDIA: return "media";
            case AudioAttributes.USAGE_VOICE_COMMUNICATION: return "call";
            case AudioAttributes.USAGE_NOTIFICATION: return "notification";
            case AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE: return "navigation";
            case AudioAttributes.USAGE_ASSISTANCE_SONIFICATION: return "UI sound";
            case AudioAttributes.USAGE_GAME: return "game";
            case AudioAttributes.USAGE_ASSISTANT: return "assistant";
            default: return "usage " + u;
        }
    }

    private final AudioManager.AudioPlaybackCallback playbackCallback = new AudioManager.AudioPlaybackCallback() {
        @Override
        public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            if (resting) return; // holding nothing: nothing to do
            checkChime(configs);
            if (yielded && otherMediaPlaying()) sawMedia = true;
            nudgeWatch();
            List<String> u = new ArrayList<>();
            for (AudioPlaybackConfiguration c : configs) u.add(usage(c.getAudioAttributes().getUsage()));
            String s = u.isEmpty() ? "none" : String.join(", ", u);
            if (!s.equals(lastPlayers)) {
                lastPlayers = s;
                Events.add("Players active (ours included): " + s);
            }
        }
    };

    private final AudioManager.AudioRecordingCallback recordingCallback = new AudioManager.AudioRecordingCallback() {
        @Override
        public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            if (resting) return;
            nudgeWatch();
            String s = configs.isEmpty() ? "free" : "in use (" + configs.size() + ")";
            if (!s.equals(lastMic)) {
                lastMic = s;
                Events.add("Phone mic " + s);
            }
        }
    };

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            for (AudioDeviceInfo d : added) {
                if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && d.isSink()) {
                    Events.add("Bluetooth audio connected: " + d.getProductName());
                }
            }
            if (resting && prefs().getBoolean("on", false) && glassesName(TapService.this, true) != null) {
                ignoreTapsUntil = SystemClock.elapsedRealtime() + CONNECT_QUIET_MS;
                wakeUp("glasses connected");
            }
            Events.ping();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            for (AudioDeviceInfo d : removed) {
                if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && d.isSink()) {
                    Events.add("Bluetooth audio disconnected: " + d.getProductName());
                }
            }
            if (armed && !resting && glassesName(TapService.this) == null) glassesGone();
            Events.ping();
        }
    };

    @Override
    public void onDestroy() {
        running = false;
        armed = false;
        status = "Off";
        phase = "off";
        yielded = false;
        releaseRearm(); // before clearing the handler, so a retry alarm can't post to it afterwards
        cancelProx();
        h.removeCallbacksAndMessages(null);
        stopChime();
        releaseOwnChime.run();
        pocketOff(); // stays dark until uncovered
        stopPlayer();
        if (focusRequest != null) am.abandonAudioFocusRequest(focusRequest);
        am.unregisterAudioPlaybackCallback(playbackCallback);
        am.unregisterAudioRecordingCallback(recordingCallback);
        am.unregisterAudioDeviceCallback(deviceCallback);
        am.removeOnCommunicationDeviceChangedListener(commListener);
        am.removeOnModeChangedListener(modeListener);
        try {
            unregisterReceiver(screenReceiver);
        } catch (IllegalArgumentException ignored) {
            // not registered
        }
        try {
            unregisterReceiver(scoReceiver);
        } catch (IllegalArgumentException ignored) {
            // not registered
        }
        session.setActive(false);
        session.release();
        Events.add("Turned off");
        GlassesTile.refresh(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
