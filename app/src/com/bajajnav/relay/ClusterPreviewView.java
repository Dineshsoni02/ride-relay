package com.bajajnav.relay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;

import java.util.Date;
import java.util.Locale;

/**
 * The hero of the main screen: a mock of the bike's display showing what Ride
 * Relay is sending right now — the turn arrow with its distance and arrival
 * time, the caller while a call is up (calls take the cluster, matching the
 * call-priority setting), or why nothing is being sent.
 *
 * Everything is read from the live statics ({@link NavState}, {@link PhoneBridge},
 * {@link ClusterLink}) at draw time; the activity's ticker invalidates it, and
 * the view animates itself only while something blinks or rings.
 *
 * Arrows are drawn as paths in a unit box (0..1) and mirrored for the right-hand
 * variants, so every PrimaryTurns id has a glyph without shipping any artwork.
 */
final class ClusterPreviewView extends View {
    private final float density;

    private final Paint panel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cell = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint faintStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint faintFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint chip = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint big = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint unit = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint road = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint meta = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint title = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint sub = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    private final RectF rect = new RectF();
    private final Path path = new Path();

    private final Drawable callIcon;
    private final Drawable navIcon;
    private final Drawable btIcon;

    /** Glyph box in pixels: origin and side. Set before each glyph is drawn. */
    private float gx;
    private float gy;
    private float gs;

    private int lastW = -1;
    private int lastH = -1;

    ClusterPreviewView(Context c) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;

        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(Math.max(1f, dp(1)));
        border.setColor(Ui.STROKE);

