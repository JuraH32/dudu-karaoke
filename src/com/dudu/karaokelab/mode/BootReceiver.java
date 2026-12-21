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
    private static final long SETTLE_MS = 4000;
    private static final long RETRY_GAP_MS = 4000;
    private static final int MAX_ATTEMPTS = 3;
    /** Stay well inside the 60 s background-broadcast budget of goAsync(). */
    private static final long BUDGET_MS = 45_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        // Never leave Spotify / YouTube muted after a crash or reboot (runs before ANY early return).
        final Future<?> vrRestore = VocalRemoverSession.recoverPendingMuteRestoreAsync(context);
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        final Context app = context.getApplicationContext();
        if (!LowLatencyHalEnabler.isAutoBootEnabled(app)) {
            Log.i(TAG, "boot: auto-enable 4ms HAL is OFF (DIAG tab) — leaving stock HAL");
            if (vrRestore != null) {
                // Keep the process alive until the AppOps restore finished (it retries while adbd boots).
                final PendingResult pr = goAsync();
                new Thread(() -> {
                    awaitQuietly(vrRestore, BUDGET_MS);
                    pr.finish();
                }, "DuduVrBootRestore").start();
            }
            return;
        }
        final int period = LowLatencyHalEnabler.getTargetPeriod(app);
        final boolean firewall = LowLatencyHalEnabler.isFirewallEnabled(app);
        final PendingResult pending = goAsync();
        new Thread(() -> {
            long start = SystemClock.elapsedRealtime();
            try {
                // Give adbd (TCP 5555) and vendor.audio-hal time to settle after a cold boot.
                SystemClock.sleep(SETTLE_MS);
                LowLatencyHalEnabler.Result r = null;
                for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                    r = LowLatencyHalEnabler.enable(app, period, firewall);
                    Log.i(TAG, "boot attempt " + attempt + "/" + MAX_ATTEMPTS + ": " + r);
                    if (r.ok) break;
                    if (SystemClock.elapsedRealtime() - start + RETRY_GAP_MS + 15_000 > BUDGET_MS) break;
                    SystemClock.sleep(RETRY_GAP_MS);
                }
                Log.i(TAG, "boot auto-enable " + period + "x2 " + (r != null && r.ok ? "DONE" : "FAILED")
                    + " in " + (SystemClock.elapsedRealtime() - start) + " ms");
            } catch (Throwable t) {
                Log.e(TAG, "boot auto-enable crashed", t);
            } finally {
                if (vrRestore != null) {
                    awaitQuietly(vrRestore, Math.max(1000, BUDGET_MS - (SystemClock.elapsedRealtime() - start)));
                }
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
