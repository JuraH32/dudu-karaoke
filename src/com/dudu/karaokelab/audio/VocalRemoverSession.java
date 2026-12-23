package com.dudu.karaokelab.audio;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import com.dudu.karaokelab.mode.LocalAdbClient;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real-time live vocal removal for Spotify / YouTube / YouTube Music, fully independent of the
 * FastMixer F1 mic path (0 ms added to the vocal):
 *
 * <pre>
 *   music player UID --AudioPlaybackCapture--> AudioRecord 48k stereo PCM16 (480-frame reads)
 *     --> native STFT center-cut (NativeAudioEngine.nativeVocalRemoverProcess)
 *     --> Music-slider gain --> dedicated normal-latency 48k stereo AudioTrack (USAGE_MEDIA,
 *         ALLOW_CAPTURE_BY_NONE so it can never feed back into our own capture) --> speakers
 *   original player render --> muted (AppOps PLAY_AUDIO ignore, or -90 dB DynamicsProcessing)
 * </pre>
 *
 * Safety contract:
 * <ul>
 *   <li>Signal first: the source is only muted after real audio (&gt; -58 dBFS for ~200 ms) was captured
 *       within 3 s; otherwise the session stops with an error and nothing is muted.</li>
 *   <li>AppOps mute is journaled durably ({@code commit()}) in "dudu_vr_journal" BEFORE the shell
 *       command runs, and restored on stop / error / projection loss / panic / onDestroy / app launch
 *       / BOOT_COMPLETED. The journal is cleared only after the restored mode was read back.</li>
 *   <li>All AppOps shell I/O is serialized on one executor, and every mute is generation-checked so
 *       a late command from an old session can never mute a new one.</li>
 * </ul>
 */
public final class VocalRemoverSession {
    private static final String TAG = "DUDU_VR";

    public static final String JOURNAL_PREFS = "dudu_vr_journal";
    private static final String K_PKG = "muted_pkg";
    private static final String K_USER = "muted_user";
    private static final String K_BASELINE = "baseline_mode";
    private static final String K_GEN = "generation";
    private static final String K_AT = "muted_at_ms";

    public static final String SETTINGS_PREFS = "dudu_vr_settings";
    /** Optional explicit source package; empty/absent = auto (playing target, else Spotify, else first installed). */
    public static final String PREF_TARGET_PKG = "vr_target_pkg";

    public static final String PKG_SPOTIFY = "com.spotify.music";
    public static final String PKG_YOUTUBE = "com.google.android.youtube";
    public static final String PKG_YT_MUSIC = "com.google.android.apps.youtube.music";
    public static final String[] TARGET_PACKAGES = { PKG_SPOTIFY, PKG_YOUTUBE, PKG_YT_MUSIC };

    public static final int SAMPLE_RATE = 48000;
    public static final int CHUNK_FRAMES = 480; // 10 ms reads
    private static final float SIGNAL_DBFS = -58f;
    private static final int SIGNAL_CONFIRM_FRAMES = SAMPLE_RATE / 5; // ~200 ms
    private static final long SIGNAL_WAIT_MS = 3000;
    /** After the mute is confirmed, let the player's already-mixed buffers drain before fading in. */
    private static final long MUTE_DRAIN_MS = 80;
    private static final float FADE_MS = 20f;

    private static final int ST_OFF = 0, ST_STARTING = 1, ST_WAITING = 2, ST_MUTING = 3, ST_ACTIVE = 4, ST_ERROR = 5;
    private static final int MUTE_NONE = 0, MUTE_APPOPS = 1, MUTE_DP = 2, MUTE_PREEXISTING = 3;

