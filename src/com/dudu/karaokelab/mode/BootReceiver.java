package com.dudu.karaokelab.mode;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import com.dudu.karaokelab.audio.VocalRemoverSession;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 0-tap cold-boot path: re-applies the 4 ms all-i2s HAL bind mount after BOOT_COMPLETED
 * (the bind mount itself never survives a reboot). Note: Android only delivers BOOT_COMPLETED to
 * an app that has been launched at least once since install / force-stop.
 *
 * Also the last line of defence for live vocal removal: if an unclean shutdown left Spotify /
 * YouTube muted via AppOps PLAY_AUDIO, the "dudu_vr_journal" restore runs FIRST, before any early return.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = LowLatencyHalEnabler.TAG;
    private static final long SETTLE_MS = 3500;
    private static final long RETRY_GAP_MS = 4500;
    private static final int MAX_ATTEMPTS = 6;
    /** Allow retries across ~35 s while staying well inside the 60 s goAsync() budget. */
    private static final long HAL_RETRY_WINDOW_MS = 35_000;
    private static final long BUDGET_MS = 45_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            // Still restore any pending AppOps mute if triggered unexpectedly.
            VocalRemoverSession.recoverPendingMuteRestoreAsync(app);
            return;
        }
        final boolean needVr = VocalRemoverSession.hasPendingMuteRestore(app);
        final boolean needHal = LowLatencyHalEnabler.isAutoBootEnabled(app);
        if (!needVr && !needHal) {
            Log.i(TAG, "boot: auto-enable 4ms HAL is OFF (DIAG tab) and no pending mute restore");
            return;
        }
        final int period = LowLatencyHalEnabler.getTargetPeriod(app);
        final boolean firewall = LowLatencyHalEnabler.isFirewallEnabled(app);
        final PendingResult pending = goAsync();
        new Thread(() -> {
            long start = SystemClock.elapsedRealtime();
            try {
                // Give adbd (TCP 5555) and vendor.audio-hal initial settle time after a cold boot.
                SystemClock.sleep(SETTLE_MS);

                // 1. Sequence vocal-removal AppOps mute restore FIRST on this thread so it never collides
                //    with LowLatencyHalEnabler's adbd root / DROP_ROOT_BG restart!
                if (needVr) {
                    Future<?> vrRestore = VocalRemoverSession.recoverPendingMuteRestoreAsync(app);
                    if (vrRestore != null) {
                        long vrBudget = needHal ? 15_000L : (BUDGET_MS - (SystemClock.elapsedRealtime() - start));
                        awaitQuietly(vrRestore, Math.max(2000L, vrBudget));
                    }
                }

                // 2. Apply 4 ms HAL with up to 6 retry attempts across ~35 s for slow cold boots.
                if (needHal) {
                    long halStart = SystemClock.elapsedRealtime();
                    LowLatencyHalEnabler.Result r = null;
                    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                        r = LowLatencyHalEnabler.enable(app, period, firewall);
                        Log.i(TAG, "boot attempt " + attempt + "/" + MAX_ATTEMPTS + ": " + r);
                        if (r.ok) break;
                        long totalElapsed = SystemClock.elapsedRealtime() - start;
                        long halElapsed = SystemClock.elapsedRealtime() - halStart;
                        if (attempt >= MAX_ATTEMPTS
                            || halElapsed + RETRY_GAP_MS > HAL_RETRY_WINDOW_MS
                            || totalElapsed + RETRY_GAP_MS + 5_000 > BUDGET_MS) {
                            break;
                        }
                        SystemClock.sleep(RETRY_GAP_MS);
                    }
                    Log.i(TAG, "boot auto-enable " + period + "x2 " + (r != null && r.ok ? "DONE" : "FAILED")
                        + " in " + (SystemClock.elapsedRealtime() - start) + " ms");
                }
            } catch (Throwable t) {
                Log.e(TAG, "boot receiver crashed", t);
            } finally {
                pending.finish();
            }
        }, "DuduHalBoot").start();
    }

    private static void awaitQuietly(Future<?> f, long ms) {
        try {
            f.get(ms, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "boot: vocal-removal mute restore did not finish in time: " + t);
        }
    }
}
