package com.dudu.karaokelab.mode;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import com.dudu.karaokelab.dsp.SyuDspClient;
import org.json.JSONObject;
import java.util.List;

/**
 * Reversible, crash-safe "Car Karaoke Mode" manager for DUDU7.
 *
 * When Live Karaoke starts (with Auto Car Mode ON), this makes the MINIMUM set of reversible
 * changes, then restores them exactly when Live Karaoke stops (Simple UI, Advanced UI, floating
 * overlay, notification, panic mute, activity teardown) or after a crash / ACC power cut:
 *
 *  1. AK7739 Time Alignment REBASE (C=32 only): subtracts the common minimum delay of the 4 main
 *     speakers (~4 ms saved) while keeping every inter-speaker difference, so stereo imaging is kept.
 *     The exact live C=32 values are saved first (an existing saved original is never overwritten)
 *     and restored via SyuDspClient.restoreBackup(). NEVER touches EQ (C=1), Balance/Fader (C=3),
 *     Surround (C=30/31), Speaker Gains (C=53), CSAuto (C=68), Delay Mixer (C=69) or Mic Preamp (C=93).
 *  2. Sustained Performance CPU mode (Window.setSustainedPerformanceMode)
 *  3. DuduOS Session-0 Visualizer / Ambient-Light hook (broadcast only; restored on exit)
 *  4. Optional, OFF by default: Hey Google hotword pause, auto Echo Mask preset switch
 *     (no echo/reverb is ever switched on automatically unless the user enables it).
 *  5. Restores the AK7739 HW mic preamp (C=93) on exit only if the user changed it in the app.
 */
public class CarKaraokeModeManager {
    private static final String TAG = "CarKaraokeMode";
    private static final String PREFS = "dudu_car_karaoke_mode";

    public static final String ACTION_KARAOKE_MODE_CHANGED = "com.dudu.karaokelab.ACTION_KARAOKE_MODE_CHANGED";
    public static final String EXTRA_ACTIVE = "active";
    public static final String EXTRA_PAUSE_VISUALIZER = "pause_visualizer";

    private static final String KEY_DIRTY = "mode_active_dirty";
    private static final String KEY_AUTO = "auto_car_mode";
    private static final String KEY_ZERO_TA = "opt_zero_ta";
    private static final String KEY_PAUSE_VIS = "opt_pause_visualizer";
    private static final String KEY_PAUSE_HOTWORD = "opt_pause_hotword";
    private static final String KEY_SUSTAINED = "opt_sustained_perf";
    private static final String KEY_AUTO_ECHO_MASK = "opt_auto_echo_mask";
    private static final String KEY_PREFER_USB = "opt_prefer_usb_mic";
    private static final String KEY_RESTORE_MIC_GAIN = "opt_restore_mic_gain";
    private static final String KEY_SPEAKER_ZONE = "opt_speaker_zone";
    private static final String KEY_SAVED_PRESET = "saved_vocal_preset";
    private static final String KEY_SAVED_VIS = "saved_voice_interaction_service";

    public interface Listener {
        void onCarModeStateChanged(boolean active, String statusSummary);
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private final SyuDspClient dspClient;
    private final Listener listener;

    private volatile boolean active = false;
    private boolean taZeroedByMode = false;
    private boolean sustainedApplied = false;
    private boolean visualizerHookPaused = false;
    private boolean hotwordPausedByMode = false;
    private int savedPresetBeforeMode = -1;

    public CarKaraokeModeManager(Context ctx, SyuDspClient dspClient, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.dspClient = dspClient;
        this.listener = listener;
    }

    // ---- User-configurable toggles (persisted) ----

    public boolean isAutoCarMode() { return prefs.getBoolean(KEY_AUTO, true); }
    public void setAutoCarMode(boolean v) { prefs.edit().putBoolean(KEY_AUTO, v).apply(); }

    /** "Rebase TA -4ms (Exact Restore)": imaging-preserving C=32 rebase, default ON. */
    public boolean isZeroTaEnabled() { return prefs.getBoolean(KEY_ZERO_TA, true); }
    public void setZeroTaEnabled(boolean v) { prefs.edit().putBoolean(KEY_ZERO_TA, v).apply(); }

