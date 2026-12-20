package com.dudu.karaokelab.ui;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Draggable floating "🎤 ON / 🎤 OFF" pill drawn over Spotify / YouTube / Maps (TYPE_APPLICATION_OVERLAY).
 *
 *  - Single tap  -> {@link Callback#onOverlayToggle()} (Karaoke Mode ON/OFF)
 *  - Drag        -> moves the pill; the (x, y) position is remembered in SharedPreferences
 *  - Long-press  -> {@link Callback#onOverlayLongPress()} (bring Karaoke Lab to the front)
 *
 * Must be used from the main thread. Owned by KaraokeService so it survives while MainActivity is
 * backgrounded behind other apps.
 */
public class FloatingKaraokeOverlay {
    private static final String TAG = "KaraokeOverlay";

    public static final String PREFS = "dudu_floating_overlay";
    public static final String KEY_ENABLED = "floating_overlay_enabled";
    private static final String KEY_X = "overlay_x";
    private static final String KEY_Y = "overlay_y";

    private static final int W_DP = 130;
    private static final int H_DP = 52;
    private static final long LONG_PRESS_MS = 650;

    public interface Callback {
        void onOverlayToggle();
        void onOverlayLongPress();
    }

    private final Context ctx;
    private final WindowManager wm;
    private final SharedPreferences prefs;
    private final Callback callback;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView pill;
    private WindowManager.LayoutParams lp;
    private boolean karaokeOn = false;

    // touch tracking
    private float downRawX, downRawY;
    private int downX, downY;
    private boolean dragging = false;
    private boolean longPressed = false;
    private final Runnable longPressRunnable = new Runnable() {
        @Override public void run() {
            if (dragging || pill == null) return;
            longPressed = true;
            try { pill.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) {}
            if (callback != null) callback.onOverlayLongPress();
        }
    };

    public FloatingKaraokeOverlay(Context context, Callback callback) {
        this.ctx = context.getApplicationContext();
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.callback = callback;
    }

    // ---------------- static helpers (preference + permission) ----------------

    public static boolean isEnabled(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context c, boolean on) {
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply();
    }

    public static boolean canDraw(Context c) {
        try {
            return Settings.canDrawOverlays(c);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Opens "Display over other apps" for this package with a clear toast. */
    public static void requestPermission(Context c) {
        Toast.makeText(c, "Allow \"Display over other apps\" for Karaoke Lab, then tap FLOAT OVERLAY again",
            Toast.LENGTH_LONG).show();
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot open overlay permission screen: " + t.getMessage());
            Toast.makeText(c, "Open Settings → Apps → Karaoke Lab → Display over other apps", Toast.LENGTH_LONG).show();
        }
    }

    // ---------------- lifecycle ----------------

    public boolean isShowing() { return pill != null; }

    /** Adds the pill if permitted. Returns true if it is showing. */
    public boolean show() {
        if (pill != null) return true;
        if (wm == null || !canDraw(ctx)) return false;

        pill = new TextView(ctx);
        pill.setGravity(Gravity.CENTER);
        pill.setTextSize(18);
        pill.setTypeface(Typeface.DEFAULT_BOLD);
        pill.setSingleLine(true);
        pill.setContentDescription("Karaoke quick toggle");
        applyStyle();

        lp = new WindowManager.LayoutParams(
            UiKit.dp(ctx, W_DP), UiKit.dp(ctx, H_DP),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int defX = Math.max(0, dm.widthPixels - UiKit.dp(ctx, W_DP) - UiKit.dp(ctx, 24));
        int defY = UiKit.dp(ctx, 96);
        lp.x = clampX(prefs.getInt(KEY_X, defX));
        lp.y = clampY(prefs.getInt(KEY_Y, defY));

        pill.setOnTouchListener(this::onTouch);
        try {
            wm.addView(pill, lp);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "addView failed: " + t.getMessage());
            pill = null;
            return false;
        }
    }

    public void hide() {
        handler.removeCallbacks(longPressRunnable);
        if (pill == null) return;
        try { wm.removeViewImmediate(pill); } catch (Throwable ignored) {}
        pill = null;
    }

    public void setKaraokeOn(boolean on) {
        karaokeOn = on;
        applyStyle();
    }

    private void applyStyle() {
        if (pill == null) return;
        pill.setText(karaokeOn ? "🎤 ON" : "🎤 OFF");
        pill.setTextColor(karaokeOn ? UiKit.BG : UiKit.TEXT);
        android.graphics.drawable.GradientDrawable bg = UiKit.roundedBg(ctx,
            karaokeOn ? UiKit.GREEN : 0xEE1B2430, 0, H_DP / 2);
        bg.setStroke(UiKit.dp(ctx, 2), karaokeOn ? 0xFF1E9E40 : UiKit.CYAN);
        pill.setBackground(bg);
    }

    // ---------------- touch: tap / drag / long-press ----------------

    private boolean onTouch(View v, MotionEvent e) {
        int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                downX = lp.x;
                downY = lp.y;
                dragging = false;
                longPressed = false;
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (!dragging && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                    dragging = true;
                    handler.removeCallbacks(longPressRunnable);
                }
                if (dragging && !longPressed) {
                    lp.x = clampX(downX + Math.round(dx));
                    lp.y = clampY(downY + Math.round(dy));
                    try { wm.updateViewLayout(pill, lp); } catch (Throwable ignored) {}
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(longPressRunnable);
                if (dragging) {
                    prefs.edit().putInt(KEY_X, lp.x).putInt(KEY_Y, lp.y).apply();
                } else if (!longPressed) {
                    v.performClick();
                    if (callback != null) callback.onOverlayToggle();
                }
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(longPressRunnable);
                dragging = false;
                return true;
            default:
                return false;
        }
    }

    private int clampX(int x) {
        int max = ctx.getResources().getDisplayMetrics().widthPixels - UiKit.dp(ctx, W_DP);
        return Math.max(0, Math.min(Math.max(0, max), x));
    }

    private int clampY(int y) {
        int max = ctx.getResources().getDisplayMetrics().heightPixels - UiKit.dp(ctx, H_DP);
        return Math.max(0, Math.min(Math.max(0, max), y));
    }
}
