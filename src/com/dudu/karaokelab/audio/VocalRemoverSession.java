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
import com.dudu.karaokelab.mode.LowLatencyHalEnabler;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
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
 * Two capture sources feed that same pipeline:
 * <ul>
 *   <li><b>Root capture</b> ({@link #startWithRootCapture}, tried first): {@link RootAudioCaptureMain} runs as
 *       uid 0 via the local adbd and streams PCM over a loopback socket. Works on Spotify, which opts out
 *       of MediaProjection capture (flags 0x400). In its usual re-route mode the player is routed into the
 *       capture instead of the speakers, so routing itself is the mute and AppOps is not touched.</li>
 *   <li><b>MediaProjection</b> ({@link #start}): needs the consent dialog, silent for opted-out players.</li>
 * </ul>
 *
 * Safety contract:
 * <ul>
 *   <li>Signal first: the source is only muted after real audio (&gt; -58 dBFS for ~200 ms) was captured
 *       within 3 s; otherwise the session stops with an error and nothing is muted.</li>
 *   <li>Exception: re-routed root capture takes the player off the speakers as soon as the helper records,
 *       so it is silent until signal is confirmed (up to 8 s, because the re-route disconnects the player's
 *       AAudio stream and it has to reopen it). Without signal the session stops and the route is undone.</li>
 *   <li>Re-routed root capture leaves nothing to restore: AudioService drops the policy when the helper
 *       exits, and the helper exits when our socket closes (also if this app crashes).</li>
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
    /** Re-routing disconnects the player's AAudio stream; it needs time to reopen it. */
    private static final long REROUTE_SIGNAL_WAIT_MS = 8000;
    /** Still silent this long after a re-route although the player was playing: send one "play". */
    private static final long REROUTE_NUDGE_MS = 1500;
    /** Time the player gets to resume on the speakers by itself after the re-route ended. */
    private static final long RESUME_CHECK_MS = 1200;
    /** The music counts as playing at stop time if it was audible this recently in the captured stream. */
    private static final long RECENT_SIGNAL_MS = 1500;
    /** After the mute is confirmed, let the player's already-mixed buffers drain before fading in. */
    private static final long MUTE_DRAIN_MS = 80;
    private static final float FADE_MS = 20f;
    /** Upper bounds for the fade-out on stop: blocks processed, and time for the track to play them. */
    private static final int FADE_MAX_BLOCKS = 6;
    private static final long FADE_PLAYOUT_MS = 150;
    private static final long FADE_JOIN_MS = 350;

    private static final int ST_OFF = 0, ST_STARTING = 1, ST_WAITING = 2, ST_MUTING = 3, ST_ACTIVE = 4, ST_ERROR = 5;
    private static final int MUTE_NONE = 0, MUTE_APPOPS = 1, MUTE_DP = 2, MUTE_PREEXISTING = 3, MUTE_REROUTE = 4;

    private static final int ROOT_ACCEPT_TIMEOUT_MS = 6000;
    /** The helper sends a block every 10 ms (silence included), so a gap this long means it died or hung. */
    private static final int ROOT_READ_TIMEOUT_MS = 3000;
    private static final int ROOT_CHUNK_BYTES = CHUNK_FRAMES * 4;
    /** Loopback backlog above this (100 ms) is dropped down to 20 ms so a stall never becomes permanent delay. */
    private static final int ROOT_MAX_BACKLOG_BYTES = ROOT_CHUNK_BYTES * 10;
    private static final int ROOT_KEEP_BACKLOG_BYTES = ROOT_CHUNK_BYTES * 2;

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

    /** Root helper cleanup after a session (waits seconds for adbd / the player, so it has its own thread). */
    private static final ExecutorService ROOT_OPS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DuduVrRootOps");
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

    /** Where the worker loop reads 48 kHz stereo PCM16 from. */
    private interface PcmSource {
        /** Fills up to {@code buf.length} samples; returns the sample count or a negative AudioRecord error. */
        int read(short[] buf) throws IOException;
    }

    /** Loopback link to the uid-0 {@link RootAudioCaptureMain} process. close() makes the helper exit. */
    private static final class RootLink implements PcmSource {
        private final ServerSocket server;
        private Socket client;
        private DataInputStream in;
        private boolean closed = false;
        private final byte[] raw = new byte[ROOT_CHUNK_BYTES];
        volatile int pid = -1;
        volatile boolean connected = false;
        volatile boolean rerouted = false;
        volatile long droppedBytes = 0;
        /** Launched by us and expected back in the header, so no other local process can feed us audio. */
        final String token = newToken();
        /** setRootHelperActive(true) was called for this link and is still to be undone. */
        volatile boolean helperCounted = false;
        /** The player was playing right before the helper was launched. */
        volatile boolean wasPlaying = false;
        volatile int uid = -1;
        volatile boolean signalSeen = false;
        volatile long lastLoudMs = 0, lastBlockMs = 0;
        /** Drop the backlog down to 20 ms before the next block (start-up delay must not stick). */
        private volatile boolean trimBacklog = true;

        RootLink() throws IOException {
            server = new ServerSocket(0, 4, RootAudioCaptureMain.loopback());
        }

        private static String newToken() {
            byte[] b = new byte[8];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
            return sb.toString();
        }

        void trimBacklog() { trimBacklog = true; }

        /** Whether the music was playing when the capture ended (as opposed to paused by the user). */
        boolean playingAtEnd() {
            return signalSeen ? lastBlockMs - lastLoudMs <= RECENT_SIGNAL_MS : wasPlaying;
        }

        int port() { return server.getLocalPort(); }

        /** Blocks until our helper connected and announced a working capture ("DKVR" + mode byte + token). */
        void awaitHelper() throws IOException {
            final long deadline = SystemClock.elapsedRealtime() + ROOT_ACCEPT_TIMEOUT_MS;
            while (true) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) throw new IOException("root capture helper did not connect");
                Socket s;
                try {
                    server.setSoTimeout((int) left);
                    s = server.accept();
                } catch (SocketTimeoutException e) {
                    throw new IOException("root capture helper did not connect");
                }
                if (handshake(s)) return;
                Log.w(TAG, "Rejected a loopback connection without our token");
                try { s.close(); } catch (IOException ignored) {}
            }
        }

        /** False if the peer is not our helper; throws if it is but cannot be used (or we were stopped). */
        private boolean handshake(Socket s) throws IOException {
            synchronized (this) {
                if (closed) {
                    try { s.close(); } catch (IOException ignored) {}
                    throw new IOException("stopped");
                }
                client = s;
            }
            s.setTcpNoDelay(true);
            s.setSoTimeout(ROOT_READ_TIMEOUT_MS);
            in = new DataInputStream(s.getInputStream());
            byte[] magic = new byte[RootAudioCaptureMain.MAGIC.length];
            byte[] peerToken = new byte[token.length()];
            byte mode;
            try {
                in.readFully(magic);
                mode = in.readByte();
                in.readFully(peerToken);
            } catch (IOException e) {
                return false; // keep listening: the deadline in awaitHelper() still applies
            }
            if (!Arrays.equals(magic, RootAudioCaptureMain.MAGIC)
                || !Arrays.equals(peerToken, token.getBytes(StandardCharsets.US_ASCII))) return false;
            if (mode != RootAudioCaptureMain.MODE_TEE && mode != RootAudioCaptureMain.MODE_REROUTE) {
                throw new IOException("unknown root capture mode " + mode);
            }
            rerouted = mode == RootAudioCaptureMain.MODE_REROUTE;
            connected = true;
            return true;
        }

        @Override public int read(short[] buf) throws IOException {
            if (trimBacklog || in.available() > ROOT_MAX_BACKLOG_BYTES) {
                trimBacklog = false;
                while (in.available() >= ROOT_KEEP_BACKLOG_BYTES + ROOT_CHUNK_BYTES) {
                    in.readFully(raw);
                    droppedBytes += raw.length;
                }
            }
            try {
                in.readFully(raw);
            } catch (EOFException e) {
                throw new IOException("root capture helper exited");
            } catch (SocketTimeoutException e) {
                throw new IOException("root capture helper stalled");
            }
            for (int i = 0; i < raw.length / 2; i++) {
                buf[i] = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8));
            }
            return raw.length / 2;
        }

        /** Idempotent, any thread: wakes accept()/read() and makes the helper drop its AudioPolicy and exit. */
        synchronized void close() {
            closed = true;
            try { server.close(); } catch (IOException ignored) {}
            if (client != null) { try { client.close(); } catch (IOException ignored) {} }
        }
    }

    public interface RootUnavailableListener {
        /** Main thread. Root capture could not be established (nothing was muted); fall back to MediaProjection. */
        void onRootCaptureUnavailable(String why);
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
    private volatile RootUnavailableListener rootUnavailableListener;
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
    private volatile RootLink rootLink;
    /** When a re-routed session last ended with music playing: the player may still be reopening its stream. */
    private volatile long reroutePlayingEndedMs = -60_000;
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
    public void setRootUnavailableListener(RootUnavailableListener l) { rootUnavailableListener = l; }
    /** Ducker used for the -90 dB fallback mute and to pause ordinary ducking while active. */
    public void setDucker(MusicSessionDucker d) { ducker = d; }

    public boolean isRunning() { return running; }
    /** True once the uid-0 helper is connected and capturing. */
    public boolean isRootCaptureLive() {
        RootLink link = rootLink;
        return running && link != null && link.connected;
    }
    public float getPct() { return pct; }
    public String getTargetPackage() { return targetPkg; }
    /** Smoothed RMS of the captured (pre-removal) music in dBFS; -120 when not running. */
    public float getRmsDbfs() { return running ? rmsDbfs : -120f; }
    public boolean isMonoBypassed() { return running && monoBypass; }

    /** "OFF", "CONNECTING...", "PLAY MUSIC...", "MUTING SOURCE...", "ACTIVE (80%)", "MONO BYPASS", "ERROR: ...". */
    public String getStatus() {
        switch (state) {
            case ST_STARTING: return "CONNECTING...";
            case ST_WAITING: return "PLAY MUSIC...";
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
        RootLink link = rootLink;
        return String.format(Locale.US, "%s · via %s · src=%s · %.1f dBFS · mute=%s · in %ds · stalls %d · dropped %dms",
            s, link != null ? "root" : "projection", targetPkg == null ? "all media" : targetPkg, rmsDbfs,
            muteName(muteMethod), (int) (framesIn / SAMPLE_RATE), writeStalls,
            link != null ? link.droppedBytes / (ROOT_CHUNK_BYTES / 10) : 0L);
    }

    private static String muteName(int m) {
        switch (m) {
            case MUTE_APPOPS: return "appops";
            case MUTE_DP: return "dp-90dB";
            case MUTE_PREEXISTING: return "pre-existing";
            case MUTE_REROUTE: return "re-routed";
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
        if (running || activeHandles != null || projection != null || rootLink != null) {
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
        final MediaProjection proj = mp;
        launchWorkerLocked(() -> workerMain(gen, proj, null, prevWorker));
        return true;
    }

    /**
     * Starts the pipeline from the uid-0 {@link RootAudioCaptureMain} helper: no consent dialog, and it
     * also captures players that opt out of MediaProjection (Spotify). Returns false only for immediate
     * failures. If the helper cannot be reached the session ends without an error state and
     * {@link RootUnavailableListener} is called; later failures arrive as "ERROR: ..." like {@link #start}.
     *
     * @param musicLevelPct Music slider; applied only while {@code karaokeActive} (else 100 %)
     */
    public synchronized boolean startWithRootCapture(int initialPct, float musicLevelPct, boolean karaokeActive) {
        final Thread prevWorker = worker;
        if (running || activeHandles != null || projection != null || rootLink != null) {
            stopInternal("restart", false);
        }
        setPct(initialPct);
        setMusicLevelPct(karaokeActive ? musicLevelPct : 100f);
        lastError = "";
        final RootLink link;
        try {
            link = new RootLink();
        } catch (IOException e) {
            Log.w(TAG, "Root capture: no loopback socket: " + e.getMessage());
            return false;
        }
        final int gen = ++generation;
        rootLink = link;
        launchWorkerLocked(() -> workerMain(gen, null, link, prevWorker));
        return true;
    }

    private void launchWorkerLocked(Runnable body) {
        running = true;
        stopRequested = false;
        muteMethod = MUTE_NONE;
        monoBypass = false;
        rmsDbfs = -120f;
        framesIn = framesOut = writeStalls = 0;
        state = ST_STARTING;
        worker = new Thread(body, "DuduVocalRemover");
        worker.start();
        notifyListener();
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
        final RootLink link;
        final MediaProjection mp;
        final MediaProjection.Callback mpCb;
        final int method;
        final boolean had;
        final boolean fadeFirst;
        synchronized (this) {
            // The worker fades the replay out and then closes the link itself (it needs the last blocks).
            fadeFirst = !isError && state == ST_ACTIVE && worker != null && worker.isAlive();
            had = running || activeHandles != null || projection != null || rootLink != null || worker != null;
            stopRequested = true;
            running = false;
            generation++; // invalidates pending mute commands / callbacks of the old session
            w = worker;
            worker = null;
            handles = activeHandles;
            activeHandles = null;
            link = rootLink;
            rootLink = null;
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
        // 0) Root capture: closing the sockets makes the helper drop its AudioPolicy (player back on the
        //    speakers) and exit. The worker's finally block then reaps the PID. While audible, the worker
        //    closes them after its fade-out; the teardown below does it if the worker is stuck.
        if (link != null && !fadeFirst) link.close();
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
                // Let the worker finish its 20 ms fade-out (plus the track's buffer) before unblocking.
                if (w != null && w != Thread.currentThread()) {
                    try { w.join(fadeFirst ? FADE_JOIN_MS : 60); } catch (InterruptedException ignored) {}
                }
                if (link != null) link.close();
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

    /** Exactly one of {@code mp} (MediaProjection capture) and {@code link} (root capture) is non-null. */
    private void workerMain(final int gen, final MediaProjection mp, final RootLink link, final Thread prevWorker) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        if (prevWorker != null && prevWorker != Thread.currentThread()) {
            try { prevWorker.join(FADE_JOIN_MS + 150); } catch (InterruptedException ignored) {}
        }
        AudioHandles handles = null;
        try {
            resolveTarget();
            if (!isCurrent(gen)) return;
            if (link != null) {
                try {
                    connectRootHelper(gen, link);
                } catch (Throwable t) {
                    if (isCurrent(gen)) {
                        Log.w(TAG, "Root capture unavailable", t);
                        rootUnavailable(gen, t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                    }
                    return;
                }
                if (!isCurrent(gen)) return;
            }
            final AudioRecord rec = link == null ? buildRecord(mp, targetUid) : null;
            AudioTrack trk;
            try {
                trk = buildTrack();
            } catch (Throwable t) {
                if (rec != null) { try { rec.release(); } catch (Throwable ignored) {} }
                throw t;
            }
            handles = new AudioHandles(rec, trk);
            synchronized (this) {
                if (!isCurrent(gen)) return;
                activeHandles = handles;
            }
            NativeAudioEngine.nativeVocalRemoverReset();
            NativeAudioEngine.nativeVocalRemoverSetPct(pct);
            if (rec != null) {
                rec.startRecording();
                if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("capture did not start (is the player capture-allowed?)");
                }
            }
            trk.play();
            state = ST_WAITING;
            postNotify();
            Log.i(TAG, "Capture+replay started via " + (link != null ? "root" : "projection") + ": src=" + (targetPkg == null ? "all media" : targetPkg + " uid " + targetUid)
                + " track buf=" + trk.getBufferSizeInFrames() + " fr");
            loop(gen, link != null ? link : buf -> rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING), trk);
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
            if (link != null) {
                link.close();
                releaseRootHelper(link);
            }
        }
    }

    // ==================== root capture helper ====================

    private void connectRootHelper(int gen, RootLink link) throws Exception {
        // A leftover AppOps mute from an earlier session would make a re-routed capture silent.
        if (hasPendingMuteRestore(ctx)) {
            SHELL.submit(() -> restoreFromJournal(ctx)).get(8, TimeUnit.SECONDS);
            if (!isCurrent(gen)) return;
        }
        link.uid = targetUid;
        // Also counts as playing if the previous re-routed session ended a moment ago with music on.
        link.wasPlaying = SystemClock.elapsedRealtime() - reroutePlayingEndedMs < 5000 || isPlayerStarted(link.uid);
        final String launch = rootLaunchCommand(link.port(), link.uid, link.token);
        final String out;
        synchronized (LowLatencyHalEnabler.ROOT_LOCK) {
            if (!isCurrent(gen)) return; // may have waited for a HAL change
            link.helperCounted = true; // from here adbd must not be restarted; undone in releaseRootHelper()
            LowLatencyHalEnabler.setRootHelperActive(true);
            out = LowLatencyHalEnabler.isFirewallEnabled(ctx)
                ? LocalAdbClient.runAsRoot(LowLatencyHalEnabler.firewallAddCommand(), launch)
                : LocalAdbClient.runAsRoot(launch);
        }
        Matcher m = Pattern.compile("(\\d+)\\s*$").matcher(out.trim());
        if (m.find()) link.pid = Integer.parseInt(m.group(1));
        if (!isCurrent(gen)) return;
        try {
            link.awaitHelper();
        } catch (IOException e) {
            if (isCurrent(gen)) logRootHelperOutput();
            throw e;
        }
        Log.i(TAG, "Root capture connected: pid " + link.pid + ", mode " + (link.rerouted ? "re-route" : "tee"));
        if (link.rerouted) {
            synchronized (this) {
                if (!isCurrent(gen)) return; // stopInternal() already released the ducker
                // The capture is taken after the session effects here, so ordinary ducking would be
                // applied on top of the replay's own Music gain.
                MusicSessionDucker d = ducker;
                if (d != null) d.setReplayExclusive(true);
            }
        }
    }

    private String rootLaunchCommand(int port, int uid, String token) {
        // trap: adbd runs this on a PTY and the shell exits at once, so the background child gets SIGHUP,
        // usually before nohup took effect. An ignored signal is inherited across fork and exec.
        // "exec" so that $! is the PID of app_process itself, not of a wrapper shell.
        return "trap '' HUP; rm -f /data/local/tmp/dudu_vr_root.log; APK=$(pm path " + ctx.getPackageName() + " | head -n1 | cut -d: -f2); "
            + "nohup sh -c \"export CLASSPATH='$APK'; exec app_process /system/bin "
            + RootAudioCaptureMain.class.getName() + " " + port + " " + uid + " " + Process.myUid() + " " + token
            + " >/data/local/tmp/dudu_vr_root.log 2>&1\" </dev/null >/dev/null 2>&1 & echo $!";
    }

    /** Copies the helper's own log to logcat (covers failures before its Log calls work, e.g. a bad CLASSPATH). */
    private static void logRootHelperOutput() {
        try {
            Log.w(TAG, "Root helper log:\n" + LocalAdbClient.runShell("tail -n 40 /data/local/tmp/dudu_vr_root.log"));
        } catch (Throwable t) {
            Log.w(TAG, "Root helper log unavailable: " + t.getMessage());
        }
    }

    /**
     * After the link was closed: kills the helper if it did not exit by itself, makes sure the player
     * resumed on the speakers, then lets adbd drop root (only if the firewall/lockdown is enabled).
     */
    private void releaseRootHelper(final RootLink link) {
        if (!link.helperCounted) { // never launched, but an earlier session may have left the drop to us
            ROOT_OPS.execute(() -> { if (rootLink == null) LowLatencyHalEnabler.dropRootIfIdle(ctx); });
            return;
        }
        final int pid = link.pid;
        final boolean resume = link.rerouted && link.playingAtEnd();
        if (resume) reroutePlayingEndedMs = SystemClock.elapsedRealtime();
        ROOT_OPS.execute(() -> {
            synchronized (LowLatencyHalEnabler.ROOT_LOCK) {
                try {
                    // The cmdline check protects against PID reuse. adbd is still root here (we made it so);
                    // had it restarted since, init would have killed the helper along with it.
                    if (pid > 1) {
                        LocalAdbClient.runShell("for i in 1 2 3 4 5; do grep -q RootAudioCaptureMain /proc/" + pid
                            + "/cmdline 2>/dev/null || exit 0; sleep 0.1; done; kill -9 " + pid);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Root helper cleanup skipped: " + t.getMessage());
                } finally {
                    LowLatencyHalEnabler.setRootHelperActive(false);
                }
            }
            if (resume) {
                SystemClock.sleep(RESUME_CHECK_MS);
                // A session started meanwhile does its own check (see reroutePlayingEndedMs).
                if (!running && !isPlayerStarted(link.uid) && !isPlayerStarted(-1)) {
                    dispatchPlay("player did not resume after the re-route ended");
                }
            }
            // A newer root session needs adbd as root and does this itself when it ends.
            if (rootLink == null) LowLatencyHalEnabler.dropRootIfIdle(ctx);
        });
    }

    /** Best effort: is this uid (or, if not positive, any other app with USAGE_MEDIA) playing right now? */
    private static boolean isPlayerStarted(int uid) {
        try {
            for (String line : LocalAdbClient.runShell("dumpsys audio | grep 'state:started'").split("\n")) {
                Matcher m = PLAYER_UID.matcher(line);
                if (!m.find()) continue;
                int u = Integer.parseInt(m.group(1));
                if (uid > 0 ? u == uid : u != Process.myUid() && line.contains("usage=USAGE_MEDIA")) return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Player state unknown: " + t.getMessage());
        }
        return false;
    }

    private static void dispatchPlay(String why) {
        try {
            LocalAdbClient.runShell("cmd media_session dispatch play");
            Log.i(TAG, "Sent media PLAY: " + why);
        } catch (Throwable t) {
            Log.w(TAG, "media PLAY failed: " + t.getMessage());
        }
    }

    private void rootUnavailable(final int gen, final String why) {
        main.post(() -> {
            if (gen != generation || !running) return;
            stopInternal("root capture unavailable: " + why, false);
            RootUnavailableListener l = rootUnavailableListener;
            if (l != null) l.onRootCaptureUnavailable(why);
        });
    }

    private boolean isCurrent(int gen) { return running && gen == generation; }

    private void loop(final int gen, final PcmSource src, final AudioTrack trk) {
        final short[] in = new short[CHUNK_FRAMES * 2];
        final short[] out = new short[(CHUNK_FRAMES + 1024) * 2];
        final float fadeStep = 1f / (FADE_MS * 0.001f * SAMPLE_RATE);
        final long startMs = SystemClock.elapsedRealtime();
        int loudFrames = 0;
        boolean signalOk = false;
        float msEma = 0f;
        float g = 0f;
        long lastMonoMs = 0, lastRefreshMs = startMs, lastLogMs = startMs;
        final RootLink link = src instanceof RootLink ? (RootLink) src : null;
        final boolean rerouted = link != null && link.rerouted;
        final long signalWaitMs = rerouted ? REROUTE_SIGNAL_WAIT_MS : SIGNAL_WAIT_MS;
        boolean nudged = false;
        long written = 0;
        int fadeBlocks = 0;
        boolean wasAudible = false;
        while (true) {
            // After a stop keep going for a few blocks until the replay has faded out. Shared session
            // fields may belong to a newer session by then, so only touch them while current.
            if (!isCurrent(gen) && (g == 0f || ++fadeBlocks > FADE_MAX_BLOCKS)) {
                if (wasAudible) awaitPlayout(trk, written);
                return;
            }
            int n;
            try {
                n = src.read(in);
            } catch (Throwable t) {
                if (!isCurrent(gen)) return; // stop() closed the source under us
                failFromWorker(gen, "capture read: " + t.getMessage());
                return;
            }
            if (n < 0) {
                if (!isCurrent(gen)) return;
                if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                    failFromWorker(gen, "capture died (" + n + ")");
                    return;
                }
                SystemClock.sleep(5);
                continue;
            }
            final int frames = n / 2;
            if (frames <= 0) continue;
            final boolean current = isCurrent(gen);
            if (current) framesIn += frames;

            double s2 = 0.0;
            for (int i = 0; i < frames * 2; i++) { int v = in[i]; s2 += (double) v * v; }
            float ms = (float) (s2 / (frames * 2.0) / (32768.0 * 32768.0));
            float chunkDb = (float) (10.0 * Math.log10(Math.max(ms, 1e-12f)));
            msEma = 0.8f * msEma + 0.2f * ms;
            if (current) rmsDbfs = (float) Math.max(-120.0, 10.0 * Math.log10(Math.max(msEma, 1e-12f)));

            final long now = SystemClock.elapsedRealtime();
            if (link != null) {
                link.lastBlockMs = now;
                if (chunkDb > SIGNAL_DBFS) link.lastLoudMs = now;
            }
            if (current && !signalOk) {
                loudFrames = chunkDb > SIGNAL_DBFS ? loudFrames + frames : 0;
                if (loudFrames >= SIGNAL_CONFIRM_FRAMES) {
                    signalOk = true;
                    if (link != null) {
                        link.signalSeen = true;
                        link.trimBacklog(); // still inaudible: shed what piled up while the track started
                    }
                    if (rerouted) {
                        activateRerouted(gen);
                    } else {
                        state = ST_MUTING;
                        postNotify();
                        requestSourceMute(gen);
                    }
                } else if (rerouted && !nudged && link.wasPlaying && loudFrames == 0
                    && now - startMs > REROUTE_NUDGE_MS) {
                    nudged = true;
                    SHELL.execute(() -> {
                        if (isCurrent(gen) && !link.signalSeen) dispatchPlay("no signal after the re-route");
                    });
                } else if (now - startMs > signalWaitMs) {
                    failFromWorker(gen, "no music detected" + (targetPkg != null ? " from " + shortName(targetPkg) : "")
                        + " — press play, then move the slider again");
                    return;
                }
            }

            int outFrames = NativeAudioEngine.nativeVocalRemoverProcess(in, frames, out);
            final boolean audible = isCurrent(gen) && state == ST_ACTIVE && now >= activeAtMs;
            final float target = audible ? musicGain : 0f;
            wasAudible |= audible;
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
            while (off < total) {
                int w;
                try {
                    w = trk.write(out, off, total - off, AudioTrack.WRITE_BLOCKING);
                } catch (Throwable t) {
                    failFromWorker(gen, "replay write: " + t.getMessage());
                    return;
                }
                if (w < 0) {
                    failFromWorker(gen, "replay write error " + w);
                    return;
                }
                if (w == 0) {
                    if (!isCurrent(gen)) return; // teardown paused the track
                    writeStalls++;
                    if (++zeroWrites > 50) { failFromWorker(gen, "replay stalled"); return; }
                    SystemClock.sleep(2);
                    continue;
                }
                off += w;
            }
            written += outFrames;
            if (!isCurrent(gen)) continue;
            framesOut += outFrames;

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

    /** Lets the track play what was written (ending in the fade-out), so releasing it does not cut it off. */
    private static void awaitPlayout(AudioTrack trk, long written) {
        final long deadline = SystemClock.elapsedRealtime() + FADE_PLAYOUT_MS;
        try {
            while ((int) written - trk.getPlaybackHeadPosition() > 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(5);
            }
        } catch (Throwable ignored) {}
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

    /**
     * Re-routed root capture: the player already left the speakers when the helper registered its policy.
     * AppOps / DynamicsProcessing must stay untouched, they would silence the captured signal too.
     */
    private void activateRerouted(int gen) {
        synchronized (this) {
            if (!isCurrent(gen) || stopRequested) return;
            muteMethod = MUTE_REROUTE;
            activeAtMs = SystemClock.elapsedRealtime();
            state = ST_ACTIVE;
        }
        postNotify();
        Log.i(TAG, "Source re-routed into the capture; replay fading in");
    }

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
