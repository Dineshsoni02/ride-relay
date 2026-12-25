package com.bajajnav.relay;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

/**
 * Programmatic-view helpers shared by every screen.
 *
 * The look is a dark "rider" theme ({@code @style/AppTheme}): near-black
 * background, slightly lighter rounded cards, one cyan accent. The colour
 * constants below mirror {@code res/values/colors.xml}. Text colours are still
 * resolved from the theme, so a screen that is not on AppTheme stays readable.
 */
final class Ui {
    // Mirrors res/values/colors.xml.
    static final int BG = 0xFF0B1118;
    static final int BAR = 0xFF101A26;
    static final int SURFACE = 0xFF141F2C;
    static final int SURFACE_2 = 0xFF1C2939;
    static final int STROKE = 0xFF243447;
    static final int TEXT = 0xFFE9EEF4;
    static final int TEXT_2 = 0xFF8D9AAB;
    static final int ACCENT = 0xFF38D6F5;
    /** Text drawn on an accent fill. */
    static final int ON_ACCENT = 0xFF04212A;
    static final int RIPPLE = 0x3338D6F5;

    // Status colours: link ready / working / stopped / broken.
    static final int OK = 0xFF34D399;
    static final int WARN = 0xFFFBBF24;
    static final int IDLE = 0xFF6B7A8C;
    static final int BAD = 0xFFF87171;

    private Ui() {
    }

    static int dp(Activity a, float v) {
        return dp((Context) a, v);
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static int color(Activity a, int attr) {
        TypedValue tv = new TypedValue();
        if (a.getTheme().resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) {
                return a.getResources().getColor(tv.resourceId, a.getTheme());
            }
            return tv.data;
        }
        return 0xFF000000;
    }

    static int primary(Activity a) {
        return color(a, android.R.attr.textColorPrimary);
    }

    static int secondary(Activity a) {
        return color(a, android.R.attr.textColorSecondary);
    }

    static int divider(Activity a) {
        return (secondary(a) & 0x00FFFFFF) | 0x33000000;
    }

    /** Same colour with a new alpha (0..255). */
    static int alpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    static Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    // ------------------------------------------------------------------ shapes

    static GradientDrawable rounded(int fill, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        return d;
    }

    static GradientDrawable rounded(int fill, int stroke, int strokePx, float radiusPx) {
        GradientDrawable d = rounded(fill, radiusPx);
        d.setStroke(strokePx, stroke);
        return d;
    }

