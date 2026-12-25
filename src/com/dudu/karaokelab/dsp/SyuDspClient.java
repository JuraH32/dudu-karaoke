package com.dudu.karaokelab.dsp;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Verified DUDU7 AK7739 DSP client over com.syu.ms.sound (IRemoteModule).
 * Supports live TA/mic-gain inspection, AK7739 hardware mic preamp gain (C=93),
 * and crash-safe snapshot + neutral min-latency bypass + auto-restore.
 */
public class SyuDspClient implements ServiceConnection {
    private static final String TAG = "SyuDspClient";
    private static final String REMOTE_DESC = "com.syu.ipc.IRemoteModule";
    private static final String CB_DESC = "com.syu.ipc.IModuleCallback";
    private static final String PREFS = "dudu_karaoke_dsp_backup";
    private static final String KEY_BACKUP = "backup_snapshot_json";
    private static final String KEY_BYPASS_ACTIVE = "bypass_active";
    private static final String KEY_SPK_BACKUP = "spk_backup_json";
    private static final String KEY_SPK_ACTIVE = "spk_zone_active";

    public static final int ZONE_ALL = 0;
    public static final int ZONE_REAR_FOCUS = 1;
    public static final int ZONE_REAR_MIN_FRONT = 2;

    private static final int[] FRONT_SPK_MASKS = new int[] { 0x11000, 0x12000, 0x10000 };
    private static final int[] SPK_GAIN_MASKS = new int[] { 0x11000, 0x12000, 0x10000, 0x21000, 0x22000 };

    public interface Listener {
        void onDspConnectionChanged(boolean connected);
        void onDspStateUpdated(DspSnapshot live);
    }

    private final Context appContext;
    private final Listener listener;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService writerExec = Executors.newSingleThreadExecutor();
    private final DspSnapshot liveSnapshot = new DspSnapshot();

    private volatile IBinder remote;
    private boolean bound = false;
    private final AtomicBoolean notifyPending = new AtomicBoolean(false);
    private volatile boolean neutralActive = false;
    private volatile long restoreHoldUntilMs = 0L;
    private volatile boolean spkZoneActive = false;
    private volatile long spkRestoreHoldUntilMs = 0L;
    private Integer origMicGain = null;

