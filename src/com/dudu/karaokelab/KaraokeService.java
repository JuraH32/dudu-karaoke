package com.dudu.karaokelab;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import com.dudu.karaokelab.audio.NativeAudioEngine;
import com.dudu.karaokelab.audio.VocalRemoverSession;
import com.dudu.karaokelab.ui.FloatingKaraokeOverlay;

/**
 * Foreground service (microphone | mediaPlayback) so Android 13 never silences
 * mic monitoring when you switch to YouTube Karaoke / Spotify / KaraFun full-screen or split-screen!
 * While E3 music capture (AudioPlaybackCapture) is active it additionally runs with the
 * mediaProjection type, and reverts to microphone | mediaPlayback when capture stops.
 *
 * It also owns the draggable {@link FloatingKaraokeOverlay} quick toggle, so the 🎤 ON/OFF pill stays
 * alive over Spotify / YouTube / Maps while MainActivity is backgrounded. When only the overlay is
 * wanted (karaoke OFF), the service runs as a lightweight mediaPlayback-type foreground service.
 */
public class KaraokeService extends Service {
    private static final String CHANNEL_ID = "karaoke_live";
    private static final int NOTIF_ID = 42;

    public static final String ACTION_START = "com.dudu.karaokelab.SVC_START";
    public static final String ACTION_STOP = "com.dudu.karaokelab.SVC_STOP";
    public static final String ACTION_PANIC = "com.dudu.karaokelab.SVC_PANIC";
    public static final String ACTION_TOGGLE_MUTE = "com.dudu.karaokelab.SVC_TOGGLE_MUTE";
    public static final String ACTION_OVERLAY_SYNC = "com.dudu.karaokelab.SVC_OVERLAY_SYNC";
    public static final String ACTION_OVERLAY_OFF = "com.dudu.karaokelab.SVC_OVERLAY_OFF";
    /** Extra for MainActivity: "karaoke_on" | "karaoke_off" | "karaoke_toggle" (overlay tap with no live activity). */
    public static final String EXTRA_AUTORUN = "autorun";
    public static final String EXTRA_SUMMARY = "summary";
    public static final String EXTRA_MONITOR_ON = "monitor_on";

    public interface ActionListener {
        void onServicePanic();
        void onServiceToggleMute(boolean unmuted);
        void onServiceStop();
        /** App task swiped away: stop mic/VR/car mode without clearing the floating overlay preference. */
        void onServiceTaskRemoved();
        /** Floating overlay single tap: toggle Karaoke Mode ON/OFF. */
        void onServiceToggleKaraoke();
        /** Floating overlay was hidden from the notification (so the UI can update its button). */
        void onServiceOverlayChanged(boolean showing);
    }

    private static final String TAG = "KaraokeService";
    private static volatile ActionListener actionListener;
    /** Mic monitoring wants the service (startOrUpdate, including notification-muted state) vs. explicitly stopped (stop). */
    private static volatile boolean sMicWanted = false;
    /** Music capture wants the mediaProjection foreground type. */
    private static volatile boolean sProjectionRequested = false;
    /** True once startForeground() succeeded WITH the mediaProjection type (safe to getMediaProjection). */
    private static volatile boolean sProjectionForeground = false;
    /** Root-capture vocal removal replay wants the mediaPlayback foreground type (started immediately on slider release). */
    private static volatile boolean sMediaReplayRequested = false;
    /** The floating quick-toggle overlay is enabled (keeps the service alive even with karaoke OFF). */
    private static volatile boolean sOverlayWanted = false;
    /** Last Karaoke Mode state pushed by MainActivity (drives the overlay pill). */
    private static volatile boolean sKaraokeOn = false;
    private static KaraokeService sInstance; // main thread only
    private String lastSummary = "Low-Latency Mic Monitor";
    private boolean monitorOn = false;
    private FloatingKaraokeOverlay overlay;

    public static void setActionListener(ActionListener l) {
        actionListener = l;
    }

    public static void startOrUpdate(Context ctx, String summary, boolean monitorOn) {
        sMicWanted = true;
        Intent i = new Intent(ctx, KaraokeService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_SUMMARY, summary);
        i.putExtra(EXTRA_MONITOR_ON, monitorOn);
        try {
            ctx.startForegroundService(i);
        } catch (Throwable ignored) {}
    }

    public static void stop(Context ctx) {
        sMicWanted = false;
        if (sProjectionRequested || sMediaReplayRequested || sOverlayWanted) {
            // Music capture / vocal removal / floating overlay still need the service: keep it, just update it.
            Intent i = new Intent(ctx, KaraokeService.class);
            i.setAction(ACTION_START);
            i.putExtra(EXTRA_MONITOR_ON, false);
            try { ctx.startForegroundService(i); } catch (Throwable ignored) {}
            return;
        }
        try {
            ctx.stopService(new Intent(ctx, KaraokeService.class));
        } catch (Throwable ignored) {}
    }

