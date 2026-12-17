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
import com.dudu.karaokelab.audio.NativeAudioEngine;

/**
 * Foreground service (microphone | mediaPlayback) so Android 13 never silences
 * mic monitoring when you switch to YouTube Karaoke / Spotify / KaraFun full-screen or split-screen!
 */
public class KaraokeService extends Service {
    private static final String CHANNEL_ID = "karaoke_live";
    private static final int NOTIF_ID = 42;

    public static final String ACTION_START = "com.dudu.karaokelab.SVC_START";
    public static final String ACTION_STOP = "com.dudu.karaokelab.SVC_STOP";
    public static final String ACTION_PANIC = "com.dudu.karaokelab.SVC_PANIC";
    public static final String ACTION_TOGGLE_MUTE = "com.dudu.karaokelab.SVC_TOGGLE_MUTE";
    public static final String EXTRA_SUMMARY = "summary";
    public static final String EXTRA_MONITOR_ON = "monitor_on";

    public interface ActionListener {
        void onServicePanic();
        void onServiceToggleMute();
        void onServiceStop();
    }

    private static volatile ActionListener actionListener;
    private String lastSummary = "Low-Latency Mic Monitor";
    private boolean monitorOn = true;

    public static void setActionListener(ActionListener l) {
        actionListener = l;
    }

    public static void startOrUpdate(Context ctx, String summary, boolean monitorOn) {
        Intent i = new Intent(ctx, KaraokeService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_SUMMARY, summary);
        i.putExtra(EXTRA_MONITOR_ON, monitorOn);
        try {
            ctx.startForegroundService(i);
        } catch (Throwable ignored) {}
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, KaraokeService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;
        if (intent != null) {
            if (intent.hasExtra(EXTRA_SUMMARY)) lastSummary = intent.getStringExtra(EXTRA_SUMMARY);
            if (intent.hasExtra(EXTRA_MONITOR_ON)) monitorOn = intent.getBooleanExtra(EXTRA_MONITOR_ON, monitorOn);
        }

        if (ACTION_PANIC.equals(action)) {
            monitorOn = false;
            NativeAudioEngine.nativePanicMute();
            ActionListener l = actionListener;
            if (l != null) l.onServicePanic();
        } else if (ACTION_TOGGLE_MUTE.equals(action)) {
            monitorOn = !monitorOn;
            NativeAudioEngine.nativeSetKaraokeEnabled(monitorOn);
            ActionListener l = actionListener;
            if (l != null) l.onServiceToggleMute();
        } else if (ACTION_STOP.equals(action)) {
            ActionListener l = actionListener;
            if (l != null) l.onServiceStop();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notif = buildNotification();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startForeground(NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } catch (SecurityException se) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            }
        } else {
            startForeground(NOTIF_ID, notif);
        }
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

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentTitle(monitorOn ? "Karaoke Mic LIVE" : "Karaoke Mic MUTED")
            .setContentText(lastSummary)
            .setContentIntent(openPi)
            .addAction(makeAction(ACTION_TOGGLE_MUTE, monitorOn ? "Mute" : "Unmute", 1))
            .addAction(makeAction(ACTION_PANIC, "PANIC", 2))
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
        ActionListener l = actionListener;
        if (l != null) l.onServiceStop();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
