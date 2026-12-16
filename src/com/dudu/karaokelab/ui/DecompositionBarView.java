package com.dudu.karaokelab.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Stacked horizontal bar decomposing Measured Round-Trip Latency into:
 * Output (HAL reported) | Air | Input (HAL reported) | UNACCOUNTED (DSP/MCU/Hidden HAL).
 */
public class DecompositionBarView extends View {
    private double rtMs = 0;
    private double lOutMs = 0;
    private double lInMs = 0;
    private double airMs = 2.9;
    private double uMs = 0;
    private boolean tsValid = false;
    private String verdict = "Run a test to decompose software vs hardware/DSP latency";

    private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSeg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    public DecompositionBarView(Context ctx) {
        super(ctx);
        pBg.setColor(0xFF10161E);
        pTxt.setTypeface(Typeface.MONOSPACE);
        pTxt.setColor(0xFFE6EDF3);
    }

    public void setDecomposition(double rtMs, double lOutMs, double lInMs, double airMs,
                                 double uMs, boolean tsValid, String verdict) {
        this.rtMs = Math.max(0, rtMs);
        this.lOutMs = Math.max(0, lOutMs);
        this.lInMs = Math.max(0, lInMs);
        this.airMs = Math.max(0, airMs);
        this.uMs = Math.max(0, uMs);
        this.tsValid = tsValid;
        this.verdict = verdict != null ? verdict : "";
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        r.set(0, 0, w, h);
        c.drawRoundRect(r, dp(8), dp(8), pBg);

        float pad = dp(12);
        pTxt.setTextSize(dp(13));
        if (rtMs <= 0.1) {
            pTxt.setColor(0xFF8B98A5);
            c.drawText(verdict, pad, h * 0.55f, pTxt);
            return;
        }

        double total = Math.max(rtMs, lOutMs + lInMs + airMs + uMs);
        pTxt.setColor(0xFFE6EDF3);
        c.drawText(String.format("TOTAL RT: %.1f ms   (%s timestamps)", rtMs, tsValid ? "HAL" : "est"),
            pad, pad + dp(12), pTxt);

        float barY = pad + dp(20);
        float barH = dp(26);
        float barW = w - pad * 2;
        float curX = pad;

        curX = drawSeg(c, curX, barY, barW * (float) (lOutMs / total), barH, 0xFF00C2FF, "OUT");
        curX = drawSeg(c, curX, barY, barW * (float) (lInMs / total), barH, 0xFF30D158, "IN");
        curX = drawSeg(c, curX, barY, barW * (float) (airMs / total), barH, 0xFF8B98A5, "");
        int uColor = uMs >= 40.0 ? 0xFFFF453A : (uMs >= 15.0 ? 0xFFFFB020 : 0xFF5865F2);
        drawSeg(c, curX, barY, Math.max(0f, (pad + barW) - curX), barH, uColor, "HW/U");

        pTxt.setTextSize(dp(11.5f));
        pTxt.setColor(0xFFB8C4D0);
        c.drawText(String.format("Out: %.1fms  |  In: %.1fms  |  Air: %.1fms  |  Unaccounted (DSP/HAL): %.1fms",
            lOutMs, lInMs, airMs, uMs), pad, barY + barH + dp(16), pTxt);

        pTxt.setTextSize(dp(12.5f));
        pTxt.setColor(uMs >= 40.0 ? 0xFFFF453A : (rtMs < 25.0 ? 0xFF30D158 : 0xFFFFB020));
        c.drawText("VERDICT: " + verdict, pad, barY + barH + dp(34), pTxt);
    }

    private float drawSeg(Canvas c, float x, float y, float segW, float h, int color, String lbl) {
        if (segW < 1f) return x;
        pSeg.setColor(color);
        c.drawRect(x, y, x + segW, y + h, pSeg);
        if (segW > dp(34) && !lbl.isEmpty()) {
            pTxt.setColor(0xFF0B0F14);
            pTxt.setTextSize(dp(11));
            c.drawText(lbl, x + dp(4), y + h * 0.68f, pTxt);
        }
        return x + segW;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
