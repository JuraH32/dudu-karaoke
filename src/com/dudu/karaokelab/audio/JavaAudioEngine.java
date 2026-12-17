package com.dudu.karaokelab.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Process;
import android.util.Log;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Java AudioTrack (PERFORMANCE_MODE_LOW_LATENCY) + AudioRecord baseline backend.
 * Feeds the exact same C++ VocalChain DSP and C++ FFT deconvolution latency analyzer via JNI.
 */
public class JavaAudioEngine {
    private static final String TAG = "JavaAudioEngine";

    private final Context ctx;
    private AudioTrack track;
    private AudioRecord record;
    private EngineConfig cfg;
    private int outRate = 48000;
    private int inRate = 48000;
    private int outBurst = 256;
    private int inBurst = 256;
    private double openMs = 0;
    private String lastError = "";
    private String effectsDisabledLog = "";

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean testing = new AtomicBoolean(false);
    private final AtomicBoolean karaokeEnabled = new AtomicBoolean(false);
    private Thread inThread;
    private Thread outThread;

    // Lock-free SPSC ring (inRate mono floats) between inThread and outThread
    private static final int RING_CAP = 32768;
    private static final int RING_MASK = RING_CAP - 1;
    private final float[] ringBuf = new float[RING_CAP];
    private volatile long ringW = 0;
    private volatile long ringR = 0;

    // Chirp test state
    private volatile float[] chirpRef;
    private volatile float[] rxCapture;
    private volatile int rxCapturePos = 0;
    private volatile int chirpWritePos = 0;
    private volatile int chirpPreRoll = 0;
    private volatile boolean chirpArmed = false;
    private volatile boolean chirpRecording = false;
    private volatile int chirpChanMask = 3;
    private volatile float chirpGain = 0.35f;
    private volatile long txFramesWritten = 0;
    private volatile long rxFramesRead = 0;
    private volatile int chirpStartRxPos = -1;
    private volatile long chirpStartTxNs = 0;
    private volatile long rxFirstNs = 0;

    private volatile double repOutMs = -1;
    private volatile double repInMs = -1;

