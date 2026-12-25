package com.bajajnav.relay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

import java.util.Calendar;

/**
 * Foreground service that keeps the BLE link up and relays the current
 * navigation state to the cluster at ~800 ms, plus a periodic general packet.
 */
public class RelayService extends Service {
    static final String ACTION_START = "com.bajajnav.relay.START";
    static final String ACTION_STOP = "com.bajajnav.relay.STOP";
    /** Notification / quick-settings actions. */
    static final String ACTION_CONNECT = "com.bajajnav.relay.CONNECT";
    static final String ACTION_DISCONNECT = "com.bajajnav.relay.DISCONNECT";
    static final String PREFS = "relay";
    static final String K_ADDR = "device_address";
    static final String K_NAME = "device_name";
    static final String K_GEN = "general_mode";
    static final String K_RELAY = "relay_enabled";
    static final String K_CALLS = "calls_enabled";
    static final String K_RIDES = "rides_enabled";
    static final String K_NFC = "nfc_connect";
    static final String K_CALL_PRIO = "call_priority";
    /** WhatsApp / Telegram / Signal… calls shown as calls on the cluster. */
    static final String K_APP_CALLS = "app_calls_enabled";
    /** SMS / WhatsApp sender alerts on the cluster (off by default). */
    static final String K_ALERTS = "alerts_enabled";
    /** Telegram, Signal, Instagram… alerts too, sent as the SMS kind. */
    static final String K_ALERTS_MORE = "alerts_other_chats";
    /** Free-text home destination for the cluster's "take me home" key. */
    static final String K_HOME = "home_destination";
    /** Rider's birthday as month*100+day (e.g. 1225), 0 = not set. */
    static final String K_BIRTHDAY = "birthday_mmdd";
    /** Watch for the bike in the background and connect when it powers on. */
    static final String K_WAKE = "wake_on_bike";

    /*
     * What the cluster shows when a call arrives mid-navigation. Reported on a
     * Pulsar N250: the caller shows normally, but not while a route is being
     * relayed. The working explanation is that every turn-by-turn frame puts the
     * cluster back on its arrow screen, and one arrives every 800 ms — so the
     * arrows are held back while a call needs the screen.
     */
    /** Arrows keep running (the behaviour before call priority existed). */
    static final int CALL_PRIO_KEEP = 0;
    /** No arrow frames while ringing or dialling; navigation is not ended. */
    static final int CALL_PRIO_PAUSE = 1;
    /** End navigation on the cluster while ringing or dialling, resume after. */
    static final int CALL_PRIO_CLEAR = 2;
    /** Same, but keep the caller on screen until the call is over. */
    static final int CALL_PRIO_CLEAR_CALL = 3;

    private static final String CHANNEL = "relay";
    private static final int NOTIF_ID = 42;
    private static final long TBT_PERIOD_MS = 800L;
    private static final long GEN_PERIOD_MS = 5000L;
    /** While the phone rings, refresh the caller every tick instead of every 5 s. */
    private static final long GEN_RINGING_PERIOD_MS = 700L;
    /** Battery, signal, headset and DND do not need reading more often than this. */
    private static final long STATUS_READ_PERIOD_MS = 5000L;
    private long lastStatusReadMs = 0L;

    private static volatile RelayService INSTANCE;
    static volatile int generalMode = GeneralPacket.MODE_LEGACY55;
    static volatile boolean relayEnabled = true;
    static volatile boolean ridesEnabled = true;
    static volatile int callPriority = CALL_PRIO_CLEAR;

    private HandlerThread thread;
    private Handler h;
    private long lastGenMs = 0;
    private boolean wasActive = false;
    private boolean wasReady = false;
    /** Navigation is held back because a call has the cluster screen. */
    private boolean callHolding = false;
    private android.content.BroadcastReceiver screenReceiver;
    /** What the ongoing notification currently says, to avoid re-posting it. */
    private String notifText = "";
    private boolean notifConnected = false;
    /** How long "destination reached" stays on the cluster after a route ends. */
    static final long ARRIVE_HOLD_MS = 6000L;
    private volatile boolean fgStarted = false;
    private volatile boolean fgLocation = false;
    private volatile boolean fgLocationBlocked = false;
    private long lastFgAttempt = 0;

