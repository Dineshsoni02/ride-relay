package com.bajajnav.relay;

import android.app.ActionBar;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The ride log: every ride recorded while the bike link was up, newest first.
 *
 * This is the one feature Ride Relay cannot copy from the official app — Bajaj's
 * trips come from their cloud, and the cluster has no telemetry channel — so it
 * is built from the phone's GPS instead. See {@link TripRecorder}.
 */
public class TripsActivity extends Activity {
    private TripStore store;
    private LinearLayout col;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(R.style.AppTheme);
        super.onCreate(savedInstanceState);
        store = TripStore.get(this);
        setContentView(buildUi());

        ActionBar ab = getActionBar();
        if (ab != null) {
            ab.setBackgroundDrawable(new ColorDrawable(Ui.BAR));
            ab.setElevation(0f);
            ab.setDisplayHomeAsUpEnabled(true);
            ab.setTitle("Rides");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        rebuild();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private View buildUi() {
        ScrollView root = new ScrollView(this);
        root.setFillViewport(true);
        root.setBackgroundColor(Ui.BG);
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(12), dp(16), dp(28));
        root.addView(col);
        return root;
    }

    private void rebuild() {
        col.removeAllViews();

        List<TripStore.Trip> trips = store.recent(200);
        if (trips.isEmpty()) {
            col.addView(emptyState());
            return;
        }

        double meters = 0;
        long moving = 0;
        for (TripStore.Trip t : trips) {
            meters += t.meters;
            moving += t.movingSeconds;
        }

        LinearLayout stats = Ui.card(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(dp(8), dp(14), dp(8), dp(14));
        stats.addView(statTile(String.valueOf(trips.size()), trips.size() == 1 ? "ride" : "rides"));
        stats.addView(statTile(TripStore.distance(meters), "distance"));
        stats.addView(statTile(TripStore.duration(moving), "moving"));
        col.addView(stats);

        TextView header = Ui.section(this, "Logged rides");
        header.setPadding(dp(4), dp(4), 0, dp(8));
        col.addView(header);
        for (TripStore.Trip t : trips) {
            col.addView(tripCard(t));
        }

        Button clear = Ui.button(this, "Clear ride log");
        clear.setTextColor(Ui.BAD);
        clear.setOnClickListener(v -> confirmClear());
        col.addView(Ui.fullWidth(clear, dp(8)));
    }

    private boolean locationOn() {
        try {
            android.location.LocationManager lm = (android.location.LocationManager)
                    getSystemService(LOCATION_SERVICE);
            return lm == null || android.os.Build.VERSION.SDK_INT < 28 || lm.isLocationEnabled();
        } catch (Exception e) {
            return true;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        TripRecorder.refresh();
        rebuild();
    }

    private View emptyState() {
        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(20), dp(28), dp(20), dp(20));

        ImageView icon = Ui.badgeIcon(this, R.drawable.ic_rr_timeline, Ui.ACCENT);
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(56), dp(56)));
        int p = dp(14);
        icon.setPadding(p, p, p, p);
        card.addView(icon);

        TextView title = Ui.text(this, "No rides yet", 18, Ui.TEXT);
        title.setTypeface(Ui.medium());
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        title.setPadding(0, dp(14), 0, dp(6));
        card.addView(title);

        boolean granted = TripRecorder.hasPermission(this);
        boolean locationOn = locationOn();
        String more = !granted ? "Location access is needed to record them."
                : !locationOn ? "Location is switched off on this phone."
                : "Your first ride will appear here after you ride with the bike connected.";
        TextView body = Ui.text(this, "Ride Relay records a ride while the bike link is up. "
                + "Distance, time, speed and the route are saved on this phone only. " + more,
                14, Ui.TEXT_2);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setLineSpacing(0, 1.25f);
        card.addView(body);

