package com.dudu.karaokelab.ui;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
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
    private static final int DRAG_SLOP_DP = 24;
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
    private boolean pressed = false;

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
        pressed = false;
        dragging = false;
        longPressed = false;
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
        int fill = karaokeOn ? (pressed ? 0xFF4BE070 : UiKit.GREEN) : (pressed ? 0xFF283546 : 0xEE1B2430);
        int stroke = pressed ? 0xFFFFFFFF : (karaokeOn ? 0xFF1E9E40 : UiKit.CYAN);
        android.graphics.drawable.GradientDrawable bg = UiKit.roundedBg(ctx, fill, 0, H_DP / 2);
        bg.setStroke(UiKit.dp(ctx, pressed ? 3 : 2), stroke);
        pill.setBackground(bg);
        pill.setScaleX(pressed ? 0.94f : 1f);
        pill.setScaleY(pressed ? 0.94f : 1f);
        pill.setAlpha(pressed ? 0.90f : 1f);
    }

    private void setPressedState(boolean p) {
        if (pressed == p) return;
        pressed = p;
        applyStyle();
    }

    // ---------------- touch: tap / drag / long-press ----------------

    private boolean onTouch(View v, MotionEvent e) {
        // 24 dp drag threshold so bumpy-road finger jitter never swallows taps.
        float slopPx = UiKit.dp(ctx, DRAG_SLOP_DP);
        float slopSq = slopPx * slopPx;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                downX = lp.x;
                downY = lp.y;
                dragging = false;
                longPressed = false;
                setPressedState(true);
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (!dragging && (dx * dx + dy * dy > slopSq)) {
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
                setPressedState(false);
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
                setPressedState(false);
                dragging = false;
                return true;
            default:
                return false;
        }
    }

    private Rect safeDragBounds() {
        int pad = UiKit.dp(ctx, 8);
        int w, h;
        int insL = pad, insT = Math.max(pad, UiKit.dp(ctx, 32)), insR = pad, insB = pad;
        if (Build.VERSION.SDK_INT >= 30 && wm != null) {
            try {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                Rect b = metrics.getBounds();
                w = b.width();
                h = b.height();
                Insets sys = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                insL = Math.max(pad, sys.left + pad);
                insT = Math.max(UiKit.dp(ctx, 32), sys.top + pad);
                insR = Math.max(pad, sys.right + pad);
                insB = Math.max(pad, sys.bottom + pad);
                return new Rect(insL, insT, Math.max(insL, w - UiKit.dp(ctx, W_DP) - insR),
                    Math.max(insT, h - UiKit.dp(ctx, H_DP) - insB));
            } catch (Throwable ignored) {}
        }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        w = dm.widthPixels;
        h = dm.heightPixels;
        int resId = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            try { insT = Math.max(insT, ctx.getResources().getDimensionPixelSize(resId) + pad); } catch (Throwable ignored) {}
        }
        return new Rect(insL, insT, Math.max(insL, w - UiKit.dp(ctx, W_DP) - insR),
            Math.max(insT, h - UiKit.dp(ctx, H_DP) - insB));
    }

    private int clampX(int x) {
        Rect r = safeDragBounds();
        return Math.max(r.left, Math.min(r.right, x));
    }

    private int clampY(int y) {
        Rect r = safeDragBounds();
        return Math.max(r.top, Math.min(r.bottom, y));
    }
}