    /** Every AppOps transaction (mute / restore / recovery) runs serialized here (non-daemon so restore finishes on swipe-away). */
    private static final ExecutorService SHELL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DuduVrShell");
        t.setDaemon(false);
        return t;
    });

    /** Serialized off-main-thread teardown executor so stopInternal() never blocks UI or races native releases. */
    private static final ExecutorService TEARDOWN = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DuduVrTeardown");
        t.setDaemon(true);
        return t;
    });

    /** Synchronizes stop/flush (teardown thread) against release() (worker thread finally block). */
    private static final class AudioHandles {
        final AudioRecord rec;
        final AudioTrack trk;
        private boolean released = false;

        AudioHandles(AudioRecord rec, AudioTrack trk) {
            this.rec = rec;
            this.trk = trk;
        }

        synchronized void stopUnblock() {
            if (released) return;
            if (rec != null) { try { rec.stop(); } catch (Throwable ignored) {} }
            if (trk != null) {
                try { trk.pause(); } catch (Throwable ignored) {}
                try { trk.flush(); } catch (Throwable ignored) {}
            }
        }

        synchronized void release() {
            if (released) return;
            released = true;
            if (rec != null) { try { rec.release(); } catch (Throwable ignored) {} }
            if (trk != null) { try { trk.release(); } catch (Throwable ignored) {} }
        }
    }

    public interface Listener {
        /** Main thread. */
        void onVocalRemoverChanged(boolean running, String status);
    }

    public interface ResultCallback {
        /** Main thread. */
        void onResult(boolean ok, String message);
    }

    private static VocalRemoverSession sInstance;

    public static synchronized VocalRemoverSession get(Context ctx) {
        if (sInstance == null) sInstance = new VocalRemoverSession(ctx.getApplicationContext());
        return sInstance;
    }

    private static synchronized VocalRemoverSession peek() { return sInstance; }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Listener listener;
    private volatile MusicSessionDucker ducker;

    // Session state (guarded by "this" for structural changes; volatile for cross-thread reads)
    private volatile int generation = 0;
    private volatile boolean running = false;
    private volatile boolean stopRequested = false;
    private volatile int state = ST_OFF;
    private volatile int muteMethod = MUTE_NONE;
    private volatile long activeAtMs = 0; // fade-in allowed after this (elapsedRealtime)
    private volatile String lastError = "";
    private volatile String targetPkg = null;
    private volatile int targetUid = -1;
    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private volatile AudioHandles activeHandles;
    private Thread worker;

    private volatile float pct = 0f;
    private volatile float musicGain = 1f;
    private volatile float rmsDbfs = -120f;
    private volatile boolean monoBypass = false;
    private volatile long framesIn = 0, framesOut = 0, writeStalls = 0;

    private VocalRemoverSession(Context appCtx) {
        this.ctx = appCtx;
    }

    public void setListener(Listener l) { listener = l; }
    /** Ducker used for the -90 dB fallback mute and to pause ordinary ducking while active. */
    public void setDucker(MusicSessionDucker d) { ducker = d; }

    public boolean isRunning() { return running; }
    public float getPct() { return pct; }
    public String getTargetPackage() { return targetPkg; }
    /** Smoothed RMS of the captured (pre-removal) music in dBFS; -120 when not running. */
    public float getRmsDbfs() { return running ? rmsDbfs : -120f; }
    public boolean isMonoBypassed() { return running && monoBypass; }

    /** "OFF", "WAITING FOR MUSIC...", "MUTING SOURCE...", "ACTIVE (80%)", "MONO BYPASS", "ERROR: ...". */
    public String getStatus() {
        switch (state) {
            case ST_STARTING:
            case ST_WAITING: return "WAITING FOR MUSIC...";
            case ST_MUTING: return "MUTING SOURCE...";
            case ST_ACTIVE:
                if (monoBypass) return "MONO BYPASS";
                return String.format(Locale.US, "ACTIVE (%d%%)", Math.round(pct));
            case ST_ERROR: return "ERROR: " + lastError;
            default: return "OFF";
        }
    }

    public String statusSummary() {
        String s = getStatus();
        if (!running) return s;
        return String.format(Locale.US, "%s · src=%s · %.1f dBFS · mute=%s · in %ds · stalls %d",
            s, targetPkg == null ? "all media" : targetPkg, rmsDbfs, muteName(muteMethod),
            (int) (framesIn / SAMPLE_RATE), writeStalls);
    }

    private static String muteName(int m) {
        switch (m) {
            case MUTE_APPOPS: return "appops";
            case MUTE_DP: return "dp-90dB";
            case MUTE_PREEXISTING: return "pre-existing";
            default: return "none";
        }
    }

    /** Vocal removal amount 0..100 % (applied live). */
    public void setPct(float p) {
        pct = Math.max(0f, Math.min(100f, p));
        NativeAudioEngine.nativeVocalRemoverSetPct(pct);
    }

    /** Music / Spotify Volume slider (same dB law as {@link MusicSessionDucker#pctToDb}) on the replay track. */
    public void setMusicLevelPct(float levelPct) {
        float db = MusicSessionDucker.pctToDb(levelPct);
        musicGain = (float) Math.pow(10.0, db / 20.0);
    }

    // ==================== start / stop ====================

    /**
     * Starts the pipeline from a fresh projection (takes ownership: it is stopped in {@link #stop}).
     * Source resolution, capture and replay setup run on the worker thread; failures arrive as
     * "ERROR: ..." via the listener. Returns false only for immediate failures.
     */
    public synchronized boolean start(MediaProjection mp, float removalPct, float musicLevelPct) {
        final Thread prevWorker = worker;
        if (running || activeHandles != null || projection != null) {
            stopInternal("restart", false);
        }
        setPct(removalPct);
        setMusicLevelPct(musicLevelPct);
        lastError = "";
        if (mp == null) return failImmediate("no MediaProjection");
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try { mp.stop(); } catch (Throwable ignored) {}
            return failImmediate("RECORD_AUDIO not granted");
        }
        final int gen = ++generation;
        projection = mp;
        projectionCallback = new MediaProjection.Callback() {
            @Override public void onStop() {
                Log.w(TAG, "MediaProjection stopped by system/user (gen " + gen + ")");
                main.post(() -> { if (gen == generation) stopInternal("MediaProjection stopped", true); });
            }
        };
        try { mp.registerCallback(projectionCallback, main); } catch (Throwable ignored) {}
        running = true;
        stopRequested = false;
        muteMethod = MUTE_NONE;
        monoBypass = false;
        rmsDbfs = -120f;
        framesIn = framesOut = writeStalls = 0;
        state = ST_STARTING;
        final MediaProjection proj = mp;
        worker = new Thread(() -> workerMain(gen, proj, prevWorker), "DuduVocalRemover");
        worker.start();
        notifyListener();
        return true;
    }

    private boolean failImmediate(String why) {
        lastError = why;
        state = ST_ERROR;
        notifyListener();
        return false;
    }

    /** Stops replay, restores the original player and releases capture + projection asynchronously. Idempotent. */
    public void stop(String reason) {
        stopInternal(reason, false);
    }

    /**
     * Stops the session and waits up to {@code waitMs} for any pending AppOps PLAY_AUDIO restore
     * to finish (for Activity.onDestroy() / Service.onTaskRemoved() so swiping the app away doesn't
     * leave Spotify muted).
     */
    public void stopAndAwaitRestore(String reason, long waitMs) {
        Future<?> f = stopInternal(reason, false);
        if (f != null && waitMs > 0 && hasPendingMuteRestore(ctx)) {
            try {
                f.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        }
    }

    private Future<?> stopInternal(String reason, boolean isError) {
        final Thread w;
        final AudioHandles handles;
        final MediaProjection mp;
        final MediaProjection.Callback mpCb;
        final int method;
        final boolean had;
        synchronized (this) {
            had = running || activeHandles != null || projection != null || worker != null;
            stopRequested = true;
            running = false;
            generation++; // invalidates pending mute commands / callbacks of the old session
            w = worker;
            worker = null;
            handles = activeHandles;
            activeHandles = null;
            mp = projection;
            projection = null;
            mpCb = projectionCallback;
            projectionCallback = null;
            method = muteMethod;
            muteMethod = MUTE_NONE;
            monoBypass = false;
            rmsDbfs = -120f;
            if (isError) {
                lastError = reason == null ? "stopped" : reason;
                state = ST_ERROR;
            } else {
                state = ST_OFF;
            }
            if (had) Log.i(TAG, "Vocal removal stopping: " + reason + " (mute was " + muteName(method) + ")");
        }
        // 1) Immediately un-mute DP fallback & restore ordinary ducking (fast, non-blocking).
        MusicSessionDucker d = ducker;
        if (d != null) {
            d.setDeepMute(false);
            d.setReplayExclusive(false);
        }
        // 2) Off-main-thread serialized teardown: lets worker fade out, unblocks read/write, waits for
        //    worker to release AudioRecord/AudioTrack in its own finally block, then stops MediaProjection.
        if (had) {
            TEARDOWN.execute(() -> {
                // Give worker a brief chance to finish its 20 ms fade-out cleanly before unblocking.
                if (w != null && w != Thread.currentThread()) {
                    try { w.join(60); } catch (InterruptedException ignored) {}
                }
                if (handles != null) {
                    handles.stopUnblock(); // interrupts READ_BLOCKING / WRITE_BLOCKING safely
                }
                if (w != null && w != Thread.currentThread()) {
                    try { w.join(500); } catch (InterruptedException ignored) {}
                }
                if (mp != null) {
                    try { if (mpCb != null) mp.unregisterCallback(mpCb); } catch (Throwable ignored) {}
                    try { mp.stop(); } catch (Throwable ignored) {}
                }
                Log.i(TAG, "Vocal removal teardown complete: " + reason);
            });
        }
        Future<?> restoreFuture = scheduleRestore(ctx, 4, 1500);
        notifyListener();
        return restoreFuture;
    }

    // ==================== worker ====================

    private void workerMain(final int gen, final MediaProjection mp, final Thread prevWorker) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        if (prevWorker != null && prevWorker != Thread.currentThread()) {
            try { prevWorker.join(300); } catch (InterruptedException ignored) {}
        }
        AudioHandles handles = null;
        try {
            resolveTarget();
            if (!isCurrent(gen)) return;
            AudioRecord rec = buildRecord(mp, targetUid);
            AudioTrack trk;
            try {
                trk = buildTrack();
            } catch (Throwable t) {
                try { rec.release(); } catch (Throwable ignored) {}
                throw t;
            }
            handles = new AudioHandles(rec, trk);
            synchronized (this) {
                if (!isCurrent(gen)) return;
                activeHandles = handles;
            }
            NativeAudioEngine.nativeVocalRemoverReset();
            NativeAudioEngine.nativeVocalRemoverSetPct(pct);
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("capture did not start (is the player capture-allowed?)");
            }
            trk.play();
            state = ST_WAITING;
            postNotify();
            Log.i(TAG, "Capture+replay started: src=" + (targetPkg == null ? "all media" : targetPkg + " uid " + targetUid)
                + " track buf=" + trk.getBufferSizeInFrames() + " fr");
            loop(gen, rec, trk);
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            Log.e(TAG, "Vocal removal worker failed: " + msg, t);
            failFromWorker(gen, msg);
        } finally {
            // Worker thread exclusively owns native AudioRecord/AudioTrack release so release()
            // can NEVER race with an active read()/write()!
            if (handles != null) {
                synchronized (this) {
                    if (activeHandles == handles) activeHandles = null;
                }
                handles.stopUnblock();
                handles.release();
            }
        }
    }

    private boolean isCurrent(int gen) { return running && gen == generation; }

    private void loop(final int gen, final AudioRecord rec, final AudioTrack trk) {
        final short[] in = new short[CHUNK_FRAMES * 2];
        final short[] out = new short[(CHUNK_FRAMES + 1024) * 2];
        final float fadeStep = 1f / (FADE_MS * 0.001f * SAMPLE_RATE);
        final long startMs = SystemClock.elapsedRealtime();
        int loudFrames = 0;
        boolean signalOk = false;
        float msEma = 0f;
        float g = 0f;
        long lastMonoMs = 0, lastRefreshMs = startMs, lastLogMs = startMs;
        while (isCurrent(gen)) {
            int n;
            try {
                n = rec.read(in, 0, in.length, AudioRecord.READ_BLOCKING);
            } catch (Throwable t) {
                failFromWorker(gen, "capture read: " + t.getMessage());
                return;
            }
            if (!isCurrent(gen)) return;
            if (n < 0) {
                if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                    failFromWorker(gen, "capture died (" + n + ")");
                    return;
                }
                SystemClock.sleep(5);
                continue;
            }
            final int frames = n / 2;
            if (frames <= 0) continue;
            framesIn += frames;

            double s2 = 0.0;
            for (int i = 0; i < frames * 2; i++) { int v = in[i]; s2 += (double) v * v; }
            float ms = (float) (s2 / (frames * 2.0) / (32768.0 * 32768.0));
            float chunkDb = (float) (10.0 * Math.log10(Math.max(ms, 1e-12f)));
            msEma = 0.8f * msEma + 0.2f * ms;
            rmsDbfs = (float) Math.max(-120.0, 10.0 * Math.log10(Math.max(msEma, 1e-12f)));

            final long now = SystemClock.elapsedRealtime();
            if (!signalOk) {
                loudFrames = chunkDb > SIGNAL_DBFS ? loudFrames + frames : 0;
                if (loudFrames >= SIGNAL_CONFIRM_FRAMES) {
                    signalOk = true;
                    state = ST_MUTING;
                    postNotify();
                    requestSourceMute(gen);
                } else if (now - startMs > SIGNAL_WAIT_MS) {
                    failFromWorker(gen, "no music detected" + (targetPkg != null ? " from " + shortName(targetPkg) : "")
                        + " — press play, then move the slider again");
                    return;
                }
            }

            int outFrames = NativeAudioEngine.nativeVocalRemoverProcess(in, frames, out);
            final boolean audible = state == ST_ACTIVE && !stopRequested && now >= activeAtMs;
            final float target = audible ? musicGain : 0f;
            if (g == 0f && target == 0f) {
                Arrays.fill(out, 0, outFrames * 2, (short) 0); // muted priming (keeps the track running)
            } else {
                for (int f = 0; f < outFrames; f++) {
                    if (g < target) g = Math.min(target, g + fadeStep);
                    else if (g > target) g = Math.max(target, g - fadeStep);
                    int l = Math.round(out[2 * f] * g);
                    int r = Math.round(out[2 * f + 1] * g);
                    out[2 * f] = (short) Math.max(-32768, Math.min(32767, l));
                    out[2 * f + 1] = (short) Math.max(-32768, Math.min(32767, r));
                }
            }
            int off = 0;
            final int total = outFrames * 2;
            int zeroWrites = 0;
            while (off < total && isCurrent(gen)) {
                int w;
                try {
                    w = trk.write(out, off, total - off, AudioTrack.WRITE_BLOCKING);
                } catch (Throwable t) {
                    failFromWorker(gen, "replay write: " + t.getMessage());
                    return;
                }
                if (w < 0) {
                    if (stopRequested) return;
                    failFromWorker(gen, "replay write error " + w);
                    return;
                }
                if (w == 0) {
                    writeStalls++;
                    if (++zeroWrites > 50) { failFromWorker(gen, "replay stalled"); return; }
                    SystemClock.sleep(2);
                    continue;
                }
                off += w;
            }
            framesOut += outFrames;
            if (stopRequested && g == 0f) return; // fade-out complete

            if (now - lastMonoMs >= 100) {
                lastMonoMs = now;
                boolean mb = NativeAudioEngine.nativeVocalRemoverIsMonoBypassed();
                if (mb != monoBypass) { monoBypass = mb; postNotify(); }
            }
            if (muteMethod == MUTE_DP && now - lastRefreshMs >= 1500) {
                lastRefreshMs = now;
                MusicSessionDucker d = ducker;
                if (d != null) d.refresh(); // catch new player sessions (track change)
            }
            if (now - lastLogMs >= 5000) {
                lastLogMs = now;
                Log.i(TAG, statusSummary());
            }
        }
    }

    private void failFromWorker(final int gen, final String why) {
        main.post(() -> { if (gen == generation && running) stopInternal(why, true); });
    }

    private AudioRecord buildRecord(MediaProjection mp, int uid) {
        AudioPlaybackCaptureConfiguration.Builder cb = new AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN);
        if (uid > 0) cb.addMatchingUid(uid);
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build();
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bytes = Math.max(minBuf > 0 ? minBuf : 0, CHUNK_FRAMES * 4 * 8); // >= 80 ms headroom
        AudioRecord rec = new AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bytes)
            .setAudioPlaybackCaptureConfig(cb.build())
            .build();
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            throw new IllegalStateException("capture AudioRecord not initialized");
        }
        return rec;
    }

    private static AudioTrack buildTrack() {
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE) // never re-captured (no loop)
            .build();
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build();
        int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bytes = Math.max(minBuf > 0 ? minBuf : 0, 4 * 512 * 4); // >= 4 hops of stereo PCM16
        AudioTrack trk = new AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .build();
        if (trk.getState() != AudioTrack.STATE_INITIALIZED) {
            trk.release();
            throw new IllegalStateException("replay AudioTrack not initialized");
        }
        return trk;
    }

    // ==================== source selection ====================

    @SuppressWarnings("deprecation") // getApplicationInfo(String, int): minSdk 29
    private void resolveTarget() {
        PackageManager pm = ctx.getPackageManager();
        Map<String, Integer> installed = new LinkedHashMap<>();
        for (String p : TARGET_PACKAGES) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(p, 0);
                if (ai.uid > 0 && ai.uid != Process.myUid()) installed.put(p, ai.uid);
            } catch (Throwable ignored) {}
        }
        String pick = null;
        String pref = ctx.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).getString(PREF_TARGET_PKG, "");
        if (pref != null && installed.containsKey(pref)) pick = pref;
        if (pick == null && installed.size() > 1) pick = detectPlayingTarget(installed);
        if (pick == null && installed.containsKey(PKG_SPOTIFY)) pick = PKG_SPOTIFY;
        if (pick == null && !installed.isEmpty()) pick = installed.keySet().iterator().next();
        targetPkg = pick;
        targetUid = pick != null ? installed.get(pick) : -1;
        Log.i(TAG, "Target source: " + (pick == null ? "ALL media (no known player installed)" : pick + " uid " + targetUid)
            + " installed=" + installed.keySet());
    }

    private static final Pattern PLAYER_UID = Pattern.compile("u/pid:(\\d+)/\\d+");

    /** Which installed target currently has a started player (dumpsys audio via local ADB). */
    private static String detectPlayingTarget(Map<String, Integer> installed) {
        try {
            String dump = LocalAdbClient.runShell("dumpsys audio | grep 'state:started'");
            for (String line : dump.split("\n")) {
                Matcher m = PLAYER_UID.matcher(line);
                if (!m.find()) continue;
                int uid = Integer.parseInt(m.group(1));
                for (Map.Entry<String, Integer> e : installed.entrySet()) {
                    if (e.getValue() == uid) return e.getKey();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Active player detection skipped: " + t.getMessage());
        }
        return null;
    }

    private static String shortName(String pkg) {
        if (PKG_SPOTIFY.equals(pkg)) return "Spotify";
        if (PKG_YOUTUBE.equals(pkg)) return "YouTube";
        if (PKG_YT_MUSIC.equals(pkg)) return "YouTube Music";
        return pkg;
    }

    // ==================== source mute (AppOps first, -90 dB DynamicsProcessing fallback) ====================

    private void requestSourceMute(final int gen) {
        final String pkg = targetPkg;
        SHELL.execute(() -> {
            if (!isCurrent(gen) || stopRequested) return;
            int method = MUTE_NONE;
            String why = "no target package";
            if (pkg != null) {
                try {
                    method = muteViaAppOps(ctx, pkg, userId(), gen);
                } catch (Throwable t) {
                    why = t.getMessage();
                    Log.w(TAG, "AppOps mute unavailable for " + pkg + ": " + why);
                    // A timeout may still have applied the op: undo through the journal (if it was written).
                    try { restoreFromJournal(ctx); } catch (Throwable ignored) {}
                }
            }
            MusicSessionDucker d = ducker;
            if (method == MUTE_NONE && d != null) {
                d.setDeepMute(true, pkg); // only the target player's sessions (null = all music)
                method = MUTE_DP;
                Log.i(TAG, "Source mute fallback: DynamicsProcessing -90 dB (" + why + ")");
            }
            if (method == MUTE_NONE) {
                failFromWorker(gen, "cannot mute " + (pkg == null ? "music" : shortName(pkg)) + " (" + why + ")");
                return;
            }
            if (d != null) d.setReplayExclusive(true); // replay track owns the music level now
            boolean published;
            synchronized (VocalRemoverSession.this) {
                published = isCurrent(gen) && !stopRequested;
                if (published) {
                    muteMethod = method;
                    activeAtMs = SystemClock.elapsedRealtime() + MUTE_DRAIN_MS;
                    state = ST_ACTIVE;
                }
            }
            if (!published) {
                // Session ended while we were muting: the stop path's AppOps restore is queued behind
                // us on SHELL, but the ducker states we just set must be undone here.
                if (d != null) {
                    if (method == MUTE_DP) d.setDeepMute(false);
                    d.setReplayExclusive(false);
                }
                return;
            }
            postNotify();
            Log.i(TAG, "Source muted via " + muteName(method) + "; replay fading in");
        });
    }

    private static int userId() {
        return Process.myUid() / 100000;
    }

    private static String shell(String cmd) throws IOException {
        return LocalAdbClient.runShell(cmd + "; echo __RC=$?");
    }

    private static final Pattern MODE = Pattern.compile("PLAY_AUDIO:\\s*([a-z]+)");

    /** Effective package mode of PLAY_AUDIO ("allow", "ignore", "default", ...). */
    private static String getPlayAudioMode(int user, String pkg) throws IOException {
        String out = shell("cmd appops get --user " + user + " " + pkg + " PLAY_AUDIO");
        if (!out.contains("__RC=0")) throw new IOException("appops get failed: " + firstLine(out));
        if (out.contains("Uid mode")) throw new IOException("UID-level PLAY_AUDIO override present");
        Matcher m = MODE.matcher(out);
        if (m.find()) return m.group(1);
        if (out.contains("No operations")) return "allow"; // AOSP default for PLAY_AUDIO
        throw new IOException("unparseable appops output: " + firstLine(out));
    }

    private static String firstLine(String s) {
        s = s.trim();
        int i = s.indexOf('\n');
        return i > 0 ? s.substring(0, i) : s;
    }

    /** Durable journal first, then mute, then verify. Returns MUTE_APPOPS / MUTE_PREEXISTING. */
    private static int muteViaAppOps(Context ctx, String pkg, int user, int gen) throws IOException {
        // Anything left over from an unclean exit must be restored before taking a new baseline.
        if (!restoreFromJournal(ctx)) throw new IOException("pending restore failed");
        String baseline = getPlayAudioMode(user, pkg);
        if (!"allow".equals(baseline) && !"default".equals(baseline)) {
            // Already restricted by someone else: do not own (or later "restore") it.
            Log.w(TAG, pkg + " PLAY_AUDIO already '" + baseline + "' — not touching it");
            return MUTE_PREEXISTING;
        }
        boolean committed = journal(ctx).edit()
            .putString(K_PKG, pkg)
            .putInt(K_USER, user)
            .putString(K_BASELINE, baseline)
            .putInt(K_GEN, gen)
            .putLong(K_AT, System.currentTimeMillis())
            .commit();
        if (!committed) throw new IOException("journal commit failed");
        String out = shell("cmd appops set --user " + user + " " + pkg + " PLAY_AUDIO ignore");
        if (!out.contains("__RC=0")) throw new IOException("appops set failed: " + firstLine(out));
        String now = getPlayAudioMode(user, pkg);
        if (!"ignore".equals(now)) throw new IOException("appops readback '" + now + "' after ignore");
        Log.i(TAG, "AppOps: " + pkg + " PLAY_AUDIO ignore (baseline " + baseline + ", user " + user + ")");
        return MUTE_APPOPS;
    }

    private static SharedPreferences journal(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE);
    }

    public static boolean hasPendingMuteRestore(Context ctx) {
        return journal(ctx).getString(K_PKG, null) != null;
    }

    /** Package currently journaled as muted by us (null = none). */
    public static String getPendingMutedPackage(Context ctx) {
        return journal(ctx).getString(K_PKG, null);
    }

    /**
     * Restores the journaled package (if any) and clears the journal after a verified readback.
     * Blocking (shell I/O) — call off the main thread. Returns true when nothing remains pending.
     */
    // Only ever called on the SHELL executor (serialized) — deliberately not holding any lock.
    private static boolean restoreFromJournal(Context ctx) throws IOException {
        SharedPreferences p = journal(ctx);
        String pkg = p.getString(K_PKG, null);
        if (pkg == null) return true;
        int user = p.getInt(K_USER, 0);
        String baseline = p.getString(K_BASELINE, "allow");
        if (!"allow".equals(baseline) && !"default".equals(baseline)) baseline = "allow";
        String out = shell("cmd appops set --user " + user + " " + pkg + " PLAY_AUDIO " + baseline);
        if (!out.contains("__RC=0")) throw new IOException("appops restore failed: " + firstLine(out));
        String now = getPlayAudioMode(user, pkg);
        boolean ok = baseline.equals(now) || ("default".equals(baseline) && "allow".equals(now));
        if (!ok) throw new IOException("restore readback '" + now + "' (wanted " + baseline + ")");
        p.edit().remove(K_PKG).remove(K_USER).remove(K_BASELINE).remove(K_GEN).remove(K_AT).commit();
        Log.i(TAG, "AppOps restored: " + pkg + " PLAY_AUDIO " + baseline + " (journal cleared)");
        return true;
    }

    /** True while a live session in this process owns the journaled AppOps mute. */
    private static boolean liveSessionOwnsMute() {
        VocalRemoverSession s = peek();
        return s != null && s.running && s.muteMethod == MUTE_APPOPS;
    }

    private static Future<?> scheduleRestore(Context ctx, final int attempts, final long gapMs) {
        final Context app = ctx.getApplicationContext();
        return SHELL.submit(() -> {
            for (int a = 1; a <= attempts; a++) {
                if (liveSessionOwnsMute()) return; // a new session took over the (fresh) journal
                if (!hasPendingMuteRestore(app)) return;
                try {
                    if (restoreFromJournal(app)) return;
                } catch (Throwable t) {
                    Log.w(TAG, "Restore attempt " + a + "/" + attempts + " failed: " + t.getMessage());
                }
                if (a < attempts) SystemClock.sleep(gapMs);
            }
            if (hasPendingMuteRestore(app)) {
                Log.e(TAG, "Source still muted: run 'adb shell cmd appops set --user 0 "
                    + getPendingMutedPackage(app) + " PLAY_AUDIO allow' (or use DIAG > Restore Spotify Audio)");
            }
        });
    }

    /**
     * Crash / reboot recovery: if the journal says we left a player muted, restore it (retrying while
     * adbd comes up). Safe on app launch, service start and BOOT_COMPLETED. Returns null if nothing
     * was pending, else a Future that completes when recovery finished (success or give-up).
     */
    public static Future<?> recoverPendingMuteRestoreAsync(Context ctx) {
        if (ctx == null) return null;
        try {
            if (!hasPendingMuteRestore(ctx)) return null;
            if (liveSessionOwnsMute()) return null;
            Log.w(TAG, "Pending source-mute restore found for " + getPendingMutedPackage(ctx) + " — recovering");
            return scheduleRestore(ctx, 8, 3000);
        } catch (Throwable t) {
            Log.e(TAG, "recoverPendingMuteRestoreAsync failed", t);
            return null;
        }
    }

    /**
     * Manual safety button: stops any live session, restores the journal and forces PLAY_AUDIO back
     * to allow for every installed Spotify / YouTube / YouTube Music package that is still ignored.
     */
    @SuppressWarnings("deprecation") // getApplicationInfo(String, int): minSdk 29
    public static void forceRestoreAllAsync(Context ctx, final ResultCallback cb) {
        final Context app = ctx.getApplicationContext();
        VocalRemoverSession s = peek();
        if (s != null && s.running) s.stop("manual restore");
        if (s != null && s.ducker != null) s.ducker.setDeepMute(false);
        final Handler h = new Handler(Looper.getMainLooper());
        SHELL.execute(() -> {
            StringBuilder sb = new StringBuilder();
            boolean ok = true;
            try {
                restoreFromJournal(app);
            } catch (Throwable t) {
                ok = false;
                sb.append("journal: ").append(t.getMessage()).append("; ");
            }
            int user = userId();
            PackageManager pm = app.getPackageManager();
            for (String pkg : TARGET_PACKAGES) {
                try { pm.getApplicationInfo(pkg, 0); } catch (Throwable notInstalled) { continue; }
                try {
                    String mode = getPlayAudioMode(user, pkg);
                    if (!"allow".equals(mode) && !"default".equals(mode)) {
                        String out = shell("cmd appops set --user " + user + " " + pkg + " PLAY_AUDIO allow");
                        if (!out.contains("__RC=0")) throw new IOException("set failed: " + firstLine(out));
                        mode = getPlayAudioMode(user, pkg);
                    }
                    sb.append(shortName(pkg)).append('=').append(mode).append("; ");
                    if (!"allow".equals(mode) && !"default".equals(mode)) ok = false;
                } catch (Throwable t) {
                    ok = false;
                    sb.append(shortName(pkg)).append(": ").append(t.getMessage()).append("; ");
                }
            }
            if (ok && hasPendingMuteRestore(app)) ok = false;
            final boolean fOk = ok;
            final String msg = sb.length() == 0 ? "nothing installed to restore" : sb.toString().trim();
            Log.i(TAG, "Manual restore: ok=" + fOk + " " + msg);
            if (cb != null) h.post(() -> cb.onResult(fOk, msg));
        });
    }

    // ==================== listener ====================

    private void postNotify() {
        main.post(this::notifyListener);
    }

    private void notifyListener() {
        final Listener l = listener;
        if (l == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) l.onVocalRemoverChanged(running, getStatus());
        else main.post(() -> l.onVocalRemoverChanged(running, getStatus()));
    }
}
