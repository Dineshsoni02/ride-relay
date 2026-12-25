package com.bajajnav.relay;

import android.app.ActionBar;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything that is not needed for day-to-day riding: the relay switch, the
 * general status packet, test frames and the log. Reached from the gear in the
 * top right of the main screen.
 */
public class AdvancedActivity extends Activity implements Lg.Sink {
    /** Keep the on-screen log bounded; Lg's own ring buffer is 600 lines. */
    private static final int LOG_MAX_CHARS = 60000;
    private static final int REQ_CALLS = 200;
    private static final int REQ_RIDES = 201;
    /** Written to the tag; MainActivity only reacts to this scheme + host. */
    private static final String NFC_URL = "bajajrelay://connect";

    private SharedPreferences prefs;
    private CheckBox relayBox;
    private Spinner genSpinner;
    private TextView logView;
    private ScrollView logScroll;
    private TextView updateStatus;
    private Button updateButton;
    private boolean updateBusy;
    private Button overlayButton;
    private TextView overlayHint;
    private TextView birthdayLabel;
    private TextView batteryLabel;
    private Button batteryButton;

    private final List<String> genModes = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(RelayService.PREFS, MODE_PRIVATE);
        setContentView(buildUi());

        ActionBar ab = getActionBar();
        if (ab != null) {
            // Same banner colour as the main screen so the two match.
            ab.setBackgroundDrawable(new ColorDrawable(0xFF101A26));
            ab.setDisplayHomeAsUpEnabled(true);
            ab.setTitle("Advanced");
        }
        Lg.addSink(this);
        // Show the newest line once, when the screen opens. After this the log
        // never scrolls on its own, so incoming lines cannot pull the page down.
        logScroll.postDelayed(() -> logScroll.fullScroll(View.FOCUS_DOWN), 250L);
    }

    @Override
    protected void onDestroy() {
        Lg.removeSink(this);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The daily check may have finished while this screen was opening.
        refreshUpdateUi();
        // Coming back from the system's "display over other apps" screen.
        refreshOverlayUi();
        refreshBatteryUi();
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ------------------------------------------------------------------------ UI

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private View buildUi() {
        ScrollView root = new ScrollView(this);
        root.setFillViewport(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(14), dp(20), dp(32));
        root.addView(col);

        col.addView(Ui.section(this, "Updates"));
        TextView current = Ui.row(this, col, "Version");
        current.setText(Updater.currentVersion(this));

        updateStatus = new TextView(this);
        updateStatus.setTextSize(12);
        updateStatus.setTextColor(Ui.secondary(this));
        updateStatus.setLineSpacing(0, 1.15f);
        updateStatus.setPadding(0, dp(2), 0, dp(4));
        col.addView(updateStatus);

        CheckBox autoUpdate = new CheckBox(this);
        autoUpdate.setText("Check GitHub once a day");
        autoUpdate.setTextSize(14);
        autoUpdate.setChecked(prefs.getBoolean(Updater.K_AUTO, true));
        autoUpdate.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean(Updater.K_AUTO, checked).apply());
        col.addView(autoUpdate);
        col.addView(hint("Android asks before installing; the first time, allow installs "
                + "from Ride Relay. Only the release check talks to GitHub — rides, "
                + "calls and the log stay on the phone."));

        updateButton = Ui.button(this, "Check for updates");
        updateButton.setOnClickListener(v -> onUpdateButton());
        col.addView(Ui.fullWidth(updateButton));
        refreshUpdateUi();

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Relay"));
        relayBox = new CheckBox(this);
        relayBox.setText("Send Google Maps navigation to the cluster");
        relayBox.setTextSize(14);
        relayBox.setChecked(prefs.getBoolean(RelayService.K_RELAY, true));
        relayBox.setOnCheckedChangeListener((v, checked) -> {
            RelayService.relayEnabled = checked;
            prefs.edit().putBoolean(RelayService.K_RELAY, checked).apply();
        });
        col.addView(relayBox);

        TextView genLabel = new TextView(this);
        genLabel.setText("General status packet");
        genLabel.setTextSize(13);
        genLabel.setTextColor(Ui.secondary(this));
        genLabel.setPadding(0, dp(12), 0, 0);
        col.addView(genLabel);

        genModes.clear();
        genModes.add("Off");
        genModes.add("Legacy 55 bytes");
        genModes.add("V2 89 bytes");
        genSpinner = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, genModes);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        genSpinner.setAdapter(ad);
        genSpinner.setSelection(prefs.getInt(RelayService.K_GEN, GeneralPacket.MODE_LEGACY55));
        genSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                RelayService.generalMode = position;
                prefs.edit().putInt(RelayService.K_GEN, position).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        col.addView(genSpinner);

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Connection"));

        CheckBox wakeBox = new CheckBox(this);
        wakeBox.setText("Reconnect when the bike is switched on");
        wakeBox.setTextSize(14);
        wakeBox.setChecked(prefs.getBoolean(RelayService.K_WAKE, true));
        wakeBox.setOnCheckedChangeListener((v, checked) -> {
            prefs.edit().putBoolean(RelayService.K_WAKE, checked).apply();
            ClusterLink.get().setWakeEnabled(checked);
        });
        col.addView(wakeBox);
        col.addView(hint("After a few minutes without the bike the app stops trying and "
                + "keeps a low-power watch for it instead, then connects by itself when the "
                + "ignition comes on. Starting a route in Google Maps also retries at once."));

        CheckBox bootBox = new CheckBox(this);
        bootBox.setText("Start after the phone restarts");
        bootBox.setTextSize(14);
        bootBox.setChecked(prefs.getBoolean(BootReceiver.K_BOOT, true));
        bootBox.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean(BootReceiver.K_BOOT, checked).apply());
        col.addView(bootBox);
        col.addView(hint("There is also a Bike link tile for Quick Settings: edit the tiles in "
                + "the notification shade and drag it in to connect or disconnect from there."));

        batteryLabel = Ui.row(this, col, "Background running");
        batteryButton = Ui.button(this, "Allow running in the background");
        batteryButton.setOnClickListener(v -> Power.request(this));
        col.addView(Ui.fullWidth(batteryButton));
        col.addView(hint0("If the link drops whenever the screen is off, the phone is putting "
                + "the app to sleep. Some brands (Xiaomi, Realme, Oppo, Vivo / iQOO, OnePlus) also need "
                + "\"Autostart\" allowed and battery set to \"No restrictions\" in the app's "
                + "system settings."));
        refreshBatteryUi();

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Phone"));

        CheckBox callsBox = new CheckBox(this);
        callsBox.setText("Calls on the cluster");
        callsBox.setTextSize(14);
        callsBox.setChecked(prefs.getBoolean(RelayService.K_CALLS, true));
        callsBox.setOnCheckedChangeListener((v, checked) -> {
            prefs.edit().putBoolean(RelayService.K_CALLS, checked).apply();
            PhoneBridge.get().setCallsEnabled(checked);
            if (checked) {
                requestPermissions(new String[]{
                        android.Manifest.permission.READ_PHONE_STATE,
                        android.Manifest.permission.ANSWER_PHONE_CALLS}, REQ_CALLS);
            }
        });
        col.addView(callsBox);
        col.addView(hint("Shows the caller and lets the cluster's accept/decline keys answer "
                + "or hang up."));

        TextView prioLabel = new TextView(this);
        prioLabel.setText("When a call comes in during navigation");
        prioLabel.setTextSize(13);
        prioLabel.setTextColor(Ui.secondary(this));
        prioLabel.setPadding(dp(28), dp(8), 0, 0);
        col.addView(prioLabel);

        List<String> prioModes = new ArrayList<>();
        for (int m = RelayService.CALL_PRIO_KEEP; m <= RelayService.CALL_PRIO_CLEAR_CALL; m++) {
            String name = RelayService.callPriorityName(m);
            prioModes.add(Character.toUpperCase(name.charAt(0)) + name.substring(1));
        }
        Spinner prioSpinner = new Spinner(this);
        ArrayAdapter<String> pad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, prioModes);
        pad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        prioSpinner.setAdapter(pad);
        prioSpinner.setSelection(prefs.getInt(RelayService.K_CALL_PRIO,
                RelayService.CALL_PRIO_CLEAR));
        prioSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                RelayService.callPriority = position;
                prefs.edit().putInt(RelayService.K_CALL_PRIO, position).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.leftMargin = dp(20);
        prioSpinner.setLayoutParams(plp);
        col.addView(prioSpinner);
        col.addView(hint("While arrows keep arriving, the cluster can hide the caller. "
                + "Clearing navigation gives the caller the screen; the arrows come back "
                + "once you answer or the call ends. If the caller still does not show, try "
                + "another mode. Check it with Test frames → Call during navigation."));

        CheckBox appCallsBox = new CheckBox(this);
        appCallsBox.setText("WhatsApp and other app calls");
        appCallsBox.setTextSize(14);
        appCallsBox.setChecked(prefs.getBoolean(RelayService.K_APP_CALLS, true));
        appCallsBox.setOnCheckedChangeListener((v, checked) -> {
            prefs.edit().putBoolean(RelayService.K_APP_CALLS, checked).apply();
            PhoneBridge.get().setAppCallsEnabled(checked);
        });
        col.addView(appCallsBox);
        col.addView(hint("WhatsApp, Telegram, Signal and similar calls show on the cluster like "
                + "a phone call, and the answer/decline keys press the buttons on the app's "
                + "own call notification. Needs \"Calls on the cluster\" on."));

        CheckBox alertsBox = new CheckBox(this);
        alertsBox.setText("Message alerts on the cluster");
        alertsBox.setTextSize(14);
        alertsBox.setChecked(prefs.getBoolean(RelayService.K_ALERTS, false));
        alertsBox.setOnCheckedChangeListener((v, checked) -> {
            prefs.edit().putBoolean(RelayService.K_ALERTS, checked).apply();
            PhoneBridge.get().setAlertsEnabled(checked);
        });
        col.addView(alertsBox);
        col.addView(hint("SMS and WhatsApp only, the two kinds the cluster knows. It shows who "
                + "the message is from, never the text. Uses the notification access you "
                + "already granted."));

        CheckBox moreChatsBox = new CheckBox(this);
        moreChatsBox.setText("Also Telegram, Signal, Instagram, Messenger");
        moreChatsBox.setTextSize(14);
        moreChatsBox.setChecked(prefs.getBoolean(RelayService.K_ALERTS_MORE, false));
        moreChatsBox.setOnCheckedChangeListener((v, checked) -> {
            prefs.edit().putBoolean(RelayService.K_ALERTS_MORE, checked).apply();
            PhoneBridge.get().otherChatsEnabled = checked;
        });
        col.addView(moreChatsBox);
        col.addView(hint("The cluster has no icon for these, so they appear as an SMS from "
                + "the sender. Needs message alerts on."));

        CheckBox ridesBox = new CheckBox(this);
        ridesBox.setText("Record rides");
        ridesBox.setTextSize(14);
        ridesBox.setChecked(prefs.getBoolean(RelayService.K_RIDES, true));
        ridesBox.setOnCheckedChangeListener((v, checked) -> {
            RelayService.ridesEnabled = checked;
            prefs.edit().putBoolean(RelayService.K_RIDES, checked).apply();
            TripRecorder.refresh();
            if (checked) {
                requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION},
                        REQ_RIDES);
            }
        });
        col.addView(ridesBox);
        col.addView(hint("Distance, time and speed from GPS while the bike link is up. "
                + "Saved on this phone only."));

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Take me home"));
        col.addView(hint0("Where the cluster's take-me-home key (and the Home button on the "
                + "main screen) should navigate. An address, a place name or \"lat,lng\"."));

        final EditText homeEdit = new EditText(this);
        homeEdit.setSingleLine(true);
        homeEdit.setTextSize(15);
        homeEdit.setHint("e.g. 12 MG Road, Pune");
        homeEdit.setText(HomeNav.destination(this));
        col.addView(Ui.fullWidth(homeEdit));

        Button saveHome = Ui.button(this, "Save home");
        saveHome.setOnClickListener(v -> {
            String dest = homeEdit.getText().toString().trim();
            prefs.edit().putString(RelayService.K_HOME, dest).apply();
            Toast.makeText(this, dest.isEmpty() ? "Home cleared" : "Home saved",
                    Toast.LENGTH_SHORT).show();
        });
        Button testHome = Ui.button(this, "Navigate home now");
        testHome.setOnClickListener(v -> {
            if (!HomeNav.start(this, false)) {
                Toast.makeText(this, "Save a home first (and install Google Maps)",
                        Toast.LENGTH_SHORT).show();
            }
        });
        col.addView(Ui.buttonRow(this, saveHome, testHome));

        overlayButton = Ui.button(this, "Let the cluster key open Maps by itself");
        overlayButton.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                Toast.makeText(this, "Open Settings → Apps → Ride Relay → Display over "
                        + "other apps", Toast.LENGTH_LONG).show();
            }
        });
        col.addView(Ui.fullWidth(overlayButton));
        overlayHint = hint0("");
        col.addView(overlayHint);
        refreshOverlayUi();

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Birthday greeting"));
        birthdayLabel = Ui.row(this, col, "Birthday");
        Button setBirthday = Ui.button(this, "Set");
        setBirthday.setOnClickListener(v -> pickBirthday());
        Button clearBirthday = Ui.button(this, "Clear");
        clearBirthday.setOnClickListener(v -> saveBirthday(0));
        col.addView(Ui.buttonRow(this, setBirthday, clearBirthday));
        col.addView(hint0("The official app sends the rider's birthday so the cluster can "
                + "greet you on the day. Only the V2 89-byte status packet carries it."));
        refreshBirthdayUi();

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "NFC"));

        CheckBox nfcBox = new CheckBox(this);
        nfcBox.setText("Connect with NFC");
        nfcBox.setTextSize(14);
        nfcBox.setChecked(prefs.getBoolean(RelayService.K_NFC, true));
        nfcBox.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean(RelayService.K_NFC, checked).apply());
        col.addView(nfcBox);
        col.addView(hint("Tap a written tag and Ride Relay connects to the saved bike in "
                + "the background. The app does not open; the tag only presses Connect for you."));

        TextView nfcUrl = new TextView(this);
        nfcUrl.setText(NFC_URL);
        nfcUrl.setTextSize(14);
        nfcUrl.setTypeface(Typeface.MONOSPACE);
        nfcUrl.setTextIsSelectable(true);
        nfcUrl.setPadding(dp(28), dp(4), 0, dp(4));
        col.addView(nfcUrl);

        Button copyNfc = Ui.button(this, "Copy URL");
        copyNfc.setOnClickListener(v -> copyText("NFC URL", NFC_URL, "URL copied"));
        col.addView(Ui.fullWidth(copyNfc));

        col.addView(hint("Write it as a URI record with any NFC writer (NFC Tools, TagWriter). "
                + "NFC must be on, and the phone reads tags while the screen is on."));

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Test frames"));

        TextView testHint = new TextView(this);
        testHint.setText("Sends straight to the bike — works without a phone navigation app.");
        testHint.setTextSize(13);
        testHint.setTextColor(Ui.secondary(this));
        testHint.setPadding(0, 0, 0, dp(8));
        col.addView(testHint);

        col.addView(Ui.buttonRow(this,
                testButton("Left", TbtFrame.TURN_LEFT, "Left"),
                testButton("Right", TbtFrame.TURN_RIGHT, "Right")));
        col.addView(Ui.buttonRow(this,
                testButton("Straight", TbtFrame.STRAIGHT, "Continue"),
                testButton("U-turn", TbtFrame.U_TURN_LEFT, "U turn")));
        col.addView(Ui.buttonRow(this,
                testButton("Roundabout", TbtFrame.ROUNDABOUT_LEFT, "Roundabout"),
                testButton("Arrived", TbtFrame.DEST_REACHED, "Destination reached")));

        Button stop = Ui.button(this, "Stop navigation");
        stop.setOnClickListener(v -> ClusterLink.get().sendTbt(TbtFrame.stop()));
        col.addView(Ui.fullWidth(stop));

        Button callTest = Ui.button(this, "Call during navigation (30 s)");
        callTest.setOnClickListener(v -> {
            String why = CallTest.start();
            if (why == null) {
                why = ClusterLink.get().isReady()
                        ? "Arrows now, a test call rings in 4 s"
                        : "No bike connected — watch the preview on the main screen";
            }
            Toast.makeText(this, why, Toast.LENGTH_LONG).show();
        });
        col.addView(Ui.fullWidth(callTest));
        col.addView(hint("Fake route plus a fake incoming call from \"Test Caller\". The "
                + "cluster's answer/decline keys work on it; the real phone is not touched. "
                + "Without a bike it plays on the main screen's preview only."));

        Button keyAnswer = Ui.button(this, "Cluster key: Answer");
        keyAnswer.setOnClickListener(v -> {
            Lg.i("TEST cluster key: answer");
            PhoneBridge.get().acceptCall();
        });
        Button keyDecline = Ui.button(this, "Cluster key: Decline");
        keyDecline.setOnClickListener(v -> {
            Lg.i("TEST cluster key: decline");
            PhoneBridge.get().endCall();
        });
        col.addView(Ui.buttonRow(this, keyAnswer, keyDecline));
        col.addView(hint("Does what the cluster's call keys do, without the bike: answers or "
                + "ends the call that is ringing or active right now — a real one too. Useful "
                + "for checking that WhatsApp calls can be answered on this phone."));

        Button testSms = Ui.button(this, "Test SMS alert");
        testSms.setOnClickListener(v -> testAlert(Alerts.TYPE_SMS));
        Button testWa = Ui.button(this, "Test WhatsApp alert");
        testWa.setOnClickListener(v -> testAlert(Alerts.TYPE_WHATSAPP));
        col.addView(Ui.buttonRow(this, testSms, testWa));

        Button clearBadges = Ui.button(this, "Clear missed-call and message badges");
        clearBadges.setOnClickListener(v -> {
            PhoneBridge.get().clearMissed();
            PhoneBridge.get().clearAlerts();
            Toast.makeText(this, "Badges cleared", Toast.LENGTH_SHORT).show();
        });
        col.addView(Ui.fullWidth(clearBadges));

        col.addView(Ui.rule(this));
        col.addView(Ui.section(this, "Log"));

        logScroll = new ScrollView(this);
        logScroll.setFocusable(false);
        logScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(260)));
        logView = new TextView(this);
        logView.setTextSize(10);
        logView.setTypeface(Typeface.MONOSPACE);
        // Keep the log out of the focus chain so the page cannot scroll to it
        // when lines are appended.
        logView.setFocusable(false);
        logView.setFocusableInTouchMode(false);
        logScroll.addView(logView);
        col.addView(logScroll);

        Button clear = Ui.button(this, "Clear log");
        clear.setOnClickListener(v -> logView.setText(""));
        Button copy = Ui.button(this, "Copy log");
        copy.setOnClickListener(v -> copyLog());
        col.addView(Ui.buttonRow(this, clear, copy));

        Button report = Ui.button(this, "Copy cluster report");
        report.setOnClickListener(v -> copyText("Cluster report",
                "app " + Updater.currentVersion(this) + ", " + android.os.Build.MANUFACTURER
                        + " " + android.os.Build.MODEL + ", Android "
                        + android.os.Build.VERSION.RELEASE + "\n"
                        + ClusterLink.get().report(), "Cluster report copied"));
        col.addView(Ui.fullWidth(report));
        col.addView(hint0("What this bike's cluster exposes over Bluetooth, and the last key "
                + "state it reported. Connect first. Paste it when asking for a new model or "
                + "feature to be supported. It has the bike's Bluetooth name and your phone "
                + "model in it, but no contacts, messages or locations."));

        return root;
    }

    // ---------------------------------------------------------------- updates

    private void refreshUpdateUi() {
        if (updateStatus == null || updateButton == null) {
            return;
        }
        String available = Updater.availableVersion(this);
        if (!available.isEmpty()) {
            String size = Updater.availableSize(this);
            updateStatus.setText("Version " + available + " is available"
                    + (size.isEmpty() ? "" : " · " + size) + ".");
            updateButton.setText("Download and install " + available);
        } else {
            updateStatus.setText("Last checked: " + Updater.lastCheckLabel(this));
            updateButton.setText("Check for updates");
        }
        updateButton.setEnabled(!updateBusy);
    }

    private void onUpdateButton() {
        if (updateBusy) {
            return;
        }
        final String available = Updater.availableVersion(this);
        updateBusy = true;
        updateButton.setEnabled(false);

        if (!available.isEmpty()) {
            updateStatus.setText("Downloading " + available + "…");
            Updater.downloadAndInstall(this, new Updater.InstallCallback() {
                @Override
                public void onProgress(int percent) {
                    updateStatus.setText("Downloading " + available + "… " + percent + "%");
                }

                @Override
                public void onResult(boolean ok, String message) {
                    updateBusy = false;
                    updateStatus.setText(message);
                    updateButton.setEnabled(true);
                    updateButton.setText("Download and install " + available);
                    if (!ok) {
                        Toast.makeText(AdvancedActivity.this, message,
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
            return;
        }

        updateStatus.setText("Checking GitHub…");
        Updater.check(this, true, (ok, found, message) -> {
            updateBusy = false;
            updateButton.setEnabled(true);
            if (ok) {
                refreshUpdateUi();
            } else {
                updateStatus.setText(message);
            }
            Toast.makeText(AdvancedActivity.this, message, Toast.LENGTH_LONG).show();
        });
    }

    private void testAlert(int type) {
        if (!ClusterLink.get().isReady()) {
            Toast.makeText(this, "Connect to the bike first", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ClusterLink.get().hasAlerts()) {
            Toast.makeText(this, "This cluster has no message-alert channel",
                    Toast.LENGTH_LONG).show();
            return;
        }
        PhoneBridge.get().testAlert(type);
        Toast.makeText(this, "Alert sent — check the cluster", Toast.LENGTH_SHORT).show();
    }

    private void refreshBatteryUi() {
        if (batteryLabel == null || batteryButton == null) {
            return;
        }
        boolean ok = Power.unrestricted(this);
        batteryLabel.setText(ok ? "Unrestricted" : "Restricted by the phone");
        batteryButton.setVisibility(ok ? View.GONE : View.VISIBLE);
    }

    private void refreshOverlayUi() {
        if (overlayButton == null || overlayHint == null) {
            return;
        }
        boolean allowed = HomeNav.canOpenFromBackground(this);
        overlayButton.setVisibility(allowed ? View.GONE : View.VISIBLE);
        overlayHint.setText(allowed
                ? "The cluster key opens Google Maps directly."
                : "Android blocks a background app from opening Maps. Without \"Display over "
                        + "other apps\" the key posts a notification to tap instead.");
    }

    private static final String[] MONTHS = {"Jan", "Feb", "Mar", "Apr", "May", "Jun",
            "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    private void refreshBirthdayUi() {
        if (birthdayLabel == null) {
            return;
        }
        int mmdd = prefs.getInt(RelayService.K_BIRTHDAY, 0);
        int month = mmdd / 100;
        int day = mmdd % 100;
        birthdayLabel.setText(month >= 1 && month <= 12 && day >= 1 && day <= 31
                ? day + " " + MONTHS[month - 1] : "Not set");
    }

    private void saveBirthday(int mmdd) {
        prefs.edit().putInt(RelayService.K_BIRTHDAY, mmdd).apply();
        RelayService.applyBirthday(mmdd);
        RelayService.pushGeneralNow();
        refreshBirthdayUi();
    }

    private void pickBirthday() {
        java.util.Calendar now = java.util.Calendar.getInstance();
        int mmdd = prefs.getInt(RelayService.K_BIRTHDAY, 0);
        int month = mmdd > 0 ? mmdd / 100 - 1 : now.get(java.util.Calendar.MONTH);
        int day = mmdd > 0 ? mmdd % 100 : now.get(java.util.Calendar.DAY_OF_MONTH);
        // The year is ignored; 2000 is a leap year so 29 Feb can be picked.
        new android.app.DatePickerDialog(this,
                (view, y, m, d) -> saveBirthday((m + 1) * 100 + d), 2000, month, day).show();
    }

    /** Small grey explanation that starts at the left edge (not under a checkbox). */
    private TextView hint0(String text) {
        TextView t = hint(text);
        t.setPadding(0, dp(2), 0, dp(6));
        return t;
    }

    /** Small grey explanation under a checkbox. */
    private TextView hint(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Ui.secondary(this));
        t.setLineSpacing(0, 1.15f);
        t.setPadding(dp(28), 0, 0, dp(6));
        return t;
    }

    private Button testButton(String label, int maneuver, String text) {        Button b = Ui.button(this, label);
        b.setOnClickListener(v -> ClusterLink.get().sendTestFrame(maneuver, text));
        return b;
    }

    private void copyLog() {
        copyText(getString(R.string.app_name) + " log", logView.getText().toString(), "Log copied");
    }

    private void copyText(String label, String text, String toast) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------ Lg sink

    @Override
    public void onLine(final String line) {
        ui.post(() -> {
            if (logView == null) {
                return;
            }
            logView.append(line);
            logView.append("\n");
            if (logView.length() > LOG_MAX_CHARS) {
                CharSequence t = logView.getText();
                int cut = t.toString().indexOf('\n', t.length() - 40000);
                if (cut > 0) {
                    logView.setText(t.subSequence(cut + 1, t.length()));
                }
            }
        });
    }
}
