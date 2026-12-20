package com.dudu.karaokelab.audio;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import java.util.Locale;

/**
 * Android 10+ (used on Android 13) AudioPlaybackCapture -> native E3 music FIFO.
 *
 * Captures other apps' USAGE_MEDIA / USAGE_GAME / USAGE_UNKNOWN playback (Spotify, YouTube...) as
 * 48 kHz stereo PCM16 and pushes 10 ms chunks into the lock-free native ring that the E3 USB OUT
 * stream mixes in AFTER the vocal chain (0 ms added vocal latency).
 *
 * Requirements: RECORD_AUDIO granted, a MediaProjection obtained while KaraokeService is in the
 * foreground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION. Never throws to callers; if the
 * projection is revoked or the capture dies it stops itself and reports via {@link Listener}.
 */
public class PlaybackCaptureBridge {
    private static final String TAG = "DUDU_MUSIC";
    public static final int SAMPLE_RATE = 48000;
    public static final int CHUNK_FRAMES = 480; // 10 ms

    public interface Listener {
        /** Main thread. running=false means capture ended (reason says why). */
        void onMusicCaptureStateChanged(boolean running, String reason);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;

    private MediaProjection projection;
    private AudioRecord record;
    private Thread reader;
    private volatile boolean running = false;

    private volatile float rmsDbfs = -120f;
    private volatile float peakDbfs = -120f;
    private volatile long framesCaptured = 0;
    private volatile long framesPushedOk = 0;
    private volatile long framesRejected = 0;
    private volatile long readErrors = 0;
    private volatile String lastError = "";

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            Log.w(TAG, "MediaProjection stopped by system/user");
            main.post(() -> stop("MediaProjection stopped"));
        }
    };

    public PlaybackCaptureBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public void setListener(Listener l) { listener = l; }

    public boolean isRunning() { return running; }
    /** Smoothed RMS of the captured stereo music in dBFS (-120 = silence / not running). */
    public float getMusicRmsDbfs() { return running ? rmsDbfs : -120f; }
    public float getMusicPeakDbfs() { return running ? peakDbfs : -120f; }
    public long getFramesCaptured() { return framesCaptured; }
    public String getLastError() { return lastError; }

    public String statusSummary() {
        if (!running) return lastError.isEmpty() ? "Music capture OFF" : ("Music capture OFF (" + lastError + ")");
        return String.format(Locale.US, "Music %.1f dBFS (pk %.1f) · %ds captured · rej %d · err %d",
            rmsDbfs, peakDbfs, (int) (framesCaptured / SAMPLE_RATE), framesRejected, readErrors);
    }

    /**
     * Starts capturing from the given projection (takes ownership: it is stopped in {@link #stop}).
     * Returns false (and releases everything, including the projection) on failure.
     */
    public synchronized boolean start(MediaProjection mp) {
        stopInternal(null, false);
        lastError = "";
        if (mp == null) { lastError = "no MediaProjection"; return false; }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastError = "RECORD_AUDIO not granted";
            safeStopProjection(mp);
            return false;
        }
        projection = mp;
        try {
            projection.registerCallback(projectionCallback, main);
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
            AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf > 0 ? minBuf : 0, CHUNK_FRAMES * 4 * 4); // >= 40 ms
            record = new AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufBytes)
                .setAudioPlaybackCaptureConfig(cfg)
                .build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord not initialized");
            }
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("AudioRecord did not start recording");
            }
            Log.i(TAG, "Playback capture started: " + record.getSampleRate() + " Hz, ch=" + record.getChannelCount()
                + ", buf=" + bufBytes + " B (min " + minBuf + ")");
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.e(TAG, "Playback capture start failed: " + lastError, t);
            stopInternal(null, false);
            return false;
        }

        NativeAudioEngine.nativeClearMusicPcm();
        rmsDbfs = -120f;
        peakDbfs = -120f;
        framesCaptured = 0;
        framesPushedOk = 0;
        framesRejected = 0;
        readErrors = 0;
        running = true;
        final AudioRecord rec = record;
        reader = new Thread(() -> readLoop(rec), "MusicCaptureReader");
        reader.start();
        notifyState(true, "started");
        return true;
    }

    private void readLoop(AudioRecord rec) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        final short[] buf = new short[CHUNK_FRAMES * 2];
        float msEma = 0f;
        long lastLogNs = System.nanoTime();
        while (running) {
            int n;
            try {
                n = rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
            } catch (Throwable t) {
                lastError = "read: " + t.getMessage();
                Log.e(TAG, "AudioRecord.read threw", t);
                break;
            }
            if (!running) break;
            if (n < 0) {
                readErrors++;
                lastError = "read error " + n;
                if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                    Log.e(TAG, "AudioRecord.read fatal error " + n + "; stopping capture");
                    break;
                }
                try { Thread.sleep(10); } catch (InterruptedException e) { break; }
                continue;
            }
            int frames = n / 2;
            if (frames <= 0) continue;

            // RMS / peak (dBFS) of the interleaved stereo chunk
            double s2 = 0.0;
            int pk = 0;
            for (int i = 0; i < frames * 2; i++) {
                int v = buf[i];
                s2 += (double) v * v;
                int a = Math.abs(v);
                if (a > pk) pk = a;
            }
            float ms = (float) (s2 / (frames * 2.0) / (32768.0 * 32768.0));
            msEma = 0.8f * msEma + 0.2f * ms;
            rmsDbfs = (float) Math.max(-120.0, 10.0 * Math.log10(Math.max(msEma, 1e-12f)));
            peakDbfs = (float) Math.max(-120.0, 20.0 * Math.log10(Math.max(pk / 32768.0, 1e-6)));

            int pushed = NativeAudioEngine.nativePushMusicPcm(buf, frames);
            framesCaptured += frames;
            framesPushedOk += pushed;
            if (pushed < frames) framesRejected += (frames - pushed);

            long now = System.nanoTime();
            if (now - lastLogNs >= 2_000_000_000L) {
                lastLogNs = now;
                Log.i(TAG, String.format(Locale.US,
                    "capture rms=%.1f dBFS peak=%.1f dBFS frames=%d pushed=%d rejected=%d readErr=%d%s",
                    rmsDbfs, peakDbfs, framesCaptured, framesPushedOk, framesRejected, readErrors,
                    rmsDbfs <= -90f ? "  (SILENT: is Spotify/YouTube playing & capture-allowed?)" : ""));
            }
        }
        if (running) {
            // Capture died on its own: tear down on the main thread.
            main.post(() -> stop(lastError.isEmpty() ? "capture ended" : lastError));
        }
    }

    /** Stops capture and releases AudioRecord + MediaProjection. Safe to call repeatedly. */
    public synchronized void stop(String reason) {
        boolean wasRunning = running || record != null || projection != null;
        stopInternal(reason, wasRunning);
    }

    private void stopInternal(String reason, boolean notify) {
        running = false;
        AudioRecord rec = record;
        if (rec != null) {
            try { rec.stop(); } catch (Throwable ignored) {} // unblocks READ_BLOCKING
        }
        Thread t = reader;
        reader = null;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(500); } catch (InterruptedException ignored) {}
        }
        if (rec != null) {
            try { rec.release(); } catch (Throwable ignored) {}
        }
        record = null;
        MediaProjection mp = projection;
        projection = null;
        if (mp != null) {
            try { mp.unregisterCallback(projectionCallback); } catch (Throwable ignored) {}
            safeStopProjection(mp);
        }
        try { NativeAudioEngine.nativeClearMusicPcm(); } catch (Throwable ignored) {}
        rmsDbfs = -120f;
        peakDbfs = -120f;
        if (notify) {
            Log.i(TAG, "Playback capture stopped: " + reason);
            notifyState(false, reason == null ? "stopped" : reason);
        }
    }

    private static void safeStopProjection(MediaProjection mp) {
        try { mp.stop(); } catch (Throwable ignored) {}
    }

    private void notifyState(boolean on, String reason) {
        final Listener l = listener;
        if (l == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) l.onMusicCaptureStateChanged(on, reason);
        else main.post(() -> l.onMusicCaptureStateChanged(on, reason));
    }
}
