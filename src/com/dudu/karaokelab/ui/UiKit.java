package com.dudu.karaokelab.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

public class UiKit {
    public static final int BG = 0xFF0B0F14;
    public static final int PANEL = 0xFF151B23;
    public static final int PANEL_ALT = 0xFF1B2430;
    public static final int BORDER = 0xFF283445;
    public static final int TEXT = 0xFFE6EDF3;
    public static final int SUBTEXT = 0xFF8B98A5;
    public static final int CYAN = 0xFF00C2FF;
    public static final int GREEN = 0xFF30D158;
    public static final int AMBER = 0xFFFFB020;
    public static final int RED = 0xFFFF453A;

    public static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static GradientDrawable roundedBg(Context ctx, int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) gd.setStroke(dp(ctx, 1), strokeColor);
        return gd;
    }

    public static LinearLayout card(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(roundedBg(ctx, PANEL, BORDER, 10));
        int p = dp(ctx, 12);
        ll.setPadding(p, p, p, p);
        return ll;
    }

    public static TextView label(Context ctx, String text, int sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    public static TextView mono(Context ctx, String text, int sp, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.MONOSPACE);
        return tv;
    }

    public static Button pillButton(Context ctx, String text, int bgColor, int textColor) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(textColor);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedBg(ctx, bgColor, 0, 10));
        b.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        b.setMinHeight(dp(ctx, 48));
        b.setMinimumHeight(dp(ctx, 48));
        return b;
    }

    public interface OnIntSelected {
        void onSelected(int value);
    }

    /**
     * Car-friendly segmented selector row with big touchable pills.
     */
    public static LinearLayout segmentedRow(Context ctx, String title, String[] labels, int[] values,
                                            int initialValue, OnIntSelected cb) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wlp.bottomMargin = dp(ctx, 8);
        wrap.setLayoutParams(wlp);

        TextView hdr = label(ctx, title, 13, SUBTEXT, true);
        hdr.setPadding(0, 0, 0, dp(ctx, 4));
        wrap.addView(hdr);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final Button[] btns = new Button[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            Button b = new Button(ctx);
            b.setText(labels[i]);
            b.setAllCaps(false);
            b.setTextSize(13);
            b.setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6));
            b.setMinHeight(dp(ctx, 48));
            b.setMinimumHeight(dp(ctx, 48));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(ctx, 48), 1f);
            if (i > 0) blp.leftMargin = dp(ctx, 5);
            b.setLayoutParams(blp);
            btns[i] = b;
            row.addView(b);

            b.setOnClickListener(v -> {
                styleSegmented(ctx, btns, values, values[idx]);
                if (cb != null) cb.onSelected(values[idx]);
            });
        }
        styleSegmented(ctx, btns, values, initialValue);
        wrap.addView(row);
        wrap.setTag(new Object[] { btns, values });
        return wrap;
    }

    public static void updateSegmented(Context ctx, LinearLayout segWrap, int value) {
        Object tag = segWrap.getTag();
        if (tag instanceof Object[]) {
            Object[] arr = (Object[]) tag;
            styleSegmented(ctx, (Button[]) arr[0], (int[]) arr[1], value);
        }
    }

    private static void styleSegmented(Context ctx, Button[] btns, int[] values, int selected) {
        for (int i = 0; i < btns.length; i++) {
            boolean active = (values[i] == selected);
            btns[i].setBackground(roundedBg(ctx, active ? CYAN : PANEL_ALT, active ? CYAN : BORDER, 8));
            btns[i].setTextColor(active ? BG : TEXT);
            btns[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    public interface OnFloatChanged {
        void onChanged(float value);
    }

    /**
     * Car-friendly slider row with - / + step buttons and live monospace value.
     */
    public static LinearLayout sliderRow(Context ctx, String title, float min, float max, float step,
                                         float initial, String unit, OnFloatChanged cb) {
        return sliderRow(ctx, title, min, max, step, initial, unit, cb, null);
    }

    /**
     * Car-friendly slider row with optional {@code onRelease} callback fired on finger lift
     * (SeekBar.onStopTrackingTouch) or discrete - / + step button press.
     */
    public static LinearLayout sliderRow(Context ctx, String title, float min, float max, float step,
                                         float initial, String unit, OnFloatChanged cb,
                                         OnFloatChanged onRelease) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wlp.bottomMargin = dp(ctx, 6);
        wrap.setLayoutParams(wlp);

        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        TextView lbl = label(ctx, title, 14, TEXT, true);
        lbl.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView valTv = mono(ctx, formatVal(initial, step, unit), 14, CYAN);
        top.addView(lbl);
        top.addView(valTv);
        wrap.addView(top);

        LinearLayout ctl = new LinearLayout(ctx);
        ctl.setOrientation(LinearLayout.HORIZONTAL);
        ctl.setGravity(Gravity.CENTER_VERTICAL);

        int steps = Math.max(1, Math.round((max - min) / step));
        SeekBar sb = new SeekBar(ctx);
        sb.setMax(steps);
        sb.setProgress(Math.max(0, Math.min(steps, Math.round((initial - min) / step))));
        int vPad = dp(ctx, 8);
        sb.setPadding(sb.getPaddingLeft(), vPad, sb.getPaddingRight(), vPad);

        Button minus = smallStepBtn(ctx, "−");
        Button plus = smallStepBtn(ctx, "+");

        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        sblp.leftMargin = dp(ctx, 6);
        sblp.rightMargin = dp(ctx, 6);
        sb.setLayoutParams(sblp);

        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float v = min + progress * step;
                valTv.setText(formatVal(v, step, unit));
                if (cb != null) cb.onChanged(v);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (onRelease != null) onRelease.onChanged(min + seekBar.getProgress() * step);
            }
        });

        minus.setOnClickListener(v -> {
            int next = Math.max(0, sb.getProgress() - 1);
            sb.setProgress(next);
            if (onRelease != null) onRelease.onChanged(min + next * step);
        });
        plus.setOnClickListener(v -> {
            int next = Math.min(steps, sb.getProgress() + 1);
            sb.setProgress(next);
            if (onRelease != null) onRelease.onChanged(min + next * step);
        });

        ctl.addView(minus);
        ctl.addView(sb);
        ctl.addView(plus);
        wrap.addView(ctl);
        wrap.setTag(sb);
        return wrap;
    }

    private static Button smallStepBtn(Context ctx, String t) {
        Button b = new Button(ctx);
        b.setText(t);
        b.setTextSize(20);
        b.setTextColor(TEXT);
        b.setBackground(roundedBg(ctx, PANEL_ALT, BORDER, 8));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, 52), dp(ctx, 48)));
        b.setPadding(0, 0, 0, 0);
        return b;
    }

    private static String formatVal(float v, float step, String unit) {
        if (step >= 1f) return String.format("%.0f %s", v, unit).trim();
        return String.format("%.2f %s", v, unit).trim();
    }
}