    /**
     * Starts/updates the service with FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK for root-capture vocal
     * removal replay. Call immediately on slider release while MainActivity is still in the foreground.
     */
    public static void startForMediaReplay(Context ctx, String summary) {
        sMediaReplayRequested = true;
        Intent i = new Intent(ctx, KaraokeService.class);
        i.setAction(ACTION_START);
        if (summary != null) i.putExtra(EXTRA_SUMMARY, summary);
        try {
            ctx.startForegroundService(i);
        } catch (Throwable t) {
            sMediaReplayRequested = false;
            Log.e(TAG, "startForegroundService(mediaPlayback) failed", t);
        }
    }

    /** Root-capture vocal removal ended: revert/update or stop if nothing else needs the service. */
    public static void stopMediaReplay(Context ctx) {
        if (!sMediaReplayRequested) return;
        sMediaReplayRequested = false;
        if (sMicWanted || sProjectionRequested || sOverlayWanted) {
            Intent i = new Intent(ctx, KaraokeService.class);
            i.setAction(ACTION_START);
            try { ctx.startForegroundService(i); } catch (Throwable ignored) {}
        } else {
            try { ctx.stopService(new Intent(ctx, KaraokeService.class)); } catch (Throwable ignored) {}
        }
    }

    /**
     * Starts/updates the service with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION added. Must be called
     * (and {@link #isProjectionForeground()} must become true) BEFORE MediaProjectionManager.getMediaProjection().
     */
    public static void startForProjection(Context ctx, String summary) {
        sProjectionRequested = true;
        sProjectionForeground = false;
        Intent i = new Intent(ctx, KaraokeService.class);
        i.setAction(ACTION_START);
        if (summary != null) i.putExtra(EXTRA_SUMMARY, summary);
        try {
            ctx.startForegroundService(i);
        } catch (Throwable t) {
            sProjectionRequested = false;
            sProjectionForeground = false;
            Log.e(TAG, "startForegroundService(mediaProjection) failed", t);
        }
    }

    /** Music capture ended: revert to microphone | mediaPlayback (or stop if mic monitoring is off). */
    public static void stopProjection(Context ctx) {
        if (!sProjectionRequested && !sProjectionForeground) return;
        sProjectionRequested = false;
        sProjectionForeground = false;
        if (sMicWanted || sMediaReplayRequested || sOverlayWanted) {
            Intent i = new Intent(ctx, KaraokeService.class);
            i.setAction(ACTION_START);
            try { ctx.startForegroundService(i); } catch (Throwable ignored) {}
        } else {
            try { ctx.stopService(new Intent(ctx, KaraokeService.class)); } catch (Throwable ignored) {}
        }
    }

    public static boolean isProjectionForeground() { return sProjectionForeground; }

    // ==================== Floating quick-toggle overlay ====================

    /**
     * Shows / hides the floating overlay (persisted as floating_overlay_enabled). Returns false if the
     * overlay was requested but "Display over other apps" is not granted (the caller should request it).
     */
    public static boolean setOverlayEnabled(Context ctx, boolean on) {
        FloatingKaraokeOverlay.setEnabled(ctx, on);
        if (on && !FloatingKaraokeOverlay.canDraw(ctx)) {
            sOverlayWanted = false;
            return false;
        }
        applyOverlayWanted(ctx, on);
        return true;
    }

    /** Re-applies the persisted overlay preference (e.g. on app start). */
    public static void restoreOverlayFromPrefs(Context ctx) {
        boolean on = FloatingKaraokeOverlay.isEnabled(ctx) && FloatingKaraokeOverlay.canDraw(ctx);
        if (on && sOverlayWanted && isOverlayShowing()) return; // already up: avoid a service restart per onResume
        if (on || sOverlayWanted) applyOverlayWanted(ctx, on);
    }

    private static void applyOverlayWanted(Context ctx, boolean on) {
        sOverlayWanted = on;
        KaraokeService svc = sInstance;
        if (on || svc != null) {
            if (!on && svc != null && !sMicWanted && !sProjectionRequested && !sMediaReplayRequested) {
                svc.syncOverlay();
                try { ctx.stopService(new Intent(ctx, KaraokeService.class)); } catch (Throwable ignored) {}
                return;
            }
            Intent i = new Intent(ctx, KaraokeService.class);
            i.setAction(ACTION_OVERLAY_SYNC);
            try {
                ctx.startForegroundService(i);
            } catch (Throwable t) {
                Log.w(TAG, "startForegroundService(overlay) failed: " + t.getMessage());
            }
        }
    }

