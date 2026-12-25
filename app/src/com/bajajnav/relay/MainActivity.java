package com.bajajnav.relay;

import android.Manifest;
import android.app.ActionBar;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The main screen, top to bottom: a live mock of the cluster, the bike link,
 * anything still missing from setup, the everyday switches, the phone side
 * (missed calls, message alerts), take-me-home and the ride log. Everything
 * rarely touched — call priority, packet modes, test frames, the log — stays
 * one tap away under the gear ("Advanced").
 */
public class MainActivity extends Activity implements ClusterLink.Listener {
    private static final int REQ_PERMS = 100;
    private static final int REQ_CALLS = 101;
    private static final int REQ_RIDES = 102;
    private static final int REQ_BT = 103;
    private static final long TICK_MS = 500L;
    private static final long RIDES_REFRESH_MS = 10_000L;
    /** Per-device UI memory (which permissions were already asked for). */
    private static final String UI_PREFS = "ui";

    private SharedPreferences prefs;

    // Hero.
    private ClusterPreviewView preview;

    // Connection card.
    private View linkDot;
    private TextView linkTitle;
    private TextView linkDetail;
    private TextView linkStatus;
    private Ui.SignalBars bars;
    private TextView rssiText;
    private Button primaryAction;
    /** 1 = accent skin, 0 = quiet skin, -1 = not set yet; re-skin only on change. */
    private int primarySkin = -1;
    private Button scanButton;
    private TextView deviceHint;
    private LinearLayout deviceList;
    private LinearLayout unnamedList;
    private TextView unnamedToggle;
    private boolean showUnnamed;
    private int unnamedCount;
    private final Map<String, String[]> seen = new LinkedHashMap<>();
    private final Map<String, TextView> deviceRssi = new HashMap<>();
    private final Map<String, Ui.SignalBars> deviceBars = new HashMap<>();
    /** Latest ClusterLink status line ("Reconnecting in 6s…", "Pairing…"). */
    private volatile String lastStatus = "";

    // Setup checklist.
    private LinearLayout setupCard;
    private LinearLayout setupList;
    private String setupSignature = null;

    // Quick switches.
    private Ui.SwitchRow swRelay;
    private Ui.SwitchRow swCalls;
    private Ui.SwitchRow swAlerts;
    private Ui.SwitchRow swRides;
    private boolean syncing;

    // Phone card.
    private TextView vMissed;
    private TextView vAlerts;

    // Home card.
    private TextView homeTitle;
    private TextView homeSub;

    // Rides card.
    private TextView vRides;
    private TextView recordingPill;
    private long ridesRefreshedAt = 0L;
    private boolean lastRecording;