    public boolean isPauseVisualizerEnabled() { return prefs.getBoolean(KEY_PAUSE_VIS, true); }
    public void setPauseVisualizerEnabled(boolean v) { prefs.edit().putBoolean(KEY_PAUSE_VIS, v).apply(); }

    public boolean isPauseHotwordEnabled() { return prefs.getBoolean(KEY_PAUSE_HOTWORD, false); }
    public void setPauseHotwordEnabled(boolean v) { prefs.edit().putBoolean(KEY_PAUSE_HOTWORD, v).apply(); }

    public boolean hasWriteSecureSettings() {
        return appContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isHotwordPausedByMode() { return hotwordPausedByMode; }

    public boolean isSustainedPerfEnabled() { return prefs.getBoolean(KEY_SUSTAINED, true); }
    public void setSustainedPerfEnabled(boolean v) { prefs.edit().putBoolean(KEY_SUSTAINED, v).apply(); }

    /** Default OFF: with <42 ms on the 4 ms HAL no echo/reverb should ever be switched on automatically. */
    public boolean isAutoEchoMaskEnabled() { return prefs.getBoolean(KEY_AUTO_ECHO_MASK, false); }
    public void setAutoEchoMaskEnabled(boolean v) { prefs.edit().putBoolean(KEY_AUTO_ECHO_MASK, v).apply(); }

    public boolean isPreferUsbMicEnabled() { return prefs.getBoolean(KEY_PREFER_USB, true); }
    public void setPreferUsbMicEnabled(boolean v) { prefs.edit().putBoolean(KEY_PREFER_USB, v).apply(); }

    public boolean isRestoreMicGainEnabled() { return prefs.getBoolean(KEY_RESTORE_MIC_GAIN, true); }
    public void setRestoreMicGainEnabled(boolean v) { prefs.edit().putBoolean(KEY_RESTORE_MIC_GAIN, v).apply(); }

    public int getSpeakerZone() { return prefs.getInt(KEY_SPEAKER_ZONE, SyuDspClient.ZONE_ALL); }
    public void setSpeakerZone(int mode) { prefs.edit().putInt(KEY_SPEAKER_ZONE, mode).apply(); }

    public boolean isActive() { return active; }
    public boolean isTaZeroedByMode() { return taZeroedByMode; }

    /** True once the TA rebase has actually been written (false if pending, skipped or restored). */
    public boolean isTaRebaseApplied() {
        return taZeroedByMode && dspClient != null && dspClient.isNeutralActive();
    }

    /** e.g. "TA Rebased (-4.0ms, auto-restore)" / "TA Normal". */
    public String taStatusLabel() {
        if (isTaRebaseApplied()) {
            float ms = dspClient.getLastRebaseSavedMs();
            return ms > 0f
                ? String.format(java.util.Locale.US, "TA Rebased (-%.1fms, auto-restore)", ms)
                : "TA Rebased (-4ms, auto-restore)";
        }
        if (taZeroedByMode) return "TA Rebase skipped (already minimal / unknown)";
        if (dspClient != null && dspClient.isNeutralActive()) return "TA Override active (restores on exit)";
        return "TA Normal";
    }
    public boolean isVisualizerHookPaused() { return visualizerHookPaused; }

    /**
     * Crash/ACC-power-cut recovery: call once SyuDspClient connects on app startup.
     * Restores any car state left active if the previous session was killed unexpectedly.
     */
    public void recoverIfNeeded() {
        boolean dirty = prefs.getBoolean(KEY_DIRTY, false);
        boolean orphanTa = !active && dspClient != null && dspClient.isNeutralActive();
        boolean orphanSpk = !active && dspClient != null && dspClient.isSpeakerZoneActive();
        if (!dirty && !orphanTa && !orphanSpk) return;
        Log.w(TAG, "Recovering Car Karaoke Mode state after unclean previous exit (dirty=" + dirty + ", ta=" + orphanTa + ", spk=" + orphanSpk + ")...");
        if (dspClient != null && dspClient.isConnected()) {
            Runnable finishClear = () -> {
                if (!active && !dspClient.isNeutralActive() && !dspClient.isSpeakerZoneActive()) {
                    prefs.edit().putBoolean(KEY_DIRTY, false).remove(KEY_SAVED_PRESET).apply();
                }
                notifyListener();
            };
            if (dspClient.isSpeakerZoneActive()) {
                dspClient.restoreSpeakerZone(finishClear);
            }
            if (dspClient.isNeutralActive()) {
                dspClient.restoreBackup(finishClear);
            } else if (!dspClient.isSpeakerZoneActive()) {
                prefs.edit().putBoolean(KEY_DIRTY, false).remove(KEY_SAVED_PRESET).apply();
            }
            dspClient.restoreMicPreampGain();
        } else if (!orphanTa && !orphanSpk) {
            prefs.edit().putBoolean(KEY_DIRTY, false).remove(KEY_SAVED_PRESET).apply();
        }
        restoreHotwordService();
        applyDuduVisualizerHook(false);
        broadcastModeChanged(false, false);
        notifyListener();
    }

    /**
     * Enters Car Karaoke Mode: rebases AK7739 TA (C=32 only, exact snapshot saved first),
     * pauses Hey Google voice_interaction_service (when on built-in mic & WRITE_SECURE_SETTINGS granted),
     * engages Sustained Performance Mode, and fires the Visualizer/Ambient-Light pause hook.
     */
    public void enter(Activity activity, int currentVocalPreset, boolean usingUsbDirect, Runnable onReady) {
        if (active) {
            if (onReady != null) onReady.run();
            return;
        }
        active = true;
        savedPresetBeforeMode = currentVocalPreset;
        prefs.edit()
            .putBoolean(KEY_DIRTY, true)
            .putInt(KEY_SAVED_PRESET, currentVocalPreset)
            .commit();

        // 1. Sustained Performance Mode (prevents UIS7870 thermal downclocking / xruns)
        if (activity != null && isSustainedPerfEnabled()) {
            applySustainedPerformance(activity, true);
        }

        // 2. Reversibly pause Hey Google hotword on built-in mic (~15 ms saved; unnecessary on Direct USB UAC)
        if (!usingUsbDirect && isPauseHotwordEnabled()) {
            pauseHotwordService();
        }

        // 3. DuduOS Session-0 Visualizer / Ambient-Light audio-rhythm hook
        if (isPauseVisualizerEnabled()) {
            applyDuduVisualizerHook(true);
        }

        // 4. Notify listeners / companion automations
        broadcastModeChanged(true, visualizerHookPaused);

        // 5. AK7739 Time Alignment rebase + optional Speaker Zone (C=53) front attenuation.
        if (dspClient != null && dspClient.isConnected() && getSpeakerZone() != SyuDspClient.ZONE_ALL) {
            dspClient.applySpeakerZone(getSpeakerZone(), null);
        }
        //    Do not skip on dspClient.isNeutralActive(): during rapid ON->OFF->ON, OFF's restoreBackup()
        //    may still be queued/running on writerExec, and applyRebasedMinLatency() serializes behind it.
        if (isZeroTaEnabled() && dspClient != null && dspClient.isConnected()) {
            taZeroedByMode = true;
            dspClient.applyRebasedMinLatency(() -> {
                Log.i(TAG, "Car Karaoke Mode ACTIVE (" + taStatusLabel() + ")");
                notifyListener();
                if (onReady != null) onReady.run();
            });
        } else {
            taZeroedByMode = false;
            Log.i(TAG, "Car Karaoke Mode ACTIVE");
            notifyListener();
            if (onReady != null) onReady.run();
        }
    }

    /**
     * Exits Car Karaoke Mode and restores every modified car/system setting cleanly.
     * Returns the saved vocal preset index (>=0) if one should be restored, or -1.
     */
    public int exit(Activity activity, Runnable onRestored) {
        int presetToRestore = savedPresetBeforeMode;
        savedPresetBeforeMode = -1;

        if (!active && !prefs.getBoolean(KEY_DIRTY, false)) {
            if (onRestored != null) onRestored.run();
            return -1;
        }
        active = false;

        // 1. Restore Sustained Performance Mode
        if (activity != null && sustainedApplied) {
            applySustainedPerformance(activity, false);
        }

        // 2. Restore Hey Google hotword voice_interaction_service if paused
        restoreHotwordService();

        // 3. Restore DuduOS Visualizer / Ambient-Light audio-rhythm hook
        if (visualizerHookPaused) {
            applyDuduVisualizerHook(false);
        }

        // 3. Broadcast clean exit
        broadcastModeChanged(false, false);

        // 4. Restore AK7739 HW Mic Preamp, Speaker Zone (C=53), & exact saved C=32 Time Alignment.
        boolean taPending = (taZeroedByMode || (dspClient != null && dspClient.isNeutralActive()));
        boolean spkPending = (dspClient != null && dspClient.isSpeakerZoneActive());
        if (dspClient != null && dspClient.isConnected()) {
            if (isRestoreMicGainEnabled()) {
                dspClient.restoreMicPreampGain();
            }
            if (taPending || spkPending) {
                taZeroedByMode = false;
                Runnable finishExit = () -> {
                    if (!active && !dspClient.isNeutralActive() && !dspClient.isSpeakerZoneActive()) {
                        prefs.edit().putBoolean(KEY_DIRTY, false).remove(KEY_SAVED_PRESET).apply();
                        Log.i(TAG, "Car Karaoke Mode EXITED (exact pre-karaoke AK7739 settings restored)");
                    } else if (!active && (dspClient.isNeutralActive() || dspClient.isSpeakerZoneActive())) {
                        Log.w(TAG, "Car Karaoke Mode EXITED, DSP restore still pending");
                    }
                    notifyListener();
                    if (onRestored != null) onRestored.run();
                };
                if (spkPending && !taPending) {
                    dspClient.restoreSpeakerZone(finishExit);
                } else if (spkPending) {
                    dspClient.restoreSpeakerZone(() -> dspClient.restoreBackup(finishExit));
                } else {
                    dspClient.restoreBackup(finishExit);
                }
                return presetToRestore;
            }
        } else if (taPending || spkPending) {
            taZeroedByMode = false;
            Log.w(TAG, "Car Karaoke Mode EXITED while DSP disconnected — keeping recovery flags for next connect");
            notifyListener();
            if (onRestored != null) onRestored.run();
            return presetToRestore;
        }

        taZeroedByMode = false;
        prefs.edit().putBoolean(KEY_DIRTY, false).remove(KEY_SAVED_PRESET).apply();
        Log.i(TAG, "Car Karaoke Mode EXITED");
        notifyListener();
        if (onRestored != null) onRestored.run();
        return presetToRestore;
    }

    private void pauseHotwordService() {
        if (!hasWriteSecureSettings()) {
            Log.i(TAG, "WRITE_SECURE_SETTINGS not granted — skipping Hey Google hotword pause");
            return;
        }
        try {
            String cur = Settings.Secure.getString(appContext.getContentResolver(), "voice_interaction_service");
            if (cur != null && !cur.isEmpty()) {
                prefs.edit().putString(KEY_SAVED_VIS, cur).commit();
                Settings.Secure.putString(appContext.getContentResolver(), "voice_interaction_service", null);
                hotwordPausedByMode = true;
                Log.i(TAG, "Paused voice_interaction_service (saved: " + cur + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to pause voice_interaction_service: " + t.getMessage());
        }
    }

    private void restoreHotwordService() {
        String saved = prefs.getString(KEY_SAVED_VIS, null);
        if (saved == null || saved.isEmpty()) {
            hotwordPausedByMode = false;
            return;
        }
        if (!hasWriteSecureSettings()) {
            hotwordPausedByMode = false;
            return;
        }
        try {
            Settings.Secure.putString(appContext.getContentResolver(), "voice_interaction_service", saved);
            prefs.edit().remove(KEY_SAVED_VIS).commit();
            hotwordPausedByMode = false;
            Log.i(TAG, "Restored voice_interaction_service: " + saved);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to restore voice_interaction_service: " + t.getMessage());
        }
    }

    private void applySustainedPerformance(Activity activity, boolean enable) {
        try {
            PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isSustainedPerformanceModeSupported() && activity.getWindow() != null) {
                activity.getWindow().setSustainedPerformanceMode(enable);
                sustainedApplied = enable;
            }
        } catch (Throwable t) {
            Log.w(TAG, "SustainedPerformanceMode toggle failed: " + t.getMessage());
        }
    }

    /**
     * Pluggable DuduOS Session-0 Visualizer / Ambient-Light rhythm suspend/restore hook.
     *
     * On the DUDU7, pid 2333 (com.dudu.autoui) holds Effect ID 11 (Visualizer) on Session 0,
     * which causes AudioFlinger to deny FastMixer (~13-15 ms extra MonoPipe latency).
     * Once we inspect com.dudu.autoui's exact exported broadcast/setting on the next drive,
     * its reversible toggle plugs in right here so ambient lights pause only during karaoke
     * and resume automatically when karaoke ends.
     */
    private void applyDuduVisualizerHook(boolean pause) {
        visualizerHookPaused = pause;
        Log.i(TAG, "DuduOS Visualizer/Ambient-Light hook -> " + (pause ? "PAUSE requested" : "RESUME requested"));
    }

    private void broadcastModeChanged(boolean isActive, boolean visPaused) {
        try {
            Intent i = new Intent(ACTION_KARAOKE_MODE_CHANGED);
            i.putExtra(EXTRA_ACTIVE, isActive);
            i.putExtra(EXTRA_PAUSE_VISUALIZER, visPaused);
            appContext.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    // ---- Live Car Bottleneck Introspection ----

    /** Counts active background recorders (e.g. Hey Google HOTWORD) via sanctioned AudioManager API. */
    public static int countBackgroundRecorders(Context ctx, boolean ownEngineRunning) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return 0;
            List<AudioRecordingConfiguration> list = am.getActiveRecordingConfigurations();
            if (list == null) return 0;
            int total = list.size();
            return ownEngineRunning ? Math.max(0, total - 1) : total;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Returns true if AAudio output was downgraded from LOW_LATENCY(12) to NONE(10), e.g. by Session-0 Visualizer. */
    public static Boolean isFastMixerGranted(String telemetryJsonRaw) {
        if (telemetryJsonRaw == null || telemetryJsonRaw.isEmpty()) return null;
        try {
            JSONObject j = new JSONObject(telemetryJsonRaw);
            if (!j.optBoolean("open", false)) return null;
            JSONObject a = j.optJSONObject("actual");
            if (a == null) return null;
            int perfOut = a.optInt("perf_out", 0);
            if (perfOut == 0) return null;
            return perfOut == 12;
        } catch (Throwable t) {
            return null;
        }
    }

    public String buildStatusSummary(boolean usbDirectActive, boolean engineRunning, String telemetryJsonRaw) {
        StringBuilder sb = new StringBuilder();
        sb.append(active ? "CAR MODE: ON" : "CAR MODE: STANDBY");
        sb.append("  |  ").append(taStatusLabel());
        Boolean fast = isFastMixerGranted(telemetryJsonRaw);
        if (fast != null) {
            sb.append("  |  FastMixer: ").append(fast ? "ACTIVE" : "BLOCKED (Visualizer)");
        }
        int bgRec = countBackgroundRecorders(appContext, engineRunning && !usbDirectActive);
        if (usbDirectActive) {
            sb.append("  |  Mic: Direct USB (bypassed)");
        } else if (hotwordPausedByMode) {
            sb.append("  |  Hotword: PAUSED (auto-restore)");
        } else if (bgRec > 0) {
            sb.append("  |  BG Mic: ").append(bgRec).append(" active (Hey Google)");
        } else {
            sb.append("  |  BG Mic: Clear");
        }
        return sb.toString();
    }

    private void notifyListener() {
        if (listener != null) {
            listener.onCarModeStateChanged(active, active ? "Car Karaoke Mode ACTIVE" : "Car settings restored");
        }
    }
}