    public static boolean isOverlayShowing() {
        KaraokeService svc = sInstance;
        return svc != null && svc.overlay != null && svc.overlay.isShowing();
    }

    /** Called by MainActivity whenever karaokeOn changes (app, notification, overlay, panic...). Main thread. */
    public static void syncKaraokeState(boolean on) {
        sKaraokeOn = on;
        KaraokeService svc = sInstance;
        if (svc != null) {
            svc.monitorOn = on;
            if (svc.overlay != null) svc.overlay.setKaraokeOn(on);
        }
    }

    private void syncOverlay() {
        if (sOverlayWanted) {
            if (overlay == null) {
                overlay = new FloatingKaraokeOverlay(this, new FloatingKaraokeOverlay.Callback() {
                    @Override public void onOverlayToggle() { onOverlayTapped(); }
                    @Override public void onOverlayLongPress() { bringAppToFront(null); }
                });
            }
            overlay.setKaraokeOn(sKaraokeOn);
            if (!overlay.show()) Log.w(TAG, "Overlay could not be shown (permission revoked?)");
        } else if (overlay != null) {
            overlay.hide();
        }
    }

    private void onOverlayTapped() {
        ActionListener l = actionListener;
        if (l != null) {
            l.onServiceToggleKaraoke();
        } else {
            // MainActivity is gone: relaunch it with an autorun that starts karaoke (it was off).
            sKaraokeOn = !sKaraokeOn;
            if (overlay != null) overlay.setKaraokeOn(sKaraokeOn);
            bringAppToFront(sKaraokeOn ? "karaoke_on" : "karaoke_off");
        }
    }