        for (Paint p : new Paint[]{stroke, faintStroke}) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }
        fill.setStyle(Paint.Style.FILL);
        faintFill.setStyle(Paint.Style.FILL);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(dp(2));

        Typeface condensed = Typeface.create("sans-serif-condensed", Typeface.BOLD);
        label.setTypeface(Ui.medium());
        label.setLetterSpacing(0.14f);
        label.setTextSize(sp(10.5f));
        label.setColor(Ui.TEXT_2);
        chip.setTypeface(Ui.medium());
        chip.setLetterSpacing(0.1f);
        chip.setTextSize(sp(10.5f));
        big.setTypeface(condensed);
        big.setColor(Ui.TEXT);
        unit.setTypeface(condensed);
        unit.setColor(Ui.TEXT_2);
        road.setTypeface(Ui.medium());
        road.setColor(Ui.TEXT);
        road.setTextSize(sp(15));
        meta.setTextSize(sp(13));
        meta.setColor(Ui.TEXT_2);
        title.setTypeface(Ui.medium());
        title.setColor(Ui.TEXT);
        sub.setTextSize(sp(13));
        sub.setColor(Ui.TEXT_2);

        callIcon = tinted(c, R.drawable.ic_rr_call);
        navIcon = tinted(c, R.drawable.ic_rr_navigation);
        btIcon = tinted(c, R.drawable.ic_rr_bluetooth);
    }

    private static Drawable tinted(Context c, int id) {
        Drawable d = c.getDrawable(id);
        return d == null ? null : d.mutate();
    }

    private float dp(float v) {
        return v * density;
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------ state

    private static boolean callUp(int call) {
        return call == PhoneBridge.CALL_INCOMING || call == PhoneBridge.CALL_OUTGOING
                || call == PhoneBridge.CALL_ACTIVE;
    }

    /** One line for accessibility, matching what is drawn. */
    String describe() {
        int call = PhoneBridge.get().callState();
        if (callUp(call)) {
            return callLabel(call) + ": " + callerText();
        }
        if (NavState.active) {
            int base = baseIcon(NavState.maneuver);
            String d = NavState.stepMeters > 0 ? TbtFrame.distanceText(NavState.stepMeters) : "";
            return TbtFrame.maneuverName(base) + (d.isEmpty() ? "" : " in " + d);
        }
        return ClusterLink.get().isReady() ? "Waiting for Google Maps" : "Bike not connected";
    }

    private static int baseIcon(int icon) {
        return icon >= 98 ? icon - 32 : icon;
    }

    private static String callLabel(int call) {
        switch (call) {
            case PhoneBridge.CALL_INCOMING:
                return "Incoming call";
            case PhoneBridge.CALL_OUTGOING:
                return "Calling";
            default:
                return "On call";
        }
    }

    private static String callerText() {
        return PhoneBridge.get().callerLabel(); // exactly what the packet carries
    }

    private String etaText() {
        if (NavState.etaHour > 0 && NavState.etaMinute >= 0) {
            return String.format(Locale.US, "%d:%02d %s", NavState.etaHour,
                    NavState.etaMinute, NavState.etaIsAm ? "am" : "pm");
        }
        if (NavState.etaSeconds > 0) {
            long t = System.currentTimeMillis() + NavState.etaSeconds * 1000L;
            return android.text.format.DateFormat.getTimeFormat(getContext()).format(new Date(t));
        }
        return "";
    }

    // ------------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        if (w != lastW || h != lastH) {
            lastW = w;
            lastH = h;
            panel.setShader(new LinearGradient(0, 0, 0, h, 0xFF102030, 0xFF070E15,
                    Shader.TileMode.CLAMP));
            sheen.setShader(new LinearGradient(0, 0, 0, h * 0.5f, 0x12FFFFFF, 0x00FFFFFF,
                    Shader.TileMode.CLAMP));
        }

        float r = dp(20);
        rect.set(0, 0, w, h);
        c.drawRoundRect(rect, r, r, panel);
        c.drawRoundRect(rect, r, r, sheen);
        float half = border.getStrokeWidth() / 2f;
        rect.set(half, half, w - half, h - half);
        c.drawRoundRect(rect, r, r, border);

        int call = PhoneBridge.get().callState();
        boolean ready = ClusterLink.get().isReady();
        boolean nav = NavState.active;

        float pad = dp(18);
        float headerBase = pad + sp(10.5f);
        drawHeader(c, w, pad, headerBase, ready, nav, call);

        float top = headerBase + dp(10);
        float bottom = h - pad;
        if (callUp(call)) {
            drawCall(c, w, pad, top, bottom, call);
        } else if (nav) {
            drawNav(c, w, pad, top, bottom);
        } else {
            drawIdle(c, w, top, bottom, ready);
        }
    }

    private void drawHeader(Canvas c, int w, float pad, float base, boolean ready,
                            boolean nav, int call) {
        c.drawText(ready ? "ON YOUR CLUSTER" : "CLUSTER PREVIEW", pad, base, label);

        String s;
        int col;
        if (!ready) {
            s = "OFFLINE";
            col = Ui.IDLE;
        } else if (nav && !RelayService.relayEnabled && !callUp(call)) {
            s = "RELAY OFF";
            col = Ui.WARN;
        } else {
            s = "LIVE";
            col = Ui.OK;
        }
        chip.setColor(col);
        float tw = chip.measureText(s);
        float dotR = dp(3.5f);
        float x = w - pad - tw;
        c.drawText(s, x, base, chip);
        dot.setColor(col);
        c.drawCircle(x - dp(8), base - sp(10.5f) * 0.36f, dotR, dot);
    }

    // ---------------------------------------------------------------- navigation

    private void drawNav(Canvas c, int w, float pad, float top, float bottom) {
        float areaH = bottom - top;
        float size = Math.min(areaH, w * 0.34f);
        float bx = pad;
        float by = top + (areaH - size) / 2f;

        // A soft backlight behind the arrow, like a lit LCD segment.
        cell.setShader(new RadialGradient(bx + size / 2f, by + size / 2f, size * 0.7f,
                Ui.alpha(Ui.ACCENT, 0x2A), Ui.alpha(Ui.ACCENT, 0x00), Shader.TileMode.CLAMP));
        rect.set(bx, by, bx + size, by + size);
        c.drawRoundRect(rect, dp(16), dp(16), cell);

        int icon = NavState.maneuver;
        boolean blinking = icon >= 98;
        int alpha = 255;
        if (blinking) {
            alpha = (SystemClock.uptimeMillis() / 350L) % 2L == 0L ? 255 : 70;
            postInvalidateDelayed(120L);
        }
        float inset = size * 0.12f;
        drawManeuver(c, baseIcon(icon), bx + inset, by + inset, size - inset * 2, alpha);

        float x = bx + size + dp(18);
        float avail = w - pad - x;
        if (avail < dp(40)) {
            return;
        }

        // Distance: big number, small unit, scaled down until both fit.
        String d = NavState.stepMeters > 0 ? TbtFrame.distanceText(NavState.stepMeters) : "—";
        String num = d;
        String un = "";
        int space = d.lastIndexOf(' ');
        if (space > 0) {
            num = d.substring(0, space);
            un = d.substring(space + 1);
        }
        float bigSize = Math.min(sp(46), areaH * 0.42f);
        big.setTextSize(bigSize);
        unit.setTextSize(bigSize * 0.42f);
        float gap = dp(5);
        while (bigSize > sp(20)
                && big.measureText(num) + gap + unit.measureText(un) > avail) {
            bigSize -= sp(2);
            big.setTextSize(bigSize);
            unit.setTextSize(bigSize * 0.42f);
        }
        String eta = etaText();
        boolean hasMeta = !eta.isEmpty() || NavState.totalMeters > 0;
        // Centre distance, road and ETA as one block against the arrow.
        float blockH = bigSize * 0.95f + road.getTextSize() * 1.45f
                + (hasMeta ? meta.getTextSize() * 1.6f : 0f);
        float y0 = top + Math.max(0f, (areaH - blockH) / 2f);
        float numBase = y0 + bigSize * 0.8f;
        c.drawText(num, x, numBase, big);
        if (!un.isEmpty()) {
            c.drawText(un, x + big.measureText(num) + gap, numBase, unit);
        }

        String street = NavState.street == null ? "" : NavState.street.trim();
        String line2 = street.isEmpty() ? TbtFrame.maneuverName(baseIcon(icon)) : street;
        float roadBase = numBase + road.getTextSize() * 1.45f;
        c.drawText(ellipsize(line2, road, avail), x, roadBase, road);

        StringBuilder m = new StringBuilder();
        if (!eta.isEmpty()) {
            m.append("ETA ").append(eta);
        }
        if (NavState.totalMeters > 0) {
            if (m.length() > 0) {
                m.append("  ·  ");
            }
            m.append(TbtFrame.distanceText(NavState.totalMeters)).append(" to go");
        }
        if (m.length() > 0) {
            float metaBase = Math.min(roadBase + meta.getTextSize() * 1.6f, bottom);
            c.drawText(ellipsize(m.toString(), meta, avail), x, metaBase, meta);
        }
    }

    // ---------------------------------------------------------------------- call

    private void drawCall(Canvas c, int w, float pad, float top, float bottom, int call) {
        float areaH = bottom - top;
        float size = Math.min(areaH * 0.74f, w * 0.24f);
        // How far the ringing ripple grows past the disc; the disc is inset by
        // the same amount so the ripple stays inside the card.
        float ripple = 0.3f;
        float cx = pad + size / 2f * (1f + ripple);
        float cy = top + areaH / 2f;
        int col = call == PhoneBridge.CALL_INCOMING ? Ui.OK : Ui.ACCENT;

        if (call == PhoneBridge.CALL_INCOMING) {
            // Gentle ripple while it rings.
            float phase = (SystemClock.uptimeMillis() % 1400L) / 1400f;
            ring.setColor(Ui.alpha(col, (int) (0x70 * (1f - phase))));
            c.drawCircle(cx, cy, size / 2f * (1f + ripple * phase), ring);
            postInvalidateDelayed(40L);
        }
        dot.setColor(Ui.alpha(col, 0x2A));
        c.drawCircle(cx, cy, size / 2f, dot);
        if (callIcon != null) {
            callIcon.setTint(col);
            int half = (int) (size * 0.27f);
            callIcon.setBounds((int) cx - half, (int) cy - half, (int) cx + half, (int) cy + half);
            callIcon.draw(c);
        }

        float x = cx + size / 2f * (1f + ripple) + dp(12);
        float avail = w - pad - x;
        if (avail < dp(40)) {
            return;
        }
        chip.setColor(col);
        String lab = callLabel(call).toUpperCase(Locale.US);
        float nameSize = Math.min(sp(26), areaH * 0.26f);
        title.setTextSize(nameSize);
        float labelBase = cy - nameSize * 0.9f;
        c.drawText(lab, x, labelBase, chip);
        float nameBase = labelBase + nameSize * 1.2f;
        c.drawText(ellipsize(callerText(), title, avail), x, nameBase, title);
        String hint;
        if (call == PhoneBridge.CALL_INCOMING) {
            hint = PhoneBridge.get().isTestCall() ? "Test call · answer or decline on the bike"
                    : "Answer or decline with the cluster keys";
        } else if (call == PhoneBridge.CALL_OUTGOING) {
            hint = "Dialling…";
        } else {
            hint = NavState.active ? "Arrows return when the call allows" : "Call in progress";
        }
        c.drawText(ellipsize(hint, sub, avail), x, nameBase + sub.getTextSize() * 1.6f, sub);
    }

    // ---------------------------------------------------------------------- idle

    private void drawIdle(Canvas c, int w, float top, float bottom, boolean ready) {
        float areaH = bottom - top;
        float iconSize = Math.min(dp(40), areaH * 0.32f);
        title.setTextSize(Math.min(sp(18), areaH * 0.15f));
        String t = ready ? "Waiting for Google Maps" : "Bike not connected";
        String s = ready ? "Start a route in Google Maps"
                : "Connect below to send directions and calls";

        float block = iconSize + dp(12) + title.getTextSize() + dp(8) + sub.getTextSize();
        float y = top + (areaH - block) / 2f;
        Drawable d = ready ? navIcon : btIcon;
        if (d != null) {
            d.setTint(ready ? Ui.ACCENT : Ui.TEXT_2);
            int half = (int) (iconSize / 2f);
            int cx = w / 2;
            d.setBounds(cx - half, (int) y, cx + half, (int) (y + iconSize));
            d.draw(c);
        }
        float avail = w - dp(36);
        float tBase = y + iconSize + dp(12) + title.getTextSize() * 0.85f;
        String tt = ellipsize(t, title, avail);
        c.drawText(tt, (w - title.measureText(tt)) / 2f, tBase, title);
        String ss = ellipsize(s, sub, avail);
        c.drawText(ss, (w - sub.measureText(ss)) / 2f, tBase + dp(8) + sub.getTextSize(), sub);
    }

    private static String ellipsize(String s, TextPaint p, float width) {
        if (s == null) {
            return "";
        }
        return TextUtils.ellipsize(s, p, Math.max(0f, width), TextUtils.TruncateAt.END)
                .toString();
    }

    // ----------------------------------------------------------- maneuver glyphs

    private float X(float u) {
        return gx + u * gs;
    }

    private float Y(float v) {
        return gy + v * gs;
    }

    private void drawManeuver(Canvas c, int icon, float x, float y, float s, int alpha) {
        gx = x;
        gy = y;
        gs = s;
        int col = Ui.alpha(Ui.ACCENT, alpha);
        stroke.setColor(col);
        fill.setColor(col);
        stroke.setStrokeWidth(s * 0.12f);
        int faint = Ui.alpha(Ui.ACCENT, Math.max(20, alpha * 70 / 255));
        faintStroke.setColor(faint);
        faintFill.setColor(faint);
        faintStroke.setStrokeWidth(s * 0.08f);

        boolean mirror;
        int glyph;
        switch (icon) {
            case TbtFrame.SLIGHT_RIGHT:
                glyph = TbtFrame.SLIGHT_LEFT;
                mirror = true;
                break;
            case TbtFrame.SHARP_RIGHT:
                glyph = TbtFrame.SHARP_LEFT;
                mirror = true;
                break;
            case TbtFrame.TURN_RIGHT:
                glyph = TbtFrame.TURN_LEFT;
                mirror = true;
                break;
            case TbtFrame.RAMP_RIGHT:
                glyph = TbtFrame.RAMP_LEFT;
                mirror = true;
                break;
            case TbtFrame.U_TURN_RIGHT:
                glyph = TbtFrame.U_TURN_LEFT;
                mirror = true;
                break;
            case TbtFrame.FORK_RIGHT:
                glyph = TbtFrame.FORK_LEFT;
                mirror = true;
                break;
            case TbtFrame.KEEP_RIGHT:
                glyph = TbtFrame.KEEP_LEFT;
                mirror = true;
                break;
            case TbtFrame.ROUNDABOUT_RIGHT:
                glyph = TbtFrame.ROUNDABOUT_LEFT;
                mirror = true;
                break;
            default:
                glyph = icon;
                mirror = false;
                break;
        }
        c.save();
        if (mirror) {
            c.scale(-1f, 1f, x + s / 2f, y + s / 2f);
        }
        switch (glyph) {
            case TbtFrame.TURN_LEFT:
                path.reset();
                path.moveTo(X(.64f), Y(.92f));
                path.lineTo(X(.64f), Y(.52f));
                path.quadTo(X(.64f), Y(.34f), X(.46f), Y(.34f));
                path.lineTo(X(.26f), Y(.34f));
                c.drawPath(path, stroke);
                head(c, .10f, .34f, -1f, 0f, fill);
                break;
            case TbtFrame.SLIGHT_LEFT:
                path.reset();
                path.moveTo(X(.60f), Y(.92f));
                path.lineTo(X(.60f), Y(.58f));
                path.quadTo(X(.60f), Y(.48f), X(.53f), Y(.41f));
                path.lineTo(X(.333f), Y(.213f));
                c.drawPath(path, stroke);
                head(c, .22f, .10f, -1f, -1f, fill);
                break;
            case TbtFrame.SHARP_LEFT:
                path.reset();
                path.moveTo(X(.66f), Y(.92f));
                path.lineTo(X(.66f), Y(.30f));
                path.lineTo(X(.353f), Y(.607f));
                c.drawPath(path, stroke);
                head(c, .24f, .72f, -1f, 1f, fill);
                break;
            case TbtFrame.U_TURN_LEFT:
                path.reset();
                path.moveTo(X(.68f), Y(.92f));
                path.lineTo(X(.68f), Y(.42f));
                rect.set(X(.32f), Y(.24f), X(.68f), Y(.60f));
                path.arcTo(rect, 0f, -180f, false);
                path.lineTo(X(.32f), Y(.64f));
                c.drawPath(path, stroke);
                head(c, .32f, .80f, 0f, 1f, fill);
                break;
            case TbtFrame.KEEP_LEFT:
                line(c, .74f, .92f, .74f, .10f, faintStroke);
                path.reset();
                path.moveTo(X(.56f), Y(.92f));
                path.lineTo(X(.56f), Y(.66f));
                path.cubicTo(X(.56f), Y(.52f), X(.36f), Y(.52f), X(.36f), Y(.38f));
                path.lineTo(X(.36f), Y(.24f));
                c.drawPath(path, stroke);
                head(c, .36f, .08f, 0f, -1f, fill);
                break;
            case TbtFrame.FORK_LEFT:
                path.reset();
                path.moveTo(X(.50f), Y(.60f));
                path.quadTo(X(.50f), Y(.48f), X(.62f), Y(.38f));
                path.lineTo(X(.687f), Y(.313f));
                c.drawPath(path, faintStroke);
                head(c, .80f, .20f, 1f, -1f, faintFill);
                path.reset();
                path.moveTo(X(.50f), Y(.92f));
                path.lineTo(X(.50f), Y(.60f));
                path.quadTo(X(.50f), Y(.48f), X(.38f), Y(.38f));
                path.lineTo(X(.313f), Y(.313f));
                c.drawPath(path, stroke);
                head(c, .20f, .20f, -1f, -1f, fill);
                break;
            case TbtFrame.RAMP_LEFT:
                line(c, .62f, .92f, .62f, .08f, faintStroke);
                path.reset();
                path.moveTo(X(.62f), Y(.92f));
                path.lineTo(X(.62f), Y(.62f));
                path.quadTo(X(.62f), Y(.40f), X(.42f), Y(.34f));
                path.lineTo(X(.275f), Y(.301f));
                c.drawPath(path, stroke);
                head(c, .12f, .26f, -.966f, -.258f, fill);
                break;
            case TbtFrame.MERGE:
                path.reset();
                path.moveTo(X(.28f), Y(.92f));
                path.lineTo(X(.28f), Y(.78f));
                path.quadTo(X(.28f), Y(.62f), X(.50f), Y(.52f));
                path.moveTo(X(.72f), Y(.92f));
                path.lineTo(X(.72f), Y(.78f));
                path.quadTo(X(.72f), Y(.62f), X(.50f), Y(.52f));
                path.lineTo(X(.50f), Y(.24f));
                c.drawPath(path, stroke);
                head(c, .50f, .08f, 0f, -1f, fill);
                break;
            case TbtFrame.ROUNDABOUT_LEFT:
                rect.set(X(.30f), Y(.24f), X(.70f), Y(.64f));
                c.drawOval(rect, faintStroke);
                path.reset();
                path.moveTo(X(.50f), Y(.92f));
                path.lineTo(X(.50f), Y(.64f));
                path.arcTo(rect, 90f, 90f, false);
                path.lineTo(X(.22f), Y(.44f));
                c.drawPath(path, stroke);
                head(c, .06f, .44f, -1f, 0f, fill);
                break;
            case TbtFrame.DEST_REACHED:
                c.drawCircle(X(.50f), Y(.38f), s * .24f, fill);
                path.reset();
                path.moveTo(X(.30f), Y(.50f));
                path.lineTo(X(.70f), Y(.50f));
                path.lineTo(X(.50f), Y(.90f));
                path.close();
                c.drawPath(path, fill);
                dot.setColor(0xFF0B1620);
                c.drawCircle(X(.50f), Y(.38f), s * .09f, dot);
                rect.set(X(.36f), Y(.90f), X(.64f), Y(.97f));
                c.drawOval(rect, faintFill);
                break;
            case TbtFrame.WRONG_WAY:
                dot.setColor(Ui.alpha(Ui.BAD, alpha));
                c.drawCircle(X(.50f), Y(.50f), s * .40f, dot);
                dot.setColor(Ui.alpha(0xFFFFFFFF, alpha));
                rect.set(X(.26f), Y(.44f), X(.74f), Y(.56f));
                c.drawRoundRect(rect, s * .04f, s * .04f, dot);
                break;
            case TbtFrame.FERRY:
            case TbtFrame.FERRY_TRAIN:
                path.reset();
                path.moveTo(X(.14f), Y(.58f));
                path.lineTo(X(.86f), Y(.58f));
                path.lineTo(X(.73f), Y(.76f));
                path.lineTo(X(.27f), Y(.76f));
                path.close();
                c.drawPath(path, fill);
                rect.set(X(.34f), Y(.38f), X(.66f), Y(.58f));
                c.drawRoundRect(rect, s * .03f, s * .03f, fill);
                path.reset();
                path.moveTo(X(.12f), Y(.88f));
                path.quadTo(X(.24f), Y(.82f), X(.36f), Y(.88f));
                path.quadTo(X(.48f), Y(.94f), X(.60f), Y(.88f));
                path.quadTo(X(.72f), Y(.82f), X(.84f), Y(.88f));
                c.drawPath(path, faintStroke);
                break;
            case TbtFrame.STRAIGHT:
            default:
                line(c, .50f, .92f, .50f, .24f, stroke);
                head(c, .50f, .08f, 0f, -1f, fill);
                break;
        }
        c.restore();
    }

    private void line(Canvas c, float u1, float v1, float u2, float v2, Paint p) {
        c.drawLine(X(u1), Y(v1), X(u2), Y(v2), p);
    }

    /**
     * Filled arrowhead with its tip at (tipU, tipV) pointing along (dx, dy).
     * Strokes end 0.16 short of the tip so the round cap hides inside the head.
     */
    private void head(Canvas c, float tipU, float tipV, float dx, float dy, Paint p) {
        float len = (float) Math.hypot(dx, dy);
        if (len == 0f) {
            return;
        }
        dx /= len;
        dy /= len;
        float l = gs * 0.22f;
        float hw = gs * 0.17f;
        float tx = X(tipU);
        float ty = Y(tipV);
        float bx = tx - dx * l;
        float by = ty - dy * l;
        float nx = -dy;
        float ny = dx;
        path.reset();
        path.moveTo(tx, ty);
        path.lineTo(bx + nx * hw, by + ny * hw);
        path.lineTo(bx - nx * hw, by - ny * hw);
        path.close();
        c.drawPath(path, p);
    }
}
