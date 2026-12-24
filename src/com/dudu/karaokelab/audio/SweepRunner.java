package com.dudu.karaokelab.audio;

import android.content.ContentValues;
import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import com.dudu.karaokelab.diag.AudioDiagnostics;
import com.dudu.karaokelab.dsp.SyuDspClient;
import com.dudu.karaokelab.usb.UsbAudioHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * True adaptive one-factor-at-a-time latency sweep + early Direct USB UAC test + triangulation + exporter.
 */
public class SweepRunner {
    private static final String TAG = "DUDU_RESULT";

    public static class SweepSpec {
        public final String id;
        public final String stage;
        public final String label;
        public final EngineConfig cfg;
        public final boolean useUsbDirect;
        public final boolean usbDuplex;
        public final boolean ak7739Neutral;

        public SweepSpec(String id, String stage, String label, EngineConfig cfg,
                         boolean useUsbDirect, boolean usbDuplex, boolean ak7739Neutral) {
            this.id = id;
            this.stage = stage;
            this.label = label;
            this.cfg = cfg;
            this.useUsbDirect = useUsbDirect;
            this.usbDuplex = usbDuplex;
            this.ak7739Neutral = ak7739Neutral;
        }
    }

    public static class SweepRow {
        public String id;
        public String stage;
        public String label;
        public EngineConfig config;
        public boolean ok;
        public String error = "";
        public double medianRtMs = -1;
        public double iqrMs = 0;
        public double confMedian = 0;
        public double lOutMs = -1;
        public double lInMs = -1;
        public double uMs = -1;
        public double airMs = 2.92;
        public boolean mmapIn = false, mmapOut = false;
        public int actualPerfIn = 0, actualPerfOut = 0;
        public int xruns = 0;
        public String verdict = "FAILED";
        public JSONObject lastTrialJson;
        public JSONObject telemetryJson;
    }

    public interface Callback {
        void onProgress(int idx, int total, String message);
        void onRowFinished(SweepRow row);
        void onSweepComplete(List<SweepRow> rows, String summaryText, String exportPath);
        void onRequestUsbPermission(UsbDevice dev);
    }

    private final Context ctx;
    private final UsbAudioHelper usbHelper;
    private final SyuDspClient dspClient;
    private final JavaAudioEngine javaEngine;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public SweepRunner(Context ctx, UsbAudioHelper usbHelper, SyuDspClient dspClient, JavaAudioEngine javaEngine) {
        this.ctx = ctx.getApplicationContext();
        this.usbHelper = usbHelper;
        this.dspClient = dspClient;
        this.javaEngine = javaEngine;
    }

    public void cancel() { cancelled.set(true); }

    public void runSweep(boolean full, double distMeters, double cabinTempC,
                         float txGainDb, int signalType, UsbDevice preferredUsbDev, Callback cb) {
        cancelled.set(false);
        new Thread(() -> executeAdaptiveSweep(full, distMeters, cabinTempC, txGainDb, signalType, preferredUsbDev, cb),
            "SweepRunner").start();
    }

    private void executeAdaptiveSweep(boolean full, double distMeters, double cabinTempC,
                                      float txGainDb, int signalType, UsbDevice preferredUsbDev, Callback cb) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int nativeRate = parseIntProp(am, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE, 48000);
        int nativeBurst = parseIntProp(am, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER, 192);
        boolean hasMmapSvc = AudioDiagnostics.hasMediaAAudioService();
        Log.i(TAG, "Sweep init: nativeRate=" + nativeRate + " nativeBurst=" + nativeBurst + " hasMediaAAudio=" + hasMmapSvc);