    private void bringAppToFront(String autorun) {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (autorun != null) i.putExtra(EXTRA_AUTORUN, autorun);
            startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot bring Karaoke Lab to front: " + t.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;
        if (intent != null) {
            if (intent.hasExtra(EXTRA_SUMMARY)) lastSummary = intent.getStringExtra(EXTRA_SUMMARY);
            if (intent.hasExtra(EXTRA_MONITOR_ON)) {
                monitorOn = intent.getBooleanExtra(EXTRA_MONITOR_ON, sKaraokeOn);
            } else if (!ACTION_TOGGLE_MUTE.equals(action) && !ACTION_PANIC.equals(action)) {
                // Keep monitorOn strictly synced with sKaraokeOn when started for projection/overlay while Karaoke is OFF.
                monitorOn = sKaraokeOn;
            }
        }

        if (ACTION_PANIC.equals(action)) {
            sMicWanted = false;
            sProjectionRequested = false;
            sProjectionForeground = false;
            sMediaReplayRequested = false;
            monitorOn = false;
            sKaraokeOn = false;
            NativeAudioEngine.nativePanicMute();
            ActionListener l = actionListener;
            if (l != null) {
                l.onServicePanic();
            } else {
                VocalRemoverSession vr = VocalRemoverSession.get(this);
                if (vr.isRunning()) vr.stop("notification Panic");
            }
        } else if (ACTION_TOGGLE_MUTE.equals(action)) {
            sMicWanted = true; // keep notification alive in muted state so "Unmute" stays reachable
            monitorOn = !sKaraokeOn;
            sKaraokeOn = monitorOn;
            // Unmuting must never leave a latched HowlGuard mute (from a panic/runaway) silencing the mic.
            if (monitorOn) NativeAudioEngine.nativeResetHowl();
            NativeAudioEngine.nativeSetKaraokeEnabled(monitorOn);
            ActionListener l = actionListener;
            if (l != null) l.onServiceToggleMute(monitorOn);
        } else if (ACTION_OVERLAY_OFF.equals(action)) {
            // Notification "Hide overlay" (overlay-only mode)
            FloatingKaraokeOverlay.setEnabled(this, false);
            sOverlayWanted = false;
            syncOverlay();
            ActionListener l = actionListener;
            if (l != null) l.onServiceOverlayChanged(false);
            if (!sMicWanted && !sProjectionRequested && !sMediaReplayRequested) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
            }
        } else if (ACTION_STOP.equals(action)) {
            // Notification "Stop": everything stops, overlay & vocal removal included for this session.
            sMicWanted = false;
            sProjectionRequested = false;
            sProjectionForeground = false;
            sMediaReplayRequested = false;
            sOverlayWanted = false;
            sKaraokeOn = false;
            monitorOn = false;
            FloatingKaraokeOverlay.setEnabled(this, false);
            syncOverlay();
            ActionListener l = actionListener;
            if (l != null) {
                l.onServiceOverlayChanged(false);
                l.onServiceStop();
            } else {
                VocalRemoverSession vr = VocalRemoverSession.get(this);
                if (vr.isRunning()) vr.stop("notification Stop");
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notif = buildNotification();
        final boolean nothingWanted = !sMicWanted && !sProjectionRequested && !sMediaReplayRequested && !sOverlayWanted;
        final boolean wantProjection = sProjectionRequested;
        final int projType = wantProjection ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0;
        final boolean mediaPlaybackOnly = !sMicWanted && !sProjectionRequested;
        boolean projOk = false;
        if (Build.VERSION.SDK_INT >= 30 && mediaPlaybackOnly) {
            // Overlay-only or root-capture media replay (no mic / no MediaProjection): mediaPlayback type only.
            try {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } catch (Throwable t) {
                Log.w(TAG, "startForeground(mediaPlayback) failed: " + t.getMessage());
            }
        } else if (Build.VERSION.SDK_INT >= 30) {
            try {
                startForeground(NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | projType);
                projOk = wantProjection;
            } catch (SecurityException se) {
                Log.w(TAG, "startForeground(mic|media" + (wantProjection ? "|projection" : "") + ") denied: " + se.getMessage());
                try {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | projType);
                    projOk = wantProjection;
                } catch (SecurityException se2) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                }
            }
        } else {
            // API 29: types come from the manifest (microphone|mediaPlayback|mediaProjection).
            startForeground(NOTIF_ID, notif);
            projOk = wantProjection;
        }
        sProjectionForeground = projOk && sProjectionRequested;
        if (nothingWanted) {
            // Stopped before startForegroundService() was delivered: satisfy startForeground() first, then stop cleanly.
            syncOverlay();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        syncOverlay();
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Karaoke Live Monitor", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Keeps low-latency mic monitoring alive behind YouTube / Spotify lyrics");
            nm.createNotificationChannel(ch);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);

        if (sOverlayWanted && !sMicWanted && !sProjectionRequested && !sMediaReplayRequested) {
            Notification.Builder ob = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .setContentTitle("Karaoke Lab · Quick toggle ready")
                .setContentText("Tap the floating \uD83C\uDFA4 pill to start karaoke over any app")
                .setContentIntent(openPi)
                .addAction(makeAction(ACTION_OVERLAY_OFF, "Hide overlay", 4));
            if (Build.VERSION.SDK_INT >= 31) ob.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            return ob.build();
        }

        String title;
        if (monitorOn && sMicWanted) {
            title = "Karaoke Mic LIVE";
        } else if (sMicWanted) {
            title = "Karaoke Mic MUTED";
        } else if (sProjectionRequested) {
            title = "Karaoke Music Capture";
        } else if (sMediaReplayRequested) {
            title = "Karaoke Vocal Removal";
        } else {
            title = "Karaoke Lab";
        }

        String text = lastSummary;
        if (sProjectionRequested) text = lastSummary + " · Music capture ON";
        else if (sMediaReplayRequested) text = lastSummary + " · Vocal Removal ON";

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi);
        if (sMicWanted) {
            b.addAction(makeAction(ACTION_TOGGLE_MUTE, monitorOn ? "Mute" : "Unmute", 1));
        }
        b.addAction(makeAction(ACTION_PANIC, "PANIC", 2))
         .addAction(makeAction(ACTION_STOP, "Stop", 3));
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    private Notification.Action makeAction(String action, String label, int reqCode) {
        Intent i = new Intent(this, KaraokeService.class);
        i.setAction(action);
        PendingIntent pi = PendingIntent.getService(this, reqCode, i, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, label, pi).build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        sMicWanted = false;
        sProjectionRequested = false;
        sProjectionForeground = false;
        sMediaReplayRequested = false;
        sKaraokeOn = false;
        monitorOn = false;
        ActionListener l = actionListener;
        if (l != null) {
            l.onServiceTaskRemoved();
        }
        VocalRemoverSession vr = VocalRemoverSession.get(this);
        if (vr.isRunning() || VocalRemoverSession.hasPendingMuteRestore(this)) {
            vr.stopAndAwaitRestore("task removed", 350);
        }
        if (sOverlayWanted) {
            // Keep the floating quick toggle alive (overlay-only foreground notification).
            if (overlay != null) overlay.setKaraokeOn(false);
            try {
                if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                else startForeground(NOTIF_ID, buildNotification());
            } catch (Throwable t) {
                Log.w(TAG, "overlay-only startForeground failed: " + t.getMessage());
            }
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        sProjectionForeground = false;
        if (overlay != null) overlay.hide();
        overlay = null;
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