    static int getGeneralMode() {
        return generalMode;
    }

    /** Application context for helpers that have no Context of their own. */
    static android.content.Context context() {
        RelayService s = INSTANCE;
        return s == null ? null : s.getApplicationContext();
    }

    /**
     * True while the service object exists in this process. A cold NFC start
     * must not press Connect itself: {@link #onCreate} already does, and a
     * second connect would close the first attempt.
     */
    static boolean isRunning() {
        return INSTANCE != null;
    }

    /** Ask for a general packet on the next loop iteration, not 5 s from now. */
    static void pushGeneralNow() {
        RelayService s = INSTANCE;
        if (s != null && s.h != null) {
            s.h.post(() -> ClusterLink.get().sendGeneralNow());
        }
    }

    /** The activity is in front again, so the location service type is allowed. */
    static void allowLocationType() {
        RelayService s = INSTANCE;
        if (s != null) {
            s.fgLocationBlocked = false;
        }
    }

    static void kick() {
        RelayService s = INSTANCE;
        if (s != null && s.h != null) {
            s.h.post(s::tick);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        thread = new HandlerThread("relay");
        thread.start();
        h = new Handler(thread.getLooper());

        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        generalMode = p.getInt(K_GEN, GeneralPacket.MODE_LEGACY55);
        relayEnabled = p.getBoolean(K_RELAY, true);
        ridesEnabled = p.getBoolean(K_RIDES, true);
        callPriority = p.getInt(K_CALL_PRIO, CALL_PRIO_CLEAR);
        applyBirthday(p.getInt(K_BIRTHDAY, 0));

        ClusterLink.get().init(this);
        ManeuverMatcher.prime(this);
        PhoneBridge.get().load(this);
        readPhoneStatus();
        String addr = p.getString(K_ADDR, null);
        if (addr != null) {
            if (ClusterLink.get().hasGivenUp()) {
                // The link already stopped retrying in this process; a service
                // restart must not quietly undo that. Only a manual Connect does.
                Lg.i("auto-connect still stopped — tap Connect to retry");
            } else {
                ClusterLink.get().connect(addr, p.getString(K_NAME, addr));
            }
        } else {
            Lg.w("no saved bike — open the app and connect first");
        }

        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                tick();
                h.postDelayed(this, TBT_PERIOD_MS);
            }
        }, TBT_PERIOD_MS);

        // The phone waking up is a cheap moment to refresh the bike watch scan,
        // which Android would otherwise let go stale.
        screenReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, Intent i) {
                ClusterLink.get().refreshWatch();
            }
        };
        try {
            android.content.IntentFilter f = new android.content.IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, f, RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, f);
            }
        } catch (Exception e) {
            Lg.w("screen receiver registration failed: " + e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_DISCONNECT.equals(action)) {
            Lg.i("disconnect requested from the notification / tile");
            ClusterLink.get().disconnect();
        } else if (ACTION_CONNECT.equals(action)) {
            connectSaved(this);
        }
        return START_STICKY;
    }

    private void tick() {
        try {
            if ((!fgStarted || (!fgLocation && !fgLocationBlocked
                    && TripRecorder.hasPermission(this)))
                    && System.currentTimeMillis() - lastFgAttempt > 2000) {
                // Permissions may not have been granted when the service first
                // started — retry (throttled, so a denial does not spin), and add
                // the location type once the rider has allowed ride logging.
                lastFgAttempt = System.currentTimeMillis();
                startForegroundCompat();
            }
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                PhoneBridge.get().onAudioMode(am.getMode());
            }
            boolean ready = ClusterLink.get().isReady();
            long arrivedUntil = NavState.arrivedUntilMs;
            if (arrivedUntil > 0 && System.currentTimeMillis() >= arrivedUntil) {
                NavState.clear(); // the arrival flag has been up long enough
            }
            boolean active = NavState.active;
            refreshNotification(ready);
            if (ready != wasReady) {
                wasReady = ready;
                if (ready) {
                    TripRecorder.onLinkUp();
                } else {
                    TripRecorder.onLinkDown();
                }
            }
            if (active && !wasActive) {
                Lg.i("navigation start -> relaying");
                // Starting a route is the clearest sign the rider is about to
                // leave: if the link had gone quiet, try the bike again now.
                ClusterLink.get().nudge("navigation started");
            }
            if (!active && wasActive) {
                Lg.i("navigation stopped -> sending stop frame");
                ClusterLink.get().sendTbt(TbtFrame.stop());
            }
            wasActive = active;

            if (!ready) {
                // Re-evaluated on reconnect, so the stop frame goes out again.
                callHolding = false;
                return;
            }
            int call = PhoneBridge.get().callState();
            // Once holding, stay held through the two seconds of "call ended" so
            // the cluster can show a missed call before the arrows come back.
            boolean hold = relayEnabled && active && (callTakesScreen(call)
                    || (callHolding && call == PhoneBridge.CALL_ENDED));
            if (hold && !callHolding) {
                Lg.i("call during navigation -> caller gets the cluster ("
                        + callPriorityName(callPriority) + ")");
                if (callPriority >= CALL_PRIO_CLEAR) {
                    ClusterLink.get().sendTbt(TbtFrame.stop());
                }
                lastGenMs = 0; // caller goes out right behind the stop frame
            } else if (!hold && callHolding) {
                Lg.i("call no longer needs the screen -> navigation back on the cluster");
            }
            callHolding = hold;

            if (relayEnabled && active && !hold) {
                ClusterLink.get().sendTbt(buildCurrentFrame());
            }
            long now = System.currentTimeMillis();
            boolean ringing = call == PhoneBridge.CALL_INCOMING
                    || call == PhoneBridge.CALL_OUTGOING;
            long genPeriod = ringing ? GEN_RINGING_PERIOD_MS : GEN_PERIOD_MS;
            if (generalMode != GeneralPacket.MODE_OFF && now - lastGenMs >= genPeriod) {
                lastGenMs = now;
                if (now - lastStatusReadMs >= STATUS_READ_PERIOD_MS) {
                    lastStatusReadMs = now;
                    readPhoneStatus();
                }
                ClusterLink.get().sendGeneral(GeneralPacket.build(generalMode));
            }
        } catch (Exception e) {
            Lg.w("tick error: " + e);
        }
    }

    /** Whether this call state should take the cluster away from navigation. */
    private static boolean callTakesScreen(int call) {
        switch (callPriority) {
            case CALL_PRIO_PAUSE:
            case CALL_PRIO_CLEAR:
                return call == PhoneBridge.CALL_INCOMING || call == PhoneBridge.CALL_OUTGOING;
            case CALL_PRIO_CLEAR_CALL:
                return call == PhoneBridge.CALL_INCOMING || call == PhoneBridge.CALL_OUTGOING
                        || call == PhoneBridge.CALL_ACTIVE;
            default:
                return false;
        }
    }

    static String callPriorityName(int mode) {
        switch (mode) {
            case CALL_PRIO_KEEP:
                return "keep arrows";
            case CALL_PRIO_PAUSE:
                return "pause arrows while ringing";
            case CALL_PRIO_CLEAR:
                return "clear navigation while ringing";
            case CALL_PRIO_CLEAR_CALL:
                return "clear navigation for the whole call";
            default:
                return "mode " + mode;
        }
    }

    private byte[] buildCurrentFrame() {
        int step = NavState.stepMeters;
        int total = NavState.totalMeters;
        boolean isAm;
        int hour;
        int minute;
        if (NavState.etaHour > 0) {
            // Use the arrival clock Maps already computed for us.
            hour = NavState.etaHour;
            minute = NavState.etaMinute;
            isAm = NavState.etaIsAm;
        } else {
            int eta = NavState.etaSeconds;
            Calendar c = Calendar.getInstance();
            if (eta > 0) {
                c.add(Calendar.SECOND, eta);
            }
            isAm = c.get(Calendar.AM_PM) == Calendar.AM;
            hour = c.get(Calendar.HOUR);
            if (hour == 0) {
                hour = 12;
            }
            minute = c.get(Calendar.MINUTE);
        }
        return TbtFrame.build(1, NavState.maneuver, isAm, step, total, hour, minute,
                NavState.roundaboutExit, NavState.street);
    }

    /** Connect to the saved bike, if there is one. Returns false when none is saved. */
    static boolean connectSaved(android.content.Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, MODE_PRIVATE);
        String addr = p.getString(K_ADDR, null);
        if (addr == null) {
            Lg.w("no saved bike — open the app and tap Find bike");
            return false;
        }
        ClusterLink.get().init(c);
        ClusterLink.get().connect(addr, p.getString(K_NAME, addr));
        return true;
    }

    /** Birthday as month*100+day; anything invalid switches the greeting off. */
    static void applyBirthday(int mmdd) {
        int month = mmdd / 100;
        int day = mmdd % 100;
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            month = 0;
            day = 0;
        }
        GeneralPacket.birthdayMonth = month;
        GeneralPacket.birthdayDay = day;
    }

    /**
     * Everything the cluster's phone-status icons are drawn from. Battery goes
     * out as five bars, the volume nibble mirrors the phone's media volume so the
     * cluster's volume keys and ours never disagree, and signal, headset and Do
     * Not Disturb are the phone's real state rather than fixed values.
     */
    private void readPhoneStatus() {
        readBatteryAndVolume();
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager)
                        getSystemService(TELEPHONY_SERVICE);
                android.telephony.SignalStrength ss = tm == null ? null : tm.getSignalStrength();
                if (ss != null) {
                    GeneralPacket.signal = Math.max(1, Math.min(ss.getLevel(), 4));
                }
            }
        } catch (Exception e) {
            // Some phones want a permission for this; keep the last value.
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 23) {
                GeneralPacket.dnd = nm.getCurrentInterruptionFilter()
                        != NotificationManager.INTERRUPTION_FILTER_ALL
                        && nm.getCurrentInterruptionFilter()
                        != NotificationManager.INTERRUPTION_FILTER_UNKNOWN;
            }
        } catch (Exception e) {
            // keep the last value
        }
        try {
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            boolean found = false;
            if (am != null && Build.VERSION.SDK_INT >= 23) {
                for (android.media.AudioDeviceInfo d
                        : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                    int t = d.getType();
                    if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                            || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                            || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                            || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                            || t == 26 /* TYPE_BLE_HEADSET, API 31 */) {
                        found = true;
                        break;
                    }
                }
            }
            GeneralPacket.headset = found;
        } catch (Exception e) {
            // keep the last value
        }
    }

    private void readBatteryAndVolume() {
        try {
            android.os.BatteryManager bm =
                    (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm != null) {
                int pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (pct >= 0) {
                    if (pct < 20) {
                        GeneralPacket.battery = 0;
                    } else if (pct < 40) {
                        GeneralPacket.battery = 1;
                    } else if (pct < 60) {
                        GeneralPacket.battery = 2;
                    } else if (pct < 80) {
                        GeneralPacket.battery = 3;
                    } else {
                        GeneralPacket.battery = 4;
                    }
                }
            }
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                int idx = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                if (max > 0) {
                    GeneralPacket.volume = Math.round(idx * 15f / max);
                }
            }
        } catch (Exception e) {
            Lg.w("battery/volume read failed: " + e);
        }
    }

    /** One line for the ongoing notification: what the bike link is doing now. */
    private String statusLine(boolean ready) {
        ClusterLink link = ClusterLink.get();
        String bike = link.getName();
        if (bike == null || bike.isEmpty()) {
            bike = getSharedPreferences(PREFS, MODE_PRIVATE).getString(K_NAME, null);
        }
        if (bike == null || bike.isEmpty()) {
            return "No bike saved — open the app and tap Find bike";
        }
        if (ready) {
            int call = PhoneBridge.get().callState();
            if (call == PhoneBridge.CALL_INCOMING || call == PhoneBridge.CALL_OUTGOING
                    || call == PhoneBridge.CALL_ACTIVE) {
                String who = PhoneBridge.get().callerName();
                return "Call on the cluster" + (who.isEmpty() ? "" : ": " + who);
            }
            if (NavState.active && relayEnabled) {
                // No distance here: it changes every second and would re-post
                // the notification just as often.
                String road = NavState.street;
                return TbtFrame.maneuverName(NavState.maneuver)
                        + (road == null || road.isEmpty() ? "" : " · " + road);
            }
            return "Connected to " + bike + " — waiting for Google Maps";
        }
        if (link.isConnected()) {
            return "Connecting to " + bike + "…";
        }
        if (link.isWatching()) {
            return "Watching for " + bike + " — connects when the bike is on";
        }
        if (link.hasGivenUp()) {
            return bike + " not found — tap Connect to retry";
        }
        return "Disconnected from " + bike;
    }

    /** Re-post the ongoing notification when its text or its button changed. */
    private void refreshNotification(boolean ready) {
        if (!fgStarted) {
            return;
        }
        boolean linked = ready || ClusterLink.get().isConnected();
        String text = statusLine(ready);
        if (text.equals(notifText) && linked == notifConnected) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(text, linked));
            }
        } catch (Exception e) {
            Lg.w("notification update failed: " + e);
        }
    }

    private PendingIntent serviceAction(String action, int requestCode) {
        Intent i = new Intent(this, RelayService.class).setAction(action);
        int flags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 26) {
            return PendingIntent.getForegroundService(this, requestCode, i, flags);
        }
        return PendingIntent.getService(this, requestCode, i, flags);
    }

    private Notification buildNotification(String text, boolean linked) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Navigation relay",
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        b.setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi);
        boolean saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString(K_ADDR, null) != null;
        if (linked) {
            b.addAction(0, "Disconnect", serviceAction(ACTION_DISCONNECT, 1));
        } else if (saved) {
            b.addAction(0, "Connect", serviceAction(ACTION_CONNECT, 2));
        }
        notifText = text;
        notifConnected = linked;
        return b.build();
    }

    private void startForegroundCompat() {
        boolean readyNow = ClusterLink.get().isReady();
        Notification n = buildNotification(statusLine(readyNow),
                readyNow || ClusterLink.get().isConnected());
        int cd = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        int loc = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        boolean wantsLocation = !fgLocationBlocked
                && android.content.pm.PackageManager.PERMISSION_GRANTED
                == checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                int type = wantsLocation ? (cd | loc) : cd;
                startForeground(NOTIF_ID, n, type);
                fgLocation = (type & loc) != 0;
            } else {
                startForeground(NOTIF_ID, n);
            }
            fgStarted = true;
        } catch (Exception e) {
            Lg.w("startForeground(typed) failed: " + e);
            if (wantsLocation && Build.VERSION.SDK_INT >= 29) {
                // Android 14 refuses the location type when the service comes
                // back in the background. Stay alive as a connected-device
                // service and try the location type again next time the app is
                // opened, rather than losing the bike link.
                fgLocationBlocked = true;
                try {
                    startForeground(NOTIF_ID, n, cd);
                    fgLocation = false;
                    fgStarted = true;
                    return;
                } catch (Exception e2) {
                    Lg.w("startForeground(connected) failed: " + e2);
                }
            }
            try {
                startForeground(NOTIF_ID, n);
                fgStarted = true;
            } catch (Exception e2) {
                Lg.w("startForeground failed: " + e2);
            }
        }
    }

    @Override
    public void onDestroy() {
        TripRecorder.onLinkDown();
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (Exception ignored) {
                // never registered
            }
        }
        INSTANCE = null;
        if (thread != null) {
            thread.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
