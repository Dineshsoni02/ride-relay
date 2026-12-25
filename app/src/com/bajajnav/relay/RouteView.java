package com.bajajnav.relay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * The ride's route as a plain line, drawn from the recorded GPS points.
 *
 * There is no map tile here on purpose: a tile layer would need a Maps SDK key,
 * and Ride Relay does not carry one. This is enough to recognise which way the
 * ride went. Drawn on a dark panel with a faint grid, a soft glow under the
 * line, a hollow start marker and a solid finish marker.
 */
final class RouteView extends View {
    private final List<float[]> points = new ArrayList<>();
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint start = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint end = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint endCore = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();

    RouteView(Context c) {
        this(c, null);
    }

    RouteView(Context c, AttributeSet attrs) {
        super(c, attrs);
        bg.setColor(0xFF0A121B);
        grid.setColor(Ui.alpha(Ui.STROKE, 0x90));
        grid.setStrokeWidth(Math.max(1f, dp(0.75f)));
        for (Paint p : new Paint[]{glow, line}) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }
        glow.setStrokeWidth(dp(8f));
        glow.setColor(Ui.alpha(Ui.ACCENT, 0x38));
        line.setStrokeWidth(dp(3f));
        line.setColor(Ui.ACCENT);
        start.setStyle(Paint.Style.STROKE);
        start.setStrokeWidth(dp(2.5f));
        start.setColor(Ui.OK);
        end.setStyle(Paint.Style.FILL);
        end.setColor(Ui.ACCENT);
        endCore.setStyle(Paint.Style.FILL);
        endCore.setColor(0xFF0A121B);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** Parses "lat,lng;lat,lng". Bad pairs are skipped, never fatal. */
    void setPoints(String raw) {
        points.clear();
        if (raw != null && !raw.isEmpty()) {
            for (String pair : raw.split(";")) {
                int comma = pair.indexOf(',');
                if (comma <= 0) {
                    continue;
                }
                try {
                    float lat = Float.parseFloat(pair.substring(0, comma));
                    float lng = Float.parseFloat(pair.substring(comma + 1));
                    points.add(new float[]{lat, lng});
                } catch (NumberFormatException ignored) {
                }
            }
        }
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float r = dp(14);
        rect.set(0, 0, getWidth(), getHeight());
        canvas.drawRoundRect(rect, r, r, bg);
        float step = dp(24);
        for (float gxp = step; gxp < getWidth(); gxp += step) {
            canvas.drawLine(gxp, dp(4), gxp, getHeight() - dp(4), grid);
        }
        for (float gyp = step; gyp < getHeight(); gyp += step) {
            canvas.drawLine(dp(4), gyp, getWidth() - dp(4), gyp, grid);
        }
        if (points.isEmpty()) {
            return;
        }
        float pad = dp(16);
        float w = Math.max(1, getWidth() - pad * 2);
        float h = Math.max(1, getHeight() - pad * 2);

        float minLat = Float.MAX_VALUE, maxLat = -Float.MAX_VALUE;
        float minLng = Float.MAX_VALUE, maxLng = -Float.MAX_VALUE;
        for (float[] p : points) {
            minLat = Math.min(minLat, p[0]);
            maxLat = Math.max(maxLat, p[0]);
            minLng = Math.min(minLng, p[1]);
            maxLng = Math.max(maxLng, p[1]);
        }
        float latSpan = maxLat - minLat;
        float lngSpan = maxLng - minLng;
        if (latSpan <= 0 && lngSpan <= 0) {
            canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, dp(5), end);
            return;
        }
        // Keep the shape honest: one scale for both axes (longitude shrinks with
        // latitude, which matters little at city scale but keeps the trace from
        // stretching).
        float scale = Math.min(lngSpan > 0 ? w / lngSpan : Float.MAX_VALUE,
                latSpan > 0 ? h / latSpan : Float.MAX_VALUE);
        if (scale == Float.MAX_VALUE) {
            scale = Math.min(w, h);
        }
        float drawW = lngSpan * scale;
        float drawH = latSpan * scale;
        float ox = pad + (w - drawW) / 2f;
        float oy = pad + (h - drawH) / 2f;

        path.reset();
        for (int i = 0; i < points.size(); i++) {
            float[] p = points.get(i);
            float x = ox + (p[1] - minLng) * scale;
            float y = oy + (maxLat - p[0]) * scale;
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        canvas.drawPath(path, glow);
        canvas.drawPath(path, line);

        float[] first = points.get(0);
        canvas.drawCircle(ox + (first[1] - minLng) * scale,
                oy + (maxLat - first[0]) * scale, dp(5), start);
        float[] lastPoint = points.get(points.size() - 1);
        float ex = ox + (lastPoint[1] - minLng) * scale;
        float ey = oy + (maxLat - lastPoint[0]) * scale;
        canvas.drawCircle(ex, ey, dp(6), end);
        canvas.drawCircle(ex, ey, dp(2.5f), endCore);
    }
}