        int builtinMicId = 0, usbMicId = 0, usbOutId = 0;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC && builtinMicId == 0) builtinMicId = d.getId();
            if ((d.getType() == AudioDeviceInfo.TYPE_USB_DEVICE || d.getType() == AudioDeviceInfo.TYPE_USB_HEADSET) && usbMicId == 0) {
                usbMicId = d.getId();
            }
        }
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if ((d.getType() == AudioDeviceInfo.TYPE_USB_DEVICE || d.getType() == AudioDeviceInfo.TYPE_USB_HEADSET) && usbOutId == 0) {
                usbOutId = d.getId();
            }
        }

        UsbDevice usbDev = (preferredUsbDev != null) ? preferredUsbDev : usbHelper.pickBestMicDevice();
        // P1-5: If a USB mic is attached without permission yet, prompt and wait up to 15 s!
        if (usbDev != null && !usbHelper.hasPermission(usbDev)) {
            cb.onProgress(0, 1, "Requesting USB permission for " + (usbDev.getProductName() != null ? usbDev.getProductName() : "USB Mic") + "...");
            cb.onRequestUsbPermission(usbDev);
            long deadline = System.currentTimeMillis() + 15000L;
            while (!usbHelper.hasPermission(usbDev) && System.currentTimeMillis() < deadline && !cancelled.get()) {
                sleepQuiet(250);
            }
        }
        boolean hasUsbPerm = usbDev != null && usbHelper.hasPermission(usbDev);
        boolean hasUsbOutAlt = false;
        if (hasUsbPerm) {
            UsbAudioHelper.ParsedUsbAudio p = usbHelper.inspectDevice(usbDev);
            hasUsbOutAlt = !p.outputs.isEmpty();
        }

        int trialsPerConfig = full ? 3 : 2;
        List<SweepRow> allRows = new ArrayList<>();
        StringBuilder winnerChain = new StringBuilder();
        int stepIdx = 0;
        int estTotal = (full ? 22 : 10) + (hasUsbPerm ? 2 : 0) + (usbMicId > 0 ? 1 : 0)
            + ((dspClient != null && dspClient.isConnected()) ? 1 : 0);

        EngineConfig base = new EngineConfig();
        base.backend = EngineConfig.BACKEND_AAUDIO;
        base.topology = EngineConfig.TOPO_DUAL_CALLBACK;
        base.perfMode = EngineConfig.PERF_LOW_LATENCY;
        base.sharingMode = EngineConfig.SHARING_SHARED;
        base.mmapPolicy = hasMmapSvc ? EngineConfig.MMAP_AUTO : EngineConfig.MMAP_NEVER;
        base.inputPreset = EngineConfig.PRESET_VOICE_RECOGNITION;
        base.outputUsage = EngineConfig.USAGE_GAME;
        base.sampleRate = 0;
        base.nativeRate = nativeRate;
        base.nativeBurst = nativeBurst;
        base.format = EngineConfig.FORMAT_FLOAT;
        base.inChannels = 1;
        base.outChannels = 2;
        base.inputChannelMode = EngineConfig.CH_MODE_AUTO;
        base.bufferBursts = 2;
        base.inDeviceId = builtinMicId;

        boolean dspNeutralApplied = false;
        try {
            // ===== STAGE A: Backends (plus EARLY Direct USB UAC E2 & PCM_I16 FAST input check!) =====
            List<SweepSpec> stageA = new ArrayList<>();
            stageA.add(new SweepSpec("A1", "A", "AAudio LL Shared FLOAT", base.copy(), false, false, false));

            if (hasUsbPerm) {
                EngineConfig e2 = base.copy();
                e2.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
                e2.outputUsage = EngineConfig.USAGE_NAV_GUIDANCE;
                e2.sharingMode = EngineConfig.SHARING_EXCLUSIVE;
                e2.bufferBursts = 1;
                e2.exactBufferBursts = true;
                e2.usbReapInCallback = true;
                e2.inDeviceLabel = "Direct USB UAC";
                stageA.add(new SweepSpec("E2", "E", "Direct USB UAC (NAV 1×b) → Car Spk", e2, true, false, false));

                EngineConfig e2_2b = e2.copy();
                e2_2b.bufferBursts = 2;
                e2_2b.exactBufferBursts = false;
                stageA.add(new SweepSpec("E2_2", "E", "Direct USB UAC (NAV 2×b) → Car Spk", e2_2b, true, false, false));

                if (full) {
                    EngineConfig e2g = e2.copy();
                    e2g.outputUsage = EngineConfig.USAGE_GAME;
                    stageA.add(new SweepSpec("E2g", "E", "Direct USB UAC (GAME 1×b) → Car Spk", e2g, true, false, false));

                    EngineConfig e2m = e2.copy();
                    e2m.outputUsage = EngineConfig.USAGE_MEDIA;
                    stageA.add(new SweepSpec("E2m", "E", "Direct USB UAC (MEDIA 1×b) → Car Spk", e2m, true, false, false));
                }
            }

            EngineConfig a1b = base.copy(); a1b.bufferBursts = 1;
            stageA.add(new SweepSpec("A1b", "A", "AAudio LL 1x burst (min buf)", a1b, false, false, false));

            EngineConfig a2 = base.copy(); a2.format = EngineConfig.FORMAT_I16; a2.sampleRate = -48000; a2.inputPreset = EngineConfig.PRESET_VOICE_RECOGNITION;
            stageA.add(new SweepSpec("A2", "A", "AAudio 96k/48k I16 (FAST-in)", a2, false, false, false));

            EngineConfig a3 = base.copy(); a3.format = EngineConfig.FORMAT_I16; a3.sampleRate = -48000; a3.inputPreset = EngineConfig.PRESET_UNPROCESSED;
            stageA.add(new SweepSpec("A3", "A", "AAudio 96k/48k I16 UNPROC", a3, false, false, false));

            EngineConfig a3b = base.copy(); a3b.format = EngineConfig.FORMAT_I16; a3b.sampleRate = -32000; a3b.inputPreset = EngineConfig.PRESET_UNPROCESSED;
            stageA.add(new SweepSpec("A3b", "A", "AAudio 96k/32k I16 (NR=off)", a3b, false, false, false));

            EngineConfig a5 = base.copy(); a5.backend = EngineConfig.BACKEND_OPENSL; a5.inputPreset = EngineConfig.PRESET_VOICE_RECOGNITION;
            stageA.add(new SweepSpec("A5", "A", "OpenSL Fast (96k/48k I16)", a5, false, false, false));

            EngineConfig a6 = base.copy(); a6.backend = EngineConfig.BACKEND_JAVA_FAST; a6.inputPreset = EngineConfig.PRESET_VOICE_RECOGNITION;
            stageA.add(new SweepSpec("A6", "A", "Java LL 96k/48k (no RAW!)", a6, false, false, false));

            if (full) {
                EngineConfig a4 = base.copy(); a4.perfMode = EngineConfig.PERF_NONE; a4.mmapPolicy = EngineConfig.MMAP_NEVER;
                stageA.add(new SweepSpec("A4", "A", "AAudio Perf=NONE (worst ref)", a4, false, false, false));

                EngineConfig a5s = base.copy(); a5s.backend = EngineConfig.BACKEND_OPENSL; a5s.openSlStreamType = EngineConfig.SL_STREAM_SYSTEM;
                stageA.add(new SweepSpec("A5s", "A", "OpenSL ES STREAM_SYSTEM", a5s, false, false, false));

                EngineConfig a5a = base.copy(); a5a.backend = EngineConfig.BACKEND_OPENSL; a5a.openSlStreamType = EngineConfig.SL_STREAM_ALARM;
                stageA.add(new SweepSpec("A5a", "A", "OpenSL ES STREAM_ALARM", a5a, false, false, false));
            }

            List<SweepRow> rowsA = new ArrayList<>();
            for (SweepSpec sp : stageA) {
                if (cancelled.get()) break;
                cb.onProgress(++stepIdx, estTotal, "Stage " + sp.stage + " · " + sp.id + ": " + sp.label);
                SweepRow r = runSingleConfig(sp, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                rowsA.add(r); allRows.add(r); logRow(r); cb.onRowFinished(r);
                sleepQuiet(90);
            }

            // Pick best non-USB AAudio/OpenSL winner for Stage B presets (keep bestA overall too)
            SweepRow winA = pickStageWinner(rowsA, true);
            EngineConfig bestBuiltin = (winA != null && winA.config.backend == EngineConfig.BACKEND_AAUDIO)
                ? winA.config.copy() : a2.copy();
            if (winA != null) winnerChain.append(winA.id);

            // ===== STAGE B: Input Presets (built on Stage A winner!) =====
            List<SweepSpec> stageB = new ArrayList<>();
            EngineConfig b1 = bestBuiltin.copy(); b1.inputPreset = EngineConfig.PRESET_VOICE_PERFORMANCE;
            stageB.add(new SweepSpec("B1", "B", "Preset VOICE_PERFORMANCE (karaoke)", b1, false, false, false));

            EngineConfig b2 = bestBuiltin.copy(); b2.inputPreset = EngineConfig.PRESET_UNPROCESSED;
            stageB.add(new SweepSpec("B2", "B", "Preset UNPROCESSED (raw)", b2, false, false, false));

            if (full) {
                EngineConfig b3 = bestBuiltin.copy(); b3.inputPreset = EngineConfig.PRESET_GENERIC;
                stageB.add(new SweepSpec("B3", "B", "Preset GENERIC (MIC)", b3, false, false, false));

                EngineConfig b4 = bestBuiltin.copy(); b4.inputPreset = EngineConfig.PRESET_CAMCORDER;
                stageB.add(new SweepSpec("B4", "B", "Preset CAMCORDER", b4, false, false, false));

                EngineConfig b5 = bestBuiltin.copy(); b5.inputPreset = EngineConfig.PRESET_VOICE_COMMUNICATION;
                stageB.add(new SweepSpec("B5", "B", "Preset VOICE_COMM (neg control)", b5, false, false, false));
            }

            List<SweepRow> rowsB = new ArrayList<>();
            for (SweepSpec sp : stageB) {
                if (cancelled.get()) break;
                cb.onProgress(++stepIdx, estTotal, "Stage B · " + sp.id + ": " + sp.label);
                SweepRow r = runSingleConfig(sp, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                rowsB.add(r); allRows.add(r); logRow(r); cb.onRowFinished(r);
                sleepQuiet(90);
            }
            SweepRow winB = pickStageWinner(rowsB, false);
            EngineConfig bestSoFar = (winB != null) ? winB.config.copy() : b1.copy();
            if (winB != null) winnerChain.append(" → ").append(winB.id);

            // ===== STAGE C: Output Usages (built on Stage B winner!) =====
            List<SweepSpec> stageC = new ArrayList<>();
            EngineConfig c1 = bestSoFar.copy(); c1.outputUsage = EngineConfig.USAGE_MEDIA;
            stageC.add(new SweepSpec("C1", "C", "Usage MEDIA", c1, false, false, false));
            if (full) {
                EngineConfig c2 = bestSoFar.copy(); c2.outputUsage = EngineConfig.USAGE_NAV_GUIDANCE;
                stageC.add(new SweepSpec("C2", "C", "Usage NAV_GUIDANCE", c2, false, false, false));
                EngineConfig c3 = bestSoFar.copy(); c3.outputUsage = EngineConfig.USAGE_SONIFICATION;
                stageC.add(new SweepSpec("C3", "C", "Usage SONIFICATION", c3, false, false, false));
                EngineConfig c4 = bestSoFar.copy(); c4.outputUsage = EngineConfig.USAGE_ALARM;
                stageC.add(new SweepSpec("C4", "C", "Usage ALARM", c4, false, false, false));
            }
            List<SweepRow> rowsC = new ArrayList<>();
            for (SweepSpec sp : stageC) {
                if (cancelled.get()) break;
                cb.onProgress(++stepIdx, estTotal, "Stage C · " + sp.id + ": " + sp.label);
                SweepRow r = runSingleConfig(sp, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                rowsC.add(r); allRows.add(r); logRow(r); cb.onRowFinished(r);
                sleepQuiet(90);
            }
            SweepRow winC = pickStageWinner(rowsC, false);
            if (winC != null && (winB == null || winC.medianRtMs < winB.medianRtMs)) {
                bestSoFar = winC.config.copy();
                winnerChain.append(" → ").append(winC.id);
            }

            // ===== STAGE D: Buffers, Format, Sample Rate, Stereo Input =====
            if (full) {
                List<SweepSpec> stageD = new ArrayList<>();
                EngineConfig d1 = bestSoFar.copy(); d1.bufferBursts = 1;
                stageD.add(new SweepSpec("D1", "D", "Buffer 1x burst", d1, false, false, false));
                EngineConfig d2 = bestSoFar.copy(); d2.format = EngineConfig.FORMAT_I16;
                stageD.add(new SweepSpec("D2", "D", "Format PCM_I16 (FAST input check)", d2, false, false, false));
                EngineConfig d3 = bestSoFar.copy(); d3.inChannels = 2;
                stageD.add(new SweepSpec("D3", "D", "Stereo Input (HAL mask match)", d3, false, false, false));
                EngineConfig d4 = bestSoFar.copy(); d4.sampleRate = 48000;
                stageD.add(new SweepSpec("D4", "D", "Forced 48000 Hz", d4, false, false, false));
                EngineConfig d5 = bestSoFar.copy(); d5.sampleRate = -32000; d5.format = EngineConfig.FORMAT_I16;
                stageD.add(new SweepSpec("D5", "D", "32kHz In / Native Out (NR=off)", d5, false, false, false));
                EngineConfig d6 = bestSoFar.copy(); d6.sampleRate = -16000; d6.format = EngineConfig.FORMAT_I16;
                stageD.add(new SweepSpec("D6", "D", "16kHz In / Native Out (NR=off)", d6, false, false, false));

                List<SweepRow> rowsD = new ArrayList<>();
                for (SweepSpec sp : stageD) {
                    if (cancelled.get()) break;
                    cb.onProgress(++stepIdx, estTotal, "Stage D · " + sp.id + ": " + sp.label);
                    SweepRow r = runSingleConfig(sp, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                    rowsD.add(r); allRows.add(r); logRow(r); cb.onRowFinished(r);
                    sleepQuiet(90);
                }
                SweepRow winD = pickStageWinner(rowsD, false);
                if (winD != null && (winB == null || winD.medianRtMs < winB.medianRtMs)) {
                    bestSoFar = winD.config.copy();
                    winnerChain.append(" → ").append(winD.id);
                }
            }

            // ===== STAGE F: Mode A Full-Duplex Single Callback =====
            if (!cancelled.get()) {
                EngineConfig f1 = bestSoFar.copy(); f1.topology = EngineConfig.TOPO_FULL_DUPLEX;
                SweepSpec spF = new SweepSpec("F1", "F", "AAudio Mode-A Full-Duplex (1-CB)", f1, false, false, false);
                cb.onProgress(++stepIdx, estTotal, "Stage F · F1: " + spF.label);
                SweepRow rF = runSingleConfig(spF, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                allRows.add(rF); logRow(rF); cb.onRowFinished(rF);
                sleepQuiet(90);
            }

            // ===== STAGE E (remaining USB triangulation variants) =====
            List<SweepSpec> stageE = new ArrayList<>();
            if (usbMicId > 0) {
                EngineConfig e1 = bestSoFar.copy(); e1.inDeviceId = usbMicId; e1.inDeviceLabel = "USB Mic (Android HAL)";
                stageE.add(new SweepSpec("E1", "E", "USB Mic (Android HAL) → Car Spk", e1, false, false, false));
            }
            if (hasUsbPerm && full) {
                EngineConfig e2b = bestSoFar.copy();
                e2b.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
                e2b.usbReapInCallback = false;
                e2b.inDeviceLabel = "Direct USB UAC (Thread)";
                stageE.add(new SweepSpec("E2b", "E", "Direct USB UAC (Reaper Thread)", e2b, true, false, false));
            }
            if (hasUsbPerm && hasUsbOutAlt) {
                EngineConfig e3 = bestSoFar.copy();
                e3.backend = EngineConfig.BACKEND_USB_UAC_DUPLEX;
                e3.inDeviceLabel = "Direct USB UAC Duplex";
                stageE.add(new SweepSpec("E3", "E", "Direct USB UAC IN → USB UAC OUT", e3, true, true, false));
            }
            if (usbMicId > 0 && usbOutId > 0) {
                EngineConfig e4 = bestSoFar.copy(); e4.inDeviceId = usbMicId; e4.outDeviceId = usbOutId;
                stageE.add(new SweepSpec("E4", "E", "Android USB Mic → Android USB Out", e4, false, false, false));
            }
            for (SweepSpec sp : stageE) {
                if (cancelled.get()) break;
                cb.onProgress(++stepIdx, estTotal, "Stage E · " + sp.id + ": " + sp.label);
                SweepRow r = runSingleConfig(sp, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                allRows.add(r); logRow(r); cb.onRowFinished(r);
                sleepQuiet(90);
            }

            // ===== STAGE G: AK7739 Neutral Min-Latency Bypass on fastest car-speaker config! =====
            if (!cancelled.get() && dspClient != null && dspClient.isConnected()) {
                SweepRow carSpeakerBest = null;
                for (SweepRow r : allRows) {
                    if (!r.ok || r.confMedian < 0.5) continue;
                    if (r.config.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX || r.config.outDeviceId > 0) continue;
                    if (carSpeakerBest == null || r.medianRtMs < carSpeakerBest.medianRtMs) carSpeakerBest = r;
                }
                EngineConfig gCfg = (carSpeakerBest != null ? carSpeakerBest.config.copy() : bestSoFar.copy());
                boolean gUsb = (gCfg.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO);
                gCfg.ak7739Bypass = true;
                SweepSpec spG = new SweepSpec("G1", "G", "Winner + AK7739 TA-Rebase (min delay)", gCfg, gUsb, false, true);

                CountDownLatch latch = new CountDownLatch(1);
                dspClient.applyRebasedMinLatency(latch::countDown);
                latch.await(3, TimeUnit.SECONDS);
                dspNeutralApplied = true;
                sleepQuiet(150);

                cb.onProgress(++stepIdx, estTotal, "Stage G · G1: " + spG.label);
                SweepRow rG = runSingleConfig(spG, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                allRows.add(rG); logRow(rG); cb.onRowFinished(rG);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Sweep interrupted", t);
        } finally {
            NativeAudioEngine.nativeClose();
            javaEngine.close();
            usbHelper.releaseClaimed(true);
            if (dspNeutralApplied && dspClient != null && dspClient.isConnected()) {
                CountDownLatch latch = new CountDownLatch(1);
                dspClient.restoreBackup(latch::countDown);
                try { latch.await(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
        }

        String summary = buildHumanSummary(allRows, distMeters, winnerChain.toString());
        String exportPath = exportResults(allRows, summary, distMeters, cabinTempC);
        cb.onSweepComplete(allRows, summary, exportPath);
    }

    /**
     * Picks the lowest-latency, stable, car-speaker-capable configuration from a calibration sweep.
     * Penalizes xruns (+15 ms each) so a glitchy 1x burst never beats a clean 2x burst, and gives
     * a small 2 ms tie-breaker preference to USAGE_NAV_GUIDANCE (which allows independent Spotify ducking).
     */
    public static SweepRow pickBestCalibratedConfig(List<SweepRow> rows) {
        SweepRow best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (SweepRow r : rows) {
            if (!r.ok || r.confMedian < 0.55 || r.medianRtMs <= 0 || r.config == null) continue;
            if (r.config.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX || r.config.outDeviceId > 0) continue;
            double score = r.medianRtMs + Math.max(0, r.xruns) * 15.0;
            if (r.config.outputUsage == EngineConfig.USAGE_NAV_GUIDANCE) score -= 2.0;
            if (score < bestScore) {
                bestScore = score;
                best = r;
            }
        }
        if (best != null) return best;
        // Fallback: any successful row (e.g. if only USB duplex succeeded)
        for (SweepRow r : rows) {
            if (r.ok && r.medianRtMs > 0 && r.config != null && (best == null || r.medianRtMs < best.medianRtMs)) {
                best = r;
            }
        }
        return best;
    }

    private SweepRow pickStageWinner(List<SweepRow> rows, boolean skipUsbDirect) {
        SweepRow best = null;
        for (SweepRow r : rows) {
            if (!r.ok || r.confMedian < 0.5) continue;
            if (skipUsbDirect && (r.config.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO
                || r.config.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX)) continue;
            if (best == null || r.medianRtMs < best.medianRtMs) best = r;
        }
        return best;
    }

    private SweepRow runSingleConfig(SweepSpec sp, UsbDevice usbDev, int numTrials,
                                     double distMeters, double cabinTempC, float txGainDb, int signalType) {
        SweepRow row = new SweepRow();
        row.id = sp.id;
        row.stage = sp.stage;
        row.label = sp.label;
        row.config = sp.cfg.copy();

        EngineConfig c = sp.cfg.copy();
        boolean isJava = (c.backend == EngineConfig.BACKEND_JAVA_FAST);

        try {
            if (sp.useUsbDirect) {
                String err = usbHelper.claimAndConfigure(usbDev, c, sp.usbDuplex);
                if (err != null) {
                    row.error = err;
                    row.verdict = "OPEN_FAILED";
                    return row;
                }
            }

            boolean opened;
            if (isJava) {
                opened = javaEngine.open(c) && javaEngine.start();
                row.telemetryJson = new JSONObject(javaEngine.getTelemetryJson());
            } else {
                opened = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                row.telemetryJson = new JSONObject(NativeAudioEngine.nativeGetTelemetryJson());
            }

            if (!opened) {
                row.error = row.telemetryJson != null ? row.telemetryJson.optString("error", "Open failed") : "Open failed";
                row.verdict = "OPEN_FAILED";
                return row;
            }

            sleepQuiet(250);

            List<Double> rts = new ArrayList<>();
            List<Double> confs = new ArrayList<>();
            List<Double> lOuts = new ArrayList<>();
            List<Double> lIns = new ArrayList<>();
            List<Double> us = new ArrayList<>();
            int xrTotal = 0;

            double maxLag = 1000.0;
            for (int t = 0; t < numTrials; t++) {
                if (cancelled.get()) break;
                String js = isJava
                    ? javaEngine.runSingleLatencyTest(signalType, distMeters, cabinTempC, 3, txGainDb, maxLag)
                    : NativeAudioEngine.nativeRunSingleLatencyTest(signalType, distMeters, cabinTempC, 3, txGainDb, maxLag);
                JSONObject tj = new JSONObject(js);
                row.lastTrialJson = tj;
                xrTotal += tj.optInt("xrun_delta", 0);
                if (tj.optBoolean("ok", false)) {
                    double rt = tj.optDouble("rt_app_ms", -1);
                    if (rt >= 0) {
                        rts.add(rt);
                        confs.add(tj.optDouble("conf", 0));
                        lOuts.add(tj.optDouble("l_out_rep_ms", -1));
                        lIns.add(tj.optDouble("l_in_rep_ms", -1));
                        us.add(tj.optDouble("u_ms", -1));
                        row.airMs = tj.optDouble("air_ms", 2.92);
                        row.verdict = tj.optString("verdict", "OK");
                        maxLag = Math.min(1000.0, Math.max(150.0, rt + 180.0));
                    }
                } else if (row.error.isEmpty()) {
                    row.error = tj.optString("reason", "FAIL");
                }
            }

            row.telemetryJson = new JSONObject(isJava ? javaEngine.getTelemetryJson() : NativeAudioEngine.nativeGetTelemetryJson());
            JSONObject act = row.telemetryJson.optJSONObject("actual");
            if (act != null) {
                row.mmapIn = act.optBoolean("mmap_in", false);
                row.mmapOut = act.optBoolean("mmap_out", false);
                row.actualPerfIn = act.optInt("perf_in", 0);
                row.actualPerfOut = act.optInt("perf_out", 0);
            }
            row.xruns = xrTotal;

            if (!rts.isEmpty()) {
                row.ok = true;
                row.medianRtMs = calcMedian(rts);
                row.iqrMs = calcSpread(rts);
                row.confMedian = calcMedian(confs);
                row.lOutMs = calcMedian(lOuts);
                row.lInMs = calcMedian(lIns);
                row.uMs = calcMedian(us);
                row.error = "";
            }
        } catch (Throwable t) {
            row.error = t.getMessage();
            row.verdict = "ERROR";
        } finally {
            if (isJava) javaEngine.close();
            else NativeAudioEngine.nativeClose();
            if (sp.useUsbDirect) {
                usbHelper.releaseClaimed(true);
                // P1-3: Give snd-usb-audio >= 1.0 s to re-probe cleanly after releasing all interfaces!
                sleepQuiet(1050);
            }
        }
        return row;
    }

    private static int parseIntProp(AudioManager am, String key, int def) {
        try {
            String v = am.getProperty(key);
            return v != null ? Integer.parseInt(v) : def;
        } catch (Exception e) { return def; }
    }

    private static double calcMedian(List<Double> in) {
        if (in.isEmpty()) return -1;
        List<Double> s = new ArrayList<>(in);
        Collections.sort(s);
        int n = s.size();
        return (n % 2 == 1) ? s.get(n / 2) : 0.5 * (s.get(n / 2 - 1) + s.get(n / 2));
    }

    private static double calcSpread(List<Double> in) {
        if (in.size() < 2) return 0;
        List<Double> s = new ArrayList<>(in);
        Collections.sort(s);
        return s.get(s.size() - 1) - s.get(0);
    }

    private void logRow(SweepRow r) {
        Log.i(TAG, String.format(Locale.US,
            "%s %-32s RT=%.1fms (spr=%.1f) conf=%.2f Lout=%.1f Lin=%.1f U=%.1f mmap=%s/%s xr=%d %s %s",
            r.id, r.label, r.medianRtMs, r.iqrMs, r.confMedian, r.lOutMs, r.lInMs, r.uMs,
            r.mmapIn ? "Y" : "-", r.mmapOut ? "Y" : "-", r.xruns, r.verdict, r.error));
    }

    public static String buildHumanSummary(List<SweepRow> rows, double distMeters, String chain) {
        StringBuilder sb = new StringBuilder();
        SweepRow best = null;
        SweepRow builtinRef = null, usbHalRef = null, usbUacRef = null, dspNeutralRef = null;
        for (SweepRow r : rows) {
            if (r.ok && (best == null || r.medianRtMs < best.medianRtMs)) best = r;
            if (r.id.equals("B1") && r.ok) builtinRef = r;
            if (r.id.equals("A1") && r.ok && builtinRef == null) builtinRef = r;
            if (r.id.equals("E1") && r.ok) usbHalRef = r;
            if (r.id.equals("E2") && r.ok) usbUacRef = r;
            if (r.id.equals("G1") && r.ok) dspNeutralRef = r;
        }

        sb.append(String.format(Locale.US, "DUDU7 Karaoke Adaptive Sweep (%d configs, dist=%.1fm)  Chain: %s\n",
            rows.size(), distMeters, chain));
        if (best != null) {
            sb.append(String.format(Locale.US, "BEST: %s %s -> %.1f ms (conf %.2f, U=%.1f ms, %s)\n\n",
                best.id, best.label, best.medianRtMs, best.confMedian, best.uMs, best.verdict));
        } else {
            sb.append("BEST: (no valid measurements — check car volume & mic)\n\n");
        }
        sb.append(String.format(Locale.US, "%-4s %-30s %7s %5s %5s %5s %6s %4s %s\n",
            "ID", "CONFIG", "RT_ms", "conf", "Lout", "Lin", "U_ms", "MMAP", "VERDICT"));
        for (SweepRow r : rows) {
            if (r.ok) {
                sb.append(String.format(Locale.US, "%-4s %-30s %7.1f %5.2f %5.1f %5.1f %6.1f %s/%-2s %s\n",
                    r.id, truncate(r.label, 30), r.medianRtMs, r.confMedian,
                    r.lOutMs, r.lInMs, r.uMs, r.mmapIn ? "Y" : "-", r.mmapOut ? "Y" : "-", r.verdict));
            } else {
                sb.append(String.format(Locale.US, "%-4s %-30s   FAIL (%s)\n",
                    r.id, truncate(r.label, 30), r.error));
            }
        }
        sb.append("\n=== TRIANGULATION & VERDICT ===\n");
        if (builtinRef != null && usbUacRef != null) {
            double delta = builtinRef.medianRtMs - usbUacRef.medianRtMs;
            sb.append(String.format(Locale.US, "Built-in Mic vs Direct USB UAC: %+.1f ms (%s)\n",
                delta, delta > 15 ? "Direct USB UAC is MUCH faster!" : "Similar"));
        }
        if (usbHalRef != null && usbUacRef != null) {
            double delta = usbHalRef.medianRtMs - usbUacRef.medianRtMs;
            sb.append(String.format(Locale.US, "Android USB HAL vs Direct UAC usbfs: %+.1f ms saved\n", delta));
        }
        if (best != null && dspNeutralRef != null && !best.id.equals("G1")) {
            double delta = best.medianRtMs - dspNeutralRef.medianRtMs;
            sb.append(String.format(Locale.US, "AK7739 DSP Normal vs Neutral (TA=0): %+.1f ms saved\n", delta));
        }
        if (best != null) {
            if (best.medianRtMs < 25.0) {
                sb.append("CONCLUSION: SUB-25ms ACHIEVED! Software karaoke is VIABLE without external mixer.\n");
            } else if (best.medianRtMs < 45.0) {
                sb.append("CONCLUSION: BORDERLINE (25-45ms). Usable with Echo Mask preset on LIVE tab.\n");
            } else if (best.uMs >= 40.0) {
                sb.append("CONCLUSION: UNACCOUNTED HW/HAL DELAY >= 40ms. Best hardware paths:\n"
                    + "  1) USB audio interface with direct monitor -> AUX-in (Spotify plays to USB DAC, ~0ms mic!)\n"
                    + "  2) FM wireless mic -> DUDU7 FM tuner via BusKtv mode (~1-5ms mic, mixed over TwII2s)\n");
            } else {
                sb.append("CONCLUSION: >45ms due to Android buffers (no FastMixer). Run './scripts/dudu_adb_diag.sh harvest'.\n");
            }
        }
        return sb.toString();
    }

    private String exportResults(List<SweepRow> rows, String summary, double distMeters, double cabinTempC) {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String jsonName = "dudu_karaoke_results_" + ts + ".json";
        String txtName = "dudu_karaoke_summary_" + ts + ".txt";

        JSONObject root = new JSONObject();
        try {
            root.put("schema", "dudu-karaoke-results/2");
            root.put("timestamp", ts);
            root.put("speaker_mic_distance_m", distMeters);
            root.put("cabin_temp_c", cabinTempC);
            root.put("summary_text", summary);

            JSONArray arr = new JSONArray();
            for (SweepRow r : rows) {
                JSONObject o = new JSONObject();
                o.put("id", r.id);
                o.put("stage", r.stage);
                o.put("label", r.label);
                o.put("ok", r.ok);
                o.put("error", r.error);
                o.put("median_rt_app_ms", r.medianRtMs);
                o.put("spread_ms", r.iqrMs);
                o.put("conf_median", r.confMedian);
                o.put("l_out_rep_ms", r.lOutMs);
                o.put("l_in_rep_ms", r.lInMs);
                o.put("u_ms", r.uMs);
                o.put("air_ms", r.airMs);
                o.put("mmap_in", r.mmapIn);
                o.put("mmap_out", r.mmapOut);
                o.put("xruns", r.xruns);
                o.put("verdict", r.verdict);
                if (r.telemetryJson != null) o.put("telemetry", r.telemetryJson);
                if (r.lastTrialJson != null) o.put("last_trial", r.lastTrialJson);
                arr.put(o);
            }
            root.put("configs", arr);
            root.put("static_diagnostics", AudioDiagnostics.collectJson(ctx, usbHelper, dspClient));
        } catch (Exception ignored) {}

        String savedPath = saveToDownloadsAndAppDir(ctx, jsonName, "application/json", root.toString());
        saveToDownloadsAndAppDir(ctx, txtName, "text/plain", summary);
        return savedPath;
    }

    public static String saveToDownloadsAndAppDir(Context ctx, String fileName, String mime, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String outPath = "";
        try {
            File dir = ctx.getExternalFilesDir("results");
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, fileName);
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
                outPath = f.getAbsolutePath();
            }
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                        if (os != null) os.write(bytes);
                    }
                    outPath = "/sdcard/Download/" + fileName;
                }
            } catch (Exception ignored) {}
        }
        return outPath;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