    /** A tag was tapped; connect as soon as the Bluetooth permission is there. */
    private boolean pendingNfc;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            ui.postDelayed(this, TICK_MS);
        }
    };

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Also set in the manifest; repeated here so this screen is dark even
        // on a build where the manifest theme is missing.
        setTheme(R.style.AppTheme);
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(RelayService.PREFS, MODE_PRIVATE);
        ClusterLink.get().init(this);
        ManeuverMatcher.prime(this);
        setContentView(buildUi());
        setupBanner();
        ClusterLink.get().addListener(this);
        requestPermissions();
        syncSwitches();
        refreshStatus();
        startRelayService();
        // At most one quiet GitHub release check per day (switch in Advanced).
        Updater.autoCheck(this);
        // Only on a fresh launch: a rotation must not press Connect again.
        if (savedInstanceState == null) {
            handleLaunchIntent(getIntent());
            // Opening the app is a request for the bike: if the link had gone
            // quiet (gave up / watching), try again now.
            ClusterLink.get().nudge("app opened");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The Advanced screen owns some of these switches too; pick up whatever changed.
        RelayService.relayEnabled = prefs.getBoolean(RelayService.K_RELAY, true);
        RelayService.ridesEnabled = prefs.getBoolean(RelayService.K_RIDES, true);
        PhoneBridge.get().setCallsEnabled(prefs.getBoolean(RelayService.K_CALLS, true));
        PhoneBridge.get().setAlertsEnabled(prefs.getBoolean(RelayService.K_ALERTS, false));
        RelayService.allowLocationType();
        TripRecorder.refresh();
        syncSwitches();
        ridesRefreshedAt = 0L;
        setupSignature = null;
        refreshStatus();
        connectPending();
        // The daily check may have finished before notification permission was
        // granted; retry the notification without another network request.
        Updater.notifyIfAvailable(this);
        ui.removeCallbacks(ticker);
        ui.postDelayed(ticker, TICK_MS);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ClusterLink.get().removeListener(this);
        ui.removeCallbacks(ticker);
        super.onDestroy();
    }

    private void startRelayService() {
        Intent svc = new Intent(this, RelayService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    // ------------------------------------------------------------------- NFC tag

    /**
     * A plain {@code bajajrelay://connect} link opens this activity and presses
     * Connect. NFC tags take the invisible {@link NfcConnectActivity} path
     * instead, so a tag does not bring the app to the foreground.
     */
    private void handleLaunchIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_VIEW.equals(action)) {
            return;
        }
        Uri data = intent.getData();
        if (data == null || !"bajajrelay".equals(data.getScheme())
                || !"connect".equals(data.getHost())) {
            return;
        }
        if (!prefs.getBoolean(RelayService.K_NFC, true)) {
            Toast.makeText(this, "NFC connect is off in Advanced", Toast.LENGTH_SHORT).show();
            return;
        }
        Lg.i("nfc: tag tapped");
        pendingNfc = true;
        connectPending();
    }

    /** Runs the Connect button's action once Bluetooth is allowed. */
    private void connectPending() {
        if (!pendingNfc) {
            return;
        }
        if (ClusterLink.get().isReady() || ClusterLink.get().isConnected()) {
            pendingNfc = false;
            return;
        }
        String a = savedAddress();
        if (a == null) {
            pendingNfc = false;
            Toast.makeText(this, "No bike saved yet — tap Find bike", Toast.LENGTH_LONG).show();
            return;
        }
        if (!hasBluetoothPermission()) {
            // onRequestPermissionsResult will call us again.
            return;
        }
        pendingNfc = false;
        String n = savedName();
        Lg.i("nfc: connecting to " + a);
        ClusterLink.get().connect(a, n == null ? a : n);
    }

    private String savedAddress() {
        return prefs.getString(RelayService.K_ADDR, null);
    }

    private String savedName() {
        return prefs.getString(RelayService.K_NAME, null);
    }

    // ------------------------------------------------------------------------ UI

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    /** Action bar: app name on the left, the advanced gear on the right. */
    private void setupBanner() {
        ActionBar ab = getActionBar();
        if (ab == null) {
            return;
        }
        ab.setBackgroundDrawable(new ColorDrawable(Ui.BAR));
        ab.setElevation(0f);
        ab.setDisplayShowHomeEnabled(false);
        ab.setDisplayShowTitleEnabled(false);
        ab.setDisplayShowCustomEnabled(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(2), 0);

        View mark = Ui.dot(this, Ui.ACCENT, 10);
        LinearLayout.LayoutParams mlp = (LinearLayout.LayoutParams) mark.getLayoutParams();
        mlp.rightMargin = dp(10);
        bar.addView(mark);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(20);
        title.setTypeface(Ui.medium());
        title.setTextColor(Ui.TEXT);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(title);

        ImageView advanced = new ImageView(this);
        advanced.setImageResource(R.drawable.ic_advanced);
        advanced.setPadding(dp(12), dp(12), dp(12), dp(12));
        advanced.setContentDescription("Advanced");
        // Pull the gear out towards the screen edge: the action bar already
        // contributes its own inset and this would otherwise look off-centre.
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.rightMargin = -dp(10);
        advanced.setLayoutParams(alp);
        TypedValue ripple = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                && ripple.resourceId != 0) {
            advanced.setBackgroundResource(ripple.resourceId);
        }
        advanced.setOnClickListener(v -> openAdvanced());
        bar.addView(advanced);

        ab.setCustomView(bar, new ActionBar.LayoutParams(
                ActionBar.LayoutParams.MATCH_PARENT, ActionBar.LayoutParams.MATCH_PARENT));
    }

    private View buildUi() {
        ScrollView root = new ScrollView(this);
        root.setFillViewport(true);
        root.setBackgroundColor(Ui.BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(12), dp(16), dp(28));
        root.addView(col);

        preview = new ClusterPreviewView(this);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(196));
        plp.bottomMargin = dp(12);
        preview.setLayoutParams(plp);
        col.addView(preview);

        col.addView(buildConnectionCard());
        col.addView(buildSetupCard());
        col.addView(buildSwitchCard());
        col.addView(buildPhoneCard());
        col.addView(buildHomeCard());
        col.addView(buildRidesCard());
        return root;
    }

    private LinearLayout buildConnectionCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "Bike link"));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        linkDot = Ui.dot(this, Ui.IDLE, 12);
        LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) linkDot.getLayoutParams();
        dlp.rightMargin = dp(10);
        head.addView(linkDot);

        linkTitle = Ui.text(this, "", 20, Ui.TEXT);
        linkTitle.setTypeface(Ui.medium());
        linkTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(linkTitle);

        bars = new Ui.SignalBars(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(20), dp(14));
        blp.rightMargin = dp(6);
        bars.setLayoutParams(blp);
        head.addView(bars);
        rssiText = Ui.text(this, "", 12, Ui.TEXT_2);
        head.addView(rssiText);
        card.addView(head);

        linkDetail = Ui.text(this, "", 14, Ui.TEXT_2);
        linkDetail.setPadding(dp(22), dp(4), 0, 0);
        linkDetail.setMaxLines(2);
        linkDetail.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(linkDetail);

        linkStatus = Ui.text(this, "", 12.5f, Ui.TEXT_2);
        linkStatus.setPadding(dp(22), dp(2), 0, 0);
        linkStatus.setAlpha(0.8f);
        card.addView(linkStatus);

        primaryAction = Ui.primaryButton(this, "Connect");
        primaryAction.setOnClickListener(v -> onPrimaryAction());
        scanButton = Ui.button(this, "Find bike");
        scanButton.setOnClickListener(v -> onScanClicked());
        LinearLayout buttons = Ui.buttonRow(this, primaryAction, scanButton);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        buttons.setLayoutParams(rlp);
        card.addView(buttons);

        deviceHint = Ui.text(this, "", 13, Ui.TEXT_2);
        deviceHint.setLineSpacing(0, 1.15f);
        deviceHint.setPadding(0, dp(8), 0, 0);
        card.addView(deviceHint);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        card.addView(deviceList);

        unnamedToggle = Ui.linkButton(this, "");
        unnamedToggle.setBackground(null);
        unnamedToggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        unnamedToggle.setPadding(0, dp(8), 0, dp(4));
        Ui.tappable(unnamedToggle, 10);
        unnamedToggle.setOnClickListener(v -> {
            showUnnamed = !showUnnamed;
            refreshStatus();
        });
        card.addView(unnamedToggle);

        unnamedList = new LinearLayout(this);
        unnamedList.setOrientation(LinearLayout.VERTICAL);
        card.addView(unnamedList);
        return card;
    }

    private LinearLayout buildSetupCard() {
        setupCard = Ui.card(this);
        setupCard.setBackground(Ui.rounded(Ui.SURFACE, Ui.alpha(Ui.WARN, 0x66),
                Math.max(1, dp(1)), dp(18)));
        setupCard.addView(Ui.cardHeader(this, "Finish setup"));
        setupList = new LinearLayout(this);
        setupList.setOrientation(LinearLayout.VERTICAL);
        setupCard.addView(setupList);
        setupCard.setVisibility(View.GONE);
        return setupCard;
    }

    private LinearLayout buildSwitchCard() {
        LinearLayout card = Ui.card(this);
        card.setPadding(dp(16), dp(14), dp(12), dp(8));
        card.addView(Ui.cardHeader(this, "On the cluster"));

        swRelay = Ui.switchRow(this, "Navigation",
                "Google Maps turn-by-turn arrows, distance and arrival time");
        swRelay.toggle.setOnCheckedChangeListener((v, on) -> {
            if (syncing) {
                return;
            }
            RelayService.relayEnabled = on;
            prefs.edit().putBoolean(RelayService.K_RELAY, on).apply();
        });
        card.addView(swRelay.view);

        swCalls = Ui.switchRow(this, "Calls",
                "Caller name on the bike; answer or decline with its keys");
        swCalls.toggle.setOnCheckedChangeListener((v, on) -> {
            if (syncing) {
                return;
            }
            prefs.edit().putBoolean(RelayService.K_CALLS, on).apply();
            PhoneBridge.get().setCallsEnabled(on);
            if (on) {
                askPermissions(phonePermissions(), REQ_CALLS);
            }
            setupSignature = null;
            refreshStatus();
        });
        card.addView(swCalls.view);

        swAlerts = Ui.switchRow(this, "Message alerts",
                "SMS and WhatsApp sender names (experimental)");
        swAlerts.toggle.setOnCheckedChangeListener((v, on) -> {
            if (syncing) {
                return;
            }
            prefs.edit().putBoolean(RelayService.K_ALERTS, on).apply();
            PhoneBridge.get().setAlertsEnabled(on);
            if (on && !hasNotificationAccess()) {
                Toast.makeText(this, "Allow notification access so messages can be read",
                        Toast.LENGTH_LONG).show();
            }
            refreshStatus();
        });
        card.addView(swAlerts.view);

        swRides = Ui.switchRow(this, "Record rides",
                "GPS ride log while the bike is connected — stays on this phone");
        swRides.toggle.setOnCheckedChangeListener((v, on) -> {
            if (syncing) {
                return;
            }
            RelayService.ridesEnabled = on;
            prefs.edit().putBoolean(RelayService.K_RIDES, on).apply();
            TripRecorder.refresh();
            if (on) {
                askPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_RIDES);
            }
            setupSignature = null;
            refreshStatus();
        });
        card.addView(swRides.view);
        return card;
    }

    private LinearLayout buildPhoneCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "Phone"));
        vMissed = Ui.row(this, card, "Missed calls");
        vAlerts = Ui.row(this, card, "Message alerts");
        return card;
    }

    private LinearLayout buildHomeCard() {
        LinearLayout card = Ui.card(this);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(4), dp(4), dp(4));
        row.setMinimumHeight(dp(56));
        Ui.tappable(row, 14);
        row.setOnClickListener(v -> onHomeClicked());

        ImageView icon = Ui.badgeIcon(this, R.drawable.ic_rr_home, Ui.ACCENT);
        LinearLayout.LayoutParams ilp = (LinearLayout.LayoutParams) icon.getLayoutParams();
        ilp.rightMargin = dp(14);
        row.addView(icon);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        homeTitle = Ui.text(this, "", 16, Ui.TEXT);
        homeTitle.setTypeface(Ui.medium());
        texts.addView(homeTitle);
        homeSub = Ui.text(this, "", 13, Ui.TEXT_2);
        homeSub.setMaxLines(2);
        homeSub.setEllipsize(TextUtils.TruncateAt.END);
        homeSub.setPadding(0, dp(2), 0, 0);
        texts.addView(homeSub);
        row.addView(texts);

        row.addView(Ui.icon(this, R.drawable.ic_rr_chevron, Ui.TEXT_2, 22));
        card.addView(row);
        return card;
    }

    private LinearLayout buildRidesCard() {
        LinearLayout card = Ui.card(this);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView h = Ui.cardHeader(this, "Rides");
        h.setPadding(0, 0, 0, 0);
        h.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(h);
        recordingPill = Ui.pill(this, "● Recording", Ui.BAD);
        recordingPill.setVisibility(View.GONE);
        head.addView(recordingPill);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(4);
        head.setLayoutParams(hlp);
        card.addView(head);

        vRides = Ui.row(this, card, "Recorded");

        Button open = Ui.button(this, "Open rides");
        open.setOnClickListener(v -> startActivity(new Intent(this, TripsActivity.class)));
        card.addView(Ui.fullWidth(open, dp(6)));
        return card;
    }

    /** Switches mirror the prefs; Advanced can change the same keys. */
    private void syncSwitches() {
        syncing = true;
        try {
            swRelay.toggle.setChecked(prefs.getBoolean(RelayService.K_RELAY, true));
            swCalls.toggle.setChecked(prefs.getBoolean(RelayService.K_CALLS, true));
            swAlerts.toggle.setChecked(prefs.getBoolean(RelayService.K_ALERTS, false));
            swRides.toggle.setChecked(prefs.getBoolean(RelayService.K_RIDES, true));
        } finally {
            syncing = false;
        }
    }

    // -------------------------------------------------------------------- actions

    private void openAdvanced() {
        startActivity(new Intent(this, AdvancedActivity.class));
    }

    private void openNotificationSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void onPrimaryAction() {
        ClusterLink link = ClusterLink.get();
        if (link.isReady() || link.isConnected() || linkWorking()) {
            link.disconnect();
        } else if (savedAddress() != null) {
            if (!hasBluetoothPermission()) {
                askPermissions(bluetoothPermissions(), REQ_BT);
                pendingNfc = true; // connect as soon as the permission lands
                return;
            }
            String a = savedAddress();
            String n = savedName();
            link.connect(a, n == null ? a : n);
        } else {
            onScanClicked();
        }
        refreshStatus();
    }

    private void onScanClicked() {
        if (ClusterLink.get().isScanning()) {
            ClusterLink.get().stopScan();
            refreshStatus();
            return;
        }
        if (!hasBluetoothPermission()) {
            askPermissions(bluetoothPermissions(), REQ_BT);
            return;
        }
        seen.clear();
        deviceRssi.clear();
        deviceBars.clear();
        deviceList.removeAllViews();
        unnamedList.removeAllViews();
        unnamedCount = 0;
        showUnnamed = false;
        ClusterLink.get().startScan();
        refreshStatus();
    }

    private void onHomeClicked() {
        if (HomeNav.hasHome(this)) {
            if (!HomeNav.start(this, false)) {
                Toast.makeText(this, "Google Maps is not installed", Toast.LENGTH_LONG).show();
            }
        } else {
            Toast.makeText(this, "Set your home in Advanced → Take me home",
                    Toast.LENGTH_LONG).show();
            openAdvanced();
        }
    }

    /** Connecting or waiting to retry: worth a Cancel, not another Connect. */
    private boolean linkWorking() {
        ClusterLink link = ClusterLink.get();
        return link.wantsConnection() && !link.isReady() && !link.isConnected()
                && link.isBluetoothOn();
    }

    // --------------------------------------------------------------------- status

    private void refreshStatus() {
        refreshLink();
        refreshDevices();
        // The checklist asks the system about half a dozen permissions; twice a
        // second is far more often than any of them can change. onResume and
        // the permission callbacks clear the signature to force a fresh look.
        long now = android.os.SystemClock.uptimeMillis();
        if (setupSignature == null || now - setupCheckedAt >= SETUP_CHECK_MS) {
            setupCheckedAt = now;
            refreshSetup();
        }
        refreshPhone();
        refreshHome();
        refreshRides();
        preview.invalidate();
        String said = "Cluster preview: " + preview.describe();
        if (!said.contentEquals(String.valueOf(preview.getContentDescription()))) {
            preview.setContentDescription(said);
        }
    }

    private static final long SETUP_CHECK_MS = 2000L;
    private long setupCheckedAt = 0L;

    /** setText only when the text changes: an unchanged one still costs a layout pass. */
    private static void set(TextView v, String text) {
        if (!android.text.TextUtils.equals(v.getText(), text)) {
            v.setText(text);
        }
    }

    private String bikeLabel() {
        String addr = ClusterLink.get().getAddress();
        if (addr == null) {
            addr = savedAddress();
        }
        String name = ClusterLink.get().getName();
        if (name == null) {
            name = savedName();
        }
        if (addr == null) {
            return "";
        }
        return name != null && !name.isEmpty() && !name.equals(addr) ? name : addr;
    }

    private void refreshLink() {
        ClusterLink link = ClusterLink.get();
        boolean ready = link.isReady();
        boolean saved = savedAddress() != null;
        String bike = bikeLabel();
        String status = lastStatus;

        int col;
        String title;
        String detail;
        boolean showStatus = !status.isEmpty();
        if (ready && !link.hasNavigation()) {
            col = Ui.WARN;
            title = "Connected — not a cluster";
            detail = bike + " has no navigation channel. Use Find bike to pick your bike.";
            showStatus = false;
        } else if (ready) {
            col = Ui.OK;
            title = "Connected";
            detail = join(bike, connectedFor(link.readySince()));
            showStatus = false;
        } else if (link.isConnected()) {
            col = Ui.WARN;
            title = "Setting up link…";
            detail = bike;
        } else if (saved && !link.isBluetoothOn()) {
            col = Ui.BAD;
            title = "Bluetooth is off";
            detail = "Turn Bluetooth on to reach " + bike;
            showStatus = false;
        } else if (linkWorking()) {
            col = Ui.WARN;
            title = "Connecting…";
            detail = bike;
        } else if (link.isWatching()) {
            col = Ui.IDLE;
            title = "Watching for your bike";
            detail = "Connects by itself when the ignition comes on";
            showStatus = false;
        } else if (link.needsPairing()) {
            col = Ui.WARN;
            title = "Not paired";
            detail = "Tap Connect with the ignition on, then accept the pairing prompt";
            showStatus = false;
        } else if (link.hasGivenUp()) {
            col = Ui.IDLE;
            title = "Idle";
            detail = "Stopped retrying — tap Connect once the bike is on";
            showStatus = false;
        } else if (!saved) {
            col = Ui.IDLE;
            title = "No bike yet";
            detail = "Switch the ignition on, close the official app, then Find bike";
            showStatus = false;
        } else {
            col = Ui.BAD;
            title = "Disconnected";
            detail = bike;
        }
        Ui.setDot(linkDot, col);
        set(linkTitle, title);
        set(linkDetail, detail);
        linkDetail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        // Scan progress has its own line under the buttons; "Disconnected"
        // repeats the title.
        if (showStatus && (status.equals(title) || status.startsWith("Disconnected")
                || status.startsWith("Scan"))) {
            showStatus = false;
        }
        set(linkStatus, status);
        linkStatus.setVisibility(showStatus ? View.VISIBLE : View.GONE);

        int rssi = link.rssi();
        if (ready) {
            int level = Ui.SignalBars.levelFor(rssi);
            bars.setLevel(level, level <= 1 && level >= 0 ? Ui.WARN : Ui.OK);
            bars.setVisibility(View.VISIBLE);
            set(rssiText, rssi == 0 ? "" : rssi + " dBm");
            rssiText.setVisibility(rssi == 0 ? View.GONE : View.VISIBLE);
        } else {
            bars.setVisibility(View.GONE);
            rssiText.setVisibility(View.GONE);
        }

        boolean scanning = link.isScanning();
        if (!saved) {
            set(primaryAction, scanning ? "Stop scan" : "Find bike");
            skinPrimary(!scanning);
            scanButton.setVisibility(View.GONE);
        } else {
            boolean busy = ready || link.isConnected() || linkWorking();
            set(primaryAction, busy ? (ready ? "Disconnect" : "Cancel") : "Connect");
            skinPrimary(!busy);
            // A device that is not a cluster needs Find bike more than anything.
            scanButton.setVisibility(ready && link.hasNavigation() ? View.GONE : View.VISIBLE);
            set(scanButton, scanning ? "Stop scan" : "Find bike");
        }
    }

    private void skinPrimary(boolean accent) {
        int want = accent ? 1 : 0;
        if (want != primarySkin) {
            primarySkin = want;
            Ui.setPrimary(this, primaryAction, accent);
        }
    }

    private static String join(String a, String b) {
        if (a == null || a.isEmpty()) {
            return b;
        }
        if (b == null || b.isEmpty()) {
            return a;
        }
        return a + "  ·  " + b;
    }

    private static String connectedFor(long since) {
        if (since <= 0) {
            return "";
        }
        long s = Math.max(0, (System.currentTimeMillis() - since) / 1000L);
        if (s < 60) {
            return "connected just now";
        }
        long m = s / 60;
        if (m < 60) {
            return "connected " + m + " min";
        }
        return "connected " + (m / 60) + " h " + (m % 60) + " min";
    }

    private void refreshDevices() {
        boolean ready = ClusterLink.get().isReady();
        boolean scanning = ClusterLink.get().isScanning();
        int named = deviceList.getChildCount();
        if (ready) {
            deviceHint.setVisibility(View.GONE);
            deviceList.setVisibility(View.GONE);
            unnamedToggle.setVisibility(View.GONE);
            unnamedList.setVisibility(View.GONE);
            return;
        }
        deviceList.setVisibility(named > 0 ? View.VISIBLE : View.GONE);
        if (scanning && named == 0) {
            set(deviceHint, "Scanning… keep the ignition on and the official app closed.");
            deviceHint.setVisibility(View.VISIBLE);
        } else if (named > 0) {
            set(deviceHint, scanning ? "Tap your bike to pair and connect. Still scanning…"
                    : "Tap your bike to pair and connect.");
            deviceHint.setVisibility(View.VISIBLE);
        } else {
            deviceHint.setVisibility(View.GONE);
        }
        if (unnamedCount > 0) {
            set(unnamedToggle, showUnnamed ? "Hide devices without a name"
                    : "Show " + unnamedCount + (unnamedCount == 1 ? " device" : " devices")
                    + " without a name");
            unnamedToggle.setVisibility(View.VISIBLE);
            unnamedList.setVisibility(showUnnamed ? View.VISIBLE : View.GONE);
        } else {
            unnamedToggle.setVisibility(View.GONE);
            unnamedList.setVisibility(View.GONE);
        }
    }

    private void refreshPhone() {
        int missed = PhoneBridge.get().missedCount();
        set(vMissed, missed == 0 ? "None" : String.valueOf(missed));
        vMissed.setTextColor(missed == 0 ? Ui.TEXT : Ui.WARN);

        if (!prefs.getBoolean(RelayService.K_ALERTS, false)) {
            set(vAlerts, "Off");
            vAlerts.setTextColor(Ui.TEXT_2);
        } else {
            int n = PhoneBridge.get().alertCount();
            String from = PhoneBridge.get().lastAlertFrom();
            if (n == 0) {
                set(vAlerts, "None yet");
            } else {
                set(vAlerts, n + (from == null || from.isEmpty() ? "" : "  ·  " + from));
            }
            vAlerts.setTextColor(Ui.TEXT);
        }

        boolean ready = ClusterLink.get().isReady();
        if (ready && !ClusterLink.get().hasAlerts()) {
            set(swAlerts.subtitle, "This cluster has no message channel, so alerts stay off");
        } else {
            set(swAlerts.subtitle, "SMS and WhatsApp sender names (experimental)");
        }
    }

    private void refreshHome() {
        if (HomeNav.hasHome(this)) {
            set(homeTitle, "Navigate home");
            set(homeSub, HomeNav.destination(this));
        } else {
            set(homeTitle, "Set your home");
            set(homeSub, "Then the cluster's take-me-home key starts Google Maps for you");
        }
    }

    private void refreshRides() {
        boolean recording = TripRecorder.isRecording();
        long now = System.currentTimeMillis();
        if (recording != lastRecording || now - ridesRefreshedAt > RIDES_REFRESH_MS) {
            ridesRefreshedAt = now;
            lastRecording = recording;
            TripStore store = TripStore.get(this);
            int count = store.count();
            vRides.setText(count == 0 ? "No rides yet"
                    : count + (count == 1 ? " ride" : " rides")
                    + "  ·  " + TripStore.distance(store.totalMeters()));
        }
        recordingPill.setVisibility(recording ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------ setup checklist

    private void refreshSetup() {
        List<String[]> items = new ArrayList<>();
        if (!(hasNotificationAccess() || NavListener.isConnected())) {
            items.add(new String[]{"notif", "Notification access",
                    "Reads Google Maps directions, caller names and messages"});
        }
        if (NavState.redactedMs != 0L) {
            items.add(new String[]{"hidden", "Directions hidden by the phone",
                    "Allow sensitive notification content on the lock screen"});
        }
        if (!hasBluetoothPermission()) {
            items.add(new String[]{"bt", "Nearby devices",
                    "Lets the app find and talk to the bike"});
        } else if (!bluetoothOn()) {
            items.add(new String[]{"bton", "Bluetooth is off",
                    "Turn it on to reach the bike"});
        }
        if (prefs.getBoolean(RelayService.K_CALLS, true) && !granted(phonePermissions())) {
            items.add(new String[]{"phone", "Phone",
                    "Shows who is calling and lets the cluster keys answer"});
        }
        if (prefs.getBoolean(RelayService.K_RIDES, true)
                && !granted(new String[]{Manifest.permission.ACCESS_FINE_LOCATION})) {
            items.add(new String[]{"loc", "Location",
                    "Records your rides — or switch Record rides off"});
        }

        if (savedAddress() != null && !Power.unrestricted(this)) {
            items.add(new String[]{"battery", "Background running",
                    "Stops the phone freezing the bike link with the screen off"});
        }

        StringBuilder sig = new StringBuilder();
        for (String[] it : items) {
            sig.append(it[0]).append(',');
        }
        String signature = sig.toString();
        if (signature.equals(setupSignature)) {
            return;
        }
        setupSignature = signature;
        setupList.removeAllViews();
        setupCard.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        for (String[] it : items) {
            setupList.addView(setupRow(it[0], it[1], it[2]));
        }
    }

    private View setupRow(final String key, String title, String why) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        ImageView icon = Ui.icon(this, R.drawable.ic_rr_alert, Ui.WARN, 22);
        LinearLayout.LayoutParams ilp = (LinearLayout.LayoutParams) icon.getLayoutParams();
        ilp.rightMargin = dp(12);
        row.addView(icon);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView t = Ui.text(this, title, 15, Ui.TEXT);
        t.setTypeface(Ui.medium());
        texts.addView(t);
        TextView w = Ui.text(this, why, 12.5f, Ui.TEXT_2);
        w.setPadding(0, dp(1), dp(8), 0);
        texts.addView(w);
        row.addView(texts);

        TextView fix = Ui.linkButton(this, "Fix");
        fix.setOnClickListener(v -> fixSetup(key));
        row.addView(fix);
        return row;
    }

    private void fixSetup(String key) {
        switch (key) {
            case "notif":
                openNotificationSettings();
                break;
            case "hidden":
                try {
                    startActivity(new Intent("android.settings.NOTIFICATION_SETTINGS"));
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                }
                break;
            case "bt":
                askPermissions(bluetoothPermissions(), REQ_BT);
                break;
            case "bton":
                try {
                    startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                }
                break;
            case "phone":
                askPermissions(phonePermissions(), REQ_CALLS);
                break;
            case "loc":
                askPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_RIDES);
                break;
            case "battery":
                Power.request(this);
                break;
            default:
                break;
        }
    }

    private boolean hasNotificationAccess() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        return enabled != null && enabled.contains(getPackageName());
    }

    private boolean bluetoothOn() {
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter a = bm == null ? null : bm.getAdapter();
            return a == null || a.isEnabled();
        } catch (Exception e) {
            return true; // can't tell; don't nag
        }
    }

    // ---------------------------------------------------------------- permissions

    private String[] bluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private String[] phonePermissions() {
        if (Build.VERSION.SDK_INT >= 26) {
            return new String[]{Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.ANSWER_PHONE_CALLS};
        }
        return new String[]{Manifest.permission.READ_PHONE_STATE};
    }

    private boolean hasBluetoothPermission() {
        return granted(bluetoothPermissions());
    }

    private boolean granted(String[] perms) {
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    /**
     * Ask for whichever of {@code perms} is missing. Once Android stops showing
     * the prompt (denied twice, or "don't ask again"), open the app's settings
     * page instead so the Fix button never silently does nothing.
     */
    private void askPermissions(String[] perms, int req) {
        SharedPreferences uiPrefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        List<String> need = new ArrayList<>();
        boolean blocked = false;
        for (String p : perms) {
            if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) {
                continue;
            }
            need.add(p);
            if (uiPrefs.getBoolean("asked_" + p, false)
                    && !shouldShowRequestPermissionRationale(p)) {
                blocked = true;
            }
        }
        if (need.isEmpty()) {
            return;
        }
        if (blocked) {
            Toast.makeText(this, "Allow it under Permissions", Toast.LENGTH_LONG).show();
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            startActivity(i);
            return;
        }
        SharedPreferences.Editor e = uiPrefs.edit();
        for (String p : need) {
            e.putBoolean("asked_" + p, true);
        }
        e.apply();
        requestPermissions(need.toArray(new String[0]), req);
    }

    /** Everything the switches currently need, asked for in one prompt on launch. */
    private void requestPermissions() {
        List<String> need = new ArrayList<>();
        for (String p : bluetoothPermissions()) {
            need.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (Build.VERSION.SDK_INT >= 31 && RelayService.ridesEnabled) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (prefs.getBoolean(RelayService.K_CALLS, true)) {
            for (String p : phonePermissions()) {
                need.add(p);
            }
        }
        List<String> missing = new ArrayList<>();
        SharedPreferences.Editor e = getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit();
        for (String p : need) {
            if (!missing.contains(p) && checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                missing.add(p);
                e.putBoolean("asked_" + p, true);
            }
        }
        if (!missing.isEmpty()) {
            e.apply();
            requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        startRelayService();
        TripRecorder.refresh();
        // Restart the call watch now that READ_PHONE_STATE may be there.
        PhoneBridge.get().setCallsEnabled(prefs.getBoolean(RelayService.K_CALLS, true));
        setupSignature = null;
        refreshStatus();
        connectPending();
    }

    // ------------------------------------------------------ ClusterLink listener

    private static boolean likelyBike(String name) {
        if (name == null) {
            return false;
        }
        String u = name.toUpperCase(Locale.US);
        return u.contains("PULSAR") || u.contains("BAJAJ") || u.contains("DOMINAR");
    }

    @Override
    public void onDevice(final String name, final String address, final int rssi) {
        runOnUiThread(() -> {
            if (seen.containsKey(address)) {
                TextView r = deviceRssi.get(address);
                if (r != null) {
                    r.setText(rssi + " dBm");
                }
                Ui.SignalBars b = deviceBars.get(address);
                if (b != null) {
                    b.setLevel(Ui.SignalBars.levelFor(rssi), Ui.TEXT_2);
                }
                return;
            }
            seen.put(address, new String[]{name, address});
            boolean hasName = name != null && !name.trim().isEmpty();
            boolean bike = likelyBike(name);
            View row = deviceRow(name, address, rssi, bike);
            if (!hasName) {
                unnamedCount++;
                unnamedList.addView(row);
            } else if (bike) {
                deviceList.addView(row, 0);
            } else {
                deviceList.addView(row);
            }
            refreshDevices();
        });
    }

    private View deviceRow(final String name, final String address, int rssi, boolean bike) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        row.setMinimumHeight(dp(56));
        Ui.tappable(row, 12);

        ImageView icon = Ui.badgeIcon(this, R.drawable.ic_rr_bluetooth,
                bike ? Ui.ACCENT : Ui.TEXT_2);
        LinearLayout.LayoutParams ilp = (LinearLayout.LayoutParams) icon.getLayoutParams();
        ilp.rightMargin = dp(12);
        row.addView(icon);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        boolean hasName = name != null && !name.trim().isEmpty();
        TextView n = Ui.text(this, hasName ? name : "(no name)", 15,
                hasName ? Ui.TEXT : Ui.TEXT_2);
        n.setTypeface(Ui.medium());
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(n);
        TextView a = Ui.text(this, bike ? address + "  ·  looks like a bike" : address,
                12, bike ? Ui.ACCENT : Ui.TEXT_2);
        a.setTypeface(Typeface.MONOSPACE);
        a.setPadding(0, dp(2), 0, 0);
        texts.addView(a);
        row.addView(texts);

        LinearLayout sig = new LinearLayout(this);
        sig.setOrientation(LinearLayout.VERTICAL);
        sig.setGravity(Gravity.CENTER_HORIZONTAL);
        Ui.SignalBars b = new Ui.SignalBars(this);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(18), dp(12)));
        b.setLevel(Ui.SignalBars.levelFor(rssi), Ui.TEXT_2);
        sig.addView(b);
        TextView r = Ui.text(this, rssi + " dBm", 11, Ui.TEXT_2);
        r.setPadding(0, dp(3), 0, 0);
        sig.addView(r);
        row.addView(sig);
        deviceRssi.put(address, r);
        deviceBars.put(address, b);

        row.setOnClickListener(v -> {
            String label = name == null || name.trim().isEmpty() ? address : name;
            prefs.edit()
                    .putString(RelayService.K_ADDR, address)
                    .putString(RelayService.K_NAME, label)
                    .apply();
            ClusterLink.get().stopScan();
            ClusterLink.get().connect(address, label);
            seen.clear();
            deviceRssi.clear();
            deviceBars.clear();
            deviceList.removeAllViews();
            unnamedList.removeAllViews();
            unnamedCount = 0;
            refreshStatus();
        });
        return row;
    }

    @Override
    public void onConnection(boolean connected, String address, String name) {
        runOnUiThread(this::refreshStatus);
    }

    @Override
    public void onStatus(String s) {
        lastStatus = s == null ? "" : s;
        runOnUiThread(this::refreshStatus);
    }
}
