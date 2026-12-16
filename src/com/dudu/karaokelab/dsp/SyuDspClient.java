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
import android.util.Log;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
    private boolean notifyPending = false;
    private volatile boolean neutralActive = false;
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
                    liveSnapshot.record(u, ints);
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
            notifyPending = false;
            if (listener != null) listener.onDspStateUpdated(liveSnapshot.copy());
        }
    };

    public SyuDspClient(Context ctx, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.listener = listener;
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.neutralActive = prefs.getBoolean(KEY_BYPASS_ACTIVE, false);
    }

    private void scheduleNotify() {
        if (!notifyPending) {
            notifyPending = true;
            mainHandler.postDelayed(notifyRunnable, 80);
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
        if (!bound) return;
        IBinder r = remote;
        if (r != null) {
            for (int u : DspSnapshot.TRACKED_U_CODES) unregisterCode(r, u);
        }
        try { appContext.unbindService(this); } catch (Exception ignored) {}
        bound = false;
        remote = null;
    }

    public boolean isConnected() { return remote != null; }
    public boolean isNeutralActive() { return neutralActive; }
    public DspSnapshot captureCurrent() { return liveSnapshot.copy(); }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        remote = service;
        Log.i(TAG, "Connected to " + name);
        for (int u : DspSnapshot.TRACKED_U_CODES) registerCode(service, u, 1);
        mainHandler.post(() -> {
            if (listener != null) listener.onDspConnectionChanged(true);
            // Crash-recovery: if previous session died while neutral bypass was active, restore automatically!
            if (prefs.getBoolean(KEY_BYPASS_ACTIVE, false)) {
                mainHandler.postDelayed(() -> restoreBackup(null), 500);
            }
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

    public void sendCmd(int cmdCode, int[] ints) {
        IBinder r = remote;
        if (r == null || ints == null) return;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(REMOTE_DESC);
            data.writeInt(cmdCode);
            data.writeIntArray(ints);
            data.writeFloatArray(null);
            data.writeStringArray(null);
            r.transact(1, data, null, IBinder.FLAG_ONEWAY);
        } catch (Exception e) {
            Log.e(TAG, "cmd failed c=" + cmdCode + " ints=" + Arrays.toString(ints), e);
        } finally {
            data.recycle();
        }
    }

    /** C=93: AK7739 hardware mic pre-amp gain (-10..30, reg 0x0004). */
    public void setMicPreampGain(int gain) {
        int clamped = Math.max(-10, Math.min(30, gain));
        writerExec.execute(() -> sendCmd(93, new int[] { clamped }));
    }

    public void restoreMicPreampGain() {
        if (origMicGain != null && remote != null) {
            int g = origMicGain;
            writerExec.execute(() -> sendCmd(93, new int[] { g }));
        }
    }

    /**
     * Snapshots current AK7739 state to SharedPreferences, then zeroes Time Alignment,
     * turns off Surround, CSAuto, Loudness, P2Bass, Delay Mixer, and flattens EQ.
     */
    public void applyNeutralMinLatency(Runnable onDone) {
        if (remote == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        writerExec.execute(() -> {
            if (!prefs.getBoolean(KEY_BYPASS_ACTIVE, false)) {
                DspSnapshot backup = liveSnapshot.copy();
                prefs.edit()
                    .putString(KEY_BACKUP, backup.toJson().toString())
                    .putBoolean(KEY_BYPASS_ACTIVE, true)
                    .commit();
            }
            // Surround/TA enable OFF, Surround mode 0, All-channel Time Alignment = 0
            sendCmd(30, new int[] { 0 }); sleepQuiet(10);
            sendCmd(31, new int[] { 0 }); sleepQuiet(10);
            sendCmd(32, new int[] { 0x40000000, 0 }); sleepQuiet(15);
            // Loudness OFF, P2Bass OFF
            sendCmd(4, new int[] { 0 }); sleepQuiet(8);
            sendCmd(26, new int[] { 0 }); sleepQuiet(8);
            // Zero CSAuto & Delay Mixer entries that exist in live snapshot
            DspSnapshot cur = liveSnapshot.copy();
            for (int u : new int[] { 68, 69 }) {
                TreeMap<Integer, Integer> m = cur.indexed.get(u);
                if (m != null) {
                    for (Integer idx : m.keySet()) {
                        sendCmd(u, new int[] { idx, 0 });
                        sleepQuiet(6);
                    }
                }
            }
            // Flatten 36-band EQ to neutral value (10 = 0 dB in AK7739 live dump)
            TreeMap<Integer, Integer> eq = cur.indexed.get(9);
            if (eq != null) {
                for (Integer band : eq.keySet()) {
                    sendCmd(1, new int[] { band, 10 });
                    sleepQuiet(4);
                }
            }
            neutralActive = true;
            Log.i(TAG, "Applied AK7739 neutral min-latency profile");
            if (onDone != null) mainHandler.post(onDone);
        });
    }

    public void restoreBackup(Runnable onDone) {
        String raw = prefs.getString(KEY_BACKUP, null);
        if (remote == null || raw == null || raw.isEmpty()) {
            neutralActive = false;
            prefs.edit().putBoolean(KEY_BYPASS_ACTIVE, false).apply();
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        DspSnapshot target = DspSnapshot.fromJson(raw);
        applySnapshot(target, () -> {
            neutralActive = false;
            prefs.edit().putBoolean(KEY_BYPASS_ACTIVE, false).apply();
            if (onDone != null) onDone.run();
        });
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
        writerExec.execute(() -> {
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
        });
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
