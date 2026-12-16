package com.dudu.karaokelab.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

public class VuMeterView extends View {
    private float inDb = -80f;
    private float outDb = -80f;
    private float inPeakHold = -80f;
    private float outPeakHold = -80f;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public VuMeterView(Context ctx) {
        super(ctx);
        bgPaint.setColor(0xFF1E2733);
        peakPaint.setColor(0xFFFFFFFF);
        textPaint.setColor(0xFFE6EDF3);
        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextSize(dp(14));
    }

    public void setLevels(float inLinear, float outLinear) {
        float iDb = (float) (20.0 * Math.log10(Math.max(inLinear, 1e-4f)));
        float oDb = (float) (20.0 * Math.log10(Math.max(outLinear, 1e-4f)));
        inDb = Math.max(-72f, Math.min(0f, iDb));
        outDb = Math.max(-72f, Math.min(0f, oDb));
        inPeakHold = Math.max(inDb, inPeakHold - 0.6f);
        outPeakHold = Math.max(outDb, outPeakHold - 0.6f);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        float pad = dp(6);
        float rowH = (h - pad * 3) / 2f;
        drawBar(c, "IN ", inDb, inPeakHold, pad, pad, w - pad * 2, rowH);
        drawBar(c, "OUT", outDb, outPeakHold, pad, pad * 2 + rowH, w - pad * 2, rowH);
    }

    private void drawBar(Canvas c, String label, float db, float hold, float x, float y, float w, float h) {
        float labelW = dp(42);
        float valW = dp(76);
        float barX = x + labelW;
        float barW = Math.max(20f, w - labelW - valW);

        textPaint.setColor(0xFF8B98A5);
        c.drawText(label, x, y + h * 0.72f, textPaint);

        rect.set(barX, y + dp(2), barX + barW, y + h - dp(2));
        c.drawRoundRect(rect, dp(5), dp(5), bgPaint);

        float frac = (db + 72f) / 72f;
        if (frac > 0.01f) {
            if (db > -3f) barPaint.setColor(0xFFFF453A);
            else if (db > -12f) barPaint.setColor(0xFFFFB020);
            else barPaint.setColor(0xFF30D158);
            rect.set(barX, y + dp(2), barX + barW * frac, y + h - dp(2));
            c.drawRoundRect(rect, dp(5), dp(5), barPaint);
        }

        float holdFrac = (hold + 72f) / 72f;
        if (holdFrac > 0.02f) {
            float px = barX + barW * holdFrac;
            c.drawRect(px - dp(1.5f), y + dp(2), px + dp(1.5f), y + h - dp(2), peakPaint);
        }

        textPaint.setColor(db > -3f ? 0xFFFF453A : 0xFFE6EDF3);
        c.drawText(String.format("%5.1fdB", db), barX + barW + dp(8), y + h * 0.72f, textPaint);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