    public JavaAudioEngine(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public boolean open(EngineConfig c) {
        close();
        this.cfg = c.copy();
        long t0 = System.nanoTime();
        lastError = "";
        effectsDisabledLog = "";
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            int nativeRate = parseIntProp(am, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE, 48000);
            int nativeBurst = parseIntProp(am, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER, 256);
            this.outRate = (c.sampleRate > 0) ? c.sampleRate : nativeRate;
            this.inRate = (c.sampleRate < 0) ? (-c.sampleRate) : Math.min(outRate, 48000);
            this.outBurst = Math.max(64, nativeBurst);
            this.inBurst = Math.max(64, (int) Math.round(outBurst * (double) inRate / outRate));

            AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(mapUsage(c.outputUsage))
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build();

            AudioFormat outFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(outRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();

            int trackPerf = (c.perfMode == EngineConfig.PERF_NONE)
                ? AudioTrack.PERFORMANCE_MODE_NONE
                : AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;

            // Leave bufferSizeInBytes unset so Android picks minimum legal FAST track size!
            track = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(outFmt)
                .setPerformanceMode(trackPerf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

            if (c.bufferBursts > 0) {
                // Never shrink below NormalMixer's natural tick (e.g. 1920 frames on DUDU7) or AudioTrack underruns!
                int minSafe = Math.max(outBurst * 2, track.getBufferCapacityInFrames() / 4);
                int reqFrames = Math.min(track.getBufferCapacityInFrames(), Math.max(minSafe, c.bufferBursts * outBurst));
                if (reqFrames > 0) track.setBufferSizeInFrames(reqFrames);
            }
            if (c.outDeviceId > 0) {
                AudioDeviceInfo dev = findDevice(am, AudioManager.GET_DEVICES_OUTPUTS, c.outDeviceId);
                if (dev != null) track.setPreferredDevice(dev);
            }

            int chMask = (c.inChannels == 2) ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
            int minInBytes = AudioRecord.getMinBufferSize(inRate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minInBytes <= 0) minInBytes = inBurst * 4;

            AudioFormat inFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(inRate)
                .setChannelMask(chMask)
                .build();

            record = new AudioRecord.Builder()
                .setAudioSource(c.inputPreset)
                .setAudioFormat(inFmt)
                .setBufferSizeInBytes(minInBytes)
                .build();

            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                lastError = "AudioRecord failed to initialize (preset=" + c.inputPreset + ")";
                close();
                return false;
            }
            if (c.inDeviceId > 0) {
                AudioDeviceInfo dev = findDevice(am, AudioManager.GET_DEVICES_INPUTS, c.inDeviceId);
                if (dev != null) record.setPreferredDevice(dev);
            }

            // Explicitly inspect and disable platform input effects if attached
            disablePlatformEffects(record.getAudioSessionId());
            NativeAudioEngine.nativePrepareJavaVocal(inRate);
            openMs = (System.nanoTime() - t0) * 1e-6;
            return true;
        } catch (Throwable t) {
            lastError = "Java open error: " + t.getMessage();
            Log.e(TAG, lastError, t);
            close();
            return false;
        }
    }

    private void disablePlatformEffects(int sessionId) {
        StringBuilder sb = new StringBuilder();
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) {
                    aec.setEnabled(false);
                    sb.append("AEC(ctl=").append(aec.hasControl()).append(") ");
                    aec.release();
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor ns = NoiseSuppressor.create(sessionId);
                if (ns != null) {
                    ns.setEnabled(false);
                    sb.append("NS(ctl=").append(ns.hasControl()).append(") ");
                    ns.release();
                }
            }
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl agc = AutomaticGainControl.create(sessionId);
                if (agc != null) {
                    agc.setEnabled(false);
                    sb.append("AGC(ctl=").append(agc.hasControl()).append(") ");
                    agc.release();
                }
            }
        } catch (Throwable ignored) {}
        effectsDisabledLog = sb.toString().trim();
    }

    public boolean start() {
        if (track == null || record == null) return false;
        running.set(true);
        txFramesWritten = 0;
        rxFramesRead = 0;
        ringW = 0;
        ringR = 0;
        repOutMs = -1;
        repInMs = -1;

        record.startRecording();
        track.play();
        inThread = new Thread(this::inLoop, "JavaAudioIn");
        outThread = new Thread(this::outLoop, "JavaAudioOut");
        inThread.start();
        outThread.start();
        return true;
    }

    public void setKaraokeEnabled(boolean on) {
        karaokeEnabled.set(on);
        NativeAudioEngine.nativeSetKaraokeEnabled(on);
    }

    public void stop() {
        running.set(false);
        try { if (track != null) track.stop(); } catch (Throwable ignored) {}
        try { if (record != null) record.stop(); } catch (Throwable ignored) {}
        if (inThread != null) {
            try { inThread.join(600); } catch (InterruptedException ignored) {}
            inThread = null;
        }
        if (outThread != null) {
            try { outThread.join(600); } catch (InterruptedException ignored) {}
            outThread = null;
        }
    }

    public void close() {
        stop();
        try { if (track != null) track.release(); } catch (Throwable ignored) {}
        try { if (record != null) record.release(); } catch (Throwable ignored) {}
        track = null;
        record = null;
    }

    public boolean isRunning() {
        return running.get();
    }

    private void inLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (SecurityException e) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        }

        final int inCh = (cfg.inChannels == 2) ? 2 : 1;
        final int frames = inBurst;
        final short[] inShort = new short[frames * inCh];
        final float[] mono = new float[frames];
        final AudioTimestamp inTs = new AudioTimestamp();
        int tick = 0;

        while (running.get()) {
            int readShorts = record.read(inShort, 0, inShort.length, AudioRecord.READ_BLOCKING);
            if (readShorts <= 0) continue;
            int readFrames = readShorts / inCh;
            if (inCh == 1) {
                for (int i = 0; i < readFrames; i++) mono[i] = inShort[i] * (1.0f / 32768.0f);
            } else {
                int mode = cfg.inputChannelMode;
                for (int i = 0; i < readFrames; i++) {
                    float l = inShort[i * 2] * (1.0f / 32768.0f);
                    float r = inShort[i * 2 + 1] * (1.0f / 32768.0f);
                    if (mode == EngineConfig.CH_MODE_L) mono[i] = l;
                    else if (mode == EngineConfig.CH_MODE_R) mono[i] = r;
                    else mono[i] = l + r;
                }
            }

            if (chirpRecording && rxCapture != null) {
                if (rxCapturePos == 0) rxFirstNs = System.nanoTime() - (long) (readFrames * 1e9 / inRate);
                int capLeft = rxCapture.length - rxCapturePos;
                int copy = Math.min(readFrames, capLeft);
                if (copy > 0) {
                    System.arraycopy(mono, 0, rxCapture, rxCapturePos, copy);
                    rxCapturePos += copy;
                }
                if (rxCapturePos >= rxCapture.length) chirpRecording = false;
            }
            rxFramesRead += readFrames;

            long wi = ringW;
            long ri = ringR;
            int avail = RING_CAP - (int) (wi - ri);
            int toWrite = Math.min(readFrames, avail);
            for (int i = 0; i < toWrite; i++) ringBuf[(int) ((wi + i) & RING_MASK)] = mono[i];
            ringW = wi + toWrite;

            if ((++tick % 12) == 0) {
                long now = System.nanoTime();
                if (record.getTimestamp(inTs, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && inTs.nanoTime > 0) {
                    double capNow = inTs.framePosition + (now - inTs.nanoTime) * (inRate / 1e9);
                    double li = (capNow - rxFramesRead) * 1000.0 / inRate;
                    if (li >= 0 && li < 500) repInMs = li;
                }
            }
        }
    }

    private void outLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (SecurityException e) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        }

        final int ratio = Math.max(1, (int) Math.round((double) outRate / inRate));
        final int outFrames = outBurst;
        final int inNeed = Math.max(1, outFrames / ratio);
        final float[] mono = new float[inNeed];
        final float[] outStereo = new float[outFrames * 2];
        final AudioTimestamp outTs = new AudioTimestamp();
        int tick = 0;

        while (running.get()) {
            if (testing.get()) {
                Arrays.fill(outStereo, 0f);
                if (chirpArmed && chirpRef != null) {
                    if (chirpWritePos == 0) {
                        chirpStartTxNs = System.nanoTime();
                        chirpStartRxPos = rxCapturePos;
                    }
                    int take = Math.min(outFrames, chirpRef.length - chirpWritePos);
                    for (int i = 0; i < take; i++) {
                        float v = chirpRef[chirpWritePos + i] * chirpGain;
                        outStereo[i * 2]     = ((chirpChanMask & 1) != 0) ? v : 0f;
                        outStereo[i * 2 + 1] = ((chirpChanMask & 2) != 0) ? v : 0f;
                    }
                    chirpWritePos += take;
                    if (chirpWritePos >= chirpRef.length) chirpArmed = false;
                }
            } else {
                long wi = ringW;
                long ri = ringR;
                long avail = wi - ri;
                if (avail > inNeed * 6L) {
                    ri = wi - inNeed * 2L;
                    avail = wi - ri;
                }
                int got = (int) Math.min(avail, inNeed);
                for (int i = 0; i < got; i++) mono[i] = ringBuf[(int) ((ri + i) & RING_MASK)];
                for (int i = got; i < inNeed; i++) mono[i] = 0f;
                ringR = ri + got;

                NativeAudioEngine.nativeProcessJavaVocal(mono, inNeed);
                for (int i = 0; i < inNeed; i++) {
                    float v = mono[i];
                    for (int k = 0; k < ratio; k++) {
                        int oi = (i * ratio + k) * 2;
                        if (oi + 1 < outStereo.length) {
                            outStereo[oi] = v;
                            outStereo[oi + 1] = v;
                        }
                    }
                }
            }

            int written = track.write(outStereo, 0, outStereo.length, AudioTrack.WRITE_BLOCKING);
            if (written > 0) txFramesWritten += written / 2;

            if ((++tick % 16) == 0) {
                long now = System.nanoTime();
                if (track.getTimestamp(outTs) && outTs.nanoTime > 0) {
                    double hwNow = outTs.framePosition + (now - outTs.nanoTime) * (outRate / 1e9);
                    double lo = (txFramesWritten - hwNow) * 1000.0 / outRate;
                    if (lo > 0 && lo < 500) repOutMs = lo;
                }
            }
        }
    }

    public String runSingleLatencyTest(int signalType, double distMeters, double cabinTempC,
                                       int chanMask, float txGainDb, double maxLagMs) {
        if (!running.get() || track == null || record == null) {
            return "{\"ok\":false,\"reason\":\"ENGINE_NOT_RUNNING\",\"verdict\":\"FAILED\"}";
        }
        float[] txRef = NativeAudioEngine.nativeGenerateSignal(signalType, outRate);
        float[] rxRef = (inRate == outRate) ? txRef : NativeAudioEngine.nativeGenerateSignal(signalType, inRate);
        int preRoll = (int) Math.round(0.20 * inRate);
        int totalSamples = preRoll + (int) Math.round((maxLagMs / 1000.0) * inRate) + rxRef.length + (int) Math.round(0.15 * inRate);

        rxCapture = new float[totalSamples];
        rxCapturePos = 0;
        chirpRef = txRef;
        chirpWritePos = 0;
        chirpPreRoll = preRoll;
        chirpChanMask = chanMask;
        chirpGain = (float) Math.min(0.85, Math.pow(10.0, txGainDb / 20.0));
        chirpStartRxPos = -1;
        chirpStartTxNs = 0;
        rxFirstNs = 0;

        int xrBefore = track.getUnderrunCount();
        testing.set(true);
        chirpRecording = true;

        long deadline = System.currentTimeMillis() + 600;
        while (rxCapturePos < preRoll && System.currentTimeMillis() < deadline && running.get()) {
            sleepQuiet(5);
        }
        int rxPosAtArm = rxCapturePos;
        chirpArmed = true;

        long capDeadline = System.currentTimeMillis() + (long) (maxLagMs + 1500);
        while (chirpRecording && System.currentTimeMillis() < capDeadline && running.get()) {
            sleepQuiet(15);
        }
        chirpArmed = false;
        chirpRecording = false;
        testing.set(false);
        int xrAfter = track.getUnderrunCount();

        double burstMs = 1000.0 * outBurst / outRate;
        double offsetMs;
        if (chirpStartTxNs > 0 && rxFirstNs > 0) {
            double preRollMs = 1000.0 * preRoll / inRate;
            double txElapsedMs = (chirpStartTxNs - rxFirstNs) * 1e-6;
            offsetMs = preRollMs - txElapsedMs;
        } else {
            int actualStartPos = (chirpStartRxPos >= 0) ? chirpStartRxPos : rxPosAtArm;
            offsetMs = 1000.0 * (preRoll - actualStartPos) / inRate;
        }
        return NativeAudioEngine.nativeAnalyzeExternalCapture(
            rxCapture, rxRef, inRate, preRoll, signalType, maxLagMs, offsetMs,
            repOutMs, repInMs, distMeters, cabinTempC, burstMs, Math.max(0, xrAfter - xrBefore)
        );
    }

    public String getTelemetryJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("open", track != null && record != null);
            root.put("running", running.get());
            root.put("backend", "Java AudioTrack+AudioRecord");
            root.put("error", lastError + (effectsDisabledLog.isEmpty() ? "" : " [FX off: " + effectsDisabledLog + "]"));
            root.put("open_ms", openMs);

            JSONObject actual = new JSONObject();
            actual.put("rate_in", inRate);
            actual.put("rate_out", outRate);
            actual.put("burst_in", inBurst);
            actual.put("burst_out", outBurst);
            actual.put("buf_in", record != null ? record.getBufferSizeInFrames() : 0);
            actual.put("buf_out", track != null ? track.getBufferSizeInFrames() : 0);
            actual.put("cap_out", track != null ? track.getBufferCapacityInFrames() : 0);
            actual.put("perf_in", EngineConfig.PERF_NONE); // AudioRecord has no public FAST API
            actual.put("perf_out", (track != null && track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                ? EngineConfig.PERF_LOW_LATENCY : EngineConfig.PERF_NONE);
            actual.put("sharing_in", 1);
            actual.put("sharing_out", 1);
            actual.put("mmap_in", false);
            actual.put("mmap_out", false);
            actual.put("ch_in", cfg != null ? cfg.inChannels : 1);
            actual.put("ch_out", 2);
            actual.put("preset", cfg != null ? cfg.inputPreset : 0);
            actual.put("usage", cfg != null ? cfg.outputUsage : 0);
            root.put("actual", actual);

            JSONObject rt = new JSONObject();
            rt.put("xruns_in", 0);
            rt.put("xruns_out", track != null ? track.getUnderrunCount() : 0);
            rt.put("rep_in_ms", repInMs);
            rt.put("rep_out_ms", repOutMs);
            rt.put("ts_source_in", repInMs >= 0 ? "java_ts" : "none");
            rt.put("ts_source_out", repOutMs >= 0 ? "java_ts" : "none");
            root.put("runtime", rt);
            return root.toString();
        } catch (Exception e) {
            return "{\"open\":false,\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    private static int mapUsage(int u) {
        switch (u) {
            case EngineConfig.USAGE_MEDIA: return AudioAttributes.USAGE_MEDIA;
            case EngineConfig.USAGE_ALARM: return AudioAttributes.USAGE_ALARM;
            case EngineConfig.USAGE_NOTIFICATION: return AudioAttributes.USAGE_NOTIFICATION;
            case EngineConfig.USAGE_NAV_GUIDANCE: return AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE;
            case EngineConfig.USAGE_SONIFICATION: return AudioAttributes.USAGE_ASSISTANCE_SONIFICATION;
            default: return AudioAttributes.USAGE_GAME;
        }
    }

    private static int parseIntProp(AudioManager am, String key, int def) {
        try {
            String v = am.getProperty(key);
            return v != null ? Integer.parseInt(v) : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static AudioDeviceInfo findDevice(AudioManager am, int flags, int id) {
        for (AudioDeviceInfo d : am.getDevices(flags)) {
            if (d.getId() == id) return d;
        }
        return null;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