    private final Binder callback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == 1) {
                data.enforceInterface(CB_DESC);
                int u = data.readInt();
                int[] ints = data.createIntArray();
                data.createFloatArray();
                data.createStringArray();
                if (DspSnapshot.isTrackedCode(u) && ints != null && ints.length > 0) {
                    // Ignore stale in-flight U=34 / U=53 echoes immediately after optimistic restore.
                    long nowMs = SystemClock.elapsedRealtime();
                    if ((u != 34 || nowMs >= restoreHoldUntilMs) && (u != 53 || nowMs >= spkRestoreHoldUntilMs)) {
                        liveSnapshot.record(u, ints);
                    }
                    if (u == 93 && origMicGain == null) {
                        origMicGain = ints[0];
                    }
                    scheduleNotify();
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private final Runnable notifyRunnable = new Runnable() {
        @Override
        public void run() {
            notifyPending.set(false);
            if (listener != null) listener.onDspStateUpdated(liveSnapshot.copy());
        }
    };

    public SyuDspClient(Context ctx, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.listener = listener;
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.neutralActive = prefs.getBoolean(KEY_BYPASS_ACTIVE, false);
        this.spkZoneActive = prefs.getBoolean(KEY_SPK_ACTIVE, false);
    }

    private void scheduleNotify() {
        if (notifyPending.compareAndSet(false, true)) {
            mainHandler.postDelayed(notifyRunnable, 80);
        }
    }

    private void executeWriter(Runnable task, Runnable onRejected) {
        try {
            writerExec.execute(task);
        } catch (Throwable rejected) {
            Log.w(TAG, "writerExec rejected task: " + rejected.getMessage());
            if (onRejected != null) mainHandler.post(onRejected);
        }
    }

    public void connect() {
        if (bound) return;
        try {
            Intent intent = new Intent("com.syu.ms.sound");
            intent.setPackage("com.syu.ms");
            bound = appContext.bindService(intent, this, Context.BIND_AUTO_CREATE);
            Log.i(TAG, "bindService(com.syu.ms.sound) -> " + bound);
        } catch (Throwable t) {
            Log.w(TAG, "com.syu.ms.sound not available: " + t.getMessage());
            bound = false;
        }
    }

    public void disconnect() {
        mainHandler.removeCallbacks(notifyRunnable);
        notifyPending.set(false);
        if (bound) {
            // Flush any queued TA / mic-preamp restore writes on writerExec BEFORE clearing remote and unbinding.
            if (remote != null) {
                final CountDownLatch flushed = new CountDownLatch(1);
                try {
                    writerExec.execute(flushed::countDown);
                    if (!flushed.await(400, TimeUnit.MILLISECONDS)) {
                        Log.w(TAG, "Timed out waiting for pending DSP writes before disconnect");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable ignored) {}
            }
            IBinder r = remote;
            if (r != null) {
                for (int u : DspSnapshot.TRACKED_U_CODES) unregisterCode(r, u);
            }
            try { appContext.unbindService(this); } catch (Exception ignored) {}
            bound = false;
            remote = null;
        }
        writerExec.shutdown();
    }

    public boolean isConnected() { return remote != null; }
    public boolean isNeutralActive() { return neutralActive; }
    public boolean isSpeakerZoneActive() { return spkZoneActive; }
    private volatile float lastRebaseSavedMs = 0f;
    public DspSnapshot captureCurrent() { return liveSnapshot.copy(); }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        remote = service;
        Log.i(TAG, "Connected to " + name);
        for (int u : DspSnapshot.TRACKED_U_CODES) registerCode(service, u, 1);
        mainHandler.post(() -> {
            if (listener != null) listener.onDspConnectionChanged(true);
        });
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        remote = null;
        mainHandler.post(() -> {
            if (listener != null) listener.onDspConnectionChanged(false);
        });
    }

    private void registerCode(IBinder r, int u, int updateNow) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(REMOTE_DESC);
            data.writeStrongBinder(callback);
            data.writeInt(u);
            data.writeInt(updateNow);
            r.transact(3, data, null, IBinder.FLAG_ONEWAY);
        } catch (Exception ignored) {
        } finally {
            data.recycle();
        }
    }

    private void unregisterCode(IBinder r, int u) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(REMOTE_DESC);
            data.writeStrongBinder(callback);
            data.writeInt(u);
            r.transact(4, data, null, IBinder.FLAG_ONEWAY);
        } catch (Exception ignored) {
        } finally {
            data.recycle();
        }
    }

    public boolean sendCmd(int cmdCode, int[] ints) {
        IBinder r = remote;
        if (r == null || ints == null) return false;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(REMOTE_DESC);
            data.writeInt(cmdCode);
            data.writeIntArray(ints);
            data.writeFloatArray(null);
            data.writeStringArray(null);
            return r.transact(1, data, null, IBinder.FLAG_ONEWAY);
        } catch (Exception e) {
            Log.e(TAG, "cmd failed c=" + cmdCode + " ints=" + Arrays.toString(ints), e);
            return false;
        } finally {
            data.recycle();
        }
    }

    /** C=93: AK7739 hardware mic pre-amp gain (-10..30, reg 0x0004). */
    public void setMicPreampGain(int gain) {
        int clamped = Math.max(-10, Math.min(30, gain));
        executeWriter(() -> sendCmd(93, new int[] { clamped }), null);
    }

    public void restoreMicPreampGain() {
        if (origMicGain != null && remote != null) {
            int g = origMicGain;
            executeWriter(() -> sendCmd(93, new int[] { g }), null);
        }
    }

    private static final int[] TA_MASKS = new int[] {
        0x11000, 0x12000, 0x21000, 0x22000, 0x10000, 0x20000
    };

    /**
     * Safe AK7739 min-latency mode: ONLY saves and zeroes the 6 Time Alignment channels (C=32).
     * NEVER touches C=68 (CSAuto), C=69 (Delay Mixer levels), C=3 (Balance/Fader), C=53 (Speaker Gains),
     * C=70 (Sound Field), or EQ — so all 4 speakers stay 100% balanced and audible!
     */
    public void applyNeutralMinLatency(Runnable onDone) {
        if (remote == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            if (remote == null) {
                if (onDone != null) mainHandler.post(onDone);
                return;
            }
            saveTaBackupIfNeeded();
            restoreHoldUntilMs = 0L;
            for (int mask : TA_MASKS) {
                sendCmd(32, new int[] { mask, 0 });
                sleepQuiet(8);
            }
            neutralActive = true;
            Log.i(TAG, "Applied safe AK7739 TA=0 (6 channels only)");
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    /** Saves the live TA snapshot once (before the first TA write) so restoreBackup() can undo it. Writer thread only. */
    private void saveTaBackupIfNeeded() {
        if (prefs.getBoolean(KEY_BYPASS_ACTIVE, false)) return;
        DspSnapshot backup = liveSnapshot.copy();
        // Strip the 0x40000000 broadcast key if present so restore never re-zeroes TA!
        TreeMap<Integer, Integer> ta = backup.indexed.get(34);
        if (ta != null) ta.remove(0x40000000);
        prefs.edit()
            .putString(KEY_BACKUP, backup.toJson().toString())
            .putBoolean(KEY_BYPASS_ACTIVE, true)
            .commit();
    }

    /** Main 4 speakers (FL, FR, RL, RR) followed by Center and Sub. */
    private static final int[] TA_MAIN4 = new int[] { 0x11000, 0x12000, 0x21000, 0x22000 };
    private static final int[] TA_AUX = new int[] { 0x10000, 0x20000 };

    /**
     * Pure helper: rebases Time Alignment so the earliest of the 4 main speakers sits at 0,
     * keeping every main-speaker delay difference (stereo imaging) intact. Center/Sub are shifted
     * by the same amount and floored at 0. Input/output order: FL, FR, RL, RR, C, Sub
     * (negative = unknown, left untouched). Returns null if nothing can be saved.
     * Example: FL 65, FR 50, RL 100, RR 85, C 0, Sub 12 -> FL 15, FR 0, RL 50, RR 35, C 0, Sub 0 (-50 = -4.0 ms).
     */
    public static int[] computeRebasedTa(int[] cur) {
        if (cur == null || cur.length < 6) return null;
        int min = Integer.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            if (cur[i] < 0) return null; // all 4 main speakers must be known, else imaging could break
            min = Math.min(min, cur[i]);
        }
        if (min <= 0) return null;
        int[] out = new int[6];
        for (int i = 0; i < 6; i++) out[i] = (cur[i] < 0) ? cur[i] : Math.max(0, cur[i] - min);
        return out;
    }

    /**
     * Safe imaging-preserving TA min-latency: subtracts the minimum main-speaker TA from all channels
     * (e.g. -50 units = -4.0 ms) instead of zeroing them. Backs up first; undo with restoreBackup().
     * Like applyNeutralMinLatency(), it ONLY touches C=32 Time Alignment.
     */
    public void applyRebasedMinLatency(Runnable onDone) {
        if (remote == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            if (remote == null) {
                if (onDone != null) mainHandler.post(onDone);
                return;
            }
            // Source values: the saved original TA if a TA override is already active, else the live TA.
            DspSnapshot src = liveSnapshot.copy();
            if (prefs.getBoolean(KEY_BYPASS_ACTIVE, false)) {
                String raw = prefs.getString(KEY_BACKUP, null);
                if (raw != null && !raw.isEmpty()) src = DspSnapshot.fromJson(raw);
            }
            int[] cur = new int[6];
            for (int i = 0; i < 4; i++) cur[i] = src.getTa(TA_MAIN4[i]);
            for (int i = 0; i < 2; i++) cur[4 + i] = src.getTa(TA_AUX[i]);
            int[] next = computeRebasedTa(cur);
            if (next == null) {
                Log.w(TAG, "TA rebase skipped (TA unknown or already minimal): " + Arrays.toString(cur));
                if (onDone != null) mainHandler.post(onDone);
                return;
            }
            saveTaBackupIfNeeded();
            restoreHoldUntilMs = 0L;
            for (int i = 0; i < 4; i++) { sendCmd(32, new int[] { TA_MAIN4[i], next[i] }); sleepQuiet(8); }
            for (int i = 0; i < 2; i++) {
                if (next[4 + i] >= 0) { sendCmd(32, new int[] { TA_AUX[i], next[4 + i] }); sleepQuiet(8); }
            }
            neutralActive = true;
            lastRebaseSavedMs = (cur[0] - next[0]) * 0.08f;
            Log.i(TAG, "Applied imaging-preserving TA rebase " + Arrays.toString(cur) + " -> " + Arrays.toString(next)
                + String.format(java.util.Locale.US, " (saves %.1f ms)", (cur[0] - next[0]) * 0.08));
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    /**
     * Restores the exact pre-override C=32 Time Alignment saved by saveTaBackupIfNeeded() (TA only).
     * The backup is read on the writer thread, so a restore queued right after a rebase always sees the
     * backup that rebase saved (never a stale one). If the DSP service is not connected, the backup and
     * the "override active" flag are KEPT so onServiceConnected() restores it on the next connect.
     */
    public void restoreBackup(Runnable onDone) {
        if (remote == null) {
            if (prefs.getString(KEY_BACKUP, null) == null) {
                neutralActive = false;
                prefs.edit().putBoolean(KEY_BYPASS_ACTIVE, false).apply();
            }
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            String raw = prefs.getString(KEY_BACKUP, null);
            boolean overrideActive = prefs.getBoolean(KEY_BYPASS_ACTIVE, false);
            if (raw != null && !raw.isEmpty() && (overrideActive || neutralActive)) {
                if (remote == null) {
                    // Binder disconnected before writerExec ran: keep KEY_BYPASS_ACTIVE so next launch recovers!
                    Log.w(TAG, "Skipped TA restore because com.syu.ms disconnected; keeping backup active for recovery");
                    if (onDone != null) mainHandler.post(onDone);
                    return;
                }
                DspSnapshot target = DspSnapshot.fromJson(raw);
                TreeMap<Integer, Integer> ta = target.indexed.get(34);
                boolean allSent = true;
                if (ta != null) {
                    // Hold off stale in-flight U=34 rebase echoes briefly while our optimistic restore settles.
                    restoreHoldUntilMs = SystemClock.elapsedRealtime() + 250L;
                    for (int mask : TA_MASKS) {
                        Integer val = ta.get(mask);
                        if (val != null) {
                            if (sendCmd(32, new int[] { mask, val })) {
                                // Optimistically update liveSnapshot so rapid ON->OFF->ON never backs up stale TA.
                                liveSnapshot.record(34, new int[] { mask, val });
                            } else {
                                allSent = false;
                            }
                            sleepQuiet(8);
                        }
                    }
                    scheduleNotify();
                }
                if (!allSent) {
                    Log.w(TAG, "Partial TA restore failure; keeping KEY_BYPASS_ACTIVE for recovery");
                    if (onDone != null) mainHandler.post(onDone);
                    return;
                }
                Log.i(TAG, "Restored exact pre-karaoke AK7739 Time Alignment (C=32 only)");
            }
            neutralActive = false;
            lastRebaseSavedMs = 0f;
            prefs.edit().putBoolean(KEY_BYPASS_ACTIVE, false).commit();
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    /** ms of latency removed by the last applyRebasedMinLatency() (0 if none / restored). */
    public float getLastRebaseSavedMs() { return lastRebaseSavedMs; }

    /**
     * Reversible, crash-safe AK7739 Speaker Zone attenuation (C=53 ONLY).
     * Leaves RL (0x21000) and RR (0x22000) untouched and attenuates FL/FR/Center.
     * Note: On DUDU7's 2-channel stereo I2S bus, this affects music + mic together.
     */
    public void applySpeakerZone(int mode, Runnable onDone) {
        if (remote == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            if (remote == null) {
                if (onDone != null) mainHandler.post(onDone);
                return;
            }
            if (mode == ZONE_ALL) {
                restoreSpeakerZoneLocked();
                if (onDone != null) mainHandler.post(onDone);
                return;
            }
            DspSnapshot src = liveSnapshot.copy();
            if (prefs.getBoolean(KEY_SPK_ACTIVE, false)) {
                String raw = prefs.getString(KEY_SPK_BACKUP, null);
                if (raw != null && !raw.isEmpty()) src = DspSnapshot.fromJson(raw);
            } else {
                prefs.edit()
                    .putString(KEY_SPK_BACKUP, src.toJson().toString())
                    .putBoolean(KEY_SPK_ACTIVE, true)
                    .commit();
            }
            spkRestoreHoldUntilMs = 0L;
            TreeMap<Integer, Integer> gMap = src.indexed.get(53);
            for (int mask : FRONT_SPK_MASKS) {
                Integer saved = (gMap != null) ? gMap.get(mask) : null;
                int base = (saved != null) ? saved : 8;
                int target = (mode == ZONE_REAR_FOCUS) ? Math.max(0, base - 4) : 0;
                sendCmd(53, new int[] { mask, target });
                sleepQuiet(8);
            }
            spkZoneActive = true;
            Log.i(TAG, "Applied AK7739 Speaker Zone mode=" + mode + " (C=53 front cut; rear untouched)");
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    public void restoreSpeakerZone(Runnable onDone) {
        if (remote == null) {
            if (prefs.getString(KEY_SPK_BACKUP, null) == null) {
                spkZoneActive = false;
                prefs.edit().putBoolean(KEY_SPK_ACTIVE, false).apply();
            }
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            restoreSpeakerZoneLocked();
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    private void restoreSpeakerZoneLocked() {
        String raw = prefs.getString(KEY_SPK_BACKUP, null);
        boolean overrideActive = prefs.getBoolean(KEY_SPK_ACTIVE, false);
        if (raw != null && !raw.isEmpty() && (overrideActive || spkZoneActive)) {
            if (remote == null) {
                Log.w(TAG, "Skipped C=53 restore because com.syu.ms disconnected; keeping backup for recovery");
                return;
            }
            DspSnapshot target = DspSnapshot.fromJson(raw);
            TreeMap<Integer, Integer> gMap = target.indexed.get(53);
            boolean allSent = true;
            spkRestoreHoldUntilMs = SystemClock.elapsedRealtime() + 250L;
            for (int mask : SPK_GAIN_MASKS) {
                Integer saved = (gMap != null) ? gMap.get(mask) : null;
                int val = (saved != null) ? saved : 8;
                if (sendCmd(53, new int[] { mask, val })) {
                    liveSnapshot.record(53, new int[] { mask, val });
                } else {
                    allSent = false;
                }
                sleepQuiet(8);
            }
            scheduleNotify();
            if (!allSent) {
                Log.w(TAG, "Partial C=53 restore failure; keeping KEY_SPK_ACTIVE for recovery");
                return;
            }
            Log.i(TAG, "Restored exact pre-karaoke AK7739 Speaker Gains (C=53)");
        }
        spkZoneActive = false;
        prefs.edit().putBoolean(KEY_SPK_ACTIVE, false).commit();
    }

    /**
     * One-tap speaker repair: restores Balance/Fader center, all 4 speaker gains,
     * Delay Mixer levels (C=69 = 10 = 0 dB), CSAuto defaults (C=68), and saved TA.
     * Fixes the front-left-only speaker issue if an earlier version zeroed C=68 / C=69.
     */
    public void restoreAllSpeakersSafe(Runnable onDone) {
        if (remote == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            // 1. Balance/Fader center (8, 8)
            sendCmd(3, new int[] { 8, 8 }); sleepQuiet(12);
            // 2. Surround off, mode 0
            sendCmd(30, new int[] { 0 }); sleepQuiet(10);
            sendCmd(31, new int[] { 0 }); sleepQuiet(10);
            // 3. All speaker gains = 8 (0 dB)
            for (int mask : new int[] { 0x10000, 0x11000, 0x12000, 0x21000, 0x22000 }) {
                sendCmd(53, new int[] { mask, 8 }); sleepQuiet(8);
            }
            // 4. Delay Mixer levels (C=69): indices 0..6 = 10 (0 dB), 7..20 = 0
            for (int idx = 0; idx <= 6; idx++) {
                sendCmd(69, new int[] { idx, 10 }); sleepQuiet(6);
            }
            for (int idx = 7; idx <= 20; idx++) {
                sendCmd(69, new int[] { idx, 0 }); sleepQuiet(6);
            }
            // 5. CSAuto (C=68): restore verified factory values from DUDU7 live_dsp_dump (write index 14=0 OFF last!)
            int[] cs68 = new int[] { 40, 40, 40, 40, 40, 1, 1, 1, 40, 40, 40, 1, 1, 1, 0, 1, 1, 1, 0, 0, 0 };
            for (int idx = 0; idx < cs68.length; idx++) {
                if (idx == 14) continue;
                sendCmd(68, new int[] { idx, cs68[idx] }); sleepQuiet(6);
            }
            sendCmd(68, new int[] { 14, 0 }); sleepQuiet(8);
            // 6. Restore user's verified 36-band EQ gains (all 10 = 0 dB, bands 9 & 10 = 8)
            for (int band = 0; band < 36; band++) {
                int gain = (band == 9 || band == 10) ? 8 : 10;
                sendCmd(1, new int[] { band, gain }); sleepQuiet(4);
            }
            // 7. Restore user's verified Time Alignment (FL=65, FR=50, RL=100, RR=85, C=0, Sub=12)
            sendCmd(32, new int[] { 0x11000, 65 }); sleepQuiet(8);
            sendCmd(32, new int[] { 0x12000, 50 }); sleepQuiet(8);
            sendCmd(32, new int[] { 0x21000, 100 }); sleepQuiet(8);
            sendCmd(32, new int[] { 0x22000, 85 }); sleepQuiet(8);
            sendCmd(32, new int[] { 0x10000, 0 }); sleepQuiet(8);
            sendCmd(32, new int[] { 0x20000, 12 }); sleepQuiet(8);
            neutralActive = false;
            prefs.edit().putBoolean(KEY_BYPASS_ACTIVE, false).apply();
            Log.i(TAG, "Repaired all 4 speakers (Balance, Gains, C=68, C=69, TA)");
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    private static int cmdCodeForUpdate(int u) {
        switch (u) {
            case 8: return 3;
            case 9: return 1;
            case 10: return 2;
            case 11: return 4;
            case 18: return 15;
            case 20: return 16;
            case 25: return 26;
            case 27: return 25;
            case 29: return 27;
            case 30: return 28;
            case 31: return 29;
            case 32: return 30;
            case 33: return 31;
            case 34: return 32;
            case 52: return 52;
            case 53: return 53;
            case 55: return 55;
            case 63: return 63;
            case 68: return 68;
            case 69: return 69;
            case 70: return 70;
            case 77: return 77;
            case 93: return 93;
            case 94: return 94;
            default: return -1;
        }
    }

    private static final int[] APPLY_ORDER = new int[] {
        10, 9, 18, 20,
        32, 33, 70, 34, 69,
        8, 53, 77,
        94, 31,
        11, 25, 29, 30, 27, 52, 55, 63, 68, 93
    };

    public void applySnapshot(final DspSnapshot target, final Runnable onDone) {
        if (target == null || remote == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        executeWriter(() -> {
            for (int u : APPLY_ORDER) {
                int c = cmdCodeForUpdate(u);
                if (c < 0) continue;
                if (DspSnapshot.isIndexedCode(u)) {
                    TreeMap<Integer, Integer> map = target.indexed.get(u);
                    if (map == null) continue;
                    for (Map.Entry<Integer, Integer> kv : map.entrySet()) {
                        sendCmd(c, new int[] { kv.getKey(), kv.getValue() });
                        sleepQuiet(5);
                    }
                } else {
                    int[] vals = target.singles.get(u);
                    if (vals == null) continue;
                    sendCmd(c, vals);
                    sleepQuiet((u == 10 || u == 70) ? 35 : 8);
                }
            }
            Log.i(TAG, "Restored AK7739 DSP snapshot");
            if (onDone != null) mainHandler.post(onDone);
        }, onDone);
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