    /** Touch feedback on top of {@code content}, clipped to the same rounded shape. */
    static Drawable ripple(Drawable content, float radiusPx) {
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE), content,
                rounded(0xFFFFFFFF, radiusPx));
    }

    /** A filled circle, e.g. a status dot. Recolour with {@link #setDot}. */
    static View dot(Activity a, int color, float sizeDp) {
        View v = new View(a);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        v.setBackground(d);
        int s = dp(a, sizeDp);
        v.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        return v;
    }

    static void setDot(View dot, int color) {
        Drawable d = dot.getBackground();
        if (d instanceof GradientDrawable) {
            ((GradientDrawable) d).setColor(color);
        }
    }

    // -------------------------------------------------------------------- text

    static TextView text(Activity a, CharSequence s, float sp, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    /** Section header: small, upper-case, quiet. */
    static TextView section(Activity a, String title) {
        TextView t = new TextView(a);
        t.setText(title.toUpperCase(Locale.US));
        t.setTextSize(11.5f);
        t.setLetterSpacing(0.12f);
        t.setTypeface(medium());
        t.setTextColor(secondary(a));
        t.setPadding(0, dp(a, 18), 0, dp(a, 4));
        return t;
    }

    /** Header for the top of a card: like {@link #section} without the gap above. */
    static TextView cardHeader(Activity a, String title) {
        TextView t = section(a, title);
        t.setPadding(0, 0, 0, dp(a, 8));
        return t;
    }

    static View rule(Activity a) {
        View v = new View(a);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(a, 1f)));
        lp.topMargin = dp(a, 18);
        v.setLayoutParams(lp);
        v.setBackgroundColor(STROKE);
        return v;
    }

    /** Hairline inside a card, with even space above and below. */
    static View innerRule(Activity a) {
        View v = new View(a);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(a, 1f)));
        lp.topMargin = dp(a, 12);
        lp.bottomMargin = dp(a, 12);
        v.setLayoutParams(lp);
        v.setBackgroundColor(STROKE);
        return v;
    }

    /** One "label … value" line. Returns the value view so it can be updated. */
    static TextView row(Activity a, LinearLayout parent, String label) {
        LinearLayout r = new LinearLayout(a);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(a, 6), 0, dp(a, 6));

        TextView l = new TextView(a);
        l.setText(label);
        l.setTextSize(14);
        l.setTextColor(secondary(a));
        l.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView value = new TextView(a);
        value.setTextSize(14);
        value.setTextColor(primary(a));
        value.setTypeface(medium());
        value.setGravity(Gravity.END);
        value.setMaxLines(2);
        value.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = dp(a, 12);
        value.setLayoutParams(vlp);

        r.addView(l);
        r.addView(value);
        parent.addView(r);
        return value;
    }

    /** Small rounded label, e.g. "Recording" or "3 new". */
    static TextView pill(Activity a, String s, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(11.5f);
        t.setTypeface(medium());
        t.setTextColor(color);
        t.setBackground(rounded(alpha(color, 0x26), dp(a, 999)));
        t.setPadding(dp(a, 10), dp(a, 3), dp(a, 10), dp(a, 3));
        return t;
    }

    static void setPill(TextView pill, String s, int color) {
        pill.setText(s);
        pill.setTextColor(color);
        Drawable d = pill.getBackground();
        if (d instanceof GradientDrawable) {
            ((GradientDrawable) d).setColor(alpha(color, 0x26));
        }
    }

    // ------------------------------------------------------------------ layout

    static View fullWidth(View child) {
        child.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return child;
    }

    /** Full width with a top margin, for a view added below others in a column. */
    static View fullWidth(View child, int topMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMarginPx;
        child.setLayoutParams(lp);
        return child;
    }

    static LinearLayout buttonRow(Activity a, Button... buttons) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < buttons.length; i++) {
            Button b = buttons[i];
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                lp.leftMargin = dp(a, 8);
            }
            b.setLayoutParams(lp);
            row.addView(b);
        }
        return row;
    }

    /** A rounded card that groups related content. Add children to it directly. */
    static LinearLayout card(Activity a) {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(SURFACE, STROKE, Math.max(1, dp(a, 1f)), dp(a, 18)));
        c.setPadding(dp(a, 16), dp(a, 14), dp(a, 16), dp(a, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(a, 12);
        c.setLayoutParams(lp);
        return c;
    }

    // ----------------------------------------------------------------- buttons

    private static Button baseButton(Activity a, String text, int fill, int textColor) {
        Button b = new Button(a);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(medium());
        b.setStateListAnimator(null);
        // 52dp touch target, 44dp visible: the 4dp inset above and below keeps
        // stacked buttons apart the way the platform button's insets did.
        b.setMinHeight(dp(a, 52));
        b.setMinimumHeight(dp(a, 52));
        b.setPadding(dp(a, 16), dp(a, 12), dp(a, 16), dp(a, 12));
        float r = dp(a, 14);
        int inset = dp(a, 4);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(r);
        shape.setColor(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{alpha(fill, 0x55), fill}));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE),
                new InsetDrawable(shape, 0, inset, 0, inset),
                new InsetDrawable(rounded(0xFFFFFFFF, r), 0, inset, 0, inset)));
        b.setTextColor(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{alpha(textColor, 0x66), textColor}));
        return b;
    }

    /** Secondary button: quiet filled surface. */
    static Button button(Activity a, String text) {
        return baseButton(a, text, SURFACE_2, TEXT);
    }

    /** The one main action on a card: accent fill. */
    static Button primaryButton(Activity a, String text) {
        return baseButton(a, text, ACCENT, ON_ACCENT);
    }

    /** Re-skin a button as primary (accent) or secondary in place. */
    static void setPrimary(Activity a, Button b, boolean primary) {
        Button fresh = primary ? primaryButton(a, "") : button(a, "");
        b.setBackground(fresh.getBackground());
        b.setTextColor(fresh.getTextColors());
    }

    /** Small accent text action, e.g. "Fix" on a checklist line. */
    static TextView linkButton(Activity a, String text) {
        TextView t = new TextView(a);
        t.setText(text);
        t.setTextSize(14);
        t.setTypeface(medium());
        t.setTextColor(ACCENT);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(a, 40));
        t.setPadding(dp(a, 14), dp(a, 8), dp(a, 14), dp(a, 8));
        float r = dp(a, 12);
        t.setBackground(ripple(rounded(alpha(ACCENT, 0x1A), r), r));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** Makes a whole row tappable with the theme's rounded ripple. */
    static void tappable(View v, float radiusDp) {
        float r = dp(v.getContext(), radiusDp);
        v.setBackground(ripple(rounded(0x00000000, r), r));
        v.setClickable(true);
        v.setFocusable(true);
    }

    static ImageView icon(Activity a, int resId, int tint, float sizeDp) {
        ImageView iv = new ImageView(a);
        Drawable d = a.getDrawable(resId);
        if (d != null) {
            d = d.mutate();
            d.setTint(tint);
            iv.setImageDrawable(d);
        }
        int s = dp(a, sizeDp);
        iv.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        return iv;
    }

    /** Icon on a soft tinted circle, for list rows and cards. */
    static ImageView badgeIcon(Activity a, int resId, int tint) {
        ImageView iv = icon(a, resId, tint, 40);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(alpha(tint, 0x22));
        iv.setBackground(bg);
        int p = dp(a, 9);
        iv.setPadding(p, p, p, p);
        return iv;
    }

    // ---------------------------------------------------------------- switches

    /** A labelled switch row: title, optional subtitle, switch on the right. */
    static final class SwitchRow {
        final LinearLayout view;
        final Switch toggle;
        final TextView title;
        final TextView subtitle;

        SwitchRow(LinearLayout view, Switch toggle, TextView title, TextView subtitle) {
            this.view = view;
            this.toggle = toggle;
            this.title = title;
            this.subtitle = subtitle;
        }
    }

    static SwitchRow switchRow(Activity a, String title, String subtitle) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(a, 8), 0, dp(a, 8));
        row.setMinimumHeight(dp(a, 56));

        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView t = text(a, title, 15, TEXT);
        t.setTypeface(medium());
        texts.addView(t);
        TextView s = text(a, subtitle, 12.5f, TEXT_2);
        s.setPadding(0, dp(a, 2), dp(a, 8), 0);
        s.setLineSpacing(0, 1.1f);
        texts.addView(s);
        row.addView(texts);

        Switch sw = new Switch(a);
        sw.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{ACCENT, 0xFFB8C2CF}));
        sw.setTrackTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{alpha(ACCENT, 0x80), 0xFF3A4A5E}));
        row.addView(sw);
        // The whole row toggles, not just the small switch.
        row.setOnClickListener(v -> sw.toggle());
        tappable(row, 12);
        return new SwitchRow(row, sw, t, s);
    }

    // ------------------------------------------------------------- signal bars

    /** Four rising bars for link strength; level -1 = unknown (all faint). */
    static final class SignalBars extends View {
        private final Paint on = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint off = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int level = -1;

        SignalBars(Context c) {
            super(c);
            on.setColor(OK);
            off.setColor(0xFF2E3D50);
        }

        /** RSSI in dBm to 0..4 bars; 0 dBm means "not known". */
        static int levelFor(int rssi) {
            if (rssi == 0) {
                return -1;
            }
            if (rssi >= -60) {
                return 4;
            }
            if (rssi >= -70) {
                return 3;
            }
            if (rssi >= -80) {
                return 2;
            }
            if (rssi >= -90) {
                return 1;
            }
            return 0;
        }

        void setLevel(int level, int color) {
            if (this.level != level || on.getColor() != color) {
                this.level = level;
                on.setColor(color);
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            float gap = w * 0.08f;
            float bw = (w - gap * 3) / 4f;
            float rad = bw * 0.35f;
            for (int i = 0; i < 4; i++) {
                float bh = h * (0.35f + 0.65f * (i / 3f));
                float x = i * (bw + gap);
                r.set(x, h - bh, x + bw, h);
                c.drawRoundRect(r, rad, rad, level >= i + 1 ? on : off);
            }
        }
    }
}
