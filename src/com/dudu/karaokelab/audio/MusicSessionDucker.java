package com.dudu.karaokelab.audio;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import com.dudu.karaokelab.mode.LocalAdbClient;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ducks background music apps (Spotify, YouTube, etc.) independently of Karaoke Lab's FastMixer F1
 * track on DUDU7 — where FYT hard-locks STREAM_MUSIC to 36/36 on speaker.
 *
 * Attaches a lightweight gain-only {@link DynamicsProcessing} effect directly to each active
 * STREAM_MUSIC audio session (never Session 0, never Karaoke Lab's own session), leaving
 * FastMixer F1 untouched at ~5-6 ms.
 *
 * Two extra exclusive states used by {@link VocalRemoverSession}:
 *  - replay-exclusive: ordinary ducking is paused (released) because the vocal-removed replay
 *    AudioTrack carries the music level itself;
 *  - deep mute: fallback source mute (-90 dB) on the music sessions when AppOps PLAY_AUDIO
 *    cannot be used. The effect handles die with our process, so there is nothing to recover.
 */
public final class MusicSessionDucker {
    private static final String TAG = "DUDU_DUCK";

    // Matches AudioFlinger track rows like:
    //   62  no  7382  129593  23 P 0x600 00000005 00000003 44100  3  1  2 ...
    // Groups: (1) clientPid, (2) sessionId, (3) streamType
    private static final Pattern AF_TRACK_ROW = Pattern.compile(
        "^\\s*(?:F\\d+\\s+)?\\d+\\s+(?:yes|no)\\s+(\\d+)\\s+(\\d+)\\s+\\d+\\s+\\S+\\s+0x[0-9a-fA-F]+\\s+[0-9a-fA-F]+\\s+[0-9a-fA-F]+\\s+\\d+\\s+(\\d+)\\s+",
        Pattern.MULTILINE);

    private static final long DISCOVER_THROTTLE_MS = 1500L;

    private final Context appCtx;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DuduMusicDucker");
        t.setDaemon(true);
        return t;
    });
    private final Object lock = new Object();
    private final Set<Integer> knownSessions = new HashSet<>();
    private final Map<Integer, DynamicsProcessing> attached = new HashMap<>();
    /** Sessions known to belong to the deep-mute target package (broadcast package or pidof match). */
    private final Set<Integer> deepTargetSessions = new HashSet<>();

    private boolean registered = false;
    private volatile boolean closed = false;
    private long lastDiscoverMs = 0L;
    private boolean discoverPending = false;
    private volatile boolean active = false;
    private volatile float levelPct = 55f; // 10..100%
    /** VocalRemoverSession owns the music level (ordinary ducking paused). */
    private volatile boolean replayExclusive = false;
    /** Fallback source mute for VocalRemoverSession when AppOps PLAY_AUDIO is unavailable. */
    private volatile boolean deepMute = false;
    /** Package whose sessions get the deep mute (null = every other app's music session). */
    private volatile String deepMutePkg = null;
    public static final float DEEP_MUTE_DB = -90f;

    private final BroadcastReceiver sessionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            int sid = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
            String pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME);
            if (sid <= 0 || appCtx.getPackageName().equals(pkg)) return;
            String act = intent.getAction();
            if (AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION.equals(act)) {
                synchronized (lock) {
                    knownSessions.add(sid);
                    String target = deepMutePkg;
                    if (target != null && target.equals(pkg)) deepTargetSessions.add(sid);
                    applySessionLocked(sid);
                }
                Log.i(TAG, "Observed music session open: sid=" + sid + " pkg=" + pkg);
            } else if (AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION.equals(act)) {
                synchronized (lock) {
                    knownSessions.remove(sid);
                    deepTargetSessions.remove(sid);
                    releaseOneLocked(sid);
                }
            }
        }
    };

    public MusicSessionDucker(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    public void register() {
        if (registered || closed) return;
        IntentFilter f = new IntentFilter();
        f.addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        f.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(sessionReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            appCtx.registerReceiver(sessionReceiver, f);
        }
        registered = true;
    }

    public void unregister() {
        closed = true;
        deepMute = false;
        replayExclusive = false;
        setActive(false, levelPct);
        if (registered) {
            try { appCtx.unregisterReceiver(sessionReceiver); } catch (Throwable ignored) {}
            registered = false;
        }
        io.shutdownNow();
    }

    public static float pctToDb(float pct) {
        float clamped = Math.max(0f, Math.min(100f, pct));
        // 100% -> 0.0 dB, 60% -> -10.0 dB, 20% -> -20.0 dB, 10% (slider min) -> -22.5 dB, 0% -> -25.0 dB
        return (clamped - 100f) * 0.25f;
    }

    private boolean ordinaryDuckOn() {
        return active && !replayExclusive;
    }

    /** Ordinary ducking or deep mute currently wants effects attached to music sessions. */
    private boolean wantsEffects() {
        return deepMute || ordinaryDuckOn();
    }

    private boolean isDeepTargetLocked(int sid) {
        return deepMute && (deepMutePkg == null || deepTargetSessions.contains(sid));
    }

    /** Applies the right state to one session: deep mute, ordinary duck, or no effect. */
    private void applySessionLocked(int sid) {
        if (isDeepTargetLocked(sid)) attachOrUpdateLocked(sid, DEEP_MUTE_DB);
        else if (ordinaryDuckOn()) attachOrUpdateLocked(sid, pctToDb(levelPct));
        else releaseOneLocked(sid);
    }

    public boolean isDeepMuted() { return deepMute; }
    public boolean isReplayExclusive() { return replayExclusive; }

    /**
     * Fallback source mute (-90 dB DynamicsProcessing) used by {@link VocalRemoverSession} when AppOps
     * PLAY_AUDIO is not available. Only the sessions of {@code targetPkg} are muted (identified by the
     * effect-control broadcast package or by {@code pidof}); null targets every other app's music
     * session. Thread-safe.
     */
    public void setDeepMute(boolean mute, String targetPkg) {
        if (mute && deepMute && (targetPkg == null ? deepMutePkg == null : targetPkg.equals(deepMutePkg))) {
            discoverAndApplyAsync(true);
            return;
        }
        if (!mute && !deepMute) return;
        synchronized (lock) {
            deepMute = mute;
            deepMutePkg = mute ? targetPkg : null;
            deepTargetSessions.clear();
        }
        Log.i(TAG, "Deep mute " + (mute ? "ON (-90 dB) for " + (targetPkg == null ? "all music sessions" : targetPkg) : "OFF"));
        reapply();
    }

    public void setDeepMute(boolean mute) {
        setDeepMute(mute, mute ? deepMutePkg : null);
    }

    /**
     * Pauses ordinary ducking while the vocal-removal replay owns the music level (its AudioTrack
     * applies the Music slider directly). On release the prior ordinary duck is re-applied.
     */
    public void setReplayExclusive(boolean exclusive) {
        if (replayExclusive == exclusive) return;
        replayExclusive = exclusive;
        Log.i(TAG, "Replay-exclusive " + (exclusive ? "ON (ordinary ducking paused)" : "OFF"));
        reapply();
    }

    /** Re-scans music sessions (new Spotify session after a track change, etc.). */
    public void refresh() {
        if (wantsEffects()) discoverAndApplyAsync(true);
    }

    private void reapply() {
        synchronized (lock) {
            for (int sid : knownSessions) applySessionLocked(sid);
            // Drop effects on sessions we no longer track.
            for (Integer sid : new HashSet<>(attached.keySet())) {
                if (!knownSessions.contains(sid)) releaseOneLocked(sid);
            }
        }
        if (wantsEffects()) discoverAndApplyAsync(true);
        else Log.i(TAG, "Music ducking OFF (all DynamicsProcessing effects released)");
    }

    public void setLevelPct(float pct) {
        this.levelPct = Math.max(0f, Math.min(100f, pct));
        if (!ordinaryDuckOn()) return;
        synchronized (lock) {
            for (int sid : knownSessions) applySessionLocked(sid);
        }
        // Throttled/coalesced refresh so slider drags don't spam sequential ADB dumpsys calls.
        discoverAndApplyAsync(false);
    }

    public void setActive(boolean on, float pct) {
        this.levelPct = Math.max(0f, Math.min(100f, pct));
        this.active = on;
        reapply();
    }

    private void discoverAndApplyAsync(boolean immediate) {
        if (closed || io.isShutdown()) return;
        long delayMs;
        synchronized (lock) {
            if (discoverPending) return;
            long now = SystemClock.elapsedRealtime();
            long elapsed = now - lastDiscoverMs;
            if (immediate || lastDiscoverMs == 0L || elapsed >= DISCOVER_THROTTLE_MS) {
                delayMs = 0L;
            } else {
                delayMs = DISCOVER_THROTTLE_MS - elapsed;
            }
            discoverPending = true;
        }
        Runnable task = () -> {
            synchronized (lock) {
                discoverPending = false;
                lastDiscoverMs = SystemClock.elapsedRealtime();
            }
            if (closed || !wantsEffects()) return;
            Map<Integer, Integer> discovered = queryMusicSessionsViaLocalAdb(); // sid -> client pid
            if (discovered.isEmpty() || closed || !wantsEffects()) return;
            final String target = deepMutePkg;
            Set<Integer> targetPids = (deepMute && target != null) ? pidsOf(target) : new HashSet<Integer>();
            synchronized (lock) {
                if (closed || !wantsEffects()) return;
                for (Map.Entry<Integer, Integer> e : discovered.entrySet()) {
                    int sid = e.getKey();
                    knownSessions.add(sid);
                    if (deepMute && target != null && target.equals(deepMutePkg) && targetPids.contains(e.getValue())) {
                        deepTargetSessions.add(sid);
                    }
                    applySessionLocked(sid);
                }
            }
        };
        try {
            if (delayMs <= 0L) io.execute(task);
            else io.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable rejected) {
            synchronized (lock) { discoverPending = false; }
        }
    }

    private static Set<Integer> pidsOf(String pkg) {
        Set<Integer> out = new HashSet<>();
        try {
            String r = LocalAdbClient.runShell("pidof " + pkg);
            for (String tok : r.trim().split("\\s+")) {
                if (tok.matches("\\d+")) out.add(Integer.parseInt(tok));
            }
        } catch (Throwable t) {
            Log.w(TAG, "pidof " + pkg + " failed: " + t.getMessage());
        }
        return out;
    }

    private Map<Integer, Integer> queryMusicSessionsViaLocalAdb() {
        Map<Integer, Integer> out = new HashMap<>();
        int myPid = Process.myPid();
        try {
            // Works as uid=2000 shell (no root needed for dumpsys media.audio_flinger)
            String dump = LocalAdbClient.runShell("dumpsys media.audio_flinger | grep -A 20 'Type     Id Active Client'");
            Matcher m = AF_TRACK_ROW.matcher(dump);
            while (m.find()) {
                int pid = Integer.parseInt(m.group(1));
                int sid = Integer.parseInt(m.group(2));
                int st = Integer.parseInt(m.group(3));
                // Only attach to STREAM_MUSIC (3) tracks belonging to other apps (Spotify, YouTube, etc.)
                if (st == 3 && sid > 0 && pid != myPid) {
                    out.put(sid, pid);
                }
            }
            if (!out.isEmpty()) {
                Log.i(TAG, "Discovered STREAM_MUSIC sessions via local ADB: " + out.keySet());
            }
        } catch (Throwable t) {
            Log.w(TAG, "Session discovery via local ADB skipped: " + t.getMessage());
        }
        return out;
    }

    private void attachOrUpdateLocked(int sessionId, float gainDb) {
        if (Build.VERSION.SDK_INT < 28 || sessionId <= 0) return;
        try {
            DynamicsProcessing dp = attached.get(sessionId);
            if (dp == null) {
                DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2, false, 0, false, 0, false, 0, false).build();
                dp = new DynamicsProcessing(0, sessionId, cfg);
                attached.put(sessionId, dp);
            }
            dp.setInputGainAllChannelsTo(gainDb);
            dp.setEnabled(gainDb < -0.1f);
            Log.i(TAG, "Applied music duck sid=" + sessionId + " gain=" + String.format("%.1f dB", gainDb));
        } catch (Throwable t) {
            Log.w(TAG, "DynamicsProcessing attach failed for sid=" + sessionId + ": " + t.getMessage());
            releaseOneLocked(sessionId);
        }
    }

    private void releaseOneLocked(int sessionId) {
        DynamicsProcessing dp = attached.remove(sessionId);
        if (dp != null) {
            try {
                dp.setInputGainAllChannelsTo(0f);
                dp.setEnabled(false);
                dp.release();
            } catch (Throwable ignored) {}
        }
    }
}