        // Offer only the step that is actually missing.
        if (!granted) {
            Button allow = Ui.primaryButton(this, "Allow location access");
            allow.setOnClickListener(v -> requestPermissions(
                    new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 1));
            card.addView(Ui.fullWidth(allow, dp(18)));
        } else if (!locationOn) {
            Button settings = Ui.primaryButton(this, "Turn on location");
            settings.setOnClickListener(v -> startActivity(
                    new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)));
            card.addView(Ui.fullWidth(settings, dp(18)));
        }
        return card;
    }

    private View statTile(String value, String label) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView v = Ui.text(this, value, 20, Ui.TEXT);
        v.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        v.setSingleLine(true);
        tile.addView(v);
        TextView l = Ui.text(this, label.toUpperCase(Locale.US), 11, Ui.TEXT_2);
        l.setLetterSpacing(0.1f);
        l.setPadding(0, dp(2), 0, 0);
        tile.addView(l);
        return tile;
    }

    private View tripCard(final TripStore.Trip t) {
        LinearLayout card = Ui.card(this);
        card.setPadding(0, 0, 0, 0);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(16), dp(14), dp(16), dp(14));
        Ui.tappable(inner, 18);
        inner.setOnClickListener(v -> showTrip(t));

        TextView when = Ui.text(this, formatDate(t.started) + "  ·  " + formatTime(t.started)
                + " – " + formatTime(t.ended), 12.5f, Ui.TEXT_2);
        inner.addView(when);

        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, dp(4), 0, 0);
        TextView dist = Ui.text(this, TripStore.distance(t.meters), 22, Ui.TEXT);
        dist.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        dist.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        line.addView(dist);
        line.addView(Ui.icon(this, R.drawable.ic_rr_chevron, Ui.TEXT_2, 22));
        inner.addView(line);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, dp(8), 0, 0);
        chips.addView(chip(TripStore.duration(t.durationSeconds())));
        chips.addView(chip("avg " + Math.round(t.avgKmh) + " km/h"));
        chips.addView(chip("max " + Math.round(t.maxKmh) + " km/h"));
        inner.addView(chips);

        card.addView(inner);
        return card;
    }

    private TextView chip(String s) {
        TextView c = Ui.pill(this, s, Ui.TEXT_2);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        c.setLayoutParams(lp);
        return c;
    }

    private void showTrip(TripStore.Trip t) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(18), dp(20), dp(4));

        TextView title = Ui.text(this, formatDate(t.started) + "  ·  " + formatTime(t.started),
                13, Ui.TEXT_2);
        box.addView(title);

        TextView dist = Ui.text(this, TripStore.distance(t.meters), 30, Ui.TEXT);
        dist.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        dist.setPadding(0, dp(2), 0, dp(10));
        box.addView(dist);

        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.addView(detailStat("Time", TripStore.duration(t.durationSeconds())));
        r1.addView(detailStat("Moving", TripStore.duration(t.movingSeconds)));
        box.addView(r1);
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        r2.setPadding(0, dp(10), 0, 0);
        r2.addView(detailStat("Average",
                String.format(Locale.US, "%.1f km/h", t.avgKmh)));
        r2.addView(detailStat("Top speed",
                String.format(Locale.US, "%.1f km/h", t.maxKmh)));
        box.addView(r2);

        if (t.points != null && !t.points.isEmpty()) {
            RouteView route = new RouteView(this);
            route.setPoints(t.points);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(180));
            rlp.topMargin = dp(16);
            route.setLayoutParams(rlp);
            box.addView(route);

            TextView caption = Ui.text(this, getString(R.string.route_trace_caption), 11,
                    Ui.TEXT_2);
            caption.setPadding(0, dp(6), 0, 0);
            caption.setGravity(Gravity.START);
            box.addView(caption);
        }

        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setView(box)
                .setPositiveButton("Close", null);
        if (t.points != null && !t.points.isEmpty()) {
            dialog.setNeutralButton("Export GPX", (d, w) -> exportGpx(t));
        }
        dialog.show();
    }

    /** Save the route as a GPX file and offer to share it. */
    private void exportGpx(TripStore.Trip t) {
        try {
            GpxExport.Result r = GpxExport.save(this, t);
            android.widget.Toast.makeText(this, "Saved to " + r.shownPath,
                    android.widget.Toast.LENGTH_LONG).show();
            if (r.uri != null) {
                android.content.Intent send = new android.content.Intent(
                        android.content.Intent.ACTION_SEND)
                        .setType(GpxExport.MIME)
                        .putExtra(android.content.Intent.EXTRA_STREAM, r.uri)
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(android.content.Intent.createChooser(send, "Share ride"));
            }
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "Export failed: " + e.getMessage(),
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private View detailStat(String label, String value) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView l = Ui.text(this, label.toUpperCase(Locale.US), 11, Ui.TEXT_2);
        l.setLetterSpacing(0.1f);
        c.addView(l);
        TextView v = Ui.text(this, value, 16, Ui.TEXT);
        v.setTypeface(Ui.medium());
        v.setPadding(0, dp(2), 0, 0);
        c.addView(v);
        return c;
    }

    private void confirmClear() {
        new AlertDialog.Builder(this)
                .setTitle("Clear ride log?")
                .setMessage("All recorded rides on this phone will be deleted. This cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (d, w) -> {
                    store.clear();
                    rebuild();
                })
                .show();
    }

    private static String formatDate(long millis) {
        return new SimpleDateFormat("EEE, d MMM yyyy", Locale.getDefault())
                .format(new Date(millis));
    }

    private static String formatTime(long millis) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(millis));
    }
}
