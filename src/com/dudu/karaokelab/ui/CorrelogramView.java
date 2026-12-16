package com.dudu.karaokelab.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Renders full 0..1000 ms deconvolved impulse envelope (dB) plus a zoomed +-15 ms inset
 * around First Arrival (green FA marker) vs Global Max (white MAX marker).
 */
public class CorrelogramView extends View {
    private float[] envDb = new float[0];
    private float[] zoomDb = new float[0];
    private double zoomStartMs = 0;
    private double faMs = -1;
    private double maxMs = -1;
    private double pnrDb = 0;
    private double conf = 0;
    private String reason = "Run a latency test to inspect the car cabin impulse response";
    private String secondaryText = "";

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoomCurvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint faPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF box = new RectF();

    public CorrelogramView(Context ctx) {
        super(ctx);
        bgPaint.setColor(0xFF10161E);
        gridPaint.setColor(0xFF233040);
        gridPaint.setStrokeWidth(1.5f);

        curvePaint.setColor(0xFF00C2FF);
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeWidth(dp(1.8f));

        zoomCurvePaint.setColor(0xFF56D8FF);
        zoomCurvePaint.setStyle(Paint.Style.STROKE);
        zoomCurvePaint.setStrokeWidth(dp(2.2f));

        faPaint.setColor(0xFF30D158);
        faPaint.setStrokeWidth(dp(2.2f));

        maxPaint.setColor(0xFFFFFFFF);
        maxPaint.setStrokeWidth(dp(1.5f));

        textPaint.setColor(0xFFE6EDF3);
        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextSize(dp(12));
    }

    public void setTrialJson(JSONObject j) {
        if (j == null) return;
        faMs = j.optDouble("first_arrival_ms", -1);
        maxMs = j.optDouble("max_peak_ms", -1);
        pnrDb = j.optDouble("pnr_db", 0);
        conf = j.optDouble("conf", 0);
        reason = j.optString("reason", "OK");
        zoomStartMs = j.optDouble("zoom_start_ms", Math.max(0, faMs - 15));

        JSONArray arr = j.optJSONArray("envelope_db");
        if (arr != null) {
            envDb = new float[arr.length()];
            for (int i = 0; i < arr.length(); i++) envDb[i] = (float) arr.optDouble(i, -60);
        } else {
            envDb = new float[0];
        }
        JSONArray zarr = j.optJSONArray("zoom_env_db");
        if (zarr != null) {
            zoomDb = new float[zarr.length()];
            for (int i = 0; i < zarr.length(); i++) zoomDb[i] = (float) zarr.optDouble(i, -60);
        } else {
            zoomDb = new float[0];
        }

        StringBuilder sec = new StringBuilder();
        JSONArray sarr = j.optJSONArray("secondary");
        if (sarr != null && sarr.length() > 0) {
            sec.append("Reflections: ");
            for (int i = 0; i < Math.min(4, sarr.length()); i++) {
                JSONArray pair = sarr.optJSONArray(i);
                if (pair != null && pair.length() >= 2) {
                    if (i > 0) sec.append("  ");
                    sec.append(String.format("%+.1fms(%.0fdB)", pair.optDouble(0), pair.optDouble(1)));
                }
            }
        }
        secondaryText = sec.toString();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        box.set(0, 0, w, h);
        c.drawRoundRect(box, dp(8), dp(8), bgPaint);

        if (envDb.length < 4) {
            textPaint.setColor(0xFF8B98A5);
            textPaint.setTextSize(dp(14));
            c.drawText(reason, dp(16), h * 0.5f, textPaint);
            return;
        }

        float pad = dp(10);
        float topH = (h - pad * 3 - dp(20)) * 0.52f;
        float botY = pad * 2 + topH + dp(18);
        float botH = h - botY - pad;

        // Top plot: full 0..len ms envelope
        drawPlot(c, envDb, 0, envDb.length, pad, pad + dp(14), w - pad * 2, topH - dp(14),
                 faMs, maxMs, String.format("FULL CORREL. (0-%dms)  FA=%.2fms  MAX=%.2fms  PNR=%.1fdB  conf=%.2f [%s]",
                 envDb.length, faMs, maxMs, pnrDb, conf, reason), curvePaint);

        // Bottom plot: zoomed +-15 ms around First Arrival
        if (zoomDb.length >= 4) {
            double zoomSpanMs = zoomDb.length * 0.1;
            drawPlot(c, zoomDb, zoomStartMs, zoomStartMs + zoomSpanMs, pad, botY, w - pad * 2, botH,
                     faMs, maxMs, "ZOOM +-15ms (green=FA, white=MAX)  " + secondaryText, zoomCurvePaint);
        }
    }

    private void drawPlot(Canvas c, float[] data, double startMs, double endMs,
                          float x, float y, float w, float h,
                          double fa, double mx, String title, Paint stroke) {
        textPaint.setTextSize(dp(11));
        textPaint.setColor(0xFF8B98A5);
        c.drawText(title, x, y - dp(3), textPaint);

        // Grid (-20, -40, -60 dB)
        for (int db = 0; db >= -60; db -= 20) {
            float gy = y + h * (float) (-db / 60.0);
            c.drawLine(x, gy, x + w, gy, gridPaint);
        }

        path.reset();
        int n = data.length;
        for (int i = 0; i < n; i++) {
            float px = x + w * (float) i / Math.max(1, n - 1);
            float db = Math.max(-60f, Math.min(0f, data[i]));
            float py = y + h * (-db / 60f);
            if (i == 0) path.moveTo(px, py);
            else path.lineTo(px, py);
        }
        c.drawPath(path, stroke);

        double span = Math.max(1e-3, endMs - startMs);
        if (mx >= startMs && mx <= endMs) {
            float mxX = x + w * (float) ((mx - startMs) / span);
            c.drawLine(mxX, y, mxX, y + h, maxPaint);
        }
        if (fa >= startMs && fa <= endMs) {
            float faX = x + w * (float) ((fa - startMs) / span);
            c.drawLine(faX, y, faX, y + h, faPaint);
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
