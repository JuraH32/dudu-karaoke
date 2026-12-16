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
 * Automated adaptive one-factor-at-a-time latency sweep + triangulation + JSON/Summary exporter.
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

    public void cancel() {
        cancelled.set(true);
    }

    public List<SweepSpec> buildMatrix(boolean full, int builtinMicId, int usbMicId, int usbOutId,
                                       boolean hasUsbPermission, boolean hasUsbOutAlt) {
        List<SweepSpec> list = new ArrayList<>();

        EngineConfig base = new EngineConfig();
        base.backend = EngineConfig.BACKEND_AAUDIO;
        base.topology = EngineConfig.TOPO_DUAL_CALLBACK;
        base.perfMode = EngineConfig.PERF_LOW_LATENCY;
        base.sharingMode = EngineConfig.SHARING_SHARED;
        base.mmapPolicy = EngineConfig.MMAP_AUTO;
        base.inputPreset = EngineConfig.PRESET_VOICE_RECOGNITION;
        base.outputUsage = EngineConfig.USAGE_GAME;
        base.sampleRate = 0;
        base.format = EngineConfig.FORMAT_FLOAT;
        base.inChannels = 1;
        base.outChannels = 2;
        base.bufferBursts = 2;
        base.inDeviceId = builtinMicId;

        // Stage A: Backends
        list.add(new SweepSpec("A1", "A", "AAudio LL Shared (MMAP auto)", base.copy(), false, false, false));

        EngineConfig a2 = base.copy(); a2.sharingMode = EngineConfig.SHARING_EXCLUSIVE;
        list.add(new SweepSpec("A2", "A", "AAudio LL Exclusive (MMAP auto)", a2, false, false, false));

        EngineConfig a3 = base.copy(); a3.mmapPolicy = EngineConfig.MMAP_NEVER;
        list.add(new SweepSpec("A3", "A", "AAudio LL Legacy (MMAP NEVER)", a3, false, false, false));

        EngineConfig a5 = base.copy(); a5.backend = EngineConfig.BACKEND_OPENSL;
        list.add(new SweepSpec("A5", "A", "OpenSL ES Fast (2-buf)", a5, false, false, false));

        EngineConfig a6 = base.copy(); a6.backend = EngineConfig.BACKEND_JAVA_FAST;
        list.add(new SweepSpec("A6", "A", "Java AudioTrack LL + AudioRecord", a6, false, false, false));

        if (full) {
            EngineConfig a4 = base.copy(); a4.perfMode = EngineConfig.PERF_NONE; a4.mmapPolicy = EngineConfig.MMAP_NEVER;
            list.add(new SweepSpec("A4", "A", "AAudio Perf=NONE (worst ref)", a4, false, false, false));
        }

        // Stage B: Input Presets (critical on Unisoc/FYT!)
        EngineConfig b1 = base.copy(); b1.sharingMode = EngineConfig.SHARING_EXCLUSIVE; b1.inputPreset = EngineConfig.PRESET_VOICE_PERFORMANCE;
        list.add(new SweepSpec("B1", "B", "Preset VOICE_PERFORMANCE (karaoke)", b1, false, false, false));

        EngineConfig b2 = base.copy(); b2.sharingMode = EngineConfig.SHARING_EXCLUSIVE; b2.inputPreset = EngineConfig.PRESET_UNPROCESSED;
        list.add(new SweepSpec("B2", "B", "Preset UNPROCESSED (raw)", b2, false, false, false));

        if (full) {
            EngineConfig b3 = base.copy(); b3.inputPreset = EngineConfig.PRESET_GENERIC;
            list.add(new SweepSpec("B3", "B", "Preset GENERIC (MIC)", b3, false, false, false));

            EngineConfig b4 = base.copy(); b4.inputPreset = EngineConfig.PRESET_CAMCORDER;
            list.add(new SweepSpec("B4", "B", "Preset CAMCORDER", b4, false, false, false));

            EngineConfig b5 = base.copy(); b5.inputPreset = EngineConfig.PRESET_VOICE_COMMUNICATION;
            list.add(new SweepSpec("B5", "B", "Preset VOICE_COMM (neg control)", b5, false, false, false));
        }

        // Stage C: Output Usage
        EngineConfig c1 = b1.copy(); c1.outputUsage = EngineConfig.USAGE_MEDIA;
        list.add(new SweepSpec("C1", "C", "Usage MEDIA", c1, false, false, false));

        if (full) {
            EngineConfig c2 = b1.copy(); c2.outputUsage = EngineConfig.USAGE_NAV_GUIDANCE;
            list.add(new SweepSpec("C2", "C", "Usage NAV_GUIDANCE (mix bus?)", c2, false, false, false));

            EngineConfig c3 = b1.copy(); c3.outputUsage = EngineConfig.USAGE_SONIFICATION;
            list.add(new SweepSpec("C3", "C", "Usage SONIFICATION", c3, false, false, false));
        }

        // Stage D: Buffers, Format, Sample Rate, Channels
        if (full) {
            EngineConfig d1 = b1.copy(); d1.bufferBursts = 1;
            list.add(new SweepSpec("D1", "D", "Buffer 1x burst", d1, false, false, false));

            EngineConfig d2 = b1.copy(); d2.format = EngineConfig.FORMAT_I16;
            list.add(new SweepSpec("D2", "D", "Format PCM_I16 (input FAST check)", d2, false, false, false));

            EngineConfig d3 = b1.copy(); d3.inChannels = 2;
            list.add(new SweepSpec("D3", "D", "Stereo Input (HAL mask match)", d3, false, false, false));

            EngineConfig d4 = b1.copy(); d4.sampleRate = 48000;
            list.add(new SweepSpec("D4", "D", "Forced 48000 Hz", d4, false, false, false));

            EngineConfig d5 = b1.copy(); d5.sampleRate = 44100;
            list.add(new SweepSpec("D5", "D", "Forced 44100 Hz (resampler check)", d5, false, false, false));
        }

        // Stage F: Mode A Full-Duplex Single Callback
        EngineConfig f1 = b1.copy(); f1.topology = EngineConfig.TOPO_FULL_DUPLEX;
        list.add(new SweepSpec("F1", "F", "AAudio Mode-A Full-Duplex (1-CB)", f1, false, false, false));

        // Stage E: USB Mic & Direct UAC Triangulation (if USB audio is plugged in!)
        if (usbMicId > 0) {
            EngineConfig e1 = b1.copy(); e1.inDeviceId = usbMicId; e1.inDeviceLabel = "USB Mic (Android HAL)";
            list.add(new SweepSpec("E1", "E", "USB Mic (Android HAL) → Car Spk", e1, false, false, false));
        }
        if (hasUsbPermission) {
            EngineConfig e2 = b1.copy();
            e2.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
            e2.usbReapInCallback = true;
            e2.inDeviceLabel = "Direct USB UAC (usbfs)";
            list.add(new SweepSpec("E2", "E", "Direct USB UAC (CB reap) → Car Spk", e2, true, false, false));

            if (full) {
                EngineConfig e2b = e2.copy();
                e2b.usbReapInCallback = false;
                list.add(new SweepSpec("E2b", "E", "Direct USB UAC (Thread) → Car Spk", e2b, true, false, false));
            }
            if (hasUsbOutAlt) {
                EngineConfig e3 = b1.copy();
                e3.backend = EngineConfig.BACKEND_USB_UAC_DUPLEX;
                e3.inDeviceLabel = "Direct USB UAC Duplex";
                list.add(new SweepSpec("E3", "E", "Direct USB UAC IN → USB UAC OUT", e3, true, true, false));
            }
        }
        if (usbMicId > 0 && usbOutId > 0) {
            EngineConfig e4 = b1.copy(); e4.inDeviceId = usbMicId; e4.outDeviceId = usbOutId;
            list.add(new SweepSpec("E4", "E", "Android USB Mic → Android USB Out", e4, false, false, false));
        }

        // Stage G: AK7739 Neutral Min-Latency Bypass (only if com.syu.ms is connected)
        if (dspClient != null && dspClient.isConnected()) {
            EngineConfig g1 = b1.copy(); g1.ak7739Bypass = true;
            list.add(new SweepSpec("G1", "G", "Best + AK7739 DSP Neutral (TA=0)", g1, false, false, true));
        }

        return list;
    }

    public void runSweep(boolean full, double distMeters, double cabinTempC,
                         float txGainDb, int signalType, Callback cb) {
        cancelled.set(false);
        new Thread(() -> executeSweep(full, distMeters, cabinTempC, txGainDb, signalType, cb), "SweepRunner").start();
    }

    private void executeSweep(boolean full, double distMeters, double cabinTempC,
                              float txGainDb, int signalType, Callback cb) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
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

        List<UsbDevice> usbDevs = usbHelper.listAudioDevices();
        UsbDevice usbDev = usbDevs.isEmpty() ? null : usbDevs.get(0);
        boolean hasUsbPerm = usbDev != null && usbHelper.hasPermission(usbDev);
        boolean hasUsbOutAlt = false;
        if (hasUsbPerm) {
            UsbAudioHelper.ParsedUsbAudio p = usbHelper.inspectDevice(usbDev);
            hasUsbOutAlt = !p.outputs.isEmpty();
        }

        List<SweepSpec> specs = buildMatrix(full, builtinMicId, usbMicId, usbOutId, hasUsbPerm, hasUsbOutAlt);
        List<SweepRow> rows = new ArrayList<>();
        int trialsPerConfig = full ? 3 : 2;
        boolean dspNeutralApplied = false;

        try {
            for (int i = 0; i < specs.size(); i++) {
                if (cancelled.get()) break;
                SweepSpec sp = specs.get(i);
                cb.onProgress(i + 1, specs.size(), "Stage " + sp.stage + " · " + sp.id + ": " + sp.label);

                // Toggle AK7739 Neutral if Stage G
                if (sp.ak7739Neutral && dspClient != null && dspClient.isConnected() && !dspNeutralApplied) {
                    CountDownLatch latch = new CountDownLatch(1);
                    dspClient.applyNeutralMinLatency(latch::countDown);
                    latch.await(3, TimeUnit.SECONDS);
                    dspNeutralApplied = true;
                    sleepQuiet(150);
                }

                SweepRow row = runSingleConfig(sp, usbDev, trialsPerConfig, distMeters, cabinTempC, txGainDb, signalType);
                rows.add(row);
                logRow(row);
                cb.onRowFinished(row);

                // Let AudioFlinger release streams cleanly between configs
                sleepQuiet(90);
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

        String summary = buildHumanSummary(rows, distMeters);
        String exportPath = exportResults(rows, summary, distMeters, cabinTempC);
        cb.onSweepComplete(rows, summary, exportPath);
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

            // Warm-up 250 ms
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
                        // Adaptive window after trial 1!
                        maxLag = Math.min(1000.0, Math.max(150.0, rt + 180.0));
                    }
                } else if (row.error.isEmpty()) {
                    row.error = tj.optString("reason", "FAIL");
                }
            }

            // Refresh telemetry after trials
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
                row.iqrMs = calcIqr(rts);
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
                sleepQuiet(250); // let Android re-enumerate snd-usb-audio if needed
            }
        }
        return row;
    }

    private static double calcMedian(List<Double> in) {
        if (in.isEmpty()) return -1;
        List<Double> s = new ArrayList<>(in);
        Collections.sort(s);
        int n = s.size();
        return (n % 2 == 1) ? s.get(n / 2) : 0.5 * (s.get(n / 2 - 1) + s.get(n / 2));
    }

    private static double calcIqr(List<Double> in) {
        if (in.size() < 2) return 0;
        List<Double> s = new ArrayList<>(in);
        Collections.sort(s);
        return s.get(s.size() - 1) - s.get(0);
    }

    private void logRow(SweepRow r) {
        Log.i(TAG, String.format(Locale.US,
            "%s %-32s RT=%.1fms (iqr=%.1f) conf=%.2f Lout=%.1f Lin=%.1f U=%.1f mmap=%s/%s xr=%d %s %s",
            r.id, r.label, r.medianRtMs, r.iqrMs, r.confMedian, r.lOutMs, r.lInMs, r.uMs,
            r.mmapIn ? "Y" : "-", r.mmapOut ? "Y" : "-", r.xruns, r.verdict, r.error));
    }

    public static String buildHumanSummary(List<SweepRow> rows, double distMeters) {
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

        sb.append(String.format(Locale.US, "DUDU7 Karaoke Latency Sweep (%d configs, dist=%.1fm)\n", rows.size(), distMeters));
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
        if (builtinRef != null && usbHalRef != null) {
            double delta = builtinRef.medianRtMs - usbHalRef.medianRtMs;
            sb.append(String.format(Locale.US, "Built-in vs Android USB Mic: %+.1f ms (%s)\n",
                delta, delta > 15 ? "USB mic is MUCH faster!" : (delta < -15 ? "Built-in mic is faster!" : "Similar")));
        }
        if (usbHalRef != null && usbUacRef != null) {
            double delta = usbHalRef.medianRtMs - usbUacRef.medianRtMs;
            sb.append(String.format(Locale.US, "Android USB HAL vs Direct UAC usbfs: %+.1f ms saved by bypassing USB HAL\n", delta));
        }
        if (builtinRef != null && dspNeutralRef != null) {
            double delta = builtinRef.medianRtMs - dspNeutralRef.medianRtMs;
            sb.append(String.format(Locale.US, "AK7739 DSP Normal vs Neutral (TA=0): %+.1f ms saved\n", delta));
        }
        if (best != null) {
            if (best.medianRtMs < 25.0) {
                sb.append("CONCLUSION: SUB-25ms ACHIEVED! Software karaoke is VIABLE without external mixer.\n");
            } else if (best.medianRtMs < 45.0) {
                sb.append("CONCLUSION: BORDERLINE (25-45ms). Usable with reverb/slapback masking.\n");
            } else if (best.uMs >= 40.0) {
                sb.append("CONCLUSION: UNACCOUNTED HW/HAL DELAY >= 40ms. Software cannot fix it — use FM mic (BusKtv), AUX-in, or external mixer.\n");
            } else {
                sb.append("CONCLUSION: >45ms due to Android buffers (no FAST/MMAP). Pull JSON + adb dumps for Round 2.\n");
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
            root.put("schema", "dudu-karaoke-results/1");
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
                o.put("iqr_ms", r.iqrMs);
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

        String jsonStr = root.toString();
        String savedPath = saveToDownloadsAndAppDir(ctx, jsonName, "application/json", jsonStr);
        saveToDownloadsAndAppDir(ctx, txtName, "text/plain", summary);
        return savedPath;
    }

    public static String saveToDownloadsAndAppDir(Context ctx, String fileName, String mime, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String outPath = "";
        // 1. Always mirror to app external files dir (adb-pullable without permissions)
        try {
            File dir = ctx.getExternalFilesDir("results");
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, fileName);
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
                outPath = f.getAbsolutePath();
            }
        } catch (Exception e) {
            Log.w(TAG, "Mirror save failed: " + e.getMessage());
        }
        // 2. Write to /sdcard/Download via MediaStore.Downloads (API 29+, zero permission needed!)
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
            } catch (Exception e) {
                Log.w(TAG, "MediaStore save failed: " + e.getMessage());
            }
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
